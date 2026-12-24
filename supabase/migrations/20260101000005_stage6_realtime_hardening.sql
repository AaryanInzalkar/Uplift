-- ============================================================================
-- Uplift Stage 6 — Subphase 2.E: Realtime Fail-Closed Hardening &
-- Cross-Recipient Idempotency Serialization
--
-- Forward-only additive migration (preserves Migrations 001-004 and all data).
--
-- 1. Removes `public.alarms` from `supabase_realtime` and reverts its replica
--    identity from `FULL` to `DEFAULT`, eliminating:
--    - The live cross-tenant DELETE filter & ID oracle (exploitable via
--      `REPLICA IDENTITY FULL` + `realtime.apply_rls` skipping RLS on DELETE).
--    - The global unauthenticated `anon` alarm activity oracle.
--    Leaves all 35 columns, 22 authenticated SELECT column grants, 0 anon
--    grants, `alarm_participants_read` RLS policy, and Stage 4 publication
--    members (`circle_activities`, `circle_invites`, `circle_members`, `circles`)
--    completely untouched.
--
-- 2. Acquires a deterministic Level-0 advisory lock on
--    `('idempotency:' || p_sender_id || ':' || v_idem_key)` BEFORE the Level-1
--    recipient advisory lock in `public.request_remote_alarm_tx`, eliminating
--    the cross-recipient concurrent idempotency-key race/overwrite.
--    Strict lock hierarchy:
--      Level 0: `idempotency:<sender_id>:<idempotency_key>` (only here)
--      Level 1: `remote_alarm_recipient:<uid>` (ASC UUID order where multi-user)
--      Level 2: Row locks (`alarms FOR UPDATE`, `alarm_deliveries FOR UPDATE`)
--    Because no other RPC acquires `idempotency:*` locks after Level 1/2,
--    no deadlock cycle can be formed.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Remove `public.alarms` from `supabase_realtime` & revert REPLICA IDENTITY
-- ----------------------------------------------------------------------------
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_publication_tables
        WHERE pubname = 'supabase_realtime'
          AND schemaname = 'public'
          AND tablename = 'alarms'
    ) THEN
        ALTER PUBLICATION supabase_realtime DROP TABLE public.alarms;
    END IF;
END;
$$;

ALTER TABLE public.alarms REPLICA IDENTITY DEFAULT;

-- ----------------------------------------------------------------------------
-- 2. Replace `public.request_remote_alarm_tx` with Level-0 idempotency lock
--    (preserves exact signature, SECURITY DEFINER, search_path='', Migration 004
--    dedup_key logic, all validations, response shape, and service_role grant).
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.request_remote_alarm_tx(
    p_sender_id UUID,
    p_recipient_id UUID,
    p_scheduled_at TIMESTAMPTZ,
    p_timezone_id TEXT,
    p_label TEXT DEFAULT NULL,
    p_circle_id UUID DEFAULT NULL,
    p_repeat_rule JSONB DEFAULT NULL,
    p_idempotency_key TEXT DEFAULT NULL,
    p_request_hash TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_idem_key TEXT := NULLIF(trim(COALESCE(p_idempotency_key, '')), '');
    v_idem public.idempotency_keys;
    v_settings public.remote_alarm_settings;
    v_perm public.alarm_permissions;
    v_primary_device public.devices;
    v_recipient_tz_raw TEXT;
    v_recipient_tz TEXT;
    v_label TEXT := NULLIF(trim(COALESCE(p_label, '')), '');
    v_lead_seconds DOUBLE PRECISION;
    v_effective_daily_limit INTEGER;
    v_effective_min_interval INTEGER;
    v_effective_max_days INTEGER;
    v_target_local_date DATE;
    v_global_daily_count INTEGER;
    v_sender_daily_count INTEGER;
    v_request_expires_at TIMESTAMPTZ;
    v_alarm public.alarms;
    v_delivery_id UUID;
    v_dedup_key TEXT;
    v_response JSONB;
BEGIN
    IF p_sender_id IS NULL THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;
    IF p_recipient_id IS NULL OR p_sender_id = p_recipient_id THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    -- Stage 6 one-shot only.
    IF p_repeat_rule IS NOT NULL THEN
        RAISE EXCEPTION 'RECURRING_NOT_SUPPORTED' USING ERRCODE = 'P0001';
    END IF;
    IF v_label IS NOT NULL AND char_length(v_label) > 100 THEN
        RAISE EXCEPTION 'INVALID_LABEL' USING ERRCODE = 'P0001';
    END IF;
    IF p_scheduled_at IS NULL THEN
        RAISE EXCEPTION 'INVALID_SCHEDULE_TIME' USING ERRCODE = 'P0001';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_timezone_names n WHERE n.name = p_timezone_id
    ) THEN
        RAISE EXCEPTION 'INVALID_TIMEZONE' USING ERRCODE = 'P0001';
    END IF;

    -- Level 0: Serialize concurrent requests sharing (p_sender_id, v_idem_key)
    -- across ALL recipients before acquiring Level-1 recipient locks.
    IF v_idem_key IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(
            hashtextextended('idempotency:' || p_sender_id::TEXT || ':' || v_idem_key, 0)
        );
    END IF;

    -- Level 1: Serialize all alarm requests/revocations/blocks targeting this recipient.
    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_recipient_id::TEXT, 0)
    );

    -- Idempotency check (runs under BOTH Level-0 sender/key and Level-1 recipient locks).
    IF v_idem_key IS NOT NULL THEN
        SELECT * INTO v_idem
        FROM public.idempotency_keys ik
        WHERE ik.user_id = p_sender_id
          AND ik.operation = 'request_remote_alarm'
          AND ik.idempotency_key = v_idem_key
          AND ik.expires_at > v_now;

        IF FOUND THEN
            IF p_request_hash IS NOT NULL AND v_idem.request_hash <> p_request_hash THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT' USING ERRCODE = 'P0001';
            END IF;
            -- Defense in depth: reject cross-recipient key reuse even if p_request_hash was omitted.
            IF (v_idem.response_body ? 'alarm_id') AND EXISTS (
                SELECT 1
                FROM public.alarms a
                WHERE a.id = (v_idem.response_body ->> 'alarm_id')::UUID
                  AND a.recipient_user_id <> p_recipient_id
            ) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT' USING ERRCODE = 'P0001';
            END IF;
            RETURN COALESCE(v_idem.response_body, '{}'::JSONB) || jsonb_build_object('replayed', TRUE);
        END IF;
    END IF;

    -- Uniform non-enumerating denial for block / missing Circle / disabled / revoked permission.
    IF EXISTS (
        SELECT 1 FROM public.user_blocks ub
        WHERE (ub.blocker_user_id = p_sender_id AND ub.blocked_user_id = p_recipient_id)
           OR (ub.blocker_user_id = p_recipient_id AND ub.blocked_user_id = p_sender_id)
    ) THEN
        INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, metadata)
        VALUES (p_sender_id, p_recipient_id, 'remote_alarm_denied_block', '{}'::JSONB);
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    IF p_circle_id IS NOT NULL THEN
        IF NOT (
            EXISTS (SELECT 1 FROM public.circle_members WHERE circle_id = p_circle_id AND user_id = p_sender_id)
            AND EXISTS (SELECT 1 FROM public.circle_members WHERE circle_id = p_circle_id AND user_id = p_recipient_id)
        ) THEN
            RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
        END IF;
    ELSE
        IF NOT EXISTS (
            SELECT 1
            FROM public.circle_members cm1
            INNER JOIN public.circle_members cm2 ON cm2.circle_id = cm1.circle_id
            WHERE cm1.user_id = p_sender_id AND cm2.user_id = p_recipient_id
        ) THEN
            RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    SELECT * INTO v_settings FROM public.remote_alarm_settings WHERE user_id = p_recipient_id;
    IF NOT FOUND OR NOT v_settings.remote_alarms_enabled THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_perm
    FROM public.alarm_permissions ap
    WHERE ap.recipient_user_id = p_recipient_id
      AND ap.sender_user_id = p_sender_id
      AND ap.enabled = TRUE
      AND ap.revoked_at IS NULL;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    -- Effective limits (recipient global caps cannot be loosened by per-contact override).
    v_effective_daily_limit := LEAST(
        v_settings.daily_limit,
        COALESCE(v_perm.daily_limit_override, v_settings.daily_limit)
    );
    v_effective_min_interval := GREATEST(
        v_settings.minimum_interval_minutes,
        COALESCE(v_perm.minimum_interval_override, v_settings.minimum_interval_minutes)
    );
    v_effective_max_days := LEAST(
        v_settings.max_days_ahead,
        COALESCE(v_perm.max_days_ahead_override, v_settings.max_days_ahead)
    );

    -- Lead time & horizon checks (authoritative server clock).
    v_lead_seconds := EXTRACT(EPOCH FROM (p_scheduled_at - v_now));
    IF v_lead_seconds < 300 THEN
        RAISE EXCEPTION 'ALARM_LEAD_TIME_TOO_SHORT' USING ERRCODE = 'P0001';
    END IF;
    IF p_scheduled_at > (v_now + MAKE_INTERVAL(days => v_effective_max_days)) THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    -- Recipient timezone quiet-window evaluation (never trusts sender timezone for Sleep Shield).
    SELECT us.timezone_id INTO v_recipient_tz_raw
    FROM public.user_settings us
    WHERE us.user_id = p_recipient_id;
    v_recipient_tz := public.resolve_valid_timezone(COALESCE(v_recipient_tz_raw, p_timezone_id), 'UTC');

    IF public.is_in_alarm_quiet_window(p_recipient_id, p_scheduled_at, v_recipient_tz) THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    -- Lazy expiry pass for this recipient before quota & interval checks.
    PERFORM public.expire_stale_remote_alarms(p_recipient_id);

    -- Global & per-contact daily quotas (calendar date in recipient timezone).
    v_target_local_date := (p_scheduled_at AT TIME ZONE v_recipient_tz)::DATE;

    SELECT
        COUNT(*)::INTEGER,
        COUNT(*) FILTER (WHERE a.requested_by_user_id = p_sender_id)::INTEGER
    INTO v_global_daily_count, v_sender_daily_count
    FROM public.alarms a
    WHERE a.alarm_type = 'remote'
      AND a.recipient_user_id = p_recipient_id
      AND a.status IN ('pending_device', 'scheduled', 'cancel_requested', 'triggered', 'completed', 'unconfirmed')
      AND (a.scheduled_at AT TIME ZONE v_recipient_tz)::DATE = v_target_local_date;

    IF v_global_daily_count >= v_settings.daily_limit
       OR v_sender_daily_count >= v_effective_daily_limit THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    -- Minimum interval between active remote alarms.
    IF v_effective_min_interval > 0 AND EXISTS (
        SELECT 1
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_recipient_id
          AND a.status IN ('pending_device', 'scheduled', 'cancel_requested')
          AND ABS(EXTRACT(EPOCH FROM (a.scheduled_at - p_scheduled_at))) < (v_effective_min_interval * 60)
    ) THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    -- Select active primary alarm device.
    SELECT * INTO v_primary_device
    FROM public.devices d
    WHERE d.user_id = p_recipient_id
      AND d.revoked_at IS NULL
      AND d.is_primary_alarm_device = TRUE
    LIMIT 1;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'RECIPIENT_DEVICE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    -- Approved AlarmRequestExpiryPolicy:
    -- Standard (>= 45m): LEAST(now + 24h, scheduled_at - 30m)
    -- Short (5m..45m):   LEAST(now + 15m, scheduled_at - 2m)
    v_request_expires_at := CASE
        WHEN v_lead_seconds >= 2700 THEN
            LEAST(v_now + INTERVAL '24 hours', p_scheduled_at - INTERVAL '30 minutes')
        ELSE
            LEAST(v_now + INTERVAL '15 minutes', p_scheduled_at - INTERVAL '2 minutes')
    END;

    IF NOT public.is_remote_alarm_schedulable(v_now, p_scheduled_at, v_request_expires_at) THEN
        RAISE EXCEPTION 'ALARM_LEAD_TIME_TOO_SHORT' USING ERRCODE = 'P0001';
    END IF;

    INSERT INTO public.alarms (
        alarm_type,
        requested_by_user_id,
        recipient_user_id,
        circle_id,
        scheduled_at,
        timezone_id,
        label,
        repeat_rule,
        confirmation_method,
        status,
        state_version,
        request_expires_at,
        target_device_id,
        follow_up_enabled,
        follow_up_delay_minutes,
        idempotency_key
    )
    VALUES (
        'remote',
        p_sender_id,
        p_recipient_id,
        p_circle_id,
        p_scheduled_at,
        p_timezone_id,
        v_label,
        NULL,
        v_settings.confirmation_method,
        'pending_device',
        1,
        v_request_expires_at,
        v_primary_device.id,
        v_settings.follow_up_enabled,
        CASE WHEN v_settings.follow_up_enabled THEN v_settings.follow_up_delay_minutes ELSE NULL END,
        v_idem_key
    )
    RETURNING * INTO v_alarm;

    -- Stable logical deduplication key for the initial schedule_request delivery row.
    v_dedup_key := 'schedule_request:' || v_alarm.id::TEXT || ':' || v_primary_device.id::TEXT || ':v' || v_alarm.state_version::TEXT;

    INSERT INTO public.alarm_deliveries (
        alarm_id,
        device_id,
        delivery_type,
        status,
        dedup_key,
        attempt_count
    )
    VALUES (
        v_alarm.id,
        v_primary_device.id,
        'schedule_request',
        'queued',
        v_dedup_key,
        0
    )
    RETURNING id INTO v_delivery_id;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_sender_id,
        v_primary_device.id,
        'alarm',
        'requested',
        jsonb_build_object('scheduled_at', v_alarm.scheduled_at)
    );

    -- Public response omits device IDs & FCM token; internal dispatch fields returned under _*.
    v_response := jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'state_version', v_alarm.state_version,
        'scheduled_at', v_alarm.scheduled_at,
        'request_expires_at', v_alarm.request_expires_at,
        'created_at', v_alarm.created_at
    );

    IF v_idem_key IS NOT NULL THEN
        INSERT INTO public.idempotency_keys (
            user_id,
            operation,
            idempotency_key,
            request_hash,
            response_status,
            response_body,
            expires_at
        )
        VALUES (
            p_sender_id,
            'request_remote_alarm',
            v_idem_key,
            COALESCE(p_request_hash, ''),
            201,
            v_response,
            v_now + INTERVAL '24 hours'
        )
        ON CONFLICT (user_id, operation, idempotency_key) DO UPDATE SET
            request_hash = EXCLUDED.request_hash,
            response_status = EXCLUDED.response_status,
            response_body = EXCLUDED.response_body,
            expires_at = EXCLUDED.expires_at;
    END IF;

    RETURN v_response || jsonb_build_object(
        '_delivery_id', v_delivery_id,
        '_delivery_dedup_key', v_dedup_key,
        '_target_device_id', v_primary_device.id,
        '_target_fcm_token', v_primary_device.fcm_token,
        '_recipient_user_id', p_recipient_id
    );
END;
$$;

REVOKE ALL ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT)
    TO service_role;

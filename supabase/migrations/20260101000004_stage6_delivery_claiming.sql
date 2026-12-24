-- ============================================================================
-- UPLIFT STAGE 6 — SUBPHASE 2.A0: ADDITIVE FCM DELIVERY CLAIMING, LEASE
-- RECOVERY, HONEST MOCK RECORDING & DEDUPLICATION SCHEMA + RPCs
-- Migration: 20260101000004_stage6_delivery_claiming.sql
--
-- Delivery semantics contract:
-- - This migration provides AT-LEAST-ONCE FCM delivery with database-enforced
--   lease ownership and stable logical identity — NOT exactly-once delivery.
-- - A worker may successfully send an FCM HTTP v1 request and crash before
--   calling finalize_alarm_delivery_tx(). After lease_expires_at passes, a
--   reclaim reuses the SAME delivery_id and dedup_key so retryable sends can
--   produce duplicate FCM messages after ambiguous sends.
-- - Recipient devices MUST deduplicate using the stable delivery identity
--   (alarm_id + state_version / delivery_id) in later Android phases.
-- - Database locks are NEVER held during FCM network I/O; claim and finalize
--   are independent short transactions.
-- - Migration 003 is kept completely untouched; existing rows are preserved
--   without rewriting historical timestamps or fabricating claim metadata.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Additive Schema Changes on public.alarm_deliveries
-- ----------------------------------------------------------------------------
ALTER TABLE public.alarm_deliveries
    ADD COLUMN dedup_key TEXT,
    ADD COLUMN delivery_mode TEXT NOT NULL DEFAULT 'live',
    ADD COLUMN claim_token UUID,
    ADD COLUMN claimed_at TIMESTAMPTZ,
    ADD COLUMN lease_expires_at TIMESTAMPTZ;

-- Expand delivery_type CHECK to include the 4th Stage 6 hint type ('status_update').
ALTER TABLE public.alarm_deliveries
    DROP CONSTRAINT alarm_deliveries_delivery_type_check,
    ADD CONSTRAINT alarm_deliveries_delivery_type_check
        CHECK (delivery_type IN (
            'schedule_request',
            'cancel_request',
            'migration_release',
            'status_update'
        ));

-- Expand status CHECK to include honest 'mock_sent' outcome.
ALTER TABLE public.alarm_deliveries
    DROP CONSTRAINT alarm_deliveries_status_check,
    ADD CONSTRAINT alarm_deliveries_status_check
        CHECK (status IN (
            'queued',
            'sent',
            'mock_sent',
            'received',
            'scheduled',
            'failed',
            'cancel_requested',
            'cancelled'
        ));

-- Database-enforced deduplication (NULL allowed for legacy Phase 1 rows).
ALTER TABLE public.alarm_deliveries
    ADD CONSTRAINT alarm_deliveries_dedup_key_unique UNIQUE (dedup_key);

ALTER TABLE public.alarm_deliveries
    ADD CONSTRAINT alarm_deliveries_delivery_mode_check
        CHECK (delivery_mode IN ('live', 'mock'));

-- Hard schema invariant: mock deliveries can never be recorded as 'sent',
-- and live deliveries can never be recorded as 'mock_sent'.
ALTER TABLE public.alarm_deliveries
    ADD CONSTRAINT alarm_deliveries_mode_status_chk
        CHECK (
            NOT (delivery_mode = 'mock' AND status = 'sent')
            AND NOT (delivery_mode = 'live' AND status = 'mock_sent')
        );

-- Partial index for fast expired queued-lease recovery lookup.
CREATE INDEX alarm_deliveries_queued_lease_idx
    ON public.alarm_deliveries (lease_expires_at)
    WHERE status = 'queued';

-- ----------------------------------------------------------------------------
-- 2. Minimal Surgical Update to public.request_remote_alarm_tx
--    Establishes stable dedup_key on the initial queued schedule_request row
--    so claim_alarm_delivery_tx() claims it in place without duplicate rows.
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

    -- Level 1: Serialize all alarm requests/revocations/blocks targeting this recipient.
    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_recipient_id::TEXT, 0)
    );

    -- Idempotency check (must run under lock to eliminate duplicate creation races).
    IF p_idempotency_key IS NOT NULL AND char_length(trim(p_idempotency_key)) > 0 THEN
        SELECT * INTO v_idem
        FROM public.idempotency_keys ik
        WHERE ik.user_id = p_sender_id
          AND ik.operation = 'request_remote_alarm'
          AND ik.idempotency_key = p_idempotency_key
          AND ik.expires_at > v_now;

        IF FOUND THEN
            IF p_request_hash IS NOT NULL AND v_idem.request_hash <> p_request_hash THEN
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
        NULLIF(trim(COALESCE(p_idempotency_key, '')), '')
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

    IF p_idempotency_key IS NOT NULL AND char_length(trim(p_idempotency_key)) > 0 THEN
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
            p_idempotency_key,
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

-- ----------------------------------------------------------------------------
-- 3. Atomic Delivery Claim & Lease Recovery RPC (service_role ONLY)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.claim_alarm_delivery_tx(
    p_alarm_id UUID,
    p_device_id UUID,
    p_delivery_type TEXT,
    p_dedup_key TEXT,
    p_delivery_mode TEXT DEFAULT 'live',
    p_lease_seconds INTEGER DEFAULT 30,
    p_max_attempts INTEGER DEFAULT 3
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_dedup_key TEXT := trim(COALESCE(p_dedup_key, ''));
    v_now TIMESTAMPTZ;
    v_lease_until TIMESTAMPTZ;
    v_token UUID;
    v_row public.alarm_deliveries;
    v_iter INTEGER;
BEGIN
    -- Strict argument validation.
    IF p_alarm_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_ALARM_ID' USING ERRCODE = 'P0001';
    END IF;
    IF p_device_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_DEVICE_ID' USING ERRCODE = 'P0001';
    END IF;
    IF p_delivery_type IS NULL OR p_delivery_type NOT IN (
        'schedule_request', 'cancel_request', 'migration_release', 'status_update'
    ) THEN
        RAISE EXCEPTION 'INVALID_DELIVERY_TYPE' USING ERRCODE = 'P0001';
    END IF;
    IF char_length(v_dedup_key) < 8 OR char_length(v_dedup_key) > 200 THEN
        RAISE EXCEPTION 'INVALID_DEDUP_KEY' USING ERRCODE = 'P0001';
    END IF;
    IF p_delivery_mode IS NULL OR p_delivery_mode NOT IN ('live', 'mock') THEN
        RAISE EXCEPTION 'INVALID_DELIVERY_MODE' USING ERRCODE = 'P0001';
    END IF;
    IF p_lease_seconds IS NULL OR p_lease_seconds < 5 OR p_lease_seconds > 300 THEN
        RAISE EXCEPTION 'INVALID_LEASE_SECONDS' USING ERRCODE = 'P0001';
    END IF;
    IF p_max_attempts IS NULL OR p_max_attempts < 1 OR p_max_attempts > 10 THEN
        RAISE EXCEPTION 'INVALID_MAX_ATTEMPTS' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM public.alarms a WHERE a.id = p_alarm_id) THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.devices d WHERE d.id = p_device_id) THEN
        RAISE EXCEPTION 'DEVICE_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    -- Bounded 2-iteration loop handles rare INSERT conflict vs concurrent delete race.
    FOR v_iter IN 1..2 LOOP
        v_now := clock_timestamp();
        v_lease_until := v_now + MAKE_INTERVAL(secs => p_lease_seconds);
        v_token := gen_random_uuid();

        INSERT INTO public.alarm_deliveries (
            alarm_id,
            device_id,
            delivery_type,
            status,
            dedup_key,
            delivery_mode,
            claim_token,
            claimed_at,
            lease_expires_at,
            attempt_count
        )
        VALUES (
            p_alarm_id,
            p_device_id,
            p_delivery_type,
            'queued',
            v_dedup_key,
            p_delivery_mode,
            v_token,
            v_now,
            v_lease_until,
            1
        )
        ON CONFLICT (dedup_key) DO NOTHING
        RETURNING * INTO v_row;

        IF FOUND THEN
            RETURN jsonb_build_object(
                'claimed', TRUE,
                'reclaimed', FALSE,
                'outcome', 'claimed',
                'delivery_id', v_row.id,
                'dedup_key', v_row.dedup_key,
                'delivery_mode', v_row.delivery_mode,
                'status', v_row.status,
                'claim_token', v_row.claim_token,
                'claimed_at', v_row.claimed_at,
                'lease_expires_at', v_row.lease_expires_at,
                'attempt_count', v_row.attempt_count
            );
        END IF;

        SELECT * INTO v_row
        FROM public.alarm_deliveries ad
        WHERE ad.dedup_key = v_dedup_key
        FOR UPDATE;

        IF NOT FOUND THEN
            CONTINUE;
        END IF;

        -- Existing dedup_key MUST match logical target & delivery_type.
        IF v_row.alarm_id <> p_alarm_id
           OR v_row.device_id <> p_device_id
           OR v_row.delivery_type <> p_delivery_type THEN
            RAISE EXCEPTION 'DELIVERY_DEDUP_MISMATCH' USING ERRCODE = 'P0001';
        END IF;

        -- First claim of an unclaimed pre-queued row (created by request_remote_alarm_tx).
        -- Retains the exact same delivery_id and dedup_key; zero duplicate rows.
        IF v_row.status = 'queued' AND v_row.attempt_count = 0 AND v_row.claim_token IS NULL THEN
            UPDATE public.alarm_deliveries
            SET
                delivery_mode = p_delivery_mode,
                claim_token = v_token,
                claimed_at = v_now,
                lease_expires_at = v_lease_until,
                attempt_count = 1
            WHERE id = v_row.id
            RETURNING * INTO v_row;

            RETURN jsonb_build_object(
                'claimed', TRUE,
                'reclaimed', FALSE,
                'outcome', 'claimed',
                'delivery_id', v_row.id,
                'dedup_key', v_row.dedup_key,
                'delivery_mode', v_row.delivery_mode,
                'status', v_row.status,
                'claim_token', v_row.claim_token,
                'claimed_at', v_row.claimed_at,
                'lease_expires_at', v_row.lease_expires_at,
                'attempt_count', v_row.attempt_count
            );
        END IF;

        -- Once claimed at least once, delivery_mode MUST also match (no live<->mock switch).
        IF v_row.delivery_mode <> p_delivery_mode THEN
            RAISE EXCEPTION 'DELIVERY_DEDUP_MISMATCH' USING ERRCODE = 'P0001';
        END IF;

        -- Already in a non-queued (terminal / progressed) state.
        IF v_row.status <> 'queued' THEN
            RETURN jsonb_build_object(
                'claimed', FALSE,
                'reclaimed', FALSE,
                'outcome', 'terminal',
                'delivery_id', v_row.id,
                'dedup_key', v_row.dedup_key,
                'delivery_mode', v_row.delivery_mode,
                'status', v_row.status,
                'failure_code', v_row.failure_code,
                'attempt_count', v_row.attempt_count
            );
        END IF;

        -- Re-read clock after acquiring FOR UPDATE lock.
        v_now := clock_timestamp();
        IF v_row.lease_expires_at IS NOT NULL AND v_row.lease_expires_at > v_now THEN
            RETURN jsonb_build_object(
                'claimed', FALSE,
                'reclaimed', FALSE,
                'outcome', 'already_in_progress',
                'delivery_id', v_row.id,
                'dedup_key', v_row.dedup_key,
                'delivery_mode', v_row.delivery_mode,
                'status', v_row.status,
                'attempt_count', v_row.attempt_count,
                'lease_expires_at', v_row.lease_expires_at
            );
        END IF;

        -- Expired lease at or above retry ceiling -> atomic terminal exhaustion.
        IF v_row.attempt_count >= p_max_attempts THEN
            UPDATE public.alarm_deliveries
            SET
                status = 'failed',
                failed_at = v_now,
                failure_code = 'lease_exhausted',
                claim_token = NULL,
                lease_expires_at = NULL
            WHERE id = v_row.id
            RETURNING * INTO v_row;

            RETURN jsonb_build_object(
                'claimed', FALSE,
                'reclaimed', FALSE,
                'outcome', 'exhausted',
                'delivery_id', v_row.id,
                'dedup_key', v_row.dedup_key,
                'delivery_mode', v_row.delivery_mode,
                'status', v_row.status,
                'failure_code', v_row.failure_code,
                'attempt_count', v_row.attempt_count
            );
        END IF;

        -- Expired lease below retry ceiling -> atomic reclaim rotating claim_token,
        -- advancing claimed_at/lease_expires_at, and incrementing attempt_count.
        -- Same delivery_id and dedup_key are preserved across retries.
        v_lease_until := v_now + MAKE_INTERVAL(secs => p_lease_seconds);
        UPDATE public.alarm_deliveries
        SET
            claim_token = v_token,
            claimed_at = v_now,
            lease_expires_at = v_lease_until,
            attempt_count = attempt_count + 1
        WHERE id = v_row.id
        RETURNING * INTO v_row;

        RETURN jsonb_build_object(
            'claimed', TRUE,
            'reclaimed', TRUE,
            'outcome', 'claimed',
            'delivery_id', v_row.id,
            'dedup_key', v_row.dedup_key,
            'delivery_mode', v_row.delivery_mode,
            'status', v_row.status,
            'claim_token', v_row.claim_token,
            'claimed_at', v_row.claimed_at,
            'lease_expires_at', v_row.lease_expires_at,
            'attempt_count', v_row.attempt_count
        );
    END LOOP;

    RAISE EXCEPTION 'DELIVERY_CLAIM_CONFLICT' USING ERRCODE = 'P0001';
END;
$$;

-- ----------------------------------------------------------------------------
-- 4. Atomic Delivery Finalization RPC (service_role ONLY)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.finalize_alarm_delivery_tx(
    p_delivery_id UUID,
    p_claim_token UUID,
    p_status TEXT,
    p_fcm_message_id TEXT DEFAULT NULL,
    p_failure_code TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_msg_id TEXT := NULLIF(trim(COALESCE(p_fcm_message_id, '')), '');
    v_fail_code TEXT := NULLIF(trim(COALESCE(p_failure_code, '')), '');
    v_row public.alarm_deliveries;
BEGIN
    IF p_delivery_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_DELIVERY_ID' USING ERRCODE = 'P0001';
    END IF;
    IF p_claim_token IS NULL THEN
        RAISE EXCEPTION 'INVALID_CLAIM_TOKEN' USING ERRCODE = 'P0001';
    END IF;
    IF p_status IS NULL OR p_status NOT IN ('sent', 'mock_sent', 'failed') THEN
        RAISE EXCEPTION 'INVALID_DELIVERY_STATUS' USING ERRCODE = 'P0001';
    END IF;
    IF v_msg_id IS NOT NULL AND char_length(v_msg_id) > 256 THEN
        RAISE EXCEPTION 'INVALID_FINALIZE_ARGUMENTS' USING ERRCODE = 'P0001';
    END IF;
    IF v_fail_code IS NOT NULL AND (
        char_length(v_fail_code) > 64 OR v_fail_code !~ '^[a-z0-9_:-]+$'
    ) THEN
        RAISE EXCEPTION 'INVALID_FINALIZE_ARGUMENTS' USING ERRCODE = 'P0001';
    END IF;

    -- Explicit per-status payload contracts.
    IF p_status = 'sent' THEN
        IF v_msg_id IS NULL OR v_msg_id LIKE 'mock:%' OR v_fail_code IS NOT NULL THEN
            RAISE EXCEPTION 'INVALID_FINALIZE_ARGUMENTS' USING ERRCODE = 'P0001';
        END IF;
    ELSIF p_status = 'mock_sent' THEN
        IF v_msg_id IS NULL OR v_msg_id NOT LIKE 'mock:%' OR v_fail_code IS NOT NULL THEN
            RAISE EXCEPTION 'INVALID_FINALIZE_ARGUMENTS' USING ERRCODE = 'P0001';
        END IF;
    ELSIF p_status = 'failed' THEN
        IF v_fail_code IS NULL OR v_msg_id IS NOT NULL THEN
            RAISE EXCEPTION 'INVALID_FINALIZE_ARGUMENTS' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    SELECT * INTO v_row
    FROM public.alarm_deliveries ad
    WHERE ad.id = p_delivery_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DELIVERY_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    -- Enforce honest mock vs live mode distinction BEFORE state checks.
    IF v_row.delivery_mode = 'mock' AND p_status = 'sent' THEN
        RAISE EXCEPTION 'MOCK_DELIVERY_CANNOT_BE_MARKED_SENT' USING ERRCODE = 'P0001';
    END IF;
    IF v_row.delivery_mode = 'live' AND p_status = 'mock_sent' THEN
        RAISE EXCEPTION 'LIVE_DELIVERY_CANNOT_BE_MARKED_MOCK_SENT' USING ERRCODE = 'P0001';
    END IF;

    -- Reject finalization of any already-terminal / non-queued delivery.
    IF v_row.status <> 'queued' THEN
        RETURN jsonb_build_object(
            'finalized', FALSE,
            'outcome', 'already_terminal',
            'delivery_id', v_row.id,
            'dedup_key', v_row.dedup_key,
            'delivery_mode', v_row.delivery_mode,
            'status', v_row.status,
            'attempt_count', v_row.attempt_count
        );
    END IF;

    -- Reject stale or mismatched claim tokens.
    IF v_row.claim_token IS DISTINCT FROM p_claim_token THEN
        RETURN jsonb_build_object(
            'finalized', FALSE,
            'outcome', 'stale_claim_token',
            'delivery_id', v_row.id,
            'dedup_key', v_row.dedup_key,
            'delivery_mode', v_row.delivery_mode,
            'status', v_row.status,
            'attempt_count', v_row.attempt_count
        );
    END IF;

    IF p_status IN ('sent', 'mock_sent') THEN
        UPDATE public.alarm_deliveries
        SET
            status = p_status,
            fcm_message_id = v_msg_id,
            sent_at = v_now,
            failed_at = NULL,
            failure_code = NULL,
            claim_token = NULL,
            lease_expires_at = NULL
        WHERE id = p_delivery_id
          AND claim_token = p_claim_token
          AND status = 'queued'
        RETURNING * INTO v_row;
    ELSE
        UPDATE public.alarm_deliveries
        SET
            status = 'failed',
            failed_at = v_now,
            failure_code = v_fail_code,
            claim_token = NULL,
            lease_expires_at = NULL
        WHERE id = p_delivery_id
          AND claim_token = p_claim_token
          AND status = 'queued'
        RETURNING * INTO v_row;
    END IF;

    RETURN jsonb_build_object(
        'finalized', TRUE,
        'outcome', 'finalized',
        'delivery_id', v_row.id,
        'dedup_key', v_row.dedup_key,
        'delivery_mode', v_row.delivery_mode,
        'status', v_row.status,
        'attempt_count', v_row.attempt_count,
        'fcm_message_id', v_row.fcm_message_id,
        'failure_code', v_row.failure_code,
        'sent_at', v_row.sent_at,
        'failed_at', v_row.failed_at
    );
END;
$$;

-- ----------------------------------------------------------------------------
-- 5. Strict Least-Privilege Function Execute Grants (service_role ONLY)
-- ----------------------------------------------------------------------------
REVOKE ALL ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT)
    TO service_role;

REVOKE ALL ON FUNCTION public.claim_alarm_delivery_tx(UUID, UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.claim_alarm_delivery_tx(UUID, UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER)
    TO service_role;

REVOKE ALL ON FUNCTION public.finalize_alarm_delivery_tx(UUID, UUID, TEXT, TEXT, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.finalize_alarm_delivery_tx(UUID, UUID, TEXT, TEXT, TEXT)
    TO service_role;

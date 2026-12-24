-- ============================================================================
-- UPLIFT STAGE 6 — PHASE 1: REMOTE ALARMS, SLEEP SHIELD, ATOMIC REVOCATION,
-- TRANSACTIONAL RPCs, LEAST-PRIVILEGE RLS & REALTIME PUBLICATION
-- Migration: 20260101000003_stage6_remote_alarms.sql
--
-- Notes:
-- - Reuses Stage 3 public.remote_alarm_settings (seeded by handle_new_user()).
-- - Reuses Stage 4 public.circles, public.circle_members (share_wakeup_status),
--   public.circle_activities ('wakeup_confirmed'), public.shares_circle_with().
-- - Enforces Stage 6 one-shot remote alarms ONLY (repeat_rule IS NULL).
-- - Enforces strict '<' scheduling/expiry boundary via is_remote_alarm_schedulable().
-- - Enforces unified pending_device/scheduled -> cancel_requested handshake
--   across cancel, revoke, user_blocks, circle_members loss, and request expiry.
-- - Direct client writes are revoked on ALL alarm tables; direct client SELECT
--   is revoked on alarm_events and alarm_deliveries.
-- - public.alarms grants SELECT on explicit non-internal columns only.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Stage 6 Tables, Constraints, Indexes & updated_at Triggers
-- ----------------------------------------------------------------------------

-- 1.1 ALARM QUIET WINDOWS (recipient Sleep Shield; overnight windows supported)
CREATE TABLE public.alarm_quiet_windows (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    label TEXT,
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    days_of_week SMALLINT[] NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT alarm_quiet_windows_label_len_chk
        CHECK (label IS NULL OR char_length(trim(label)) BETWEEN 1 AND 60),
    CONSTRAINT alarm_quiet_windows_distinct_times_chk
        CHECK (start_time <> end_time),
    CONSTRAINT alarm_quiet_windows_days_chk
        CHECK (
            array_length(days_of_week, 1) BETWEEN 1 AND 7
            AND days_of_week <@ ARRAY[1, 2, 3, 4, 5, 6, 7]::SMALLINT[]
        )
);

CREATE INDEX alarm_quiet_windows_user_enabled_idx
    ON public.alarm_quiet_windows (user_id)
    WHERE enabled = TRUE;

CREATE TRIGGER alarm_quiet_windows_updated_at
    BEFORE UPDATE ON public.alarm_quiet_windows
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- 1.2 PER-CONTACT ALARM PERMISSIONS (explicit recipient pre-authorization)
CREATE TABLE public.alarm_permissions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    sender_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    allow_recurring BOOLEAN NOT NULL DEFAULT FALSE,
    daily_limit_override INTEGER
        CHECK (daily_limit_override IS NULL OR daily_limit_override >= 0),
    minimum_interval_override INTEGER
        CHECK (minimum_interval_override IS NULL OR minimum_interval_override >= 0),
    max_days_ahead_override INTEGER
        CHECK (max_days_ahead_override IS NULL OR max_days_ahead_override >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at TIMESTAMPTZ,
    UNIQUE (recipient_user_id, sender_user_id),
    CHECK (recipient_user_id <> sender_user_id)
);

CREATE INDEX alarm_permissions_recipient_active_idx
    ON public.alarm_permissions (recipient_user_id)
    WHERE enabled = TRUE AND revoked_at IS NULL;

CREATE INDEX alarm_permissions_sender_active_idx
    ON public.alarm_permissions (sender_user_id)
    WHERE enabled = TRUE AND revoked_at IS NULL;

CREATE TRIGGER alarm_permissions_updated_at
    BEFORE UPDATE ON public.alarm_permissions
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- 1.3 ALARMS (canonical Stage 6 state + monotonic state_version + migration)
CREATE TABLE public.alarms (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_type TEXT NOT NULL CHECK (alarm_type IN ('personal', 'remote')),
    requested_by_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    circle_id UUID REFERENCES public.circles(id) ON DELETE SET NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    timezone_id TEXT NOT NULL,
    label TEXT CHECK (label IS NULL OR char_length(trim(label)) <= 100),
    repeat_rule JSONB,
    confirmation_method TEXT NOT NULL DEFAULT 'maths'
        CHECK (confirmation_method IN ('maths', 'one_tap')),
    status TEXT NOT NULL DEFAULT 'pending_device'
        CHECK (status IN (
            'pending_device',
            'scheduled',
            'scheduling_failed',
            'cancel_requested',
            'cancelled',
            'triggered',
            'completed',
            'unconfirmed',
            'expired',
            'rejected'
        )),
    state_version BIGINT NOT NULL DEFAULT 1 CHECK (state_version >= 1),
    request_expires_at TIMESTAMPTZ,
    target_device_id UUID REFERENCES public.devices(id) ON DELETE RESTRICT,
    scheduled_device_id UUID REFERENCES public.devices(id) ON DELETE RESTRICT,
    device_scheduled_at TIMESTAMPTZ,
    follow_up_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_delay_minutes INTEGER
        CHECK (follow_up_delay_minutes IS NULL OR follow_up_delay_minutes > 0),
    triggered_at TIMESTAMPTZ,
    stopped_at TIMESTAMPTZ,
    confirmed_at TIMESTAMPTZ,
    cancellation_requested_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    cancelled_by_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    cancel_reason TEXT
        CHECK (cancel_reason IS NULL OR cancel_reason IN (
            'cancelled_by_sender',
            'cancelled_by_recipient',
            'request_expired',
            'permission_revoked',
            'user_blocked',
            'circle_membership_ended'
        )),
    failure_reason TEXT
        CHECK (failure_reason IS NULL OR failure_reason IN (
            'exact_alarm_denied',
            'notifications_blocked',
            'device_unregistered',
            'local_scheduler_error'
        )),
    unconfirmed_reason TEXT
        CHECK (unconfirmed_reason IS NULL OR unconfirmed_reason IN (
            'auto_silenced',
            'window_expired_local',
            'server_timeout'
        )),
    expiry_outcome TEXT
        CHECK (expiry_outcome IS NULL OR expiry_outcome IN (
            'confirmed_by_device',
            'missed_reported_by_device',
            'unconfirmed_past_scheduled_time'
        )),
    scheduling_precision TEXT
        CHECK (scheduling_precision IS NULL OR scheduling_precision IN (
            'exact',
            'inexact_fallback'
        )),
    migration_state TEXT NOT NULL DEFAULT 'none'
        CHECK (migration_state IN (
            'none',
            'awaiting_old_cancel',
            'awaiting_new_schedule'
        )),
    migration_target_device_id UUID REFERENCES public.devices(id) ON DELETE RESTRICT,
    migration_seq INTEGER NOT NULL DEFAULT 0 CHECK (migration_seq >= 0),
    idempotency_key TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT alarms_participants_chk CHECK (
        (alarm_type = 'personal' AND requested_by_user_id = recipient_user_id)
        OR
        (alarm_type = 'remote' AND requested_by_user_id <> recipient_user_id)
    ),
    -- Stage 6 invariant: one-shot remote alarms only, with non-null target_device_id & request_expires_at.
    CONSTRAINT alarms_remote_stage6_chk CHECK (
        alarm_type <> 'remote'
        OR (
            repeat_rule IS NULL
            AND target_device_id IS NOT NULL
            AND request_expires_at IS NOT NULL
        )
    ),
    CONSTRAINT alarms_scheduled_device_chk CHECK (
        status <> 'scheduled'
        OR (
            scheduled_device_id IS NOT NULL
            AND device_scheduled_at IS NOT NULL
        )
    ),
    CONSTRAINT alarms_migration_target_chk CHECK (
        migration_state = 'none'
        OR migration_target_device_id IS NOT NULL
    )
);

CREATE INDEX alarms_recipient_status_scheduled_idx
    ON public.alarms (recipient_user_id, status, scheduled_at);

CREATE INDEX alarms_sender_created_idx
    ON public.alarms (requested_by_user_id, created_at DESC, id DESC);

CREATE INDEX alarms_recipient_created_idx
    ON public.alarms (recipient_user_id, created_at DESC, id DESC);

CREATE INDEX alarms_pending_expiry_idx
    ON public.alarms (request_expires_at)
    WHERE status = 'pending_device';

CREATE INDEX alarms_cancel_requested_scheduled_idx
    ON public.alarms (scheduled_at)
    WHERE status = 'cancel_requested';

CREATE UNIQUE INDEX alarms_idempotency_idx
    ON public.alarms (requested_by_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE TRIGGER alarms_updated_at
    BEFORE UPDATE ON public.alarms
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

ALTER TABLE public.alarms REPLICA IDENTITY FULL;

-- 1.4 ALARM DELIVERIES (internal FCM dispatch diagnostics only — zero client access)
CREATE TABLE public.alarm_deliveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL REFERENCES public.alarms(id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE RESTRICT,
    delivery_type TEXT NOT NULL
        CHECK (delivery_type IN ('schedule_request', 'cancel_request', 'migration_release')),
    status TEXT NOT NULL DEFAULT 'queued'
        CHECK (status IN (
            'queued',
            'sent',
            'received',
            'scheduled',
            'failed',
            'cancel_requested',
            'cancelled'
        )),
    fcm_message_id TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    sent_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ,
    scheduled_at TIMESTAMPTZ,
    failed_at TIMESTAMPTZ,
    failure_code TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX alarm_deliveries_alarm_created_idx
    ON public.alarm_deliveries (alarm_id, created_at DESC);

CREATE INDEX alarm_deliveries_device_status_idx
    ON public.alarm_deliveries (device_id, status);

-- 1.5 ALARM FOLLOW-UPS (recipient follow-up occurrences)
CREATE TABLE public.alarm_followups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL UNIQUE REFERENCES public.alarms(id) ON DELETE CASCADE,
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    status TEXT NOT NULL DEFAULT 'scheduled'
        CHECK (status IN ('scheduled', 'cancelled', 'triggered', 'completed', 'expired')),
    triggered_at TIMESTAMPTZ,
    confirmed_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX alarm_followups_recipient_status_idx
    ON public.alarm_followups (recipient_user_id, status);

-- 1.6 ALARM EVENTS (append-only audit trail; occurrence-aware deduplication)
CREATE TABLE public.alarm_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL REFERENCES public.alarms(id) ON DELETE CASCADE,
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    occurrence_key TEXT NOT NULL DEFAULT 'alarm',
    event_type TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX alarm_events_alarm_created_idx
    ON public.alarm_events (alarm_id, created_at ASC, id ASC);

CREATE UNIQUE INDEX alarm_events_dedup_idx
    ON public.alarm_events (alarm_id, occurrence_key, event_type);

-- ----------------------------------------------------------------------------
-- 2. Pure Helpers: Strict '<' Scheduling Boundary & Quiet Windows
-- ----------------------------------------------------------------------------

-- Standardized strict '<' boundary used identically by request, confirm, retry,
-- reconcile, and batch expiry RPCs.
CREATE OR REPLACE FUNCTION public.is_remote_alarm_schedulable(
    p_now TIMESTAMPTZ,
    p_scheduled_at TIMESTAMPTZ,
    p_request_expires_at TIMESTAMPTZ
)
RETURNS BOOLEAN
LANGUAGE SQL
IMMUTABLE
SET search_path = ''
AS $$
    SELECT p_now IS NOT NULL
       AND p_scheduled_at IS NOT NULL
       AND p_request_expires_at IS NOT NULL
       AND p_now < p_request_expires_at
       AND p_now < (p_scheduled_at - INTERVAL '2 minutes');
$$;

REVOKE ALL ON FUNCTION public.is_remote_alarm_schedulable(TIMESTAMPTZ, TIMESTAMPTZ, TIMESTAMPTZ)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.is_remote_alarm_schedulable(TIMESTAMPTZ, TIMESTAMPTZ, TIMESTAMPTZ)
    TO service_role;

-- Internal helper: validate IANA timezone against pg_timezone_names.
CREATE OR REPLACE FUNCTION public.resolve_valid_timezone(
    p_tz TEXT,
    p_fallback TEXT DEFAULT 'UTC'
)
RETURNS TEXT
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT COALESCE(
        (SELECT n.name FROM pg_catalog.pg_timezone_names n WHERE n.name = p_tz LIMIT 1),
        (SELECT n.name FROM pg_catalog.pg_timezone_names n WHERE n.name = p_fallback LIMIT 1),
        'UTC'
    );
$$;

REVOKE ALL ON FUNCTION public.resolve_valid_timezone(TEXT, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.resolve_valid_timezone(TEXT, TEXT)
    TO service_role;

-- Evaluates enabled quiet windows in the RECIPIENT's timezone (never sender's).
-- Handles both same-day windows (start < end) and overnight wrap windows (start > end).
CREATE OR REPLACE FUNCTION public.is_in_alarm_quiet_window(
    p_user_id UUID,
    p_scheduled_at TIMESTAMPTZ,
    p_fallback_tz TEXT DEFAULT 'UTC'
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_user_tz TEXT;
    v_tz TEXT;
    v_local_ts TIMESTAMP;
    v_local_time TIME;
    v_today_dow SMALLINT;
    v_yesterday_dow SMALLINT;
BEGIN
    SELECT us.timezone_id
    INTO v_user_tz
    FROM public.user_settings us
    WHERE us.user_id = p_user_id;

    v_tz := public.resolve_valid_timezone(COALESCE(v_user_tz, p_fallback_tz), 'UTC');
    v_local_ts := p_scheduled_at AT TIME ZONE v_tz;
    v_local_time := v_local_ts::TIME;
    v_today_dow := EXTRACT(ISODOW FROM v_local_ts)::SMALLINT;
    v_yesterday_dow := EXTRACT(ISODOW FROM (v_local_ts - INTERVAL '1 day'))::SMALLINT;

    RETURN EXISTS (
        SELECT 1
        FROM public.alarm_quiet_windows qw
        WHERE qw.user_id = p_user_id
          AND qw.enabled = TRUE
          AND (
              (
                  qw.start_time < qw.end_time
                  AND v_today_dow = ANY(qw.days_of_week)
                  AND v_local_time >= qw.start_time
                  AND v_local_time < qw.end_time
              )
              OR
              (
                  qw.start_time > qw.end_time
                  AND (
                      (v_today_dow = ANY(qw.days_of_week) AND v_local_time >= qw.start_time)
                      OR
                      (v_yesterday_dow = ANY(qw.days_of_week) AND v_local_time < qw.end_time)
                  )
              )
          )
    );
END;
$$;

REVOKE ALL ON FUNCTION public.is_in_alarm_quiet_window(UUID, TIMESTAMPTZ, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.is_in_alarm_quiet_window(UUID, TIMESTAMPTZ, TEXT)
    TO service_role;

-- Internal helper: insert deduplicated alarm_events row (no-op on duplicate occurrence_key + event_type).
CREATE OR REPLACE FUNCTION public.insert_alarm_event_safe(
    p_alarm_id UUID,
    p_actor_user_id UUID,
    p_device_id UUID,
    p_occurrence_key TEXT,
    p_event_type TEXT,
    p_metadata JSONB DEFAULT '{}'::JSONB
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    INSERT INTO public.alarm_events (
        alarm_id,
        actor_user_id,
        device_id,
        occurrence_key,
        event_type,
        metadata
    )
    VALUES (
        p_alarm_id,
        p_actor_user_id,
        p_device_id,
        COALESCE(NULLIF(p_occurrence_key, ''), 'alarm'),
        p_event_type,
        COALESCE(p_metadata, '{}'::JSONB)
    )
    ON CONFLICT (alarm_id, occurrence_key, event_type) DO NOTHING;
END;
$$;

REVOKE ALL ON FUNCTION public.insert_alarm_event_safe(UUID, UUID, UUID, TEXT, TEXT, JSONB)
    FROM PUBLIC, anon, authenticated;

-- ----------------------------------------------------------------------------
-- 3. Atomic Revocation Triggers
-- Locking hierarchy (strictly deadlock-free across all RPCs & triggers):
--   Level 1: pg_advisory_xact_lock('remote_alarm_recipient:' || uid) in ASC UUID order
--   Level 2: public.alarms rows in ORDER BY id ASC FOR UPDATE
-- ----------------------------------------------------------------------------

-- 3.1 AFTER INSERT ON public.user_blocks
CREATE OR REPLACE FUNCTION public.handle_user_block_remote_alarms()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_lock_uid UUID;
    v_alarm RECORD;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    -- Level 1: Lock both users in deterministic ascending UUID order.
    FOR v_lock_uid IN
        SELECT u.uid
        FROM (VALUES (NEW.blocker_user_id), (NEW.blocked_user_id)) AS u(uid)
        ORDER BY u.uid ASC
    LOOP
        PERFORM pg_advisory_xact_lock(
            hashtextextended('remote_alarm_recipient:' || v_lock_uid::TEXT, 0)
        );
    END LOOP;

    -- Atomically revoke mutual alarm_permissions.
    UPDATE public.alarm_permissions ap
    SET
        enabled = FALSE,
        revoked_at = COALESCE(ap.revoked_at, v_now)
    WHERE (
        (ap.recipient_user_id = NEW.blocker_user_id AND ap.sender_user_id = NEW.blocked_user_id)
        OR
        (ap.recipient_user_id = NEW.blocked_user_id AND ap.sender_user_id = NEW.blocker_user_id)
    )
      AND (ap.enabled = TRUE OR ap.revoked_at IS NULL);

    -- Level 2: Transition BOTH pending_device AND scheduled alarms to cancel_requested.
    FOR v_alarm IN
        SELECT a.id, a.scheduled_device_id, a.target_device_id
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.status IN ('pending_device', 'scheduled')
          AND (
              (a.recipient_user_id = NEW.blocker_user_id AND a.requested_by_user_id = NEW.blocked_user_id)
              OR
              (a.recipient_user_id = NEW.blocked_user_id AND a.requested_by_user_id = NEW.blocker_user_id)
          )
        ORDER BY a.id ASC
        FOR UPDATE
    LOOP
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancelled_by_user_id = NEW.blocker_user_id,
            cancel_reason = 'user_blocked',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NEW.blocker_user_id,
            COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
            'alarm',
            'cancel_requested',
            jsonb_build_object('reason', 'user_blocked')
        );
    END LOOP;

    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.handle_user_block_remote_alarms()
    FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS on_user_block_revoke_remote_alarms ON public.user_blocks;
CREATE TRIGGER on_user_block_revoke_remote_alarms
    AFTER INSERT ON public.user_blocks
    FOR EACH ROW EXECUTE FUNCTION public.handle_user_block_remote_alarms();

-- 3.2 AFTER DELETE ON public.circle_members
-- If OLD.user_id no longer shares ANY Circle with a peer, atomically revoke mutual
-- alarm_permissions and transition pending_device/scheduled alarms to cancel_requested.
CREATE OR REPLACE FUNCTION public.handle_circle_member_deleted_remote_alarms()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_other_ids UUID[];
    v_lock_uid UUID;
    v_other_id UUID;
    v_alarm RECORD;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    SELECT COALESCE(ARRAY_AGG(DISTINCT peer.other_id ORDER BY peer.other_id), ARRAY[]::UUID[])
    INTO v_other_ids
    FROM (
        SELECT CASE
            WHEN ap.recipient_user_id = OLD.user_id THEN ap.sender_user_id
            ELSE ap.recipient_user_id
        END AS other_id
        FROM public.alarm_permissions ap
        WHERE (ap.recipient_user_id = OLD.user_id OR ap.sender_user_id = OLD.user_id)
          AND ap.enabled = TRUE
          AND ap.revoked_at IS NULL
        UNION
        SELECT CASE
            WHEN a.recipient_user_id = OLD.user_id THEN a.requested_by_user_id
            ELSE a.recipient_user_id
        END AS other_id
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.status IN ('pending_device', 'scheduled')
          AND (a.recipient_user_id = OLD.user_id OR a.requested_by_user_id = OLD.user_id)
    ) AS peer
    WHERE peer.other_id IS NOT NULL
      AND peer.other_id <> OLD.user_id
      AND NOT EXISTS (
          SELECT 1
          FROM public.circle_members cm1
          INNER JOIN public.circle_members cm2
              ON cm2.circle_id = cm1.circle_id
          WHERE cm1.user_id = OLD.user_id
            AND cm2.user_id = peer.other_id
      );

    IF array_length(v_other_ids, 1) IS NULL THEN
        RETURN OLD;
    END IF;

    -- Level 1: Lock OLD.user_id and all affected peers in deterministic ascending UUID order.
    FOR v_lock_uid IN
        SELECT DISTINCT u.uid
        FROM UNNEST(array_append(v_other_ids, OLD.user_id)) AS u(uid)
        ORDER BY u.uid ASC
    LOOP
        PERFORM pg_advisory_xact_lock(
            hashtextextended('remote_alarm_recipient:' || v_lock_uid::TEXT, 0)
        );
    END LOOP;

    -- Re-verify under lock that no shared Circle remains (protects against concurrent invite join).
    FOREACH v_other_id IN ARRAY v_other_ids LOOP
        IF EXISTS (
            SELECT 1
            FROM public.circle_members cm1
            INNER JOIN public.circle_members cm2
                ON cm2.circle_id = cm1.circle_id
            WHERE cm1.user_id = OLD.user_id
              AND cm2.user_id = v_other_id
        ) THEN
            CONTINUE;
        END IF;

        UPDATE public.alarm_permissions ap
        SET
            enabled = FALSE,
            revoked_at = COALESCE(ap.revoked_at, v_now)
        WHERE (
            (ap.recipient_user_id = OLD.user_id AND ap.sender_user_id = v_other_id)
            OR
            (ap.recipient_user_id = v_other_id AND ap.sender_user_id = OLD.user_id)
        )
          AND (ap.enabled = TRUE OR ap.revoked_at IS NULL);

        -- Level 2: Transition pending_device AND scheduled alarms to cancel_requested.
        FOR v_alarm IN
            SELECT a.id, a.scheduled_device_id, a.target_device_id
            FROM public.alarms a
            WHERE a.alarm_type = 'remote'
              AND a.status IN ('pending_device', 'scheduled')
              AND (
                  (a.recipient_user_id = OLD.user_id AND a.requested_by_user_id = v_other_id)
                  OR
                  (a.recipient_user_id = v_other_id AND a.requested_by_user_id = OLD.user_id)
              )
            ORDER BY a.id ASC
            FOR UPDATE
        LOOP
            UPDATE public.alarms
            SET
                status = 'cancel_requested',
                cancellation_requested_at = v_now,
                cancelled_by_user_id = NULL,
                cancel_reason = 'circle_membership_ended',
                migration_state = 'none',
                migration_target_device_id = NULL,
                state_version = state_version + 1
            WHERE id = v_alarm.id;

            PERFORM public.insert_alarm_event_safe(
                v_alarm.id,
                NULL,
                COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
                'alarm',
                'cancel_requested',
                jsonb_build_object('reason', 'circle_membership_ended')
            );
        END LOOP;
    END LOOP;

    RETURN OLD;
END;
$$;

REVOKE ALL ON FUNCTION public.handle_circle_member_deleted_remote_alarms()
    FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS on_circle_member_deleted_check_alarm_permissions ON public.circle_members;
CREATE TRIGGER on_circle_member_deleted_check_alarm_permissions
    AFTER DELETE ON public.circle_members
    FOR EACH ROW EXECUTE FUNCTION public.handle_circle_member_deleted_remote_alarms();

-- ----------------------------------------------------------------------------
-- 4. Server-Only Transactional RPCs (service_role ONLY)
-- ----------------------------------------------------------------------------

-- 4.1 Batch / lazy stale alarm state transitions
CREATE OR REPLACE FUNCTION public.expire_stale_remote_alarms(
    p_recipient_id UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm RECORD;
    v_cancel_targets JSONB := '[]'::JSONB;
    v_expired_count INTEGER := 0;
    v_unconfirmed_count INTEGER := 0;
    v_expiry_cancel_count INTEGER := 0;
BEGIN
    -- 1. Unconfirmed pending_device past strict '<' boundary -> cancel_requested (request_expired).
    FOR v_alarm IN
        SELECT a.id, a.target_device_id, d.fcm_token
        FROM public.alarms a
        LEFT JOIN public.devices d
            ON d.id = a.target_device_id AND d.revoked_at IS NULL
        WHERE a.alarm_type = 'remote'
          AND a.status = 'pending_device'
          AND (p_recipient_id IS NULL OR a.recipient_user_id = p_recipient_id)
          AND NOT public.is_remote_alarm_schedulable(v_now, a.scheduled_at, a.request_expires_at)
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancel_reason = 'request_expired',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NULL,
            v_alarm.target_device_id,
            'alarm',
            'expiry_cancel_requested',
            jsonb_build_object('reason', 'request_expired')
        );

        v_expiry_cancel_count := v_expiry_cancel_count + 1;
        IF v_alarm.target_device_id IS NOT NULL THEN
            v_cancel_targets := v_cancel_targets || jsonb_build_array(
                jsonb_build_object(
                    'alarm_id', v_alarm.id,
                    'device_id', v_alarm.target_device_id,
                    'fcm_token', v_alarm.fcm_token,
                    'reason', 'request_expired'
                )
            );
        END IF;
    END LOOP;

    -- 2. scheduled / cancel_requested past scheduled_at + 15m -> expired (unconfirmed_past_scheduled_time).
    FOR v_alarm IN
        SELECT a.id, a.scheduled_device_id, a.target_device_id, a.status, a.cancel_reason
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.status IN ('scheduled', 'cancel_requested')
          AND (p_recipient_id IS NULL OR a.recipient_user_id = p_recipient_id)
          AND v_now > (a.scheduled_at + INTERVAL '15 minutes')
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        UPDATE public.alarms
        SET
            status = 'expired',
            expiry_outcome = 'unconfirmed_past_scheduled_time',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NULL,
            COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
            'alarm',
            'expired',
            jsonb_build_object(
                'expiry_outcome', 'unconfirmed_past_scheduled_time',
                'prior_status', v_alarm.status,
                'cancel_reason', v_alarm.cancel_reason
            )
        );

        v_expired_count := v_expired_count + 1;
    END LOOP;

    -- 3. triggered past triggered_at + 20m (15m window + 5m sync grace) -> unconfirmed (server_timeout).
    FOR v_alarm IN
        SELECT a.id, a.scheduled_device_id, a.scheduled_at
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.status = 'triggered'
          AND (p_recipient_id IS NULL OR a.recipient_user_id = p_recipient_id)
          AND a.triggered_at IS NOT NULL
          AND v_now > (a.triggered_at + INTERVAL '20 minutes')
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        UPDATE public.alarms
        SET
            status = 'unconfirmed',
            unconfirmed_reason = 'server_timeout',
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NULL,
            v_alarm.scheduled_device_id,
            'primary:' || (FLOOR(EXTRACT(EPOCH FROM v_alarm.scheduled_at) * 1000))::BIGINT::TEXT,
            'unconfirmed',
            jsonb_build_object('reason', 'server_timeout')
        );

        v_unconfirmed_count := v_unconfirmed_count + 1;
    END LOOP;

    RETURN jsonb_build_object(
        'expiry_cancel_requested_count', v_expiry_cancel_count,
        'expired_count', v_expired_count,
        'unconfirmed_count', v_unconfirmed_count,
        'cancel_targets', v_cancel_targets
    );
END;
$$;

-- 4.2 Sleep Shield Settings & Quiet Window RPCs
CREATE OR REPLACE FUNCTION public.update_remote_alarm_settings_tx(
    p_user_id UUID,
    p_remote_alarms_enabled BOOLEAN,
    p_daily_limit INTEGER,
    p_minimum_interval_minutes INTEGER,
    p_max_days_ahead INTEGER,
    p_follow_up_enabled BOOLEAN,
    p_follow_up_delay_minutes INTEGER,
    p_confirmation_method TEXT
)
RETURNS public.remote_alarm_settings
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_row public.remote_alarm_settings;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;
    IF p_daily_limit IS NULL OR p_daily_limit < 0 OR p_daily_limit > 20 THEN
        RAISE EXCEPTION 'INVALID_LIMIT' USING ERRCODE = 'P0001';
    END IF;
    IF p_minimum_interval_minutes IS NULL OR p_minimum_interval_minutes < 0 OR p_minimum_interval_minutes > 1440 THEN
        RAISE EXCEPTION 'INVALID_INTERVAL' USING ERRCODE = 'P0001';
    END IF;
    IF p_max_days_ahead IS NULL OR p_max_days_ahead < 0 OR p_max_days_ahead > 30 THEN
        RAISE EXCEPTION 'INVALID_HORIZON' USING ERRCODE = 'P0001';
    END IF;
    IF p_confirmation_method NOT IN ('maths', 'one_tap') THEN
        RAISE EXCEPTION 'INVALID_CONFIRMATION_METHOD' USING ERRCODE = 'P0001';
    END IF;
    IF p_follow_up_enabled AND (p_follow_up_delay_minutes IS NULL OR p_follow_up_delay_minutes < 1 OR p_follow_up_delay_minutes > 60) THEN
        RAISE EXCEPTION 'INVALID_FOLLOW_UP_DELAY' USING ERRCODE = 'P0001';
    END IF;

    -- Stage 6 keeps allow_recurring FALSE regardless of client input.
    INSERT INTO public.remote_alarm_settings (
        user_id,
        remote_alarms_enabled,
        daily_limit,
        minimum_interval_minutes,
        max_days_ahead,
        allow_recurring,
        follow_up_enabled,
        follow_up_delay_minutes,
        confirmation_method
    )
    VALUES (
        p_user_id,
        COALESCE(p_remote_alarms_enabled, TRUE),
        p_daily_limit,
        p_minimum_interval_minutes,
        p_max_days_ahead,
        FALSE,
        COALESCE(p_follow_up_enabled, FALSE),
        CASE WHEN p_follow_up_enabled THEN p_follow_up_delay_minutes ELSE NULL END,
        p_confirmation_method
    )
    ON CONFLICT (user_id) DO UPDATE SET
        remote_alarms_enabled = EXCLUDED.remote_alarms_enabled,
        daily_limit = EXCLUDED.daily_limit,
        minimum_interval_minutes = EXCLUDED.minimum_interval_minutes,
        max_days_ahead = EXCLUDED.max_days_ahead,
        allow_recurring = FALSE,
        follow_up_enabled = EXCLUDED.follow_up_enabled,
        follow_up_delay_minutes = EXCLUDED.follow_up_delay_minutes,
        confirmation_method = EXCLUDED.confirmation_method
    RETURNING * INTO v_row;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (p_user_id, 'sleep_shield_updated', 'remote_alarm_settings', p_user_id, '{}'::JSONB);

    RETURN v_row;
END;
$$;

CREATE OR REPLACE FUNCTION public.upsert_alarm_quiet_window_tx(
    p_user_id UUID,
    p_window_id UUID,
    p_label TEXT,
    p_start_time TIME,
    p_end_time TIME,
    p_days_of_week SMALLINT[],
    p_enabled BOOLEAN DEFAULT TRUE,
    p_max_windows INTEGER DEFAULT 5
)
RETURNS public.alarm_quiet_windows
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_row public.alarm_quiet_windows;
    v_count INTEGER;
    v_label TEXT := NULLIF(trim(COALESCE(p_label, '')), '');
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;
    IF p_start_time IS NULL OR p_end_time IS NULL OR p_start_time = p_end_time THEN
        RAISE EXCEPTION 'INVALID_QUIET_WINDOW' USING ERRCODE = 'P0001';
    END IF;
    IF p_days_of_week IS NULL OR array_length(p_days_of_week, 1) IS NULL
       OR NOT (p_days_of_week <@ ARRAY[1, 2, 3, 4, 5, 6, 7]::SMALLINT[]) THEN
        RAISE EXCEPTION 'INVALID_QUIET_WINDOW_DAYS' USING ERRCODE = 'P0001';
    END IF;
    IF v_label IS NOT NULL AND char_length(v_label) > 60 THEN
        RAISE EXCEPTION 'INVALID_QUIET_WINDOW_LABEL' USING ERRCODE = 'P0001';
    END IF;

    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_user_id::TEXT, 0)
    );

    IF p_window_id IS NOT NULL THEN
        UPDATE public.alarm_quiet_windows
        SET
            label = v_label,
            start_time = p_start_time,
            end_time = p_end_time,
            days_of_week = p_days_of_week,
            enabled = COALESCE(p_enabled, TRUE)
        WHERE id = p_window_id
          AND user_id = p_user_id
        RETURNING * INTO v_row;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'QUIET_WINDOW_NOT_FOUND' USING ERRCODE = 'P0001';
        END IF;
    ELSE
        SELECT COUNT(*) INTO v_count
        FROM public.alarm_quiet_windows
        WHERE user_id = p_user_id;

        IF v_count >= p_max_windows THEN
            RAISE EXCEPTION 'QUIET_WINDOW_LIMIT_REACHED' USING ERRCODE = 'P0001';
        END IF;

        INSERT INTO public.alarm_quiet_windows (
            user_id, label, start_time, end_time, days_of_week, enabled
        )
        VALUES (
            p_user_id, v_label, p_start_time, p_end_time, p_days_of_week, COALESCE(p_enabled, TRUE)
        )
        RETURNING * INTO v_row;
    END IF;

    RETURN v_row;
END;
$$;

CREATE OR REPLACE FUNCTION public.delete_alarm_quiet_window_tx(
    p_user_id UUID,
    p_window_id UUID
)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_deleted INTEGER;
BEGIN
    DELETE FROM public.alarm_quiet_windows
    WHERE id = p_window_id
      AND user_id = p_user_id;
    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted > 0;
END;
$$;

-- 4.3 Alarm Permissions RPCs
CREATE OR REPLACE FUNCTION public.upsert_alarm_permission_tx(
    p_recipient_id UUID,
    p_sender_id UUID,
    p_enabled BOOLEAN,
    p_daily_limit_override INTEGER DEFAULT NULL,
    p_minimum_interval_override INTEGER DEFAULT NULL,
    p_max_days_ahead_override INTEGER DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_perm public.alarm_permissions;
    v_now TIMESTAMPTZ := clock_timestamp();
    v_cancel_targets JSONB := '[]'::JSONB;
    v_alarm RECORD;
BEGIN
    IF p_recipient_id IS NULL OR p_sender_id IS NULL OR p_recipient_id = p_sender_id THEN
        RAISE EXCEPTION 'INVALID_PERMISSION_TARGET' USING ERRCODE = 'P0001';
    END IF;
    IF (p_daily_limit_override IS NOT NULL AND p_daily_limit_override < 0)
       OR (p_minimum_interval_override IS NOT NULL AND p_minimum_interval_override < 0)
       OR (p_max_days_ahead_override IS NOT NULL AND p_max_days_ahead_override < 0) THEN
        RAISE EXCEPTION 'INVALID_LIMIT' USING ERRCODE = 'P0001';
    END IF;

    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_recipient_id::TEXT, 0)
    );

    -- When enabling permission, require shared Circle and no bidirectional block.
    IF p_enabled IS TRUE THEN
        IF EXISTS (
            SELECT 1 FROM public.user_blocks ub
            WHERE (ub.blocker_user_id = p_recipient_id AND ub.blocked_user_id = p_sender_id)
               OR (ub.blocker_user_id = p_sender_id AND ub.blocked_user_id = p_recipient_id)
        ) THEN
            RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
        END IF;

        IF NOT EXISTS (
            SELECT 1
            FROM public.circle_members cm1
            INNER JOIN public.circle_members cm2 ON cm2.circle_id = cm1.circle_id
            WHERE cm1.user_id = p_recipient_id
              AND cm2.user_id = p_sender_id
        ) THEN
            RAISE EXCEPTION 'CIRCLE_RELATIONSHIP_REQUIRED' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    -- Stage 6 keeps allow_recurring FALSE.
    INSERT INTO public.alarm_permissions (
        recipient_user_id,
        sender_user_id,
        enabled,
        allow_recurring,
        daily_limit_override,
        minimum_interval_override,
        max_days_ahead_override,
        revoked_at
    )
    VALUES (
        p_recipient_id,
        p_sender_id,
        COALESCE(p_enabled, FALSE),
        FALSE,
        p_daily_limit_override,
        p_minimum_interval_override,
        p_max_days_ahead_override,
        CASE WHEN p_enabled IS TRUE THEN NULL ELSE v_now END
    )
    ON CONFLICT (recipient_user_id, sender_user_id) DO UPDATE SET
        enabled = EXCLUDED.enabled,
        allow_recurring = FALSE,
        daily_limit_override = EXCLUDED.daily_limit_override,
        minimum_interval_override = EXCLUDED.minimum_interval_override,
        max_days_ahead_override = EXCLUDED.max_days_ahead_override,
        revoked_at = CASE WHEN EXCLUDED.enabled THEN NULL ELSE COALESCE(public.alarm_permissions.revoked_at, v_now) END
    RETURNING * INTO v_perm;

    -- If disabled via update, atomically transition active alarms to cancel_requested.
    IF NOT v_perm.enabled THEN
        FOR v_alarm IN
            SELECT a.id, a.scheduled_device_id, a.target_device_id, d.fcm_token
            FROM public.alarms a
            LEFT JOIN public.devices d
                ON d.id = COALESCE(a.scheduled_device_id, a.target_device_id) AND d.revoked_at IS NULL
            WHERE a.alarm_type = 'remote'
              AND a.recipient_user_id = p_recipient_id
              AND a.requested_by_user_id = p_sender_id
              AND a.status IN ('pending_device', 'scheduled')
            ORDER BY a.id ASC
            FOR UPDATE OF a
        LOOP
            UPDATE public.alarms
            SET
                status = 'cancel_requested',
                cancellation_requested_at = v_now,
                cancelled_by_user_id = p_recipient_id,
                cancel_reason = 'permission_revoked',
                migration_state = 'none',
                migration_target_device_id = NULL,
                state_version = state_version + 1
            WHERE id = v_alarm.id;

            PERFORM public.insert_alarm_event_safe(
                v_alarm.id,
                p_recipient_id,
                COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
                'alarm',
                'cancel_requested',
                jsonb_build_object('reason', 'permission_revoked')
            );

            v_cancel_targets := v_cancel_targets || jsonb_build_array(
                jsonb_build_object(
                    'alarm_id', v_alarm.id,
                    'device_id', COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
                    'fcm_token', v_alarm.fcm_token,
                    'reason', 'permission_revoked'
                )
            );
        END LOOP;
    END IF;

    INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_recipient_id,
        p_sender_id,
        CASE WHEN v_perm.enabled THEN 'alarm_permission_granted' ELSE 'alarm_permission_disabled' END,
        'alarm_permission',
        v_perm.id,
        '{}'::JSONB
    );

    RETURN jsonb_build_object(
        'permission', to_jsonb(v_perm),
        'cancel_targets', v_cancel_targets
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.revoke_alarm_permission_tx(
    p_recipient_id UUID,
    p_sender_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm RECORD;
    v_cancel_targets JSONB := '[]'::JSONB;
    v_perm_id UUID;
BEGIN
    IF p_recipient_id IS NULL OR p_sender_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_PERMISSION_TARGET' USING ERRCODE = 'P0001';
    END IF;

    -- Level 1: Recipient advisory lock
    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_recipient_id::TEXT, 0)
    );

    UPDATE public.alarm_permissions
    SET
        enabled = FALSE,
        revoked_at = COALESCE(revoked_at, v_now)
    WHERE recipient_user_id = p_recipient_id
      AND sender_user_id = p_sender_id
    RETURNING id INTO v_perm_id;

    -- Level 2: Transition BOTH pending_device AND scheduled alarms to cancel_requested.
    FOR v_alarm IN
        SELECT a.id, a.scheduled_device_id, a.target_device_id, d.fcm_token
        FROM public.alarms a
        LEFT JOIN public.devices d
            ON d.id = COALESCE(a.scheduled_device_id, a.target_device_id) AND d.revoked_at IS NULL
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_recipient_id
          AND a.requested_by_user_id = p_sender_id
          AND a.status IN ('pending_device', 'scheduled')
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancelled_by_user_id = p_recipient_id,
            cancel_reason = 'permission_revoked',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            p_recipient_id,
            COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
            'alarm',
            'cancel_requested',
            jsonb_build_object('reason', 'permission_revoked')
        );

        v_cancel_targets := v_cancel_targets || jsonb_build_array(
            jsonb_build_object(
                'alarm_id', v_alarm.id,
                'device_id', COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id),
                'fcm_token', v_alarm.fcm_token,
                'reason', 'permission_revoked'
            )
        );
    END LOOP;

    INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_recipient_id,
        p_sender_id,
        'alarm_permission_revoked',
        'alarm_permission',
        v_perm_id,
        jsonb_build_object('affected_alarms', jsonb_array_length(v_cancel_targets))
    );

    RETURN jsonb_build_object(
        'revoked', v_perm_id IS NOT NULL,
        'cancel_targets', v_cancel_targets
    );
END;
$$;

-- Minimal non-enumerating sender eligibility check (never exposes limits, quiet hours, or block status).
CREATE OR REPLACE FUNCTION public.check_remote_alarm_eligibility_tx(
    p_sender_id UUID,
    p_recipient_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_settings public.remote_alarm_settings;
    v_perm public.alarm_permissions;
    v_has_primary_device BOOLEAN;
    v_effective_days INTEGER;
BEGIN
    IF p_sender_id IS NULL OR p_recipient_id IS NULL OR p_sender_id = p_recipient_id THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.user_blocks ub
        WHERE (ub.blocker_user_id = p_sender_id AND ub.blocked_user_id = p_recipient_id)
           OR (ub.blocker_user_id = p_recipient_id AND ub.blocked_user_id = p_sender_id)
    ) THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM public.circle_members cm1
        INNER JOIN public.circle_members cm2 ON cm2.circle_id = cm1.circle_id
        WHERE cm1.user_id = p_sender_id AND cm2.user_id = p_recipient_id
    ) THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    SELECT * INTO v_settings FROM public.remote_alarm_settings WHERE user_id = p_recipient_id;
    IF NOT FOUND OR NOT v_settings.remote_alarms_enabled THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    SELECT * INTO v_perm
    FROM public.alarm_permissions ap
    WHERE ap.recipient_user_id = p_recipient_id
      AND ap.sender_user_id = p_sender_id
      AND ap.enabled = TRUE
      AND ap.revoked_at IS NULL;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.user_id = p_recipient_id
          AND d.revoked_at IS NULL
          AND d.is_primary_alarm_device = TRUE
    ) INTO v_has_primary_device;

    IF NOT v_has_primary_device THEN
        RETURN jsonb_build_object('can_request', FALSE, 'allow_recurring', FALSE, 'max_days_ahead', NULL);
    END IF;

    v_effective_days := LEAST(
        v_settings.max_days_ahead,
        COALESCE(v_perm.max_days_ahead_override, v_settings.max_days_ahead)
    );

    -- Stage 6 one-shot only: allow_recurring always returns FALSE.
    RETURN jsonb_build_object(
        'can_request', TRUE,
        'allow_recurring', FALSE,
        'max_days_ahead', v_effective_days
    );
END;
$$;

-- 4.4 Core Remote Alarm Creation RPC (Sleep Shield + advisory lock + idempotency)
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

    INSERT INTO public.alarm_deliveries (alarm_id, device_id, delivery_type, status)
    VALUES (v_alarm.id, v_primary_device.id, 'schedule_request', 'queued')
    RETURNING id INTO v_delivery_id;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_sender_id,
        v_primary_device.id,
        'alarm',
        'requested',
        jsonb_build_object('scheduled_at', v_alarm.scheduled_at)
    );

    -- Public response omits device IDs & FCM token; internal dispatch fields returned under _internal.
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
        '_target_device_id', v_primary_device.id,
        '_target_fcm_token', v_primary_device.fcm_token,
        '_recipient_user_id', p_recipient_id
    );
END;
$$;

-- 4.5 Device Scheduling Confirmation (strict '<' boundary, atomic lazy expiry, idempotent replay)
CREATE OR REPLACE FUNCTION public.confirm_alarm_scheduled_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID,
    p_precision TEXT DEFAULT 'exact'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_device public.devices;
    v_expected_device UUID;
    v_still_authorized BOOLEAN;
BEGIN
    IF p_precision <> 'exact' THEN
        RAISE EXCEPTION 'EXACT_ALARM_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_recipient_id
      AND d.revoked_at IS NULL;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    -- Idempotent replay when already scheduled for the SAME device.
    IF v_alarm.status = 'scheduled' AND v_alarm.scheduled_device_id = p_device_id THEN
        RETURN jsonb_build_object(
            'outcome', 'scheduled',
            'status', 'scheduled',
            'already_confirmed', TRUE,
            'must_cancel_local', FALSE,
            'state_version', v_alarm.state_version,
            'scheduled_at', v_alarm.scheduled_at
        );
    END IF;

    -- In-flight race: cancel/revoke/block/expiry won while confirm_scheduled was in transit.
    IF v_alarm.status = 'cancel_requested' THEN
        RETURN jsonb_build_object(
            'outcome', 'cancel_requested',
            'status', 'cancel_requested',
            'must_cancel_local', TRUE,
            'reason', COALESCE(v_alarm.cancel_reason, 'cancelled'),
            'state_version', v_alarm.state_version
        );
    END IF;

    -- Already terminal or owned by a different device.
    IF v_alarm.status <> 'pending_device' THEN
        RETURN jsonb_build_object(
            'outcome', 'terminal',
            'status', v_alarm.status,
            'must_cancel_local', TRUE,
            'expiry_outcome', v_alarm.expiry_outcome,
            'state_version', v_alarm.state_version
        );
    END IF;

    v_expected_device := COALESCE(v_alarm.migration_target_device_id, v_alarm.target_device_id);
    IF v_expected_device IS DISTINCT FROM p_device_id THEN
        RETURN jsonb_build_object(
            'outcome', 'reassigned',
            'status', v_alarm.status,
            'must_cancel_local', TRUE,
            'state_version', v_alarm.state_version
        );
    END IF;

    -- Strict '<' boundary check: at or past either boundary initiates cancel_requested handshake!
    IF NOT public.is_remote_alarm_schedulable(v_now, v_alarm.scheduled_at, v_alarm.request_expires_at) THEN
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancel_reason = 'request_expired',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NULL,
            p_device_id,
            'alarm',
            'expiry_cancel_requested',
            jsonb_build_object('reason', 'request_expired')
        );

        RETURN jsonb_build_object(
            'outcome', 'cancel_requested',
            'status', 'cancel_requested',
            'must_cancel_local', TRUE,
            'reason', 'request_expired',
            'state_version', v_alarm.state_version
        );
    END IF;

    -- Re-verify current authorization (blocks, master toggle, permission, shared Circle).
    v_still_authorized := (
        NOT EXISTS (
            SELECT 1 FROM public.user_blocks ub
            WHERE (ub.blocker_user_id = v_alarm.recipient_user_id AND ub.blocked_user_id = v_alarm.requested_by_user_id)
               OR (ub.blocker_user_id = v_alarm.requested_by_user_id AND ub.blocked_user_id = v_alarm.recipient_user_id)
        )
        AND EXISTS (
            SELECT 1 FROM public.remote_alarm_settings rs
            WHERE rs.user_id = v_alarm.recipient_user_id AND rs.remote_alarms_enabled = TRUE
        )
        AND EXISTS (
            SELECT 1 FROM public.alarm_permissions ap
            WHERE ap.recipient_user_id = v_alarm.recipient_user_id
              AND ap.sender_user_id = v_alarm.requested_by_user_id
              AND ap.enabled = TRUE
              AND ap.revoked_at IS NULL
        )
        AND EXISTS (
            SELECT 1 FROM public.circle_members cm1
            INNER JOIN public.circle_members cm2 ON cm2.circle_id = cm1.circle_id
            WHERE cm1.user_id = v_alarm.recipient_user_id
              AND cm2.user_id = v_alarm.requested_by_user_id
        )
    );

    IF NOT v_still_authorized THEN
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancel_reason = 'permission_revoked',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            NULL,
            p_device_id,
            'alarm',
            'cancel_requested',
            jsonb_build_object('reason', 'permission_revoked')
        );

        RETURN jsonb_build_object(
            'outcome', 'cancel_requested',
            'status', 'cancel_requested',
            'must_cancel_local', TRUE,
            'reason', 'permission_revoked',
            'state_version', v_alarm.state_version
        );
    END IF;

    UPDATE public.alarms
    SET
        status = 'scheduled',
        scheduled_device_id = p_device_id,
        device_scheduled_at = v_now,
        scheduling_precision = 'exact',
        failure_reason = NULL,
        migration_state = 'none',
        migration_target_device_id = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    UPDATE public.alarm_deliveries
    SET status = 'scheduled', scheduled_at = v_now
    WHERE alarm_id = v_alarm.id
      AND device_id = p_device_id
      AND delivery_type = 'schedule_request'
      AND status IN ('queued', 'sent', 'received');

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_recipient_id,
        p_device_id,
        CASE WHEN v_alarm.migration_seq > 0 THEN 'migration:' || v_alarm.migration_seq::TEXT ELSE 'alarm' END,
        CASE WHEN v_alarm.migration_seq > 0 THEN 'migrated' ELSE 'scheduled' END,
        '{}'::JSONB
    );

    RETURN jsonb_build_object(
        'outcome', 'scheduled',
        'status', 'scheduled',
        'already_confirmed', FALSE,
        'must_cancel_local', FALSE,
        'state_version', v_alarm.state_version,
        'scheduled_at', v_alarm.scheduled_at
    );
END;
$$;

-- 4.6 Report Device Scheduling Failure
CREATE OR REPLACE FUNCTION public.report_alarm_scheduling_failed_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID,
    p_failure_reason TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_alarm public.alarms;
BEGIN
    IF p_failure_reason NOT IN ('exact_alarm_denied', 'notifications_blocked', 'device_unregistered', 'local_scheduler_error') THEN
        RAISE EXCEPTION 'INVALID_FAILURE_REASON' USING ERRCODE = 'P0001';
    END IF;

    IF p_device_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.id = p_device_id AND d.user_id = p_recipient_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.status = 'scheduling_failed' AND v_alarm.failure_reason = p_failure_reason THEN
        RETURN jsonb_build_object('status', v_alarm.status, 'state_version', v_alarm.state_version, 'replayed', TRUE);
    END IF;

    IF v_alarm.status <> 'pending_device' THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.alarms
    SET
        status = 'scheduling_failed',
        failure_reason = p_failure_reason,
        migration_state = 'none',
        migration_target_device_id = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_recipient_id,
        p_device_id,
        'alarm',
        'scheduling_failed',
        jsonb_build_object('reason', p_failure_reason)
    );

    RETURN jsonb_build_object(
        'status', v_alarm.status,
        'failure_reason', v_alarm.failure_reason,
        'state_version', v_alarm.state_version
    );
END;
$$;

-- 4.7 Explicit Recipient-Controlled Retry for exact_alarm_denied
CREATE OR REPLACE FUNCTION public.retry_failed_alarm_schedule_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_device public.devices;
    v_settings public.remote_alarm_settings;
    v_perm public.alarm_permissions;
    v_recipient_tz_raw TEXT;
    v_recipient_tz TEXT;
    v_target_local_date DATE;
    v_global_daily_count INTEGER;
    v_sender_daily_count INTEGER;
    v_effective_daily_limit INTEGER;
    v_effective_min_interval INTEGER;
    v_new_expiry TIMESTAMPTZ;
BEGIN
    SELECT * INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_recipient_id
      AND d.revoked_at IS NULL
      AND d.is_primary_alarm_device = TRUE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Level 1: Recipient advisory lock -> Level 2: Alarm row FOR UPDATE
    PERFORM pg_advisory_xact_lock(
        hashtextextended('remote_alarm_recipient:' || p_recipient_id::TEXT, 0)
    );

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.status <> 'scheduling_failed' OR v_alarm.failure_reason <> 'exact_alarm_denied' THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.scheduled_at < (v_now + INTERVAL '5 minutes') THEN
        RAISE EXCEPTION 'ALARM_LEAD_TIME_TOO_SHORT' USING ERRCODE = 'P0001';
    END IF;

    -- Re-verify ALL current invariants.
    IF EXISTS (
        SELECT 1 FROM public.user_blocks ub
        WHERE (ub.blocker_user_id = p_recipient_id AND ub.blocked_user_id = v_alarm.requested_by_user_id)
           OR (ub.blocker_user_id = v_alarm.requested_by_user_id AND ub.blocked_user_id = p_recipient_id)
    ) THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM public.circle_members cm1
        INNER JOIN public.circle_members cm2 ON cm2.circle_id = cm1.circle_id
        WHERE cm1.user_id = p_recipient_id
          AND cm2.user_id = v_alarm.requested_by_user_id
    ) THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_settings FROM public.remote_alarm_settings WHERE user_id = p_recipient_id;
    IF NOT FOUND OR NOT v_settings.remote_alarms_enabled THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_perm
    FROM public.alarm_permissions ap
    WHERE ap.recipient_user_id = p_recipient_id
      AND ap.sender_user_id = v_alarm.requested_by_user_id
      AND ap.enabled = TRUE
      AND ap.revoked_at IS NULL;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_PERMISSION_DENIED' USING ERRCODE = 'P0001';
    END IF;

    SELECT us.timezone_id INTO v_recipient_tz_raw
    FROM public.user_settings us WHERE us.user_id = p_recipient_id;
    v_recipient_tz := public.resolve_valid_timezone(COALESCE(v_recipient_tz_raw, v_alarm.timezone_id), 'UTC');

    IF public.is_in_alarm_quiet_window(p_recipient_id, v_alarm.scheduled_at, v_recipient_tz) THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    v_effective_daily_limit := LEAST(
        v_settings.daily_limit,
        COALESCE(v_perm.daily_limit_override, v_settings.daily_limit)
    );
    v_effective_min_interval := GREATEST(
        v_settings.minimum_interval_minutes,
        COALESCE(v_perm.minimum_interval_override, v_settings.minimum_interval_minutes)
    );

    v_target_local_date := (v_alarm.scheduled_at AT TIME ZONE v_recipient_tz)::DATE;
    SELECT
        COUNT(*)::INTEGER,
        COUNT(*) FILTER (WHERE a.requested_by_user_id = v_alarm.requested_by_user_id)::INTEGER
    INTO v_global_daily_count, v_sender_daily_count
    FROM public.alarms a
    WHERE a.alarm_type = 'remote'
      AND a.recipient_user_id = p_recipient_id
      AND a.id <> v_alarm.id
      AND a.status IN ('pending_device', 'scheduled', 'cancel_requested', 'triggered', 'completed', 'unconfirmed')
      AND (a.scheduled_at AT TIME ZONE v_recipient_tz)::DATE = v_target_local_date;

    IF v_global_daily_count >= v_settings.daily_limit
       OR v_sender_daily_count >= v_effective_daily_limit THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    IF v_effective_min_interval > 0 AND EXISTS (
        SELECT 1 FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_recipient_id
          AND a.id <> v_alarm.id
          AND a.status IN ('pending_device', 'scheduled', 'cancel_requested')
          AND ABS(EXTRACT(EPOCH FROM (a.scheduled_at - v_alarm.scheduled_at))) < (v_effective_min_interval * 60)
    ) THEN
        RAISE EXCEPTION 'SLEEP_SHIELD_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    v_new_expiry := LEAST(v_now + INTERVAL '2 minutes', v_alarm.scheduled_at - INTERVAL '2 minutes');
    IF NOT public.is_remote_alarm_schedulable(v_now, v_alarm.scheduled_at, v_new_expiry) THEN
        RAISE EXCEPTION 'ALARM_LEAD_TIME_TOO_SHORT' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.alarms
    SET
        status = 'pending_device',
        target_device_id = p_device_id,
        request_expires_at = v_new_expiry,
        failure_reason = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_recipient_id,
        p_device_id,
        'alarm',
        'retry_requested',
        jsonb_build_object('state_version', v_alarm.state_version)
    );

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'state_version', v_alarm.state_version,
        'request_expires_at', v_alarm.request_expires_at,
        'scheduled_at', v_alarm.scheduled_at
    );
END;
$$;

-- 4.8 Unified Two-Step Cancellation Request (BOTH pending_device AND scheduled -> cancel_requested)
CREATE OR REPLACE FUNCTION public.request_cancel_alarm_tx(
    p_alarm_id UUID,
    p_actor_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_target_device_id UUID;
    v_fcm_token TEXT;
    v_reason TEXT;
BEGIN
    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.alarm_type = 'remote'
      AND (a.requested_by_user_id = p_actor_id OR a.recipient_user_id = p_actor_id)
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.status IN ('cancelled', 'cancel_requested') THEN
        v_target_device_id := COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id);
        SELECT d.fcm_token INTO v_fcm_token
        FROM public.devices d WHERE d.id = v_target_device_id AND d.revoked_at IS NULL;

        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', v_alarm.status,
            'state_version', v_alarm.state_version,
            'replayed', TRUE,
            '_target_device_id', v_target_device_id,
            '_target_fcm_token', v_fcm_token,
            '_recipient_user_id', v_alarm.recipient_user_id
        );
    END IF;

    IF v_alarm.status NOT IN ('pending_device', 'scheduled') THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    -- Sender cutoff: strictly 2 minutes before scheduled_at. Recipient can always cancel.
    IF p_actor_id = v_alarm.requested_by_user_id
       AND v_now >= (v_alarm.scheduled_at - INTERVAL '2 minutes') THEN
        RAISE EXCEPTION 'CANCEL_LOCKED' USING ERRCODE = 'P0001';
    END IF;

    v_reason := CASE
        WHEN p_actor_id = v_alarm.recipient_user_id THEN 'cancelled_by_recipient'
        ELSE 'cancelled_by_sender'
    END;

    v_target_device_id := COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id);

    UPDATE public.alarms
    SET
        status = 'cancel_requested',
        cancellation_requested_at = v_now,
        cancelled_by_user_id = p_actor_id,
        cancel_reason = v_reason,
        migration_state = 'none',
        migration_target_device_id = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_actor_id,
        v_target_device_id,
        'alarm',
        'cancel_requested',
        jsonb_build_object('reason', v_reason)
    );

    SELECT d.fcm_token INTO v_fcm_token
    FROM public.devices d WHERE d.id = v_target_device_id AND d.revoked_at IS NULL;

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'state_version', v_alarm.state_version,
        'cancellation_requested_at', v_alarm.cancellation_requested_at,
        '_target_device_id', v_target_device_id,
        '_target_fcm_token', v_fcm_token,
        '_recipient_user_id', v_alarm.recipient_user_id,
        '_cancel_reason', v_reason
    );
END;
$$;

-- 4.9 Recipient-Device Cancellation / Expiry Acknowledgement
CREATE OR REPLACE FUNCTION public.confirm_alarm_cancelled_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_auth_device_id UUID;
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.id = p_device_id
          AND d.user_id = p_recipient_id
          AND d.revoked_at IS NULL
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    v_auth_device_id := COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id);
    IF v_auth_device_id IS DISTINCT FROM p_device_id THEN
        RAISE EXCEPTION 'DEVICE_NOT_AUTHORIZED_FOR_ALARM' USING ERRCODE = 'P0001';
    END IF;

    -- Idempotent replay for already-confirmed terminal outcomes.
    IF v_alarm.status = 'cancelled'
       OR (v_alarm.status = 'expired' AND v_alarm.expiry_outcome = 'confirmed_by_device') THEN
        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', v_alarm.status,
            'expiry_outcome', v_alarm.expiry_outcome,
            'state_version', v_alarm.state_version,
            'replayed', TRUE
        );
    END IF;

    IF v_alarm.status <> 'cancel_requested' THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.cancel_reason = 'request_expired' THEN
        UPDATE public.alarms
        SET
            status = 'expired',
            expiry_outcome = 'confirmed_by_device',
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            p_recipient_id,
            p_device_id,
            'alarm',
            'expired',
            jsonb_build_object('expiry_outcome', 'confirmed_by_device')
        );
    ELSE
        UPDATE public.alarms
        SET
            status = 'cancelled',
            cancelled_at = v_now,
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            p_recipient_id,
            p_device_id,
            'alarm',
            'cancelled',
            jsonb_build_object('reason', v_alarm.cancel_reason)
        );
    END IF;

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'expiry_outcome', v_alarm.expiry_outcome,
        'cancelled_at', v_alarm.cancelled_at,
        'state_version', v_alarm.state_version
    );
END;
$$;

-- 4.10 Primary Device Switching & Two-Phase / Forced Migration
CREATE OR REPLACE FUNCTION public.set_primary_device_and_start_migration_tx(
    p_user_id UUID,
    p_new_primary_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_new_dev public.devices;
    v_alarm RECORD;
    v_release_targets JSONB := '[]'::JSONB;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('remote_alarm_recipient:' || p_user_id::TEXT, 0));

    SELECT * INTO v_new_dev
    FROM public.devices d
    WHERE d.id = p_new_primary_device_id
      AND d.user_id = p_user_id
      AND d.revoked_at IS NULL
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF NOT v_new_dev.is_primary_alarm_device THEN
        UPDATE public.devices
        SET is_primary_alarm_device = FALSE
        WHERE user_id = p_user_id
          AND revoked_at IS NULL
          AND is_primary_alarm_device = TRUE
          AND id <> p_new_primary_device_id;

        UPDATE public.devices
        SET is_primary_alarm_device = TRUE
        WHERE id = p_new_primary_device_id;
    END IF;

    -- Two-phase migration for future scheduled alarms (> 5 min ahead) on OTHER devices.
    -- New device is NOT armed yet (prevents duplicate ringing).
    FOR v_alarm IN
        SELECT a.id, a.scheduled_device_id, d.fcm_token
        FROM public.alarms a
        LEFT JOIN public.devices d
            ON d.id = a.scheduled_device_id AND d.revoked_at IS NULL
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_user_id
          AND a.status = 'scheduled'
          AND a.scheduled_device_id <> p_new_primary_device_id
          AND a.scheduled_at > (v_now + INTERVAL '5 minutes')
          AND a.migration_state = 'none'
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        UPDATE public.alarms
        SET
            migration_state = 'awaiting_old_cancel',
            migration_target_device_id = p_new_primary_device_id,
            migration_seq = migration_seq + 1,
            state_version = state_version + 1
        WHERE id = v_alarm.id;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id,
            p_user_id,
            v_alarm.scheduled_device_id,
            'migration:' || (SELECT migration_seq FROM public.alarms WHERE id = v_alarm.id)::TEXT,
            'migration_requested',
            '{}'::JSONB
        );

        v_release_targets := v_release_targets || jsonb_build_array(
            jsonb_build_object(
                'alarm_id', v_alarm.id,
                'device_id', v_alarm.scheduled_device_id,
                'fcm_token', v_alarm.fcm_token
            )
        );
    END LOOP;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_user_id,
        'primary_alarm_device_changed',
        'device',
        p_new_primary_device_id,
        jsonb_build_object('migrating_alarms', jsonb_array_length(v_release_targets))
    );

    RETURN jsonb_build_object(
        'primary_device_id', p_new_primary_device_id,
        'release_targets', v_release_targets
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.confirm_migration_release_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_old_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_new_expiry TIMESTAMPTZ;
    v_new_fcm_token TEXT;
    v_new_device_id UUID;
BEGIN
    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    -- Idempotent replay if already handed off to awaiting_new_schedule.
    IF v_alarm.status = 'pending_device' AND v_alarm.migration_state = 'awaiting_new_schedule' THEN
        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', v_alarm.status,
            'migration_state', v_alarm.migration_state,
            'state_version', v_alarm.state_version,
            'replayed', TRUE
        );
    END IF;

    IF v_alarm.status <> 'scheduled'
       OR v_alarm.migration_state <> 'awaiting_old_cancel'
       OR v_alarm.scheduled_device_id IS DISTINCT FROM p_old_device_id THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    v_new_device_id := v_alarm.migration_target_device_id;
    v_new_expiry := LEAST(v_now + INTERVAL '24 hours', v_alarm.scheduled_at - INTERVAL '2 minutes');

    IF NOT public.is_remote_alarm_schedulable(v_now, v_alarm.scheduled_at, v_new_expiry) THEN
        UPDATE public.alarms
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancel_reason = 'request_expired',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', v_alarm.status,
            'state_version', v_alarm.state_version
        );
    END IF;

    UPDATE public.alarms
    SET
        status = 'pending_device',
        scheduled_device_id = NULL,
        device_scheduled_at = NULL,
        target_device_id = v_new_device_id,
        migration_state = 'awaiting_new_schedule',
        request_expires_at = v_new_expiry,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    SELECT d.fcm_token INTO v_new_fcm_token
    FROM public.devices d WHERE d.id = v_new_device_id AND d.revoked_at IS NULL;

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'migration_state', v_alarm.migration_state,
        'state_version', v_alarm.state_version,
        'request_expires_at', v_alarm.request_expires_at,
        '_target_device_id', v_new_device_id,
        '_target_fcm_token', v_new_fcm_token,
        '_recipient_user_id', p_recipient_id
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.revoke_device_and_force_migrate_tx(
    p_user_id UUID,
    p_revoked_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_revoked_dev public.devices;
    v_new_primary public.devices;
    v_has_primary BOOLEAN := FALSE;
    v_alarm RECORD;
    v_new_expiry TIMESTAMPTZ;
    v_schedule_targets JSONB := '[]'::JSONB;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('remote_alarm_recipient:' || p_user_id::TEXT, 0));

    SELECT * INTO v_revoked_dev
    FROM public.devices d
    WHERE d.id = p_revoked_device_id
      AND d.user_id = p_user_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.devices
    SET
        revoked_at = COALESCE(revoked_at, v_now),
        is_primary_alarm_device = FALSE
    WHERE id = p_revoked_device_id;

    SELECT * INTO v_new_primary
    FROM public.devices d
    WHERE d.user_id = p_user_id
      AND d.revoked_at IS NULL
      AND d.is_primary_alarm_device = TRUE
    LIMIT 1;
    v_has_primary := FOUND;

    FOR v_alarm IN
        SELECT *
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_user_id
          AND (
              (a.status = 'scheduled' AND a.scheduled_device_id = p_revoked_device_id)
              OR (a.status = 'pending_device' AND a.target_device_id = p_revoked_device_id)
          )
          AND a.scheduled_at > (v_now + INTERVAL '2 minutes')
        ORDER BY a.id ASC
        FOR UPDATE
    LOOP
        IF v_has_primary THEN
            v_new_expiry := LEAST(v_now + INTERVAL '24 hours', v_alarm.scheduled_at - INTERVAL '2 minutes');
            UPDATE public.alarms
            SET
                status = 'pending_device',
                scheduled_device_id = NULL,
                device_scheduled_at = NULL,
                target_device_id = v_new_primary.id,
                migration_state = 'awaiting_new_schedule',
                migration_target_device_id = v_new_primary.id,
                migration_seq = migration_seq + 1,
                request_expires_at = v_new_expiry,
                state_version = state_version + 1
            WHERE id = v_alarm.id;

            INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
            VALUES (
                p_user_id,
                'forced_migration_after_revoke',
                'alarm',
                v_alarm.id,
                jsonb_build_object(
                    'revoked_device_id', p_revoked_device_id,
                    'new_device_id', v_new_primary.id
                )
            );

            v_schedule_targets := v_schedule_targets || jsonb_build_array(
                jsonb_build_object(
                    'alarm_id', v_alarm.id,
                    'device_id', v_new_primary.id,
                    'fcm_token', v_new_primary.fcm_token,
                    'request_expires_at', v_new_expiry
                )
            );
        ELSE
            UPDATE public.alarms
            SET
                status = 'cancel_requested',
                cancellation_requested_at = v_now,
                cancel_reason = 'request_expired',
                migration_state = 'none',
                migration_target_device_id = NULL,
                state_version = state_version + 1
            WHERE id = v_alarm.id;
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'revoked_device_id', p_revoked_device_id,
        'migrated_to_device_id', CASE WHEN v_has_primary THEN v_new_primary.id ELSE NULL END,
        'schedule_targets', v_schedule_targets
    );
END;
$$;

-- 4.11 Lifecycle Events (triggered, bounded 24h offline confirm_wakeup, unconfirmed)
CREATE OR REPLACE FUNCTION public.record_alarm_lifecycle_event_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID,
    p_event_type TEXT,
    p_triggered_at TIMESTAMPTZ DEFAULT NULL,
    p_confirmed_at TIMESTAMPTZ DEFAULT NULL,
    p_unconfirmed_reason TEXT DEFAULT NULL,
    p_was_auto_silenced BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_alarm public.alarms;
    v_auth_device UUID;
    v_occ_key TEXT;
    v_effective_triggered_at TIMESTAMPTZ;
    v_share_wakeup BOOLEAN := FALSE;
    v_reconciled_from_expiry BOOLEAN := FALSE;
    v_offline_confirmed BOOLEAN := FALSE;
BEGIN
    IF p_event_type NOT IN ('triggered', 'confirm_wakeup', 'unconfirmed') THEN
        RAISE EXCEPTION 'INVALID_EVENT_TYPE' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.id = p_device_id
          AND d.user_id = p_recipient_id
          AND d.revoked_at IS NULL
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    v_auth_device := COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id);
    IF v_auth_device IS DISTINCT FROM p_device_id THEN
        RAISE EXCEPTION 'DEVICE_NOT_AUTHORIZED_FOR_ALARM' USING ERRCODE = 'P0001';
    END IF;

    v_occ_key := 'primary:' || (FLOOR(EXTRACT(EPOCH FROM v_alarm.scheduled_at) * 1000))::BIGINT::TEXT;

    -- TRIGGERED
    IF p_event_type = 'triggered' THEN
        IF v_alarm.status IN ('triggered', 'completed') THEN
            RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', v_alarm.status, 'state_version', v_alarm.state_version, 'replayed', TRUE);
        END IF;

        IF v_alarm.status IN ('scheduled', 'cancel_requested') THEN
            v_effective_triggered_at := COALESCE(p_triggered_at, v_now);
            IF v_effective_triggered_at > (v_now + INTERVAL '2 minutes') THEN
                RAISE EXCEPTION 'INVALID_TIMESTAMP' USING ERRCODE = 'P0001';
            END IF;

            UPDATE public.alarms
            SET
                status = 'triggered',
                triggered_at = v_effective_triggered_at,
                migration_state = 'none',
                migration_target_device_id = NULL,
                state_version = state_version + 1
            WHERE id = v_alarm.id
            RETURNING * INTO v_alarm;

            PERFORM public.insert_alarm_event_safe(
                v_alarm.id, p_recipient_id, p_device_id, v_occ_key, 'triggered', '{}'::JSONB
            );

            RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', v_alarm.status, 'state_version', v_alarm.state_version, 'triggered_at', v_alarm.triggered_at);
        END IF;

        -- Narrowly guarded 24h offline reconciliation from expired(unconfirmed_past_scheduled_time).
        IF v_alarm.status = 'expired' THEN
            IF v_alarm.scheduled_device_id IS NULL THEN
                RAISE EXCEPTION 'ALARM_NOT_SCHEDULED' USING ERRCODE = 'P0001';
            END IF;
            IF v_alarm.expiry_outcome <> 'unconfirmed_past_scheduled_time'
               OR v_alarm.scheduled_device_id <> p_device_id
               OR v_now > (v_alarm.scheduled_at + INTERVAL '24 hours') THEN
                RAISE EXCEPTION 'ALARM_EXPIRED_FINAL' USING ERRCODE = 'P0001';
            END IF;
            v_effective_triggered_at := COALESCE(p_triggered_at, v_alarm.scheduled_at);
            IF v_effective_triggered_at < (v_alarm.scheduled_at - INTERVAL '1 minute')
               OR v_effective_triggered_at > (v_alarm.scheduled_at + INTERVAL '15 minutes')
               OR v_effective_triggered_at > (v_now + INTERVAL '2 minutes') THEN
                RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
            END IF;

            UPDATE public.alarms
            SET
                status = CASE WHEN v_now <= (v_effective_triggered_at + INTERVAL '15 minutes') THEN 'triggered' ELSE 'unconfirmed' END,
                unconfirmed_reason = CASE WHEN v_now <= (v_effective_triggered_at + INTERVAL '15 minutes') THEN NULL ELSE 'server_timeout' END,
                triggered_at = v_effective_triggered_at,
                expiry_outcome = NULL,
                state_version = state_version + 1
            WHERE id = v_alarm.id
            RETURNING * INTO v_alarm;

            PERFORM public.insert_alarm_event_safe(
                v_alarm.id, p_recipient_id, p_device_id, v_occ_key, 'triggered',
                jsonb_build_object('offline_reconciled_from_expiry', TRUE)
            );
            INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
            VALUES (p_recipient_id, 'offline_reconciled_from_expiry', 'alarm', v_alarm.id, '{}'::JSONB);

            RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', v_alarm.status, 'state_version', v_alarm.state_version, 'triggered_at', v_alarm.triggered_at);
        END IF;

        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    -- CONFIRM WAKE-UP
    IF p_event_type = 'confirm_wakeup' THEN
        IF v_alarm.status = 'completed' THEN
            RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', 'completed', 'confirmed_at', v_alarm.confirmed_at, 'state_version', v_alarm.state_version, 'replayed', TRUE);
        END IF;

        IF p_was_auto_silenced THEN
            RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
        END IF;

        IF p_confirmed_at IS NULL OR p_confirmed_at > (v_now + INTERVAL '2 minutes') THEN
            RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
        END IF;

        IF v_alarm.status = 'triggered' THEN
            v_effective_triggered_at := COALESCE(v_alarm.triggered_at, p_triggered_at);
            IF v_effective_triggered_at IS NULL
               OR v_now > (v_effective_triggered_at + INTERVAL '24 hours')
               OR p_confirmed_at < (v_effective_triggered_at - INTERVAL '1 minute')
               OR p_confirmed_at > (v_effective_triggered_at + INTERVAL '15 minutes') THEN
                RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
            END IF;
            v_offline_confirmed := v_now > (v_effective_triggered_at + INTERVAL '15 minutes');
        ELSIF v_alarm.status = 'unconfirmed' THEN
            IF v_alarm.unconfirmed_reason <> 'server_timeout' THEN
                RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
            END IF;
            v_effective_triggered_at := v_alarm.triggered_at;
            IF v_effective_triggered_at IS NULL
               OR v_now > (v_effective_triggered_at + INTERVAL '24 hours')
               OR p_confirmed_at < (v_effective_triggered_at - INTERVAL '1 minute')
               OR p_confirmed_at > (v_effective_triggered_at + INTERVAL '15 minutes') THEN
                RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
            END IF;
            v_offline_confirmed := TRUE;
        ELSIF v_alarm.status = 'expired' THEN
            IF v_alarm.scheduled_device_id IS NULL THEN
                RAISE EXCEPTION 'ALARM_NOT_SCHEDULED' USING ERRCODE = 'P0001';
            END IF;
            IF v_alarm.expiry_outcome <> 'unconfirmed_past_scheduled_time'
               OR v_alarm.scheduled_device_id <> p_device_id
               OR v_now > (v_alarm.scheduled_at + INTERVAL '24 hours') THEN
                RAISE EXCEPTION 'ALARM_EXPIRED_FINAL' USING ERRCODE = 'P0001';
            END IF;
            v_effective_triggered_at := COALESCE(p_triggered_at, v_alarm.scheduled_at);
            IF v_effective_triggered_at < (v_alarm.scheduled_at - INTERVAL '1 minute')
               OR v_effective_triggered_at > (v_alarm.scheduled_at + INTERVAL '15 minutes')
               OR v_effective_triggered_at > (v_now + INTERVAL '2 minutes')
               OR p_confirmed_at < (v_effective_triggered_at - INTERVAL '1 minute')
               OR p_confirmed_at > (v_effective_triggered_at + INTERVAL '15 minutes') THEN
                RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
            END IF;
            v_reconciled_from_expiry := TRUE;
            v_offline_confirmed := TRUE;
        ELSE
            RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
        END IF;

        UPDATE public.alarms
        SET
            status = 'completed',
            triggered_at = COALESCE(triggered_at, v_effective_triggered_at),
            confirmed_at = p_confirmed_at,
            unconfirmed_reason = NULL,
            expiry_outcome = NULL,
            state_version = state_version + 1
        WHERE id = v_alarm.id
        RETURNING * INTO v_alarm;

        UPDATE public.alarm_followups
        SET status = 'cancelled', cancelled_at = v_now
        WHERE alarm_id = v_alarm.id AND status = 'scheduled';

        IF v_reconciled_from_expiry THEN
            PERFORM public.insert_alarm_event_safe(
                v_alarm.id, p_recipient_id, p_device_id, v_occ_key, 'triggered',
                jsonb_build_object('offline_reconciled_from_expiry', TRUE)
            );
        END IF;

        PERFORM public.insert_alarm_event_safe(
            v_alarm.id, p_recipient_id, p_device_id, v_occ_key, 'confirmed',
            jsonb_build_object('offline_confirmed', v_offline_confirmed)
        );

        IF v_offline_confirmed OR v_reconciled_from_expiry THEN
            INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
            VALUES (
                p_recipient_id,
                'offline_wakeup_confirmed',
                'alarm',
                v_alarm.id,
                jsonb_build_object('offline_reconciled_from_expiry', v_reconciled_from_expiry)
            );
        END IF;

        -- Emit Circle activity ONLY when Circle-scoped AND recipient opted in.
        IF v_alarm.circle_id IS NOT NULL THEN
            SELECT cm.share_wakeup_status INTO v_share_wakeup
            FROM public.circle_members cm
            WHERE cm.circle_id = v_alarm.circle_id
              AND cm.user_id = p_recipient_id;

            IF COALESCE(v_share_wakeup, FALSE) THEN
                INSERT INTO public.circle_activities (
                    circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id, summary
                )
                VALUES (
                    v_alarm.circle_id, p_recipient_id, p_recipient_id, 'wakeup_confirmed', 'alarm', v_alarm.id,
                    jsonb_build_object('confirmed_at', p_confirmed_at)
                );
            END IF;
        END IF;

        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', 'completed',
            'confirmed_at', v_alarm.confirmed_at,
            'state_version', v_alarm.state_version
        );
    END IF;

    -- UNCONFIRMED (auto_silenced / window_expired_local)
    IF p_unconfirmed_reason NOT IN ('auto_silenced', 'window_expired_local') THEN
        RAISE EXCEPTION 'INVALID_UNCONFIRMED_REASON' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.status = 'unconfirmed' AND v_alarm.unconfirmed_reason = p_unconfirmed_reason THEN
        RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', 'unconfirmed', 'unconfirmed_reason', v_alarm.unconfirmed_reason, 'state_version', v_alarm.state_version, 'replayed', TRUE);
    END IF;

    IF v_alarm.status = 'expired' THEN
        IF v_alarm.scheduled_device_id IS NULL THEN
            RAISE EXCEPTION 'ALARM_NOT_SCHEDULED' USING ERRCODE = 'P0001';
        END IF;
        IF v_alarm.expiry_outcome <> 'unconfirmed_past_scheduled_time'
           OR v_alarm.scheduled_device_id <> p_device_id
           OR v_now > (v_alarm.scheduled_at + INTERVAL '24 hours') THEN
            RAISE EXCEPTION 'ALARM_EXPIRED_FINAL' USING ERRCODE = 'P0001';
        END IF;
        v_effective_triggered_at := COALESCE(p_triggered_at, v_alarm.scheduled_at);
        IF v_effective_triggered_at < (v_alarm.scheduled_at - INTERVAL '1 minute')
           OR v_effective_triggered_at > (v_alarm.scheduled_at + INTERVAL '15 minutes')
           OR v_effective_triggered_at > (v_now + INTERVAL '2 minutes') THEN
            RAISE EXCEPTION 'CONFIRMATION_REJECTED' USING ERRCODE = 'P0001';
        END IF;
    ELSIF v_alarm.status NOT IN ('triggered', 'unconfirmed') THEN
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.alarms
    SET
        status = 'unconfirmed',
        unconfirmed_reason = p_unconfirmed_reason,
        triggered_at = COALESCE(triggered_at, p_triggered_at, scheduled_at),
        expiry_outcome = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id, p_recipient_id, p_device_id, v_occ_key, 'unconfirmed',
        jsonb_build_object('reason', p_unconfirmed_reason)
    );

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', 'unconfirmed',
        'unconfirmed_reason', v_alarm.unconfirmed_reason,
        'state_version', v_alarm.state_version
    );
END;
$$;

-- 4.12 Strict Post-Grace report_missed RPC (one-way outcome refinement; never bypasses grace window)
CREATE OR REPLACE FUNCTION public.record_alarm_missed_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_device_id UUID,
    p_reported_at TIMESTAMPTZ DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_reported TIMESTAMPTZ := COALESCE(p_reported_at, v_now);
    v_alarm public.alarms;
    v_occ_key TEXT;
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.id = p_device_id
          AND d.user_id = p_recipient_id
          AND d.revoked_at IS NULL
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND a.recipient_user_id = p_recipient_id
      AND a.alarm_type = 'remote'
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ALARM_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.scheduled_device_id IS NULL OR v_alarm.scheduled_device_id <> p_device_id THEN
        RAISE EXCEPTION 'DEVICE_NOT_AUTHORIZED_FOR_ALARM' USING ERRCODE = 'P0001';
    END IF;

    IF v_reported < v_alarm.scheduled_at OR v_reported > (v_now + INTERVAL '2 minutes') THEN
        RAISE EXCEPTION 'INVALID_TIMESTAMP' USING ERRCODE = 'P0001';
    END IF;

    -- Idempotent replay when already sealed as missed_reported_by_device.
    IF v_alarm.status = 'expired' AND v_alarm.expiry_outcome = 'missed_reported_by_device' THEN
        RETURN jsonb_build_object(
            'alarm_id', v_alarm.id,
            'status', 'expired',
            'expiry_outcome', 'missed_reported_by_device',
            'state_version', v_alarm.state_version,
            'replayed', TRUE
        );
    END IF;

    -- Strict post-grace check: reject report_missed inside the 15-minute grace window.
    IF v_alarm.status = 'scheduled' AND v_alarm.cancel_reason IS NULL THEN
        IF v_now <= (v_alarm.scheduled_at + INTERVAL '15 minutes') THEN
            RAISE EXCEPTION 'GRACE_WINDOW_ACTIVE' USING ERRCODE = 'P0001';
        END IF;
    ELSIF v_alarm.status = 'expired'
          AND v_alarm.expiry_outcome = 'unconfirmed_past_scheduled_time'
          AND v_alarm.cancel_reason IS NULL THEN
        IF v_now <= (v_alarm.scheduled_at + INTERVAL '15 minutes')
           OR v_now > (v_alarm.scheduled_at + INTERVAL '24 hours') THEN
            RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
        END IF;
    ELSE
        RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
    END IF;

    v_occ_key := 'primary:' || (FLOOR(EXTRACT(EPOCH FROM v_alarm.scheduled_at) * 1000))::BIGINT::TEXT;

    UPDATE public.alarms
    SET
        status = 'expired',
        expiry_outcome = 'missed_reported_by_device',
        migration_state = 'none',
        migration_target_device_id = NULL,
        state_version = state_version + 1
    WHERE id = v_alarm.id
    RETURNING * INTO v_alarm;

    PERFORM public.insert_alarm_event_safe(
        v_alarm.id,
        p_recipient_id,
        p_device_id,
        v_occ_key,
        'missed_reported',
        jsonb_build_object('reported_at', v_reported)
    );

    RETURN jsonb_build_object(
        'alarm_id', v_alarm.id,
        'status', v_alarm.status,
        'expiry_outcome', v_alarm.expiry_outcome,
        'state_version', v_alarm.state_version
    );
END;
$$;

-- 4.13 Complete Authoritative Reconciliation RPC (1-to-1 resolution guarantee)
CREATE OR REPLACE FUNCTION public.reconcile_device_alarms_tx(
    p_recipient_id UUID,
    p_device_id UUID,
    p_known_alarm_ids UUID[] DEFAULT ARRAY[]::UUID[]
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_device public.devices;
    v_known UUID[] := COALESCE(p_known_alarm_ids, ARRAY[]::UUID[]);
    v_alarm RECORD;
    v_active_alarms JSONB := '[]'::JSONB;
    v_resolutions JSONB := '[]'::JSONB;
    v_kid UUID;
    v_assigned BOOLEAN;
    v_resolution TEXT;
BEGIN
    IF array_length(v_known, 1) > 200 THEN
        RAISE EXCEPTION 'TOO_MANY_ALARM_IDS' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_recipient_id
      AND d.revoked_at IS NULL;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Lock full superset in deterministic ascending id order.
    FOR v_alarm IN
        SELECT a.id
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.recipient_user_id = p_recipient_id
          AND (
              (
                  a.status IN ('pending_device', 'scheduled', 'cancel_requested')
                  AND (
                      a.target_device_id = p_device_id
                      OR a.scheduled_device_id = p_device_id
                      OR a.migration_target_device_id = p_device_id
                  )
              )
              OR a.id = ANY(v_known)
          )
        ORDER BY a.id ASC
        FOR UPDATE OF a
    LOOP
        -- Lazy transition 1: pending_device past strict '<' boundary -> cancel_requested (request_expired)
        UPDATE public.alarms a
        SET
            status = 'cancel_requested',
            cancellation_requested_at = v_now,
            cancel_reason = 'request_expired',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE a.id = v_alarm.id
          AND a.status = 'pending_device'
          AND NOT public.is_remote_alarm_schedulable(v_now, a.scheduled_at, a.request_expires_at);

        IF FOUND THEN
            PERFORM public.insert_alarm_event_safe(
                v_alarm.id, NULL, p_device_id, 'alarm', 'expiry_cancel_requested',
                jsonb_build_object('reason', 'request_expired')
            );
        END IF;

        -- Lazy transition 2: scheduled / cancel_requested past +15m -> expired (unconfirmed_past_scheduled_time)
        UPDATE public.alarms a
        SET
            status = 'expired',
            expiry_outcome = 'unconfirmed_past_scheduled_time',
            migration_state = 'none',
            migration_target_device_id = NULL,
            state_version = state_version + 1
        WHERE a.id = v_alarm.id
          AND a.status IN ('scheduled', 'cancel_requested')
          AND v_now > (a.scheduled_at + INTERVAL '15 minutes');

        IF FOUND THEN
            PERFORM public.insert_alarm_event_safe(
                v_alarm.id, NULL, p_device_id, 'alarm', 'expired',
                jsonb_build_object('expiry_outcome', 'unconfirmed_past_scheduled_time')
            );
        END IF;

        -- Lazy transition 3: triggered past +20m -> unconfirmed (server_timeout)
        UPDATE public.alarms a
        SET
            status = 'unconfirmed',
            unconfirmed_reason = 'server_timeout',
            state_version = state_version + 1
        WHERE a.id = v_alarm.id
          AND a.status = 'triggered'
          AND a.triggered_at IS NOT NULL
          AND v_now > (a.triggered_at + INTERVAL '20 minutes');
    END LOOP;

    -- Collect active alarms targeting this device.
    SELECT COALESCE(jsonb_agg(
        jsonb_build_object(
            'alarm_id', a.id,
            'state_version', a.state_version,
            'status', a.status,
            'cancel_reason', a.cancel_reason,
            'migration_state', a.migration_state,
            'assigned_to_this_device', (
                CASE
                    WHEN a.status = 'scheduled' THEN (a.scheduled_device_id = p_device_id)
                    WHEN a.status = 'pending_device' THEN (COALESCE(a.migration_target_device_id, a.target_device_id) = p_device_id)
                    WHEN a.status = 'cancel_requested' THEN (COALESCE(a.scheduled_device_id, a.target_device_id) = p_device_id)
                    ELSE FALSE
                END
            ),
            'scheduled_at', a.scheduled_at,
            'request_expires_at', a.request_expires_at,
            'timezone_id', a.timezone_id,
            'circle_id', a.circle_id,
            'label', a.label,
            'sender_display_name', p.display_name,
            'requested_by_user_id', a.requested_by_user_id,
            'confirmation_method', a.confirmation_method,
            'follow_up_enabled', a.follow_up_enabled,
            'follow_up_delay_minutes', a.follow_up_delay_minutes
        ) ORDER BY a.scheduled_at ASC, a.id ASC
    ), '[]'::JSONB)
    INTO v_active_alarms
    FROM public.alarms a
    LEFT JOIN public.profiles p ON p.id = a.requested_by_user_id
    WHERE a.alarm_type = 'remote'
      AND a.recipient_user_id = p_recipient_id
      AND a.status IN ('pending_device', 'scheduled', 'cancel_requested')
      AND (
          a.target_device_id = p_device_id
          OR a.scheduled_device_id = p_device_id
          OR a.migration_target_device_id = p_device_id
      );

    -- Build guaranteed 1-to-1 resolution list for EVERY known_local_alarm_id.
    FOR v_kid IN
        SELECT DISTINCT k.id FROM UNNEST(v_known) AS k(id)
    LOOP
        SELECT * INTO v_alarm
        FROM public.alarms a
        WHERE a.id = v_kid
          AND a.recipient_user_id = p_recipient_id
          AND a.alarm_type = 'remote';

        IF NOT FOUND THEN
            v_resolutions := v_resolutions || jsonb_build_array(
                jsonb_build_object(
                    'alarm_id', v_kid,
                    'resolution', 'not_found',
                    'state_version', 0,
                    'status', NULL,
                    'expiry_outcome', NULL,
                    'cancel_reason', NULL,
                    'assigned_to_this_device', FALSE
                )
            );
        ELSE
            v_assigned := CASE
                WHEN v_alarm.status = 'scheduled' THEN (v_alarm.scheduled_device_id = p_device_id)
                WHEN v_alarm.status = 'pending_device' THEN (COALESCE(v_alarm.migration_target_device_id, v_alarm.target_device_id) = p_device_id)
                WHEN v_alarm.status = 'cancel_requested' THEN (COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id) = p_device_id)
                WHEN v_alarm.status = 'expired' THEN (COALESCE(v_alarm.scheduled_device_id, v_alarm.target_device_id) = p_device_id)
                ELSE FALSE
            END;

            v_resolution := CASE
                WHEN v_alarm.status IN ('pending_device', 'scheduled', 'cancel_requested') THEN
                    CASE WHEN v_assigned THEN 'active' ELSE 'reassigned_to_other_device' END
                ELSE
                    'terminal'
            END;

            v_resolutions := v_resolutions || jsonb_build_array(
                jsonb_build_object(
                    'alarm_id', v_alarm.id,
                    'resolution', v_resolution,
                    'state_version', v_alarm.state_version,
                    'status', v_alarm.status,
                    'expiry_outcome', v_alarm.expiry_outcome,
                    'cancel_reason', v_alarm.cancel_reason,
                    'migration_state', v_alarm.migration_state,
                    'assigned_to_this_device', v_assigned
                )
            );
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'complete', TRUE,
        'server_now', v_now,
        'device_id', p_device_id,
        'is_primary_alarm_device', v_device.is_primary_alarm_device,
        'active_alarms', v_active_alarms,
        'known_alarm_resolutions', v_resolutions
    );
END;
$$;

-- ----------------------------------------------------------------------------
-- 5. Audience-Scoped Privacy-Safe Timeline RPCs (ZERO device_id / fcm / raw metadata)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.get_alarm_timeline_tx(
    p_alarm_id UUID,
    p_viewer_id UUID
)
RETURNS TABLE (
    id UUID,
    event_type TEXT,
    occurrence_key TEXT,
    actor_role TEXT,
    created_at TIMESTAMPTZ,
    display_reason TEXT
)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_alarm public.alarms;
    v_is_recipient BOOLEAN;
BEGIN
    IF p_viewer_id IS NULL THEN
        RETURN;
    END IF;

    SELECT * INTO v_alarm
    FROM public.alarms a
    WHERE a.id = p_alarm_id
      AND (a.requested_by_user_id = p_viewer_id OR a.recipient_user_id = p_viewer_id);

    IF NOT FOUND THEN
        RETURN;
    END IF;

    v_is_recipient := (p_viewer_id = v_alarm.recipient_user_id);

    RETURN QUERY
    SELECT
        e.id,
        e.event_type,
        e.occurrence_key,
        CASE
            WHEN e.actor_user_id IS NULL THEN 'system'
            WHEN e.actor_user_id = v_alarm.requested_by_user_id THEN 'sender'
            WHEN e.actor_user_id = v_alarm.recipient_user_id THEN 'recipient'
            ELSE 'system'
        END AS actor_role,
        e.created_at,
        CASE
            WHEN v_is_recipient THEN
                CASE e.event_type
                    WHEN 'scheduling_failed' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'exact_alarm_denied' THEN 'exact_alarm_denied'
                            WHEN 'notifications_blocked' THEN 'notifications_blocked'
                            WHEN 'device_unregistered' THEN 'device_unregistered'
                            ELSE 'local_scheduler_error'
                        END
                    WHEN 'cancel_requested' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'cancelled_by_sender' THEN 'cancelled_by_sender'
                            WHEN 'cancelled_by_recipient' THEN 'cancelled_by_recipient'
                            WHEN 'permission_revoked' THEN 'permission_revoked'
                            WHEN 'user_blocked' THEN
                                CASE
                                    WHEN e.actor_user_id = p_viewer_id
                                         AND v_alarm.cancelled_by_user_id = p_viewer_id
                                    THEN 'user_blocked'
                                    ELSE 'cancelled'
                                END
                            WHEN 'circle_membership_ended' THEN 'circle_membership_ended'
                            WHEN 'request_expired' THEN 'request_expired'
                            ELSE 'cancelled'
                        END
                    WHEN 'cancelled' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'cancelled_by_sender' THEN 'cancelled_by_sender'
                            WHEN 'cancelled_by_recipient' THEN 'cancelled_by_recipient'
                            WHEN 'permission_revoked' THEN 'permission_revoked'
                            WHEN 'user_blocked' THEN
                                CASE
                                    WHEN e.actor_user_id = p_viewer_id
                                         AND v_alarm.cancelled_by_user_id = p_viewer_id
                                    THEN 'user_blocked'
                                    ELSE 'cancelled'
                                END
                            WHEN 'circle_membership_ended' THEN 'circle_membership_ended'
                            ELSE 'cancelled'
                        END
                    WHEN 'expiry_cancel_requested' THEN 'request_expired'
                    WHEN 'expired' THEN
                        CASE (e.metadata ->> 'expiry_outcome')
                            WHEN 'confirmed_by_device' THEN 'confirmed_by_device'
                            WHEN 'unconfirmed_past_scheduled_time' THEN 'unconfirmed_past_scheduled_time'
                            ELSE 'expired'
                        END
                    WHEN 'unconfirmed' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'auto_silenced' THEN 'auto_silenced'
                            WHEN 'window_expired_local' THEN 'window_expired_local'
                            WHEN 'server_timeout' THEN 'server_timeout'
                            ELSE 'unconfirmed'
                        END
                    WHEN 'migration_requested' THEN 'transferring_to_new_primary_device'
                    WHEN 'migrated' THEN 'transferred'
                    ELSE NULL
                END
            ELSE
                -- Sender projection: strictly redacted (no OS diagnostics, no block status, no migration details).
                CASE e.event_type
                    WHEN 'scheduling_failed' THEN 'recipient_device_unavailable'
                    WHEN 'cancel_requested' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'cancelled_by_sender' THEN 'cancelled_by_sender'
                            WHEN 'cancelled_by_recipient' THEN 'cancelled_by_recipient'
                            WHEN 'user_blocked' THEN
                                CASE
                                    WHEN e.actor_user_id = p_viewer_id
                                         AND v_alarm.cancelled_by_user_id = p_viewer_id
                                    THEN 'user_blocked'
                                    ELSE 'cancelled'
                                END
                            WHEN 'request_expired' THEN 'request_expired'
                            ELSE 'cancelled'
                        END
                    WHEN 'cancelled' THEN
                        CASE (e.metadata ->> 'reason')
                            WHEN 'cancelled_by_sender' THEN 'cancelled_by_sender'
                            WHEN 'cancelled_by_recipient' THEN 'cancelled_by_recipient'
                            ELSE 'cancelled'
                        END
                    WHEN 'expiry_cancel_requested' THEN 'request_expired'
                    WHEN 'expired' THEN 'expired'
                    WHEN 'unconfirmed' THEN 'unconfirmed'
                    ELSE NULL
                END
        END AS display_reason
    FROM public.alarm_events e
    WHERE e.alarm_id = p_alarm_id
      AND (v_is_recipient OR e.event_type NOT IN ('migration_requested', 'migrated'))
    ORDER BY e.created_at ASC, e.id ASC;
END;
$$;

-- Client-callable wrapper deriving viewer strictly from auth.uid() (never client-supplied user_id).
CREATE OR REPLACE FUNCTION public.get_alarm_timeline(p_alarm_id UUID)
RETURNS TABLE (
    id UUID,
    event_type TEXT,
    occurrence_key TEXT,
    actor_role TEXT,
    created_at TIMESTAMPTZ,
    display_reason TEXT
)
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT *
    FROM public.get_alarm_timeline_tx(p_alarm_id, (SELECT auth.uid()));
$$;

-- ----------------------------------------------------------------------------
-- 6. Strict Function Execute Privileges Audit
-- ----------------------------------------------------------------------------
REVOKE ALL ON FUNCTION public.expire_stale_remote_alarms(UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.update_remote_alarm_settings_tx(UUID, BOOLEAN, INTEGER, INTEGER, INTEGER, BOOLEAN, INTEGER, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.upsert_alarm_quiet_window_tx(UUID, UUID, TEXT, TIME, TIME, SMALLINT[], BOOLEAN, INTEGER) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.delete_alarm_quiet_window_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.upsert_alarm_permission_tx(UUID, UUID, BOOLEAN, INTEGER, INTEGER, INTEGER) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.revoke_alarm_permission_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.check_remote_alarm_eligibility_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.confirm_alarm_scheduled_tx(UUID, UUID, UUID, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.report_alarm_scheduling_failed_tx(UUID, UUID, UUID, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.retry_failed_alarm_schedule_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.request_cancel_alarm_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.confirm_alarm_cancelled_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.set_primary_device_and_start_migration_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.confirm_migration_release_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.record_alarm_lifecycle_event_tx(UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.record_alarm_missed_tx(UUID, UUID, UUID, TIMESTAMPTZ) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.reconcile_device_alarms_tx(UUID, UUID, UUID[]) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.get_alarm_timeline_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.get_alarm_timeline(UUID) FROM PUBLIC, anon, authenticated;

GRANT EXECUTE ON FUNCTION public.expire_stale_remote_alarms(UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.update_remote_alarm_settings_tx(UUID, BOOLEAN, INTEGER, INTEGER, INTEGER, BOOLEAN, INTEGER, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.upsert_alarm_quiet_window_tx(UUID, UUID, TEXT, TIME, TIME, SMALLINT[], BOOLEAN, INTEGER) TO service_role;
GRANT EXECUTE ON FUNCTION public.delete_alarm_quiet_window_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.upsert_alarm_permission_tx(UUID, UUID, BOOLEAN, INTEGER, INTEGER, INTEGER) TO service_role;
GRANT EXECUTE ON FUNCTION public.revoke_alarm_permission_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.check_remote_alarm_eligibility_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.request_remote_alarm_tx(UUID, UUID, TIMESTAMPTZ, TEXT, TEXT, UUID, JSONB, TEXT, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.confirm_alarm_scheduled_tx(UUID, UUID, UUID, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.report_alarm_scheduling_failed_tx(UUID, UUID, UUID, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.retry_failed_alarm_schedule_tx(UUID, UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.request_cancel_alarm_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.confirm_alarm_cancelled_tx(UUID, UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.set_primary_device_and_start_migration_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.confirm_migration_release_tx(UUID, UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.record_alarm_lifecycle_event_tx(UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN) TO service_role;
GRANT EXECUTE ON FUNCTION public.record_alarm_missed_tx(UUID, UUID, UUID, TIMESTAMPTZ) TO service_role;
GRANT EXECUTE ON FUNCTION public.reconcile_device_alarms_tx(UUID, UUID, UUID[]) TO service_role;
GRANT EXECUTE ON FUNCTION public.get_alarm_timeline_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.get_alarm_timeline(UUID) TO authenticated, service_role;

-- ----------------------------------------------------------------------------
-- 7. Least-Privilege Table Grants, Column Grants & Row Level Security (RLS)
-- ----------------------------------------------------------------------------
ALTER TABLE public.alarm_quiet_windows ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_permissions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarms ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_followups ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_events ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE
    public.alarm_quiet_windows,
    public.alarm_permissions,
    public.alarms,
    public.alarm_deliveries,
    public.alarm_followups,
    public.alarm_events
FROM anon, authenticated;

-- ALARM QUIET WINDOWS: recipient SELECT only; all writes via Edge Functions.
GRANT SELECT ON public.alarm_quiet_windows TO authenticated;

CREATE POLICY "recipient_reads_own_quiet_windows"
    ON public.alarm_quiet_windows
    FOR SELECT
    TO authenticated
    USING (user_id = (SELECT auth.uid()));

-- ALARM PERMISSIONS: recipient SELECT only (senders use minimal eligibility RPC).
GRANT SELECT ON public.alarm_permissions TO authenticated;

CREATE POLICY "recipient_reads_own_alarm_permissions"
    ON public.alarm_permissions
    FOR SELECT
    TO authenticated
    USING (recipient_user_id = (SELECT auth.uid()));

-- ALARMS: participant SELECT with EXPLICIT NON-INTERNAL COLUMN GRANTS.
-- Restricted internal columns (NEVER exposed directly to PostgREST / Realtime):
--   target_device_id, scheduled_device_id, migration_state, migration_target_device_id,
--   migration_seq, cancel_reason, failure_reason, unconfirmed_reason, expiry_outcome,
--   scheduling_precision, repeat_rule, idempotency_key, cancelled_by_user_id.
GRANT SELECT (
    id,
    alarm_type,
    requested_by_user_id,
    recipient_user_id,
    circle_id,
    scheduled_at,
    timezone_id,
    label,
    confirmation_method,
    status,
    state_version,
    request_expires_at,
    device_scheduled_at,
    follow_up_enabled,
    follow_up_delay_minutes,
    triggered_at,
    stopped_at,
    confirmed_at,
    cancellation_requested_at,
    cancelled_at,
    created_at,
    updated_at
) ON public.alarms TO authenticated;

CREATE POLICY "alarm_participants_read"
    ON public.alarms
    FOR SELECT
    TO authenticated
    USING (
        requested_by_user_id = (SELECT auth.uid())
        OR recipient_user_id = (SELECT auth.uid())
    );

-- ALARM FOLLOW-UPS: recipient SELECT only.
GRANT SELECT ON public.alarm_followups TO authenticated;

CREATE POLICY "recipient_reads_own_alarm_followups"
    ON public.alarm_followups
    FOR SELECT
    TO authenticated
    USING (recipient_user_id = (SELECT auth.uid()));

-- ALARM DELIVERIES & ALARM EVENTS:
-- RLS enabled, ZERO client policies, ZERO client grants (service_role only).
-- Participants inspect safe event timelines exclusively via get_alarm_timeline().

-- ----------------------------------------------------------------------------
-- 8. Realtime Publication (invalidation hints only; RLS + column grants enforced)
-- ----------------------------------------------------------------------------
ALTER PUBLICATION supabase_realtime ADD TABLE public.alarms;

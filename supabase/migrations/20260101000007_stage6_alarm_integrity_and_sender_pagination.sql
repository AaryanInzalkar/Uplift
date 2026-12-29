-- ============================================================================
-- Uplift Stage 6 — Subphase 3.D.0: Alarm Physical-Delete Protection, Scope
-- Immutability, Server-Controlled xid8 Change Tracking, Lifecycle NULL/Reason
-- Guards & Frozen-Window Sender Recovery Pagination RPC
--
-- Migration: 20260101000007_stage6_alarm_integrity_and_sender_pagination.sql
--
-- Forward-only additive migration (preserves Migrations 001-006 and all data):
-- 1. Revokes DELETE & TRUNCATE on `public.alarms` from PUBLIC, anon,
--    authenticated, and service_role.
-- 2. Adds rejecting BEFORE DELETE (row) and BEFORE TRUNCATE (statement)
--    triggers raising `ALARM_PHYSICAL_DELETE_FORBIDDEN` (P0001) as defense in
--    depth against accidental owner / SECURITY DEFINER deletion.
-- 3. Adds `public.alarms.last_change_xid xid8 NOT NULL DEFAULT pg_current_xact_id()`
--    with composite partial B-tree index `alarms_sender_change_xid_idx`.
-- 4. Adds BEFORE INSERT OR UPDATE trigger enforcing immutability of
--    `(id, alarm_type, requested_by_user_id, recipient_user_id, created_at)`
--    (allows `circle_id -> NULL` on Circle deletion) and unconditionally
--    overwriting `NEW.last_change_xid := pg_current_xact_id()`.
-- 5. Replaces `record_alarm_lifecycle_event_tx` IN PLACE with the 3 audited
--    NULL/reason guards preventing infinite `unconfirmed_reason` flip-flops
--    and SQL three-valued NULL bypasses.
-- 6. Adds read-only `list_sender_remote_alarms_page_tx` supporting `base`
--    (`created_at DESC, id DESC`) and frozen-window `window`
--    (`[low_xid, upper_xid)` ordered strictly by `xid8`, never aliasing
--    `last_change_xid::text` as `last_change_xid`).
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Revoke DELETE & TRUNCATE from all application roles
-- ----------------------------------------------------------------------------
REVOKE DELETE, TRUNCATE ON TABLE public.alarms
    FROM PUBLIC, anon, authenticated, service_role;

-- ----------------------------------------------------------------------------
-- 2. Rejecting BEFORE DELETE & BEFORE TRUNCATE triggers (defense in depth)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.alarms_reject_physical_delete()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    RAISE EXCEPTION 'ALARM_PHYSICAL_DELETE_FORBIDDEN' USING ERRCODE = 'P0001';
END;
$$;

REVOKE ALL ON FUNCTION public.alarms_reject_physical_delete()
    FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS alarms_forbid_delete ON public.alarms;
CREATE TRIGGER alarms_forbid_delete
    BEFORE DELETE ON public.alarms
    FOR EACH ROW EXECUTE FUNCTION public.alarms_reject_physical_delete();

DROP TRIGGER IF EXISTS alarms_forbid_truncate ON public.alarms;
CREATE TRIGGER alarms_forbid_truncate
    BEFORE TRUNCATE ON public.alarms
    FOR EACH STATEMENT EXECUTE FUNCTION public.alarms_reject_physical_delete();

-- ----------------------------------------------------------------------------
-- 3. Server-controlled xid8 change tracking + partial composite B-tree index
-- ----------------------------------------------------------------------------
ALTER TABLE public.alarms
    ADD COLUMN last_change_xid xid8 NOT NULL DEFAULT pg_current_xact_id();

CREATE INDEX alarms_sender_change_xid_idx
    ON public.alarms (requested_by_user_id, last_change_xid ASC, id ASC)
    WHERE alarm_type = 'remote';

-- ----------------------------------------------------------------------------
-- 4. Scope immutability + unconditional last_change_xid stamping trigger
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.alarms_enforce_immutability_and_xid()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.id IS DISTINCT FROM OLD.id
           OR NEW.alarm_type IS DISTINCT FROM OLD.alarm_type
           OR NEW.requested_by_user_id IS DISTINCT FROM OLD.requested_by_user_id
           OR NEW.recipient_user_id IS DISTINCT FROM OLD.recipient_user_id
           OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION 'ALARM_IMMUTABLE_COLUMN_MODIFIED' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    -- Always overwrite caller-supplied values with the top-level transaction XID.
    NEW.last_change_xid := pg_current_xact_id();
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.alarms_enforce_immutability_and_xid()
    FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS alarms_enforce_immutability_and_xid ON public.alarms;
CREATE TRIGGER alarms_enforce_immutability_and_xid
    BEFORE INSERT OR UPDATE ON public.alarms
    FOR EACH ROW EXECUTE FUNCTION public.alarms_enforce_immutability_and_xid();

-- ----------------------------------------------------------------------------
-- 5. Replace record_alarm_lifecycle_event_tx with the 3 audited NULL/reason guards
-- ----------------------------------------------------------------------------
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
    -- Guard 1 (NULL-safe): reject NULL or unsupported p_event_type.
    IF p_event_type IS NULL OR p_event_type NOT IN ('triggered', 'confirm_wakeup', 'unconfirmed') THEN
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
            IF v_alarm.unconfirmed_reason IS DISTINCT FROM 'server_timeout' THEN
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
            IF v_alarm.expiry_outcome IS DISTINCT FROM 'unconfirmed_past_scheduled_time'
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
    -- Guard 2 (NULL-safe): reject NULL or unexpected p_unconfirmed_reason.
    IF p_unconfirmed_reason IS NULL OR p_unconfirmed_reason NOT IN ('auto_silenced', 'window_expired_local') THEN
        RAISE EXCEPTION 'INVALID_UNCONFIRMED_REASON' USING ERRCODE = 'P0001';
    END IF;

    IF v_alarm.status = 'unconfirmed' AND v_alarm.unconfirmed_reason = p_unconfirmed_reason THEN
        RETURN jsonb_build_object('alarm_id', v_alarm.id, 'status', 'unconfirmed', 'unconfirmed_reason', v_alarm.unconfirmed_reason, 'state_version', v_alarm.state_version, 'replayed', TRUE);
    END IF;

    IF v_alarm.status = 'expired' THEN
        IF v_alarm.scheduled_device_id IS NULL THEN
            RAISE EXCEPTION 'ALARM_NOT_SCHEDULED' USING ERRCODE = 'P0001';
        END IF;
        IF v_alarm.expiry_outcome IS DISTINCT FROM 'unconfirmed_past_scheduled_time'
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
    -- Guard 3 (NULL-safe one-way refinement): only `unconfirmed(server_timeout)` may refine;
    -- `auto_silenced`, `window_expired_local`, and legacy NULL are strictly absorbing.
    ELSIF v_alarm.status = 'unconfirmed' THEN
        IF v_alarm.unconfirmed_reason IS DISTINCT FROM 'server_timeout' THEN
            RAISE EXCEPTION 'INVALID_STATE_TRANSITION' USING ERRCODE = 'P0001';
        END IF;
    ELSIF v_alarm.status <> 'triggered' THEN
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

REVOKE ALL ON FUNCTION public.record_alarm_lifecycle_event_tx(UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.record_alarm_lifecycle_event_tx(UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 6. Read-Only Frozen-Window Sender Recovery Pagination RPC (service_role only)
--    IMPORTANT: NEVER alias `last_change_xid::text` as `last_change_xid` so
--    PostgreSQL sorts using native `xid8_ops` B-tree ordering.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.list_sender_remote_alarms_page_tx(
    p_sender_id UUID,
    p_mode TEXT,
    p_limit INTEGER DEFAULT 50,
    p_cursor_created_at TIMESTAMPTZ DEFAULT NULL,
    p_cursor_id UUID DEFAULT NULL,
    p_window_low_xid TEXT DEFAULT NULL,
    p_window_upper_xid TEXT DEFAULT NULL,
    p_cursor_xid TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_limit INTEGER := COALESCE(p_limit, 50);
    v_base_xmin TEXT := NULL;
    v_p1_end_xmax TEXT := NULL;
    v_low_xid xid8;
    v_upper_xid xid8;
    v_cursor_xid xid8;
    v_has_more BOOLEAN := FALSE;
    v_rows JSONB := '[]'::JSONB;
    v_next_cursor JSONB := NULL;
    v_raw_count INTEGER := 0;
    v_last_row JSONB;
BEGIN
    IF p_sender_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_mode IS NULL OR p_mode NOT IN ('base', 'window') THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF v_limit < 1 OR v_limit > 100 THEN
        RAISE EXCEPTION 'INVALID_LIMIT' USING ERRCODE = 'P0001';
    END IF;

    IF p_mode = 'base' THEN
        IF (p_cursor_created_at IS NULL) <> (p_cursor_id IS NULL) THEN
            RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
        END IF;

        -- Capture base_xmin STRICTLY BEFORE page 1 SELECT.
        IF p_cursor_created_at IS NULL THEN
            v_base_xmin := pg_snapshot_xmin(pg_current_snapshot())::TEXT;
        END IF;

        WITH fetched AS (
            SELECT
                a.id,
                a.requested_by_user_id,
                a.recipient_user_id,
                a.circle_id,
                a.scheduled_at,
                a.timezone_id,
                a.label,
                a.confirmation_method,
                a.status,
                a.state_version,
                a.request_expires_at,
                a.device_scheduled_at,
                a.follow_up_enabled,
                a.follow_up_delay_minutes,
                a.triggered_at,
                a.stopped_at,
                a.confirmed_at,
                a.cancellation_requested_at,
                a.cancelled_at,
                a.created_at,
                a.updated_at,
                a.last_change_xid::TEXT AS last_change_xid_text
            FROM public.alarms a
            WHERE a.alarm_type = 'remote'
              AND a.requested_by_user_id = p_sender_id
              AND (
                  p_cursor_created_at IS NULL
                  OR a.created_at < p_cursor_created_at
                  OR (a.created_at = p_cursor_created_at AND a.id < p_cursor_id)
              )
            ORDER BY a.created_at DESC, a.id DESC
            LIMIT v_limit + 1
        ),
        trimmed AS (
            SELECT * FROM fetched
            ORDER BY created_at DESC, id DESC
            LIMIT v_limit
        )
        SELECT
            (SELECT COUNT(*)::INTEGER FROM fetched),
            COALESCE(
                (SELECT jsonb_agg(
                    jsonb_build_object(
                        'alarm_id', t.id,
                        'role', 'sent',
                        'requested_by_user_id', t.requested_by_user_id,
                        'recipient_user_id', t.recipient_user_id,
                        'circle_id', t.circle_id,
                        'scheduled_at', t.scheduled_at,
                        'timezone_id', t.timezone_id,
                        'label', t.label,
                        'confirmation_method', t.confirmation_method,
                        'status', t.status,
                        'state_version', t.state_version,
                        'request_expires_at', t.request_expires_at,
                        'device_scheduled_at', t.device_scheduled_at,
                        'follow_up_enabled', t.follow_up_enabled,
                        'follow_up_delay_minutes', t.follow_up_delay_minutes,
                        'triggered_at', t.triggered_at,
                        'stopped_at', t.stopped_at,
                        'confirmed_at', t.confirmed_at,
                        'cancellation_requested_at', t.cancellation_requested_at,
                        'cancelled_at', t.cancelled_at,
                        'created_at', t.created_at,
                        'updated_at', t.updated_at,
                        'last_change_xid', t.last_change_xid_text
                    ) ORDER BY t.created_at DESC, t.id DESC
                ) FROM trimmed t),
                '[]'::JSONB
            )
        INTO v_raw_count, v_rows;

        v_has_more := v_raw_count > v_limit;
        IF v_has_more AND jsonb_array_length(v_rows) > 0 THEN
            v_last_row := v_rows -> (jsonb_array_length(v_rows) - 1);
            v_next_cursor := jsonb_build_object(
                'created_at', v_last_row ->> 'created_at',
                'id', v_last_row ->> 'alarm_id'
            );
        ELSE
            -- Capture p1_end_xmax STRICTLY AFTER final Phase 1 page SELECT.
            v_p1_end_xmax := pg_snapshot_xmax(pg_current_snapshot())::TEXT;
        END IF;

        RETURN jsonb_build_object(
            'mode', 'base',
            'alarms', v_rows,
            'has_more', v_has_more,
            'next_cursor', v_next_cursor,
            'base_xmin', v_base_xmin,
            'p1_end_xmax', v_p1_end_xmax,
            'window_low_xid', NULL,
            'window_upper_xid', NULL,
            'current_snapshot_xmin', pg_snapshot_xmin(pg_current_snapshot())::TEXT
        );
    END IF;

    -- p_mode = 'window': strictly frozen half-open [window_low_xid, window_upper_xid)
    IF p_window_low_xid IS NULL OR p_window_low_xid !~ '^[0-9]+$' THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF (p_cursor_xid IS NULL) <> (p_cursor_id IS NULL) THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_cursor_xid IS NOT NULL AND p_cursor_xid !~ '^[0-9]+$' THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_window_upper_xid IS NOT NULL AND p_window_upper_xid !~ '^[0-9]+$' THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    v_low_xid := p_window_low_xid::xid8;
    -- Capture frozen upper xmin STRICTLY BEFORE Page 1 SELECT when omitted.
    v_upper_xid := COALESCE(p_window_upper_xid::xid8, pg_snapshot_xmin(pg_current_snapshot()));
    v_cursor_xid := p_cursor_xid::xid8;

    WITH fetched AS (
        SELECT
            a.id,
            a.requested_by_user_id,
            a.recipient_user_id,
            a.circle_id,
            a.scheduled_at,
            a.timezone_id,
            a.label,
            a.confirmation_method,
            a.status,
            a.state_version,
            a.request_expires_at,
            a.device_scheduled_at,
            a.follow_up_enabled,
            a.follow_up_delay_minutes,
            a.triggered_at,
            a.stopped_at,
            a.confirmed_at,
            a.cancellation_requested_at,
            a.cancelled_at,
            a.created_at,
            a.updated_at,
            a.last_change_xid AS change_xid_raw,
            a.last_change_xid::TEXT AS last_change_xid_text
        FROM public.alarms a
        WHERE a.alarm_type = 'remote'
          AND a.requested_by_user_id = p_sender_id
          AND a.last_change_xid >= v_low_xid
          AND a.last_change_xid < v_upper_xid
          AND (
              v_cursor_xid IS NULL
              OR a.last_change_xid > v_cursor_xid
              OR (a.last_change_xid = v_cursor_xid AND a.id > p_cursor_id)
          )
        ORDER BY a.last_change_xid ASC, a.id ASC
        LIMIT v_limit + 1
    ),
    trimmed AS (
        SELECT * FROM fetched
        ORDER BY change_xid_raw ASC, id ASC
        LIMIT v_limit
    )
    SELECT
        (SELECT COUNT(*)::INTEGER FROM fetched),
        COALESCE(
            (SELECT jsonb_agg(
                jsonb_build_object(
                    'alarm_id', t.id,
                    'role', 'sent',
                    'requested_by_user_id', t.requested_by_user_id,
                    'recipient_user_id', t.recipient_user_id,
                    'circle_id', t.circle_id,
                    'scheduled_at', t.scheduled_at,
                    'timezone_id', t.timezone_id,
                    'label', t.label,
                    'confirmation_method', t.confirmation_method,
                    'status', t.status,
                    'state_version', t.state_version,
                    'request_expires_at', t.request_expires_at,
                    'device_scheduled_at', t.device_scheduled_at,
                    'follow_up_enabled', t.follow_up_enabled,
                    'follow_up_delay_minutes', t.follow_up_delay_minutes,
                    'triggered_at', t.triggered_at,
                    'stopped_at', t.stopped_at,
                    'confirmed_at', t.confirmed_at,
                    'cancellation_requested_at', t.cancellation_requested_at,
                    'cancelled_at', t.cancelled_at,
                    'created_at', t.created_at,
                    'updated_at', t.updated_at,
                    'last_change_xid', t.last_change_xid_text
                ) ORDER BY t.change_xid_raw ASC, t.id ASC
            ) FROM trimmed t),
            '[]'::JSONB
        )
    INTO v_raw_count, v_rows;

    v_has_more := v_raw_count > v_limit;
    IF v_has_more AND jsonb_array_length(v_rows) > 0 THEN
        v_last_row := v_rows -> (jsonb_array_length(v_rows) - 1);
        v_next_cursor := jsonb_build_object(
            'xid', v_last_row ->> 'last_change_xid',
            'id', v_last_row ->> 'alarm_id'
        );
    END IF;

    RETURN jsonb_build_object(
        'mode', 'window',
        'alarms', v_rows,
        'has_more', v_has_more,
        'next_cursor', v_next_cursor,
        'base_xmin', NULL,
        'p1_end_xmax', NULL,
        'window_low_xid', v_low_xid::TEXT,
        'window_upper_xid', v_upper_xid::TEXT,
        'current_snapshot_xmin', pg_snapshot_xmin(pg_current_snapshot())::TEXT
    );
END;
$$;

REVOKE ALL ON FUNCTION public.list_sender_remote_alarms_page_tx(UUID, TEXT, INTEGER, TIMESTAMPTZ, UUID, TEXT, TEXT, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.list_sender_remote_alarms_page_tx(UUID, TEXT, INTEGER, TIMESTAMPTZ, UUID, TEXT, TEXT, TEXT)
    TO service_role;

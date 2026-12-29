-- ============================================================================
-- Uplift Stage 6 — Gate R1: Durable Device-Session Security, Immutable
-- Revocation History, In-Place FCM Token Rotation, Logout Revocation,
-- PostgREST Column Least-Privilege & alarm-device-sync Session Binding
--
-- Migration: 20260101000009_stage6_device_session_security.sql
--
-- Forward-only additive migration (preserves Migrations 001-008 and all data):
-- 1. Creates append-only `public.device_revocation_events` (RLS enabled, zero
--    client access, UPDATE/DELETE/TRUNCATE forbidden via trigger + revokes).
--    Deletion/retention policy: `user_id`, `device_id`, `revoked_session_id`,
--    and `actor_user_id` are stored as logical immutable UUID references (zero
--    PII — no email, display name, or FCM token) so legitimate account/device
--    deletions succeed cleanly without violating revocation immutability.
-- 2. Adds `public.devices.auth_session_id UUID` and `revocation_reason TEXT`
--    with conservative atomic backfill (legacy `revoked:%` -> `token_rebound`
--    without user-revocation event; other revoked rows -> `user_revoked` with
--    immutable historical event and nullable `revoked_session_id`; active
--    legacy rows stay unbound `auth_session_id IS NULL`).
-- 3. Replaces full-table `SELECT` grant on `public.devices` for `authenticated`
--    with explicit safe-column grant (hides `fcm_token`, `auth_session_id`,
--    `revocation_reason`).
-- 4. Adds service-role-only helpers:
--      - `assert_active_device_session_tx`
--      - `assert_device_management_session_tx`
-- 5. Adds/updates device lifecycle RPCs preserving global lock order
--    `L1(device_token) -> L2(device_user ASC) -> L3(remote_alarm_recipient) ->
--     L4_NKU -> L4_UPD(<=1 row) -> L5 / L6`:
--      - `register_device_v2_tx`
--      - `rotate_device_fcm_token_tx`
--      - `logout_revoke_device_tx`
--      - `upsert_device_registration` (9-arg retained; stamps `token_rebound`)
--      - `revoke_device_registration` (3-arg retained; records history) +
--        `revoke_device_registration_v2_tx`
--      - `issue_device_re_enrollment_auth_tx` (7-arg; enforces durable history)
--      - `re_enroll_revoked_device_tx` (11-arg; binds session, keeps history) +
--        `re_enroll_revoked_device_v2_tx` (12-arg; rejects tainted caller)
--      - `set_primary_device_and_start_migration_v2_tx`
--      - `revoke_device_and_force_migrate_tx` (2-arg; records history) +
--        `revoke_device_and_force_migrate_v2_tx`
-- 6. Fixes two confirmed SQL bugs in place:
--      - `report_alarm_scheduling_failed_tx`: requires non-null active device
--        and validates alarm target device (`DEVICE_NOT_AUTHORIZED_FOR_ALARM`).
--      - `confirm_migration_release_tx`: requires non-null active device owned
--        by caller (`DEVICE_REVOKED_OR_INVALID`).
-- 7. Adds session-bound `_v2_tx` wrappers for all 7 device-acting
--    `alarm-device-sync` RPCs.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Immutable Append-Only Device Revocation History
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS public.device_revocation_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL,
    device_id UUID NOT NULL,
    revoked_session_id UUID,
    reason TEXT NOT NULL CHECK (reason IN ('user_revoked', 'logout')),
    revoked_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    actor_user_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX IF NOT EXISTS device_revocation_events_user_session_idx
    ON public.device_revocation_events (user_id, revoked_session_id)
    WHERE revoked_session_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS device_revocation_events_user_revoked_at_idx
    ON public.device_revocation_events (user_id, revoked_at DESC);

ALTER TABLE public.device_revocation_events ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE public.device_revocation_events
    FROM PUBLIC, anon, authenticated;
REVOKE UPDATE, DELETE, TRUNCATE ON TABLE public.device_revocation_events
    FROM service_role;

CREATE OR REPLACE FUNCTION public.device_revocation_events_forbid_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    RAISE EXCEPTION 'REVOCATION_HISTORY_IMMUTABLE' USING ERRCODE = 'P0001';
END;
$$;

REVOKE ALL ON FUNCTION public.device_revocation_events_forbid_mutation()
    FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS device_revocation_events_forbid_update_delete ON public.device_revocation_events;
CREATE TRIGGER device_revocation_events_forbid_update_delete
    BEFORE UPDATE OR DELETE ON public.device_revocation_events
    FOR EACH ROW EXECUTE FUNCTION public.device_revocation_events_forbid_mutation();

DROP TRIGGER IF EXISTS device_revocation_events_forbid_truncate ON public.device_revocation_events;
CREATE TRIGGER device_revocation_events_forbid_truncate
    BEFORE TRUNCATE ON public.device_revocation_events
    FOR EACH STATEMENT EXECUTE FUNCTION public.device_revocation_events_forbid_mutation();

-- ----------------------------------------------------------------------------
-- 2. Additive Columns & Conservative Backfill on public.devices
-- ----------------------------------------------------------------------------
ALTER TABLE public.devices
    ADD COLUMN IF NOT EXISTS auth_session_id UUID,
    ADD COLUMN IF NOT EXISTS revocation_reason TEXT
        CHECK (revocation_reason IS NULL OR revocation_reason IN ('user_revoked', 'logout', 'token_rebound'));

CREATE INDEX IF NOT EXISTS devices_user_session_idx
    ON public.devices (user_id, auth_session_id)
    WHERE auth_session_id IS NOT NULL;

-- Backfill legacy revoked rows conservatively.
UPDATE public.devices
SET revocation_reason = 'token_rebound'
WHERE revoked_at IS NOT NULL
  AND revocation_reason IS NULL
  AND fcm_token LIKE 'revoked:%';

UPDATE public.devices
SET revocation_reason = 'user_revoked'
WHERE revoked_at IS NOT NULL
  AND revocation_reason IS NULL
  AND fcm_token NOT LIKE 'revoked:%';

-- Seed immutable historical revocation records for non-token-rebound rows only.
INSERT INTO public.device_revocation_events (
    user_id,
    device_id,
    revoked_session_id,
    reason,
    revoked_at,
    actor_user_id
)
SELECT
    d.user_id,
    d.id,
    NULL,
    'user_revoked',
    d.revoked_at,
    NULL
FROM public.devices d
WHERE d.revoked_at IS NOT NULL
  AND d.revocation_reason = 'user_revoked'
  AND NOT EXISTS (
      SELECT 1
      FROM public.device_revocation_events e
      WHERE e.user_id = d.user_id
        AND e.device_id = d.id
        AND e.revoked_at = d.revoked_at
  );

-- ----------------------------------------------------------------------------
-- 3. Column-Level Least Privilege on public.devices
--    Hides fcm_token, auth_session_id, and revocation_reason from authenticated.
-- ----------------------------------------------------------------------------
REVOKE SELECT ON TABLE public.devices FROM authenticated;
GRANT SELECT (
    id,
    user_id,
    platform,
    device_name,
    app_version,
    os_version,
    is_primary_alarm_device,
    notifications_enabled,
    exact_alarm_available,
    last_seen_at,
    revoked_at,
    created_at,
    updated_at
) ON TABLE public.devices TO authenticated;

-- ----------------------------------------------------------------------------
-- 4. Service-Role-Only Session & Freshness Guard Helpers
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.assert_active_device_session_tx(
    p_user_id UUID,
    p_device_id UUID,
    p_session_id UUID
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_device public.devices;
BEGIN
    IF p_user_id IS NULL OR p_device_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 1. Permanent per-session revocation check (survives device re-enrollment).
    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 2. Verify GoTrue session is still live.
    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    -- 3. Verify target device exists, belongs to user, is active, and is bound to this session.
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
      AND d.revoked_at IS NULL;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF v_device.auth_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_SESSION_BINDING_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    IF v_device.auth_session_id <> p_session_id THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    RETURN v_device;
END;
$$;

REVOKE ALL ON FUNCTION public.assert_active_device_session_tx(UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.assert_active_device_session_tx(UUID, UUID, UUID)
    TO service_role;

CREATE OR REPLACE FUNCTION public.assert_device_management_session_tx(
    p_user_id UUID,
    p_session_id UUID,
    p_max_auth_age_seconds INTEGER DEFAULT 300
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_latest_revoked_at TIMESTAMPTZ;
    v_fresh JSONB;
    v_amr_at TIMESTAMPTZ;
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 1. Permanent per-session revocation check.
    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 2. Verify GoTrue session is still live.
    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    -- 3. If any applicable revocation history exists for this user, strictly require
    --    fresh password auth (<= 300s) at or after the latest revocation event.
    --    Never accept email/signup, recovery, or an active sibling device as substitute.
    SELECT MAX(e.revoked_at)
    INTO v_latest_revoked_at
    FROM public.device_revocation_events e
    WHERE e.user_id = p_user_id;

    IF v_latest_revoked_at IS NOT NULL THEN
        v_fresh := public.verify_fresh_password_session_tx(
            p_user_id,
            p_session_id,
            p_max_auth_age_seconds
        );
        v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;
        IF v_amr_at < v_latest_revoked_at THEN
            RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
        END IF;
    END IF;
END;
$$;

REVOKE ALL ON FUNCTION public.assert_device_management_session_tx(UUID, UUID, INTEGER)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.assert_device_management_session_tx(UUID, UUID, INTEGER)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 5. Device Lifecycle RPCs
-- ----------------------------------------------------------------------------

-- 5.1 Session-bound device registration (Edge Function `action = "register"`)
--     Lock order: L1(device_token) -> non-locking owner lookup -> L2(ASC) -> L4_NKU
CREATE OR REPLACE FUNCTION public.register_device_v2_tx(
    p_user_id UUID,
    p_session_id UUID,
    p_platform TEXT,
    p_fcm_token TEXT,
    p_device_name TEXT DEFAULT NULL,
    p_app_version TEXT DEFAULT NULL,
    p_os_version TEXT DEFAULT NULL,
    p_is_primary_alarm_device BOOLEAN DEFAULT NULL,
    p_notifications_enabled BOOLEAN DEFAULT TRUE,
    p_exact_alarm_available BOOLEAN DEFAULT FALSE,
    p_max_auth_age_seconds INTEGER DEFAULT 300
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_token TEXT := trim(COALESCE(p_fcm_token, ''));
    v_token_owner UUID;
    v_lock_user UUID;
    v_existing public.devices;
    v_has_existing BOOLEAN := FALSE;
    v_latest_revoked_at TIMESTAMPTZ;
    v_fresh JSONB;
    v_amr_at TIMESTAMPTZ;
    v_has_active_primary BOOLEAN;
    v_make_primary BOOLEAN;
    v_rebound_from UUID := NULL;
    v_result public.devices;
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_platform IS NULL OR p_platform NOT IN ('android', 'ios') THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF char_length(v_token) = 0 OR char_length(v_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- 1. L1: Lock token first.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_token, 0));

    -- 2. Non-locking owner lookup under L1 so L2 locks are acquired before L4.
    SELECT d.user_id
    INTO v_token_owner
    FROM public.devices d
    WHERE d.fcm_token = v_token;

    -- 3. L2: Lock distinct user IDs in deterministic ascending UUID order.
    FOR v_lock_user IN
        SELECT DISTINCT u.uid
        FROM (VALUES (p_user_id), (v_token_owner)) AS u(uid)
        WHERE u.uid IS NOT NULL
        ORDER BY u.uid
    LOOP
        PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || v_lock_user::TEXT, 0));
    END LOOP;

    -- 4. Reject permanently revoked session or dead GoTrue session.
    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    -- 5. L4_NKU: Revalidate token row under L1 + L2(ASC).
    SELECT *
    INTO v_existing
    FROM public.devices d
    WHERE d.fcm_token = v_token
    FOR NO KEY UPDATE;
    v_has_existing := FOUND;

    -- 6. R6 invariant: ordinary registration NEVER silently reactivates a revoked device.
    IF v_has_existing AND v_existing.user_id = p_user_id AND v_existing.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 7. Check durable user revocation watermark (both 'user_revoked' and 'logout').
    SELECT MAX(e.revoked_at)
    INTO v_latest_revoked_at
    FROM public.device_revocation_events e
    WHERE e.user_id = p_user_id;

    -- Branch A: Same-user ACTIVE device matching exact token.
    IF v_has_existing AND v_existing.user_id = p_user_id THEN
        IF v_existing.auth_session_id IS NOT NULL AND v_existing.auth_session_id = p_session_id THEN
            -- Idempotent update for the owning bound session (even past 300s).
            NULL;
        ELSIF v_existing.auth_session_id IS NULL THEN
            -- Unbound legacy active row: seamless bind only if zero revocation history.
            IF v_latest_revoked_at IS NOT NULL THEN
                v_fresh := public.verify_fresh_password_session_tx(
                    p_user_id,
                    p_session_id,
                    p_max_auth_age_seconds
                );
                v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;
                IF v_amr_at < v_latest_revoked_at THEN
                    RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
                END IF;
            END IF;
        ELSE
            -- Active device bound to a different session: require fresh password auth.
            v_fresh := public.verify_fresh_password_session_tx(
                p_user_id,
                p_session_id,
                p_max_auth_age_seconds
            );
            v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;
            IF v_latest_revoked_at IS NOT NULL AND v_amr_at < v_latest_revoked_at THEN
                RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
            END IF;
        END IF;

        SELECT EXISTS (
            SELECT 1
            FROM public.devices d
            WHERE d.user_id = p_user_id
              AND d.revoked_at IS NULL
              AND d.is_primary_alarm_device = TRUE
              AND d.id <> v_existing.id
        )
        INTO v_has_active_primary;

        v_make_primary := CASE
            WHEN p_is_primary_alarm_device IS TRUE THEN TRUE
            WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
            ELSE NOT v_has_active_primary
        END;

        IF v_make_primary THEN
            UPDATE public.devices
            SET is_primary_alarm_device = FALSE, updated_at = v_now
            WHERE user_id = p_user_id
              AND revoked_at IS NULL
              AND is_primary_alarm_device = TRUE
              AND id <> v_existing.id;
        END IF;

        UPDATE public.devices
        SET
            platform = p_platform,
            device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
            app_version = NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
            os_version = NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
            is_primary_alarm_device = v_make_primary,
            notifications_enabled = COALESCE(p_notifications_enabled, TRUE),
            exact_alarm_available = COALESCE(p_exact_alarm_available, FALSE),
            auth_session_id = p_session_id,
            last_seen_at = v_now,
            updated_at = v_now
        WHERE id = v_existing.id
        RETURNING * INTO v_result;

        RETURN v_result;
    END IF;

    -- Branch B: New device INSERT (or cross-user token rebind).
    IF v_latest_revoked_at IS NOT NULL THEN
        v_fresh := public.verify_fresh_password_session_tx(
            p_user_id,
            p_session_id,
            p_max_auth_age_seconds
        );
        v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;
        IF v_amr_at < v_latest_revoked_at THEN
            RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    IF v_has_existing AND v_existing.user_id <> p_user_id THEN
        v_rebound_from := v_existing.user_id;

        UPDATE public.devices
        SET
            revoked_at = COALESCE(revoked_at, v_now),
            revocation_reason = 'token_rebound',
            is_primary_alarm_device = FALSE,
            fcm_token = 'revoked:' || v_existing.id::TEXT || ':' ||
                FLOOR(EXTRACT(EPOCH FROM v_now) * 1000)::BIGINT::TEXT,
            updated_at = v_now
        WHERE id = v_existing.id;

        INSERT INTO public.security_audit_events (
            actor_user_id,
            target_user_id,
            action,
            entity_type,
            entity_id,
            metadata
        )
        VALUES (
            p_user_id,
            v_rebound_from,
            'device_token_rebound',
            'device',
            v_existing.id,
            jsonb_build_object('platform', p_platform)
        );
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND d.is_primary_alarm_device = TRUE
    )
    INTO v_has_active_primary;

    v_make_primary := CASE
        WHEN p_is_primary_alarm_device IS TRUE THEN TRUE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE NOT v_has_active_primary
    END;

    IF v_make_primary THEN
        UPDATE public.devices
        SET is_primary_alarm_device = FALSE, updated_at = v_now
        WHERE user_id = p_user_id
          AND revoked_at IS NULL
          AND is_primary_alarm_device = TRUE;
    END IF;

    INSERT INTO public.devices (
        user_id,
        platform,
        device_name,
        fcm_token,
        app_version,
        os_version,
        is_primary_alarm_device,
        notifications_enabled,
        exact_alarm_available,
        auth_session_id,
        revocation_reason,
        last_seen_at,
        revoked_at
    )
    VALUES (
        p_user_id,
        p_platform,
        NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
        v_token,
        NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
        NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
        v_make_primary,
        COALESCE(p_notifications_enabled, TRUE),
        COALESCE(p_exact_alarm_available, FALSE),
        p_session_id,
        NULL,
        v_now,
        NULL
    )
    RETURNING * INTO v_result;

    RETURN v_result;
END;
$$;

REVOKE ALL ON FUNCTION public.register_device_v2_tx(UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN, INTEGER)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.register_device_v2_tx(UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN, INTEGER)
    TO service_role;

-- 5.2 In-place FCM token rotation (preserves id, primary status, auth_session_id & all FKs)
--     Lock order: L1(device_token:<new>) -> L2(device_user) -> L4_NKU -> L4_UPD(<=1 row)
CREATE OR REPLACE FUNCTION public.rotate_device_fcm_token_tx(
    p_user_id UUID,
    p_session_id UUID,
    p_device_id UUID,
    p_new_fcm_token TEXT,
    p_device_name TEXT DEFAULT NULL,
    p_app_version TEXT DEFAULT NULL,
    p_os_version TEXT DEFAULT NULL,
    p_notifications_enabled BOOLEAN DEFAULT NULL,
    p_exact_alarm_available BOOLEAN DEFAULT NULL
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_new_token TEXT := trim(COALESCE(p_new_fcm_token, ''));
    v_device public.devices;
    v_result public.devices;
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL OR p_device_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF char_length(v_new_token) = 0 OR char_length(v_new_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- 1. L1: Serialize concurrent claims of target FCM token.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_new_token, 0));

    -- 2. L2: Serialize device lifecycle mutations for caller.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    -- 3. Reject permanently revoked session or dead GoTrue session.
    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    -- 4. L4_NKU: Lock target device row.
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
      AND d.revoked_at IS NULL
    FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF v_device.auth_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_SESSION_BINDING_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    IF v_device.auth_session_id <> p_session_id THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 5. Idempotent retry fast path (non-key update only -> remains FOR NO KEY UPDATE).
    IF v_device.fcm_token = v_new_token THEN
        UPDATE public.devices
        SET
            device_name = COALESCE(NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''), device_name),
            app_version = COALESCE(NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''), app_version),
            os_version = COALESCE(NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''), os_version),
            notifications_enabled = COALESCE(p_notifications_enabled, notifications_enabled),
            exact_alarm_available = COALESCE(p_exact_alarm_available, exact_alarm_available),
            last_seen_at = v_now,
            updated_at = v_now
        WHERE id = p_device_id
        RETURNING * INTO v_result;

        RETURN v_result;
    END IF;

    -- 6. Reject collision with ANY other device row (active OR revoked, same or other user).
    IF EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.fcm_token = v_new_token
          AND d.id <> p_device_id
    ) THEN
        RAISE EXCEPTION 'FCM_TOKEN_IN_USE' USING ERRCODE = 'P0001';
    END IF;

    -- 7. Single-row L4_UPD in place (never alters id, user_id, primary status, revoked_at, or session).
    BEGIN
        UPDATE public.devices
        SET
            fcm_token = v_new_token,
            device_name = COALESCE(NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''), device_name),
            app_version = COALESCE(NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''), app_version),
            os_version = COALESCE(NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''), os_version),
            notifications_enabled = COALESCE(p_notifications_enabled, notifications_enabled),
            exact_alarm_available = COALESCE(p_exact_alarm_available, exact_alarm_available),
            last_seen_at = v_now,
            updated_at = v_now
        WHERE id = p_device_id
          AND user_id = p_user_id
          AND revoked_at IS NULL
        RETURNING * INTO v_result;
    EXCEPTION
        WHEN unique_violation THEN
            RAISE EXCEPTION 'FCM_TOKEN_IN_USE' USING ERRCODE = 'P0001';
    END;

    -- Audit without raw FCM token or session secret.
    INSERT INTO public.security_audit_events (
        actor_user_id,
        target_user_id,
        action,
        entity_type,
        entity_id,
        metadata
    )
    VALUES (
        p_user_id,
        p_user_id,
        'device_fcm_token_rotated',
        'device',
        p_device_id,
        '{}'::JSONB
    );

    RETURN v_result;
END;
$$;

REVOKE ALL ON FUNCTION public.rotate_device_fcm_token_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.rotate_device_fcm_token_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN)
    TO service_role;

-- 5.3 Voluntary logout revocation (frees token slot + records immutable 'logout' event)
--     Lock order: optional L1(token) -> L2(user) -> L4_NKU -> L4_UPD(<=1 row)
CREATE OR REPLACE FUNCTION public.logout_revoke_device_tx(
    p_user_id UUID,
    p_session_id UUID,
    p_device_id UUID DEFAULT NULL,
    p_fcm_token TEXT DEFAULT NULL
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_token TEXT := NULLIF(trim(COALESCE(p_fcm_token, '')), '');
    v_dev public.devices;
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_device_id IS NULL AND v_token IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF v_token IS NOT NULL AND char_length(v_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    IF v_token IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_token, 0));
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    SELECT *
    INTO v_dev
    FROM public.devices d
    WHERE d.user_id = p_user_id
      AND d.revoked_at IS NULL
      AND (
          (p_device_id IS NOT NULL AND d.id = p_device_id)
          OR (p_device_id IS NULL AND v_token IS NOT NULL AND d.fcm_token = v_token)
      )
    FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RETURN 0;
    END IF;

    -- Never allow one session to logout-revoke another bound session's device.
    IF v_dev.auth_session_id IS NOT NULL AND v_dev.auth_session_id <> p_session_id THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.devices
    SET
        revoked_at = v_now,
        revocation_reason = 'logout',
        is_primary_alarm_device = FALSE,
        fcm_token = 'revoked:' || v_dev.id::TEXT || ':' ||
            FLOOR(EXTRACT(EPOCH FROM v_now) * 1000)::BIGINT::TEXT,
        updated_at = v_now
    WHERE id = v_dev.id;

    INSERT INTO public.device_revocation_events (
        user_id,
        device_id,
        revoked_session_id,
        reason,
        revoked_at,
        actor_user_id
    )
    VALUES (
        p_user_id,
        v_dev.id,
        COALESCE(v_dev.auth_session_id, p_session_id),
        'logout',
        v_now,
        p_user_id
    );

    INSERT INTO public.security_audit_events (
        actor_user_id,
        target_user_id,
        action,
        entity_type,
        entity_id,
        metadata
    )
    VALUES (
        p_user_id,
        p_user_id,
        'device_logout_revoked',
        'device',
        v_dev.id,
        '{}'::JSONB
    );

    RETURN 1;
END;
$$;

REVOKE ALL ON FUNCTION public.logout_revoke_device_tx(UUID, UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.logout_revoke_device_tx(UUID, UUID, UUID, TEXT)
    TO service_role;

-- 5.4 Retain 9-arg upsert_device_registration for service_role SQL tests;
--     stamp revocation_reason = 'token_rebound' on cross-user takeover.
CREATE OR REPLACE FUNCTION public.upsert_device_registration(
    p_user_id UUID,
    p_platform TEXT,
    p_fcm_token TEXT,
    p_device_name TEXT DEFAULT NULL,
    p_app_version TEXT DEFAULT NULL,
    p_os_version TEXT DEFAULT NULL,
    p_is_primary_alarm_device BOOLEAN DEFAULT NULL,
    p_notifications_enabled BOOLEAN DEFAULT TRUE,
    p_exact_alarm_available BOOLEAN DEFAULT FALSE
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_token_owner UUID;
    v_existing public.devices;
    v_has_existing BOOLEAN := FALSE;
    v_result public.devices;
    v_lock_user UUID;
    v_has_active_primary BOOLEAN;
    v_make_primary BOOLEAN;
    v_rebound_from UUID := NULL;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_platform IS NULL OR p_platform NOT IN ('android', 'ios') THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;
    IF p_fcm_token IS NULL OR char_length(trim(p_fcm_token)) = 0 OR char_length(p_fcm_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_fcm_token, 0));

    SELECT d.user_id
    INTO v_token_owner
    FROM public.devices d
    WHERE d.fcm_token = p_fcm_token;

    FOR v_lock_user IN
        SELECT DISTINCT u.uid
        FROM (VALUES (p_user_id), (v_token_owner)) AS u(uid)
        WHERE u.uid IS NOT NULL
        ORDER BY u.uid
    LOOP
        PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || v_lock_user::TEXT, 0));
    END LOOP;

    SELECT *
    INTO v_existing
    FROM public.devices d
    WHERE d.fcm_token = p_fcm_token
    FOR NO KEY UPDATE;
    v_has_existing := FOUND;

    IF v_has_existing AND v_existing.user_id = p_user_id AND v_existing.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF v_has_existing AND v_existing.user_id <> p_user_id THEN
        v_rebound_from := v_existing.user_id;

        UPDATE public.devices
        SET
            revoked_at = COALESCE(revoked_at, NOW()),
            revocation_reason = 'token_rebound',
            is_primary_alarm_device = FALSE,
            fcm_token = 'revoked:' || v_existing.id::TEXT || ':' ||
                FLOOR(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT::TEXT,
            updated_at = NOW()
        WHERE id = v_existing.id;

        INSERT INTO public.security_audit_events (
            actor_user_id,
            target_user_id,
            action,
            entity_type,
            entity_id,
            metadata
        )
        VALUES (
            p_user_id,
            v_rebound_from,
            'device_token_rebound',
            'device',
            v_existing.id,
            jsonb_build_object('platform', p_platform)
        );
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND d.is_primary_alarm_device = TRUE
          AND (v_rebound_from IS NOT NULL OR NOT v_has_existing OR d.id <> v_existing.id)
    )
    INTO v_has_active_primary;

    v_make_primary := CASE
        WHEN p_is_primary_alarm_device IS TRUE THEN TRUE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE NOT v_has_active_primary
    END;

    IF v_make_primary THEN
        UPDATE public.devices
        SET
            is_primary_alarm_device = FALSE,
            updated_at = NOW()
        WHERE user_id = p_user_id
          AND revoked_at IS NULL
          AND is_primary_alarm_device = TRUE
          AND (v_rebound_from IS NOT NULL OR NOT v_has_existing OR id <> v_existing.id);
    END IF;

    IF v_has_existing AND v_existing.user_id = p_user_id THEN
        UPDATE public.devices
        SET
            platform = p_platform,
            device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
            app_version = NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
            os_version = NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
            is_primary_alarm_device = v_make_primary,
            notifications_enabled = COALESCE(p_notifications_enabled, TRUE),
            exact_alarm_available = COALESCE(p_exact_alarm_available, FALSE),
            last_seen_at = NOW(),
            updated_at = NOW()
        WHERE id = v_existing.id
        RETURNING * INTO v_result;
    ELSE
        INSERT INTO public.devices (
            user_id,
            platform,
            device_name,
            fcm_token,
            app_version,
            os_version,
            is_primary_alarm_device,
            notifications_enabled,
            exact_alarm_available,
            last_seen_at,
            revoked_at
        )
        VALUES (
            p_user_id,
            p_platform,
            NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
            p_fcm_token,
            NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
            NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
            v_make_primary,
            COALESCE(p_notifications_enabled, TRUE),
            COALESCE(p_exact_alarm_available, FALSE),
            NOW(),
            NULL
        )
        RETURNING * INTO v_result;
    END IF;

    RETURN v_result;
END;
$$;

REVOKE ALL ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    TO service_role;

-- 5.5 Security revocation (records immutable 'user_revoked' history, keeps fcm_token intact)
CREATE OR REPLACE FUNCTION public.revoke_device_registration(
    p_user_id UUID,
    p_device_id UUID DEFAULT NULL,
    p_fcm_token TEXT DEFAULT NULL
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_count INTEGER := 0;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'user_id is required';
    END IF;
    IF p_device_id IS NULL AND (p_fcm_token IS NULL OR char_length(trim(p_fcm_token)) = 0) THEN
        RAISE EXCEPTION 'device_id or fcm_token is required';
    END IF;

    IF p_fcm_token IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_fcm_token, 0));
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    WITH revoked AS (
        UPDATE public.devices d
        SET
            revoked_at = v_now,
            revocation_reason = 'user_revoked',
            is_primary_alarm_device = FALSE,
            updated_at = v_now
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND (
              (p_device_id IS NOT NULL AND d.id = p_device_id)
              OR (p_fcm_token IS NOT NULL AND d.fcm_token = p_fcm_token)
          )
        RETURNING d.id, d.auth_session_id
    ),
    hist AS (
        INSERT INTO public.device_revocation_events (
            user_id,
            device_id,
            revoked_session_id,
            reason,
            revoked_at,
            actor_user_id
        )
        SELECT
            p_user_id,
            r.id,
            r.auth_session_id,
            'user_revoked',
            v_now,
            p_user_id
        FROM revoked r
        RETURNING device_id
    )
    INSERT INTO public.security_audit_events (
        actor_user_id,
        target_user_id,
        action,
        entity_type,
        entity_id,
        metadata
    )
    SELECT
        p_user_id,
        p_user_id,
        'device_revoked',
        'device',
        r.id,
        '{}'::JSONB
    FROM revoked r;

    GET DIAGNOSTICS v_count = ROW_COUNT;
    RETURN v_count;
END;
$$;

REVOKE ALL ON FUNCTION public.revoke_device_registration(UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_registration(UUID, UUID, TEXT)
    TO service_role;

CREATE OR REPLACE FUNCTION public.revoke_device_registration_v2_tx(
    p_user_id UUID,
    p_caller_session_id UUID,
    p_device_id UUID DEFAULT NULL,
    p_fcm_token TEXT DEFAULT NULL
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_device_management_session_tx(p_user_id, p_caller_session_id, 300);
    RETURN public.revoke_device_registration(p_user_id, p_device_id, p_fcm_token);
END;
$$;

REVOKE ALL ON FUNCTION public.revoke_device_registration_v2_tx(UUID, UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_registration_v2_tx(UUID, UUID, UUID, TEXT)
    TO service_role;

-- 5.6 Issue re-enrollment grant (enforces durable revocation watermark & session taint)
CREATE OR REPLACE FUNCTION public.issue_device_re_enrollment_auth_tx(
    p_user_id UUID,
    p_device_id UUID,
    p_target_fcm_token_hash TEXT,
    p_auth_token_hash TEXT,
    p_session_id UUID,
    p_max_auth_age_seconds INTEGER DEFAULT 300,
    p_ttl_seconds INTEGER DEFAULT 300
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_ttl INTEGER := GREATEST(30, LEAST(COALESCE(p_ttl_seconds, 300), 600));
    v_fresh JSONB;
    v_amr_at TIMESTAMPTZ;
    v_latest_revoked_at TIMESTAMPTZ;
    v_device public.devices;
    v_auth_id UUID;
    v_expires_at TIMESTAMPTZ;
BEGIN
    IF p_user_id IS NULL
       OR p_device_id IS NULL
       OR p_session_id IS NULL
       OR p_target_fcm_token_hash IS NULL
       OR p_target_fcm_token_hash !~ '^[0-9a-f]{64}$'
       OR p_auth_token_hash IS NULL
       OR p_auth_token_hash !~ '^[0-9a-f]{64}$' THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- 1. Verify fresh password authentication (rejects signup/recovery AMR and stale sessions).
    v_fresh := public.verify_fresh_password_session_tx(
        p_user_id,
        p_session_id,
        p_max_auth_age_seconds
    );
    v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;

    -- 2. L2: Lock user's device domain.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    -- 3. L4_NKU: Lock target device row (must belong to caller and be revoked).
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
    FOR NO KEY UPDATE;

    IF NOT FOUND OR v_device.revoked_at IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 4. Pre-revocation check FIRST (preserves 3.D.0 Test 1.4 403 FRESH_AUTH_REQUIRED).
    SELECT MAX(e.revoked_at)
    INTO v_latest_revoked_at
    FROM public.device_revocation_events e
    WHERE e.user_id = p_user_id;

    IF v_amr_at < v_device.revoked_at
       OR (v_latest_revoked_at IS NOT NULL AND v_amr_at < v_latest_revoked_at) THEN
        RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    -- 5. Permanent per-session revocation check.
    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    v_expires_at := v_now + MAKE_INTERVAL(secs => v_ttl);

    INSERT INTO public.device_re_enrollment_authorizations (
        user_id,
        device_id,
        operation,
        target_fcm_token_hash,
        auth_token_hash,
        session_id,
        amr_authenticated_at,
        expires_at
    )
    VALUES (
        p_user_id,
        p_device_id,
        'device_re_enroll',
        p_target_fcm_token_hash,
        p_auth_token_hash,
        p_session_id,
        v_amr_at,
        v_expires_at
    )
    RETURNING id INTO v_auth_id;

    INSERT INTO public.security_audit_events (
        actor_user_id,
        target_user_id,
        action,
        entity_type,
        entity_id,
        metadata
    )
    VALUES (
        p_user_id,
        p_user_id,
        'device_re_enrollment_auth_issued',
        'device',
        p_device_id,
        jsonb_build_object('auth_id', v_auth_id, 'expires_at', v_expires_at)
    );

    RETURN jsonb_build_object(
        'auth_id', v_auth_id,
        'device_id', p_device_id,
        'expires_at', v_expires_at
    );
END;
$$;

REVOKE ALL ON FUNCTION public.issue_device_re_enrollment_auth_tx(UUID, UUID, TEXT, TEXT, UUID, INTEGER, INTEGER)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.issue_device_re_enrollment_auth_tx(UUID, UUID, TEXT, TEXT, UUID, INTEGER, INTEGER)
    TO service_role;

-- 5.7 Atomic single-device re-enrollment (binds auth_session_id, preserves immutable history)
CREATE OR REPLACE FUNCTION public.re_enroll_revoked_device_tx(
    p_user_id UUID,
    p_device_id UUID,
    p_auth_token_hash TEXT,
    p_platform TEXT,
    p_new_fcm_token TEXT,
    p_device_name TEXT DEFAULT NULL,
    p_app_version TEXT DEFAULT NULL,
    p_os_version TEXT DEFAULT NULL,
    p_is_primary_alarm_device BOOLEAN DEFAULT NULL,
    p_notifications_enabled BOOLEAN DEFAULT TRUE,
    p_exact_alarm_available BOOLEAN DEFAULT FALSE
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_device public.devices;
    v_result public.devices;
    v_auth public.device_re_enrollment_authorizations;
    v_new_token_hash TEXT;
    v_latest_revoked_at TIMESTAMPTZ;
    v_has_active_primary BOOLEAN;
    v_make_primary BOOLEAN;
BEGIN
    IF p_user_id IS NULL
       OR p_device_id IS NULL
       OR p_auth_token_hash IS NULL
       OR p_auth_token_hash !~ '^[0-9a-f]{64}$'
       OR p_platform IS NULL
       OR p_platform NOT IN ('android', 'ios')
       OR p_new_fcm_token IS NULL
       OR char_length(trim(p_new_fcm_token)) = 0
       OR char_length(p_new_fcm_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_new_fcm_token, 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    IF EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.fcm_token = p_new_fcm_token
          AND d.id <> p_device_id
    ) THEN
        RAISE EXCEPTION 'FCM_TOKEN_IN_USE' USING ERRCODE = 'P0001';
    END IF;

    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
    FOR NO KEY UPDATE;

    IF NOT FOUND OR v_device.revoked_at IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND d.is_primary_alarm_device = TRUE
          AND d.id <> p_device_id
    )
    INTO v_has_active_primary;

    v_make_primary := CASE
        WHEN p_is_primary_alarm_device IS TRUE THEN TRUE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE NOT v_has_active_primary
    END;

    IF v_make_primary THEN
        UPDATE public.devices
        SET
            is_primary_alarm_device = FALSE,
            updated_at = NOW()
        WHERE user_id = p_user_id
          AND revoked_at IS NULL
          AND is_primary_alarm_device = TRUE
          AND id <> p_device_id;
    END IF;

    UPDATE public.devices
    SET
        platform = p_platform,
        device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
        fcm_token = p_new_fcm_token,
        app_version = NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
        os_version = NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
        is_primary_alarm_device = v_make_primary,
        notifications_enabled = COALESCE(p_notifications_enabled, TRUE),
        exact_alarm_available = COALESCE(p_exact_alarm_available, FALSE),
        last_seen_at = v_now,
        revoked_at = NULL,
        revocation_reason = NULL,
        updated_at = v_now
    WHERE id = p_device_id
    RETURNING * INTO v_result;

    -- L5 AFTER L4_UPD: lock & verify single-use authorization (any error rolls back update).
    v_new_token_hash := encode(
        extensions.digest(pg_catalog.convert_to(p_new_fcm_token, 'UTF8'), 'sha256'),
        'hex'
    );

    SELECT *
    INTO v_auth
    FROM public.device_re_enrollment_authorizations a
    WHERE a.auth_token_hash = p_auth_token_hash
    FOR UPDATE;

    IF NOT FOUND
       OR v_auth.user_id <> p_user_id
       OR v_auth.device_id <> p_device_id
       OR v_auth.operation <> 'device_re_enroll'
       OR v_auth.target_fcm_token_hash <> v_new_token_hash
       OR v_auth.consumed_at IS NOT NULL
       OR v_auth.expires_at <= v_now THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Confirm issuing session is still active and untainted in immutable history.
    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = v_auth.session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = v_auth.session_id
    ) THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT MAX(e.revoked_at)
    INTO v_latest_revoked_at
    FROM public.device_revocation_events e
    WHERE e.user_id = p_user_id;

    IF v_latest_revoked_at IS NOT NULL AND v_auth.amr_authenticated_at < v_latest_revoked_at THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Bind re-enrolled device to the verified issuing session (still holding L4_UPD on p_device_id).
    UPDATE public.devices
    SET auth_session_id = v_auth.session_id
    WHERE id = p_device_id
    RETURNING * INTO v_result;

    UPDATE public.device_re_enrollment_authorizations
    SET consumed_at = v_now
    WHERE id = v_auth.id;

    INSERT INTO public.security_audit_events (
        actor_user_id,
        target_user_id,
        action,
        entity_type,
        entity_id,
        metadata
    )
    VALUES (
        p_user_id,
        p_user_id,
        'device_re_enrolled',
        'device',
        p_device_id,
        jsonb_build_object('auth_id', v_auth.id, 'platform', p_platform)
    );

    RETURN v_result;
END;
$$;

REVOKE ALL ON FUNCTION public.re_enroll_revoked_device_tx(UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.re_enroll_revoked_device_tx(UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    TO service_role;

CREATE OR REPLACE FUNCTION public.re_enroll_revoked_device_v2_tx(
    p_user_id UUID,
    p_caller_session_id UUID,
    p_device_id UUID,
    p_auth_token_hash TEXT,
    p_platform TEXT,
    p_new_fcm_token TEXT,
    p_device_name TEXT DEFAULT NULL,
    p_app_version TEXT DEFAULT NULL,
    p_os_version TEXT DEFAULT NULL,
    p_is_primary_alarm_device BOOLEAN DEFAULT NULL,
    p_notifications_enabled BOOLEAN DEFAULT TRUE,
    p_exact_alarm_available BOOLEAN DEFAULT FALSE
)
RETURNS public.devices
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF p_user_id IS NULL OR p_caller_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM public.device_revocation_events e
        WHERE e.user_id = p_user_id
          AND e.revoked_session_id = p_caller_session_id
    ) THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = p_caller_session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    RETURN public.re_enroll_revoked_device_tx(
        p_user_id,
        p_device_id,
        p_auth_token_hash,
        p_platform,
        p_new_fcm_token,
        p_device_name,
        p_app_version,
        p_os_version,
        p_is_primary_alarm_device,
        p_notifications_enabled,
        p_exact_alarm_available
    );
END;
$$;

REVOKE ALL ON FUNCTION public.re_enroll_revoked_device_v2_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.re_enroll_revoked_device_v2_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    TO service_role;

-- 5.8 Primary-device switch & forced revocation (with immutable history + v2 management guards)
CREATE OR REPLACE FUNCTION public.set_primary_device_and_start_migration_v2_tx(
    p_user_id UUID,
    p_caller_session_id UUID,
    p_new_primary_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_device_management_session_tx(p_user_id, p_caller_session_id, 300);
    RETURN public.set_primary_device_and_start_migration_tx(p_user_id, p_new_primary_device_id);
END;
$$;

REVOKE ALL ON FUNCTION public.set_primary_device_and_start_migration_v2_tx(UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.set_primary_device_and_start_migration_v2_tx(UUID, UUID, UUID)
    TO service_role;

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
    FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.devices
    SET
        revoked_at = COALESCE(revoked_at, v_now),
        revocation_reason = COALESCE(revocation_reason, 'user_revoked'),
        is_primary_alarm_device = FALSE
    WHERE id = p_revoked_device_id;

    -- Append immutable revocation history on first revocation of this device row.
    IF v_revoked_dev.revoked_at IS NULL THEN
        INSERT INTO public.device_revocation_events (
            user_id,
            device_id,
            revoked_session_id,
            reason,
            revoked_at,
            actor_user_id
        )
        VALUES (
            p_user_id,
            p_revoked_device_id,
            v_revoked_dev.auth_session_id,
            'user_revoked',
            v_now,
            p_user_id
        );
    END IF;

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

REVOKE ALL ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID)
    TO service_role;

CREATE OR REPLACE FUNCTION public.revoke_device_and_force_migrate_v2_tx(
    p_user_id UUID,
    p_caller_session_id UUID,
    p_revoked_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_device_management_session_tx(p_user_id, p_caller_session_id, 300);
    RETURN public.revoke_device_and_force_migrate_tx(p_user_id, p_revoked_device_id);
END;
$$;

REVOKE ALL ON FUNCTION public.revoke_device_and_force_migrate_v2_tx(UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_and_force_migrate_v2_tx(UUID, UUID, UUID)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 6. Confirmed SQL Bug Fixes in alarm-device-sync Core RPCs
-- ----------------------------------------------------------------------------

-- 6.1 report_alarm_scheduling_failed_tx: require non-null active device & matching target device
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

    IF p_device_id IS NULL OR NOT EXISTS (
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

    IF COALESCE(v_alarm.migration_target_device_id, v_alarm.target_device_id) IS DISTINCT FROM p_device_id THEN
        RAISE EXCEPTION 'DEVICE_NOT_AUTHORIZED_FOR_ALARM' USING ERRCODE = 'P0001';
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

REVOKE ALL ON FUNCTION public.report_alarm_scheduling_failed_tx(UUID, UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.report_alarm_scheduling_failed_tx(UUID, UUID, UUID, TEXT)
    TO service_role;

-- 6.2 confirm_migration_release_tx: require non-null active device owned by caller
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
    IF p_old_device_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.devices d
        WHERE d.id = p_old_device_id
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

REVOKE ALL ON FUNCTION public.confirm_migration_release_tx(UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.confirm_migration_release_tx(UUID, UUID, UUID)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 7. Session-Bound _v2_tx Wrappers for All 7 Device-Acting alarm-device-sync RPCs
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.reconcile_device_alarms_v2_tx(
    p_recipient_id UUID,
    p_session_id UUID,
    p_device_id UUID,
    p_known_alarm_ids UUID[] DEFAULT ARRAY[]::UUID[]
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.reconcile_device_alarms_tx(p_recipient_id, p_device_id, p_known_alarm_ids);
END;
$$;

REVOKE ALL ON FUNCTION public.reconcile_device_alarms_v2_tx(UUID, UUID, UUID, UUID[])
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.reconcile_device_alarms_v2_tx(UUID, UUID, UUID, UUID[])
    TO service_role;

CREATE OR REPLACE FUNCTION public.confirm_alarm_scheduled_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
    p_device_id UUID,
    p_precision TEXT DEFAULT 'exact'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.confirm_alarm_scheduled_tx(p_alarm_id, p_recipient_id, p_device_id, p_precision);
END;
$$;

REVOKE ALL ON FUNCTION public.confirm_alarm_scheduled_v2_tx(UUID, UUID, UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.confirm_alarm_scheduled_v2_tx(UUID, UUID, UUID, UUID, TEXT)
    TO service_role;

CREATE OR REPLACE FUNCTION public.report_alarm_scheduling_failed_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
    p_device_id UUID,
    p_failure_reason TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.report_alarm_scheduling_failed_tx(p_alarm_id, p_recipient_id, p_device_id, p_failure_reason);
END;
$$;

REVOKE ALL ON FUNCTION public.report_alarm_scheduling_failed_v2_tx(UUID, UUID, UUID, UUID, TEXT)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.report_alarm_scheduling_failed_v2_tx(UUID, UUID, UUID, UUID, TEXT)
    TO service_role;

CREATE OR REPLACE FUNCTION public.confirm_alarm_cancelled_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
    p_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.confirm_alarm_cancelled_tx(p_alarm_id, p_recipient_id, p_device_id);
END;
$$;

REVOKE ALL ON FUNCTION public.confirm_alarm_cancelled_v2_tx(UUID, UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.confirm_alarm_cancelled_v2_tx(UUID, UUID, UUID, UUID)
    TO service_role;

CREATE OR REPLACE FUNCTION public.record_alarm_lifecycle_event_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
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
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.record_alarm_lifecycle_event_tx(
        p_alarm_id,
        p_recipient_id,
        p_device_id,
        p_event_type,
        p_triggered_at,
        p_confirmed_at,
        p_unconfirmed_reason,
        p_was_auto_silenced
    );
END;
$$;

REVOKE ALL ON FUNCTION public.record_alarm_lifecycle_event_v2_tx(UUID, UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.record_alarm_lifecycle_event_v2_tx(UUID, UUID, UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, BOOLEAN)
    TO service_role;

CREATE OR REPLACE FUNCTION public.record_alarm_missed_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
    p_device_id UUID,
    p_reported_at TIMESTAMPTZ DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_device_id, p_session_id);
    RETURN public.record_alarm_missed_tx(p_alarm_id, p_recipient_id, p_device_id, p_reported_at);
END;
$$;

REVOKE ALL ON FUNCTION public.record_alarm_missed_v2_tx(UUID, UUID, UUID, UUID, TIMESTAMPTZ)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.record_alarm_missed_v2_tx(UUID, UUID, UUID, UUID, TIMESTAMPTZ)
    TO service_role;

CREATE OR REPLACE FUNCTION public.confirm_migration_release_v2_tx(
    p_alarm_id UUID,
    p_recipient_id UUID,
    p_session_id UUID,
    p_old_device_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    PERFORM public.assert_active_device_session_tx(p_recipient_id, p_old_device_id, p_session_id);
    RETURN public.confirm_migration_release_tx(p_alarm_id, p_recipient_id, p_old_device_id);
END;
$$;

REVOKE ALL ON FUNCTION public.confirm_migration_release_v2_tx(UUID, UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.confirm_migration_release_v2_tx(UUID, UUID, UUID, UUID)
    TO service_role;

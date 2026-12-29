-- ============================================================================
-- Uplift Stage 6 — Gate R1.2: Security Hardening Remediation
--
-- Migration: 20260101000010_stage6_r1_2_security_hardening.sql
--
-- Append-only additive migration (preserves Migrations 001-009 and all data;
-- zero schema, table, column, index, or trigger changes):
--
--   F1 — Primary-device hijack prevention:
--        * `register_device_v2_tx` Branch A preserves existing
--          `is_primary_alarm_device` unconditionally (never demotes or promotes).
--        * `register_device_v2_tx` Branch B, `upsert_device_registration`,
--          `re_enroll_revoked_device_tx`, and `re_enroll_revoked_device_v2_tx`
--          assign `is_primary_alarm_device = TRUE` ONLY when no active primary
--          exists and caller did not explicitly pass FALSE. All demotion
--          `UPDATE` statements are removed. Primary switches MUST go through
--          `set_primary_device_and_start_migration_v2_tx`.
--   F2 — Re-enrollment grant session binding:
--        * `re_enroll_revoked_device_v2_tx` executes the single-transaction
--          re-enrollment directly under exact lock order
--          `L1(token) -> L2(user) -> L4_NKU -> L4_UPD(<=1 row) -> L5(auth)`
--          and strictly requires `v_auth.session_id = p_caller_session_id`.
--   F3 / D1 — Session enforcement across remaining endpoints:
--        * Adds `assert_session_not_revoked_tx(p_user_id, p_session_id)` for
--          user-level actions in `remote-alarms`, `sleep-shield`, and
--          `alarm-permissions`.
--        * Adds `retry_failed_alarm_schedule_v2_tx(...)` wrapping
--          `retry_failed_alarm_schedule_tx` with `assert_active_device_session_tx`.
--   F4 — Revocation-reason preservation:
--        * Cross-user token rebinds in `register_device_v2_tx` and
--          `upsert_device_registration` use
--          `COALESCE(revocation_reason, 'token_rebound')`.
--        * `revoke_device_registration` uses
--          `COALESCE(revocation_reason, 'user_revoked')`.
--   F5 — Lock-order & token normalization invariant:
--        * Trims FCM tokens consistently before deriving `L1` advisory-lock
--          keys across `upsert_device_registration`, `revoke_device_registration`,
--          `re_enroll_revoked_device_tx`, and `re_enroll_revoked_device_v2_tx`.
--        * Documents `assert_active_device_session_tx` non-locking
--          READ COMMITTED boundary and why L4 must not be locked before L3.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. User-Level Revoked-Session Guard (F3 / D1)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.assert_session_not_revoked_tx(
    p_user_id UUID,
    p_session_id UUID
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL THEN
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
END;
$$;

REVOKE ALL ON FUNCTION public.assert_session_not_revoked_tx(UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.assert_session_not_revoked_tx(UUID, UUID)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 2. Document F5 Lock-Order Invariant on assert_active_device_session_tx
-- ----------------------------------------------------------------------------
COMMENT ON FUNCTION public.assert_active_device_session_tx(UUID, UUID, UUID) IS
    'Global lock hierarchy: L1(device_token) -> L2(device_user ASC) -> '
    'L3(remote_alarm_recipient) -> L4_NKU/L4_UPD(devices) -> L5(auth)/L6(alarms). '
    'Intentionally performs a non-locking READ COMMITTED read on public.devices '
    'so callers that acquire L3 before L4/L6 (e.g. reconcile_device_alarms_v2_tx, '
    'retry_failed_alarm_schedule_v2_tx) never invert L3 -> L4 into L4 -> L3. '
    'Inner RPCs re-check d.revoked_at IS NULL, bounding any concurrent revocation '
    'race to at most a single already-in-flight request.';

-- ----------------------------------------------------------------------------
-- 3. register_device_v2_tx (F1 non-demotion + F4 COALESCE + F5 L1 order)
--    Lock order: L1(trimmed token) -> owner lookup -> L2(ASC) -> L4_NKU ->
--                optional single-row L4_UPD (cross-user rebind only) -> INSERT
-- ----------------------------------------------------------------------------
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

    -- 1. L1: Lock normalized token first.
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
    -- F1: ALWAYS preserve existing is_primary_alarm_device (never promote or demote).
    -- Explicit primary changes MUST use set_primary_device_and_start_migration_v2_tx.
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

        UPDATE public.devices
        SET
            platform = p_platform,
            device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
            app_version = NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
            os_version = NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
            is_primary_alarm_device = v_existing.is_primary_alarm_device,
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

        -- F4: Preserve authoritative existing revocation_reason (e.g. 'user_revoked', 'logout').
        UPDATE public.devices
        SET
            revoked_at = COALESCE(revoked_at, v_now),
            revocation_reason = COALESCE(revocation_reason, 'token_rebound'),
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

    -- F1: Never demote an existing active primary device.
    -- Newly registered device becomes primary ONLY when no active primary exists
    -- and caller did not explicitly pass FALSE.
    v_make_primary := CASE
        WHEN v_has_active_primary THEN FALSE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE TRUE
    END;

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

-- ----------------------------------------------------------------------------
-- 4. upsert_device_registration (9-arg legacy service_role helper: F1 + F4 + F5)
-- ----------------------------------------------------------------------------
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
    v_now TIMESTAMPTZ := clock_timestamp();
    v_token TEXT := trim(COALESCE(p_fcm_token, ''));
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
    IF char_length(v_token) = 0 OR char_length(v_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- F5: Trim consistently before L1 advisory lock.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_token, 0));

    SELECT d.user_id
    INTO v_token_owner
    FROM public.devices d
    WHERE d.fcm_token = v_token;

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
    WHERE d.fcm_token = v_token
    FOR NO KEY UPDATE;
    v_has_existing := FOUND;

    IF v_has_existing AND v_existing.user_id = p_user_id AND v_existing.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Branch A: Same-user ACTIVE device refresh (F1: preserve is_primary_alarm_device).
    IF v_has_existing AND v_existing.user_id = p_user_id THEN
        UPDATE public.devices
        SET
            platform = p_platform,
            device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
            app_version = NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
            os_version = NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
            is_primary_alarm_device = v_existing.is_primary_alarm_device,
            notifications_enabled = COALESCE(p_notifications_enabled, TRUE),
            exact_alarm_available = COALESCE(p_exact_alarm_available, FALSE),
            last_seen_at = v_now,
            updated_at = v_now
        WHERE id = v_existing.id
        RETURNING * INTO v_result;

        RETURN v_result;
    END IF;

    IF v_has_existing AND v_existing.user_id <> p_user_id THEN
        v_rebound_from := v_existing.user_id;

        -- F4: Preserve authoritative existing revocation_reason.
        UPDATE public.devices
        SET
            revoked_at = COALESCE(revoked_at, v_now),
            revocation_reason = COALESCE(revocation_reason, 'token_rebound'),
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

    -- F1: Never demote an existing active primary device.
    v_make_primary := CASE
        WHEN v_has_active_primary THEN FALSE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE TRUE
    END;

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
        v_token,
        NULLIF(LEFT(trim(COALESCE(p_app_version, '')), 64), ''),
        NULLIF(LEFT(trim(COALESCE(p_os_version, '')), 64), ''),
        v_make_primary,
        COALESCE(p_notifications_enabled, TRUE),
        COALESCE(p_exact_alarm_available, FALSE),
        v_now,
        NULL
    )
    RETURNING * INTO v_result;

    RETURN v_result;
END;
$$;

REVOKE ALL ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 5. revoke_device_registration (F4 COALESCE + F5 normalized L1)
-- ----------------------------------------------------------------------------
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
    v_token TEXT := NULLIF(trim(COALESCE(p_fcm_token, '')), '');
    v_count INTEGER := 0;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'user_id is required';
    END IF;
    IF p_device_id IS NULL AND v_token IS NULL THEN
        RAISE EXCEPTION 'device_id or fcm_token is required';
    END IF;
    IF v_token IS NOT NULL AND char_length(v_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- F5: Trim consistently before L1 advisory lock.
    IF v_token IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_token, 0));
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    WITH revoked AS (
        UPDATE public.devices d
        SET
            revoked_at = v_now,
            revocation_reason = COALESCE(revocation_reason, 'user_revoked'),
            is_primary_alarm_device = FALSE,
            updated_at = v_now
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND (
              (p_device_id IS NOT NULL AND d.id = p_device_id)
              OR (v_token IS NOT NULL AND d.fcm_token = v_token)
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

-- ----------------------------------------------------------------------------
-- 6. re_enroll_revoked_device_tx (11-arg legacy helper: F1 + F5 normalized L1)
-- ----------------------------------------------------------------------------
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
    v_new_token TEXT := trim(COALESCE(p_new_fcm_token, ''));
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
       OR char_length(v_new_token) = 0
       OR char_length(v_new_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- F5: Trim consistently before L1 advisory lock.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_new_token, 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    IF EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.fcm_token = v_new_token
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

    -- F1: Never demote an existing active primary device.
    v_make_primary := CASE
        WHEN v_has_active_primary THEN FALSE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE TRUE
    END;

    -- L4_UPD on target device row only (<=1 row).
    UPDATE public.devices
    SET
        platform = p_platform,
        device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
        fcm_token = v_new_token,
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
        extensions.digest(pg_catalog.convert_to(v_new_token, 'UTF8'), 'sha256'),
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

-- ----------------------------------------------------------------------------
-- 7. re_enroll_revoked_device_v2_tx (F1 + F2 exact session binding + F5)
--    Single transaction preserving exact lock order:
--    L1(v_new_token) -> L2(p_user_id) -> L4_NKU(p_device_id) ->
--    L4_UPD(p_device_id, <=1 row) -> L5(device_re_enrollment_authorizations)
-- ----------------------------------------------------------------------------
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
    v_new_token TEXT := trim(COALESCE(p_new_fcm_token, ''));
    v_device public.devices;
    v_result public.devices;
    v_auth public.device_re_enrollment_authorizations;
    v_new_token_hash TEXT;
    v_latest_revoked_at TIMESTAMPTZ;
    v_has_active_primary BOOLEAN;
    v_make_primary BOOLEAN;
BEGIN
    IF p_user_id IS NULL OR p_caller_session_id IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;
    IF p_device_id IS NULL
       OR p_auth_token_hash IS NULL
       OR p_auth_token_hash !~ '^[0-9a-f]{64}$'
       OR p_platform IS NULL
       OR p_platform NOT IN ('android', 'ios')
       OR char_length(v_new_token) = 0
       OR char_length(v_new_token) > 512 THEN
        RAISE EXCEPTION 'INVALID_REQUEST' USING ERRCODE = 'P0001';
    END IF;

    -- 1. L1: Lock normalized target FCM token first.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || v_new_token, 0));

    -- 2. L2: Lock user's device domain.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    -- 3. Reject permanently revoked or dead caller session.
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

    -- 4. Reject token already held by any other device (active or revoked).
    IF EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.fcm_token = v_new_token
          AND d.id <> p_device_id
    ) THEN
        RAISE EXCEPTION 'FCM_TOKEN_IN_USE' USING ERRCODE = 'P0001';
    END IF;

    -- 5. L4_NKU: Lock target device row (must belong to caller and be revoked).
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
    FOR NO KEY UPDATE;

    IF NOT FOUND OR v_device.revoked_at IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 6. F1: Never demote an existing active primary device.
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
        WHEN v_has_active_primary THEN FALSE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE TRUE
    END;

    -- 7. L4_UPD on target device row only (<=1 row).
    UPDATE public.devices
    SET
        platform = p_platform,
        device_name = NULLIF(LEFT(trim(COALESCE(p_device_name, '')), 120), ''),
        fcm_token = v_new_token,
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

    -- 8. L5 AFTER L4_UPD: lock & verify single-use authorization bound to EXACT caller session.
    v_new_token_hash := encode(
        extensions.digest(pg_catalog.convert_to(v_new_token, 'UTF8'), 'sha256'),
        'hex'
    );

    SELECT *
    INTO v_auth
    FROM public.device_re_enrollment_authorizations a
    WHERE a.auth_token_hash = p_auth_token_hash
    FOR UPDATE;

    -- F2: Enforce v_auth.session_id = p_caller_session_id (any mismatch rolls back update).
    IF NOT FOUND
       OR v_auth.user_id <> p_user_id
       OR v_auth.device_id <> p_device_id
       OR v_auth.operation <> 'device_re_enroll'
       OR v_auth.target_fcm_token_hash <> v_new_token_hash
       OR v_auth.session_id IS DISTINCT FROM p_caller_session_id
       OR v_auth.consumed_at IS NOT NULL
       OR v_auth.expires_at <= v_now THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 9. Re-verify issuing session is live, untainted, and post-revocation.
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

    -- 10. Bind re-enrolled device to verified issuing session and consume grant.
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

REVOKE ALL ON FUNCTION public.re_enroll_revoked_device_v2_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.re_enroll_revoked_device_v2_tx(UUID, UUID, UUID, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 8. Session-Bound Wrapper for retry_failed_alarm_schedule_tx (F3)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.retry_failed_alarm_schedule_v2_tx(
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
    RETURN public.retry_failed_alarm_schedule_tx(p_alarm_id, p_recipient_id, p_device_id);
END;
$$;

REVOKE ALL ON FUNCTION public.retry_failed_alarm_schedule_v2_tx(UUID, UUID, UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.retry_failed_alarm_schedule_v2_tx(UUID, UUID, UUID, UUID)
    TO service_role;

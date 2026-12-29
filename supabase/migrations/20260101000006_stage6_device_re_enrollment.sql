-- ============================================================================
-- Uplift Stage 6 — Subphase 3.D.0: Server-Authorized Device Re-Enrollment,
-- Fresh Password Session Verification & Device Tuple-Lock Hardening
--
-- Migration: 20260101000006_stage6_device_re_enrollment.sql
--
-- Forward-only additive migration (preserves Migrations 001-005 and all data):
-- 1. Creates `public.device_re_enrollment_authorizations` (RLS enabled, zero
--    direct client grants; stores SHA-256 hashes only — never raw tokens).
-- 2. Adds `public.verify_fresh_password_session_tx` checking GoTrue's live
--    `auth.sessions` + `auth.mfa_amr_claims` (proves real password auth age,
--    not JWT `iat` refresh time).
-- 3. Replaces 9-arg `public.upsert_device_registration` IN PLACE (zero overload):
--    - Preserves L1 (`device_token:*`) -> non-locking owner lookup -> L2
--      (`device_user:*` ASC UUID) -> L4_NKU (`FOR NO KEY UPDATE`) revalidation.
--    - Same-user revoked device rows FAIL CLOSED (`DEVICE_REVOKED_OR_INVALID`);
--      ordinary registration can never silently un-revoke a device.
-- 4. Adds `public.issue_device_re_enrollment_auth_tx` (requires fresh password
--    session authenticated at/after `device.revoked_at`, binds single-use
--    authorization to user + revoked device + `device_re_enroll` + target FCM
--    token SHA-256 hash).
-- 5. Adds `public.re_enroll_revoked_device_tx` enforcing strict lock order
--    L1 -> L2 -> L4_NKU -> L4_UPD(<=1 row: p_device_id) -> L5 (`FOR UPDATE`),
--    rejecting tokens held by any `id <> p_device_id` (`FCM_TOKEN_IN_USE`) so
--    no 2-device FOR UPDATE <-> FK FOR KEY SHARE deadlock cycle can form.
-- 6. Replaces `set_primary_device_and_start_migration_tx` and
--    `revoke_device_and_force_migrate_tx` changing only `FOR UPDATE` ->
--    `FOR NO KEY UPDATE` on the `public.devices` SELECT.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Single-Use Server-Issued Re-Enrollment Authorizations Table
-- ----------------------------------------------------------------------------
CREATE TABLE public.device_re_enrollment_authorizations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE CASCADE,
    operation TEXT NOT NULL CHECK (operation = 'device_re_enroll'),
    target_fcm_token_hash TEXT NOT NULL CHECK (target_fcm_token_hash ~ '^[0-9a-f]{64}$'),
    auth_token_hash TEXT NOT NULL UNIQUE CHECK (auth_token_hash ~ '^[0-9a-f]{64}$'),
    session_id UUID NOT NULL,
    amr_authenticated_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK (expires_at > created_at)
);

CREATE INDEX device_re_enrollment_auths_user_device_active_idx
    ON public.device_re_enrollment_authorizations (user_id, device_id, expires_at DESC)
    WHERE consumed_at IS NULL;

ALTER TABLE public.device_re_enrollment_authorizations ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE public.device_re_enrollment_authorizations
    FROM PUBLIC, anon, authenticated;

-- ----------------------------------------------------------------------------
-- 2. Authoritative Fresh Password Session Check (GoTrue v2.199.0 verified)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.verify_fresh_password_session_tx(
    p_user_id UUID,
    p_session_id UUID,
    p_max_age_seconds INTEGER DEFAULT 300
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_max_age INTEGER := GREATEST(30, LEAST(COALESCE(p_max_age_seconds, 300), 900));
    v_session_created_at TIMESTAMPTZ;
    v_amr_created_at TIMESTAMPTZ;
BEGIN
    IF p_user_id IS NULL OR p_session_id IS NULL THEN
        RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    SELECT s.created_at, amr.created_at
    INTO v_session_created_at, v_amr_created_at
    FROM auth.sessions s
    INNER JOIN auth.mfa_amr_claims amr
        ON amr.session_id = s.id
       AND amr.authentication_method = 'password'
    WHERE s.id = p_session_id
      AND s.user_id = p_user_id
      AND (s.not_after IS NULL OR s.not_after > v_now)
    ORDER BY amr.created_at DESC
    LIMIT 1;

    IF NOT FOUND OR v_amr_created_at IS NULL THEN
        RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    IF v_amr_created_at > (v_now + INTERVAL '5 seconds')
       OR EXTRACT(EPOCH FROM (v_now - v_amr_created_at)) > v_max_age THEN
        RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    RETURN jsonb_build_object(
        'fresh', TRUE,
        'session_id', p_session_id,
        'session_created_at', v_session_created_at,
        'amr_authenticated_at', v_amr_created_at
    );
END;
$$;

REVOKE ALL ON FUNCTION public.verify_fresh_password_session_tx(UUID, UUID, INTEGER)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.verify_fresh_password_session_tx(UUID, UUID, INTEGER)
    TO service_role;

-- ----------------------------------------------------------------------------
-- 3. Replace 9-arg upsert_device_registration IN PLACE (no silent un-revoke)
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

    -- 1. L1: Lock the token first to serialize concurrent claims of the same FCM token.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_fcm_token, 0));

    -- 2. Non-locking owner discovery under L1 so L2 locks are acquired before L4.
    SELECT d.user_id
    INTO v_token_owner
    FROM public.devices d
    WHERE d.fcm_token = p_fcm_token;

    -- 3. L2: Lock distinct user IDs in deterministic ascending UUID order.
    FOR v_lock_user IN
        SELECT DISTINCT u.uid
        FROM (
            VALUES (p_user_id), (v_token_owner)
        ) AS u(uid)
        WHERE u.uid IS NOT NULL
        ORDER BY u.uid
    LOOP
        PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || v_lock_user::TEXT, 0));
    END LOOP;

    -- 4. L4_NKU: Revalidate token row under L1 + L2(ASC).
    SELECT *
    INTO v_existing
    FROM public.devices d
    WHERE d.fcm_token = p_fcm_token
    FOR NO KEY UPDATE;
    v_has_existing := FOUND;

    -- 5. R6 security boundary: ordinary register NEVER silently reactivates a revoked device.
    IF v_has_existing AND v_existing.user_id = p_user_id AND v_existing.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 6. If token currently belongs to a different user, soft-revoke and free unique token slot.
    IF v_has_existing AND v_existing.user_id <> p_user_id THEN
        v_rebound_from := v_existing.user_id;

        UPDATE public.devices
        SET
            revoked_at = COALESCE(revoked_at, NOW()),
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

    -- 7. Determine primary alarm device state transactionally for p_user_id.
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

    -- Demote existing active primaries (non-key column only -> remains FOR NO KEY UPDATE).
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

    -- 8. Update same-user ACTIVE row (never modifies fcm_token or revoked_at) or insert fresh row.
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

-- ----------------------------------------------------------------------------
-- 4. Issue Single-Use Server-Authorized Re-Enrollment Grant
--    Lock order: L2 -> L4_NKU -> L5 (INSERT)
-- ----------------------------------------------------------------------------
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

    -- Verify fresh password authentication against GoTrue's authoritative session/AMR tables.
    v_fresh := public.verify_fresh_password_session_tx(
        p_user_id,
        p_session_id,
        p_max_auth_age_seconds
    );
    v_amr_at := (v_fresh ->> 'amr_authenticated_at')::TIMESTAMPTZ;

    -- L2: Lock user's device domain.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    -- L4_NKU: Lock target device row (must belong to caller and be revoked).
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
    FOR NO KEY UPDATE;

    IF NOT FOUND OR v_device.revoked_at IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Pre-revocation session cannot authorize re-enrollment of a subsequently revoked device.
    IF v_amr_at < v_device.revoked_at THEN
        RAISE EXCEPTION 'FRESH_AUTH_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    v_expires_at := v_now + MAKE_INTERVAL(secs => v_ttl);

    -- L5: Persist single-use hashed authorization bound to (user, device, operation, target token hash).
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

-- ----------------------------------------------------------------------------
-- 5. Single-Device Atomic Re-Enrollment RPC
--    Strict lock order: L1 -> L2 -> L4_NKU -> L4_UPD(<=1 row: p_device_id) -> L5
--    Rejects tokens held by ANY other device row (`FCM_TOKEN_IN_USE`) so
--    no 2-device FOR UPDATE <-> FK FOR KEY SHARE deadlock cycle can form.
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
    v_device public.devices;
    v_result public.devices;
    v_auth public.device_re_enrollment_authorizations;
    v_new_token_hash TEXT;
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

    -- 1. L1: Serialize concurrent claims of the target FCM token.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_new_fcm_token, 0));

    -- 2. L2: Serialize device mutations for the authenticated user.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || p_user_id::TEXT, 0));

    -- 3. Single-device L4_UPD invariant: NEVER tombstone a conflicting foreign/other device row.
    IF EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.fcm_token = p_new_fcm_token
          AND d.id <> p_device_id
    ) THEN
        RAISE EXCEPTION 'FCM_TOKEN_IN_USE' USING ERRCODE = 'P0001';
    END IF;

    -- 4. L4_NKU: Lock target device row; must belong to caller and be revoked.
    SELECT *
    INTO v_device
    FROM public.devices d
    WHERE d.id = p_device_id
      AND d.user_id = p_user_id
    FOR NO KEY UPDATE;

    IF NOT FOUND OR v_device.revoked_at IS NULL THEN
        RAISE EXCEPTION 'DEVICE_REVOKED_OR_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 5. Compute primary status and demote existing active primaries (non-key cols -> L4_NKU).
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

    -- 6. L4_UPD on at most ONE row (`p_device_id` only; updates `fcm_token` + clears `revoked_at`).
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
        updated_at = v_now
    WHERE id = p_device_id
    RETURNING * INTO v_result;

    -- 7. L5 AFTER L4_UPD: lock & verify single-use authorization (any error rolls back step 6!).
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

    -- Confirm the issuing GoTrue session is still active (not revoked/logged out).
    IF NOT EXISTS (
        SELECT 1
        FROM auth.sessions s
        WHERE s.id = v_auth.session_id
          AND s.user_id = p_user_id
          AND (s.not_after IS NULL OR s.not_after > v_now)
    ) THEN
        RAISE EXCEPTION 'RE_ENROLLMENT_AUTH_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- 8. Consume authorization atomically (single-use; replay fails closed).
    UPDATE public.device_re_enrollment_authorizations
    SET consumed_at = v_now
    WHERE id = v_auth.id;

    -- 9. Audit (never logs raw FCM token or authorization token).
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
-- 6. Preserve FOR NO KEY UPDATE in Migration 003 device-migration RPCs
--    (prevents explicit FOR UPDATE <-> FK FOR KEY SHARE blocking/cycles)
-- ----------------------------------------------------------------------------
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
    FOR NO KEY UPDATE;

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

REVOKE ALL ON FUNCTION public.set_primary_device_and_start_migration_tx(UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.set_primary_device_and_start_migration_tx(UUID, UUID)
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

REVOKE ALL ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_and_force_migrate_tx(UUID, UUID)
    TO service_role;

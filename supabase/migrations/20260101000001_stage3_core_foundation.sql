-- ============================================================================
-- UPLIFT STAGE 3: CORE FOUNDATION, AUTH, DEVICES, RLS & PRIVATE AVATAR BUCKET
-- Migration: 20260101000001_stage3_core_foundation.sql
-- Canonical reference: docs/DATABASE_SCHEMA.md (including §37 Stage 3 checklist)
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ----------------------------------------------------------------------------
-- 1. Helper Trigger Function: updated_at
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.set_updated_at()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$;

-- ----------------------------------------------------------------------------
-- 2. Core Stage 3 Tables
-- ----------------------------------------------------------------------------

-- PROFILES
CREATE TABLE public.profiles (
    id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    username TEXT NOT NULL,
    display_name TEXT NOT NULL,
    bio TEXT,
    avatar_path TEXT,
    onboarding_completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT profiles_display_name_length_chk
        CHECK (char_length(trim(display_name)) BETWEEN 1 AND 60),
    CONSTRAINT profiles_username_format_chk
        CHECK (username ~ '^[a-zA-Z0-9_]{3,30}$'),
    CONSTRAINT profiles_bio_length_chk
        CHECK (bio IS NULL OR char_length(bio) <= 160)
);

-- Single case-insensitive unique username index (no duplicate index per §37 #4).
CREATE UNIQUE INDEX profiles_username_lower_unique
    ON public.profiles (LOWER(username));

CREATE TRIGGER profiles_updated_at
    BEFORE UPDATE ON public.profiles
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- USER SETTINGS
CREATE TABLE public.user_settings (
    user_id UUID PRIMARY KEY REFERENCES public.profiles(id) ON DELETE CASCADE,
    timezone_id TEXT NOT NULL DEFAULT 'UTC',
    locale TEXT NOT NULL DEFAULT 'en',
    theme TEXT NOT NULL DEFAULT 'system'
        CHECK (theme IN ('light', 'dark', 'system')),
    week_starts_on SMALLINT NOT NULL DEFAULT 1
        CHECK (week_starts_on BETWEEN 0 AND 6),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TRIGGER user_settings_updated_at
    BEFORE UPDATE ON public.user_settings
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- NOTIFICATION PREFERENCES
CREATE TABLE public.notification_preferences (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    category TEXT NOT NULL CHECK (category IN (
        'alarm_updates',
        'circle_activity',
        'invitations',
        'task_updates',
        'nudges',
        'reminders',
        'celebrations',
        'system'
    )),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    sound_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    vibration_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, category)
);

CREATE TRIGGER notification_preferences_updated_at
    BEFORE UPDATE ON public.notification_preferences
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- DEVICES
CREATE TABLE public.devices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    platform TEXT NOT NULL CHECK (platform IN ('android', 'ios')),
    device_name TEXT,
    fcm_token TEXT NOT NULL UNIQUE,
    app_version TEXT,
    os_version TEXT,
    is_primary_alarm_device BOOLEAN NOT NULL DEFAULT FALSE,
    notifications_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    exact_alarm_available BOOLEAN NOT NULL DEFAULT FALSE,
    last_seen_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX devices_user_active_idx
    ON public.devices (user_id)
    WHERE revoked_at IS NULL;

CREATE UNIQUE INDEX devices_one_primary_alarm_device_idx
    ON public.devices (user_id)
    WHERE is_primary_alarm_device = TRUE AND revoked_at IS NULL;

CREATE TRIGGER devices_updated_at
    BEFORE UPDATE ON public.devices
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- USER BLOCKS
CREATE TABLE public.user_blocks (
    blocker_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    blocked_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (blocker_user_id, blocked_user_id),
    CHECK (blocker_user_id <> blocked_user_id)
);

CREATE INDEX user_blocks_blocked_user_idx
    ON public.user_blocks (blocked_user_id);

-- USER MUTES
CREATE TABLE public.user_mutes (
    muter_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    muted_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (muter_user_id, muted_user_id),
    CHECK (muter_user_id <> muted_user_id)
);

CREATE INDEX user_mutes_muted_user_idx
    ON public.user_mutes (muted_user_id);

-- GLOBAL REMOTE ALARM SETTINGS (mirrors AppConfig provisional defaults: 3 / 30 / 7)
CREATE TABLE public.remote_alarm_settings (
    user_id UUID PRIMARY KEY REFERENCES public.profiles(id) ON DELETE CASCADE,
    remote_alarms_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    daily_limit INTEGER NOT NULL DEFAULT 3 CHECK (daily_limit >= 0),
    minimum_interval_minutes INTEGER NOT NULL DEFAULT 30
        CHECK (minimum_interval_minutes >= 0),
    max_days_ahead INTEGER NOT NULL DEFAULT 7 CHECK (max_days_ahead >= 0),
    allow_recurring BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_delay_minutes INTEGER
        CHECK (follow_up_delay_minutes IS NULL OR follow_up_delay_minutes > 0),
    confirmation_method TEXT NOT NULL DEFAULT 'maths'
        CHECK (confirmation_method IN ('maths', 'one_tap')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TRIGGER remote_alarm_settings_updated_at
    BEFORE UPDATE ON public.remote_alarm_settings
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- IDEMPOTENCY KEYS (internal only)
CREATE TABLE public.idempotency_keys (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    operation TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    response_status INTEGER,
    response_body JSONB,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, operation, idempotency_key)
);

CREATE INDEX idempotency_expiry_idx
    ON public.idempotency_keys (expires_at);

-- SECURITY AUDIT EVENTS (internal only)
CREATE TABLE public.security_audit_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    target_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    action TEXT NOT NULL,
    entity_type TEXT,
    entity_id UUID,
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX security_audit_actor_created_idx
    ON public.security_audit_events (actor_user_id, created_at DESC);

-- RATE LIMIT BUCKETS (PostgreSQL-backed atomic limiter; no Redis required)
CREATE TABLE public.rate_limit_buckets (
    bucket_key TEXT NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    hits INTEGER NOT NULL DEFAULT 1 CHECK (hits >= 1),
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (bucket_key, window_start)
);

CREATE INDEX rate_limit_buckets_expires_idx
    ON public.rate_limit_buckets (expires_at);

-- ----------------------------------------------------------------------------
-- 3. Automatic Profile & Defaults Seeding on auth.users Insert
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.handle_new_user()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_temp_username TEXT;
    v_display_name TEXT;
BEGIN
    v_temp_username := 'user_' || SUBSTRING(REPLACE(NEW.id::TEXT, '-', ''), 1, 16);
    v_display_name := LEFT(
        COALESCE(NULLIF(trim(NEW.raw_user_meta_data ->> 'display_name'), ''), 'New User'),
        60
    );

    INSERT INTO public.profiles (
        id,
        username,
        display_name,
        onboarding_completed_at
    )
    VALUES (
        NEW.id,
        v_temp_username,
        v_display_name,
        NULL
    )
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO public.user_settings (user_id)
    VALUES (NEW.id)
    ON CONFLICT (user_id) DO NOTHING;

    INSERT INTO public.remote_alarm_settings (user_id)
    VALUES (NEW.id)
    ON CONFLICT (user_id) DO NOTHING;

    INSERT INTO public.notification_preferences (user_id, category)
    VALUES
        (NEW.id, 'alarm_updates'),
        (NEW.id, 'circle_activity'),
        (NEW.id, 'invitations'),
        (NEW.id, 'task_updates'),
        (NEW.id, 'nudges'),
        (NEW.id, 'reminders'),
        (NEW.id, 'celebrations'),
        (NEW.id, 'system')
    ON CONFLICT (user_id, category) DO NOTHING;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS on_auth_user_created ON auth.users;
CREATE TRIGGER on_auth_user_created
    AFTER INSERT ON auth.users
    FOR EACH ROW EXECUTE FUNCTION public.handle_new_user();

-- ----------------------------------------------------------------------------
-- 4. Atomic Server-Only RPCs (service_role only)
-- ----------------------------------------------------------------------------

-- 4.1 Atomic fixed-window rate limiter
CREATE OR REPLACE FUNCTION public.check_and_increment_rate_limit(
    p_key TEXT,
    p_window_seconds INTEGER,
    p_max_hits INTEGER
)
RETURNS TABLE (
    allowed BOOLEAN,
    current_hits INTEGER,
    reset_at TIMESTAMPTZ
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_epoch BIGINT;
    v_window_start TIMESTAMPTZ;
    v_reset_at TIMESTAMPTZ;
    v_hits INTEGER;
BEGIN
    IF p_key IS NULL OR char_length(trim(p_key)) = 0 THEN
        RAISE EXCEPTION 'rate limit key must not be empty';
    END IF;
    IF p_window_seconds IS NULL OR p_window_seconds <= 0 THEN
        RAISE EXCEPTION 'window_seconds must be positive';
    END IF;
    IF p_max_hits IS NULL OR p_max_hits <= 0 THEN
        RAISE EXCEPTION 'max_hits must be positive';
    END IF;

    v_epoch := FLOOR(EXTRACT(EPOCH FROM v_now))::BIGINT;
    v_window_start := TO_TIMESTAMP((v_epoch / p_window_seconds) * p_window_seconds);
    v_reset_at := v_window_start + MAKE_INTERVAL(secs => p_window_seconds);

    -- Opportunistic bounded cleanup of expired rows for this key only.
    DELETE FROM public.rate_limit_buckets
    WHERE bucket_key = p_key
      AND expires_at < v_now;

    INSERT INTO public.rate_limit_buckets (bucket_key, window_start, hits, expires_at)
    VALUES (p_key, v_window_start, 1, v_reset_at)
    ON CONFLICT (bucket_key, window_start)
    DO UPDATE SET hits = public.rate_limit_buckets.hits + 1
    RETURNING public.rate_limit_buckets.hits INTO v_hits;

    RETURN QUERY SELECT (v_hits <= p_max_hits), v_hits, v_reset_at;
END;
$$;

REVOKE ALL ON FUNCTION public.check_and_increment_rate_limit(TEXT, INTEGER, INTEGER) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.check_and_increment_rate_limit(TEXT, INTEGER, INTEGER) TO service_role;

-- 4.2 Transactional FCM/device registration with deadlock-safe advisory locking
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
    v_existing public.devices;
    v_result public.devices;
    v_lock_user UUID;
    v_has_active_primary BOOLEAN;
    v_make_primary BOOLEAN;
    v_rebound_from UUID := NULL;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'user_id is required';
    END IF;
    IF p_platform NOT IN ('android', 'ios') THEN
        RAISE EXCEPTION 'invalid platform';
    END IF;
    IF p_fcm_token IS NULL OR char_length(trim(p_fcm_token)) = 0 OR char_length(p_fcm_token) > 512 THEN
        RAISE EXCEPTION 'invalid fcm_token';
    END IF;

    -- 1. Lock the token first to serialize concurrent claims of the same FCM token.
    PERFORM pg_advisory_xact_lock(hashtextextended('device_token:' || p_fcm_token, 0));

    SELECT *
    INTO v_existing
    FROM public.devices d
    WHERE d.fcm_token = p_fcm_token
    FOR UPDATE;

    -- 2. Lock distinct user IDs in deterministic ascending UUID order to avoid deadlocks.
    FOR v_lock_user IN
        SELECT DISTINCT u.uid
        FROM (
            VALUES (p_user_id), (v_existing.user_id)
        ) AS u(uid)
        WHERE u.uid IS NOT NULL
        ORDER BY u.uid
    LOOP
        PERFORM pg_advisory_xact_lock(hashtextextended('device_user:' || v_lock_user::TEXT, 0));
    END LOOP;

    -- 3. If token currently belongs to a different user, soft-revoke and free the unique token slot.
    IF FOUND AND v_existing.user_id <> p_user_id THEN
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

    -- 4. Determine primary alarm device state transactionally for p_user_id.
    SELECT EXISTS (
        SELECT 1
        FROM public.devices d
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND d.is_primary_alarm_device = TRUE
          AND (v_rebound_from IS NOT NULL OR v_existing.id IS NULL OR d.id <> v_existing.id)
    )
    INTO v_has_active_primary;

    v_make_primary := CASE
        WHEN p_is_primary_alarm_device IS TRUE THEN TRUE
        WHEN p_is_primary_alarm_device IS FALSE THEN FALSE
        ELSE NOT v_has_active_primary
    END;

    -- Demote existing active primary devices before promoting another (satisfies partial unique index).
    IF v_make_primary THEN
        UPDATE public.devices
        SET
            is_primary_alarm_device = FALSE,
            updated_at = NOW()
        WHERE user_id = p_user_id
          AND revoked_at IS NULL
          AND is_primary_alarm_device = TRUE
          AND (v_rebound_from IS NOT NULL OR v_existing.id IS NULL OR id <> v_existing.id);
    END IF;

    -- 5. Update same-user row or insert a fresh active device row.
    IF v_existing.id IS NOT NULL AND v_existing.user_id = p_user_id THEN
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
            revoked_at = NULL,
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

REVOKE ALL ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.upsert_device_registration(UUID, TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, BOOLEAN, BOOLEAN) TO service_role;

-- 4.3 Transactional device soft-revocation (logout / invalid token)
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
            revoked_at = NOW(),
            is_primary_alarm_device = FALSE,
            updated_at = NOW()
        WHERE d.user_id = p_user_id
          AND d.revoked_at IS NULL
          AND (
              (p_device_id IS NOT NULL AND d.id = p_device_id)
              OR (p_fcm_token IS NOT NULL AND d.fcm_token = p_fcm_token)
          )
        RETURNING d.id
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

REVOKE ALL ON FUNCTION public.revoke_device_registration(UUID, UUID, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.revoke_device_registration(UUID, UUID, TEXT) TO service_role;

-- ----------------------------------------------------------------------------
-- 5. Least-Privilege Grants & Row Level Security (RLS)
-- ----------------------------------------------------------------------------
ALTER TABLE public.profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification_preferences ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.devices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_blocks ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_mutes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.remote_alarm_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.idempotency_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.security_audit_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.rate_limit_buckets ENABLE ROW LEVEL SECURITY;

-- Strip default broad privileges from anon & authenticated explicitly.
REVOKE ALL ON TABLE
    public.profiles,
    public.user_settings,
    public.notification_preferences,
    public.devices,
    public.user_blocks,
    public.user_mutes,
    public.remote_alarm_settings,
    public.idempotency_keys,
    public.security_audit_events,
    public.rate_limit_buckets
FROM anon, authenticated;

-- PROFILES: own read; column-restricted own update (avatar_path ONLY via upload-avatar).
GRANT SELECT ON public.profiles TO authenticated;
GRANT UPDATE (username, display_name, bio, onboarding_completed_at) ON public.profiles TO authenticated;

CREATE POLICY "users_read_own_profile"
    ON public.profiles
    FOR SELECT
    TO authenticated
    USING (id = (SELECT auth.uid()));

CREATE POLICY "users_update_own_profile"
    ON public.profiles
    FOR UPDATE
    TO authenticated
    USING (id = (SELECT auth.uid()))
    WITH CHECK (id = (SELECT auth.uid()));

-- USER SETTINGS: own read & update (column-restricted).
GRANT SELECT ON public.user_settings TO authenticated;
GRANT UPDATE (timezone_id, locale, theme, week_starts_on) ON public.user_settings TO authenticated;

CREATE POLICY "users_read_own_settings"
    ON public.user_settings
    FOR SELECT
    TO authenticated
    USING (user_id = (SELECT auth.uid()));

CREATE POLICY "users_update_own_settings"
    ON public.user_settings
    FOR UPDATE
    TO authenticated
    USING (user_id = (SELECT auth.uid()))
    WITH CHECK (user_id = (SELECT auth.uid()));

-- NOTIFICATION PREFERENCES: own read & update (column-restricted).
GRANT SELECT ON public.notification_preferences TO authenticated;
GRANT UPDATE (enabled, sound_enabled, vibration_enabled) ON public.notification_preferences TO authenticated;

CREATE POLICY "users_read_own_notification_preferences"
    ON public.notification_preferences
    FOR SELECT
    TO authenticated
    USING (user_id = (SELECT auth.uid()));

CREATE POLICY "users_update_own_notification_preferences"
    ON public.notification_preferences
    FOR UPDATE
    TO authenticated
    USING (user_id = (SELECT auth.uid()))
    WITH CHECK (user_id = (SELECT auth.uid()));

-- DEVICES: own read ONLY (all writes strictly through register-device Edge Function).
GRANT SELECT ON public.devices TO authenticated;

CREATE POLICY "users_read_own_devices"
    ON public.devices
    FOR SELECT
    TO authenticated
    USING (user_id = (SELECT auth.uid()));

-- USER BLOCKS: blocker manages own blocks; blocked user cannot view them.
GRANT SELECT, INSERT, DELETE ON public.user_blocks TO authenticated;

CREATE POLICY "users_read_own_blocks"
    ON public.user_blocks
    FOR SELECT
    TO authenticated
    USING (blocker_user_id = (SELECT auth.uid()));

CREATE POLICY "users_insert_own_blocks"
    ON public.user_blocks
    FOR INSERT
    TO authenticated
    WITH CHECK (blocker_user_id = (SELECT auth.uid()));

CREATE POLICY "users_delete_own_blocks"
    ON public.user_blocks
    FOR DELETE
    TO authenticated
    USING (blocker_user_id = (SELECT auth.uid()));

-- USER MUTES: muter manages own mutes.
GRANT SELECT, INSERT, DELETE ON public.user_mutes TO authenticated;

CREATE POLICY "users_read_own_mutes"
    ON public.user_mutes
    FOR SELECT
    TO authenticated
    USING (muter_user_id = (SELECT auth.uid()));

CREATE POLICY "users_insert_own_mutes"
    ON public.user_mutes
    FOR INSERT
    TO authenticated
    WITH CHECK (muter_user_id = (SELECT auth.uid()));

CREATE POLICY "users_delete_own_mutes"
    ON public.user_mutes
    FOR DELETE
    TO authenticated
    USING (muter_user_id = (SELECT auth.uid()));

-- REMOTE ALARM SETTINGS: own read ONLY (writes added via Stage 6 validated endpoint).
GRANT SELECT ON public.remote_alarm_settings TO authenticated;

CREATE POLICY "recipient_reads_remote_alarm_settings"
    ON public.remote_alarm_settings
    FOR SELECT
    TO authenticated
    USING (user_id = (SELECT auth.uid()));

-- Internal tables (idempotency_keys, security_audit_events, rate_limit_buckets):
-- RLS enabled, zero client policies, all client grants revoked above.

-- ----------------------------------------------------------------------------
-- 6. Private Storage Bucket: profile-avatars
-- Zero direct client INSERT/UPDATE/DELETE policies; uploads go strictly through
-- the upload-avatar Edge Function (which verifies byte size & magic bytes).
-- ----------------------------------------------------------------------------
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES (
    'profile-avatars',
    'profile-avatars',
    FALSE,
    5242880,
    ARRAY['image/jpeg', 'image/png', 'image/webp']
)
ON CONFLICT (id) DO UPDATE SET
    public = EXCLUDED.public,
    file_size_limit = EXCLUDED.file_size_limit,
    allowed_mime_types = EXCLUDED.allowed_mime_types;

DROP POLICY IF EXISTS "users_read_own_avatar_objects" ON storage.objects;
CREATE POLICY "users_read_own_avatar_objects"
    ON storage.objects
    FOR SELECT
    TO authenticated
    USING (
        bucket_id = 'profile-avatars'
        AND (storage.foldername(name))[1] = (SELECT auth.uid())::TEXT
    );

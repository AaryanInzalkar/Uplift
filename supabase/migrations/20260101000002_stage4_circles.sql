-- ============================================================================
-- UPLIFT STAGE 4: CIRCLES, MEMBERSHIPS, INVITES, ACTIVITIES, RLS & STORAGE
-- Migration: 20260101000002_stage4_circles.sql
-- Canonical reference: docs/DATABASE_SCHEMA.md (§6, §14.2, §23, §29, §37)
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Stage 4 Tables & Constraints
-- ----------------------------------------------------------------------------

-- CIRCLES
CREATE TABLE public.circles (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL,
    description TEXT,
    image_path TEXT,
    owner_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT circles_name_length_chk
        CHECK (char_length(trim(name)) BETWEEN 2 AND 60),
    CONSTRAINT circles_description_length_chk
        CHECK (description IS NULL OR char_length(description) <= 240)
);

CREATE INDEX circles_owner_user_idx
    ON public.circles (owner_user_id);

CREATE TRIGGER circles_updated_at
    BEFORE UPDATE ON public.circles
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

-- CIRCLE MEMBERS
CREATE TABLE public.circle_members (
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'member'
        CHECK (role IN ('owner', 'admin', 'member')),
    share_wakeup_status BOOLEAN NOT NULL DEFAULT FALSE,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (circle_id, user_id)
);

-- Guarantees at most one 'owner' row per Circle at all times (even mid-transaction).
CREATE UNIQUE INDEX circle_members_one_owner_idx
    ON public.circle_members (circle_id)
    WHERE role = 'owner';

CREATE INDEX circle_members_user_idx
    ON public.circle_members (user_id, joined_at DESC);

CREATE INDEX circle_members_circle_role_idx
    ON public.circle_members (circle_id, role);

ALTER TABLE public.circle_members REPLICA IDENTITY FULL;

-- CIRCLE INVITES (link/code invitations only; SHA-256 hash stored, raw token never stored)
CREATE TABLE public.circle_invites (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    created_by UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    token_hash TEXT NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    max_uses INTEGER NOT NULL DEFAULT 10
        CHECK (max_uses BETWEEN 1 AND 100),
    uses_count INTEGER NOT NULL DEFAULT 0
        CHECK (uses_count >= 0 AND uses_count <= max_uses),
    status TEXT NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'revoked', 'expired')),
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT circle_invites_expires_after_created_chk
        CHECK (expires_at > created_at)
);

CREATE INDEX circle_invites_circle_status_idx
    ON public.circle_invites (circle_id, status, created_at DESC);

CREATE INDEX circle_invites_active_expires_idx
    ON public.circle_invites (expires_at)
    WHERE status = 'active';

-- CIRCLE ACTIVITIES (safe, non-private Circle activity feed)
CREATE TABLE public.circle_activities (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    target_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    event_type TEXT NOT NULL CHECK (event_type IN (
        'circle_created',
        'member_joined',
        'member_left',
        'member_removed',
        'role_changed',
        'ownership_transferred',
        'wakeup_confirmed',
        'task_completed',
        'challenge_completed',
        'achievement_earned'
    )),
    entity_type TEXT,
    entity_id UUID,
    summary JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX circle_activities_circle_cursor_idx
    ON public.circle_activities (circle_id, created_at DESC, id DESC);

-- ----------------------------------------------------------------------------
-- 2. Requirement A: Deferred Single-Owner Database Invariant Triggers
-- Ensures at transaction commit that every existing Circle has EXACTLY ONE
-- circle_members row with role = 'owner' matching circles.owner_user_id.
-- Safely skips when the parent circles row was deleted in the same transaction.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.enforce_circle_single_owner()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_circle_ids UUID[];
    v_cid UUID;
    v_circle_owner UUID;
    v_owner_count INTEGER;
    v_member_owner UUID;
BEGIN
    IF TG_TABLE_NAME = 'circles' THEN
        v_circle_ids := ARRAY[NEW.id];
    ELSIF TG_TABLE_NAME = 'circle_members' THEN
        IF TG_OP = 'UPDATE' AND OLD.circle_id IS DISTINCT FROM NEW.circle_id THEN
            v_circle_ids := ARRAY[OLD.circle_id, NEW.circle_id];
        ELSE
            v_circle_ids := ARRAY[COALESCE(NEW.circle_id, OLD.circle_id)];
        END IF;
    ELSE
        RETURN NULL;
    END IF;

    FOREACH v_cid IN ARRAY v_circle_ids LOOP
        IF v_cid IS NULL THEN
            CONTINUE;
        END IF;

        SELECT c.owner_user_id
        INTO v_circle_owner
        FROM public.circles c
        WHERE c.id = v_cid;

        -- Parent Circle was deleted within this transaction (e.g., delete_circle_tx cascade).
        IF NOT FOUND THEN
            CONTINUE;
        END IF;

        SELECT COUNT(*), MIN(cm.user_id::TEXT)::UUID
        INTO v_owner_count, v_member_owner
        FROM public.circle_members cm
        WHERE cm.circle_id = v_cid
          AND cm.role = 'owner';

        IF v_owner_count <> 1 OR v_member_owner IS DISTINCT FROM v_circle_owner THEN
            RAISE EXCEPTION 'CIRCLE_OWNER_INVARIANT_VIOLATED'
                USING ERRCODE = '23514',
                      DETAIL = format('circle_id=%s owner_count=%s', v_cid, v_owner_count);
        END IF;
    END LOOP;

    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.enforce_circle_single_owner() FROM PUBLIC, anon, authenticated;

CREATE CONSTRAINT TRIGGER circles_enforce_owner_ct
    AFTER INSERT OR UPDATE OF owner_user_id ON public.circles
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION public.enforce_circle_single_owner();

CREATE CONSTRAINT TRIGGER circle_members_enforce_owner_ct
    AFTER INSERT OR UPDATE OF role, user_id, circle_id OR DELETE ON public.circle_members
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION public.enforce_circle_single_owner();

-- ----------------------------------------------------------------------------
-- 3. RLS & Storage Helper Functions (fixed search_path, least privilege)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.is_circle_member(p_circle_id UUID)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = p_circle_id
          AND cm.user_id = (SELECT auth.uid())
    );
$$;

CREATE OR REPLACE FUNCTION public.is_circle_admin_or_owner(p_circle_id UUID)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = p_circle_id
          AND cm.user_id = (SELECT auth.uid())
          AND cm.role IN ('owner', 'admin')
    );
$$;

CREATE OR REPLACE FUNCTION public.shares_circle_with(p_other_user_id UUID)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.circle_members cm_self
        INNER JOIN public.circle_members cm_other
            ON cm_other.circle_id = cm_self.circle_id
        WHERE cm_self.user_id = (SELECT auth.uid())
          AND cm_other.user_id = p_other_user_id
    );
$$;

CREATE OR REPLACE FUNCTION public.can_read_profile_avatar(p_object_name TEXT)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_folder TEXT;
    v_target_user_id UUID;
BEGIN
    IF (SELECT auth.uid()) IS NULL OR p_object_name IS NULL THEN
        RETURN FALSE;
    END IF;

    v_folder := (storage.foldername(p_object_name))[1];
    IF v_folder IS NULL OR v_folder !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$' THEN
        RETURN FALSE;
    END IF;

    v_target_user_id := v_folder::UUID;
    RETURN v_target_user_id = (SELECT auth.uid())
        OR public.shares_circle_with(v_target_user_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.can_read_circle_image(p_object_name TEXT)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_folder TEXT;
    v_circle_id UUID;
BEGIN
    IF (SELECT auth.uid()) IS NULL OR p_object_name IS NULL THEN
        RETURN FALSE;
    END IF;

    v_folder := (storage.foldername(p_object_name))[1];
    IF v_folder IS NULL OR v_folder !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$' THEN
        RETURN FALSE;
    END IF;

    v_circle_id := v_folder::UUID;
    RETURN public.is_circle_member(v_circle_id);
END;
$$;

REVOKE ALL ON FUNCTION public.is_circle_member(UUID) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.is_circle_admin_or_owner(UUID) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.shares_circle_with(UUID) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.can_read_profile_avatar(TEXT) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.can_read_circle_image(TEXT) FROM PUBLIC, anon;

GRANT EXECUTE ON FUNCTION public.is_circle_member(UUID) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.is_circle_admin_or_owner(UUID) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.shares_circle_with(UUID) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.can_read_profile_avatar(TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.can_read_circle_image(TEXT) TO authenticated, service_role;

-- ----------------------------------------------------------------------------
-- 4. Decision #4: Restricted Safe Co-Member Profile RPC (profiles RLS stays self-only)
-- Exposes ONLY safe identity fields — never onboarding_completed_at or private columns.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.get_circle_members_with_profiles(p_circle_id UUID)
RETURNS TABLE (
    circle_id UUID,
    user_id UUID,
    role TEXT,
    joined_at TIMESTAMPTZ,
    username TEXT,
    display_name TEXT,
    bio TEXT,
    avatar_path TEXT
)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    IF (SELECT auth.uid()) IS NULL THEN
        RETURN;
    END IF;

    IF NOT public.is_circle_member(p_circle_id) THEN
        RETURN;
    END IF;

    RETURN QUERY
    SELECT
        cm.circle_id,
        cm.user_id,
        cm.role,
        cm.joined_at,
        p.username,
        p.display_name,
        p.bio,
        p.avatar_path
    FROM public.circle_members cm
    INNER JOIN public.profiles p ON p.id = cm.user_id
    WHERE cm.circle_id = p_circle_id
    ORDER BY
        CASE cm.role
            WHEN 'owner' THEN 0
            WHEN 'admin' THEN 1
            ELSE 2
        END ASC,
        cm.joined_at ASC;
END;
$$;

REVOKE ALL ON FUNCTION public.get_circle_members_with_profiles(UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_circle_members_with_profiles(UUID) TO authenticated, service_role;

-- Safe summary RPC for the caller's Circles list (avoids N+1 queries and keeps profiles self-only).
CREATE OR REPLACE FUNCTION public.get_my_circles_summary()
RETURNS TABLE (
    id UUID,
    name TEXT,
    description TEXT,
    image_path TEXT,
    owner_user_id UUID,
    my_role TEXT,
    member_count INTEGER,
    preview_members JSONB,
    latest_activity_type TEXT,
    latest_activity_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ
)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    IF (SELECT auth.uid()) IS NULL THEN
        RETURN;
    END IF;

    RETURN QUERY
    SELECT
        c.id,
        c.name,
        c.description,
        c.image_path,
        c.owner_user_id,
        my_cm.role AS my_role,
        (
            SELECT COUNT(*)::INTEGER
            FROM public.circle_members cm_cnt
            WHERE cm_cnt.circle_id = c.id
        ) AS member_count,
        COALESCE(
            (
                SELECT jsonb_agg(
                    jsonb_build_object(
                        'user_id', sub.user_id,
                        'display_name', sub.display_name,
                        'avatar_path', sub.avatar_path
                    )
                    ORDER BY sub.role_rank ASC, sub.joined_at ASC
                )
                FROM (
                    SELECT
                        p.id AS user_id,
                        p.display_name,
                        p.avatar_path,
                        CASE cm_p.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END AS role_rank,
                        cm_p.joined_at
                    FROM public.circle_members cm_p
                    INNER JOIN public.profiles p ON p.id = cm_p.user_id
                    WHERE cm_p.circle_id = c.id
                    ORDER BY role_rank ASC, cm_p.joined_at ASC
                    LIMIT 4
                ) sub
            ),
            '[]'::JSONB
        ) AS preview_members,
        last_act.event_type AS latest_activity_type,
        last_act.created_at AS latest_activity_at,
        c.created_at,
        c.updated_at
    FROM public.circle_members my_cm
    INNER JOIN public.circles c ON c.id = my_cm.circle_id
    LEFT JOIN LATERAL (
        SELECT ca.event_type, ca.created_at
        FROM public.circle_activities ca
        WHERE ca.circle_id = c.id
        ORDER BY ca.created_at DESC, ca.id DESC
        LIMIT 1
    ) last_act ON TRUE
    WHERE my_cm.user_id = (SELECT auth.uid())
    ORDER BY COALESCE(last_act.created_at, c.updated_at) DESC, c.id DESC;
END;
$$;

REVOKE ALL ON FUNCTION public.get_my_circles_summary() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_my_circles_summary() TO authenticated, service_role;

-- ----------------------------------------------------------------------------
-- 5. Transactional Server-Only RPCs (service_role ONLY)
-- ----------------------------------------------------------------------------

-- 5.1 Create Circle transactionally with idempotency and membership/owned caps
CREATE OR REPLACE FUNCTION public.create_circle_tx(
    p_owner_id UUID,
    p_name TEXT,
    p_description TEXT,
    p_idempotency_key TEXT,
    p_max_owned INTEGER DEFAULT 10,
    p_max_memberships INTEGER DEFAULT 20
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_name TEXT := trim(COALESCE(p_name, ''));
    v_description TEXT := NULLIF(trim(COALESCE(p_description, '')), '');
    v_request_hash TEXT;
    v_existing_resp JSONB;
    v_owned_count INTEGER;
    v_member_count INTEGER;
    v_circle public.circles;
    v_response JSONB;
BEGIN
    IF p_owner_id IS NULL THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;
    IF char_length(v_name) < 2 OR char_length(v_name) > 60 THEN
        RAISE EXCEPTION 'INVALID_CIRCLE_NAME' USING ERRCODE = 'P0001';
    END IF;
    IF v_description IS NOT NULL AND char_length(v_description) > 240 THEN
        RAISE EXCEPTION 'INVALID_CIRCLE_DESCRIPTION' USING ERRCODE = 'P0001';
    END IF;
    IF p_idempotency_key IS NULL OR char_length(trim(p_idempotency_key)) < 8 OR char_length(trim(p_idempotency_key)) > 128 THEN
        RAISE EXCEPTION 'INVALID_IDEMPOTENCY_KEY' USING ERRCODE = 'P0001';
    END IF;

    PERFORM pg_advisory_xact_lock(hashtextextended('circle_user:' || p_owner_id::TEXT, 0));

    v_request_hash := encode(
        sha256(convert_to(v_name || '|' || COALESCE(v_description, ''), 'UTF8')),
        'hex'
    );

    -- Check idempotent replay first.
    SELECT ik.response_body
    INTO v_existing_resp
    FROM public.idempotency_keys ik
    WHERE ik.user_id = p_owner_id
      AND ik.operation = 'create_circle'
      AND ik.idempotency_key = trim(p_idempotency_key)
      AND ik.expires_at > NOW();

    IF FOUND AND v_existing_resp IS NOT NULL THEN
        RETURN v_existing_resp;
    END IF;

    SELECT COUNT(*) INTO v_owned_count
    FROM public.circles c
    WHERE c.owner_user_id = p_owner_id;

    IF v_owned_count >= p_max_owned THEN
        RAISE EXCEPTION 'CIRCLE_LIMIT_REACHED' USING ERRCODE = 'P0001';
    END IF;

    SELECT COUNT(*) INTO v_member_count
    FROM public.circle_members cm
    WHERE cm.user_id = p_owner_id;

    IF v_member_count >= p_max_memberships THEN
        RAISE EXCEPTION 'CIRCLE_LIMIT_REACHED' USING ERRCODE = 'P0001';
    END IF;

    INSERT INTO public.circles (name, description, owner_user_id)
    VALUES (v_name, v_description, p_owner_id)
    RETURNING * INTO v_circle;

    INSERT INTO public.circle_members (circle_id, user_id, role)
    VALUES (v_circle.id, p_owner_id, 'owner');

    INSERT INTO public.circle_activities (circle_id, actor_user_id, event_type, entity_type, entity_id)
    VALUES (v_circle.id, p_owner_id, 'circle_created', 'circle', v_circle.id);

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (p_owner_id, 'circle_created', 'circle', v_circle.id, '{}'::JSONB);

    v_response := jsonb_build_object(
        'id', v_circle.id,
        'name', v_circle.name,
        'description', v_circle.description,
        'image_path', v_circle.image_path,
        'owner_user_id', v_circle.owner_user_id,
        'created_at', v_circle.created_at,
        'updated_at', v_circle.updated_at
    );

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
        p_owner_id,
        'create_circle',
        trim(p_idempotency_key),
        v_request_hash,
        201,
        v_response,
        NOW() + INTERVAL '24 hours'
    )
    ON CONFLICT (user_id, operation, idempotency_key)
    DO UPDATE SET
        request_hash = EXCLUDED.request_hash,
        response_status = EXCLUDED.response_status,
        response_body = EXCLUDED.response_body,
        expires_at = EXCLUDED.expires_at;

    RETURN v_response;
END;
$$;

-- 5.2 Update Circle metadata (owner/admin only, optimistic concurrency check)
CREATE OR REPLACE FUNCTION public.update_circle_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_name TEXT,
    p_description TEXT,
    p_expected_updated_at TIMESTAMPTZ DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_name TEXT := trim(COALESCE(p_name, ''));
    v_description TEXT := NULLIF(trim(COALESCE(p_description, '')), '');
    v_circle public.circles;
    v_actor_role TEXT;
BEGIN
    IF char_length(v_name) < 2 OR char_length(v_name) > 60 THEN
        RAISE EXCEPTION 'INVALID_CIRCLE_NAME' USING ERRCODE = 'P0001';
    END IF;
    IF v_description IS NOT NULL AND char_length(v_description) > 240 THEN
        RAISE EXCEPTION 'INVALID_CIRCLE_DESCRIPTION' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_circle
    FROM public.circles c
    WHERE c.id = p_circle_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    IF v_actor_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    IF p_expected_updated_at IS NOT NULL
       AND date_trunc('milliseconds', v_circle.updated_at) <> date_trunc('milliseconds', p_expected_updated_at) THEN
        RAISE EXCEPTION 'CIRCLE_CONFLICT' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.circles
    SET
        name = v_name,
        description = v_description
    WHERE id = p_circle_id
    RETURNING * INTO v_circle;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (p_actor_id, 'circle_updated', 'circle', p_circle_id, '{}'::JSONB);

    RETURN jsonb_build_object(
        'id', v_circle.id,
        'name', v_circle.name,
        'description', v_circle.description,
        'image_path', v_circle.image_path,
        'owner_user_id', v_circle.owner_user_id,
        'created_at', v_circle.created_at,
        'updated_at', v_circle.updated_at
    );
END;
$$;

-- 5.3 Delete Circle (owner only; returns image_path for Storage cleanup)
CREATE OR REPLACE FUNCTION public.delete_circle_tx(
    p_circle_id UUID,
    p_actor_id UUID
)
RETURNS TEXT
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_circle public.circles;
    v_actor_role TEXT;
BEGIN
    SELECT * INTO v_circle
    FROM public.circles c
    WHERE c.id = p_circle_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    IF v_actor_role <> 'owner' THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (p_actor_id, 'circle_deleted', 'circle', p_circle_id, '{}'::JSONB);

    DELETE FROM public.circles WHERE id = p_circle_id;

    RETURN v_circle.image_path;
END;
$$;

-- 5.4 Create Circle Invite (owner/admin only; enforces active invite cap)
CREATE OR REPLACE FUNCTION public.create_circle_invite_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_token_hash TEXT,
    p_expires_at TIMESTAMPTZ,
    p_max_uses INTEGER,
    p_max_active_invites INTEGER DEFAULT 5,
    p_revoke_existing BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_actor_role TEXT;
    v_active_count INTEGER;
    v_invite public.circle_invites;
BEGIN
    IF p_token_hash IS NULL OR char_length(p_token_hash) <> 64 THEN
        RAISE EXCEPTION 'INVALID_INVITE_TOKEN' USING ERRCODE = 'P0001';
    END IF;
    IF p_expires_at IS NULL OR p_expires_at <= NOW() THEN
        RAISE EXCEPTION 'INVALID_INVITE_EXPIRY' USING ERRCODE = 'P0001';
    END IF;
    IF p_max_uses IS NULL OR p_max_uses < 1 OR p_max_uses > 100 THEN
        RAISE EXCEPTION 'INVALID_INVITE_MAX_USES' USING ERRCODE = 'P0001';
    END IF;

    PERFORM 1 FROM public.circles WHERE id = p_circle_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;
    IF v_actor_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    -- Lazily expire stale active invites for this Circle.
    UPDATE public.circle_invites
    SET status = 'expired'
    WHERE circle_id = p_circle_id
      AND status = 'active'
      AND expires_at <= NOW();

    IF p_revoke_existing THEN
        UPDATE public.circle_invites
        SET status = 'revoked', revoked_at = NOW()
        WHERE circle_id = p_circle_id
          AND status = 'active';
    ELSE
        SELECT COUNT(*) INTO v_active_count
        FROM public.circle_invites ci
        WHERE ci.circle_id = p_circle_id
          AND ci.status = 'active';

        IF v_active_count >= p_max_active_invites THEN
            RAISE EXCEPTION 'ACTIVE_INVITE_LIMIT_REACHED' USING ERRCODE = 'P0001';
        END IF;
    END IF;

    INSERT INTO public.circle_invites (circle_id, created_by, token_hash, expires_at, max_uses)
    VALUES (p_circle_id, p_actor_id, p_token_hash, p_expires_at, p_max_uses)
    RETURNING * INTO v_invite;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_actor_id,
        'circle_invite_created',
        'circle_invite',
        v_invite.id,
        jsonb_build_object('circle_id', p_circle_id, 'max_uses', p_max_uses)
    );

    RETURN jsonb_build_object(
        'id', v_invite.id,
        'circle_id', v_invite.circle_id,
        'created_by', v_invite.created_by,
        'expires_at', v_invite.expires_at,
        'max_uses', v_invite.max_uses,
        'uses_count', v_invite.uses_count,
        'status', v_invite.status,
        'created_at', v_invite.created_at
    );
END;
$$;

-- 5.5 Revoke Circle Invite (owner/admin only)
CREATE OR REPLACE FUNCTION public.revoke_circle_invite_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_invite_id UUID
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_actor_role TEXT;
BEGIN
    PERFORM 1 FROM public.circles WHERE id = p_circle_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;
    IF v_actor_role NOT IN ('owner', 'admin') THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    UPDATE public.circle_invites
    SET status = 'revoked', revoked_at = NOW()
    WHERE id = p_invite_id
      AND circle_id = p_circle_id
      AND status = 'active';

    IF NOT FOUND THEN
        RAISE EXCEPTION 'INVITE_INVALID' USING ERRCODE = 'P0001';
    END IF;

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_actor_id,
        'circle_invite_revoked',
        'circle_invite',
        p_invite_id,
        jsonb_build_object('circle_id', p_circle_id)
    );
END;
$$;

-- 5.6 Safe Preview of Circle Invite (never reveals Circle info before validation or if blocked)
CREATE OR REPLACE FUNCTION public.preview_circle_invite_tx(
    p_user_id UUID,
    p_token_hash TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_invite public.circle_invites;
    v_circle public.circles;
    v_is_blocked BOOLEAN;
    v_member_count INTEGER;
    v_already_member BOOLEAN;
BEGIN
    SELECT * INTO v_invite
    FROM public.circle_invites ci
    WHERE ci.token_hash = p_token_hash;

    IF NOT FOUND OR v_invite.status = 'revoked' THEN
        RETURN jsonb_build_object('status', 'invalid');
    END IF;

    SELECT * INTO v_circle
    FROM public.circles c
    WHERE c.id = v_invite.circle_id;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('status', 'invalid');
    END IF;

    -- Silently treat blocked callers as invalid so block relationships are never leaked.
    SELECT EXISTS (
        SELECT 1
        FROM public.user_blocks ub
        WHERE (ub.blocker_user_id = v_circle.owner_user_id AND ub.blocked_user_id = p_user_id)
           OR (v_invite.created_by IS NOT NULL AND ub.blocker_user_id = v_invite.created_by AND ub.blocked_user_id = p_user_id)
    ) INTO v_is_blocked;

    IF v_is_blocked THEN
        RETURN jsonb_build_object('status', 'invalid');
    END IF;

    IF v_invite.status = 'expired' OR v_invite.expires_at <= NOW() THEN
        IF v_invite.status = 'active' THEN
            UPDATE public.circle_invites SET status = 'expired' WHERE id = v_invite.id;
        END IF;
        RETURN jsonb_build_object('status', 'expired');
    END IF;

    IF v_invite.uses_count >= v_invite.max_uses THEN
        RETURN jsonb_build_object('status', 'exhausted');
    END IF;

    SELECT COUNT(*)::INTEGER INTO v_member_count
    FROM public.circle_members cm
    WHERE cm.circle_id = v_circle.id;

    SELECT EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = v_circle.id
          AND cm.user_id = p_user_id
    ) INTO v_already_member;

    RETURN jsonb_build_object(
        'status', 'valid',
        'circle_name', v_circle.name,
        'member_count', v_member_count,
        'expires_at', v_invite.expires_at,
        'already_member', v_already_member
    );
END;
$$;

-- 5.7 Atomic Invite Redemption (race-safe for single-use / last-use limits)
CREATE OR REPLACE FUNCTION public.redeem_circle_invite_tx(
    p_user_id UUID,
    p_token_hash TEXT,
    p_max_members INTEGER DEFAULT 25,
    p_max_memberships INTEGER DEFAULT 20
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_invite public.circle_invites;
    v_circle public.circles;
    v_is_blocked BOOLEAN;
    v_member_count INTEGER;
    v_user_memberships INTEGER;
    v_new_uses INTEGER;
BEGIN
    IF p_user_id IS NULL THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = 'P0001';
    END IF;

    -- Lock the invite row first to serialize concurrent redemptions of the same token.
    SELECT * INTO v_invite
    FROM public.circle_invites ci
    WHERE ci.token_hash = p_token_hash
    FOR UPDATE;

    IF NOT FOUND OR v_invite.status = 'revoked' THEN
        RAISE EXCEPTION 'INVITE_INVALID' USING ERRCODE = 'P0001';
    END IF;

    -- Lock Circle then User in consistent order to prevent deadlocks and cap races.
    PERFORM pg_advisory_xact_lock(hashtextextended('circle_room:' || v_invite.circle_id::TEXT, 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('circle_user:' || p_user_id::TEXT, 0));

    SELECT * INTO v_circle
    FROM public.circles c
    WHERE c.id = v_invite.circle_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'INVITE_INVALID' USING ERRCODE = 'P0001';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.user_blocks ub
        WHERE (ub.blocker_user_id = v_circle.owner_user_id AND ub.blocked_user_id = p_user_id)
           OR (v_invite.created_by IS NOT NULL AND ub.blocker_user_id = v_invite.created_by AND ub.blocked_user_id = p_user_id)
    ) INTO v_is_blocked;

    IF v_is_blocked THEN
        RAISE EXCEPTION 'INVITE_INVALID' USING ERRCODE = 'P0001';
    END IF;

    IF v_invite.status = 'expired' THEN
        IF v_invite.uses_count >= v_invite.max_uses THEN
            RAISE EXCEPTION 'INVITE_EXHAUSTED' USING ERRCODE = 'P0001';
        END IF;
        RAISE EXCEPTION 'INVITE_EXPIRED' USING ERRCODE = 'P0001';
    END IF;

    IF v_invite.expires_at <= NOW() THEN
        UPDATE public.circle_invites SET status = 'expired' WHERE id = v_invite.id;
        RAISE EXCEPTION 'INVITE_EXPIRED' USING ERRCODE = 'P0001';
    END IF;

    IF v_invite.uses_count >= v_invite.max_uses THEN
        UPDATE public.circle_invites SET status = 'expired' WHERE id = v_invite.id;
        RAISE EXCEPTION 'INVITE_EXHAUSTED' USING ERRCODE = 'P0001';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = v_circle.id
          AND cm.user_id = p_user_id
    ) THEN
        RAISE EXCEPTION 'ALREADY_MEMBER' USING ERRCODE = 'P0001';
    END IF;

    SELECT COUNT(*) INTO v_member_count
    FROM public.circle_members cm
    WHERE cm.circle_id = v_circle.id;

    IF v_member_count >= p_max_members THEN
        RAISE EXCEPTION 'MEMBER_LIMIT_REACHED' USING ERRCODE = 'P0001';
    END IF;

    SELECT COUNT(*) INTO v_user_memberships
    FROM public.circle_members cm
    WHERE cm.user_id = p_user_id;

    IF v_user_memberships >= p_max_memberships THEN
        RAISE EXCEPTION 'CIRCLE_LIMIT_REACHED' USING ERRCODE = 'P0001';
    END IF;

    v_new_uses := v_invite.uses_count + 1;
    UPDATE public.circle_invites
    SET
        uses_count = v_new_uses,
        status = CASE WHEN v_new_uses >= max_uses THEN 'expired' ELSE 'active' END
    WHERE id = v_invite.id;

    INSERT INTO public.circle_members (circle_id, user_id, role)
    VALUES (v_circle.id, p_user_id, 'member');

    INSERT INTO public.circle_activities (circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id)
    VALUES (v_circle.id, p_user_id, p_user_id, 'member_joined', 'circle_member', p_user_id);

    INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_user_id,
        'circle_invite_accepted',
        'circle',
        v_circle.id,
        jsonb_build_object('invite_id', v_invite.id)
    );

    RETURN jsonb_build_object(
        'circle_id', v_circle.id,
        'circle_name', v_circle.name
    );
END;
$$;

-- 5.8 Update Member Role (owner only; member <-> admin)
CREATE OR REPLACE FUNCTION public.update_circle_member_role_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_target_user_id UUID,
    p_new_role TEXT
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_actor_role TEXT;
    v_target_role TEXT;
BEGIN
    IF p_new_role NOT IN ('admin', 'member') THEN
        RAISE EXCEPTION 'INVALID_ROLE' USING ERRCODE = 'P0001';
    END IF;

    PERFORM 1 FROM public.circles WHERE id = p_circle_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;
    IF v_actor_role <> 'owner' THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;
    IF p_actor_id = p_target_user_id THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_target_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_target_user_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'MEMBER_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;
    IF v_target_role = 'owner' THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;
    IF v_target_role = p_new_role THEN
        RETURN;
    END IF;

    UPDATE public.circle_members
    SET role = p_new_role
    WHERE circle_id = p_circle_id
      AND user_id = p_target_user_id;

    INSERT INTO public.circle_activities (circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id, summary)
    VALUES (
        p_circle_id,
        p_actor_id,
        p_target_user_id,
        'role_changed',
        'circle_member',
        p_target_user_id,
        jsonb_build_object('new_role', p_new_role)
    );

    INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_actor_id,
        p_target_user_id,
        'circle_role_changed',
        'circle',
        p_circle_id,
        jsonb_build_object('old_role', v_target_role, 'new_role', p_new_role)
    );
END;
$$;

-- 5.9 Atomic Ownership Transfer (owner -> active member; old owner becomes admin)
CREATE OR REPLACE FUNCTION public.transfer_circle_ownership_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_new_owner_id UUID
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_actor_role TEXT;
BEGIN
    IF p_new_owner_id IS NULL THEN
        RAISE EXCEPTION 'INVALID_OWNER_TARGET' USING ERRCODE = 'P0001';
    END IF;

    PERFORM 1 FROM public.circles WHERE id = p_circle_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;
    IF v_actor_role <> 'owner' THEN
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;
    IF p_new_owner_id = p_actor_id THEN
        RAISE EXCEPTION 'INVALID_OWNER_TARGET' USING ERRCODE = 'P0001';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = p_circle_id
          AND cm.user_id = p_new_owner_id
    ) THEN
        RAISE EXCEPTION 'MEMBER_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    -- Order satisfies circle_members_one_owner_idx immediately AND deferred owner invariant at commit.
    UPDATE public.circle_members
    SET role = 'admin'
    WHERE circle_id = p_circle_id
      AND user_id = p_actor_id;

    UPDATE public.circle_members
    SET role = 'owner'
    WHERE circle_id = p_circle_id
      AND user_id = p_new_owner_id;

    UPDATE public.circles
    SET owner_user_id = p_new_owner_id
    WHERE id = p_circle_id;

    INSERT INTO public.circle_activities (circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id)
    VALUES (p_circle_id, p_actor_id, p_new_owner_id, 'ownership_transferred', 'circle', p_circle_id);

    INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, entity_type, entity_id, metadata)
    VALUES (p_actor_id, p_new_owner_id, 'circle_ownership_transferred', 'circle', p_circle_id, '{}'::JSONB);
END;
$$;

-- 5.10 Remove Member or Leave Circle (enforces role matrix & owner leave rules)
CREATE OR REPLACE FUNCTION public.remove_or_leave_circle_tx(
    p_circle_id UUID,
    p_actor_id UUID,
    p_target_user_id UUID
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_actor_role TEXT;
    v_target_role TEXT;
    v_other_count INTEGER;
BEGIN
    PERFORM 1 FROM public.circles WHERE id = p_circle_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    SELECT cm.role INTO v_actor_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_actor_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'CIRCLE_UNAVAILABLE' USING ERRCODE = 'P0001';
    END IF;

    -- Self-leave
    IF p_actor_id = p_target_user_id THEN
        IF v_actor_role = 'owner' THEN
            SELECT COUNT(*) INTO v_other_count
            FROM public.circle_members cm
            WHERE cm.circle_id = p_circle_id
              AND cm.user_id <> p_actor_id;

            IF v_other_count > 0 THEN
                RAISE EXCEPTION 'OWNER_TRANSFER_REQUIRED' USING ERRCODE = 'P0001';
            ELSE
                RAISE EXCEPTION 'SOLE_OWNER_MUST_DELETE' USING ERRCODE = 'P0001';
            END IF;
        END IF;

        DELETE FROM public.circle_members
        WHERE circle_id = p_circle_id
          AND user_id = p_actor_id;

        INSERT INTO public.circle_activities (circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id)
        VALUES (p_circle_id, p_actor_id, p_actor_id, 'member_left', 'circle', p_circle_id);

        INSERT INTO public.security_audit_events (actor_user_id, action, entity_type, entity_id, metadata)
        VALUES (p_actor_id, 'circle_left', 'circle', p_circle_id, '{}'::JSONB);
        RETURN;
    END IF;

    -- Removing another member
    SELECT cm.role INTO v_target_role
    FROM public.circle_members cm
    WHERE cm.circle_id = p_circle_id
      AND cm.user_id = p_target_user_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'MEMBER_NOT_FOUND' USING ERRCODE = 'P0001';
    END IF;

    IF v_actor_role = 'owner' THEN
        IF v_target_role = 'owner' THEN
            RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
        END IF;
    ELSIF v_actor_role = 'admin' THEN
        IF v_target_role <> 'member' THEN
            RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
        END IF;
    ELSE
        RAISE EXCEPTION 'INSUFFICIENT_ROLE' USING ERRCODE = 'P0001';
    END IF;

    DELETE FROM public.circle_members
    WHERE circle_id = p_circle_id
      AND user_id = p_target_user_id;

    INSERT INTO public.circle_activities (circle_id, actor_user_id, target_user_id, event_type, entity_type, entity_id)
    VALUES (p_circle_id, p_actor_id, p_target_user_id, 'member_removed', 'circle', p_circle_id);

    INSERT INTO public.security_audit_events (actor_user_id, target_user_id, action, entity_type, entity_id, metadata)
    VALUES (
        p_actor_id,
        p_target_user_id,
        'circle_member_removed',
        'circle',
        p_circle_id,
        jsonb_build_object('removed_role', v_target_role)
    );
END;
$$;

-- Restrict ALL transactional RPCs strictly to service_role.
REVOKE ALL ON FUNCTION public.create_circle_tx(UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.update_circle_tx(UUID, UUID, TEXT, TEXT, TIMESTAMPTZ) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.delete_circle_tx(UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.create_circle_invite_tx(UUID, UUID, TEXT, TIMESTAMPTZ, INTEGER, INTEGER, BOOLEAN) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.revoke_circle_invite_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.preview_circle_invite_tx(UUID, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.redeem_circle_invite_tx(UUID, TEXT, INTEGER, INTEGER) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.update_circle_member_role_tx(UUID, UUID, UUID, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.transfer_circle_ownership_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.remove_or_leave_circle_tx(UUID, UUID, UUID) FROM PUBLIC, anon, authenticated;

GRANT EXECUTE ON FUNCTION public.create_circle_tx(UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER) TO service_role;
GRANT EXECUTE ON FUNCTION public.update_circle_tx(UUID, UUID, TEXT, TEXT, TIMESTAMPTZ) TO service_role;
GRANT EXECUTE ON FUNCTION public.delete_circle_tx(UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.create_circle_invite_tx(UUID, UUID, TEXT, TIMESTAMPTZ, INTEGER, INTEGER, BOOLEAN) TO service_role;
GRANT EXECUTE ON FUNCTION public.revoke_circle_invite_tx(UUID, UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.preview_circle_invite_tx(UUID, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.redeem_circle_invite_tx(UUID, TEXT, INTEGER, INTEGER) TO service_role;
GRANT EXECUTE ON FUNCTION public.update_circle_member_role_tx(UUID, UUID, UUID, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.transfer_circle_ownership_tx(UUID, UUID, UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.remove_or_leave_circle_tx(UUID, UUID, UUID) TO service_role;

-- ----------------------------------------------------------------------------
-- 6. Least-Privilege Grants & Row Level Security (RLS)
-- ----------------------------------------------------------------------------
ALTER TABLE public.circles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_members ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_invites ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_activities ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE
    public.circles,
    public.circle_members,
    public.circle_invites,
    public.circle_activities
FROM anon, authenticated;

-- CIRCLES: member SELECT only; all writes via Edge Functions.
GRANT SELECT ON public.circles TO authenticated;

CREATE POLICY "circle_members_read_circle"
    ON public.circles
    FOR SELECT
    TO authenticated
    USING (public.is_circle_member(id));

-- CIRCLE MEMBERS: self or co-member SELECT only (self allows Realtime DELETE delivery).
GRANT SELECT ON public.circle_members TO authenticated;

CREATE POLICY "members_read_circle_membership"
    ON public.circle_members
    FOR SELECT
    TO authenticated
    USING (
        user_id = (SELECT auth.uid())
        OR public.is_circle_member(circle_id)
    );

-- CIRCLE INVITES: owner/admin SELECT only; token_hash column NEVER granted to clients.
GRANT SELECT (
    id,
    circle_id,
    created_by,
    expires_at,
    max_uses,
    uses_count,
    status,
    revoked_at,
    created_at
) ON public.circle_invites TO authenticated;

CREATE POLICY "circle_admins_read_invites"
    ON public.circle_invites
    FOR SELECT
    TO authenticated
    USING (public.is_circle_admin_or_owner(circle_id));

-- CIRCLE ACTIVITIES: member SELECT only; server-side inserts only.
GRANT SELECT ON public.circle_activities TO authenticated;

CREATE POLICY "circle_members_read_activities"
    ON public.circle_activities
    FOR SELECT
    TO authenticated
    USING (public.is_circle_member(circle_id));

-- Note: public.profiles RLS remains strictly self-only (Stage 3 Migration 001 unchanged).

-- ----------------------------------------------------------------------------
-- 7. Private Storage Bucket: circle-images + Circle-scoped profile-avatars read
-- Zero direct client INSERT/UPDATE/DELETE policies; uploads go strictly through
-- upload-avatar / upload-circle-image Edge Functions (magic-byte verified).
-- ----------------------------------------------------------------------------
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES (
    'circle-images',
    'circle-images',
    FALSE,
    5242880,
    ARRAY['image/jpeg', 'image/png', 'image/webp']
)
ON CONFLICT (id) DO UPDATE SET
    public = EXCLUDED.public,
    file_size_limit = EXCLUDED.file_size_limit,
    allowed_mime_types = EXCLUDED.allowed_mime_types;

DROP POLICY IF EXISTS "users_read_own_avatar_objects" ON storage.objects;
DROP POLICY IF EXISTS "circle_scoped_read_profile_avatars" ON storage.objects;
CREATE POLICY "circle_scoped_read_profile_avatars"
    ON storage.objects
    FOR SELECT
    TO authenticated
    USING (
        bucket_id = 'profile-avatars'
        AND public.can_read_profile_avatar(name)
    );

DROP POLICY IF EXISTS "circle_members_read_circle_images" ON storage.objects;
CREATE POLICY "circle_members_read_circle_images"
    ON storage.objects
    FOR SELECT
    TO authenticated
    USING (
        bucket_id = 'circle-images'
        AND public.can_read_circle_image(name)
    );

-- ----------------------------------------------------------------------------
-- 8. Realtime Publication (invalidation hints only; RLS enforced)
-- ----------------------------------------------------------------------------
ALTER PUBLICATION supabase_realtime ADD TABLE
    public.circles,
    public.circle_members,
    public.circle_invites,
    public.circle_activities;

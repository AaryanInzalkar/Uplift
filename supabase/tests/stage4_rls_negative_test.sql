-- ============================================================================
-- UPLIFT STAGE 4: MULTI-USER RLS, COLUMN-GRANT, DEFERRED SINGLE-OWNER
-- INVARIANT, STORAGE & PRIVACY NEGATIVE TEST SUITE
-- Runs inside a transaction and rolls back cleanly at the end.
-- Execute with:
--   Get-Content supabase/tests/stage4_rls_negative_test.sql -Raw |
--     docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -v ON_ERROR_STOP=1
-- ============================================================================

BEGIN;

DO $$
DECLARE
    v_owner    UUID := 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
    v_admin    UUID := 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
    v_member   UUID := 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
    v_outsider UUID := 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
    v_circle   JSONB;
    v_circle_id UUID;
    v_circle2_id UUID;
    v_invite   JSONB;
    v_invite_id UUID;
    v_hash_a   TEXT := repeat('a', 64);
    v_hash_b   TEXT := repeat('b', 64);
    v_hash_c   TEXT := repeat('c', 64);
    v_preview  JSONB;
    v_cnt      INTEGER;
    v_failed   BOOLEAN;
    v_deleted_img TEXT;
    v_tbl      TEXT;
BEGIN
    -- 1. Create 4 test users via auth.users (triggers handle_new_user()).
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at)
    VALUES
        (v_owner,    '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's4_owner@example.test',    '{"display_name":"Owner User"}'::jsonb, NOW(), NOW()),
        (v_admin,    '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's4_admin@example.test',    '{"display_name":"Admin User"}'::jsonb, NOW(), NOW()),
        (v_member,   '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's4_member@example.test',   '{"display_name":"Member User"}'::jsonb, NOW(), NOW()),
        (v_outsider, '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's4_outsider@example.test', '{"display_name":"Outsider User"}'::jsonb, NOW(), NOW());

    UPDATE public.profiles SET username = 's4_owner', onboarding_completed_at = NOW() WHERE id = v_owner;
    UPDATE public.profiles SET username = 's4_admin', onboarding_completed_at = NOW() WHERE id = v_admin;
    UPDATE public.profiles SET username = 's4_member', onboarding_completed_at = NOW() WHERE id = v_member;
    UPDATE public.profiles SET username = 's4_outsider', onboarding_completed_at = NOW() WHERE id = v_outsider;

    -- 2. Verify RLS enabled on all Stage 4 tables.
    FOREACH v_tbl IN ARRAY ARRAY['circles', 'circle_members', 'circle_invites', 'circle_activities'] LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relname = v_tbl AND c.relrowsecurity = TRUE
        ) THEN
            RAISE EXCEPTION 'FAIL: RLS not enabled on public.%', v_tbl;
        END IF;
    END LOOP;

    -- 3. Verify Requirement A deferred single-owner constraint triggers.
    -- 3a. Creating a circles row WITHOUT matching owner membership MUST fail at constraint check.
    v_failed := FALSE;
    BEGIN
        INSERT INTO public.circles (id, name, owner_user_id)
        VALUES ('eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee', 'Orphan Circle', v_owner);
        SET CONSTRAINTS public.circles_enforce_owner_ct IMMEDIATE;
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: circle without owner membership was allowed';
    END IF;

    -- 3b. Valid Circle creation via create_circle_tx succeeds (with idempotency replay).
    v_circle := public.create_circle_tx(v_owner, 'Study Squad', 'Daily focus group', 'idem-key-0001');
    v_circle_id := (v_circle ->> 'id')::UUID;

    IF (public.create_circle_tx(v_owner, 'Study Squad', 'Daily focus group', 'idem-key-0001') ->> 'id')::UUID <> v_circle_id THEN
        RAISE EXCEPTION 'FAIL: idempotency replay returned different circle_id';
    END IF;

    -- 3c. Deleting sole owner row directly without deleting Circle MUST fail.
    v_failed := FALSE;
    BEGIN
        DELETE FROM public.circle_members WHERE circle_id = v_circle_id AND user_id = v_owner;
        SET CONSTRAINTS public.circle_members_enforce_owner_ct IMMEDIATE;
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: deleting owner membership without deleting circle was allowed';
    END IF;

    -- 3d. Demoting owner without promoting another owner MUST fail.
    v_failed := FALSE;
    BEGIN
        UPDATE public.circle_members SET role = 'member' WHERE circle_id = v_circle_id AND user_id = v_owner;
        SET CONSTRAINTS public.circle_members_enforce_owner_ct IMMEDIATE;
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: demoting sole owner was allowed';
    END IF;

    -- 3e. Updating circles.owner_user_id to someone who is not role='owner' MUST fail.
    v_failed := FALSE;
    BEGIN
        UPDATE public.circles SET owner_user_id = v_admin WHERE id = v_circle_id;
        SET CONSTRAINTS public.circles_enforce_owner_ct IMMEDIATE;
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: mismatched circles.owner_user_id was allowed';
    END IF;

    -- 3f. Deleting an owner profile while owning a Circle MUST fail (ON DELETE RESTRICT).
    v_failed := FALSE;
    BEGIN
        DELETE FROM public.profiles WHERE id = v_owner;
    EXCEPTION WHEN foreign_key_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: deleting owner profile while owning a circle was allowed';
    END IF;

    -- 4. Invite admin & member, promote admin, test invite creation & preview privacy.
    v_invite := public.create_circle_invite_tx(v_circle_id, v_owner, v_hash_a, NOW() + INTERVAL '7 days', 5);
    v_invite_id := (v_invite ->> 'id')::UUID;

    PERFORM public.redeem_circle_invite_tx(v_admin, v_hash_a);
    PERFORM public.redeem_circle_invite_tx(v_member, v_hash_a);
    PERFORM public.update_circle_member_role_tx(v_circle_id, v_owner, v_admin, 'admin');

    -- Adding a second owner row must fail immediately (partial unique index).
    v_failed := FALSE;
    BEGIN
        UPDATE public.circle_members SET role = 'owner' WHERE circle_id = v_circle_id AND user_id = v_admin;
    EXCEPTION WHEN unique_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN
        RAISE EXCEPTION 'FAIL: second owner row allowed despite partial unique index';
    END IF;

    -- Blocked outsider preview must return 'invalid' (no Circle name leak).
    INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES (v_owner, v_outsider);
    v_preview := public.preview_circle_invite_tx(v_outsider, v_hash_a);
    IF (v_preview ->> 'status') <> 'invalid' OR (v_preview ? 'circle_name') THEN
        RAISE EXCEPTION 'FAIL: blocked outsider leaked invite info: %', v_preview;
    END IF;
    DELETE FROM public.user_blocks WHERE blocker_user_id = v_owner AND blocked_user_id = v_outsider;

    -- Seed storage objects for negative cross-user read checks.
    INSERT INTO storage.objects (bucket_id, name, owner_id)
    VALUES
        ('profile-avatars', v_owner::TEXT || '/avatar.png', v_owner::TEXT),
        ('profile-avatars', v_outsider::TEXT || '/outsider.png', v_outsider::TEXT),
        ('circle-images', v_circle_id::TEXT || '/cover.png', v_owner::TEXT);

    -- 5. Verify OUTSIDER isolation under authenticated role.
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_outsider, 'role', 'authenticated')::TEXT, TRUE);

    SELECT COUNT(*) INTO v_cnt FROM public.circles WHERE id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read circle'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.circle_members WHERE circle_id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read circle_members'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.circle_invites WHERE circle_id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read circle_invites'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.circle_activities WHERE circle_id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read circle_activities'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.get_circle_members_with_profiles(v_circle_id);
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read co-member profiles via RPC'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.profiles WHERE id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read owner profile directly'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'circle-images' AND name = v_circle_id::TEXT || '/cover.png';
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read circle-images object'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'profile-avatars' AND name = v_owner::TEXT || '/avatar.png';
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read owner profile avatar'; END IF;

    -- Direct client writes must ALL be denied.
    v_failed := FALSE;
    BEGIN
        INSERT INTO public.circles (name, owner_user_id) VALUES ('Hack Circle', v_outsider);
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: client direct INSERT on circles allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        INSERT INTO public.circle_members (circle_id, user_id, role) VALUES (v_circle_id, v_outsider, 'owner');
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: client direct INSERT on circle_members allowed'; END IF;

    RESET ROLE;

    -- 6. Verify MEMBER isolation & privacy guarantees (co-membership MUST NOT leak private data).
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_member, 'role', 'authenticated')::TEXT, TRUE);

    -- Member CAN read own Circle, members, safe co-member RPC, activities, circle image, co-member avatar.
    SELECT COUNT(*) INTO v_cnt FROM public.circles WHERE id = v_circle_id;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: member could not read own circle'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.get_circle_members_with_profiles(v_circle_id);
    IF v_cnt <> 3 THEN RAISE EXCEPTION 'FAIL: member expected 3 co-member profiles from RPC, got %', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'circle-images' AND name = v_circle_id::TEXT || '/cover.png';
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: member could not read circle image'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'profile-avatars' AND name = v_owner::TEXT || '/avatar.png';
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: member could not read co-member avatar'; END IF;

    -- Member CANNOT read outsider avatar!
    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'profile-avatars' AND name = v_outsider::TEXT || '/outsider.png';
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read non-co-member avatar'; END IF;

    -- Member CANNOT read circle_invites!
    SELECT COUNT(*) INTO v_cnt FROM public.circle_invites WHERE circle_id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: regular member read circle_invites'; END IF;

    -- Co-membership MUST NOT expose direct profiles rows (onboarding_completed_at etc.) or private tables!
    SELECT COUNT(*) INTO v_cnt FROM public.profiles WHERE id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read co-member profiles row directly'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.user_settings WHERE user_id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read co-member user_settings'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.devices WHERE user_id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read co-member devices'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.remote_alarm_settings WHERE user_id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read co-member remote_alarm_settings'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.notification_preferences WHERE user_id = v_owner;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: member read co-member notification_preferences'; END IF;

    -- Direct non-UUID storage folder path must safely return FALSE (never crash on ::uuid cast).
    IF public.can_read_profile_avatar('not-a-uuid/file.png') THEN
        RAISE EXCEPTION 'FAIL: can_read_profile_avatar accepted non-UUID path';
    END IF;
    IF public.can_read_circle_image('not-a-uuid/file.png') THEN
        RAISE EXCEPTION 'FAIL: can_read_circle_image accepted non-UUID path';
    END IF;

    RESET ROLE;

    -- 7. Verify ADMIN can read circle_invites metadata, but CANNOT read token_hash column.
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_admin, 'role', 'authenticated')::TEXT, TRUE);

    SELECT COUNT(*) INTO v_cnt FROM public.circle_invites WHERE circle_id = v_circle_id;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: admin could not read circle_invites metadata'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM token_hash FROM public.circle_invites WHERE circle_id = v_circle_id;
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: admin was allowed to SELECT token_hash'; END IF;

    -- Client cannot call service-only RPCs.
    v_failed := FALSE;
    BEGIN
        PERFORM public.create_circle_tx(v_admin, 'Bypass', NULL, 'idem-bypass-1');
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated role executed create_circle_tx'; END IF;

    RESET ROLE;

    -- 8. Remove member and verify former member immediately loses DB + Storage access.
    PERFORM public.remove_or_leave_circle_tx(v_circle_id, v_admin, v_member);

    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_member, 'role', 'authenticated')::TEXT, TRUE);

    SELECT COUNT(*) INTO v_cnt FROM public.circles WHERE id = v_circle_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: former member still read circle'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.get_circle_members_with_profiles(v_circle_id);
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: former member still read co-member profiles'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'circle-images' AND name = v_circle_id::TEXT || '/cover.png';
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: former member still read circle image'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM storage.objects WHERE bucket_id = 'profile-avatars' AND name = v_owner::TEXT || '/avatar.png';
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: former member still read owner avatar'; END IF;

    RESET ROLE;

    -- 9. Verify valid ownership transfer & clean Circle deletion with deferred trigger active.
    PERFORM public.transfer_circle_ownership_tx(v_circle_id, v_owner, v_admin);
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;

    SELECT COUNT(*) INTO v_cnt
    FROM public.circles c
    JOIN public.circle_members cm ON cm.circle_id = c.id AND cm.role = 'owner'
    WHERE c.id = v_circle_id AND c.owner_user_id = v_admin AND cm.user_id = v_admin;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: ownership transfer inconsistent'; END IF;

    -- Deleting an invite creator who is no longer owner MUST succeed (ON DELETE SET NULL).
    DELETE FROM public.circle_members WHERE circle_id = v_circle_id AND user_id = v_owner;
    UPDATE public.circle_invites SET created_by = v_member WHERE id = v_invite_id;
    DELETE FROM public.profiles WHERE id = v_member;
    SELECT COUNT(*) INTO v_cnt FROM public.circle_invites WHERE id = v_invite_id AND created_by IS NULL;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: deleting invite creator did not SET NULL on circle_invites.created_by'; END IF;

    -- New owner deletes Circle cleanly (deferred trigger must skip deleted parent).
    UPDATE public.circles SET image_path = v_circle_id::TEXT || '/cover.png' WHERE id = v_circle_id;
    v_deleted_img := public.delete_circle_tx(v_circle_id, v_admin);
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;

    IF v_deleted_img <> v_circle_id::TEXT || '/cover.png' THEN
        RAISE EXCEPTION 'FAIL: delete_circle_tx did not return image_path, got %', v_deleted_img;
    END IF;

    -- Verify owner can create a 2nd Circle and sole-owner leave raises SOLE_OWNER_MUST_DELETE.
    v_circle2_id := ((public.create_circle_tx(v_outsider, 'Solo Circle', NULL, 'idem-solo-0001')) ->> 'id')::UUID;
    v_failed := FALSE;
    BEGIN
        PERFORM public.remove_or_leave_circle_tx(v_circle2_id, v_outsider, v_outsider);
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM = 'SOLE_OWNER_MUST_DELETE' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: sole owner leave did not raise SOLE_OWNER_MUST_DELETE'; END IF;

    RAISE NOTICE 'PASS: All Stage 4 RLS, column-grant, deferred single-owner invariant, storage, and privacy negative tests passed!';
END $$;

ROLLBACK;

-- ============================================================================
-- UPLIFT STAGE 3: RLS, COLUMN-GRANT, TRIGGER & PRIVILEGE NEGATIVE TEST SUITE
-- Runs inside a transaction and rolls back cleanly at the end.
-- Execute with:
--   Get-Content supabase/tests/stage3_rls_negative_test.sql -Raw |
--     docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -v ON_ERROR_STOP=1
-- ============================================================================

BEGIN;

DO $$
DECLARE
    v_user_a UUID := '11111111-1111-4111-8111-111111111111';
    v_user_b UUID := '22222222-2222-4222-8222-222222222222';
    v_cnt INTEGER;
    v_device_a UUID;
    v_failed BOOLEAN;
    v_daily_limit INTEGER;
    v_min_interval INTEGER;
    v_max_days INTEGER;
    v_onboarding TIMESTAMPTZ;
    v_allowed BOOLEAN;
    v_hits INTEGER;
    v_rec public.devices;
    v_tbl TEXT;
BEGIN
    -- 1. Create two auth users and verify handle_new_user() trigger seeding.
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at)
    VALUES
        (v_user_a, '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 'rls_a@example.test', '{"display_name":"Alice Tester"}'::jsonb, NOW(), NOW()),
        (v_user_b, '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 'rls_b@example.test', '{"display_name":"Bob Tester"}'::jsonb, NOW(), NOW());

    SELECT COUNT(*) INTO v_cnt FROM public.profiles WHERE id IN (v_user_a, v_user_b);
    IF v_cnt <> 2 THEN RAISE EXCEPTION 'FAIL: expected 2 seeded profiles, got %', v_cnt; END IF;

    SELECT onboarding_completed_at INTO v_onboarding FROM public.profiles WHERE id = v_user_a;
    IF v_onboarding IS NOT NULL THEN RAISE EXCEPTION 'FAIL: onboarding_completed_at must start NULL'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.user_settings WHERE user_id IN (v_user_a, v_user_b);
    IF v_cnt <> 2 THEN RAISE EXCEPTION 'FAIL: expected 2 seeded user_settings, got %', v_cnt; END IF;

    SELECT daily_limit, minimum_interval_minutes, max_days_ahead
    INTO v_daily_limit, v_min_interval, v_max_days
    FROM public.remote_alarm_settings WHERE user_id = v_user_a;
    IF v_daily_limit <> 3 OR v_min_interval <> 30 OR v_max_days <> 7 THEN
        RAISE EXCEPTION 'FAIL: unexpected remote_alarm_settings defaults: %, %, %', v_daily_limit, v_min_interval, v_max_days;
    END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.notification_preferences WHERE user_id = v_user_a;
    IF v_cnt <> 8 THEN RAISE EXCEPTION 'FAIL: expected 8 notification_preferences for User A, got %', v_cnt; END IF;

    -- 2. Verify case-insensitive username uniqueness.
    UPDATE public.profiles SET username = 'AliceTest' WHERE id = v_user_a;
    v_failed := FALSE;
    BEGIN
        UPDATE public.profiles SET username = 'alicetest' WHERE id = v_user_b;
    EXCEPTION WHEN unique_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: duplicate case-insensitive username allowed'; END IF;

    -- 3. Verify self-block and self-mute CHECK constraints.
    v_failed := FALSE;
    BEGIN
        INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES (v_user_a, v_user_a);
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: self-block allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        INSERT INTO public.user_mutes (muter_user_id, muted_user_id) VALUES (v_user_a, v_user_a);
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: self-mute allowed'; END IF;

    -- 4. Seed service-owned fixtures for User B.
    SELECT * INTO v_rec FROM public.upsert_device_registration(
        v_user_b, 'android', 'mock_fcm_bob_001', 'Bob Phone', '0.1.0', '16', TRUE, TRUE, TRUE
    );
    INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES (v_user_b, v_user_a);
    INSERT INTO public.user_mutes (muter_user_id, muted_user_id) VALUES (v_user_b, v_user_a);
    SELECT * INTO v_rec FROM public.upsert_device_registration(
        v_user_a, 'android', 'mock_fcm_alice_001', 'Alice Phone', '0.1.0', '16', TRUE, TRUE, FALSE
    );
    v_device_a := v_rec.id;

    INSERT INTO storage.objects (bucket_id, name, owner, metadata)
    VALUES
        ('profile-avatars', v_user_a::TEXT || '/a.png', v_user_a, '{"mimetype":"image/png"}'::jsonb),
        ('profile-avatars', v_user_b::TEXT || '/b.png', v_user_b, '{"mimetype":"image/png"}'::jsonb);

    -- Verify private bucket config.
    SELECT COUNT(*) INTO v_cnt
    FROM storage.buckets
    WHERE id = 'profile-avatars'
      AND public = FALSE
      AND file_size_limit = 5242880
      AND allowed_mime_types = ARRAY['image/jpeg', 'image/png', 'image/webp'];
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: profile-avatars bucket security config mismatch'; END IF;

    -- 5. Verify ANON is denied SELECT on all 10 Stage 3 tables.
    PERFORM set_config('role', 'anon', TRUE);
    FOREACH v_tbl IN ARRAY ARRAY[
        'profiles', 'user_settings', 'notification_preferences', 'devices',
        'user_blocks', 'user_mutes', 'remote_alarm_settings',
        'idempotency_keys', 'security_audit_events', 'rate_limit_buckets'
    ]
    LOOP
        v_failed := FALSE;
        BEGIN
            EXECUTE format('SELECT COUNT(*) FROM public.%I', v_tbl) INTO v_cnt;
        EXCEPTION WHEN insufficient_privilege THEN
            v_failed := TRUE;
        END;
        IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: anon could SELECT public.%', v_tbl; END IF;
    END LOOP;

    -- 6. Verify anon cannot invoke service-only RPCs.
    v_failed := FALSE;
    BEGIN
        PERFORM public.check_and_increment_rate_limit('anon_test', 60, 5);
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: anon invoked check_and_increment_rate_limit'; END IF;

    -- 7. Switch to authenticated User A.
    PERFORM set_config('role', 'authenticated', TRUE);
    PERFORM set_config('request.jwt.claim.sub', v_user_a::TEXT, TRUE);
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_user_a, 'role', 'authenticated')::TEXT, TRUE);

    -- Own profile readable, User B invisible.
    SELECT COUNT(*) INTO v_cnt FROM public.profiles;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A saw % profiles (expected 1)', v_cnt; END IF;

    -- Own settings/prefs/devices/alarm settings readable; User B invisible.
    SELECT COUNT(*) INTO v_cnt FROM public.user_settings;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A saw % user_settings', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.notification_preferences;
    IF v_cnt <> 8 THEN RAISE EXCEPTION 'FAIL: User A saw % notification_preferences', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.devices;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A saw % devices (expected 1)', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.remote_alarm_settings;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A saw % remote_alarm_settings', v_cnt; END IF;

    -- Blocked user MUST NOT see User B's block/mute records targeting User A.
    SELECT COUNT(*) INTO v_cnt FROM public.user_blocks;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: User A saw % blocks created by User B', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.user_mutes;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: User A saw % mutes created by User B', v_cnt; END IF;

    -- User A can update allowed profile columns on own row.
    UPDATE public.profiles
    SET display_name = 'Alice Updated', bio = 'Ready for 6am', onboarding_completed_at = NOW()
    WHERE id = v_user_a;

    -- User A MUST NOT be able to update User B's profile (0 rows affected).
    UPDATE public.profiles SET display_name = 'Hacked' WHERE id = v_user_b;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: User A updated User B profile'; END IF;

    -- User A MUST NOT be able to update profiles.avatar_path directly (column privilege).
    v_failed := FALSE;
    BEGIN
        UPDATE public.profiles SET avatar_path = 'hacked/evil.png' WHERE id = v_user_a;
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: User A directly updated profiles.avatar_path'; END IF;

    -- User A MUST NOT directly write devices or remote_alarm_settings.
    v_failed := FALSE;
    BEGIN
        INSERT INTO public.devices (user_id, platform, fcm_token)
        VALUES (v_user_a, 'android', 'spoofed_direct_token');
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: User A directly inserted into devices'; END IF;

    v_failed := FALSE;
    BEGIN
        UPDATE public.devices SET exact_alarm_available = TRUE WHERE id = v_device_a;
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: User A directly updated devices'; END IF;

    v_failed := FALSE;
    BEGIN
        UPDATE public.remote_alarm_settings SET daily_limit = 999 WHERE user_id = v_user_a;
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: User A directly updated remote_alarm_settings'; END IF;

    -- User A MUST NOT access internal tables.
    FOREACH v_tbl IN ARRAY ARRAY['idempotency_keys', 'security_audit_events', 'rate_limit_buckets']
    LOOP
        v_failed := FALSE;
        BEGIN
            EXECUTE format('SELECT COUNT(*) FROM public.%I', v_tbl) INTO v_cnt;
        EXCEPTION WHEN insufficient_privilege THEN
            v_failed := TRUE;
        END;
        IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated SELECT allowed on public.%', v_tbl; END IF;
    END LOOP;

    -- User A MUST NOT execute service-only RPCs.
    v_failed := FALSE;
    BEGIN
        SELECT allowed, current_hits INTO v_allowed, v_hits
        FROM public.check_and_increment_rate_limit('auth_test', 60, 5);
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated called check_and_increment_rate_limit'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.upsert_device_registration(v_user_a, 'android', 'rpc_spoof');
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated called upsert_device_registration'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.revoke_device_registration(v_user_b, NULL, 'mock_fcm_bob_001');
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated called revoke_device_registration'; END IF;

    -- Storage RLS: User A can SELECT only own avatar object, cannot INSERT directly.
    SELECT COUNT(*) INTO v_cnt
    FROM storage.objects
    WHERE bucket_id = 'profile-avatars';
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A saw % profile-avatars objects (expected 1)', v_cnt; END IF;

    v_failed := FALSE;
    BEGIN
        INSERT INTO storage.objects (bucket_id, name, owner)
        VALUES ('profile-avatars', v_user_a::TEXT || '/spoof.png', v_user_a);
    EXCEPTION WHEN insufficient_privilege THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: User A directly inserted into storage.objects'; END IF;

    -- Reset back to postgres to verify token rebinding audit record + rate limiter.
    PERFORM set_config('role', 'postgres', TRUE);

    -- Rebind Bob's token to Alice via transactional RPC.
    SELECT * INTO v_rec FROM public.upsert_device_registration(
        v_user_a, 'android', 'mock_fcm_bob_001', 'Shared Phone', '0.1.0', '16', TRUE, TRUE, TRUE
    );
    IF v_rec.user_id <> v_user_a OR v_rec.is_primary_alarm_device IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL: token rebind did not transfer ownership to User A as primary';
    END IF;

    SELECT COUNT(*) INTO v_cnt
    FROM public.devices
    WHERE user_id = v_user_a AND is_primary_alarm_device = TRUE AND revoked_at IS NULL;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: User A active primary device count = % (expected 1)', v_cnt; END IF;

    SELECT COUNT(*) INTO v_cnt
    FROM public.security_audit_events
    WHERE action = 'device_token_rebound' AND actor_user_id = v_user_a AND target_user_id = v_user_b;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: expected device_token_rebound audit event'; END IF;

    -- Rate limit RPC basic verification.
    SELECT allowed, current_hits INTO v_allowed, v_hits
    FROM public.check_and_increment_rate_limit('sql_test_key', 60, 2);
    IF NOT v_allowed OR v_hits <> 1 THEN RAISE EXCEPTION 'FAIL: rate limit call 1 unexpected'; END IF;
    SELECT allowed, current_hits INTO v_allowed, v_hits
    FROM public.check_and_increment_rate_limit('sql_test_key', 60, 2);
    IF NOT v_allowed OR v_hits <> 2 THEN RAISE EXCEPTION 'FAIL: rate limit call 2 unexpected'; END IF;
    SELECT allowed, current_hits INTO v_allowed, v_hits
    FROM public.check_and_increment_rate_limit('sql_test_key', 60, 2);
    IF v_allowed OR v_hits <> 3 THEN RAISE EXCEPTION 'FAIL: rate limit call 3 should be blocked'; END IF;

    RAISE NOTICE 'PASS: All Stage 3 RLS, column-grant, trigger, RPC, and storage negative tests passed!';
END $$;

ROLLBACK;

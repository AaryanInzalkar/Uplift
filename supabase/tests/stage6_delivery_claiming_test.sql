-- ============================================================================
-- UPLIFT STAGE 6 — SUBPHASE 2.A0: DELIVERY CLAIMING, LEASE RECOVERY,
-- DEDUPLICATION, HONEST MOCK MODE & PRIVILEGE TEST SUITE
--
-- Runs inside a single transaction and rolls back cleanly (zero data left behind).
-- Execute with:
--   Get-Content supabase/tests/stage6_delivery_claiming_test.sql -Raw |
--     docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -v ON_ERROR_STOP=1
-- ============================================================================

BEGIN;

DO $$
DECLARE
    v_sender    UUID := '71111111-1111-4111-8111-111111111101';
    v_recip     UUID := '72222222-2222-4222-8222-222222222201';
    v_dev1_id   UUID;
    v_dev2_id   UUID;
    v_circle_id UUID;
    v_res       JSONB;
    v_alarm1_id UUID;
    v_alarm2_id UUID;
    v_deliv_id  UUID;
    v_pre_deliv UUID;
    v_pre_key   TEXT;
    v_pre2_deliv UUID;
    v_pre2_key   TEXT;
    v_tok1      UUID;
    v_tok2      UUID;
    v_tok3      UUID;
    v_legacy_id UUID;
    v_cnt       INTEGER;
    v_failed    BOOLEAN;
    v_fn        RECORD;
BEGIN
    -- 0. Seed users, devices, Circle, permission.
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at)
    VALUES
        (v_sender, '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6dc_s@example.test', '{"display_name":"DC Sender"}'::jsonb, NOW(), NOW()),
        (v_recip,  '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6dc_r@example.test', '{"display_name":"DC Recip"}'::jsonb,  NOW(), NOW());

    UPDATE public.profiles SET username = 's6dc_sender', onboarding_completed_at = NOW() WHERE id = v_sender;
    UPDATE public.profiles SET username = 's6dc_recip', onboarding_completed_at = NOW() WHERE id = v_recip;
    UPDATE public.user_settings SET timezone_id = 'UTC' WHERE user_id = v_recip;

    v_dev1_id := (public.upsert_device_registration(v_recip, 'android', 's6dc_tok1', 'Pixel 1', '1.0', '16', TRUE, TRUE, TRUE)).id;
    v_dev2_id := (public.upsert_device_registration(v_recip, 'android', 's6dc_tok2', 'Pixel 2', '1.0', '16', FALSE, TRUE, TRUE)).id;

    v_circle_id := (public.create_circle_tx(v_sender, 'DC Circle', 'Test', 's6dc-circle-idem-1') ->> 'id')::UUID;
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES (v_circle_id, v_recip, 'member');
    PERFORM public.upsert_alarm_permission_tx(v_recip, v_sender, TRUE, 3, NULL, 7);

    -- Create 2 alarms via request_remote_alarm_tx (also verifies pre-queued dedup_key).
    v_res := public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '2 hours', 'UTC', 'A1', v_circle_id, NULL, 's6dc-idem-a1', 'h-a1');
    v_alarm1_id := (v_res ->> 'alarm_id')::UUID;
    v_pre_deliv := (v_res ->> '_delivery_id')::UUID;
    v_pre_key   := v_res ->> '_delivery_dedup_key';

    IF v_pre_key IS NULL OR v_pre_key <> ('schedule_request:' || v_alarm1_id::TEXT || ':' || v_dev1_id::TEXT || ':v1') THEN
        RAISE EXCEPTION 'FAIL: request_remote_alarm_tx returned unexpected _delivery_dedup_key: %', v_pre_key;
    END IF;

    v_res := public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '4 hours', 'UTC', 'A2', v_circle_id, NULL, 's6dc-idem-a2', 'h-a2');
    v_alarm2_id := (v_res ->> 'alarm_id')::UUID;
    v_pre2_deliv := (v_res ->> '_delivery_id')::UUID;
    v_pre2_key   := v_res ->> '_delivery_dedup_key';

    -- 1. In-place first claim of request_remote_alarm_tx pre-queued row (no duplicate row!).
    v_res := public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    IF NOT (v_res ->> 'claimed')::BOOLEAN
       OR (v_res ->> 'reclaimed')::BOOLEAN
       OR (v_res ->> 'delivery_id')::UUID <> v_pre_deliv
       OR (v_res ->> 'attempt_count')::INTEGER <> 1
       OR (v_res ->> 'delivery_mode') <> 'live' THEN
        RAISE EXCEPTION 'FAIL: in-place pre-queued claim unexpected: %', v_res;
    END IF;
    v_tok1 := (v_res ->> 'claim_token')::UUID;

    SELECT COUNT(*) INTO v_cnt FROM public.alarm_deliveries WHERE dedup_key = v_pre_key;
    IF v_cnt <> 1 THEN
        RAISE EXCEPTION 'FAIL: duplicate row created for pre-queued dedup_key (count=%)', v_cnt;
    END IF;

    -- 2. Active lease duplicate claim returns already_in_progress.
    v_res := public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    IF (v_res ->> 'claimed')::BOOLEAN OR (v_res ->> 'outcome') <> 'already_in_progress' THEN
        RAISE EXCEPTION 'FAIL: active duplicate claim should return already_in_progress, got %', v_res;
    END IF;

    -- 3. Reclaim after lease expiry retains SAME delivery_id, dedup_key & delivery_mode ('live'),
    --    rejects opposite-mode ('mock') reclaim, rotates token, increments attempt_count.
    UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '1 second' WHERE id = v_pre_deliv;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'mock', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: claimed live delivery was reclaimed as mock'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.alarm_deliveries
        WHERE id = v_pre_deliv AND delivery_mode = 'live' AND attempt_count = 1 AND claim_token = v_tok1
    ) THEN
        RAISE EXCEPTION 'FAIL: rejected mock reclaim mutated live delivery row';
    END IF;

    v_res := public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    v_tok2 := (v_res ->> 'claim_token')::UUID;
    IF NOT (v_res ->> 'claimed')::BOOLEAN
       OR NOT (v_res ->> 'reclaimed')::BOOLEAN
       OR (v_res ->> 'delivery_id')::UUID <> v_pre_deliv
       OR (v_res ->> 'dedup_key') <> v_pre_key
       OR (v_res ->> 'delivery_mode') <> 'live'
       OR (v_res ->> 'attempt_count')::INTEGER <> 2
       OR v_tok2 = v_tok1 THEN
        RAISE EXCEPTION 'FAIL: reclaim after lease expiry unexpected: %', v_res;
    END IF;

    -- 4. Stale claim-token finalization is rejected without modifying row.
    v_res := public.finalize_alarm_delivery_tx(v_pre_deliv, v_tok1, 'sent', 'projects/p/messages/stale', NULL);
    IF (v_res ->> 'finalized')::BOOLEAN OR (v_res ->> 'outcome') <> 'stale_claim_token' THEN
        RAISE EXCEPTION 'FAIL: stale claim token was accepted: %', v_res;
    END IF;
    IF (SELECT status FROM public.alarm_deliveries WHERE id = v_pre_deliv) <> 'queued' THEN
        RAISE EXCEPTION 'FAIL: stale claim token mutated delivery status';
    END IF;

    -- 5. Valid live finalization succeeds.
    v_res := public.finalize_alarm_delivery_tx(v_pre_deliv, v_tok2, 'sent', 'projects/p/messages/live-1', NULL);
    IF NOT (v_res ->> 'finalized')::BOOLEAN
       OR (v_res ->> 'status') <> 'sent'
       OR (v_res ->> 'fcm_message_id') <> 'projects/p/messages/live-1' THEN
        RAISE EXCEPTION 'FAIL: valid live finalization failed: %', v_res;
    END IF;

    -- 6. Failed attempt cannot overwrite sent terminal result; terminal row cannot be reclaimed.
    v_res := public.finalize_alarm_delivery_tx(v_pre_deliv, v_tok2, 'failed', NULL, 'network_timeout');
    IF (v_res ->> 'finalized')::BOOLEAN OR (v_res ->> 'outcome') <> 'already_terminal' THEN
        RAISE EXCEPTION 'FAIL: failed finalization overwrote sent delivery: %', v_res;
    END IF;
    IF (SELECT status FROM public.alarm_deliveries WHERE id = v_pre_deliv) <> 'sent' THEN
        RAISE EXCEPTION 'FAIL: sent status was modified after terminal state';
    END IF;

    v_res := public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    IF (v_res ->> 'claimed')::BOOLEAN OR (v_res ->> 'outcome') <> 'terminal' THEN
        RAISE EXCEPTION 'FAIL: terminal delivery was reclaimed: %', v_res;
    END IF;

    -- 7. New mock delivery claim + honest mock_sent finalization + mock 'sent' rejection.
    v_res := public.claim_alarm_delivery_tx(
        v_alarm1_id, v_dev1_id, 'cancel_request', 'cancel_request:' || v_alarm1_id || ':' || v_dev1_id || ':v2', 'mock', 30, 3
    );
    v_deliv_id := (v_res ->> 'delivery_id')::UUID;
    v_tok1 := (v_res ->> 'claim_token')::UUID;
    IF NOT (v_res ->> 'claimed')::BOOLEAN OR (v_res ->> 'delivery_mode') <> 'mock' THEN
        RAISE EXCEPTION 'FAIL: new mock claim unexpected: %', v_res;
    END IF;

    -- 8. Mock delivery CANNOT be finalized as 'sent'.
    v_failed := FALSE;
    BEGIN
        PERFORM public.finalize_alarm_delivery_tx(v_deliv_id, v_tok1, 'sent', 'projects/p/messages/fake-live', NULL);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'MOCK_DELIVERY_CANNOT_BE_MARKED_SENT' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: mock delivery finalized as sent'; END IF;

    -- Also verify direct table CHECK rejects mock+sent and live+mock_sent.
    v_failed := FALSE;
    BEGIN
        UPDATE public.alarm_deliveries SET status = 'sent' WHERE id = v_deliv_id;
    EXCEPTION WHEN check_violation THEN
        v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: CHECK constraint allowed mock+sent'; END IF;

    v_res := public.finalize_alarm_delivery_tx(v_deliv_id, v_tok1, 'mock_sent', 'mock:msg_001', NULL);
    IF NOT (v_res ->> 'finalized')::BOOLEAN OR (v_res ->> 'status') <> 'mock_sent' THEN
        RAISE EXCEPTION 'FAIL: mock_sent finalization failed: %', v_res;
    END IF;

    -- Live delivery CANNOT be finalized as 'mock_sent'.
    v_res := public.claim_alarm_delivery_tx(
        v_alarm1_id, v_dev1_id, 'status_update', 'status_update:' || v_alarm1_id || ':' || v_dev1_id || ':v3', 'live', 30, 3
    );
    v_deliv_id := (v_res ->> 'delivery_id')::UUID;
    v_tok1 := (v_res ->> 'claim_token')::UUID;
    v_failed := FALSE;
    BEGIN
        PERFORM public.finalize_alarm_delivery_tx(v_deliv_id, v_tok1, 'mock_sent', 'mock:bad_live', NULL);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'LIVE_DELIVERY_CANNOT_BE_MARKED_MOCK_SENT' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: live delivery finalized as mock_sent'; END IF;

    -- Also verify 'status_update' delivery type works cleanly.
    v_res := public.finalize_alarm_delivery_tx(v_deliv_id, v_tok1, 'sent', 'projects/p/messages/status-v3', NULL);
    IF NOT (v_res ->> 'finalized')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: status_update live finalize failed: %', v_res;
    END IF;

    -- 9. Deduplication-key mismatch rejections (alarm_id, device_id, delivery_type, delivery_mode).
    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm2_id, v_dev1_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: alarm_id dedup mismatch allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev2_id, 'schedule_request', v_pre_key, 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: device_id dedup mismatch allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'cancel_request', v_pre_key, 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: delivery_type dedup mismatch allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', v_pre_key, 'mock', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: delivery_mode dedup mismatch allowed'; END IF;

    -- 10. Maximum-attempt exhaustion transitions atomically to failed/lease_exhausted.
    v_res := public.claim_alarm_delivery_tx(
        v_alarm2_id, v_dev1_id, 'migration_release', 'migration_release:' || v_alarm2_id || ':' || v_dev1_id || ':v1', 'live', 30, 2
    );
    v_deliv_id := (v_res ->> 'delivery_id')::UUID;
    v_tok1 := (v_res ->> 'claim_token')::UUID;

    UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '1 second' WHERE id = v_deliv_id;
    v_res := public.claim_alarm_delivery_tx(
        v_alarm2_id, v_dev1_id, 'migration_release', 'migration_release:' || v_alarm2_id || ':' || v_dev1_id || ':v1', 'live', 30, 2
    );
    v_tok2 := (v_res ->> 'claim_token')::UUID;
    IF (v_res ->> 'attempt_count')::INTEGER <> 2 OR NOT (v_res ->> 'reclaimed')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: expected 2nd attempt reclaim, got %', v_res;
    END IF;

    UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '1 second' WHERE id = v_deliv_id;
    v_res := public.claim_alarm_delivery_tx(
        v_alarm2_id, v_dev1_id, 'migration_release', 'migration_release:' || v_alarm2_id || ':' || v_dev1_id || ':v1', 'live', 30, 2
    );
    IF (v_res ->> 'claimed')::BOOLEAN
       OR (v_res ->> 'outcome') <> 'exhausted'
       OR (v_res ->> 'status') <> 'failed'
       OR (v_res ->> 'failure_code') <> 'lease_exhausted' THEN
        RAISE EXCEPTION 'FAIL: expected atomic exhausted outcome, got %', v_res;
    END IF;

    -- 11. Exhausted delivery cannot be finalized by stale token or reclaimed.
    v_res := public.finalize_alarm_delivery_tx(v_deliv_id, v_tok2, 'sent', 'projects/p/messages/too-late', NULL);
    IF (v_res ->> 'finalized')::BOOLEAN OR (v_res ->> 'outcome') <> 'already_terminal' THEN
        RAISE EXCEPTION 'FAIL: exhausted delivery finalized: %', v_res;
    END IF;

    -- 12. Legacy Phase 1 delivery row (NULL dedup_key, NULL claim_token/lease) remains valid.
    INSERT INTO public.alarm_deliveries (alarm_id, device_id, delivery_type, status)
    VALUES (v_alarm2_id, v_dev1_id, 'schedule_request', 'queued')
    RETURNING id INTO v_legacy_id;
    IF NOT EXISTS (
        SELECT 1 FROM public.alarm_deliveries
        WHERE id = v_legacy_id AND dedup_key IS NULL AND delivery_mode = 'live' AND claim_token IS NULL
    ) THEN
        RAISE EXCEPTION 'FAIL: legacy Phase 1 delivery row shape invalid';
    END IF;

    -- 13. Unauthorized roles (PUBLIC, anon, authenticated) CANNOT execute either new RPC or request_remote_alarm_tx.
    FOR v_fn IN
        SELECT p.oid, p.proname
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.proname IN ('claim_alarm_delivery_tx', 'finalize_alarm_delivery_tx', 'request_remote_alarm_tx')
    LOOP
        IF has_function_privilege('public', v_fn.oid, 'EXECUTE')
           OR has_function_privilege('anon', v_fn.oid, 'EXECUTE')
           OR has_function_privilege('authenticated', v_fn.oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'FAIL: unauthorized role has EXECUTE on %', v_fn.proname;
        END IF;
        IF NOT has_function_privilege('service_role', v_fn.oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'FAIL: service_role missing EXECUTE on %', v_fn.proname;
        END IF;
    END LOOP;

    -- 14. Invalid arguments & invalid status transitions are rejected.
    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'bogus_type', 'valid_dedup_key_123', 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_DELIVERY_TYPE' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: invalid delivery_type accepted'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', 'short', 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_DEDUP_KEY' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: short dedup_key accepted'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', 'valid_dedup_key_456', 'invalid', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_DELIVERY_MODE' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: invalid delivery_mode accepted'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm1_id, v_dev1_id, 'schedule_request', 'valid_dedup_key_789', 'live', 1, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_LEASE_SECONDS' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: invalid lease_seconds accepted'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.finalize_alarm_delivery_tx(v_legacy_id, gen_random_uuid(), 'received', NULL, NULL);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_DELIVERY_STATUS' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: invalid finalize status accepted'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.finalize_alarm_delivery_tx(v_legacy_id, gen_random_uuid(), 'sent', 'mock:disguised', NULL);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_FINALIZE_ARGUMENTS' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: mock message ID accepted for sent status'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM public.finalize_alarm_delivery_tx(v_legacy_id, gen_random_uuid(), 'failed', NULL, 'INVALID CODE!!');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'INVALID_FINALIZE_ARGUMENTS' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: invalid failure_code format accepted'; END IF;

    -- 15. Pre-queued row (default delivery_mode='live', attempt_count=0, claim_token IS NULL)
    --     adopted as 'mock', rejects 'live' reclaim, preserves 'mock' across expiry, finalizes as 'mock_sent'.
    IF NOT EXISTS (
        SELECT 1 FROM public.alarm_deliveries
        WHERE id = v_pre2_deliv
          AND dedup_key = v_pre2_key
          AND delivery_mode = 'live'
          AND attempt_count = 0
          AND claim_token IS NULL
    ) THEN
        RAISE EXCEPTION 'FAIL: expected untouched pre-queued row with default live mode before mock claim';
    END IF;

    v_res := public.claim_alarm_delivery_tx(v_alarm2_id, v_dev1_id, 'schedule_request', v_pre2_key, 'mock', 30, 3);
    v_tok1 := (v_res ->> 'claim_token')::UUID;
    IF NOT (v_res ->> 'claimed')::BOOLEAN
       OR (v_res ->> 'reclaimed')::BOOLEAN
       OR (v_res ->> 'delivery_id')::UUID <> v_pre2_deliv
       OR (v_res ->> 'dedup_key') <> v_pre2_key
       OR (v_res ->> 'delivery_mode') <> 'mock'
       OR (v_res ->> 'attempt_count')::INTEGER <> 1 THEN
        RAISE EXCEPTION 'FAIL: pre-queued row mock mode adoption failed: %', v_res;
    END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.alarm_deliveries WHERE dedup_key = v_pre2_key;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: duplicate row created during mock claim of pre-queued row'; END IF;

    -- Expire mock lease: 'live' reclaim MUST be rejected without mutating row.
    UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '1 second' WHERE id = v_pre2_deliv;
    v_failed := FALSE;
    BEGIN
        PERFORM public.claim_alarm_delivery_tx(v_alarm2_id, v_dev1_id, 'schedule_request', v_pre2_key, 'live', 30, 3);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DELIVERY_DEDUP_MISMATCH' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: claimed mock delivery was reclaimed as live'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.alarm_deliveries
        WHERE id = v_pre2_deliv AND delivery_mode = 'mock' AND attempt_count = 1 AND claim_token = v_tok1
    ) THEN
        RAISE EXCEPTION 'FAIL: rejected live reclaim mutated mock delivery row';
    END IF;

    -- Reclaim with 'mock' preserves mode='mock', delivery_id, dedup_key, rotates token, increments attempt_count.
    v_res := public.claim_alarm_delivery_tx(v_alarm2_id, v_dev1_id, 'schedule_request', v_pre2_key, 'mock', 30, 3);
    v_tok2 := (v_res ->> 'claim_token')::UUID;
    IF NOT (v_res ->> 'claimed')::BOOLEAN
       OR NOT (v_res ->> 'reclaimed')::BOOLEAN
       OR (v_res ->> 'delivery_id')::UUID <> v_pre2_deliv
       OR (v_res ->> 'dedup_key') <> v_pre2_key
       OR (v_res ->> 'delivery_mode') <> 'mock'
       OR (v_res ->> 'attempt_count')::INTEGER <> 2
       OR v_tok2 = v_tok1 THEN
        RAISE EXCEPTION 'FAIL: mock reclaim after expiry unexpected: %', v_res;
    END IF;

    v_res := public.finalize_alarm_delivery_tx(v_pre2_deliv, v_tok2, 'mock_sent', 'mock:prequeued_002', NULL);
    IF NOT (v_res ->> 'finalized')::BOOLEAN
       OR (v_res ->> 'status') <> 'mock_sent'
       OR (v_res ->> 'delivery_mode') <> 'mock' THEN
        RAISE EXCEPTION 'FAIL: pre-queued mock_sent finalization failed: %', v_res;
    END IF;

    RAISE NOTICE 'ALL 15 STAGE 6 SUBPHASE 2.A0 DELIVERY-CLAIMING TESTS PASSED (INCL. PRE-QUEUED MOCK/LIVE MODE ADOPTION & IMMUTABILITY)';
END;
$$;

ROLLBACK;

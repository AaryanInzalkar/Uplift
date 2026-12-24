-- ============================================================================
-- UPLIFT STAGE 6 — PHASE 1: REMOTE ALARMS, SLEEP SHIELD, RLS, COLUMN GRANTS,
-- ATOMIC TRIGGERS, STRICT BOUNDARIES, PRIVACY TIMELINE, MIGRATION &
-- BOUNDED OFFLINE RECONCILIATION NEGATIVE TEST SUITE
--
-- Runs inside a single transaction and rolls back cleanly (zero data left behind).
-- Execute with:
--   Get-Content supabase/tests/stage6_rls_negative_test.sql -Raw |
--     docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -v ON_ERROR_STOP=1
-- ============================================================================

BEGIN;

DO $$
DECLARE
    v_sender   UUID := '11111111-1111-4111-8111-111111111111';
    v_recip    UUID := '22222222-2222-4222-8222-222222222222';
    v_member   UUID := '33333333-3333-4333-8333-333333333333';
    v_outsider UUID := '44444444-4444-4444-8444-444444444444';

    v_dev1_id  UUID;
    v_dev2_id  UUID;
    v_circle1_id UUID;
    v_circle2_id UUID;
    v_qw_id    UUID;
    v_res      JSONB;
    v_alarm_id UUID;
    v_alarm2_id UUID;
    v_alarm3_id UUID;
    v_alarm4_id UUID;
    v_alarm5_id UUID;
    v_alarm6_id UUID;
    v_v1       BIGINT;
    v_v2       BIGINT;
    v_cnt      INTEGER;
    v_failed   BOOLEAN;
    v_tbl      TEXT;
    v_fn       RECORD;
    v_row      RECORD;
    v_sched    TIMESTAMPTZ;
    v_t        TIMESTAMPTZ;
    v_rec_tz   TEXT := 'Asia/Kolkata';
BEGIN
    -- 1. Seed 4 test users via auth.users (triggers handle_new_user()).
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at)
    VALUES
        (v_sender,   '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6_sender@example.test',   '{"display_name":"Sender A"}'::jsonb,   NOW(), NOW()),
        (v_recip,    '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6_recip@example.test',    '{"display_name":"Recipient B"}'::jsonb, NOW(), NOW()),
        (v_member,   '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6_member@example.test',   '{"display_name":"Member C"}'::jsonb,   NOW(), NOW()),
        (v_outsider, '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6_outsider@example.test', '{"display_name":"Outsider D"}'::jsonb, NOW(), NOW());

    UPDATE public.profiles SET username = 's6_sender', onboarding_completed_at = NOW() WHERE id = v_sender;
    UPDATE public.profiles SET username = 's6_recip', onboarding_completed_at = NOW() WHERE id = v_recip;
    UPDATE public.profiles SET username = 's6_member', onboarding_completed_at = NOW() WHERE id = v_member;
    UPDATE public.profiles SET username = 's6_outsider', onboarding_completed_at = NOW() WHERE id = v_outsider;
    UPDATE public.user_settings SET timezone_id = v_rec_tz WHERE user_id = v_recip;

    -- Register primary device (dev1) and secondary device (dev2) for recipient.
    v_dev1_id := (public.upsert_device_registration(v_recip, 'android', 's6_tok_dev1', 'Pixel A', '1.0', '16', TRUE, TRUE, TRUE)).id;
    v_dev2_id := (public.upsert_device_registration(v_recip, 'android', 's6_tok_dev2', 'Pixel B', '1.0', '16', FALSE, TRUE, TRUE)).id;

    -- Create 2 Circles.
    v_circle1_id := (public.create_circle_tx(v_sender, 'Morning Crew', 'Wake up together', 's6-circle-idem-0001') ->> 'id')::UUID;
    v_circle2_id := (public.create_circle_tx(v_sender, 'Study Crew', 'Study together', 's6-circle-idem-0002') ->> 'id')::UUID;

    INSERT INTO public.circle_members (circle_id, user_id, role, share_wakeup_status)
    VALUES
        (v_circle1_id, v_recip, 'member', TRUE),
        (v_circle1_id, v_member, 'member', FALSE),
        (v_circle2_id, v_recip, 'member', FALSE);

    -- 2. Verify RLS enabled on ALL 6 new Stage 6 tables + public.alarms excluded from supabase_realtime with REPLICA IDENTITY DEFAULT.
    FOREACH v_tbl IN ARRAY ARRAY[
        'alarm_quiet_windows', 'alarm_permissions', 'alarms',
        'alarm_deliveries', 'alarm_followups', 'alarm_events'
    ] LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relname = v_tbl AND c.relrowsecurity = TRUE
        ) THEN
            RAISE EXCEPTION 'FAIL: RLS not enabled on public.%', v_tbl;
        END IF;
    END LOOP;

    -- Migration 005 hardening: public.alarms MUST be excluded from supabase_realtime
    -- and MUST use REPLICA IDENTITY DEFAULT ('d').
    IF EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'supabase_realtime' AND schemaname = 'public' AND tablename = 'alarms'
    ) THEN
        RAISE EXCEPTION 'FAIL: public.alarms must not be in supabase_realtime publication';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = 'alarms' AND c.relreplident = 'd'
    ) THEN
        RAISE EXCEPTION 'FAIL: public.alarms must have REPLICA IDENTITY DEFAULT (d)';
    END IF;

    -- 3. Strict '<' scheduling boundary helper checks.
    v_t := NOW() + INTERVAL '2 hours';
    IF NOT public.is_remote_alarm_schedulable(v_t - INTERVAL '3 minutes', v_t, v_t - INTERVAL '2 minutes 30 seconds') THEN
        RAISE EXCEPTION 'FAIL: expected schedulable before both boundaries';
    END IF;
    IF public.is_remote_alarm_schedulable(v_t - INTERVAL '2 minutes 30 seconds', v_t, v_t - INTERVAL '2 minutes 30 seconds') THEN
        RAISE EXCEPTION 'FAIL: expected NOT schedulable AT request_expires_at';
    END IF;
    IF public.is_remote_alarm_schedulable(v_t - INTERVAL '2 minutes', v_t, v_t - INTERVAL '1 minute') THEN
        RAISE EXCEPTION 'FAIL: expected NOT schedulable AT scheduled_at - 2 minutes';
    END IF;

    -- 4. Unpermitted sender MUST be denied uniformly.
    v_failed := FALSE;
    BEGIN
        PERFORM public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '3 hours', 'UTC', 'Test', v_circle1_id, NULL, 's6-idem-deny', 'h0');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'ALARM_PERMISSION_DENIED' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: unpermitted sender allowed'; END IF;

    -- Eligibility check returns FALSE without leaking block/settings details.
    v_res := public.check_remote_alarm_eligibility_tx(v_sender, v_recip);
    IF (v_res ->> 'can_request')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: unpermitted eligibility returned TRUE';
    END IF;

    -- Grant permission (allow_recurring stays FALSE in Stage 6).
    v_res := public.upsert_alarm_permission_tx(v_recip, v_sender, TRUE, 3, NULL, 7);
    IF ((v_res -> 'permission') ->> 'allow_recurring')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: allow_recurring must stay FALSE in Stage 6';
    END IF;

    -- Eligibility now TRUE with allow_recurring FALSE.
    v_res := public.check_remote_alarm_eligibility_tx(v_sender, v_recip);
    IF NOT (v_res ->> 'can_request')::BOOLEAN OR (v_res ->> 'allow_recurring')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: unexpected eligibility payload: %', v_res;
    END IF;

    -- 5. One-shot guard: repeat_rule IS NOT NULL MUST fail.
    v_failed := FALSE;
    BEGIN
        PERFORM public.request_remote_alarm_tx(
            v_sender, v_recip, NOW() + INTERVAL '3 hours', 'UTC', 'Recurring', v_circle1_id,
            '{"days":[1,2]}'::jsonb, 's6-idem-rec', 'hr'
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'RECURRING_NOT_SUPPORTED' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: recurring remote alarm allowed in Stage 6'; END IF;

    -- 6. Overnight quiet-window test in recipient's timezone (22:00 - 07:00 IST every day).
    v_qw_id := (public.upsert_alarm_quiet_window_tx(
        v_recip, NULL, 'Sleep', '22:00'::TIME, '07:00'::TIME, ARRAY[1,2,3,4,5,6,7]::SMALLINT[], TRUE, 5
    )).id;

    -- Choose a timestamp tomorrow at 02:30 IST (falls inside overnight 22:00-07:00 window).
    v_sched := (((NOW() AT TIME ZONE v_rec_tz)::DATE + 1)::TEXT || ' 02:30:00')::TIMESTAMP AT TIME ZONE v_rec_tz;
    IF NOT public.is_in_alarm_quiet_window(v_recip, v_sched, 'UTC') THEN
        RAISE EXCEPTION 'FAIL: overnight quiet window missed 02:30 IST';
    END IF;

    v_failed := FALSE;
    BEGIN
        -- Sender submits 'UTC' timezone trying to spoof quiet window; server MUST still use recipient IST.
        PERFORM public.request_remote_alarm_tx(v_sender, v_recip, v_sched, 'UTC', 'Sneaky', v_circle1_id, NULL, 's6-idem-qw', 'hqw');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'SLEEP_SHIELD_CONFLICT' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: sender bypassed overnight quiet window with UTC tz'; END IF;

    -- Remove quiet window cleanly.
    IF NOT public.delete_alarm_quiet_window_tx(v_recip, v_qw_id) THEN
        RAISE EXCEPTION 'FAIL: delete quiet window returned FALSE';
    END IF;

    -- 7. Valid creation, idempotency replay & conflict detection.
    v_sched := (((NOW() AT TIME ZONE v_rec_tz)::DATE + 2)::TEXT || ' 09:00:00')::TIMESTAMP AT TIME ZONE v_rec_tz;
    v_res := public.request_remote_alarm_tx(v_sender, v_recip, v_sched, v_rec_tz, 'Wake up!', v_circle1_id, NULL, 's6-idem-1', 'hash-1');
    v_alarm_id := (v_res ->> 'alarm_id')::UUID;
    v_v1 := (v_res ->> 'state_version')::BIGINT;

    IF (v_res ->> 'status') <> 'pending_device' OR v_v1 <> 1 THEN
        RAISE EXCEPTION 'FAIL: initial alarm state unexpected: %', v_res;
    END IF;

    -- Same key + same hash replays.
    IF (public.request_remote_alarm_tx(v_sender, v_recip, v_sched, v_rec_tz, 'Wake up!', v_circle1_id, NULL, 's6-idem-1', 'hash-1') ->> 'alarm_id')::UUID <> v_alarm_id THEN
        RAISE EXCEPTION 'FAIL: idempotency replay mismatch';
    END IF;

    -- Same key + different hash MUST conflict.
    v_failed := FALSE;
    BEGIN
        PERFORM public.request_remote_alarm_tx(v_sender, v_recip, v_sched, v_rec_tz, 'Tampered', v_circle1_id, NULL, 's6-idem-1', 'hash-2');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'IDEMPOTENCY_CONFLICT' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: idempotency hash mismatch not rejected'; END IF;

    -- Confirm scheduled (v1 -> v2) and idempotent replay.
    v_res := public.confirm_alarm_scheduled_tx(v_alarm_id, v_recip, v_dev1_id, 'exact');
    v_v2 := (v_res ->> 'state_version')::BIGINT;
    IF (v_res ->> 'outcome') <> 'scheduled' OR v_v2 <= v_v1 THEN
        RAISE EXCEPTION 'FAIL: confirm_alarm_scheduled_tx unexpected: %', v_res;
    END IF;
    v_res := public.confirm_alarm_scheduled_tx(v_alarm_id, v_recip, v_dev1_id, 'exact');
    IF NOT (v_res ->> 'already_confirmed')::BOOLEAN OR (v_res ->> 'state_version')::BIGINT <> v_v2 THEN
        RAISE EXCEPTION 'FAIL: confirm_alarm_scheduled_tx replay not idempotent: %', v_res;
    END IF;

    -- 8. Verify RLS, column-restricted SELECT, ZERO direct writes, and RPC privilege audit.
    -- 8a. anon cannot read anything or call get_alarm_timeline.
    SET LOCAL ROLE anon;
    v_failed := FALSE;
    BEGIN
        PERFORM 1 FROM public.alarms LIMIT 1;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: anon SELECT on alarms allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM 1 FROM public.get_alarm_timeline(v_alarm_id);
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: anon execute on get_alarm_timeline allowed'; END IF;
    RESET ROLE;

    -- 8b. authenticated outsider & co-member cannot read private remote alarm or timeline.
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_member, 'role', 'authenticated')::TEXT, TRUE);
    SELECT COUNT(*) INTO v_cnt FROM public.alarms WHERE id = v_alarm_id;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: non-participant Circle member read remote alarm'; END IF;
    SELECT COUNT(*) INTO v_cnt FROM public.get_alarm_timeline(v_alarm_id);
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: non-participant Circle member read alarm timeline'; END IF;

    -- Direct client SELECT on alarm_events & alarm_deliveries MUST be denied.
    v_failed := FALSE;
    BEGIN
        PERFORM 1 FROM public.alarm_events LIMIT 1;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated SELECT on alarm_events allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM 1 FROM public.alarm_deliveries LIMIT 1;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated SELECT on alarm_deliveries allowed'; END IF;

    -- Direct client writes on alarms MUST be denied.
    v_failed := FALSE;
    BEGIN
        UPDATE public.alarms SET status = 'completed' WHERE id = v_alarm_id;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated UPDATE on alarms allowed'; END IF;

    -- 8c. Sender CANNOT read recipient's quiet windows, permissions, or restricted internal columns on alarms.
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT COUNT(*) INTO v_cnt FROM public.alarms WHERE id = v_alarm_id;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: sender could not read allowed columns on own alarm'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.alarm_permissions WHERE recipient_user_id = v_recip;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: sender read recipient alarm_permissions'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.remote_alarm_settings WHERE user_id = v_recip;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: sender read recipient remote_alarm_settings'; END IF;

    SELECT COUNT(*) INTO v_cnt FROM public.alarm_quiet_windows WHERE user_id = v_recip;
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: sender read recipient alarm_quiet_windows'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM failure_reason FROM public.alarms WHERE id = v_alarm_id;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated SELECT on restricted column alarms.failure_reason allowed'; END IF;

    v_failed := FALSE;
    BEGIN
        PERFORM scheduled_device_id FROM public.alarms WHERE id = v_alarm_id;
    EXCEPTION WHEN insufficient_privilege THEN v_failed := TRUE;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: authenticated SELECT on restricted column alarms.scheduled_device_id allowed'; END IF;

    -- Verify authenticated CANNOT execute service_role-only RPCs.
    FOR v_fn IN
        SELECT p.oid, p.proname
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.proname IN (
              'request_remote_alarm_tx', 'confirm_alarm_scheduled_tx', 'request_cancel_alarm_tx',
              'confirm_alarm_cancelled_tx', 'revoke_alarm_permission_tx', 'reconcile_device_alarms_tx',
              'record_alarm_lifecycle_event_tx', 'record_alarm_missed_tx', 'expire_stale_remote_alarms',
              'get_alarm_timeline_tx', 'is_remote_alarm_schedulable', 'set_primary_device_and_start_migration_tx',
              'confirm_migration_release_tx', 'revoke_device_and_force_migrate_tx', 'retry_failed_alarm_schedule_tx'
          )
    LOOP
        IF has_function_privilege('authenticated', v_fn.oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'FAIL: authenticated has EXECUTE on service_role RPC %', v_fn.proname;
        END IF;
        IF has_function_privilege('anon', v_fn.oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'FAIL: anon has EXECUTE on service_role RPC %', v_fn.proname;
        END IF;
    END LOOP;
    RESET ROLE;

    -- 9. Two-phase primary device migration (A -> B) + timeline redaction check.
    v_res := public.set_primary_device_and_start_migration_tx(v_recip, v_dev2_id);
    IF jsonb_array_length(v_res -> 'release_targets') <> 1 THEN
        RAISE EXCEPTION 'FAIL: expected 1 migrating alarm, got %', v_res;
    END IF;
    -- Old device still scheduled until release confirmed.
    IF (SELECT status FROM public.alarms WHERE id = v_alarm_id) <> 'scheduled'
       OR (SELECT scheduled_device_id FROM public.alarms WHERE id = v_alarm_id) <> v_dev1_id THEN
        RAISE EXCEPTION 'FAIL: migration armed new device before old released';
    END IF;

    -- Sender MUST NOT see migration_requested event in timeline!
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT COUNT(*) INTO v_cnt FROM public.get_alarm_timeline(v_alarm_id) WHERE event_type IN ('migration_requested', 'migrated');
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: sender saw private migration event in timeline'; END IF;
    -- Recipient DOES see migration_requested event!
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT COUNT(*) INTO v_cnt FROM public.get_alarm_timeline(v_alarm_id) WHERE event_type = 'migration_requested';
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: recipient missing migration_requested in timeline'; END IF;
    RESET ROLE;

    -- Release from old device -> pending_device (awaiting_new_schedule) -> confirm on new device.
    v_res := public.confirm_migration_release_tx(v_alarm_id, v_recip, v_dev1_id);
    IF (v_res ->> 'status') <> 'pending_device' OR (v_res ->> 'migration_state') <> 'awaiting_new_schedule' THEN
        RAISE EXCEPTION 'FAIL: confirm_migration_release_tx unexpected: %', v_res;
    END IF;

    -- Old device CANNOT confirm scheduled after release.
    v_res := public.confirm_alarm_scheduled_tx(v_alarm_id, v_recip, v_dev1_id, 'exact');
    IF (v_res ->> 'outcome') <> 'reassigned' THEN
        RAISE EXCEPTION 'FAIL: old device allowed to re-confirm migrated alarm: %', v_res;
    END IF;

    -- New device confirms -> scheduled on dev2.
    v_res := public.confirm_alarm_scheduled_tx(v_alarm_id, v_recip, v_dev2_id, 'exact');
    IF (v_res ->> 'outcome') <> 'scheduled' THEN
        RAISE EXCEPTION 'FAIL: new device failed to complete migration: %', v_res;
    END IF;

    -- 10. Unified pending_device -> cancel_requested + in-flight confirm_scheduled race + empty-local ack.
    v_sched := (((NOW() AT TIME ZONE v_rec_tz)::DATE + 2)::TEXT || ' 11:00:00')::TIMESTAMP AT TIME ZONE v_rec_tz;
    v_alarm2_id := (public.request_remote_alarm_tx(v_sender, v_recip, v_sched, v_rec_tz, 'Race test', v_circle1_id, NULL, 's6-idem-2', 'h2') ->> 'alarm_id')::UUID;

    -- Cancel while pending_device MUST enter cancel_requested (NEVER cancelled directly).
    v_res := public.request_cancel_alarm_tx(v_alarm2_id, v_sender);
    IF (v_res ->> 'status') <> 'cancel_requested' THEN
        RAISE EXCEPTION 'FAIL: pending_device cancel jumped straight to %', v_res ->> 'status';
    END IF;

    -- In-flight confirm_scheduled MUST return cancel_requested + must_cancel_local=true.
    v_res := public.confirm_alarm_scheduled_tx(v_alarm2_id, v_recip, v_dev2_id, 'exact');
    IF (v_res ->> 'outcome') <> 'cancel_requested' OR NOT (v_res ->> 'must_cancel_local')::BOOLEAN THEN
        RAISE EXCEPTION 'FAIL: in-flight confirm_scheduled did not return cancel_requested: %', v_res;
    END IF;

    -- Wrong device CANNOT confirm cancellation.
    v_failed := FALSE;
    BEGIN
        PERFORM public.confirm_alarm_cancelled_tx(v_alarm2_id, v_recip, v_dev1_id);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'DEVICE_NOT_AUTHORIZED_FOR_ALARM' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: wrong device confirmed cancellation'; END IF;

    -- Target device confirms empty-local cancellation -> cancelled.
    v_res := public.confirm_alarm_cancelled_tx(v_alarm2_id, v_recip, v_dev2_id);
    IF (v_res ->> 'status') <> 'cancelled' THEN
        RAISE EXCEPTION 'FAIL: confirm_alarm_cancelled_tx did not transition to cancelled: %', v_res;
    END IF;

    -- 11. Exact-alarm denied -> explicit recipient retry.
    v_sched := (((NOW() AT TIME ZONE v_rec_tz)::DATE + 2)::TEXT || ' 13:00:00')::TIMESTAMP AT TIME ZONE v_rec_tz;
    v_alarm3_id := (public.request_remote_alarm_tx(v_sender, v_recip, v_sched, v_rec_tz, 'Retry test', v_circle1_id, NULL, 's6-idem-3', 'h3') ->> 'alarm_id')::UUID;
    PERFORM public.report_alarm_scheduling_failed_tx(v_alarm3_id, v_recip, v_dev2_id, 'exact_alarm_denied');

    -- Verify sender timeline redacts exact_alarm_denied -> recipient_device_unavailable!
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm3_id) WHERE event_type = 'scheduling_failed' LIMIT 1;
    IF v_tbl <> 'recipient_device_unavailable' THEN RAISE EXCEPTION 'FAIL: sender saw raw failure_reason: %', v_tbl; END IF;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm3_id) WHERE event_type = 'scheduling_failed' LIMIT 1;
    IF v_tbl <> 'exact_alarm_denied' THEN RAISE EXCEPTION 'FAIL: recipient missing actionable exact_alarm_denied: %', v_tbl; END IF;
    RESET ROLE;

    v_res := public.retry_failed_alarm_schedule_tx(v_alarm3_id, v_recip, v_dev2_id);
    IF (v_res ->> 'status') <> 'pending_device' THEN
        RAISE EXCEPTION 'FAIL: retry_failed_alarm_schedule_tx failed: %', v_res;
    END IF;
    PERFORM public.confirm_alarm_scheduled_tx(v_alarm3_id, v_recip, v_dev2_id, 'exact');

    -- 12. Strict post-grace report_missed + one-way outcome refinement + permanent seal.
    UPDATE public.alarms
    SET scheduled_at = NOW() - INTERVAL '5 minutes',
        request_expires_at = NOW() - INTERVAL '10 minutes'
    WHERE id = v_alarm3_id;

    -- Inside 15m grace window: report_missed MUST fail with GRACE_WINDOW_ACTIVE.
    v_failed := FALSE;
    BEGIN
        PERFORM public.record_alarm_missed_tx(v_alarm3_id, v_recip, v_dev2_id, NOW());
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'GRACE_WINDOW_ACTIVE' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: report_missed allowed inside 15m grace window'; END IF;

    -- Past 15m grace window: server lazy timeout -> expired (unconfirmed_past_scheduled_time).
    UPDATE public.alarms SET scheduled_at = NOW() - INTERVAL '25 minutes' WHERE id = v_alarm3_id;
    PERFORM public.expire_stale_remote_alarms(v_recip);
    IF (SELECT status FROM public.alarms WHERE id = v_alarm3_id) <> 'expired'
       OR (SELECT expiry_outcome FROM public.alarms WHERE id = v_alarm3_id) <> 'unconfirmed_past_scheduled_time' THEN
        RAISE EXCEPTION 'FAIL: past-grace timeout did not set unconfirmed_past_scheduled_time';
    END IF;

    -- One-way refinement: unconfirmed_past_scheduled_time -> missed_reported_by_device.
    v_res := public.record_alarm_missed_tx(v_alarm3_id, v_recip, v_dev2_id, NOW());
    IF (v_res ->> 'expiry_outcome') <> 'missed_reported_by_device' THEN
        RAISE EXCEPTION 'FAIL: report_missed refinement failed: %', v_res;
    END IF;

    -- Permanently sealed against confirm_wakeup!
    v_failed := FALSE;
    BEGIN
        PERFORM public.record_alarm_lifecycle_event_tx(
            v_alarm3_id, v_recip, v_dev2_id, 'confirm_wakeup',
            NOW() - INTERVAL '25 minutes', NOW() - INTERVAL '22 minutes', NULL, FALSE
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM = 'ALARM_EXPIRED_FINAL' THEN v_failed := TRUE; END IF;
    END;
    IF NOT v_failed THEN RAISE EXCEPTION 'FAIL: missed_reported_by_device reopened by confirm_wakeup'; END IF;

    -- 13. Bounded 24h offline wake-up confirmation from expired(unconfirmed_past_scheduled_time) + Circle activity opt-in.
    v_alarm4_id := (public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '2 hours', v_rec_tz, 'Offline ok', v_circle1_id, NULL, 's6-idem-4', 'h4') ->> 'alarm_id')::UUID;
    PERFORM public.confirm_alarm_scheduled_tx(v_alarm4_id, v_recip, v_dev2_id, 'exact');
    UPDATE public.alarms SET scheduled_at = NOW() - INTERVAL '2 hours' WHERE id = v_alarm4_id;
    PERFORM public.expire_stale_remote_alarms(v_recip);

    v_res := public.record_alarm_lifecycle_event_tx(
        v_alarm4_id, v_recip, v_dev2_id, 'confirm_wakeup',
        NOW() - INTERVAL '2 hours', NOW() - INTERVAL '1 hour 57 minutes', NULL, FALSE
    );
    IF (v_res ->> 'status') <> 'completed' THEN
        RAISE EXCEPTION 'FAIL: bounded 24h offline confirm_wakeup failed: %', v_res;
    END IF;

    -- Recipient has share_wakeup_status=TRUE in circle1 -> activity emitted!
    SELECT COUNT(*) INTO v_cnt FROM public.circle_activities WHERE circle_id = v_circle1_id AND event_type = 'wakeup_confirmed' AND entity_id = v_alarm4_id;
    IF v_cnt <> 1 THEN RAISE EXCEPTION 'FAIL: opt-in wakeup_confirmed activity missing'; END IF;

    -- 14. reconcile_device_alarms_tx completeness check (active, terminal, reassigned, not_found).
    v_res := public.reconcile_device_alarms_tx(
        v_recip, v_dev2_id,
        ARRAY[v_alarm_id, v_alarm2_id, v_alarm3_id, v_alarm4_id, '99999999-9999-4999-8999-999999999999'::UUID]
    );
    IF NOT (v_res ->> 'complete')::BOOLEAN OR jsonb_array_length(v_res -> 'known_alarm_resolutions') <> 5 THEN
        RAISE EXCEPTION 'FAIL: reconcile_device_alarms_tx incomplete: %', v_res;
    END IF;

    -- 15. Atomic Circle membership loss trigger:
    -- Removing v_recip from circle1 only MUST keep permission (still share circle2!).
    DELETE FROM public.circle_members WHERE circle_id = v_circle1_id AND user_id = v_recip;
    IF NOT EXISTS (SELECT 1 FROM public.alarm_permissions WHERE recipient_user_id = v_recip AND sender_user_id = v_sender AND enabled = TRUE) THEN
        RAISE EXCEPTION 'FAIL: permission revoked while users still share circle2';
    END IF;

    -- Removing v_recip from circle2 (last shared Circle) MUST atomically revoke permission & cancel_requested active alarm!
    DELETE FROM public.circle_members WHERE circle_id = v_circle2_id AND user_id = v_recip;
    IF EXISTS (SELECT 1 FROM public.alarm_permissions WHERE recipient_user_id = v_recip AND sender_user_id = v_sender AND enabled = TRUE) THEN
        RAISE EXCEPTION 'FAIL: permission survived losing last shared Circle';
    END IF;
    IF (SELECT status FROM public.alarms WHERE id = v_alarm_id) <> 'cancel_requested'
       OR (SELECT cancel_reason FROM public.alarms WHERE id = v_alarm_id) <> 'circle_membership_ended' THEN
        RAISE EXCEPTION 'FAIL: circle loss did not transition scheduled alarm to cancel_requested';
    END IF;

    -- 16. Atomic user_blocks insert trigger on pending_device alarm + sender timeline redaction of user_blocked.
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES (v_circle1_id, v_recip, 'member');
    PERFORM public.upsert_alarm_permission_tx(v_recip, v_sender, TRUE, 3, NULL, 7);
    v_alarm5_id := (public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '5 hours', v_rec_tz, 'Block test', v_circle1_id, NULL, 's6-idem-5', 'h5') ->> 'alarm_id')::UUID;

    INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES (v_recip, v_sender);
    IF EXISTS (SELECT 1 FROM public.alarm_permissions WHERE recipient_user_id = v_recip AND sender_user_id = v_sender AND enabled = TRUE) THEN
        RAISE EXCEPTION 'FAIL: user_blocks trigger did not revoke permission';
    END IF;
    IF (SELECT status FROM public.alarms WHERE id = v_alarm5_id) <> 'cancel_requested'
       OR (SELECT cancel_reason FROM public.alarms WHERE id = v_alarm5_id) <> 'user_blocked' THEN
        RAISE EXCEPTION 'FAIL: user_blocks trigger did not transition pending_device to cancel_requested';
    END IF;

    -- Verify Direction 1 timeline redaction (recipient blocks sender):
    -- Sender MUST see 'cancelled' (never 'user_blocked'); blocking recipient MAY see 'user_blocked'.
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm5_id) WHERE event_type = 'cancel_requested' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'cancelled' THEN RAISE EXCEPTION 'FAIL: sender timeline leaked or altered block reason on cancel_requested: %', v_tbl; END IF;

    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm5_id) WHERE event_type = 'cancel_requested' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'user_blocked' THEN RAISE EXCEPTION 'FAIL: blocking recipient did not see user_blocked on cancel_requested: %', v_tbl; END IF;
    RESET ROLE;

    -- Confirm cancellation so the 'cancelled' event is also tested in Direction 1.
    PERFORM public.confirm_alarm_cancelled_tx(v_alarm5_id, v_recip, v_dev2_id);
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm5_id) WHERE event_type = 'cancelled' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'cancelled' THEN RAISE EXCEPTION 'FAIL: sender timeline leaked or altered block reason on cancelled: %', v_tbl; END IF;

    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm5_id) WHERE event_type = 'cancelled' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'user_blocked' THEN RAISE EXCEPTION 'FAIL: blocking recipient did not see user_blocked on cancelled: %', v_tbl; END IF;
    RESET ROLE;

    -- 17. Reverse-direction atomic user_blocks test (sender blocks recipient on scheduled alarm):
    -- Blocked recipient MUST see 'cancelled' (NEVER 'user_blocked') on BOTH cancel_requested AND cancelled events!
    DELETE FROM public.user_blocks WHERE blocker_user_id = v_recip AND blocked_user_id = v_sender;
    PERFORM public.upsert_alarm_permission_tx(v_recip, v_sender, TRUE, 3, NULL, 7);
    v_alarm6_id := (public.request_remote_alarm_tx(v_sender, v_recip, NOW() + INTERVAL '6 hours', v_rec_tz, 'Reverse block test', v_circle1_id, NULL, 's6-idem-6', 'h6') ->> 'alarm_id')::UUID;
    PERFORM public.confirm_alarm_scheduled_tx(v_alarm6_id, v_recip, v_dev2_id, 'exact');

    INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES (v_sender, v_recip);
    IF EXISTS (SELECT 1 FROM public.alarm_permissions WHERE recipient_user_id = v_recip AND sender_user_id = v_sender AND enabled = TRUE) THEN
        RAISE EXCEPTION 'FAIL: reverse user_blocks trigger did not revoke permission';
    END IF;
    IF (SELECT status FROM public.alarms WHERE id = v_alarm6_id) <> 'cancel_requested'
       OR (SELECT cancel_reason FROM public.alarms WHERE id = v_alarm6_id) <> 'user_blocked'
       OR (SELECT cancelled_by_user_id FROM public.alarms WHERE id = v_alarm6_id) <> v_sender THEN
        RAISE EXCEPTION 'FAIL: reverse user_blocks trigger did not set cancel_requested/user_blocked/cancelled_by_user_id=sender';
    END IF;

    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm6_id) WHERE event_type = 'cancel_requested' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'cancelled' THEN RAISE EXCEPTION 'FAIL: blocked recipient saw specific reason on cancel_requested: %', v_tbl; END IF;

    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm6_id) WHERE event_type = 'cancel_requested' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'user_blocked' THEN RAISE EXCEPTION 'FAIL: blocking sender did not see user_blocked on cancel_requested: %', v_tbl; END IF;
    RESET ROLE;

    -- Confirm cancellation (emits 'cancelled' event with actor_user_id = v_recip) and verify no leak!
    PERFORM public.confirm_alarm_cancelled_tx(v_alarm6_id, v_recip, v_dev2_id);
    SET LOCAL ROLE authenticated;
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_recip, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm6_id) WHERE event_type = 'cancelled' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'cancelled' THEN RAISE EXCEPTION 'FAIL: blocked recipient saw specific reason on cancelled: %', v_tbl; END IF;

    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_sender, 'role', 'authenticated')::TEXT, TRUE);
    SELECT display_reason INTO v_tbl FROM public.get_alarm_timeline(v_alarm6_id) WHERE event_type = 'cancelled' LIMIT 1;
    IF v_tbl IS DISTINCT FROM 'cancelled' THEN RAISE EXCEPTION 'FAIL: sender cancelled event projection unexpected: %', v_tbl; END IF;

    -- Non-participant must still receive 0 rows.
    PERFORM set_config('request.jwt.claims', json_build_object('sub', v_outsider, 'role', 'authenticated')::TEXT, TRUE);
    SELECT COUNT(*) INTO v_cnt FROM public.get_alarm_timeline(v_alarm6_id);
    IF v_cnt <> 0 THEN RAISE EXCEPTION 'FAIL: outsider read reverse-block alarm timeline'; END IF;
    RESET ROLE;

    RAISE NOTICE 'ALL STAGE 6 PHASE 1 RLS, GRANT, TRIGGER, BOUNDARY & STATE-MACHINE TESTS PASSED';
END;
$$;

ROLLBACK;

/**
 * Uplift Stage 6 — Phase 1: True Multi-Connection PostgreSQL Concurrency Test Suite
 *
 * Uses parallel `docker exec -i supabase_db_uplift-local psql` connections to verify
 * real transactional locking, advisory-lock serialization, and zero-deadlock guarantees:
 *   1. 10 parallel request_remote_alarm_tx against daily_limit = 3 -> strictly 3 succeed.
 *   2. Parallel request_remote_alarm_tx vs INSERT INTO public.user_blocks -> zero active alarm/perm survives.
 *   3. Parallel request_remote_alarm_tx vs remove_or_leave_circle_tx -> zero active alarm/perm survives.
 *   4. Parallel confirm_alarm_scheduled_tx vs request_cancel_alarm_tx (5 rounds) -> never scheduled after settle, never cancelled before confirm_cancelled.
 *   5. Parallel confirm_alarm_scheduled_tx vs revoke_alarm_permission_tx -> zero scheduled alarm survives revoke.
 *   6. Parallel confirm_alarm_scheduled_tx vs expire_stale_remote_alarms() at boundary -> strictly serializable, zero deadlocks.
 *
 * Cleans up ONLY its own ephemeral test UUIDs in `finally` (never touches existing data or resets DB).
 */

import { spawn } from "node:child_process";

const CONTAINER = "supabase_db_uplift-local";
const RUN_TAG = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;

function runSql(sql) {
  return new Promise((resolve) => {
    const child = spawn(
      "docker",
      ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
      { stdio: ["pipe", "pipe", "pipe"] },
    );
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => { stdout += d.toString(); });
    child.stderr.on("data", (d) => { stderr += d.toString(); });
    child.on("close", (code) => {
      resolve({ code, stdout: stdout.trim(), stderr: stderr.trim() });
    });
    child.stdin.write(sql);
    child.stdin.end();
  });
}

function assert(cond, msg) {
  if (!cond) throw new Error(`FAIL: ${msg}`);
}

const U_S1 = "61111111-1111-4111-8111-111111111101";
const U_S2 = "61111111-2222-4111-8111-111111111102";
const U_R  = "62222222-3333-4222-8222-222222222201";

let devId = null;
let circleId = null;

async function cleanup() {
  const sql = `
    BEGIN;
    ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
    DELETE FROM public.alarms WHERE recipient_user_id = '${U_R}' OR requested_by_user_id IN ('${U_S1}', '${U_S2}');
    ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
    COMMIT;
    DELETE FROM public.alarm_permissions WHERE recipient_user_id = '${U_R}' OR sender_user_id IN ('${U_S1}', '${U_S2}');
    DELETE FROM public.user_blocks WHERE blocker_user_id IN ('${U_R}', '${U_S1}', '${U_S2}') OR blocked_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.circles WHERE owner_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.idempotency_keys WHERE user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.security_audit_events WHERE actor_user_id IN ('${U_R}', '${U_S1}', '${U_S2}') OR target_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.devices WHERE user_id = '${U_R}';
    DELETE FROM auth.users WHERE id IN ('${U_R}', '${U_S1}', '${U_S2}');
  `;
  const res = await runSql(sql);
  assert(res.code === 0, `cleanup failed: ${res.stderr}`);
}

async function setup() {
  await cleanup();
  const res = await runSql(`
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at) VALUES
      ('${U_S1}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6c_s1_${RUN_TAG}@example.test', '{"display_name":"Conc S1"}'::jsonb, NOW(), NOW()),
      ('${U_S2}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6c_s2_${RUN_TAG}@example.test', '{"display_name":"Conc S2"}'::jsonb, NOW(), NOW()),
      ('${U_R}',  '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6c_r_${RUN_TAG}@example.test',  '{"display_name":"Conc R"}'::jsonb,  NOW(), NOW());
    UPDATE public.profiles SET username = 's6cs1_${RUN_TAG.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_S1}';
    UPDATE public.profiles SET username = 's6cs2_${RUN_TAG.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_S2}';
    UPDATE public.profiles SET username = 's6cr_${RUN_TAG.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_R}';
    UPDATE public.user_settings SET timezone_id = 'UTC' WHERE user_id = '${U_R}';
    SELECT (public.upsert_device_registration('${U_R}', 'android', 's6c_tok_${RUN_TAG}', 'Conc Phone', '1.0', '16', TRUE, TRUE, TRUE)).id::TEXT
      || '|' || (public.create_circle_tx('${U_S1}', 'Conc Circle', 'Test', 's6c-circle-${RUN_TAG}') ->> 'id');
  `);
  assert(res.code === 0, `setup failed: ${res.stderr}`);
  const [d, c] = res.stdout.split("\n").pop().split("|");
  devId = d.trim();
  circleId = c.trim();

  const joinRes = await runSql(`
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES
      ('${circleId}', '${U_S2}', 'member'),
      ('${circleId}', '${U_R}', 'member');
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S1}', TRUE, 3, NULL, 7);
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 3, NULL, 7);
  `);
  assert(joinRes.code === 0, `join/perm failed: ${joinRes.stderr}`);
}

async function resetAlarmsAndPerms() {
  const res = await runSql(`
    BEGIN;
    ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
    DELETE FROM public.alarms WHERE recipient_user_id = '${U_R}';
    ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
    COMMIT;
    DELETE FROM public.user_blocks WHERE blocker_user_id IN ('${U_R}', '${U_S1}', '${U_S2}') OR blocked_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${circleId}', '${U_R}', 'member') ON CONFLICT DO NOTHING;
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${circleId}', '${U_S2}', 'member') ON CONFLICT DO NOTHING;
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S1}', TRUE, 3, NULL, 7);
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 3, NULL, 7);
  `);
  assert(res.code === 0, `resetAlarmsAndPerms failed: ${res.stderr}`);
}

async function main() {
  let passed = 0;
  try {
    await setup();

    // 1. 10 parallel request_remote_alarm_tx against daily_limit = 3 -> strictly 3 succeed!
    const dayBase = await runSql(`SELECT ((NOW() AT TIME ZONE 'UTC')::DATE + 2)::TEXT;`);
    assert(dayBase.code === 0, "dayBase failed");
    const dateStr = dayBase.stdout.trim();
    const promises = Array.from({ length: 10 }, (_, i) => {
      const sender = i % 2 === 0 ? U_S1 : U_S2;
      const hour = String(6 + i).padStart(2, "0"); // 1h apart (passes 30m interval)
      return runSql(
        `SELECT public.request_remote_alarm_tx('${sender}', '${U_R}', '${dateStr} ${hour}:00:00+00'::TIMESTAMPTZ, 'UTC', 'Quota ${i}', '${circleId}', NULL, 'q-${RUN_TAG}-${i}', 'qh-${i}') ->> 'alarm_id';`
      );
    });
    const results = await Promise.all(promises);
    const successes = results.filter((r) => r.code === 0);
    const conflicts = results.filter((r) => r.code !== 0 && r.stderr.includes("SLEEP_SHIELD_CONFLICT"));
    assert(successes.length === 3, `Test 1 expected strictly 3 successes, got ${successes.length} (conflicts=${conflicts.length})`);
    assert(conflicts.length === 7, `Test 1 expected 7 SLEEP_SHIELD_CONFLICT, got ${conflicts.length}`);
    console.log("PASS 1: 10 parallel requests against daily_limit=3 -> strictly 3 succeeded, 7 rejected");
    passed++;

    // 2. Parallel request_remote_alarm_tx vs INSERT INTO public.user_blocks
    await resetAlarmsAndPerms();
    const [reqBlock, doBlock] = await Promise.all([
      runSql(`SELECT public.request_remote_alarm_tx('${U_S1}', '${U_R}', '${dateStr} 10:00:00+00'::TIMESTAMPTZ, 'UTC', 'VsBlock', '${circleId}', NULL, 'b-${RUN_TAG}', 'bh');`),
      runSql(`INSERT INTO public.user_blocks (blocker_user_id, blocked_user_id) VALUES ('${U_R}', '${U_S1}');`),
    ]);
    assert(doBlock.code === 0, `Test 2 block failed: ${doBlock.stderr}`);
    const survBlock = await runSql(`
      SELECT
        (SELECT COUNT(*) FROM public.alarm_permissions WHERE recipient_user_id = '${U_R}' AND sender_user_id = '${U_S1}' AND enabled = TRUE)
        + (SELECT COUNT(*) FROM public.alarms WHERE recipient_user_id = '${U_R}' AND requested_by_user_id = '${U_S1}' AND status IN ('pending_device', 'scheduled'));
    `);
    assert(survBlock.stdout.trim() === "0", `Test 2 surviving perm/active alarm after block: ${survBlock.stdout}`);
    assert(reqBlock.code !== 0 || reqBlock.stderr === "", `Test 2 unexpected error: ${reqBlock.stderr}`);
    console.log("PASS 2: Parallel request_remote_alarm_tx vs user_blocks insert -> 0 active perms/alarms survived");
    passed++;

    // 3. Parallel request_remote_alarm_tx vs remove_or_leave_circle_tx
    await resetAlarmsAndPerms();
    const [reqCircle, doLeave] = await Promise.all([
      runSql(`SELECT public.request_remote_alarm_tx('${U_S2}', '${U_R}', '${dateStr} 11:00:00+00'::TIMESTAMPTZ, 'UTC', 'VsCircle', '${circleId}', NULL, 'c-${RUN_TAG}', 'ch');`),
      runSql(`SELECT public.remove_or_leave_circle_tx('${circleId}', '${U_R}', '${U_R}');`),
    ]);
    assert(doLeave.code === 0, `Test 3 leave failed: ${doLeave.stderr}`);
    const survCircle = await runSql(`
      SELECT
        (SELECT COUNT(*) FROM public.alarm_permissions WHERE recipient_user_id = '${U_R}' AND sender_user_id = '${U_S2}' AND enabled = TRUE)
        + (SELECT COUNT(*) FROM public.alarms WHERE recipient_user_id = '${U_R}' AND requested_by_user_id = '${U_S2}' AND status IN ('pending_device', 'scheduled'));
    `);
    assert(survCircle.stdout.trim() === "0", `Test 3 surviving perm/active alarm after circle loss: ${survCircle.stdout}`);
    console.log("PASS 3: Parallel request_remote_alarm_tx vs Circle leave -> 0 active perms/alarms survived");
    passed++;

    // 4. Parallel confirm_alarm_scheduled_tx vs request_cancel_alarm_tx (5 rounds)
    for (let r = 0; r < 5; r++) {
      await resetAlarmsAndPerms();
      const hr = String(12 + r).padStart(2, "0");
      const cr = await runSql(
        `SELECT public.request_remote_alarm_tx('${U_S1}', '${U_R}', '${dateStr} ${hr}:00:00+00'::TIMESTAMPTZ, 'UTC', 'Race ${r}', '${circleId}', NULL, 'rc-${RUN_TAG}-${r}', 'rch-${r}') ->> 'alarm_id';`
      );
      assert(cr.code === 0, `Test 4 create failed: ${cr.stderr}`);
      const aid = cr.stdout.trim();
      const [conf, canc] = await Promise.all([
        runSql(`SELECT public.confirm_alarm_scheduled_tx('${aid}', '${U_R}', '${devId}', 'exact') ->> 'outcome';`),
        runSql(`SELECT public.request_cancel_alarm_tx('${aid}', '${U_S1}') ->> 'status';`),
      ]);
      assert(canc.code === 0, `Test 4 cancel failed round ${r}: ${canc.stderr}`);
      assert(conf.code === 0, `Test 4 confirm failed round ${r}: ${conf.stderr}`);
      const finalSt = (await runSql(`SELECT status FROM public.alarms WHERE id = '${aid}';`)).stdout.trim();
      assert(finalSt === "cancel_requested", `Test 4 round ${r} expected final status cancel_requested, got ${finalSt}`);
    }
    console.log("PASS 4: 5 parallel confirm_scheduled vs cancel races -> every alarm settled strictly at cancel_requested (never scheduled, never premature cancelled)");
    passed++;

    // 5. Parallel confirm_alarm_scheduled_tx vs revoke_alarm_permission_tx
    await resetAlarmsAndPerms();
    const cr5 = await runSql(
      `SELECT public.request_remote_alarm_tx('${U_S1}', '${U_R}', '${dateStr} 18:00:00+00'::TIMESTAMPTZ, 'UTC', 'VsRevoke', '${circleId}', NULL, 'rv-${RUN_TAG}', 'rvh') ->> 'alarm_id';`
    );
    const aid5 = cr5.stdout.trim();
    const [conf5, rev5] = await Promise.all([
      runSql(`SELECT public.confirm_alarm_scheduled_tx('${aid5}', '${U_R}', '${devId}', 'exact') ->> 'outcome';`),
      runSql(`SELECT public.revoke_alarm_permission_tx('${U_R}', '${U_S1}');`),
    ]);
    assert(conf5.code === 0 && rev5.code === 0, `Test 5 SQL error: ${conf5.stderr} | ${rev5.stderr}`);
    const st5 = (await runSql(`SELECT status FROM public.alarms WHERE id = '${aid5}';`)).stdout.trim();
    assert(st5 === "cancel_requested", `Test 5 expected cancel_requested after revoke race, got ${st5}`);
    console.log("PASS 5: Parallel confirm_scheduled vs revoke_alarm_permission_tx -> alarm settled at cancel_requested");
    passed++;

    // 6. Parallel confirm_alarm_scheduled_tx vs expire_stale_remote_alarms() at boundary
    await resetAlarmsAndPerms();
    const cr6 = await runSql(
      `SELECT public.request_remote_alarm_tx('${U_S1}', '${U_R}', NOW() + INTERVAL '2 hours', 'UTC', 'VsExpire', '${circleId}', NULL, 'ex-${RUN_TAG}', 'exh') ->> 'alarm_id';`
    );
    const aid6 = cr6.stdout.trim();
    await runSql(`UPDATE public.alarms SET request_expires_at = NOW() - INTERVAL '1 second' WHERE id = '${aid6}';`);
    const [conf6, exp6] = await Promise.all([
      runSql(`SELECT public.confirm_alarm_scheduled_tx('${aid6}', '${U_R}', '${devId}', 'exact') ->> 'outcome';`),
      runSql(`SELECT public.expire_stale_remote_alarms('${U_R}');`),
    ]);
    assert(conf6.code === 0 && exp6.code === 0, `Test 6 SQL error: ${conf6.stderr} | ${exp6.stderr}`);
    const row6 = (await runSql(`SELECT status || '|' || COALESCE(cancel_reason, '') FROM public.alarms WHERE id = '${aid6}';`)).stdout.trim();
    assert(row6 === "cancel_requested|request_expired", `Test 6 expected cancel_requested|request_expired, got ${row6}`);
    console.log("PASS 6: Parallel confirm_scheduled vs expire_stale_remote_alarms() at boundary -> strictly cancel_requested|request_expired, zero deadlocks");
    passed++;

    console.log(`ALL ${passed}/6 STAGE 6 PHASE 1 MULTI-CONNECTION CONCURRENCY TESTS PASSED`);
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

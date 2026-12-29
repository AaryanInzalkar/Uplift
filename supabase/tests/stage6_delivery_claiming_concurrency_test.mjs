/**
 * Uplift Stage 6 — Subphase 2.A0: Multi-Session PostgreSQL Delivery-Claiming
 * Concurrency Test Suite
 *
 * Uses independent parallel `docker exec -i supabase_db_uplift-local psql` sessions
 * to verify atomic lease exclusivity, pre-queued in-place claiming, expired-lease
 * reclaim serialization, exhaustion atomicity, and stale claim-token finalize races:
 *   1. 10 parallel new claims on same dedup_key -> 1 claimed, 9 already_in_progress, 1 row.
 *   2. 10 parallel claims of request_remote_alarm_tx pre-queued row -> 1 claimed (same id), 9 already_in_progress.
 *   3. 10 parallel reclaims after lease expiry -> 1 claimed (reclaimed=true, attempt=2), 9 already_in_progress.
 *   4. 10 parallel claims at max_attempts after expiry -> 1 exhausted, 9 terminal, 0 queued.
 *   5. 2 parallel finalize calls (stale token vs current token) -> current wins, stale rejected.
 *
 * Cleans up ONLY its own ephemeral UUIDs in `finally` (never touches existing data or resets DB).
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

function parseJsonLine(res, label) {
  assert(res.code === 0, `${label} SQL failed: ${res.stderr}`);
  const line = res.stdout.split(/\r?\n/).filter(Boolean).pop();
  return JSON.parse(line);
}

const U_S = "81111111-1111-4111-8111-111111111101";
const U_R = "82222222-2222-4222-8222-222222222201";

let devId = null;
let circleId = null;
let alarmId = null;
let preDelivId = null;
let preDedupKey = null;

async function cleanup() {
  const res = await runSql(`
    BEGIN;
    ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
    DELETE FROM public.alarms WHERE recipient_user_id = '${U_R}' OR requested_by_user_id = '${U_S}';
    ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
    COMMIT;
    DELETE FROM public.alarm_permissions WHERE recipient_user_id = '${U_R}' OR sender_user_id = '${U_S}';
    DELETE FROM public.circles WHERE owner_user_id IN ('${U_R}', '${U_S}');
    DELETE FROM public.idempotency_keys WHERE user_id IN ('${U_R}', '${U_S}');
    DELETE FROM public.security_audit_events WHERE actor_user_id IN ('${U_R}', '${U_S}') OR target_user_id IN ('${U_R}', '${U_S}');
    DELETE FROM public.devices WHERE user_id = '${U_R}';
    DELETE FROM auth.users WHERE id IN ('${U_R}', '${U_S}');
  `);
  assert(res.code === 0, `cleanup failed: ${res.stderr}`);
}

async function setup() {
  await cleanup();
  const s1 = await runSql(`
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at) VALUES
      ('${U_S}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6dcc_s_${RUN_TAG}@example.test', '{"display_name":"DCC S"}'::jsonb, NOW(), NOW()),
      ('${U_R}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 's6dcc_r_${RUN_TAG}@example.test', '{"display_name":"DCC R"}'::jsonb, NOW(), NOW());
    UPDATE public.profiles SET username = 's6dccs_${RUN_TAG.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_S}';
    UPDATE public.profiles SET username = 's6dccr_${RUN_TAG.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_R}';
    UPDATE public.user_settings SET timezone_id = 'UTC' WHERE user_id = '${U_R}';
    SELECT (public.upsert_device_registration('${U_R}', 'android', 's6dcc_tok_${RUN_TAG}', 'DCC Phone', '1.0', '16', TRUE, TRUE, TRUE)).id::TEXT
      || '|' || (public.create_circle_tx('${U_S}', 'DCC Circle', 'Test', 's6dcc-circle-${RUN_TAG}') ->> 'id');
  `);
  assert(s1.code === 0, `setup failed: ${s1.stderr}`);
  const [d, c] = s1.stdout.split(/\r?\n/).pop().split("|");
  devId = d.trim();
  circleId = c.trim();

  const s2 = await runSql(`
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${circleId}', '${U_R}', 'member');
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S}', TRUE, 3, NULL, 7);
    SELECT public.request_remote_alarm_tx('${U_S}', '${U_R}', NOW() + INTERVAL '3 hours', 'UTC', 'DCC Alarm', '${circleId}', NULL, 's6dcc-a-${RUN_TAG}', 'h1');
  `);
  const payload = parseJsonLine(s2, "setup alarm");
  alarmId = payload.alarm_id;
  preDelivId = payload._delivery_id;
  preDedupKey = payload._delivery_dedup_key;
}

async function main() {
  let passed = 0;
  try {
    await setup();

    // Test 1: 10 independent sessions racing to claim a brand-new dedup_key.
    const newKey = `cancel_request:${alarmId}:${devId}:v99`;
    const t1Results = (
      await Promise.all(
        Array.from({ length: 10 }, () =>
          runSql(
            `SELECT public.claim_alarm_delivery_tx('${alarmId}', '${devId}', 'cancel_request', '${newKey}', 'live', 60, 2);`,
          ),
        ),
      )
    ).map((r, i) => parseJsonLine(r, `T1#${i}`));

    const t1Claimed = t1Results.filter((r) => r.outcome === "claimed");
    const t1InProg = t1Results.filter((r) => r.outcome === "already_in_progress");
    const t1Count = (await runSql(`SELECT COUNT(*) FROM public.alarm_deliveries WHERE dedup_key = '${newKey}';`)).stdout.trim();
    assert(t1Claimed.length === 1, `T1 expected 1 claimed, got ${t1Claimed.length}`);
    assert(t1InProg.length === 9, `T1 expected 9 already_in_progress, got ${t1InProg.length}`);
    assert(t1Count === "1", `T1 expected 1 DB row, got ${t1Count}`);
    const t1DelivId = t1Claimed[0].delivery_id;
    const t1FirstToken = t1Claimed[0].claim_token;
    console.log("PASS 1 (10 sessions): concurrent new claims -> 1 claimed, 9 already_in_progress, 1 DB row");
    passed++;

    // Test 2: 10 independent sessions racing to claim request_remote_alarm_tx's pre-queued row.
    const t2Results = (
      await Promise.all(
        Array.from({ length: 10 }, () =>
          runSql(
            `SELECT public.claim_alarm_delivery_tx('${alarmId}', '${devId}', 'schedule_request', '${preDedupKey}', 'mock', 60, 2);`,
          ),
        ),
      )
    ).map((r, i) => parseJsonLine(r, `T2#${i}`));

    const t2Claimed = t2Results.filter((r) => r.outcome === "claimed");
    const t2InProg = t2Results.filter((r) => r.outcome === "already_in_progress");
    assert(t2Claimed.length === 1, `T2 expected 1 claimed, got ${t2Claimed.length}`);
    assert(t2Claimed[0].delivery_id === preDelivId, `T2 expected in-place delivery_id ${preDelivId}, got ${t2Claimed[0].delivery_id}`);
    assert(t2InProg.length === 9, `T2 expected 9 already_in_progress, got ${t2InProg.length}`);
    console.log("PASS 2 (10 sessions): concurrent first claims of pre-queued row -> 1 claimed in place, 9 already_in_progress");
    passed++;

    // Test 3: 10 independent sessions racing to reclaim after lease expiry (attempt 1 -> 2).
    await runSql(`UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '5 seconds' WHERE id = '${t1DelivId}';`);
    const t3Results = (
      await Promise.all(
        Array.from({ length: 10 }, () =>
          runSql(
            `SELECT public.claim_alarm_delivery_tx('${alarmId}', '${devId}', 'cancel_request', '${newKey}', 'live', 60, 2);`,
          ),
        ),
      )
    ).map((r, i) => parseJsonLine(r, `T3#${i}`));

    const t3Claimed = t3Results.filter((r) => r.outcome === "claimed");
    const t3InProg = t3Results.filter((r) => r.outcome === "already_in_progress");
    assert(t3Claimed.length === 1, `T3 expected 1 reclaimed, got ${t3Claimed.length}`);
    assert(t3Claimed[0].reclaimed === true && t3Claimed[0].attempt_count === 2, `T3 bad reclaim payload: ${JSON.stringify(t3Claimed[0])}`);
    assert(t3Claimed[0].delivery_id === t1DelivId, `T3 delivery_id drifted across retry`);
    assert(t3Claimed[0].claim_token !== t1FirstToken, `T3 claim_token was not rotated`);
    assert(t3InProg.length === 9, `T3 expected 9 already_in_progress, got ${t3InProg.length}`);
    const t3SecondToken = t3Claimed[0].claim_token;
    console.log("PASS 3 (10 sessions): concurrent expired-lease reclaim -> 1 reclaimed (attempt=2, rotated token), 9 already_in_progress");
    passed++;

    // Test 4: 2 independent sessions racing finalize (stale t1FirstToken vs live t3SecondToken).
    const [fStale, fLive] = (
      await Promise.all([
        runSql(`SELECT public.finalize_alarm_delivery_tx('${t1DelivId}', '${t1FirstToken}', 'failed', NULL, 'stale_err');`),
        runSql(`SELECT public.finalize_alarm_delivery_tx('${t1DelivId}', '${t3SecondToken}', 'sent', 'projects/p/messages/winner', NULL);`),
      ])
    ).map((r, i) => parseJsonLine(r, `T4#${i}`));

    assert(fLive.finalized === true && fLive.status === "sent", `T4 live finalize failed: ${JSON.stringify(fLive)}`);
    assert(fStale.finalized === false && ["stale_claim_token", "already_terminal"].includes(fStale.outcome), `T4 stale finalize unexpected: ${JSON.stringify(fStale)}`);
    const t4Db = (await runSql(`SELECT status || '|' || COALESCE(fcm_message_id, '') FROM public.alarm_deliveries WHERE id = '${t1DelivId}';`)).stdout.trim();
    assert(t4Db === "sent|projects/p/messages/winner", `T4 unexpected DB state: ${t4Db}`);
    console.log("PASS 4 (2 sessions): stale finalize vs active finalize -> active winner committed 'sent', stale rejected");
    passed++;

    // Test 5: 10 independent sessions racing exhaustion after final allowed attempt expires.
    const exhKey = `status_update:${alarmId}:${devId}:v77`;
    const seedExh = parseJsonLine(
      await runSql(`SELECT public.claim_alarm_delivery_tx('${alarmId}', '${devId}', 'status_update', '${exhKey}', 'live', 60, 1);`),
      "T5 seed",
    );
    await runSql(`UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '5 seconds' WHERE id = '${seedExh.delivery_id}';`);
    const t5Results = (
      await Promise.all(
        Array.from({ length: 10 }, () =>
          runSql(`SELECT public.claim_alarm_delivery_tx('${alarmId}', '${devId}', 'status_update', '${exhKey}', 'live', 60, 1);`),
        ),
      )
    ).map((r, i) => parseJsonLine(r, `T5#${i}`));

    const t5Exh = t5Results.filter((r) => r.outcome === "exhausted");
    const t5Term = t5Results.filter((r) => r.outcome === "terminal");
    assert(t5Exh.length === 1, `T5 expected 1 exhausted, got ${t5Exh.length}`);
    assert(t5Term.length === 9, `T5 expected 9 terminal, got ${t5Term.length}`);
    const t5Db = (await runSql(`SELECT status || '|' || COALESCE(failure_code, '') FROM public.alarm_deliveries WHERE id = '${seedExh.delivery_id}';`)).stdout.trim();
    assert(t5Db === "failed|lease_exhausted", `T5 unexpected DB state: ${t5Db}`);
    console.log("PASS 5 (10 sessions): concurrent exhaustion -> 1 exhausted (failed|lease_exhausted), 9 terminal, 0 queued");
    passed++;

    // Test 6: 10 independent sessions (5 mock + 5 live) racing on a fresh untouched pre-queued row.
    const s6 = parseJsonLine(
      await runSql(
        `SELECT public.request_remote_alarm_tx('${U_S}', '${U_R}', NOW() + INTERVAL '5 hours', 'UTC', 'Mode Race', '${circleId}', NULL, 's6dcc-a2-${RUN_TAG}', 'h2');`,
      ),
      "T6 setup alarm",
    );
    const a2Id = s6.alarm_id;
    const pre2DelivId = s6._delivery_id;
    const pre2Key = s6._delivery_dedup_key;

    const t6Raw = await Promise.all(
      Array.from({ length: 10 }, (_, i) => {
        const mode = i < 5 ? "mock" : "live";
        return runSql(
          `SELECT public.claim_alarm_delivery_tx('${a2Id}', '${devId}', 'schedule_request', '${pre2Key}', '${mode}', 60, 2);`,
        ).then((res) => ({ mode, res }));
      }),
    );

    const t6Claimed = [];
    const t6InProg = [];
    const t6Mismatch = [];
    for (const { mode, res } of t6Raw) {
      if (res.code === 0) {
        const obj = JSON.parse(res.stdout.split(/\r?\n/).filter(Boolean).pop());
        if (obj.outcome === "claimed") t6Claimed.push({ mode, obj });
        else if (obj.outcome === "already_in_progress") t6InProg.push({ mode, obj });
        else throw new Error(`T6 unexpected outcome for mode=${mode}: ${JSON.stringify(obj)}`);
      } else if (res.stderr.includes("DELIVERY_DEDUP_MISMATCH")) {
        t6Mismatch.push({ mode, stderr: res.stderr });
      } else {
        throw new Error(`T6 unexpected SQL error for mode=${mode}: ${res.stderr}`);
      }
    }

    assert(t6Claimed.length === 1, `T6 expected strictly 1 claimed, got ${t6Claimed.length}`);
    const winner = t6Claimed[0];
    const winMode = winner.mode;
    const loseMode = winMode === "mock" ? "live" : "mock";
    assert(winner.obj.delivery_id === pre2DelivId && winner.obj.dedup_key === pre2Key, "T6 winner did not claim pre-queued row in place");
    assert(winner.obj.delivery_mode === winMode && winner.obj.attempt_count === 1, `T6 bad winner payload: ${JSON.stringify(winner.obj)}`);
    assert(t6InProg.length === 4 && t6InProg.every((x) => x.mode === winMode), `T6 expected 4 same-mode (${winMode}) already_in_progress, got ${t6InProg.length}`);
    assert(t6Mismatch.length === 5 && t6Mismatch.every((x) => x.mode === loseMode), `T6 expected 5 opposite-mode (${loseMode}) DELIVERY_DEDUP_MISMATCH, got ${t6Mismatch.length}`);

    const t6Db = (await runSql(
      `SELECT COUNT(*) || '|' || MIN(id::TEXT) || '|' || MIN(delivery_mode) || '|' || MIN(status) || '|' || MIN(attempt_count)::TEXT FROM public.alarm_deliveries WHERE dedup_key = '${pre2Key}';`,
    )).stdout.trim();
    assert(t6Db === `1|${pre2DelivId}|${winMode}|queued|1`, `T6 unexpected DB state: ${t6Db}`);

    // Expire lease: opposite-mode reclaim MUST reject; winning-mode reclaim MUST preserve mode & delivery_id.
    await runSql(`UPDATE public.alarm_deliveries SET lease_expires_at = NOW() - INTERVAL '5 seconds' WHERE id = '${pre2DelivId}';`);
    const t6OppReclaim = await runSql(
      `SELECT public.claim_alarm_delivery_tx('${a2Id}', '${devId}', 'schedule_request', '${pre2Key}', '${loseMode}', 60, 2);`,
    );
    assert(t6OppReclaim.code !== 0 && t6OppReclaim.stderr.includes("DELIVERY_DEDUP_MISMATCH"), `T6 opposite-mode reclaim was not rejected: ${t6OppReclaim.stderr}`);

    const t6WinReclaim = parseJsonLine(
      await runSql(`SELECT public.claim_alarm_delivery_tx('${a2Id}', '${devId}', 'schedule_request', '${pre2Key}', '${winMode}', 60, 2);`),
      "T6 winning-mode reclaim",
    );
    assert(
      t6WinReclaim.claimed === true &&
        t6WinReclaim.reclaimed === true &&
        t6WinReclaim.delivery_id === pre2DelivId &&
        t6WinReclaim.dedup_key === pre2Key &&
        t6WinReclaim.delivery_mode === winMode &&
        t6WinReclaim.attempt_count === 2,
      `T6 bad winning-mode reclaim: ${JSON.stringify(t6WinReclaim)}`,
    );

    console.log(`PASS 6 (10 sessions, 5 mock + 5 live): race on untouched pre-queued row -> 1 claimed (${winMode}), 4 already_in_progress (${winMode}), 5 DELIVERY_DEDUP_MISMATCH (${loseMode}), reclaim preserved ${winMode}`);
    passed++;

    console.log(`ALL ${passed}/6 STAGE 6 SUBPHASE 2.A0 MULTI-SESSION CONCURRENCY TESTS PASSED`);
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

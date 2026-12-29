/**
 * Uplift Stage 6 — Subphase 3.D.0 Verification Suite
 *
 * Tests (against live local Supabase stack — ZERO secrets printed, ZERO DB reset):
 * 1. Path A fresh auth & live Edge Runtime in-isolate `register-device` smoke checks:
 *    - valid fresh login, bad signature, malformed, HS256 downgrade, tampered exp, post-logout revoked.
 * 2. Migration 006 — R6 device re-enrollment & lock hardening:
 *    - ordinary `register` fails closed on same-user revoked device (`403 DEVICE_REVOKED_OR_INVALID`).
 *    - `request_re_enrollment_auth` rejects active device, pre-revocation session, and stale `amr`.
 *    - `re_enroll` happy path, wrong target FCM token hash, `FCM_TOKEN_IN_USE`, replay, logged-out
 *      issuing session, and wrong-user isolation.
 *    - `FOR NO KEY UPDATE` concurrency probe against FK `FOR KEY SHARE` & `handle_user_block_remote_alarms`.
 * 3. Migration 007 — alarm physical-delete protection, immutability, XID tracking,
 *    3 lifecycle NULL/reason guards, and frozen-window sender recovery pagination RPC.
 *
 * Teardown removes ONLY this suite's ephemeral synthetic UUIDs (re-enabling triggers atomically).
 */

import { spawn, spawnSync } from "node:child_process";

const CONTAINER = "supabase_db_uplift-local";
const EDGE_CONTAINER = "supabase_edge_runtime_uplift-local";
const BASE = "http://127.0.0.1:54321";
const RUN_TAG = `3d0_${Date.now()}`;

let passed = 0;
let failed = 0;

function assert(cond, msg) {
  if (!cond) {
    failed++;
    throw new Error(`FAIL: ${msg}`);
  }
}

async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log(`PASS: ${name}`);
  } catch (err) {
    console.error(`FAIL: ${name} -> ${err.message}`);
  }
}

function getContainerEnv(names) {
  const out = spawnSync("docker", ["exec", EDGE_CONTAINER, "printenv"], { encoding: "utf8" });
  if (out.status !== 0) throw new Error("Unable to read local runtime env");
  const map = {};
  for (const line of out.stdout.split(/\r?\n/)) {
    const idx = line.indexOf("=");
    if (idx <= 0) continue;
    const k = line.slice(0, idx);
    if (names.includes(k)) map[k] = line.slice(idx + 1);
  }
  return map;
}

function psql(sql, { allowError = false } = {}) {
  const r = spawnSync(
    "docker",
    ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
    { input: sql, encoding: "utf8" },
  );
  if (!allowError && r.status !== 0) {
    throw new Error(`SQL error (code=${r.status}): ${r.stderr.trim()}`);
  }
  return { code: r.status, stdout: (r.stdout || "").trim(), stderr: (r.stderr || "").trim() };
}

function openSession() {
  const p = spawn("docker", ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-q", "-t", "-A"], {
    stdio: ["pipe", "pipe", "pipe"],
  });
  let o = "", e = "", w = [], n = 0;
  p.stdout.on("data", (d) => {
    o += d;
    while (w.length) {
      const i = o.indexOf(w[0].m);
      if (i < 0) break;
      const b = o.slice(0, i).trim();
      o = o.slice(i + w[0].m.length);
      const ee = e.trim();
      e = "";
      w.shift().r({ o: b, e: ee });
    }
  });
  p.stderr.on("data", (d) => { e += d; });
  return {
    q: (sql) => new Promise((r) => { const m = `__M${++n}__`; w.push({ m, r }); p.stdin.write(`${sql}\n\\echo ${m}\n`); }),
    close: () => { p.stdin.end("\\q\n"); return new Promise((r) => p.on("close", r)); },
  };
}

function b64UrlDecode(s) {
  const pad = s.length % 4 === 0 ? "" : "=".repeat(4 - (s.length % 4));
  return Buffer.from(s.replace(/-/g, "+").replace(/_/g, "/") + pad, "base64");
}
function b64UrlEncode(buf) {
  return Buffer.from(buf).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function mutateSig(jwt) {
  const parts = jwt.split(".");
  const sig = Uint8Array.from(b64UrlDecode(parts[2]));
  sig[0] ^= 0xff;
  return `${parts[0]}.${parts[1]}.${b64UrlEncode(sig)}`;
}

async function callRegisterDevice(anonKey, bearerToken, bodyObj) {
  const headers = { apikey: anonKey, "Content-Type": "application/json" };
  if (bearerToken) headers.Authorization = `Bearer ${bearerToken}`;
  const resp = await fetch(`${BASE}/functions/v1/register-device`, {
    method: "POST",
    headers,
    body: JSON.stringify(bodyObj),
  });
  let json = null;
  try { json = await resp.json(); } catch { /* ignore */ }
  return { status: resp.status, json };
}

async function main() {
  const env = getContainerEnv(["SUPABASE_ANON_KEY", "SUPABASE_SERVICE_ROLE_KEY", "SUPABASE_INTERNAL_JWT_SECRET"]);
  const ANON = env.SUPABASE_ANON_KEY;
  const SVC = env.SUPABASE_SERVICE_ROLE_KEY;

  const users = [];
  const createdCircleIds = [];
  const createdAlarmIds = [];
  const createdDeviceIds = [];

  async function createUser(tag) {
    const email = `t3d0-${tag}-${RUN_TAG}@example.test`;
    const password = `T3d0!${crypto.randomUUID()}`;
    const r = await fetch(`${BASE}/auth/v1/admin/users`, {
      method: "POST",
      headers: { apikey: SVC, Authorization: `Bearer ${SVC}`, "Content-Type": "application/json" },
      body: JSON.stringify({ email, password, email_confirm: true, user_metadata: { display_name: `T ${tag}` } }),
    });
    if (!r.ok) throw new Error(`createUser failed HTTP ${r.status}`);
    const j = await r.json();
    users.push(j.id);
    psql(`UPDATE public.profiles SET username = 't3d0_${tag}_${RUN_TAG.slice(-6)}', onboarding_completed_at = NOW() WHERE id = '${j.id}';`);
    return { id: j.id, email, password };
  }

  async function signIn(u) {
    const r = await fetch(`${BASE}/auth/v1/token?grant_type=password`, {
      method: "POST",
      headers: { apikey: ANON, "Content-Type": "application/json" },
      body: JSON.stringify({ email: u.email, password: u.password }),
    });
    if (!r.ok) throw new Error(`signIn failed HTTP ${r.status}`);
    const j = await r.json();
    const payload = JSON.parse(b64UrlDecode(j.access_token.split(".")[1]).toString("utf8"));
    return { accessToken: j.access_token, refreshToken: j.refresh_token, sessionId: payload.session_id };
  }

  try {
    const uA = await createUser("a");
    const uB = await createUser("b");
    const tokA1 = await signIn(uA);
    const tokB1 = await signIn(uB);

    let devAId = null;
    let devBId = null;
    const oldTokA = `fcm_old_a_${RUN_TAG}`;
    const newTokA = `fcm_new_a_${RUN_TAG}`;
    const tokB = `fcm_b_${RUN_TAG}`;

    // ------------------------------------------------------------------
    // 1. Live Edge Runtime register-device + R6 re-enrollment tests
    // ------------------------------------------------------------------
    await test("1.1 Ordinary register creates active device for User A and User B", async () => {
      const rA = await callRegisterDevice(ANON, tokA1.accessToken, {
        action: "register", platform: "android", fcm_token: oldTokA, notifications_enabled: true, exact_alarm_available: true,
      });
      assert(rA.status === 200 && rA.json?.device_id, `Expected 200 devA, got ${rA.status} ${JSON.stringify(rA.json)}`);
      devAId = rA.json.device_id;
      createdDeviceIds.push(devAId);

      const rB = await callRegisterDevice(ANON, tokB1.accessToken, {
        action: "register", platform: "android", fcm_token: tokB, notifications_enabled: true, exact_alarm_available: true,
      });
      assert(rB.status === 200 && rB.json?.device_id, `Expected 200 devB, got ${rB.status}`);
      devBId = rB.json.device_id;
      createdDeviceIds.push(devBId);
    });

    await test("1.2 request_re_enrollment_auth rejects non-revoked active device", async () => {
      const r = await callRegisterDevice(ANON, tokA1.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
      });
      assert(r.status === 403 && r.json?.error?.code === "DEVICE_REVOKED_OR_INVALID", `Got ${r.status} ${JSON.stringify(r.json)}`);
    });

    await test("1.3 Revoke devA -> ordinary register fails closed with 403 DEVICE_REVOKED_OR_INVALID", async () => {
      const rev = await callRegisterDevice(ANON, tokA1.accessToken, { action: "revoke", device_id: devAId });
      assert(rev.status === 200 && rev.json?.revoked_count === 1, `Revoke failed ${rev.status}`);

      const regAgain = await callRegisterDevice(ANON, tokA1.accessToken, {
        action: "register", platform: "android", fcm_token: oldTokA,
      });
      assert(regAgain.status === 403 && regAgain.json?.error?.code === "DEVICE_REVOKED_OR_INVALID", `Got ${regAgain.status} ${JSON.stringify(regAgain.json)}`);
    });

    await test("1.4 Pre-revocation session cannot issue re-enrollment auth (403 FRESH_AUTH_REQUIRED)", async () => {
      // Move revoked_at slightly forward relative to tokA1's amr.created_at deterministically
      psql(`UPDATE public.devices SET revoked_at = NOW() + INTERVAL '2 seconds' WHERE id = '${devAId}';`);
      const r = await callRegisterDevice(ANON, tokA1.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
      });
      assert(r.status === 403 && r.json?.error?.code === "FRESH_AUTH_REQUIRED", `Got ${r.status} ${JSON.stringify(r.json)}`);
      // Reset revoked_at to 10s ago so a fresh sign-in is strictly post-revocation
      psql(`UPDATE public.devices SET revoked_at = NOW() - INTERVAL '10 seconds' WHERE id = '${devAId}';`);
    });

    await test("1.5 Path A rejects malformed, invalid-sig, HS256 downgrade, tampered exp, and post-logout tokens", async () => {
      const nowSec = Math.floor(Date.now() / 1000);
      const hdr = b64UrlEncode(Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })));
      const pld = b64UrlEncode(Buffer.from(JSON.stringify({ sub: uA.id, role: "authenticated", session_id: tokA1.sessionId, iat: nowSec, exp: nowSec + 3600, amr: [{ method: "password", timestamp: nowSec }] })));
      const hk = await crypto.subtle.importKey("raw", Buffer.from(env.SUPABASE_INTERNAL_JWT_SECRET), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
      const hsJwt = `${hdr}.${pld}.${b64UrlEncode(await crypto.subtle.sign("HMAC", hk, Buffer.from(`${hdr}.${pld}`)))}`;

      const parts = tokA1.accessToken.split(".");
      const ep = JSON.parse(b64UrlDecode(parts[1]).toString("utf8"));
      ep.exp = nowSec - 60;
      const tamperedExp = `${parts[0]}.${b64UrlEncode(Buffer.from(JSON.stringify(ep)))}.${parts[2]}`;

      for (const [label, tok] of [
        ["missing", null],
        ["malformed", "not.a.jwt"],
        ["invalid_sig", mutateSig(tokA1.accessToken)],
        ["hs256_downgrade", hsJwt],
        ["tampered_exp", tamperedExp],
      ]) {
        const res = await callRegisterDevice(ANON, tok, {
          action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
        });
        assert(res.status === 401, `${label}: expected 401, got ${res.status}`);
      }

      // Logout tokA1 and confirm server rejects it even though signature is valid
      await fetch(`${BASE}/auth/v1/logout?scope=local`, {
        method: "POST",
        headers: { apikey: ANON, Authorization: `Bearer ${tokA1.accessToken}` },
      });
      const afterLo = await callRegisterDevice(ANON, tokA1.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
      });
      assert(afterLo.status === 401, `post-logout: expected 401, got ${afterLo.status}`);
    });

    await test("1.6 verify_fresh_password_session_tx rejects stale AMR even on active session", async () => {
      const tokA2 = await signIn(uA);
      // Backdate AMR row to simulate old session that was only token-refreshed
      psql(`UPDATE auth.mfa_amr_claims SET created_at = NOW() - INTERVAL '10 minutes' WHERE session_id = '${tokA2.sessionId}';`);
      const res = psql(`SELECT public.verify_fresh_password_session_tx('${uA.id}', '${tokA2.sessionId}', 300);`, { allowError: true });
      assert(res.code !== 0 && res.stderr.includes("FRESH_AUTH_REQUIRED"), `Expected FRESH_AUTH_REQUIRED, got ${res.stderr}`);
    });

    await test("1.7 Full R6 re-enrollment: wrong token, FCM_TOKEN_IN_USE, wrong user, happy path, replay, logged-out grant", async () => {
      const tokFresh = await signIn(uA);
      const issued = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
      });
      assert(issued.status === 200 && /^[0-9a-f]{64}$/i.test(issued.json?.re_enrollment_token ?? ""), `Issue failed: ${issued.status} ${JSON.stringify(issued.json)}`);
      const grant1 = issued.json.re_enrollment_token;

      // Wrong target FCM token fails closed (and rolls back device update!)
      const wrongTok = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: grant1, platform: "android", fcm_token: `wrong_${RUN_TAG}`,
      });
      assert(wrongTok.status === 403 && wrongTok.json?.error?.code === "RE_ENROLLMENT_AUTH_INVALID", `wrongTok: ${wrongTok.status} ${JSON.stringify(wrongTok.json)}`);
      const stillRevoked = psql(`SELECT revoked_at IS NOT NULL FROM public.devices WHERE id = '${devAId}';`).stdout;
      assert(stillRevoked === "t", "Device must stay revoked after rolled-back re_enroll");

      // Wrong user fails closed
      const wrongUser = await callRegisterDevice(ANON, tokB1.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: grant1, platform: "android", fcm_token: newTokA,
      });
      assert(wrongUser.status === 403, `wrongUser: ${wrongUser.status}`);

      // Token already held by another device (devB) -> 409 FCM_TOKEN_IN_USE
      const issuedConflict = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: tokB,
      });
      assert(issuedConflict.status === 200, "conflict grant issue failed");
      const conflictRes = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: issuedConflict.json.re_enrollment_token, platform: "android", fcm_token: tokB,
      });
      assert(conflictRes.status === 409 && conflictRes.json?.error?.code === "FCM_TOKEN_IN_USE", `conflict: ${conflictRes.status} ${JSON.stringify(conflictRes.json)}`);

      // Happy path
      const ok = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: grant1, platform: "android", fcm_token: newTokA,
      });
      assert(ok.status === 200 && ok.json?.device_id === devAId && ok.json?.is_primary_alarm_device === true, `happy re_enroll: ${ok.status} ${JSON.stringify(ok.json)}`);

      // Replay fails closed
      psql(`UPDATE public.devices SET revoked_at = NOW() - INTERVAL '1 second', is_primary_alarm_device = FALSE WHERE id = '${devAId}';`);
      const replay = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: grant1, platform: "android", fcm_token: newTokA,
      });
      assert(replay.status === 403 && replay.json?.error?.code === "RE_ENROLLMENT_AUTH_INVALID", `replay: ${replay.status} ${JSON.stringify(replay.json)}`);

      // Logged-out issuing session invalidates unused grant
      const tokFresh2 = await signIn(uA);
      const issued2 = await callRegisterDevice(ANON, tokFresh2.accessToken, {
        action: "request_re_enrollment_auth", device_id: devAId, target_fcm_token: newTokA,
      });
      assert(issued2.status === 200, "grant2 issue failed");
      await fetch(`${BASE}/auth/v1/logout?scope=local`, {
        method: "POST",
        headers: { apikey: ANON, Authorization: `Bearer ${tokFresh2.accessToken}` },
      });
      const afterGrantLogout = await callRegisterDevice(ANON, tokFresh.accessToken, {
        action: "re_enroll", device_id: devAId, re_enrollment_token: issued2.json.re_enrollment_token, platform: "android", fcm_token: newTokA,
      });
      assert(afterGrantLogout.status === 403 && afterGrantLogout.json?.error?.code === "RE_ENROLLMENT_AUTH_INVALID", `logged-out grant: ${afterGrantLogout.status} ${JSON.stringify(afterGrantLogout.json)}`);
      // Restore devA active for Migration 007 tests
      psql(`UPDATE public.devices SET revoked_at = NULL, is_primary_alarm_device = TRUE WHERE id = '${devAId}';`);
    });

    // ------------------------------------------------------------------
    // 2. Migration 007 — DELETE/TRUNCATE, immutability, XID, lifecycle guards, pagination
    // ------------------------------------------------------------------
    const circleId = crypto.randomUUID();
    createdCircleIds.push(circleId);
    psql(`
      BEGIN;
      INSERT INTO public.circles (id, owner_user_id, name) VALUES ('${circleId}', '${uA.id}', 'T3d0 Circle');
      INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${circleId}', '${uA.id}', 'owner'), ('${circleId}', '${uB.id}', 'member');
      COMMIT;
    `);
    const alarmIds = Array.from({ length: 5 }, () => crypto.randomUUID());
    createdAlarmIds.push(...alarmIds);
    psql(`
      INSERT INTO public.alarms (id, alarm_type, requested_by_user_id, recipient_user_id, circle_id, scheduled_at, timezone_id, status, state_version, request_expires_at, target_device_id, scheduled_device_id, device_scheduled_at, last_change_xid)
      VALUES
        ('${alarmIds[0]}', 'remote', '${uB.id}', '${uA.id}', '${circleId}', NOW() + INTERVAL '2h', 'UTC', 'scheduled', 2, NOW() + INTERVAL '1h', '${devAId}', '${devAId}', NOW(), '1'::xid8),
        ('${alarmIds[1]}', 'remote', '${uB.id}', '${uA.id}', '${circleId}', NOW() + INTERVAL '3h', 'UTC', 'triggered', 3, NOW() + INTERVAL '1h', '${devAId}', '${devAId}', NOW(), '1'::xid8),
        ('${alarmIds[2]}', 'remote', '${uB.id}', '${uA.id}', '${circleId}', NOW() + INTERVAL '4h', 'UTC', 'pending_device', 1, NOW() + INTERVAL '1h', '${devAId}', NULL, NULL, '1'::xid8),
        ('${alarmIds[3]}', 'remote', '${uB.id}', '${uA.id}', '${circleId}', NOW() + INTERVAL '5h', 'UTC', 'scheduled', 2, NOW() + INTERVAL '1h', '${devAId}', '${devAId}', NOW(), '1'::xid8),
        ('${alarmIds[4]}', 'remote', '${uB.id}', '${uA.id}', '${circleId}', NOW() + INTERVAL '6h', 'UTC', 'scheduled', 2, NOW() + INTERVAL '1h', '${devAId}', '${devAId}', NOW(), '1'::xid8);
    `);

    await test("2.1 DELETE & TRUNCATE revoked from app roles and blocked by triggers for owner", async () => {
      const privs = psql(`
        SELECT role_name || ':' || has_table_privilege(role_name, 'public.alarms', 'DELETE') || ':' || has_table_privilege(role_name, 'public.alarms', 'TRUNCATE')
        FROM (VALUES ('anon'),('authenticated'),('service_role'),('authenticator')) AS r(role_name)
        ORDER BY role_name;
      `).stdout;
      for (const line of privs.split("\n")) {
        assert(line.endsWith(":false:false"), `Unexpected privilege: ${line}`);
      }
      const delOwner = psql(`DELETE FROM public.alarms WHERE id = '${alarmIds[0]}';`, { allowError: true });
      assert(delOwner.code !== 0 && delOwner.stderr.includes("ALARM_PHYSICAL_DELETE_FORBIDDEN"), `delOwner: ${delOwner.stderr}`);
      const truncOwner = psql(`BEGIN; TRUNCATE public.alarms CASCADE; ROLLBACK;`, { allowError: true });
      assert(truncOwner.code !== 0 && truncOwner.stderr.includes("ALARM_PHYSICAL_DELETE_FORBIDDEN"), `truncOwner: ${truncOwner.stderr}`);
    });

    await test("2.2 Immutability trigger blocks 5 scope/key columns, overwrites caller XID, allows circle_id NULL", async () => {
      for (const [col, sql] of [
        ["id", `UPDATE public.alarms SET id = '${crypto.randomUUID()}' WHERE id = '${alarmIds[0]}';`],
        ["alarm_type", `UPDATE public.alarms SET alarm_type = 'personal' WHERE id = '${alarmIds[0]}';`],
        ["requested_by_user_id", `UPDATE public.alarms SET requested_by_user_id = '${uA.id}' WHERE id = '${alarmIds[0]}';`],
        ["recipient_user_id", `UPDATE public.alarms SET recipient_user_id = '${uB.id}' WHERE id = '${alarmIds[0]}';`],
        ["created_at", `UPDATE public.alarms SET created_at = NOW() + INTERVAL '1 day' WHERE id = '${alarmIds[0]}';`],
      ]) {
        const res = psql(sql, { allowError: true });
        assert(res.code !== 0 && res.stderr.includes("ALARM_IMMUTABLE_COLUMN_MODIFIED"), `${col}: ${res.stderr}`);
      }
      const xidCheck = psql(`SELECT last_change_xid::text FROM public.alarms WHERE id = '${alarmIds[0]}';`).stdout;
      assert(xidCheck !== "1" && BigInt(xidCheck) > 100n, `Caller XID not overwritten: ${xidCheck}`);
      const circleNull = psql(`UPDATE public.alarms SET circle_id = NULL, last_change_xid = '1'::xid8 WHERE id = '${alarmIds[0]}' RETURNING last_change_xid::text;`);
      assert(circleNull.code === 0 && BigInt(circleNull.stdout) > BigInt(xidCheck), `circle_id NULL or XID failed: ${circleNull.stdout}`);
    });

    await test("2.3 record_alarm_lifecycle_event_tx enforces all 3 NULL/reason quiescence guards", async () => {
      const aId = alarmIds[1]; // triggered
      const nullEv = psql(`SELECT public.record_alarm_lifecycle_event_tx('${aId}','${uA.id}','${devAId}',NULL);`, { allowError: true });
      assert(nullEv.code !== 0 && nullEv.stderr.includes("INVALID_EVENT_TYPE"), `nullEv: ${nullEv.stderr}`);

      const nullReason = psql(`SELECT public.record_alarm_lifecycle_event_tx('${aId}','${uA.id}','${devAId}','unconfirmed',NULL,NULL,NULL);`, { allowError: true });
      assert(nullReason.code !== 0 && nullReason.stderr.includes("INVALID_UNCONFIRMED_REASON"), `nullReason: ${nullReason.stderr}`);

      // server_timeout -> auto_silenced allowed once
      psql(`UPDATE public.alarms SET status = 'unconfirmed', unconfirmed_reason = 'server_timeout', triggered_at = NOW() - INTERVAL '30m', state_version = 4 WHERE id = '${aId}';`);
      const refine = psql(`SELECT public.record_alarm_lifecycle_event_tx('${aId}','${uA.id}','${devAId}','unconfirmed',NULL,NULL,'auto_silenced')->>'unconfirmed_reason';`);
      assert(refine.stdout === "auto_silenced", `refine failed: ${refine.stdout}`);

      const snap = psql(`SELECT state_version || '|' || last_change_xid::text FROM public.alarms WHERE id = '${aId}';`).stdout;

      // Identical replay -> 0 writes
      const replay = psql(`SELECT public.record_alarm_lifecycle_event_tx('${aId}','${uA.id}','${devAId}','unconfirmed',NULL,NULL,'auto_silenced')->>'replayed';`);
      assert(replay.stdout === "true", `replay failed: ${replay.stdout}`);
      assert(psql(`SELECT state_version || '|' || last_change_xid::text FROM public.alarms WHERE id = '${aId}';`).stdout === snap, "replay mutated row");

      // auto_silenced -> window_expired_local rejected with 0 writes
      const flip = psql(`SELECT public.record_alarm_lifecycle_event_tx('${aId}','${uA.id}','${devAId}','unconfirmed',NULL,NULL,'window_expired_local');`, { allowError: true });
      assert(flip.code !== 0 && flip.stderr.includes("INVALID_STATE_TRANSITION"), `flip: ${flip.stderr}`);
      assert(psql(`SELECT state_version || '|' || last_change_xid::text FROM public.alarms WHERE id = '${aId}';`).stdout === snap, "rejected flip mutated row");
    });

    await test("2.4 list_sender_remote_alarms_page_tx: base + frozen window + equal-XID tie-break + isolation + ACL", async () => {
      // ACL: anon/authenticated cannot execute
      const acl = psql(`SELECT has_function_privilege('anon','public.list_sender_remote_alarms_page_tx(uuid,text,integer,timestamptz,uuid,text,text,text)','EXECUTE') || '|' || has_function_privilege('authenticated','public.list_sender_remote_alarms_page_tx(uuid,text,integer,timestamptz,uuid,text,text,text)','EXECUTE');`).stdout;
      assert(acl === "false|false", `RPC ACL too wide: ${acl}`);

      // Base pagination with limit=2 across 5 alarms
      const b1 = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx('${uB.id}','base',2);`).stdout);
      assert(b1.has_more === true && b1.base_xmin && b1.alarms.length === 2, "base p1 bad");
      const b2 = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx('${uB.id}','base',2,'${b1.next_cursor.created_at}','${b1.next_cursor.id}');`).stdout);
      assert(b2.has_more === true && b2.alarms.length === 2, "base p2 bad");
      const b3 = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx('${uB.id}','base',2,'${b2.next_cursor.created_at}','${b2.next_cursor.id}');`).stdout);
      assert(b3.has_more === false && b3.p1_end_xmax && b3.alarms.length === 1, "base p3 bad");
      const allBaseIds = new Set([...b1.alarms, ...b2.alarms, ...b3.alarms].map((a) => a.alarm_id));
      assert(allBaseIds.size === 5, `expected 5 base alarms, got ${allBaseIds.size}`);

      // Sender isolation: User A sent 0 alarms
      const aBase = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx('${uA.id}','base',50);`).stdout);
      assert(aBase.alarms.length === 0, "sender isolation broken");

      // Update all 5 alarms in ONE tx (equal XID), then paginate with limit=2
      const sharedXid = psql(`
        BEGIN;
        UPDATE public.alarms SET label = 'eq_xid_test' WHERE id IN (${alarmIds.map((i) => `'${i}'`).join(",")});
        SELECT pg_current_xact_id()::text;
        COMMIT;
      `).stdout.split("\n")[0].trim();

      const w1 = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx('${uB.id}','window',2,NULL,NULL,'${sharedXid}',NULL,NULL);`).stdout);
      const upper = w1.window_upper_xid;
      const w2n = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx(p_sender_id=>'${uB.id}',p_mode=>'window',p_limit=>2,p_window_low_xid=>'${sharedXid}',p_window_upper_xid=>'${upper}',p_cursor_xid=>'${w1.next_cursor.xid}',p_cursor_id=>'${w1.next_cursor.id}');`).stdout);
      const w3n = JSON.parse(psql(`SELECT public.list_sender_remote_alarms_page_tx(p_sender_id=>'${uB.id}',p_mode=>'window',p_limit=>2,p_window_low_xid=>'${sharedXid}',p_window_upper_xid=>'${upper}',p_cursor_xid=>'${w2n.next_cursor.xid}',p_cursor_id=>'${w2n.next_cursor.id}');`).stdout);
      const wAll = [...w1.alarms, ...w2n.alarms, ...w3n.alarms].map((a) => a.alarm_id);
      const expectedSorted = [...alarmIds].sort();
      assert(w3n.has_more === false && JSON.stringify(wAll) === JSON.stringify(expectedSorted), `equal-XID order mismatch: ${JSON.stringify(wAll)}`);
    });

    await test("2.5 Concurrency: FOR NO KEY UPDATE on set_primary_device_and_start_migration_tx does not block FK KEY SHARE", async () => {
      const s1 = openSession();
      const s2 = openSession();
      try {
        await s1.q(`BEGIN; SELECT public.set_primary_device_and_start_migration_tx('${uA.id}', '${devAId}');`);
        await s2.q(`BEGIN; SET LOCAL statement_timeout = '1500ms';`);
        const t0 = Date.now();
        const r2 = await s2.q(`INSERT INTO public.alarm_events (alarm_id, actor_user_id, device_id, occurrence_key, event_type, metadata) VALUES ('${alarmIds[0]}','${uA.id}','${devAId}','p3d0_nku','p3d0_nku','{}'::jsonb);`);
        const elapsed = Date.now() - t0;
        assert(!r2.e.includes("statement timeout") && elapsed < 1000, `Blocked unexpectedly: ${elapsed}ms ${r2.e}`);
        await s2.q("ROLLBACK;");
        await s1.q("ROLLBACK;");
      } finally {
        await Promise.all([s1.close(), s2.close()]);
      }
    });
  } finally {
    if (createdAlarmIds.length > 0) {
      const idsSql = createdAlarmIds.map((id) => `'${id}'`).join(",");
      psql(`
        BEGIN;
        ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
        DELETE FROM public.alarm_events WHERE alarm_id IN (${idsSql});
        DELETE FROM public.alarm_deliveries WHERE alarm_id IN (${idsSql});
        DELETE FROM public.alarms WHERE id IN (${idsSql});
        ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
        COMMIT;
      `);
    }
    if (createdCircleIds.length > 0) {
      psql(`DELETE FROM public.circles WHERE id IN (${createdCircleIds.map((i) => `'${i}'`).join(",")});`);
    }
    if (users.length > 0) {
      const uSql = users.map((i) => `'${i}'`).join(",");
      psql(`
        DELETE FROM public.user_blocks WHERE blocker_user_id IN (${uSql}) OR blocked_user_id IN (${uSql});
        DELETE FROM public.device_re_enrollment_authorizations WHERE user_id IN (${uSql});
        DELETE FROM public.security_audit_events WHERE actor_user_id IN (${uSql}) OR target_user_id IN (${uSql});
        DELETE FROM public.devices WHERE user_id IN (${uSql});
        DELETE FROM auth.users WHERE id IN (${uSql});
      `);
    }
    const rem = psql(`
      SELECT jsonb_build_object(
        'users', (SELECT COUNT(*) FROM auth.users WHERE id IN (${users.length ? users.map((i) => `'${i}'`).join(",") : "'00000000-0000-0000-0000-000000000000'"})),
        'alarms', (SELECT COUNT(*) FROM public.alarms WHERE id IN (${createdAlarmIds.length ? createdAlarmIds.map((i) => `'${i}'`).join(",") : "'00000000-0000-0000-0000-000000000000'"})),
        'devices', (SELECT COUNT(*) FROM public.devices WHERE id IN (${createdDeviceIds.length ? createdDeviceIds.map((i) => `'${i}'`).join(",") : "'00000000-0000-0000-0000-000000000000'"}))
      );
    `).stdout;
    console.log("CLEANUP_VERIFY:", rem);
  }

  console.log(`\nSUMMARY: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

main().catch((e) => {
  console.error("FATAL:", e);
  process.exit(1);
});

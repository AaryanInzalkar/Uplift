/**
 * Uplift Stage 6 — Gate R1: Device-Session Security, Durable Revocation History,
 * In-Place FCM Token Rotation, Logout Revocation & alarm-device-sync Audit Suite
 *
 * Runs exclusively against an explicit disposable `uplift-test` Supabase stack
 * (via `_disposable_env.mjs`) — ZERO secrets printed, ZERO DB resets, ZERO real-user accounts touched.
 */

import assert from "node:assert/strict";
import crypto from "node:crypto";
import { spawn, spawnSync } from "node:child_process";
import { loadDisposableEnv } from "./_disposable_env.mjs";

const {
  dbContainer: DB_CONTAINER,
  edgeContainer: EDGE_CONTAINER,
  url: BASE,
  mailpitUrl: MAILPIT,
  anonKey: ANON,
  serviceKey: SERVICE,
  jwtSecret: JWT_SECRET,
} = loadDisposableEnv({ includeDockerEdgeEnv: true });
assert.ok(MAILPIT, "Missing MAILPIT_URL/INBUCKET_URL from disposable supabase status");
assert.ok(JWT_SECRET, "Missing SUPABASE_INTERNAL_JWT_SECRET/JWT_SECRET from disposable container");
const RUN_TAG = `r1_${Date.now()}_${crypto.randomBytes(3).toString("hex")}`;

let passed = 0;
let failed = 0;

const createdUserIds = [];
const createdAlarmIds = [];
const createdCircleIds = [];
const createdDeviceIds = [];
const mailIdsToClean = [];

async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log(`PASS: ${name}`);
  } catch (err) {
    failed++;
    console.error(`FAIL: ${name} -> ${err.message}`);
  }
}

function psql(sql, { allowError = false } = {}) {
  const r = spawnSync(
    "docker",
    ["exec", "-i", DB_CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
    { input: sql, encoding: "utf8" },
  );
  if (!allowError && r.status !== 0) {
    throw new Error(`SQL error (${r.status}): ${(r.stderr || "").trim()}`);
  }
  return { code: r.status, stdout: (r.stdout || "").trim(), stderr: (r.stderr || "").trim() };
}

function openSession() {
  const p = spawn("docker", ["exec", "-i", DB_CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-q", "-t", "-A"], {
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

function b64UrlEncode(buf) {
  return Buffer.from(buf).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function b64UrlDecode(s) {
  const pad = s.length % 4 === 0 ? "" : "=".repeat(4 - (s.length % 4));
  return Buffer.from(s.replace(/-/g, "+").replace(/_/g, "/") + pad, "base64");
}
function mutateSig(jwt) {
  const parts = jwt.split(".");
  const sig = Uint8Array.from(b64UrlDecode(parts[2]));
  sig[0] ^= 0xff;
  return `${parts[0]}.${parts[1]}.${b64UrlEncode(sig)}`;
}
function decodeJwtPayload(jwt) {
  return JSON.parse(b64UrlDecode(jwt.split(".")[1]).toString("utf8"));
}
function makePkce() {
  const verifier = b64UrlEncode(crypto.randomBytes(32));
  const challenge = b64UrlEncode(crypto.createHash("sha256").update(verifier).digest());
  return { verifier, challenge };
}

async function adminReq(path, init = {}) {
  const res = await fetch(`${BASE}${path}`, {
    ...init,
    headers: {
      apikey: SERVICE,
      Authorization: `Bearer ${SERVICE}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* ignore */ }
  return { status: res.status, json, text };
}

async function callFn(name, token, body, opts = {}) {
  const headers = { apikey: ANON, ...(opts.headers ?? {}) };
  if (!opts.omitContentType) headers["Content-Type"] = opts.contentType ?? "application/json";
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${BASE}/functions/v1/${name}`, {
    method: "POST",
    headers,
    body: opts.rawBody !== undefined ? opts.rawBody : JSON.stringify(body),
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* ignore */ }
  return { status: res.status, json, text };
}

async function createUser(label) {
  const email = `${RUN_TAG}_${label}@example.test`;
  const password = `R1Test!${crypto.randomBytes(10).toString("hex")}`;
  const r = await adminReq("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({ email, password, email_confirm: true, user_metadata: { display_name: `R1 ${label}` } }),
  });
  assert.equal(r.status, 200, `createUser ${label} failed: ${r.status}`);
  createdUserIds.push(r.json.id);
  return { id: r.json.id, email, password };
}

async function signIn(user) {
  const r = await fetch(`${BASE}/auth/v1/token?grant_type=password`, {
    method: "POST",
    headers: { apikey: ANON, "Content-Type": "application/json" },
    body: JSON.stringify({ email: user.email, password: user.password }),
  });
  const j = await r.json();
  assert.equal(r.status, 200, `signIn failed: ${r.status}`);
  const payload = decodeJwtPayload(j.access_token);
  return { accessToken: j.access_token, refreshToken: j.refresh_token, sessionId: payload.session_id };
}

async function registerDev(user, token, fcmToken, isPrimary = null) {
  const r = await callFn("register-device", token, {
    action: "register",
    platform: "android",
    fcm_token: fcmToken,
    device_name: `Dev ${fcmToken.slice(-6)}`,
    is_primary_alarm_device: isPrimary,
    notifications_enabled: true,
    exact_alarm_available: true,
  });
  assert.equal(r.status, 200, `registerDev failed: ${r.status} ${r.text}`);
  createdDeviceIds.push(r.json.device_id);
  return r.json.device_id;
}

async function waitForMailLink(email) {
  for (let i = 0; i < 20; i++) {
    const r = await fetch(`${MAILPIT}/api/v1/messages?limit=25`);
    const data = await r.json();
    const match = (data.messages || []).find((m) =>
      (m.To || []).some((t) => String(t.Address || "").toLowerCase() === email.toLowerCase()),
    );
    if (match) {
      mailIdsToClean.push(match.ID);
      const full = await (await fetch(`${MAILPIT}/api/v1/message/${match.ID}`)).json();
      const body = `${full.HTML || ""}\n${full.Text || ""}`;
      const m = body.match(/https?:\/\/[^\s"'<>]+\/auth\/v1\/verify\?[^\s"'<>]+/i);
      assert.ok(m, `Missing verify link for ${email}`);
      return m[0].replace(/&amp;/g, "&");
    }
    await new Promise((res) => setTimeout(res, 500));
  }
  throw new Error(`Timed out waiting for Mailpit message to ${email}`);
}

async function exchangePkce(verifyUrl, verifier) {
  const redir = await fetch(verifyUrl, { redirect: "manual" });
  const loc = redir.headers.get("location");
  assert.ok(loc, "Missing Location header");
  const code = new URL(loc).searchParams.get("code");
  assert.ok(code, "Missing PKCE code");
  const tr = await fetch(`${BASE}/auth/v1/token?grant_type=pkce`, {
    method: "POST",
    headers: { apikey: ANON, "Content-Type": "application/json" },
    body: JSON.stringify({ auth_code: code, code_verifier: verifier }),
  });
  const tj = await tr.json();
  assert.equal(tr.status, 200, `PKCE exchange failed: ${tr.status}`);
  return { accessToken: tj.access_token, refreshToken: tj.refresh_token, userId: tj.user?.id };
}

function futureIso(minutes) {
  return new Date(Date.now() + minutes * 60_000).toISOString();
}

async function main() {
  try {
    // ------------------------------------------------------------------
    // 1. P0 Attack Sequence: S1 revoked -> S2 re-enrolls D1 -> S1 stays dead
    // ------------------------------------------------------------------
    const uAtk = await createUser("atk");
    const uSnd = await createUser("snd");
    const uOut = await createUser("out");

    const s1 = await signIn(uAtk);
    const s2Prep = await signIn(uAtk);
    const tok1 = `${RUN_TAG}_d1_t1`;
    const tok1Re = `${RUN_TAG}_d1_re`;
    const tokMint = `${RUN_TAG}_d1_mint`;
    const dev1Id = await registerDev(uAtk, s1.accessToken, tok1, true);

    const sndSess = await signIn(uSnd);
    const sndDevId = await registerDev(uSnd, sndSess.accessToken, `${RUN_TAG}_snd`, true);

    // Seed Circle + permission + alarm assigned to dev1
    const cRes = await adminReq("/rest/v1/rpc/create_circle_tx", {
      method: "POST",
      body: JSON.stringify({ p_owner_id: uAtk.id, p_name: `R1 ${RUN_TAG}`, p_description: "test", p_idempotency_key: `r1-c-${RUN_TAG}` }),
    });
    assert.equal(cRes.status, 200);
    const circleId = cRes.json.id;
    createdCircleIds.push(circleId);
    await adminReq("/rest/v1/circle_members", {
      method: "POST",
      body: JSON.stringify({ circle_id: circleId, user_id: uSnd.id, role: "member" }),
    });
    await adminReq("/rest/v1/remote_alarm_settings?user_id=eq." + uAtk.id, {
      method: "PATCH",
      body: JSON.stringify({ remote_alarms_enabled: true, daily_limit: 50, minimum_interval_minutes: 0, max_days_ahead: 14 }),
    });
    const permRes = await adminReq("/rest/v1/rpc/upsert_alarm_permission_tx", {
      method: "POST",
      body: JSON.stringify({ p_recipient_id: uAtk.id, p_sender_id: uSnd.id, p_enabled: true, p_daily_limit_override: 50, p_minimum_interval_override: 0, p_max_days_ahead_override: 14 }),
    });
    assert.equal(permRes.status, 200, `upsert_alarm_permission_tx failed: ${permRes.status} ${permRes.text}`);

    const al1 = await callFn("remote-alarms", sndSess.accessToken, {
      action: "create", recipient_user_id: uAtk.id, scheduled_at: futureIso(120), timezone_id: "UTC", label: "AtkAlarm",
    });
    assert.equal(al1.status, 201);
    const alarm1Id = al1.json.alarm_id;
    createdAlarmIds.push(alarm1Id);

    await test("1. P0 attack: S1 revoked -> fresh S2 re-enrolls D1 -> S1 permanently blocked across ALL endpoints", async () => {
      // Revoke D1 using s2Prep (untainted, 0 prior revocations).
      const rev = await callFn("register-device", s2Prep.accessToken, { action: "revoke", device_id: dev1Id });
      assert.equal(rev.status, 200, `revoke failed: ${rev.text}`);

      // Confirm immutable event persisted with revoked_session_id = s1.sessionId.
      const evCount = psql(`SELECT COUNT(*) FROM public.device_revocation_events WHERE user_id='${uAtk.id}' AND device_id='${dev1Id}' AND revoked_session_id='${s1.sessionId}' AND reason='user_revoked';`).stdout;
      assert.equal(evCount, "1", "Expected immutable user_revoked event bound to s1.sessionId");

      // Wait briefly so fresh S2 is strictly post-revocation.
      await new Promise((r) => setTimeout(r, 1100));
      const s2 = await signIn(uAtk);

      const grantRes = await callFn("register-device", s2.accessToken, {
        action: "request_re_enrollment_auth", device_id: dev1Id, target_fcm_token: tok1Re,
      });
      assert.equal(grantRes.status, 200, `issue grant failed: ${grantRes.text}`);

      // S1 cannot even redeem a stolen grant on re_enroll.
      const stolenRe = await callFn("register-device", s1.accessToken, {
        action: "re_enroll", device_id: dev1Id, re_enrollment_token: grantRes.json.re_enrollment_token,
        platform: "android", fcm_token: tok1Re,
      });
      assert.equal(stolenRe.status, 403);
      assert.equal(stolenRe.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");

      // S2 re-enrolls D1 (clears mutable revoked_at / revocation_reason, rebinds auth_session_id = s2).
      const okRe = await callFn("register-device", s2.accessToken, {
        action: "re_enroll", device_id: dev1Id, re_enrollment_token: grantRes.json.re_enrollment_token,
        platform: "android", fcm_token: tok1Re,
      });
      assert.equal(okRe.status, 200, `re_enroll failed: ${okRe.text}`);

      // Revocation history STILL intact after re-enrollment.
      const evAfter = psql(`SELECT COUNT(*) FROM public.device_revocation_events WHERE user_id='${uAtk.id}' AND revoked_session_id='${s1.sessionId}';`).stdout;
      assert.equal(evAfter, "1", "Revocation event must survive re-enrollment");

      // Now S1 tries EVERY endpoint:
      const regMint = await callFn("register-device", s1.accessToken, {
        action: "register", platform: "android", fcm_token: tokMint,
      });
      assert.equal(regMint.status, 403, `S1 register must fail 403, got ${regMint.status} ${regMint.text}`);

      const rot = await callFn("register-device", s1.accessToken, {
        action: "rotate_token", device_id: dev1Id, fcm_token: `${RUN_TAG}_rot_bad`,
      });
      assert.equal(rot.status, 403);

      for (const payload of [
        { action: "reconcile_pending", device_id: dev1Id, known_local_alarm_ids: [] },
        { action: "confirm_scheduled", alarm_id: alarm1Id, device_id: dev1Id, precision: "exact" },
        { action: "report_scheduling_failed", alarm_id: alarm1Id, device_id: dev1Id, failure_reason: "local_scheduler_error" },
        { action: "confirm_cancelled", alarm_id: alarm1Id, device_id: dev1Id },
        { action: "report_lifecycle", alarm_id: alarm1Id, device_id: dev1Id, event_type: "triggered" },
        { action: "report_missed", alarm_id: alarm1Id, device_id: dev1Id },
        { action: "confirm_migration_release", alarm_id: alarm1Id, device_id: dev1Id },
        { action: "set_primary_device", device_id: dev1Id },
        { action: "force_revoke_device_and_migrate", device_id: dev1Id },
      ]) {
        const res = await callFn("alarm-device-sync", s1.accessToken, payload);
        assert.equal(res.status, 403, `S1 alarm-device-sync.${payload.action} must fail 403, got ${res.status}`);
      }

      const ssSet = await callFn("sleep-shield", s1.accessToken, { action: "set_primary_device", device_id: dev1Id });
      assert.equal(ssSet.status, 403);
      const ssRev = await callFn("sleep-shield", s1.accessToken, { action: "revoke_device", device_id: dev1Id });
      assert.equal(ssRev.status, 403);
      const rdRev = await callFn("register-device", s1.accessToken, { action: "revoke", device_id: dev1Id });
      assert.equal(rdRev.status, 403);

      // Management action from s2Prep (older than latest revocation even though NOT directly tainted) MUST also fail FRESH_AUTH_REQUIRED!
      const staleMgmt = await callFn("sleep-shield", s2Prep.accessToken, { action: "set_primary_device", device_id: dev1Id });
      assert.equal(staleMgmt.status, 403);
      assert.equal(staleMgmt.json?.error?.code, "FRESH_AUTH_REQUIRED");
    });

    // ------------------------------------------------------------------
    // 2. Immutable revocation history + deletion/retention policy
    // ------------------------------------------------------------------
    await test("2. device_revocation_events is immutable & allows account/device deletion", async () => {
      const upd = psql(`UPDATE public.device_revocation_events SET reason='logout' WHERE user_id='${uAtk.id}';`, { allowError: true });
      assert.notEqual(upd.code, 0);
      assert.ok(upd.stderr.includes("REVOCATION_HISTORY_IMMUTABLE"), `Expected REVOCATION_HISTORY_IMMUTABLE, got ${upd.stderr}`);

      const del = psql(`DELETE FROM public.device_revocation_events WHERE user_id='${uAtk.id}';`, { allowError: true });
      assert.notEqual(del.code, 0);
      assert.ok(del.stderr.includes("REVOCATION_HISTORY_IMMUTABLE"));

      const trunc = psql(`TRUNCATE TABLE public.device_revocation_events;`, { allowError: true });
      assert.notEqual(trunc.code, 0);
      assert.ok(trunc.stderr.includes("REVOCATION_HISTORY_IMMUTABLE"));

      // Client REST access denied.
      const s2Check = await signIn(uAtk);
      const restAuth = await fetch(`${BASE}/rest/v1/device_revocation_events?select=*`, {
        headers: { apikey: ANON, Authorization: `Bearer ${s2Check.accessToken}` },
      });
      assert.ok([401, 403, 404].includes(restAuth.status), `Expected client deny, got ${restAuth.status}`);

      // Synthetic user created, device revoked, then BOTH device and user deleted cleanly -> history retained!
      const uDel = await createUser("del_ret");
      const sDel = await signIn(uDel);
      const dDelId = await registerDev(uDel, sDel.accessToken, `${RUN_TAG}_del`, true);
      const revDel = await callFn("register-device", sDel.accessToken, { action: "revoke", device_id: dDelId });
      assert.equal(revDel.status, 200);
      const delDevRes = await adminReq(`/rest/v1/devices?id=eq.${dDelId}`, { method: "DELETE" });
      assert.ok(delDevRes.status >= 200 && delDevRes.status < 300, `device DELETE failed: ${delDevRes.status}`);
      const delUserRes = await adminReq(`/auth/v1/admin/users/${uDel.id}`, { method: "DELETE" });
      assert.equal(delUserRes.status, 200, `account DELETE failed: ${delUserRes.status}`);
      const retained = psql(`SELECT COUNT(*) FROM public.device_revocation_events WHERE user_id='${uDel.id}' AND device_id='${dDelId}';`).stdout;
      assert.equal(retained, "1", "Pseudonymous revocation record must survive account/device deletion");
    });

    // ------------------------------------------------------------------
    // 3. PostgREST column privileges on public.devices
    // ------------------------------------------------------------------
    await test("3. PostgREST hides fcm_token, auth_session_id, revocation_reason from authenticated", async () => {
      const sAtk = await signIn(uAtk);
      for (const col of ["fcm_token", "auth_session_id", "revocation_reason"]) {
        const r = await fetch(`${BASE}/rest/v1/devices?select=id,${col}`, {
          headers: { apikey: ANON, Authorization: `Bearer ${sAtk.accessToken}` },
        });
        assert.ok(r.status === 403 || r.status === 401, `Expected ${col} denied, got ${r.status}`);
      }
      const safe = await fetch(`${BASE}/rest/v1/devices?select=id,device_name,is_primary_alarm_device,revoked_at`, {
        headers: { apikey: ANON, Authorization: `Bearer ${sAtk.accessToken}` },
      });
      assert.equal(safe.status, 200, `Expected safe columns allowed, got ${safe.status}`);
      const rows = await safe.json();
      assert.ok(Array.isArray(rows) && rows.every((r) => !("fcm_token" in r) && !("auth_session_id" in r) && !("revocation_reason" in r)));
    });

    // ------------------------------------------------------------------
    // 4. Cross-device spoofing & confirmed SQL bug fixes
    // ------------------------------------------------------------------
    await test("4. alarm-device-sync cross-device spoofing + report_scheduling_failed & confirm_migration_release fixes", async () => {
      const uSpoof = await createUser("spoof");
      const sA = await signIn(uSpoof);
      const sB = await signIn(uSpoof);
      const dA = await registerDev(uSpoof, sA.accessToken, `${RUN_TAG}_spA`, true);
      const dB = await registerDev(uSpoof, sB.accessToken, `${RUN_TAG}_spB`, false);

      const cSp = await adminReq("/rest/v1/rpc/create_circle_tx", {
        method: "POST",
        body: JSON.stringify({ p_owner_id: uSpoof.id, p_name: `R1Sp ${RUN_TAG}`, p_description: "test", p_idempotency_key: `r1-sp-${RUN_TAG}` }),
      });
      createdCircleIds.push(cSp.json.id);
      await adminReq("/rest/v1/circle_members", {
        method: "POST",
        body: JSON.stringify({ circle_id: cSp.json.id, user_id: uSnd.id, role: "member" }),
      });
      await adminReq("/rest/v1/remote_alarm_settings?user_id=eq." + uSpoof.id, {
        method: "PATCH",
        body: JSON.stringify({ remote_alarms_enabled: true, daily_limit: 50, minimum_interval_minutes: 0, max_days_ahead: 14 }),
      });
      const spPerm = await adminReq("/rest/v1/rpc/upsert_alarm_permission_tx", {
        method: "POST",
        body: JSON.stringify({ p_recipient_id: uSpoof.id, p_sender_id: uSnd.id, p_enabled: true, p_daily_limit_override: 50, p_minimum_interval_override: 0, p_max_days_ahead_override: 14 }),
      });
      assert.equal(spPerm.status, 200, `sp upsert_alarm_permission_tx failed: ${spPerm.status}`);
      const alSp = await callFn("remote-alarms", sndSess.accessToken, {
        action: "create", recipient_user_id: uSpoof.id, scheduled_at: futureIso(180), timezone_id: "UTC", label: "Spoof",
      });
      assert.equal(alSp.status, 201);
      const alSpId = alSp.json.alarm_id;
      createdAlarmIds.push(alSpId);

      // Active S_B cannot operate D_A via ANY of the 7 device-acting actions.
      for (const payload of [
        { action: "reconcile_pending", device_id: dA, known_local_alarm_ids: [alSpId] },
        { action: "confirm_scheduled", alarm_id: alSpId, device_id: dA, precision: "exact" },
        { action: "report_scheduling_failed", alarm_id: alSpId, device_id: dA, failure_reason: "local_scheduler_error" },
        { action: "confirm_cancelled", alarm_id: alSpId, device_id: dA },
        { action: "report_lifecycle", alarm_id: alSpId, device_id: dA, event_type: "triggered" },
        { action: "report_missed", alarm_id: alSpId, device_id: dA },
        { action: "confirm_migration_release", alarm_id: alSpId, device_id: dA },
      ]) {
        const res = await callFn("alarm-device-sync", sB.accessToken, payload);
        assert.equal(res.status, 403, `cross-device ${payload.action} must return 403, got ${res.status}`);
      }

      // Active S_B using its OWN device dB cannot report_scheduling_failed on dA's alarm (bug fix!).
      const wrongTargetFail = await callFn("alarm-device-sync", sB.accessToken, {
        action: "report_scheduling_failed", alarm_id: alSpId, device_id: dB, failure_reason: "exact_alarm_denied",
      });
      assert.equal(wrongTargetFail.status, 403);
      assert.equal(wrongTargetFail.json?.error?.code, "DEVICE_NOT_AUTHORIZED_FOR_ALARM");

      // Direct SQL check: revoked device cannot call report_alarm_scheduling_failed_tx or confirm_migration_release_tx!
      const badNullDev = psql(`SELECT public.report_alarm_scheduling_failed_tx('${alSpId}', '${uSpoof.id}', NULL, 'exact_alarm_denied');`, { allowError: true });
      assert.notEqual(badNullDev.code, 0);
      assert.ok(badNullDev.stderr.includes("DEVICE_REVOKED_OR_INVALID"));

      // Confirm dA schedules cleanly, start migration to dB, verify S_B cannot prematurely release dA's alarm.
      const cf = await callFn("alarm-device-sync", sA.accessToken, { action: "confirm_scheduled", alarm_id: alSpId, device_id: dA, precision: "exact" });
      assert.equal(cf.status, 200);
      const sw = await callFn("alarm-device-sync", sA.accessToken, { action: "set_primary_device", device_id: dB });
      assert.equal(sw.status, 200);
      const premRel = await callFn("alarm-device-sync", sB.accessToken, { action: "confirm_migration_release", alarm_id: alSpId, device_id: dA });
      assert.equal(premRel.status, 403);

      // Revoke dA -> direct SQL confirm_migration_release_tx rejects revoked device!
      await callFn("register-device", sB.accessToken, { action: "revoke", device_id: dA });
      const revRelSql = psql(`SELECT public.confirm_migration_release_tx('${alSpId}', '${uSpoof.id}', '${dA}');`, { allowError: true });
      assert.notEqual(revRelSql.code, 0);
      assert.ok(revRelSql.stderr.includes("DEVICE_REVOKED_OR_INVALID"));
    });

    // ------------------------------------------------------------------
    // 5. In-place token rotation (primary, non-primary, idempotent, collision, allowlist)
    // ------------------------------------------------------------------
    await test("5. rotate_token preserves id/primary/FKs, rejects collisions & disallowed keys", async () => {
      const uRot = await createUser("rot");
      const sR1 = await signIn(uRot);
      const sR2 = await signIn(uRot);
      const t1 = `${RUN_TAG}_rot_1`;
      const t1New = `${RUN_TAG}_rot_1new`;
      const t2 = `${RUN_TAG}_rot_2`;
      const t2New = `${RUN_TAG}_rot_2new`;
      const tRev = `${RUN_TAG}_rot_rev`;
      const d1 = await registerDev(uRot, sR1.accessToken, t1, true);
      const d2 = await registerDev(uRot, sR2.accessToken, t2, false);

      const sR3 = await signIn(uRot);
      const dRev = await registerDev(uRot, sR3.accessToken, tRev, false);
      const rv = await callFn("register-device", sR3.accessToken, { action: "revoke", device_id: dRev });
      assert.equal(rv.status, 200);

      // Create an alarm scheduled on d1 to prove FK preservation.
      const cR = await adminReq("/rest/v1/rpc/create_circle_tx", {
        method: "POST",
        body: JSON.stringify({ p_owner_id: uRot.id, p_name: `R1Rot ${RUN_TAG}`, p_description: "test", p_idempotency_key: `r1-rot-${RUN_TAG}` }),
      });
      createdCircleIds.push(cR.json.id);
      await adminReq("/rest/v1/circle_members", { method: "POST", body: JSON.stringify({ circle_id: cR.json.id, user_id: uSnd.id, role: "member" }) });
      await adminReq("/rest/v1/remote_alarm_settings?user_id=eq." + uRot.id, {
        method: "PATCH", body: JSON.stringify({ remote_alarms_enabled: true, daily_limit: 50, minimum_interval_minutes: 0, max_days_ahead: 14 }),
      });
      const rotPerm = await adminReq("/rest/v1/rpc/upsert_alarm_permission_tx", {
        method: "POST",
        body: JSON.stringify({ p_recipient_id: uRot.id, p_sender_id: uSnd.id, p_enabled: true, p_daily_limit_override: 50, p_minimum_interval_override: 0, p_max_days_ahead_override: 14 }),
      });
      assert.equal(rotPerm.status, 200, `rot upsert_alarm_permission_tx failed: ${rotPerm.status}`);
      const alR = await callFn("remote-alarms", sndSess.accessToken, {
        action: "create", recipient_user_id: uRot.id, scheduled_at: futureIso(180), timezone_id: "UTC", label: "RotFK",
      });
      createdAlarmIds.push(alR.json.alarm_id);
      await callFn("alarm-device-sync", sR1.accessToken, { action: "confirm_scheduled", alarm_id: alR.json.alarm_id, device_id: d1, precision: "exact" });

      // Disallowed key (is_primary_alarm_device) -> 400 INVALID_REQUEST.
      const badKey = await callFn("register-device", sR2.accessToken, {
        action: "rotate_token", device_id: d2, fcm_token: t2New, is_primary_alarm_device: true,
      });
      assert.equal(badKey.status, 400);
      assert.equal(badKey.json?.error?.code, "INVALID_REQUEST");

      // Collision with active device d2 -> 409 FCM_TOKEN_IN_USE.
      const colAct = await callFn("register-device", sR1.accessToken, { action: "rotate_token", device_id: d1, fcm_token: t2 });
      assert.equal(colAct.status, 409);
      assert.equal(colAct.json?.error?.code, "FCM_TOKEN_IN_USE");

      // Collision with revoked device dRev -> 409 FCM_TOKEN_IN_USE.
      const colRev = await callFn("register-device", sR1.accessToken, { action: "rotate_token", device_id: d1, fcm_token: tRev });
      assert.equal(colRev.status, 409);
      assert.equal(colRev.json?.error?.code, "FCM_TOKEN_IN_USE");

      // Revoked device attempting rotation -> 403.
      const revRot = await callFn("register-device", sR3.accessToken, { action: "rotate_token", device_id: dRev, fcm_token: `${RUN_TAG}_nope` });
      assert.equal(revRot.status, 403);

      // Happy path on primary d1: preserves id, primary=true, scheduled_device_id & alarm_deliveries.device_id.
      const ok1 = await callFn("register-device", sR1.accessToken, { action: "rotate_token", device_id: d1, fcm_token: t1New });
      assert.equal(ok1.status, 200, ok1.text);
      assert.equal(ok1.json.device_id, d1);
      assert.equal(ok1.json.is_primary_alarm_device, true);
      assert.ok(!ok1.text.includes(t1New), "rotate_token response must never echo raw fcm_token");
      assert.equal(psql(`SELECT scheduled_device_id FROM public.alarms WHERE id='${alR.json.alarm_id}';`).stdout, d1);

      // Idempotent retry (t1New -> t1New) -> 200.
      const idem = await callFn("register-device", sR1.accessToken, { action: "rotate_token", device_id: d1, fcm_token: t1New });
      assert.equal(idem.status, 200);
      assert.equal(idem.json.device_id, d1);

      // Non-primary d2 stays non-primary.
      const ok2 = await callFn("register-device", sR2.accessToken, { action: "rotate_token", device_id: d2, fcm_token: t2New });
      assert.equal(ok2.status, 200);
      assert.equal(ok2.json.is_primary_alarm_device, false);
    });

    // ------------------------------------------------------------------
    // 6. logout_revoke + fresh re-login + 300s boundary + active-sibling rejection
    // ------------------------------------------------------------------
    await test("6. logout_revoke frees token, records history, enforces 300s fresh password rule", async () => {
      const uLo = await createUser("lo");
      const sLo1 = await signIn(uLo);
      const sLoSib = await signIn(uLo);
      const tokLo = `${RUN_TAG}_lo_tok`;
      const dLo = await registerDev(uLo, sLo1.accessToken, tokLo, true);
      await registerDev(uLo, sLoSib.accessToken, `${RUN_TAG}_lo_sib`, false);

      const loRes = await callFn("register-device", sLo1.accessToken, { action: "logout_revoke", device_id: dLo });
      assert.equal(loRes.status, 200);
      assert.equal(loRes.json.revoked_count, 1);

      // Active sibling session (older than logout) cannot call management action!
      const sibMgmt = await callFn("sleep-shield", sLoSib.accessToken, { action: "set_primary_device", device_id: dLo });
      assert.equal(sibMgmt.status, 403);

      // Wait briefly and sign in fresh -> SAME FCM token succeeds!
      await new Promise((r) => setTimeout(r, 1100));
      const sLo2 = await signIn(uLo);
      const reReg = await callFn("register-device", sLo2.accessToken, { action: "register", platform: "android", fcm_token: tokLo });
      assert.equal(reReg.status, 200, `Post-logout re-login failed: ${reReg.status} ${reReg.text}`);

      // Backdate AMR > 300s on a fresh session -> rejected with 403 FRESH_AUTH_REQUIRED!
      const sStale = await signIn(uLo);
      psql(`UPDATE auth.mfa_amr_claims SET created_at = NOW() - INTERVAL '301 seconds' WHERE session_id='${sStale.sessionId}';`);
      const staleRes = await callFn("register-device", sStale.accessToken, {
        action: "register", platform: "android", fcm_token: `${RUN_TAG}_stale_mint`,
      });
      assert.equal(staleRes.status, 403);
      assert.equal(staleRes.json?.error?.code, "FRESH_AUTH_REQUIRED");
    });

    // ------------------------------------------------------------------
    // 7. Legacy auth_session_id IS NULL policy
    // ------------------------------------------------------------------
    await test("7. Legacy unbound devices: binding required, seamless with 0 history, fresh auth after revocation", async () => {
      const uLeg = await createUser("leg");
      const sLeg = await signIn(uLeg);
      const tokLeg = `${RUN_TAG}_leg_tok`;
      const legDevId = psql(`
        SELECT (public.upsert_device_registration('${uLeg.id}','android','${tokLeg}','Legacy','1.0','16',TRUE,TRUE,TRUE)).id;
      `).stdout;
      createdDeviceIds.push(legDevId);

      const recUnbound = await callFn("alarm-device-sync", sLeg.accessToken, {
        action: "reconcile_pending", device_id: legDevId, known_local_alarm_ids: [],
      });
      assert.equal(recUnbound.status, 403);
      assert.equal(recUnbound.json?.error?.code, "DEVICE_SESSION_BINDING_REQUIRED");

      const rotUnbound = await callFn("register-device", sLeg.accessToken, {
        action: "rotate_token", device_id: legDevId, fcm_token: `${RUN_TAG}_leg_rot`,
      });
      assert.equal(rotUnbound.status, 403);
      assert.equal(rotUnbound.json?.error?.code, "DEVICE_SESSION_BINDING_REQUIRED");

      // 0 revocation history -> register binds seamlessly in place!
      const bound = await callFn("register-device", sLeg.accessToken, {
        action: "register", platform: "android", fcm_token: tokLeg,
      });
      assert.equal(bound.status, 200);
      assert.equal(bound.json.device_id, legDevId);

      // Now revoke a second device -> add a second unbound legacy row -> stale session MUST fail FRESH_AUTH_REQUIRED!
      const sLeg2 = await signIn(uLeg);
      const tokLeg2 = `${RUN_TAG}_leg_tok2`;
      const legDev2 = psql(`
        SELECT (public.upsert_device_registration('${uLeg.id}','android','${tokLeg2}','Legacy2','1.0','16',FALSE,TRUE,TRUE)).id;
      `).stdout;
      createdDeviceIds.push(legDev2);
      const sRev = await signIn(uLeg);
      await callFn("register-device", sRev.accessToken, { action: "revoke", device_id: legDevId });

      const failBind = await callFn("register-device", sLeg2.accessToken, {
        action: "register", platform: "android", fcm_token: tokLeg2,
      });
      assert.equal(failBind.status, 403);
      assert.equal(failBind.json?.error?.code, "FRESH_AUTH_REQUIRED");

      await new Promise((r) => setTimeout(r, 1100));
      const sLegFresh = await signIn(uLeg);
      const okBind = await callFn("register-device", sLegFresh.accessToken, {
        action: "register", platform: "android", fcm_token: tokLeg2,
      });
      assert.equal(okBind.status, 200);
      assert.equal(okBind.json.device_id, legDev2);
    });

    // ------------------------------------------------------------------
    // 8. AMR (email/signup, recovery + updateUser) & JWT claim validation
    // ------------------------------------------------------------------
    await test("8. AMR policy (signup/recovery rejected for fresh auth) & JWT alg/iss/aud/exp/logout checks", async () => {
      // A. Signup PKCE works for initial device (0 history), rejected after revocation.
      const suEmail = `${RUN_TAG}_su@example.test`;
      const suPw = `R1Su!${crypto.randomBytes(10).toString("hex")}`;
      const pkceA = makePkce();
      const suRes = await fetch(`${BASE}/auth/v1/signup?redirect_to=${encodeURIComponent("uplift://auth-callback?flow=signup")}`, {
        method: "POST",
        headers: { apikey: ANON, "Content-Type": "application/json" },
        body: JSON.stringify({ email: suEmail, password: suPw, code_challenge: pkceA.challenge, code_challenge_method: "s256" }),
      });
      const suJson = await suRes.json();
      createdUserIds.push(suJson.id);
      const suLink = await waitForMailLink(suEmail);
      const suSess = await exchangePkce(suLink, pkceA.verifier);
      const suDev = await registerDev({ id: suJson.id }, suSess.accessToken, `${RUN_TAG}_su_d1`, true);
      assert.ok(suDev);

      // Simulate prior revocation (different session) -> signup AMR cannot mint new device!
      psql(`INSERT INTO public.device_revocation_events (user_id, device_id, revoked_session_id, reason, revoked_at) VALUES ('${suJson.id}', '${crypto.randomUUID()}', '${crypto.randomUUID()}', 'user_revoked', NOW() - INTERVAL '10 seconds');`);
      const suPostRev = await callFn("register-device", suSess.accessToken, {
        action: "register", platform: "android", fcm_token: `${RUN_TAG}_su_d2`,
      });
      assert.equal(suPostRev.status, 403);
      assert.equal(suPostRev.json?.error?.code, "FRESH_AUTH_REQUIRED");

      // B. Recovery PKCE rejected before & after updateUser(password); explicit password login accepted.
      const uRec = await createUser("rec");
      const pkceB = makePkce();
      await fetch(`${BASE}/auth/v1/recover?redirect_to=${encodeURIComponent("uplift://auth-callback?flow=recovery")}`, {
        method: "POST",
        headers: { apikey: ANON, "Content-Type": "application/json" },
        body: JSON.stringify({ email: uRec.email, code_challenge: pkceB.challenge, code_challenge_method: "s256" }),
      });
      const recLink = await waitForMailLink(uRec.email);
      const recSess = await exchangePkce(recLink, pkceB.verifier);
      psql(`INSERT INTO public.device_revocation_events (user_id, device_id, revoked_session_id, reason, revoked_at) VALUES ('${uRec.id}', '${crypto.randomUUID()}', '${crypto.randomUUID()}', 'user_revoked', NOW() - INTERVAL '10 seconds');`);
      const recBefore = await callFn("register-device", recSess.accessToken, {
        action: "register", platform: "android", fcm_token: `${RUN_TAG}_rec_1`,
      });
      assert.equal(recBefore.status, 403);
      assert.equal(recBefore.json?.error?.code, "FRESH_AUTH_REQUIRED");

      const newPw = `R1New!${crypto.randomBytes(10).toString("hex")}`;
      const updPw = await fetch(`${BASE}/auth/v1/user`, {
        method: "PUT",
        headers: { apikey: ANON, Authorization: `Bearer ${recSess.accessToken}`, "Content-Type": "application/json" },
        body: JSON.stringify({ password: newPw }),
      });
      assert.equal(updPw.status, 200);
      const recAfter = await callFn("register-device", recSess.accessToken, {
        action: "register", platform: "android", fcm_token: `${RUN_TAG}_rec_2`,
      });
      assert.equal(recAfter.status, 403);
      assert.equal(recAfter.json?.error?.code, "FRESH_AUTH_REQUIRED");

      uRec.password = newPw;
      const pwSess = await signIn(uRec);
      const pwReg = await callFn("register-device", pwSess.accessToken, {
        action: "register", platform: "android", fcm_token: `${RUN_TAG}_rec_ok`,
      });
      assert.equal(pwReg.status, 200);

      // C. Live malformed JSON JWTs (F6), bad ES256 sig, HS256 downgrade, and post-logout -> 401.
      // (Exhaustive ES256-signed single-claim tests live in stage6_jwt_verification_unit_test.ts.)
      const nowSec = Math.floor(Date.now() / 1000);
      const makeHs = async (overrides) => {
        const h = b64UrlEncode(Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })));
        const p = b64UrlEncode(Buffer.from(JSON.stringify({
          sub: uRec.id, role: "authenticated", aud: "authenticated",
          iss: `${BASE}/auth/v1`, session_id: pwSess.sessionId,
          iat: nowSec, exp: nowSec + 3600, ...overrides,
        })));
        const key = await crypto.webcrypto.subtle.importKey("raw", Buffer.from(JWT_SECRET), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
        const sig = b64UrlEncode(await crypto.webcrypto.subtle.sign("HMAC", key, Buffer.from(`${h}.${p}`)));
        return `${h}.${p}.${sig}`;
      };
      const arrHdr = b64UrlEncode(Buffer.from("[]"));
      const objPay = b64UrlEncode(Buffer.from("{}"));
      const arrPay = b64UrlEncode(Buffer.from("[]"));
      const numHdr = b64UrlEncode(Buffer.from("123"));
      const esHdr = b64UrlEncode(Buffer.from(JSON.stringify({ alg: "ES256", kid: "missing-kid", typ: "JWT" })));
      for (const [label, tok] of [
        ["bad_sig", mutateSig(pwSess.accessToken)],
        ["hs256", await makeHs({})],
        ["null_null_jwt", "bnVsbA.bnVsbA.eA"],
        ["array_header_jwt", `${arrHdr}.${objPay}.eA`],
        ["array_payload_jwt", `${esHdr}.${arrPay}.eA`],
        ["num_header_jwt", `${numHdr}.${objPay}.eA`],
      ]) {
        const r = await callFn("alarm-device-sync", tok, { action: "reconcile_pending", device_id: pwReg.json.device_id, known_local_alarm_ids: [] });
        assert.equal(r.status, 401, `${label}: expected 401, got ${r.status} ${r.text}`);
        // Either Edge Runtime returns { error: { code: "UNAUTHORIZED" } } or Kong gateway
        // short-circuits bad signatures with { code: 401, message: "Invalid JWT" }.
        const isEdgeUnauth = r.json?.error?.code === "UNAUTHORIZED";
        const isGatewayUnauth =
          (r.json?.code === 401 ||
            r.json?.code === "UNAUTHORIZED_ASYMMETRIC_JWT" ||
            r.json?.code === "UNAUTHORIZED_INVALID_JWT_FORMAT") &&
          /invalid jwt/i.test(String(r.json?.message ?? r.json?.msg ?? ""));
        assert.ok(isEdgeUnauth || isGatewayUnauth, `${label}: expected UNAUTHORIZED/Invalid JWT, got ${r.text}`);
      }
      await fetch(`${BASE}/auth/v1/logout?scope=local`, {
        method: "POST",
        headers: { apikey: ANON, Authorization: `Bearer ${pwSess.accessToken}` },
      });
      const postLo = await callFn("alarm-device-sync", pwSess.accessToken, { action: "reconcile_pending", device_id: pwReg.json.device_id, known_local_alarm_ids: [] });
      assert.equal(postLo.status, 401);
    });

    // ------------------------------------------------------------------
    // 9. Unauthorized direct RPC execution (anon & authenticated denied)
    // ------------------------------------------------------------------
    await test("9. Direct RPC execution denied for anon and authenticated", async () => {
      const sOut = await signIn(uOut);
      const rpcs = [
        ["assert_active_device_session_tx", { p_user_id: uOut.id, p_device_id: dev1Id, p_session_id: sOut.sessionId }],
        ["assert_device_management_session_tx", { p_user_id: uOut.id, p_session_id: sOut.sessionId }],
        ["register_device_v2_tx", { p_user_id: uOut.id, p_session_id: sOut.sessionId, p_platform: "android", p_fcm_token: "x" }],
        ["rotate_device_fcm_token_tx", { p_user_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id, p_new_fcm_token: "x" }],
        ["logout_revoke_device_tx", { p_user_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["revoke_device_registration_v2_tx", { p_user_id: uOut.id, p_caller_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["re_enroll_revoked_device_v2_tx", { p_user_id: uOut.id, p_caller_session_id: sOut.sessionId, p_device_id: dev1Id, p_auth_token_hash: "0".repeat(64), p_platform: "android", p_new_fcm_token: "x" }],
        ["reconcile_device_alarms_v2_tx", { p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["confirm_alarm_scheduled_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["report_alarm_scheduling_failed_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id, p_failure_reason: "local_scheduler_error" }],
        ["confirm_alarm_cancelled_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["record_alarm_lifecycle_event_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id, p_event_type: "triggered" }],
        ["record_alarm_missed_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
        ["confirm_migration_release_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_old_device_id: dev1Id }],
        ["set_primary_device_and_start_migration_v2_tx", { p_user_id: uOut.id, p_caller_session_id: sOut.sessionId, p_new_primary_device_id: dev1Id }],
        ["revoke_device_and_force_migrate_v2_tx", { p_user_id: uOut.id, p_caller_session_id: sOut.sessionId, p_revoked_device_id: dev1Id }],
        ["assert_session_not_revoked_tx", { p_user_id: uOut.id, p_session_id: sOut.sessionId }],
        ["retry_failed_alarm_schedule_v2_tx", { p_alarm_id: alarm1Id, p_recipient_id: uOut.id, p_session_id: sOut.sessionId, p_device_id: dev1Id }],
      ];
      for (const [fn, args] of rpcs) {
        for (const [role, tok] of [["anon", ANON], ["auth", sOut.accessToken]]) {
          const r = await fetch(`${BASE}/rest/v1/rpc/${fn}`, {
            method: "POST",
            headers: { apikey: ANON, Authorization: `Bearer ${tok}`, "Content-Type": "application/json" },
            body: JSON.stringify(args),
          });
          assert.ok(r.status === 401 || r.status === 403, `${fn} (${role}) must be denied, got ${r.status}`);
        }
      }
    });

    // ------------------------------------------------------------------
    // 10. Two-connection concurrency (zero deadlocks) + SQL rollback check
    // ------------------------------------------------------------------
    await test("10. Concurrent rotate_token vs revoke vs reconcile (0 deadlocks) & rollback safety", async () => {
      const uConc = await createUser("conc");
      const sC1 = await signIn(uConc);
      const sC2 = await signIn(uConc);
      const dC1 = await registerDev(uConc, sC1.accessToken, `${RUN_TAG}_c1`, true);
      await registerDev(uConc, sC2.accessToken, `${RUN_TAG}_c2`, false);

      const results = await Promise.all([
        callFn("register-device", sC1.accessToken, { action: "rotate_token", device_id: dC1, fcm_token: `${RUN_TAG}_c1_rotA` }),
        callFn("register-device", sC1.accessToken, { action: "rotate_token", device_id: dC1, fcm_token: `${RUN_TAG}_c1_rotB` }),
        callFn("alarm-device-sync", sC1.accessToken, { action: "reconcile_pending", device_id: dC1, known_local_alarm_ids: [] }),
        callFn("alarm-device-sync", sC2.accessToken, { action: "force_revoke_device_and_migrate", device_id: dC1 }),
      ]);
      for (const r of results) {
        assert.ok([200, 403, 409].includes(r.status), `Unexpected concurrent status ${r.status}: ${r.text}`);
        assert.ok(!r.text.includes("deadlock"), `Deadlock detected: ${r.text}`);
      }

      // Two-connection transactional rollback check: lock order clean & rollback leaves zero trace.
      const conn1 = openSession();
      const conn2 = openSession();
      try {
        await conn1.q("BEGIN;");
        const r1 = await conn1.q(`SELECT id FROM public.devices WHERE user_id='${uConc.id}' AND revoked_at IS NULL LIMIT 1 FOR NO KEY UPDATE;`);
        assert.ok(r1.o.length > 0);
        await conn2.q("BEGIN;");
        const r2 = await conn2.q(`SELECT public.reconcile_device_alarms_v2_tx('${uConc.id}', '${sC2.sessionId}', '${r1.o}', ARRAY[]::UUID[]);`);
        assert.ok(!r2.e.includes("deadlock"), `Unexpected error: ${r2.e}`);
        await conn2.q("ROLLBACK;");
        await conn1.q("ROLLBACK;");
      } finally {
        await Promise.all([conn1.close(), conn2.close()]);
      }
      assert.ok(sndDevId);
    });

    // ------------------------------------------------------------------
    // 11. F1: register & re_enroll NEVER hijack an existing active primary
    // ------------------------------------------------------------------
    await test("11. F1: primary-device hijack blocked on register (Branch A/B) and re_enroll + concurrent safety", async () => {
      const uF1 = await createUser("f1");
      const s1F1 = await signIn(uF1);
      const s2F1 = await signIn(uF1);
      const t1 = `${RUN_TAG}_f1_d1`;
      const t2 = `${RUN_TAG}_f1_d2`;
      const t3 = `${RUN_TAG}_f1_d3`;
      const tRev = `${RUN_TAG}_f1_drev`;
      const tRevNew = `${RUN_TAG}_f1_drev_new`;

      // First device becomes primary even when is_primary_alarm_device omitted.
      const d1Res = await callFn("register-device", s1F1.accessToken, {
        action: "register", platform: "android", fcm_token: t1,
      });
      assert.equal(d1Res.status, 200);
      assert.equal(d1Res.json.is_primary_alarm_device, true);
      const d1 = d1Res.json.device_id;

      // Second device requesting primary MUST stay false (Branch B).
      const d2Res = await callFn("register-device", s2F1.accessToken, {
        action: "register", platform: "android", fcm_token: t2, is_primary_alarm_device: true,
      });
      assert.equal(d2Res.status, 200);
      assert.equal(d2Res.json.is_primary_alarm_device, false);
      const d2 = d2Res.json.device_id;

      // Branch A stale-session hijack attempt MUST keep d2=false and d1=true!
      const hijackA = await callFn("register-device", s2F1.accessToken, {
        action: "register", platform: "android", fcm_token: t2, is_primary_alarm_device: true,
      });
      assert.equal(hijackA.status, 200);
      assert.equal(hijackA.json.is_primary_alarm_device, false);
      assert.equal(psql(`SELECT is_primary_alarm_device FROM public.devices WHERE id='${d1}';`).stdout, "t");

      // Re-enrolling a revoked device with is_primary_alarm_device=true while d1 is primary MUST stay false!
      const sRevF1 = await signIn(uF1);
      const dRev = await registerDev(uF1, sRevF1.accessToken, tRev, false);
      const rvRes = await callFn("register-device", sRevF1.accessToken, { action: "revoke", device_id: dRev });
      assert.equal(rvRes.status, 200);
      await new Promise((r) => setTimeout(r, 1100));
      const sFreshF1 = await signIn(uF1);
      const grF1 = await callFn("register-device", sFreshF1.accessToken, {
        action: "request_re_enrollment_auth", device_id: dRev, target_fcm_token: tRevNew,
      });
      assert.equal(grF1.status, 200);
      const reF1 = await callFn("register-device", sFreshF1.accessToken, {
        action: "re_enroll", device_id: dRev, re_enrollment_token: grF1.json.re_enrollment_token,
        platform: "android", fcm_token: tRevNew, is_primary_alarm_device: true,
      });
      assert.equal(reF1.status, 200, reF1.text);
      assert.equal(reF1.json.is_primary_alarm_device, false);
      assert.equal(psql(`SELECT is_primary_alarm_device FROM public.devices WHERE id='${d1}';`).stdout, "t");

      // Concurrent register(is_primary=true) vs explicit set_primary_device(d2) -> 0 deadlocks, 1 primary!
      const s3F1 = await signIn(uF1);
      const concF1 = await Promise.all([
        callFn("register-device", s3F1.accessToken, {
          action: "register", platform: "android", fcm_token: t3, is_primary_alarm_device: true,
        }),
        callFn("alarm-device-sync", sFreshF1.accessToken, {
          action: "set_primary_device", device_id: d2,
        }),
      ]);
      for (const r of concF1) {
        assert.ok([200, 403, 409].includes(r.status), `Unexpected F1 concurrent status ${r.status}: ${r.text}`);
        assert.ok(!r.text.includes("deadlock"));
      }
      assert.equal(psql(`SELECT COUNT(*) FROM public.devices WHERE user_id='${uF1.id}' AND revoked_at IS NULL AND is_primary_alarm_device=TRUE;`).stdout, "1");
    });

    // ------------------------------------------------------------------
    // 12. F2: Re-enrollment grant strictly bound to issuing session
    // ------------------------------------------------------------------
    await test("12. F2: cross-session re-enrollment grant redemption rejected without consuming grant", async () => {
      const uF2 = await createUser("f2");
      const sRev = await signIn(uF2);
      const dF2 = await registerDev(uF2, sRev.accessToken, `${RUN_TAG}_f2_d1`, true);
      assert.equal((await callFn("register-device", sRev.accessToken, { action: "revoke", device_id: dF2 })).status, 200);
      await new Promise((r) => setTimeout(r, 1100));

      const sIssuer = await signIn(uF2);
      const sOther = await signIn(uF2);
      const tNew = `${RUN_TAG}_f2_new`;
      const gr = await callFn("register-device", sIssuer.accessToken, {
        action: "request_re_enrollment_auth", device_id: dF2, target_fcm_token: tNew,
      });
      assert.equal(gr.status, 200);

      // Different untainted active session MUST fail 403 RE_ENROLLMENT_AUTH_INVALID.
      const stolen = await callFn("register-device", sOther.accessToken, {
        action: "re_enroll", device_id: dF2, re_enrollment_token: gr.json.re_enrollment_token,
        platform: "android", fcm_token: tNew,
      });
      assert.equal(stolen.status, 403);
      assert.equal(stolen.json?.error?.code, "RE_ENROLLMENT_AUTH_INVALID");
      assert.equal(psql(`SELECT revoked_at IS NOT NULL FROM public.devices WHERE id='${dF2}';`).stdout, "t");

      // Issuing session still redeems the unconsumed grant cleanly.
      const ok = await callFn("register-device", sIssuer.accessToken, {
        action: "re_enroll", device_id: dF2, re_enrollment_token: gr.json.re_enrollment_token,
        platform: "android", fcm_token: tNew,
      });
      assert.equal(ok.status, 200, ok.text);

      // Replay fails closed.
      const replay = await callFn("register-device", sIssuer.accessToken, {
        action: "re_enroll", device_id: dF2, re_enrollment_token: gr.json.re_enrollment_token,
        platform: "android", fcm_token: tNew,
      });
      assert.equal(replay.status, 403);
    });

    // ------------------------------------------------------------------
    // 13. F3 / D1: Revoked session blocked across remote-alarms, sleep-shield & alarm-permissions
    // ------------------------------------------------------------------
    await test("13. F3/D1: revoked session rejected across ALL Stage 6 endpoints + retry_failed device binding", async () => {
      const uF3 = await createUser("f3");
      const s1F3 = await signIn(uF3);
      const s2F3 = await signIn(uF3);
      const d1F3 = await registerDev(uF3, s1F3.accessToken, `${RUN_TAG}_f3_d1`, true);
      await registerDev(uF3, s2F3.accessToken, `${RUN_TAG}_f3_d2`, false);

      // Revoke d1F3 so s1F3 is permanently tainted in device_revocation_events.
      assert.equal((await callFn("register-device", s1F3.accessToken, { action: "revoke", device_id: d1F3 })).status, 200);

      for (const payload of [
        { action: "create", recipient_user_id: uSnd.id, scheduled_at: futureIso(120), timezone_id: "UTC" },
        { action: "cancel", alarm_id: alarm1Id },
        { action: "retry_failed", alarm_id: alarm1Id, device_id: d1F3 },
        { action: "list" },
        { action: "list_sender_page", mode: "base" },
        { action: "get", alarm_id: alarm1Id },
        { action: "timeline", alarm_id: alarm1Id },
      ]) {
        const r = await callFn("remote-alarms", s1F3.accessToken, payload);
        assert.equal(r.status, 403, `revoked remote-alarms.${payload.action}: expected 403, got ${r.status} ${r.text}`);
        assert.equal(r.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");
      }

      for (const payload of [
        { action: "get" },
        { action: "list_devices" },
        { action: "update_settings", remote_alarms_enabled: true, daily_limit: 5, minimum_interval_minutes: 10, max_days_ahead: 7, follow_up_enabled: false, confirmation_method: "maths" },
        { action: "upsert_quiet_window", start_time: "22:00", end_time: "06:00", days_of_week: [1] },
        { action: "delete_quiet_window", window_id: crypto.randomUUID() },
      ]) {
        const r = await callFn("sleep-shield", s1F3.accessToken, payload);
        assert.equal(r.status, 403, `revoked sleep-shield.${payload.action}: expected 403, got ${r.status} ${r.text}`);
        assert.equal(r.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");
      }

      for (const payload of [
        { action: "list_trusted_contacts" },
        { action: "grant_or_update", sender_user_id: uSnd.id, enabled: true },
        { action: "revoke", sender_user_id: uSnd.id },
        { action: "check_eligibility", recipient_user_id: uSnd.id },
      ]) {
        const r = await callFn("alarm-permissions", s1F3.accessToken, payload);
        assert.equal(r.status, 403, `revoked alarm-permissions.${payload.action}: expected 403, got ${r.status} ${r.text}`);
        assert.equal(r.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");
      }

      // Active untainted sibling session s2F3 MUST still succeed on user-level actions!
      assert.equal((await callFn("remote-alarms", s2F3.accessToken, { action: "list" })).status, 200);
      assert.equal((await callFn("sleep-shield", s2F3.accessToken, { action: "get" })).status, 200);
      assert.equal((await callFn("alarm-permissions", s2F3.accessToken, { action: "list_trusted_contacts" })).status, 200);

      // Cross-device retry_failed check: s2F3 cannot invoke retry_failed using d1F3.
      const crossRetry = await callFn("remote-alarms", s2F3.accessToken, {
        action: "retry_failed", alarm_id: alarm1Id, device_id: d1F3,
      });
      assert.equal(crossRetry.status, 403);
    });

    // ------------------------------------------------------------------
    // 14. F4: Cross-user token rebind preserves existing revocation_reason
    // ------------------------------------------------------------------
    await test("14. F4: cross-user token rebind preserves existing 'user_revoked' reason", async () => {
      const uA4 = await createUser("f4a");
      const uB4 = await createUser("f4b");
      const sA4 = await signIn(uA4);
      const sB4 = await signIn(uB4);
      const sharedTok = `${RUN_TAG}_f4_shared`;
      const dA4 = await registerDev(uA4, sA4.accessToken, sharedTok, true);
      assert.equal((await callFn("register-device", sA4.accessToken, { action: "revoke", device_id: dA4 })).status, 200);
      assert.equal(psql(`SELECT revocation_reason FROM public.devices WHERE id='${dA4}';`).stdout, "user_revoked");

      // User B claims the same token -> dA4.revocation_reason MUST remain 'user_revoked'.
      const regB = await callFn("register-device", sB4.accessToken, {
        action: "register", platform: "android", fcm_token: sharedTok,
      });
      assert.equal(regB.status, 200, regB.text);
      assert.equal(psql(`SELECT revocation_reason FROM public.devices WHERE id='${dA4}';`).stdout, "user_revoked");
    });

    // ------------------------------------------------------------------
    // 15. F5: Concurrent retry_failed vs force_revoke & normalized L1 token trim
    // ------------------------------------------------------------------
    await test("15. F5: concurrent retry_failed vs force_revoke (0 deadlocks, real L3->L6) + trimmed revoke token", async () => {
      const uF5 = await createUser("f5");
      const s1F5 = await signIn(uF5);
      const s2F5 = await signIn(uF5);
      const tokF5 = `${RUN_TAG}_f5_trim`;
      const d1F5 = await registerDev(uF5, s1F5.accessToken, tokF5, true);
      await registerDev(uF5, s2F5.accessToken, `${RUN_TAG}_f5_d2`, false);

      // Seed uF5's own Circle, Sleep Shield settings, and permission for uSnd.
      const cF5 = await adminReq("/rest/v1/rpc/create_circle_tx", {
        method: "POST",
        body: JSON.stringify({ p_owner_id: uF5.id, p_name: `R1F5 ${RUN_TAG}`, p_description: "test", p_idempotency_key: `r1-f5-${RUN_TAG}` }),
      });
      assert.equal(cF5.status, 200, `F5 create_circle_tx failed: ${cF5.status} ${cF5.text}`);
      createdCircleIds.push(cF5.json.id);
      const memF5 = await adminReq("/rest/v1/circle_members", {
        method: "POST",
        body: JSON.stringify({ circle_id: cF5.json.id, user_id: uSnd.id, role: "member" }),
      });
      assert.ok(memF5.status >= 200 && memF5.status < 300, `F5 circle_members insert failed: ${memF5.status}`);
      const setF5 = await adminReq(`/rest/v1/remote_alarm_settings?user_id=eq.${uF5.id}`, {
        method: "PATCH",
        body: JSON.stringify({ remote_alarms_enabled: true, daily_limit: 50, minimum_interval_minutes: 0, max_days_ahead: 14 }),
      });
      assert.ok(setF5.status >= 200 && setF5.status < 300, `F5 settings patch failed: ${setF5.status}`);
      const permF5 = await adminReq("/rest/v1/rpc/upsert_alarm_permission_tx", {
        method: "POST",
        body: JSON.stringify({
          p_recipient_id: uF5.id,
          p_sender_id: uSnd.id,
          p_enabled: true,
          p_daily_limit_override: 50,
          p_minimum_interval_override: 0,
          p_max_days_ahead_override: 14,
        }),
      });
      assert.equal(permF5.status, 200, `F5 upsert_alarm_permission_tx failed: ${permF5.status} ${permF5.text}`);

      // Create two alarms owned by uF5 targeting d1F5 and transition both to scheduling_failed/exact_alarm_denied.
      const createFailedAlarm = async (label, minutesAhead) => {
        const created = await callFn("remote-alarms", sndSess.accessToken, {
          action: "create",
          recipient_user_id: uF5.id,
          scheduled_at: futureIso(minutesAhead),
          timezone_id: "UTC",
          label,
        });
        assert.equal(created.status, 201, `F5 create alarm ${label} failed: ${created.status} ${created.text}`);
        const alarmId = created.json.alarm_id;
        createdAlarmIds.push(alarmId);

        const failedRep = await callFn("alarm-device-sync", s1F5.accessToken, {
          action: "report_scheduling_failed",
          alarm_id: alarmId,
          device_id: d1F5,
          failure_reason: "exact_alarm_denied",
        });
        assert.equal(failedRep.status, 200, `F5 report_scheduling_failed ${label} failed: ${failedRep.status} ${failedRep.text}`);

        const stateRow = psql(`SELECT status || '|' || COALESCE(failure_reason,'') || '|' || COALESCE(target_device_id::TEXT,'') FROM public.alarms WHERE id='${alarmId}';`).stdout;
        assert.equal(stateRow, `scheduling_failed|exact_alarm_denied|${d1F5}`, `Unexpected pre-race state for ${label}: ${stateRow}`);
        return alarmId;
      };

      const alF5Warm = await createFailedAlarm("F5Warm", 240);
      const alF5Race = await createFailedAlarm("F5Race", 300);

      // Prove positive reachability of retry_failed_alarm_schedule_v2_tx (L3 -> L6) on uF5's own alarm first.
      const warmRetry = await callFn("remote-alarms", s1F5.accessToken, {
        action: "retry_failed",
        alarm_id: alF5Warm,
        device_id: d1F5,
      });
      assert.equal(warmRetry.status, 200, `F5 warm retry_failed failed: ${warmRetry.status} ${warmRetry.text}`);
      assert.equal(warmRetry.json?.status, "pending_device");

      // Race retry_failed on alF5Race (s1F5 + d1F5) vs force_revoke_device_and_migrate on d1F5 (s2F5).
      const [retryRes, revokeRes] = await Promise.all([
        callFn("remote-alarms", s1F5.accessToken, { action: "retry_failed", alarm_id: alF5Race, device_id: d1F5 }),
        callFn("alarm-device-sync", s2F5.accessToken, { action: "force_revoke_device_and_migrate", device_id: d1F5 }),
      ]);
      assert.equal(revokeRes.status, 200, `F5 force_revoke failed: ${revokeRes.status} ${revokeRes.text}`);
      assert.ok(!retryRes.text.includes("deadlock"), `Deadlock in retry_failed: ${retryRes.text}`);
      assert.ok(!revokeRes.text.includes("deadlock"), `Deadlock in force_revoke: ${revokeRes.text}`);
      assert.notEqual(retryRes.json?.error?.code, "ALARM_NOT_FOUND", "retry_failed must never hit ALARM_NOT_FOUND on uF5's alarm");
      assert.ok(
        retryRes.status === 200 || retryRes.status === 403,
        `F5 retry_failed must return strictly 200 or 403 (never 404/409), got ${retryRes.status}: ${retryRes.text}`,
      );

      // Verify post-race device revocation + immutable history invariants.
      const devState = psql(`SELECT (revoked_at IS NOT NULL)::TEXT || '|' || COALESCE(revocation_reason,'') || '|' || is_primary_alarm_device::TEXT FROM public.devices WHERE id='${d1F5}';`).stdout;
      assert.equal(devState, "true|user_revoked|false", `Unexpected post-race device state: ${devState}`);
      const revEvCount = psql(`SELECT COUNT(*) FROM public.device_revocation_events WHERE user_id='${uF5.id}' AND device_id='${d1F5}' AND revoked_session_id='${s1F5.sessionId}';`).stdout;
      assert.equal(revEvCount, "1", "Expected exactly 1 immutable revocation event for s1F5");

      // Verify alF5Warm (which was pending_device on d1F5) was cancelled by force_revoke (no other primary).
      const warmPost = psql(`SELECT status FROM public.alarms WHERE id='${alF5Warm}';`).stdout;
      assert.equal(warmPost, "cancel_requested", `Expected alF5Warm cancel_requested, got ${warmPost}`);

      // Verify exact post-race state invariant for alF5Race matching the linearizable outcome.
      const racePostRaw = psql(`SELECT status || '|' || COALESCE(failure_reason,'') || '|' || state_version::TEXT FROM public.alarms WHERE id='${alF5Race}';`).stdout;
      const [raceStatus, raceReason, raceVersionStr] = racePostRaw.split("|");
      const raceVersion = Number(raceVersionStr);
      if (retryRes.status === 200) {
        assert.equal(retryRes.json?.status, "pending_device");
        // Either retry committed before force_revoke (cancel_requested, v>=4) OR
        // retry passed the documented non-locking READ COMMITTED device check before
        // force_revoke committed and applied after (pending_device, v>=3).
        assert.ok(
          (raceStatus === "cancel_requested" && raceVersion >= 4) ||
            (raceStatus === "pending_device" && raceVersion >= 3),
          `Unexpected post-race alF5Race state after retry=200: ${racePostRaw}`,
        );
      } else {
        assert.equal(retryRes.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");
        assert.equal(raceStatus, "scheduling_failed", `Expected alF5Race scheduling_failed after retry=403, got ${racePostRaw}`);
        assert.equal(raceReason, "exact_alarm_denied");
      }

      // Post-race retry_failed from revoked s1F5 MUST fail closed with 403 DEVICE_REVOKED_OR_INVALID.
      const postRaceRetry = await callFn("remote-alarms", s1F5.accessToken, {
        action: "retry_failed",
        alarm_id: alF5Race,
        device_id: d1F5,
      });
      assert.equal(postRaceRetry.status, 403, `Expected post-race retry_failed 403, got ${postRaceRetry.status} ${postRaceRetry.text}`);
      assert.equal(postRaceRetry.json?.error?.code, "DEVICE_REVOKED_OR_INVALID");
      console.log(`  [F5 race outcome] retry_status=${retryRes.status}, alF5Race_post=${racePostRaw}`);

      // Whitespace-padded token revoke via SQL matches normalized token.
      const s3F5 = await signIn(uF5);
      const padTok = `${RUN_TAG}_f5_pad`;
      await registerDev(uF5, s3F5.accessToken, padTok, false);
      const revCnt = psql(`SELECT public.revoke_device_registration('${uF5.id}', NULL, '  ${padTok}  ');`).stdout;
      assert.equal(revCnt, "1");
    });

    // ------------------------------------------------------------------
    // 16. F9: register-device auth-before-parse, Content-Type, 16KB, allowlists
    // ------------------------------------------------------------------
    await test("16. F9: register-device enforces 401-before-parse, 415, 413, 400 JSON & all-action allowlists", async () => {
      // Unauthenticated malformed JSON MUST return 401 (auth before body parse).
      const unauthBad = await callFn("register-device", undefined, undefined, { contentType: "text/plain", rawBody: "{bad" });
      assert.equal(unauthBad.status, 401);

      const uF9 = await createUser("f9");
      const sF9 = await signIn(uF9);
      const badCt = await callFn("register-device", sF9.accessToken, undefined, { contentType: "text/plain", rawBody: "{}" });
      assert.equal(badCt.status, 415);
      const big = await callFn("register-device", sF9.accessToken, undefined, { rawBody: JSON.stringify({ pad: "x".repeat(17_000) }) });
      assert.equal(big.status, 413);
      const badJson = await callFn("register-device", sF9.accessToken, undefined, { rawBody: "{bad" });
      assert.equal(badJson.status, 400);
      const arrJson = await callFn("register-device", sF9.accessToken, undefined, { rawBody: "[]" });
      assert.equal(arrJson.status, 400);

      for (const payload of [
        { action: "request_re_enrollment_auth", device_id: crypto.randomUUID(), target_fcm_token: "t", extra: 1 },
        { action: "re_enroll", device_id: crypto.randomUUID(), re_enrollment_token: "0".repeat(64), platform: "android", fcm_token: "t", extra: 1 },
        { action: "rotate_token", device_id: crypto.randomUUID(), fcm_token: "t", extra: 1 },
        { action: "logout_revoke", device_id: crypto.randomUUID(), extra: 1 },
        { action: "revoke", device_id: crypto.randomUUID(), extra: 1 },
        { action: "register", platform: "android", fcm_token: "t", extra: 1 },
      ]) {
        const r = await callFn("register-device", sF9.accessToken, payload);
        assert.equal(r.status, 400, `register-device.${payload.action} unexpected key: expected 400, got ${r.status}`);
      }
    });
  } finally {
    // B1: Never disable triggers or issue raw DELETEs against immutable tables.
    // Clean only legally deletable non-immutable artifacts; destroy `uplift-test` wholesale.
    if (createdCircleIds.length > 0) {
      psql(`DELETE FROM public.circles WHERE id IN (${createdCircleIds.map((i) => `'${i}'`).join(",")});`);
    }
    if (createdUserIds.length > 0) {
      const uSql = createdUserIds.map((i) => `'${i}'`).join(",");
      psql(`
        DELETE FROM public.device_re_enrollment_authorizations WHERE user_id IN (${uSql});
        DELETE FROM public.security_audit_events WHERE actor_user_id IN (${uSql}) OR target_user_id IN (${uSql});
      `);
    }
    if (mailIdsToClean.length > 0) {
      await fetch(`${MAILPIT}/api/v1/messages`, {
        method: "DELETE",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ IDs: mailIdsToClean }),
      }).catch(() => {});
    }
    const uList = createdUserIds.length ? createdUserIds.map((i) => `'${i}'`).join(",") : "'00000000-0000-0000-0000-000000000000'";
    const rem = psql(`
      SELECT jsonb_build_object(
        'suite_reenroll_auths', (SELECT COUNT(*) FROM public.device_re_enrollment_authorizations WHERE user_id IN (${uList})),
        'suite_immutable_revocation_events_retained', (SELECT COUNT(*) FROM public.device_revocation_events WHERE user_id IN (${uList})),
        'suite_immutable_alarms_retained', (SELECT COUNT(*) FROM public.alarms WHERE recipient_user_id IN (${uList}) OR requested_by_user_id IN (${uList}))
      );
    `).stdout;
    console.log("CLEANUP_VERIFY:", rem);
  }

  console.log(`\nSUMMARY: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

main().catch((err) => {
  console.error("FATAL:", err);
  process.exit(1);
});

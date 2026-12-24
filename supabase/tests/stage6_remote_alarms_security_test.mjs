/**
 * Uplift Stage 6 — Subphase 2.E: Backend Security, Idempotency, Concurrency &
 * Log/Response Leakage Regression Suite
 *
 * Covers:
 * A. Idempotency concurrency (same/cross-recipient, different keys/senders/hashes, null-hash RPC)
 * B. Cancellation vs migration races (set_primary_device, confirm_migration_release)
 * C. Block vs permission grant races
 * D. Device revoke vs reconciliation races
 * E. Live failure-path HTTP response & Edge Runtime log leakage audit
 *
 * Uses mock FCM only. Cleans up all ephemeral test users/rows in `finally` (no DB reset).
 */

import assert from "node:assert/strict";
import { execSync } from "node:child_process";
import fs from "node:fs";

function loadLocalEnv() {
  const raw = execSync("npx --yes supabase@3.7.0 status -o env", { encoding: "utf8" });
  const env = {};
  for (const line of raw.split(/\r?\n/)) {
    const match = line.match(/^([A-Z0-9_]+)="?(.*?)"?$/);
    if (match) env[match[1]] = match[2];
  }
  const url = env.API_URL ?? "http://127.0.0.1:54321";
  const anonKey = env.ANON_KEY ?? env.PUBLISHABLE_KEY;
  const serviceKey = env.SERVICE_ROLE_KEY ?? env.SECRET_KEY;
  assert.ok(anonKey, "Missing local ANON_KEY/PUBLISHABLE_KEY");
  assert.ok(serviceKey, "Missing local SERVICE_ROLE_KEY/SECRET_KEY");
  return { url, anonKey, serviceKey };
}

const { url: SUPABASE_URL, anonKey: ANON_KEY, serviceKey: SERVICE_ROLE_KEY } = loadLocalEnv();
const runTag = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;
const SECRET_LABEL = `TopSecretLabelXYZ987_${runTag}`;
const createdUserIds = [];
const createdAlarmIds = [];
const createdCircleIds = [];

async function adminRequest(reqPath, init = {}) {
  const res = await fetch(`${SUPABASE_URL}${reqPath}`, {
    ...init,
    headers: {
      apikey: SERVICE_ROLE_KEY,
      Authorization: `Bearer ${SERVICE_ROLE_KEY}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    // non-JSON
  }
  return { status: res.status, json, text };
}

async function createConfirmedUser(label) {
  const email = `s62e_${label}_${runTag}@example.test`;
  const password = "TestPass123!";
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: `S62E ${label}` },
    }),
  });
  assert.equal(created.status, 200, `create user ${label} failed: ${created.text}`);
  createdUserIds.push(created.json.id);

  const login = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=password`, {
    method: "POST",
    headers: { apikey: ANON_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });
  const session = await login.json();
  assert.equal(login.status, 200, `login ${label} failed`);
  return { id: created.json.id, token: session.access_token };
}

async function callFn(name, token, body, opts = {}) {
  const headers = { ...(opts.headers ?? {}) };
  if (token !== undefined) headers.Authorization = `Bearer ${token}`;
  if (!opts.omitContentType) headers["Content-Type"] = opts.contentType ?? "application/json";
  const res = await fetch(`${SUPABASE_URL}/functions/v1/${name}`, {
    method: opts.method ?? "POST",
    headers,
    body: opts.rawBody !== undefined
      ? opts.rawBody
      : (opts.method === "GET" || opts.method === "OPTIONS" ? undefined : JSON.stringify(body ?? {})),
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    // non-JSON
  }
  return { status: res.status, json, text };
}

async function rpcService(fn, args) {
  return await adminRequest(`/rest/v1/rpc/${fn}`, {
    method: "POST",
    body: JSON.stringify(args),
  });
}

async function registerDevice(userId, tag, isPrimary = true) {
  const res = await rpcService("upsert_device_registration", {
    p_user_id: userId,
    p_platform: "android",
    p_fcm_token: `s62e_tok_${tag}_${runTag}`,
    p_device_name: `S62E ${tag}`,
    p_is_primary_alarm_device: isPrimary,
    p_notifications_enabled: true,
    p_exact_alarm_available: true,
  });
  assert.ok(res.status >= 200 && res.status < 300, `registerDevice failed: ${res.text}`);
  return res.json;
}

async function relaxSettings(userId) {
  const res = await adminRequest(`/rest/v1/remote_alarm_settings?user_id=eq.${userId}`, {
    method: "PATCH",
    body: JSON.stringify({
      remote_alarms_enabled: true,
      daily_limit: 20,
      minimum_interval_minutes: 0,
      max_days_ahead: 14,
    }),
  });
  assert.ok(res.status >= 200 && res.status < 300, `relaxSettings failed: ${res.text}`);
}

async function createCircle(ownerId, tag) {
  const res = await rpcService("create_circle_tx", {
    p_owner_id: ownerId,
    p_name: `S62E ${tag} ${runTag}`,
    p_description: "test",
    p_idempotency_key: `s62e-c-${tag}-${runTag}`,
  });
  assert.ok(res.status >= 200 && res.status < 300, `createCircle failed: ${res.text}`);
  createdCircleIds.push(res.json.id);
  return res.json.id;
}

async function addMember(circleId, userId) {
  const res = await adminRequest("/rest/v1/circle_members", {
    method: "POST",
    body: JSON.stringify({ circle_id: circleId, user_id: userId, role: "member" }),
  });
  assert.ok(res.status >= 200 && res.status < 300, `addMember failed: ${res.text}`);
}

async function grantPermission(recipId, senderId) {
  const res = await rpcService("upsert_alarm_permission_tx", {
    p_recipient_id: recipId,
    p_sender_id: senderId,
    p_enabled: true,
    p_daily_limit_override: 20,
    p_minimum_interval_override: 0,
    p_max_days_ahead_override: 14,
  });
  assert.ok(res.status >= 200 && res.status < 300, `grantPermission failed: ${res.text}`);
}

function futureIso(minutes) {
  return new Date(Date.now() + minutes * 60_000).toISOString();
}

async function timedCall(fn) {
  const startMs = performance.now();
  const res = await fn();
  const endMs = performance.now();
  return { res, startMs, endMs };
}

function didOverlap(a, b) {
  return Math.max(a.startMs, b.startMs) < Math.min(a.endMs, b.endMs);
}

function assertNoLeakage(text, label, extraSecrets = []) {
  for (const forbidden of [
    "s62e_tok_",
    "BEGIN PRIVATE KEY",
    "private_key",
    "access_token",
    "claim_token",
    "fcm_token",
    "SERVICE_ROLE",
    "P0001",
    "ERROR:",
    "violates",
    "constraint",
    ...extraSecrets,
  ]) {
    assert.ok(!text.includes(forbidden), `${label} leaked '${forbidden}': ${text}`);
  }
}

/**
 * Edge Runtime server logs intentionally record sanitized structured SQLSTATE codes
 * (`[Error] <handler>_error { code: "P0001" }`). Public HTTP responses remain strictly
 * checked against `P0001` via `assertNoLeakage`. In server logs, verify zero secrets,
 * tokens, labels, device IDs, or raw SQL messages, and verify any `P0001` occurrence
 * appears strictly in that sanitized structured `{ code: "P0001" }` form.
 */
function assertNoServerLogLeakage(text, label, extraSecrets = []) {
  // Strip Deno ANSI color escapes (e.g., \x1b[32m"P0001"\x1b[39m) before scanning.
  // deno-lint-ignore no-control-regex
  const plain = text.replace(/\x1b\[[0-9;]*m/g, "");
  for (const forbidden of [
    "s62e_tok_",
    "BEGIN PRIVATE KEY",
    "private_key",
    "access_token",
    "claim_token",
    "fcm_token",
    "SERVICE_ROLE",
    "ERROR:",
    "violates",
    "constraint",
    ...extraSecrets,
  ]) {
    assert.ok(!plain.includes(forbidden), `${label} leaked '${forbidden}': ${plain}`);
  }
  const structuredP0001Re = /\[Error\]\s+[a-z0-9_]+\s+\{\s*code:\s*"P0001"\s*\}/g;
  const structuredMatches = plain.match(structuredP0001Re) ?? [];
  const stripped = plain.replace(structuredP0001Re, "");
  assert.ok(
    !stripped.includes("P0001"),
    `${label} contained unstructured 'P0001' outside sanitized { code: "P0001" } logs`,
  );
  return structuredMatches.length;
}

async function cleanup() {
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/security_audit_events?or=(actor_user_id.eq.${uid},target_user_id.eq.${uid})`, { method: "DELETE" });
    await adminRequest(`/rest/v1/idempotency_keys?user_id=eq.${uid}`, { method: "DELETE" });
  }
  for (const aid of createdAlarmIds) {
    await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${aid}`, { method: "DELETE" });
    await adminRequest(`/rest/v1/alarm_events?alarm_id=eq.${aid}`, { method: "DELETE" });
    await adminRequest(`/rest/v1/alarm_followups?alarm_id=eq.${aid}`, { method: "DELETE" });
    await adminRequest(`/rest/v1/alarms?id=eq.${aid}`, { method: "DELETE" });
  }
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/alarms?or=(recipient_user_id.eq.${uid},requested_by_user_id.eq.${uid})`, { method: "DELETE" });
  }
  for (const cid of createdCircleIds) {
    await adminRequest(`/rest/v1/circles?id=eq.${cid}`, { method: "DELETE" });
  }
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/circles?owner_user_id=eq.${uid}`, { method: "DELETE" });
  }
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/devices?user_id=eq.${uid}`, { method: "DELETE" });
  }
  for (const uid of createdUserIds) {
    await adminRequest(`/auth/v1/admin/users/${uid}`, { method: "DELETE" });
  }

  let remAlarms = 0;
  let remCircles = 0;
  let remDevices = 0;
  let remIdem = 0;
  for (const uid of createdUserIds) {
    const a = await adminRequest(`/rest/v1/alarms?or=(recipient_user_id.eq.${uid},requested_by_user_id.eq.${uid})&select=id`);
    if (Array.isArray(a.json)) remAlarms += a.json.length;
    const c = await adminRequest(`/rest/v1/circles?owner_user_id=eq.${uid}&select=id`);
    if (Array.isArray(c.json)) remCircles += c.json.length;
    const d = await adminRequest(`/rest/v1/devices?user_id=eq.${uid}&select=id`);
    if (Array.isArray(d.json)) remDevices += d.json.length;
    const ik = await adminRequest(`/rest/v1/idempotency_keys?user_id=eq.${uid}&select=idempotency_key`);
    if (Array.isArray(ik.json)) remIdem += ik.json.length;
  }
  assert.equal(remAlarms, 0, `cleanup left ${remAlarms} alarms`);
  assert.equal(remCircles, 0, `cleanup left ${remCircles} circles`);
  assert.equal(remDevices, 0, `cleanup left ${remDevices} devices`);
  assert.equal(remIdem, 0, `cleanup left ${remIdem} idempotency_keys`);
  console.log(`CLEANUP: verified 0 remaining ephemeral alarms/circles/devices/idempotency_keys (users=${createdUserIds.length})`);
}

async function main() {
  let passed = 0;
  try {
    const s1 = await createConfirmedUser("s1");
    const s2 = await createConfirmedUser("s2");
    const rA = await createConfirmedUser("rA");
    const rB = await createConfirmedUser("rB");
    const out = await createConfirmedUser("out");

    for (const u of [rA, rB]) await relaxSettings(u.id);

    const s1Dev = await registerDevice(s1.id, "s1", true);
    const rADev1 = await registerDevice(rA.id, "rA1", true);
    const rADev2 = await registerDevice(rA.id, "rA2", false);
    const rBDev1 = await registerDevice(rB.id, "rB1", true);
    await registerDevice(out.id, "out", true);

    const cA = await createCircle(rA.id, "cA");
    await addMember(cA, s1.id);
    await addMember(cA, s2.id);
    const cB = await createCircle(rB.id, "cB");
    await addMember(cB, s1.id);

    await grantPermission(rA.id, s1.id);
    await grantPermission(rA.id, s2.id);
    await grantPermission(rB.id, s1.id);

    // ------------------------------------------------------------------
    // A. Idempotency concurrency (5 subcases)
    // ------------------------------------------------------------------
    const schedA = futureIso(120);
    const keySame = `s62e_same_${runTag}`;
    const sameRes = await Promise.all(
      Array.from({ length: 6 }, () =>
        callFn("remote-alarms", s1.token, {
          action: "create",
          recipient_user_id: rA.id,
          scheduled_at: schedA,
          timezone_id: "UTC",
          label: "Idem Same",
          idempotency_key: keySame,
        }),
      ),
    );
    const created201 = sameRes.filter((r) => r.status === 201);
    const replayed200 = sameRes.filter((r) => r.status === 200 && r.json?.replayed === true);
    assert.equal(created201.length, 1, `expected 1x 201, got ${sameRes.map((r) => r.status)}`);
    assert.equal(replayed200.length, 5, `expected 5x 200 replayed, got ${sameRes.map((r) => r.status)}`);
    const canonSameId = created201[0].json.alarm_id;
    createdAlarmIds.push(canonSameId);
    assert.ok(sameRes.every((r) => r.json.alarm_id === canonSameId));

    // A2. Cross-recipient same sender + same key (HTTP race + direct SQL null-hash defense-in-depth).
    const keyCross = `s62e_cross_${runTag}`;
    const schedCross = futureIso(180);
    const crossHttp = await Promise.all([
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross A", idempotency_key: keyCross }),
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rB.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross B", idempotency_key: keyCross }),
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross A", idempotency_key: keyCross }),
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rB.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross B", idempotency_key: keyCross }),
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross A", idempotency_key: keyCross }),
      callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rB.id, scheduled_at: schedCross, timezone_id: "UTC", label: "Cross B", idempotency_key: keyCross }),
    ]);
    const crossCreated = crossHttp.filter((r) => r.status === 201);
    const crossReplayed = crossHttp.filter((r) => r.status === 200 && r.json?.replayed === true);
    const crossConflicts = crossHttp.filter((r) => r.status === 409 && r.json?.error?.code === "IDEMPOTENCY_CONFLICT");
    assert.equal(crossCreated.length, 1, `cross-recipient must create strictly 1 alarm, got ${crossHttp.map((r) => `${r.status}:${r.json?.error?.code ?? ""}`)}`);
    assert.equal(crossReplayed.length, 2, `winning recipient's 2 retries must replay`);
    assert.equal(crossConflicts.length, 3, `losing recipient's 3 calls must fail 409 IDEMPOTENCY_CONFLICT`);
    const crossCanonId = crossCreated[0].json.alarm_id;
    createdAlarmIds.push(crossCanonId);

    const dbCrossAlarms = await adminRequest(`/rest/v1/alarms?requested_by_user_id=eq.${s1.id}&idempotency_key=eq.${keyCross}&select=id,recipient_user_id`);
    assert.equal(dbCrossAlarms.json.length, 1, "DB must hold strictly 1 alarm row for cross-recipient key");
    assert.equal(dbCrossAlarms.json[0].id, crossCanonId);

    const dbIdemRow = await adminRequest(`/rest/v1/idempotency_keys?user_id=eq.${s1.id}&idempotency_key=eq.${keyCross}&select=response_body`);
    assert.equal(dbIdemRow.json.length, 1);
    assert.equal(dbIdemRow.json[0].response_body.alarm_id, crossCanonId, "idempotency_keys must never be overwritten");

    // Direct SQL RPC null-hash cross-recipient defense-in-depth.
    const keyNullHash = `s62e_nullh_${runTag}`;
    const sqlCross = await Promise.all(
      [rA.id, rB.id, rA.id, rB.id].map((recId) =>
        rpcService("request_remote_alarm_tx", {
          p_sender_id: s1.id, p_recipient_id: recId, p_scheduled_at: futureIso(240),
          p_timezone_id: "UTC", p_label: "NullHash", p_circle_id: null,
          p_repeat_rule: null, p_idempotency_key: keyNullHash, p_request_hash: null,
        }),
      ),
    );
    const sqlOk = sqlCross.filter((r) => r.status >= 200 && r.status < 300);
    const sqlConflict = sqlCross.filter((r) => r.text.includes("IDEMPOTENCY_CONFLICT"));
    assert.equal(sqlOk.length, 2, `expected 1 create + 1 replay for winning recipient, got ${sqlCross.map((r) => r.status)}`);
    assert.equal(sqlConflict.length, 2, `expected 2 IDEMPOTENCY_CONFLICT even with null hash`);
    createdAlarmIds.push(sqlOk[0].json.alarm_id);

    // A3. Same sender, different keys (concurrent) -> both created independently.
    const dkKey1 = `s62e_dk1_${runTag}`;
    const dkKey2 = `s62e_dk2_${runTag}`;
    const [dk1Timed, dk2Timed] = await Promise.all([
      timedCall(() => callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(300), timezone_id: "UTC", idempotency_key: dkKey1 })),
      timedCall(() => callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(360), timezone_id: "UTC", idempotency_key: dkKey2 })),
    ]);
    const dk1 = dk1Timed.res;
    const dk2 = dk2Timed.res;
    const a3Overlapped = didOverlap(dk1Timed, dk2Timed);
    assert.equal(dk1.status, 201, `A3 dk1 failed: ${dk1.text}`);
    assert.equal(dk2.status, 201, `A3 dk2 failed: ${dk2.text}`);
    assert.notEqual(dk1.json.alarm_id, dk2.json.alarm_id);
    createdAlarmIds.push(dk1.json.alarm_id, dk2.json.alarm_id);

    const a3Alarms = await adminRequest(
      `/rest/v1/alarms?requested_by_user_id=eq.${s1.id}&idempotency_key=in.(${dkKey1},${dkKey2})&select=id,requested_by_user_id,recipient_user_id,idempotency_key`,
    );
    assert.equal(a3Alarms.json.length, 2, `A3 DB must contain 2 independent alarms, got ${a3Alarms.text}`);
    const a3Idem = await adminRequest(
      `/rest/v1/idempotency_keys?user_id=eq.${s1.id}&idempotency_key=in.(${dkKey1},${dkKey2})&select=user_id,idempotency_key,response_body`,
    );
    assert.equal(a3Idem.json.length, 2, `A3 DB must contain 2 independent idempotency_keys rows, got ${a3Idem.text}`);

    // A4. Same key, different senders (concurrent) -> both created independently.
    const sharedKey = `s62e_shared_${runTag}`;
    const [sk1Timed, sk2Timed] = await Promise.all([
      timedCall(() => callFn("remote-alarms", s1.token, { action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(420), timezone_id: "UTC", idempotency_key: sharedKey })),
      timedCall(() => callFn("remote-alarms", s2.token, { action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(480), timezone_id: "UTC", idempotency_key: sharedKey })),
    ]);
    const sk1 = sk1Timed.res;
    const sk2 = sk2Timed.res;
    const a4Overlapped = didOverlap(sk1Timed, sk2Timed);
    assert.equal(sk1.status, 201, `A4 sk1 failed: ${sk1.text}`);
    assert.equal(sk2.status, 201, `A4 sk2 failed: ${sk2.text}`);
    assert.notEqual(sk1.json.alarm_id, sk2.json.alarm_id);
    createdAlarmIds.push(sk1.json.alarm_id, sk2.json.alarm_id);

    const a4Alarms = await adminRequest(
      `/rest/v1/alarms?idempotency_key=eq.${sharedKey}&select=id,requested_by_user_id,recipient_user_id,idempotency_key`,
    );
    assert.equal(a4Alarms.json.length, 2, `A4 DB must contain 2 independent alarms, got ${a4Alarms.text}`);
    assert.deepEqual(
      a4Alarms.json.map((r) => r.requested_by_user_id).sort(),
      [s1.id, s2.id].sort(),
      "A4 alarms must belong to distinct senders",
    );
    const a4Idem = await adminRequest(
      `/rest/v1/idempotency_keys?idempotency_key=eq.${sharedKey}&select=user_id,idempotency_key,response_body`,
    );
    assert.equal(a4Idem.json.length, 2, `A4 DB must contain 2 independent idempotency_keys rows, got ${a4Idem.text}`);
    assert.deepEqual(
      a4Idem.json.map((r) => r.user_id).sort(),
      [s1.id, s2.id].sort(),
      "A4 idempotency_keys must be scoped per sender",
    );

    // A5. Same key, same recipient, different request hash/label -> 409 IDEMPOTENCY_CONFLICT.
    const diffHash = await callFn("remote-alarms", s1.token, {
      action: "create", recipient_user_id: rA.id, scheduled_at: schedA,
      timezone_id: "UTC", label: "Tampered Label", idempotency_key: keySame,
    });
    assert.equal(diffHash.status, 409);
    assert.equal(diffHash.json.error.code, "IDEMPOTENCY_CONFLICT");
    console.log(
      `PASS 1: All 5 idempotency concurrency scenarios (incl. cross-recipient HTTP & null-hash SQL; ` +
      `A3 overlapped=${a3Overlapped} [${Math.round(dk1Timed.endMs - dk1Timed.startMs)}ms/${Math.round(dk2Timed.endMs - dk2Timed.startMs)}ms], ` +
      `A4 overlapped=${a4Overlapped} [${Math.round(sk1Timed.endMs - sk1Timed.startMs)}ms/${Math.round(sk2Timed.endMs - sk2Timed.startMs)}ms])`,
    );
    passed++;

    // ------------------------------------------------------------------
    // B. Cancellation vs migration races (set_primary_device & confirm_migration_release)
    //    Use a dedicated sender (`sMig`) to stay under the 20/60s create rate limit.
    // ------------------------------------------------------------------
    const sMig = await createConfirmedUser("smig");
    await registerDevice(sMig.id, "smig", true);
    await addMember(cA, sMig.id);
    await grantPermission(rA.id, sMig.id);

    const migAlarms1 = [];
    for (let i = 0; i < 5; i++) {
      const c = await callFn("remote-alarms", sMig.token, {
        action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(540 + i * 10),
        timezone_id: "UTC", label: `MigCancel1_${i}`,
      });
      assert.equal(c.status, 201, `migAlarms1 create failed: ${c.text}`);
      migAlarms1.push(c.json.alarm_id);
      createdAlarmIds.push(c.json.alarm_id);
      const cf = await callFn("alarm-device-sync", rA.token, { action: "confirm_scheduled", alarm_id: c.json.alarm_id, device_id: rADev1.id, precision: "exact" });
      assert.equal(cf.status, 200);
    }

    // Race sender cancel on all 5 against set_primary_device (rADev1 -> rADev2).
    const raceB1 = await Promise.all([
      callFn("alarm-device-sync", rA.token, { action: "set_primary_device", device_id: rADev2.id }),
      ...migAlarms1.map((aid) => callFn("remote-alarms", sMig.token, { action: "cancel", alarm_id: aid })),
    ]);
    assert.ok(raceB1.every((r) => r.status === 200), `raceB1 unexpected status: ${raceB1.map((r) => r.status)}`);
    for (const aid of migAlarms1) {
      const row = await adminRequest(`/rest/v1/alarms?id=eq.${aid}&select=status,migration_state`);
      assert.equal(row.json[0].status, "cancel_requested", `alarm ${aid} must settle at cancel_requested`);
      assert.equal(row.json[0].migration_state, "none", `cancel must clear migration_state on ${aid}`);
    }

    // Race sender cancel against confirm_migration_release on 5 actively migrating alarms.
    const migAlarms2 = [];
    for (let i = 0; i < 5; i++) {
      const c = await callFn("remote-alarms", sMig.token, {
        action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(600 + i * 10),
        timezone_id: "UTC", label: `MigCancel2_${i}`,
      });
      assert.equal(c.status, 201, `migAlarms2 create failed: ${c.text}`);
      migAlarms2.push(c.json.alarm_id);
      createdAlarmIds.push(c.json.alarm_id);
      const cf = await callFn("alarm-device-sync", rA.token, { action: "confirm_scheduled", alarm_id: c.json.alarm_id, device_id: rADev2.id, precision: "exact" });
      assert.equal(cf.status, 200);
    }
    const startMig2 = await callFn("alarm-device-sync", rA.token, { action: "set_primary_device", device_id: rADev1.id });
    assert.equal(startMig2.status, 200);

    for (const aid of migAlarms2) {
      const [canc, rel] = await Promise.all([
        callFn("remote-alarms", sMig.token, { action: "cancel", alarm_id: aid }),
        callFn("alarm-device-sync", rA.token, { action: "confirm_migration_release", alarm_id: aid, device_id: rADev2.id }),
      ]);
      assert.equal(canc.status, 200, `cancel failed: ${canc.text}`);
      assert.ok([200, 409].includes(rel.status), `confirm_migration_release unexpected status ${rel.status}: ${rel.text}`);
      const row = await adminRequest(`/rest/v1/alarms?id=eq.${aid}&select=status,migration_state`);
      assert.equal(row.json[0].status, "cancel_requested", `alarm ${aid} must end cancel_requested regardless of ordering`);
      assert.equal(row.json[0].migration_state, "none");
    }
    console.log("PASS 2: Cancellation vs migration races (set_primary_device & confirm_migration_release) settled safely");
    passed++;

    // ------------------------------------------------------------------
    // C. Block vs permission grant races (5 rounds)
    // ------------------------------------------------------------------
    for (let round = 0; round < 5; round++) {
      const uBlkR = await createConfirmedUser(`blkr_${round}`);
      const uBlkS = await createConfirmedUser(`blks_${round}`);
      const cR = await createCircle(uBlkR.id, `blkr_${round}`);
      await addMember(cR, uBlkS.id);

      const [blkRes, grantRes] = await Promise.all([
        callFn("user-safety", uBlkR.token, { action: "block", target_user_id: uBlkS.id }),
        callFn("alarm-permissions", uBlkR.token, { action: "grant_or_update", sender_user_id: uBlkS.id, enabled: true }),
      ]);
      assert.equal(blkRes.status, 200, `block round ${round} failed: ${blkRes.text}`);
      assert.ok([200, 403].includes(grantRes.status), `grant round ${round} unexpected: ${grantRes.status}`);

      const perm = await adminRequest(`/rest/v1/alarm_permissions?recipient_user_id=eq.${uBlkR.id}&sender_user_id=eq.${uBlkS.id}&select=enabled`);
      assert.ok(perm.json.length === 0 || perm.json[0].enabled === false, `round ${round}: active permission survived block!`);
    }
    console.log("PASS 3: 5 parallel block vs grant_or_update races -> 0 active mutual permissions survived");
    passed++;

    // ------------------------------------------------------------------
    // D. Device revoke vs reconciliation races (5 rounds)
    // ------------------------------------------------------------------
    let transientMismatchSeen = 0;
    for (let round = 0; round < 5; round++) {
      const uRev = await createConfirmedUser(`rev_${round}`);
      const uSnd = await createConfirmedUser(`revs_${round}`);
      await relaxSettings(uRev.id);
      const dOld = await registerDevice(uRev.id, `rev_old_${round}`, true);
      const dNew = await registerDevice(uRev.id, `rev_new_${round}`, false);
      const cRev = await createCircle(uRev.id, `rev_${round}`);
      await addMember(cRev, uSnd.id);
      await grantPermission(uRev.id, uSnd.id);

      const al = await callFn("remote-alarms", uSnd.token, {
        action: "create", recipient_user_id: uRev.id, scheduled_at: futureIso(120),
        timezone_id: "UTC", label: `RevokeRace_${round}`,
      });
      assert.equal(al.status, 201);
      createdAlarmIds.push(al.json.alarm_id);
      await callFn("alarm-device-sync", uRev.token, { action: "confirm_scheduled", alarm_id: al.json.alarm_id, device_id: dOld.id, precision: "exact" });
      await callFn("alarm-device-sync", uRev.token, { action: "set_primary_device", device_id: dNew.id });

      const [revRes, recRes] = await Promise.all([
        rpcService("revoke_device_and_force_migrate_tx", { p_user_id: uRev.id, p_revoked_device_id: dOld.id }),
        callFn("alarm-device-sync", uRev.token, { action: "reconcile_pending", device_id: dOld.id, known_local_alarm_ids: [al.json.alarm_id] }),
      ]);
      assert.ok(revRes.status >= 200 && revRes.status < 300, `revoke failed: ${revRes.text}`);
      assert.ok([200, 403].includes(recRes.status), `concurrent reconcile unexpected status: ${recRes.status}`);
      if (recRes.status === 200 && recRes.json.is_primary_alarm_device === true) transientMismatchSeen++;

      // Authoritative post-commit reconcile MUST reject revoked device & show migrated alarm on dNew.
      const postOld = await callFn("alarm-device-sync", uRev.token, { action: "reconcile_pending", device_id: dOld.id, known_local_alarm_ids: [al.json.alarm_id] });
      assert.equal(postOld.status, 403);
      assert.equal(postOld.json.error.code, "DEVICE_REVOKED_OR_INVALID");

      const postNew = await callFn("alarm-device-sync", uRev.token, { action: "reconcile_pending", device_id: dNew.id, known_local_alarm_ids: [al.json.alarm_id] });
      assert.equal(postNew.status, 200);
      assert.equal(postNew.json.is_primary_alarm_device, true);
      const entry = postNew.json.known_alarm_resolutions.find((r) => r.alarm_id === al.json.alarm_id);
      assert.equal(entry.assigned_to_this_device, true);
    }
    console.log(`PASS 4: 5 parallel revoke vs reconcile races passed (transient pre-revoke primary snapshot seen=${transientMismatchSeen})`);
    passed++;

    // ------------------------------------------------------------------
    // E. Live response & Edge Runtime log leakage audit
    // ------------------------------------------------------------------
    const secretAlarm = await callFn("remote-alarms", s1.token, {
      action: "create", recipient_user_id: rA.id, scheduled_at: futureIso(720),
      timezone_id: "UTC", label: SECRET_LABEL,
    });
    assert.equal(secretAlarm.status, 201);
    createdAlarmIds.push(secretAlarm.json.alarm_id);
    assertNoLeakage(secretAlarm.text, "remote-alarms.create", [rADev1.id, rADev2.id, SECRET_LABEL]);

    const probeResponses = [
      ["sleep-shield.unauth", await callFn("sleep-shield", undefined, { action: "get" })],
      ["alarm-permissions.bad", await callFn("alarm-permissions", s1.token, { action: "grant_or_update", sender_user_id: "bad", enabled: true })],
      ["remote-alarms.outsider.get", await callFn("remote-alarms", out.token, { action: "get", alarm_id: secretAlarm.json.alarm_id })],
      ["remote-alarms.outsider.tl", await callFn("remote-alarms", out.token, { action: "timeline", alarm_id: secretAlarm.json.alarm_id })],
      ["remote-alarms.outsider.cancel", await callFn("remote-alarms", out.token, { action: "cancel", alarm_id: secretAlarm.json.alarm_id })],
      ["alarm-device-sync.foreign", await callFn("alarm-device-sync", out.token, { action: "reconcile_pending", device_id: rADev1.id, known_local_alarm_ids: [] })],
      ["user-safety.404", await callFn("user-safety", s1.token, { action: "block", target_user_id: "00000000-0000-4000-8000-000000000999" })],
      ["circle-members.403", await callFn("circle-members", out.token, { action: "remove_member", circle_id: cA, target_user_id: s1.id })],
      ["circles.415", await callFn("circles", s1.token, undefined, { contentType: "text/plain", rawBody: "{}", method: "POST" })],
    ];
    for (const [label, resp] of probeResponses) {
      assertNoLeakage(resp.text, label, [SECRET_LABEL, rADev1.id, rADev2.id, s1Dev.id, rBDev1.id]);
    }
    console.log("PASS 5a: Zero secret/label/SQL/token leakage across 9 live error/unauth HTTP responses");
    passed++;

    // Honest Edge Runtime log inspection (never swallow unavailable log sources as PASS).
    const logSecrets = [SECRET_LABEL, rADev1.id, rADev2.id, s1Dev.id, rBDev1.id];
    const configuredHostFiles = (process.env.UPLIFT_EDGE_RUNTIME_LOG_FILES ?? "")
      .split(/[;,]/)
      .map((s) => s.trim())
      .filter(Boolean);

    let logCheckStatus = "INCONCLUSIVE";
    let logSource = "none";
    let logBytesScanned = 0;
    let structuredSqlStateCount = 0;

    if (configuredHostFiles.length > 0) {
      for (const filePath of configuredHostFiles) {
        assert.ok(fs.existsSync(filePath), `Configured Edge Runtime log file does not exist: ${filePath}`);
        const content = fs.readFileSync(filePath, "utf8");
        logBytesScanned += Buffer.byteLength(content, "utf8");
        structuredSqlStateCount += assertNoServerLogLeakage(content, `edge_runtime_host_log:${filePath}`, logSecrets);
      }
      logCheckStatus = "PASS";
      logSource = `host_files:${configuredHostFiles.join(",")}`;
    } else {
      let runningContainer = "";
      try {
        runningContainer = execSync(
          'docker ps --filter "name=supabase_edge_runtime" --format "{{.Names}}"',
          { encoding: "utf8" },
        )
          .split(/\r?\n/)
          .map((s) => s.trim())
          .filter(Boolean)[0] ?? "";
      } catch {
        runningContainer = "";
      }

      if (runningContainer) {
        const rtLogs = execSync(`docker logs --tail 500 ${runningContainer} 2>&1`, { encoding: "utf8" });
        logBytesScanned = Buffer.byteLength(rtLogs, "utf8");
        structuredSqlStateCount += assertNoServerLogLeakage(rtLogs, `edge_runtime_container_log:${runningContainer}`, logSecrets);
        logCheckStatus = "PASS";
        logSource = `docker_container:${runningContainer}`;
      }
    }

    if (logCheckStatus === "PASS") {
      console.log(
        `PASS 5b: Edge Runtime logs inspected (source=${logSource}, bytes=${logBytesScanned}, ` +
        `structuredSqlStateLogs=${structuredSqlStateCount}) — 0 secret/label/SQL-message/token leaks`,
      );
      passed++;
      console.log(`ALL ${passed}/6 STAGE 6 SUBPHASE 2.E.1 SECURITY & CONCURRENCY CHECKS PASSED`);
    } else {
      console.log(`INCONCLUSIVE 5b: Edge Runtime log-leak check skipped (no UPLIFT_EDGE_RUNTIME_LOG_FILES and no running supabase_edge_runtime container)`);
      console.log(`SUMMARY: ${passed}/5 executed checks PASSED; 1/6 INCONCLUSIVE (log inspection unavailable)`);
    }
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

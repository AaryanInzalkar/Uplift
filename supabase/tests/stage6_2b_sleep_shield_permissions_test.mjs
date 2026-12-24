/**
 * Uplift Stage 6 — Subphase 2.B HTTP Security, AuthZ, Validation, Rate-Limit,
 * Concurrency & Post-Commit Mock FCM Test Suite
 *
 * Tests `sleep-shield` and `alarm-permissions` Edge Functions against local
 * Supabase (http://127.0.0.1:54321) with FCM_MODE=mock.
 * Cleans up ONLY its own ephemeral test users in `finally`.
 */

import assert from "node:assert/strict";
import { execSync } from "node:child_process";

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
const createdUserIds = [];

async function adminRequest(path, init = {}) {
  const res = await fetch(`${SUPABASE_URL}${path}`, {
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
  try { json = text ? JSON.parse(text) : null; } catch { /* non-json */ }
  return { status: res.status, json, text };
}

async function createConfirmedUser(label) {
  const email = `s62b_${label}_${runTag}@example.test`;
  const password = "TestPass123!";
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: `S62B ${label}` },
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
    body: opts.rawBody !== undefined ? opts.rawBody : (opts.method === "GET" || opts.method === "OPTIONS" ? undefined : JSON.stringify(body ?? {})),
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* non-json */ }
  return { status: res.status, json, text, headers: res.headers };
}

function assertNoForbiddenFields(text, label) {
  for (const forbidden of [
    "fcm_token",
    "target_fcm_token",
    "_delivery_id",
    "_delivery_dedup_key",
    "_target_device_id",
    "claim_token",
    "cancel_targets",
    "release_targets",
    "schedule_targets",
    "onboarding_completed_at",
    "SERVICE_ROLE",
  ]) {
    assert.ok(!text.includes(forbidden), `${label} leaked forbidden field '${forbidden}': ${text}`);
  }
}

async function rpcService(fn, args) {
  const res = await adminRequest(`/rest/v1/rpc/${fn}`, {
    method: "POST",
    body: JSON.stringify(args),
  });
  assert.ok(res.status >= 200 && res.status < 300, `rpc ${fn} failed (${res.status}): ${res.text}`);
  return res.json;
}

async function cleanup() {
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/alarms?or=(recipient_user_id.eq.${uid},requested_by_user_id.eq.${uid})`, { method: "DELETE" });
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
}

async function main() {
  let passed = 0;
  try {
    const recip = await createConfirmedUser("recip");
    const sender = await createConfirmedUser("sender");
    const outsider = await createConfirmedUser("outsider");
    const rlUser = await createConfirmedUser("rl");

    // 1. CORS OPTIONS & unsupported HTTP methods.
    for (const fn of ["sleep-shield", "alarm-permissions"]) {
      const opt = await callFn(fn, undefined, undefined, { method: "OPTIONS", omitContentType: true });
      assert.equal(opt.status, 200, `${fn} OPTIONS must return 200`);
      assert.ok(opt.headers.get("access-control-allow-origin"), `${fn} missing CORS header`);
      for (const m of ["GET", "DELETE", "PATCH"]) {
        const bad = await callFn(fn, recip.token, undefined, { method: m, omitContentType: true });
        assert.equal(bad.status, 405, `${fn} ${m} must return 405`);
      }
    }
    console.log("PASS 1: CORS OPTIONS & unsupported methods (405)");
    passed++;

    // 2. Missing, invalid, and malformed JWT (401).
    for (const fn of ["sleep-shield", "alarm-permissions"]) {
      const r1 = await callFn(fn, undefined, { action: "get" });
      const r2 = await callFn(fn, "not-a-valid-jwt", { action: "get" });
      const r3 = await callFn(fn, "eyJhbGciOiJIUzI1NiJ9.eyJleHAiOjEwfQ.bad", { action: "get" });
      assert.equal(r1.status, 401, `${fn} missing auth`);
      assert.equal(r2.status, 401, `${fn} invalid auth`);
      assert.equal(r3.status, 401, `${fn} malformed/expired auth`);
    }
    console.log("PASS 2: Missing, invalid & malformed JWT rejected (401)");
    passed++;

    // 3. Content-Type, malformed JSON, oversized body (>16KB), invalid UUIDs/enums.
    const badCt = await callFn("sleep-shield", recip.token, undefined, { contentType: "text/plain", rawBody: "hi" });
    assert.equal(badCt.status, 415);
    const badJson = await callFn("sleep-shield", recip.token, undefined, { rawBody: "{not json" });
    assert.equal(badJson.status, 400);
    const bigBody = await callFn("sleep-shield", recip.token, undefined, { rawBody: JSON.stringify({ action: "get", pad: "x".repeat(17_000) }) });
    assert.equal(bigBody.status, 413);
    const recToggle = await callFn("sleep-shield", recip.token, { action: "update_settings", allow_recurring: true });
    assert.equal(recToggle.status, 400);
    assert.equal(recToggle.json.error.code, "RECURRING_NOT_SUPPORTED");
    const badQw = await callFn("sleep-shield", recip.token, {
      action: "upsert_quiet_window",
      start_time: "22:00",
      end_time: "22:00",
      days_of_week: [1, 2],
    });
    assert.equal(badQw.status, 400);
    const badUuid = await callFn("alarm-permissions", recip.token, { action: "check_eligibility", recipient_user_id: "nope" });
    assert.equal(badUuid.status, 400);
    console.log("PASS 3: Content-Type (415), malformed JSON (400), >16KB (413), validation errors");
    passed++;

    // Setup devices, Circle, and alarm for recipient & sender.
    const dev1 = await rpcService("upsert_device_registration", {
      p_user_id: recip.id, p_platform: "android", p_fcm_token: `s62b_d1_${runTag}`,
      p_device_name: "Pixel A", p_app_version: "1.0", p_os_version: "16",
      p_is_primary_alarm_device: true, p_notifications_enabled: true, p_exact_alarm_available: true,
    });
    const dev2 = await rpcService("upsert_device_registration", {
      p_user_id: recip.id, p_platform: "android", p_fcm_token: `s62b_d2_${runTag}`,
      p_device_name: "Pixel B", p_app_version: "1.0", p_os_version: "16",
      p_is_primary_alarm_device: false, p_notifications_enabled: true, p_exact_alarm_available: true,
    });
    const circle = await rpcService("create_circle_tx", {
      p_owner_id: sender.id, p_name: "S62B Circle", p_description: "Test", p_idempotency_key: `s62b-c-${runTag}`,
    });
    await adminRequest("/rest/v1/circle_members", {
      method: "POST",
      body: JSON.stringify({ circle_id: circle.id, user_id: recip.id, role: "member" }),
    });

    // 4. Valid sleep-shield flow + actor spoofing protection + quiet window cap + non-enumerating delete.
    const g0 = await callFn("sleep-shield", recip.token, { action: "get", user_id: outsider.id });
    assert.equal(g0.status, 200);
    assertNoForbiddenFields(g0.text, "sleep-shield get");
    assert.equal(g0.json.devices.length, 2, "must return caller's own 2 devices");

    const upd = await callFn("sleep-shield", recip.token, {
      action: "update_settings",
      user_id: outsider.id, // spoof attempt -> MUST be ignored
      remote_alarms_enabled: true,
      daily_limit: 4,
      minimum_interval_minutes: 30,
      max_days_ahead: 7,
      follow_up_enabled: true,
      follow_up_delay_minutes: 10,
      confirmation_method: "maths",
    });
    assert.equal(upd.status, 200);
    assert.equal(upd.json.settings.daily_limit, 4);
    assert.equal(upd.json.settings.allow_recurring, false);

    // Outsider settings MUST remain default (3), proving spoof failed.
    const outGet = await callFn("sleep-shield", outsider.token, { action: "get" });
    assert.equal(outGet.json.settings.daily_limit, 3, "actor spoofing modified outsider settings!");

    const qwIds = [];
    for (let i = 0; i < 5; i++) {
      const qw = await callFn("sleep-shield", recip.token, {
        action: "upsert_quiet_window",
        label: `Window ${i}`,
        start_time: i === 0 ? "22:00" : `0${i}:00`,
        end_time: i === 0 ? "07:00" : `0${i}:30`,
        days_of_week: [1, 2, 3, 4, 5],
        enabled: true,
      });
      assert.equal(qw.status, 200, `quiet window ${i} failed: ${qw.text}`);
      qwIds.push(qw.json.quiet_window.id);
    }
    const qw6 = await callFn("sleep-shield", recip.token, {
      action: "upsert_quiet_window",
      start_time: "14:00", end_time: "15:00", days_of_week: [1],
    });
    assert.equal(qw6.status, 409);
    assert.equal(qw6.json.error.code, "QUIET_WINDOW_LIMIT_REACHED");

    // Non-enumerating delete: outsider deleting recip's window == random UUID.
    const delForeign = await callFn("sleep-shield", outsider.token, { action: "delete_quiet_window", window_id: qwIds[0] });
    const delMissing = await callFn("sleep-shield", outsider.token, { action: "delete_quiet_window", window_id: "99999999-9999-4999-8999-999999999999" });
    assert.equal(delForeign.status, 404);
    assert.equal(delMissing.status, 404);
    assert.deepEqual(delForeign.json, delMissing.json, "delete_quiet_window must be non-enumerating");

    const delOwn = await callFn("sleep-shield", recip.token, { action: "delete_quiet_window", window_id: qwIds[4] });
    assert.equal(delOwn.status, 200);
    console.log("PASS 4: sleep-shield get/update/quiet-window/cap/non-enumerating delete & spoof defense");
    passed++;

    // 5. alarm-permissions grant/list/eligibility/non-enumeration/block/revoke + post-commit mock FCM.
    const eligNone = await callFn("alarm-permissions", sender.token, { action: "check_eligibility", recipient_user_id: recip.id });
    const eligMissing = await callFn("alarm-permissions", sender.token, { action: "check_eligibility", recipient_user_id: "99999999-9999-4999-8999-999999999999" });
    const eligOutsider = await callFn("alarm-permissions", outsider.token, { action: "check_eligibility", recipient_user_id: recip.id });
    assert.equal(eligNone.status, 200);
    assert.deepEqual(eligNone.json, { can_request: false, allow_recurring: false, max_days_ahead: null });
    assert.deepEqual(eligNone.json, eligMissing.json);
    assert.deepEqual(eligNone.json, eligOutsider.json);

    // Non-Circle outsider grant rejected.
    const grantOut = await callFn("alarm-permissions", recip.token, { action: "grant_or_update", sender_user_id: outsider.id, enabled: true });
    assert.equal(grantOut.status, 403);
    assert.equal(grantOut.json.error.code, "CIRCLE_RELATIONSHIP_REQUIRED");

    // Valid grant (with spoofed recipient_user_id ignored).
    const grant = await callFn("alarm-permissions", recip.token, {
      action: "grant_or_update",
      recipient_user_id: outsider.id,
      sender_user_id: sender.id,
      enabled: true,
      daily_limit_override: 3,
      max_days_ahead_override: 7,
    });
    assert.equal(grant.status, 200, `grant failed: ${grant.text}`);
    assertNoForbiddenFields(grant.text, "alarm-permissions grant");
    assert.equal(grant.json.permission.allow_recurring, false);

    const listContacts = await callFn("alarm-permissions", recip.token, { action: "list_trusted_contacts" });
    assert.equal(listContacts.status, 200);
    assertNoForbiddenFields(listContacts.text, "list_trusted_contacts");
    assert.equal(listContacts.json.contacts.length, 1);

    const eligOk = await callFn("alarm-permissions", sender.token, { action: "check_eligibility", recipient_user_id: recip.id });
    assert.deepEqual(eligOk.json, { can_request: true, allow_recurring: false, max_days_ahead: 7 });

    // Choose the next future 12:00 UTC occurrence (strictly > now + 5m, within 7 days)
    // so the test never collides with the 22:00–07:00 UTC or 01:00–03:30 UTC quiet windows.
    function nextFutureNoonUtcIso(minLeadMs = 5 * 60_000) {
      const now = new Date();
      const candidate = new Date(
        Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate(), 12, 0, 0, 0),
      );
      if (candidate.getTime() <= now.getTime() + minLeadMs) {
        candidate.setUTCDate(candidate.getUTCDate() + 1);
      }
      return candidate.toISOString();
    }

    // Create & schedule an alarm, then revoke permission -> verify cancel_requested + mock_sent delivery!
    const schedTime = nextFutureNoonUtcIso();
    const alarm = await rpcService("request_remote_alarm_tx", {
      p_sender_id: sender.id, p_recipient_id: recip.id, p_scheduled_at: schedTime,
      p_timezone_id: "UTC", p_label: "Test", p_circle_id: circle.id,
      p_repeat_rule: null, p_idempotency_key: `s62b-a1-${runTag}`, p_request_hash: "h1",
    });
    await rpcService("confirm_alarm_scheduled_tx", {
      p_alarm_id: alarm.alarm_id, p_recipient_id: recip.id, p_device_id: dev1.id, p_precision: "exact",
    });

    // Switch primary device (dev1 -> dev2) -> verifies migration_release mock_sent!
    const foreignDev = await callFn("sleep-shield", outsider.token, { action: "set_primary_device", device_id: dev2.id });
    assert.equal(foreignDev.status, 403);
    assert.equal(foreignDev.json.error.code, "DEVICE_REVOKED_OR_INVALID");

    const sw = await callFn("sleep-shield", recip.token, { action: "set_primary_device", device_id: dev2.id });
    assert.equal(sw.status, 200, `set_primary_device failed: ${sw.text}`);
    assertNoForbiddenFields(sw.text, "set_primary_device");
    assert.equal(sw.json.migrating_alarms_count, 1);

    const migDeliv = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarm.alarm_id}&delivery_type=eq.migration_release&select=delivery_mode,status`);
    assert.equal(migDeliv.json.length, 1);
    assert.equal(migDeliv.json[0].delivery_mode, "mock");
    assert.equal(migDeliv.json[0].status, "mock_sent");

    // Revoke dev1 -> force migrates alarm to dev2 with residual_offline_ring_risk = true.
    const revDev = await callFn("sleep-shield", recip.token, { action: "revoke_device", device_id: dev1.id });
    assert.equal(revDev.status, 200, `revoke_device failed: ${revDev.text}`);
    assertNoForbiddenFields(revDev.text, "revoke_device");
    assert.equal(revDev.json.residual_offline_ring_risk, true);

    // Revoke permission -> cancel_requested + mock_sent cancel_request delivery.
    const revPerm = await callFn("alarm-permissions", recip.token, { action: "revoke", sender_user_id: sender.id });
    assert.equal(revPerm.status, 200, `revoke failed: ${revPerm.text}`);
    assertNoForbiddenFields(revPerm.text, "revoke");
    assert.equal(revPerm.json.revoked, true);
    assert.equal(revPerm.json.affected_alarms_count, 1);

    const cancelDeliv = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarm.alarm_id}&delivery_type=eq.cancel_request&select=delivery_mode,status`);
    assert.equal(cancelDeliv.json.length, 1);
    assert.equal(cancelDeliv.json[0].delivery_mode, "mock");
    assert.equal(cancelDeliv.json[0].status, "mock_sent");

    // Block scenario: blocked user cannot be granted permission & eligibility is uniformly false.
    await adminRequest("/rest/v1/user_blocks", {
      method: "POST",
      body: JSON.stringify({ blocker_user_id: recip.id, blocked_user_id: sender.id }),
    });
    const grantBlocked = await callFn("alarm-permissions", recip.token, { action: "grant_or_update", sender_user_id: sender.id, enabled: true });
    assert.equal(grantBlocked.status, 403);
    assert.equal(grantBlocked.json.error.code, "ALARM_PERMISSION_DENIED");
    const eligBlocked = await callFn("alarm-permissions", sender.token, { action: "check_eligibility", recipient_user_id: recip.id });
    assert.deepEqual(eligBlocked.json, eligMissing.json);
    console.log("PASS 5: alarm-permissions, device migration, forced revoke, block, & honest mock_sent deliveries");
    passed++;

    // 6. Concurrent permission mutations preserve invariants without 500s.
    await adminRequest(`/rest/v1/user_blocks?blocker_user_id=eq.${recip.id}&blocked_user_id=eq.${sender.id}`, { method: "DELETE" });
    const concRes = await Promise.all([
      callFn("alarm-permissions", recip.token, { action: "grant_or_update", sender_user_id: sender.id, enabled: true }),
      callFn("alarm-permissions", recip.token, { action: "revoke", sender_user_id: sender.id }),
      callFn("alarm-permissions", recip.token, { action: "grant_or_update", sender_user_id: sender.id, enabled: false }),
      callFn("alarm-permissions", recip.token, { action: "grant_or_update", sender_user_id: sender.id, enabled: true }),
      callFn("alarm-permissions", recip.token, { action: "revoke", sender_user_id: sender.id }),
    ]);
    assert.ok(concRes.every((r) => r.status === 200), `concurrent permission mutations returned non-200: ${concRes.map((r) => r.status)}`);
    console.log("PASS 6: 5 parallel permission mutations succeeded cleanly with zero 500s");
    passed++;

    // 7. Rate-limit test (>30 mutations in 60s -> 429 RATE_LIMITED + Retry-After).
    const rlCalls = await Promise.all(
      Array.from({ length: 32 }, () =>
        callFn("sleep-shield", rlUser.token, {
          action: "update_settings",
          remote_alarms_enabled: true,
          daily_limit: 3,
          minimum_interval_minutes: 30,
          max_days_ahead: 7,
          follow_up_enabled: false,
          follow_up_delay_minutes: null,
          confirmation_method: "maths",
        }),
      ),
    );
    const limited = rlCalls.filter((r) => r.status === 429);
    assert.ok(limited.length >= 1, `expected >= 1 429 response, got statuses: ${rlCalls.map((r) => r.status).join(",")}`);
    assert.ok(limited[0].headers.get("retry-after"), "429 must include Retry-After header");
    console.log(`PASS 7: Rate limiting enforced (${limited.length}/32 returned 429 RATE_LIMITED with Retry-After)`);
    passed++;

    console.log(`ALL ${passed}/7 STAGE 6 SUBPHASE 2.B HTTP SECURITY & INTEGRATION TESTS PASSED`);
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

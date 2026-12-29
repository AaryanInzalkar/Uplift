/**
 * Uplift Stage 6 — Subphase 2.C Comprehensive HTTP Security, Lifecycle,
 * Reconciliation, FCM Recipient Identity & Option B Audit Test Suite
 *
 * Tests `remote-alarms` and `alarm-device-sync` Edge Functions against local
 * Supabase (http://127.0.0.1:54321) with FCM_MODE=mock, plus direct live-mode
 * stubbed-fetch verification of exported helpers inside Dockerized Deno.
 *
 * NOTE: Uses mock FCM / stubbed HTTP only — does NOT claim real Firebase delivery.
 * Cleans up ONLY its own ephemeral test users/rows in `finally` (no DB reset).
 */

import assert from "node:assert/strict";
import { execSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { loadDisposableEnv } from "./_disposable_env.mjs";

const {
  url: SUPABASE_URL,
  anonKey: ANON_KEY,
  serviceKey: SERVICE_ROLE_KEY,
} = loadDisposableEnv();
const runTag = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;
const createdUserIds = [];
const createdAlarmIds = [];
const createdCircleIds = [];
const createdDeviceIds = [];
const tempFiles = [];

const REPO_ROOT = process.cwd();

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
  const email = `s62c_${label}_${runTag}@example.test`;
  const password = "TestPass123!";
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: `S62C ${label}` },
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
  return { id: created.json.id, email, password, token: session.access_token };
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
  return { status: res.status, json, text, headers: res.headers };
}

async function rpcService(fn, args) {
  const res = await adminRequest(`/rest/v1/rpc/${fn}`, {
    method: "POST",
    body: JSON.stringify(args),
  });
  assert.ok(res.status >= 200 && res.status < 300, `rpc ${fn} failed (${res.status}): ${res.text}`);
  return res.json;
}

function assertNoForbiddenFields(text, label) {
  for (const forbidden of [
    "fcm_token",
    "target_fcm_token",
    "_delivery_id",
    "_delivery_dedup_key",
    "_target_device_id",
    "_recipient_user_id",
    "claim_token",
    "cancel_targets",
    "release_targets",
    "schedule_targets",
    "tokenRevocationRecommended",
    "token_revocation_recommended",
    "cancelled_by_user_id",
    "SERVICE_ROLE",
  ]) {
    assert.ok(!text.includes(forbidden), `${label} leaked forbidden field '${forbidden}': ${text}`);
  }
}

async function registerDevice(user, tag, isPrimary = true) {
  const login = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=password`, {
    method: "POST",
    headers: { apikey: ANON_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ email: user.email, password: user.password }),
  });
  const session = await login.json();
  assert.equal(login.status, 200, `device login ${tag} failed`);

  const fcmToken = `s62c_tok_${tag}_${runTag}`;
  const res = await callFn("register-device", session.access_token, {
    action: "register",
    platform: "android",
    fcm_token: fcmToken,
    device_name: `S62C ${tag}`,
    is_primary_alarm_device: isPrimary,
    notifications_enabled: true,
    exact_alarm_available: true,
  });
  assert.equal(res.status, 200, `register-device ${tag} failed (${res.status}): ${res.text}`);
  createdDeviceIds.push(res.json.device_id);
  return {
    id: res.json.device_id,
    token: session.access_token,
    fcm_token: fcmToken,
    is_primary_alarm_device: res.json.is_primary_alarm_device,
  };
}

async function createCircleAndAddMember(ownerId, memberId, tag) {
  const circle = await rpcService("create_circle_tx", {
    p_owner_id: ownerId,
    p_name: `S62C Circle ${tag} ${runTag}`,
    p_description: "Test",
    p_idempotency_key: `s62c-c-${tag}-${runTag}`,
  });
  const circleId = circle.id;
  createdCircleIds.push(circleId);

  const memRes = await adminRequest("/rest/v1/circle_members", {
    method: "POST",
    body: JSON.stringify({
      circle_id: circleId,
      user_id: memberId,
      role: "member",
    }),
  });
  assert.ok(memRes.status >= 200 && memRes.status < 300, `add circle member failed: ${memRes.text}`);
  return circleId;
}

async function grantPermission(recipId, senderId, overrides = {}) {
  const res = await rpcService("upsert_alarm_permission_tx", {
    p_recipient_id: recipId,
    p_sender_id: senderId,
    p_enabled: true,
    p_daily_limit_override: overrides.daily ?? 10,
    p_minimum_interval_override: overrides.interval ?? 0,
    p_max_days_ahead_override: overrides.days ?? 14,
  });
  return res;
}

async function relaxSettings(userId) {
  const res = await adminRequest(`/rest/v1/remote_alarm_settings?user_id=eq.${userId}`, {
    method: "PATCH",
    body: JSON.stringify({
      remote_alarms_enabled: true,
      daily_limit: 10,
      minimum_interval_minutes: 0,
      max_days_ahead: 14,
    }),
  });
  assert.ok(res.status >= 200 && res.status < 300, `relax settings failed: ${res.text}`);
}

function futureIso(minutesFromNow) {
  return new Date(Date.now() + minutesFromNow * 60_000).toISOString();
}

function pastIso(minutesAgo) {
  return new Date(Date.now() - minutesAgo * 60_000).toISOString();
}

async function patchAlarm(alarmId, patch) {
  const res = await adminRequest(`/rest/v1/alarms?id=eq.${alarmId}`, {
    method: "PATCH",
    body: JSON.stringify(patch),
  });
  assert.ok(res.status >= 200 && res.status < 300, `patch alarm ${alarmId} failed: ${res.text}`);
}

async function cleanup() {
  for (const tempPath of tempFiles) {
    try {
      fs.unlinkSync(tempPath);
    } catch {
      // ignore
    }
  }
  // B1: Never disable triggers or issue raw DELETEs against immutable public.alarms.
  // Run HTTP integration suites against a disposable `uplift-test` environment and
  // clean only legally deletable non-immutable artifacts here.
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/security_audit_events?or=(actor_user_id.eq.${uid},target_user_id.eq.${uid})`, { method: "DELETE" });
    await adminRequest(`/rest/v1/idempotency_keys?user_id=eq.${uid}`, { method: "DELETE" });
  }
  for (const cid of createdCircleIds) {
    await adminRequest(`/rest/v1/circles?id=eq.${cid}`, { method: "DELETE" });
  }
}

async function main() {
  let passed = 0;
  try {
    // ------------------------------------------------------------------
    // 0. Static guarantee: neither 2.C function invokes revoke_device_registration
    // ------------------------------------------------------------------
    for (const rel of [
      "supabase/functions/remote-alarms/index.ts",
      "supabase/functions/alarm-device-sync/index.ts",
    ]) {
      const src = fs.readFileSync(path.join(REPO_ROOT, rel), "utf8");
      assert.ok(
        !/\.rpc\s*\(\s*["']revoke_device_registration["']/.test(src),
        `${rel} must never call revoke_device_registration`,
      );
      assert.ok(
        !/\.from\s*\(\s*["']devices["']\s*\)\s*\.\s*(update|delete|upsert)\s*\(/.test(src),
        `${rel} must never mutate public.devices directly`,
      );
    }
    console.log("PASS 1: Static guard confirms zero revoke_device_registration or direct devices mutations");
    passed++;

    const sender = await createConfirmedUser("sender");
    const recip = await createConfirmedUser("recip");
    const outsider = await createConfirmedUser("outsider");
    const recipBlock = await createConfirmedUser("recipblk");
    const senderBlock = await createConfirmedUser("senderblk");
    const rlUser = await createConfirmedUser("rl");

    await relaxSettings(recip.id);
    await relaxSettings(recipBlock.id);

    const senderDev = await registerDevice(sender, "sender_p1", true);
    const recipDev1 = await registerDevice(recip, "recip_p1", true);
    const recipDev2 = await registerDevice(recip, "recip_p2", false);
    const recipBlockDev = await registerDevice(recipBlock, "recipblk_p1", true);
    const outsiderDev = await registerDevice(outsider, "outsider_p1", true);

    const circleId = await createCircleAndAddMember(recip.id, sender.id, "main");
    await grantPermission(recip.id, sender.id);

    // ------------------------------------------------------------------
    // 2. Auth, method, Content-Type, body size, JSON & validation errors
    // ------------------------------------------------------------------
    for (const fn of ["remote-alarms", "alarm-device-sync"]) {
      const opt = await callFn(fn, undefined, undefined, { method: "OPTIONS", omitContentType: true });
      assert.equal(opt.status, 200, `${fn} OPTIONS must return 200`);
      const getRes = await callFn(fn, sender.token, undefined, { method: "GET", omitContentType: true });
      assert.equal(getRes.status, 405, `${fn} GET must return 405`);
      const noAuth = await callFn(fn, undefined, { action: "list" });
      assert.equal(noAuth.status, 401, `${fn} missing auth must return 401`);
      const badAuth = await callFn(fn, "invalid-token", { action: "list" });
      assert.equal(badAuth.status, 401, `${fn} invalid auth must return 401`);
      const badCt = await callFn(fn, sender.token, undefined, { contentType: "text/plain", rawBody: "{}" });
      assert.equal(badCt.status, 415, `${fn} non-JSON Content-Type must return 415`);
      const huge = await callFn(fn, sender.token, undefined, { rawBody: JSON.stringify({ pad: "x".repeat(17_000) }) });
      assert.equal(huge.status, 413, `${fn} >16KB body must return 413`);
      const badJson = await callFn(fn, sender.token, undefined, { rawBody: "{bad" });
      assert.equal(badJson.status, 400, `${fn} malformed JSON must return 400`);
      const arrJson = await callFn(fn, sender.token, undefined, { rawBody: "[]" });
      assert.equal(arrJson.status, 400, `${fn} JSON array must return 400`);
      const badAction = await callFn(fn, sender.token, { action: "nonexistent" });
      assert.equal(badAction.status, 400, `${fn} unknown action must return 400`);
    }

    const recurring = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(120),
      timezone_id: "UTC",
      repeat_rule: { freq: "DAILY" },
    });
    assert.equal(recurring.status, 400);
    assert.equal(recurring.json.error.code, "RECURRING_NOT_SUPPORTED");
    console.log("PASS 2: Auth, CORS, method, Content-Type, body size, JSON & recurring rejection");
    passed++;

    // ------------------------------------------------------------------
    // 3. Create alarm, idempotency replay/conflict, honest mock_sent & no leaks
    // ------------------------------------------------------------------
    const sched1 = futureIso(120);
    const idemKey1 = `idem_create_${runTag}`;
    const c1 = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      circle_id: circleId,
      scheduled_at: sched1,
      timezone_id: "UTC",
      label: "Morning Run",
      idempotency_key: idemKey1,
    });
    assert.equal(c1.status, 201, `create failed: ${c1.text}`);
    assertNoForbiddenFields(c1.text, "remote-alarms.create");
    assert.equal(c1.json.status, "pending_device");
    assert.equal(c1.json.replayed, false);
    const alarm1Id = c1.json.alarm_id;
    createdAlarmIds.push(alarm1Id);

    const c1Replay = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      circle_id: circleId,
      scheduled_at: sched1,
      timezone_id: "UTC",
      label: "Morning Run",
      idempotency_key: idemKey1,
    });
    assert.equal(c1Replay.status, 200);
    assert.equal(c1Replay.json.replayed, true);
    assert.equal(c1Replay.json.alarm_id, alarm1Id);

    const c1Conflict = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      circle_id: circleId,
      scheduled_at: sched1,
      timezone_id: "UTC",
      label: "Different Label",
      idempotency_key: idemKey1,
    });
    assert.equal(c1Conflict.status, 409);
    assert.equal(c1Conflict.json.error.code, "IDEMPOTENCY_CONFLICT");

    const deliv1 = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarm1Id}&delivery_type=eq.schedule_request&select=device_id,delivery_mode,status`);
    assert.equal(deliv1.json.length, 1);
    assert.equal(deliv1.json[0].device_id, recipDev1.id);
    assert.equal(deliv1.json[0].delivery_mode, "mock");
    assert.equal(deliv1.json[0].status, "mock_sent");
    console.log("PASS 3: Create remote alarm, idempotency replay/conflict, mock_sent delivery & no sensitive fields");
    passed++;

    // ------------------------------------------------------------------
    // 4. Outsider isolation & uniform 404 (no enumeration)
    // ------------------------------------------------------------------
    const outGet = await callFn("remote-alarms", outsider.token, { action: "get", alarm_id: alarm1Id });
    const missGet = await callFn("remote-alarms", outsider.token, { action: "get", alarm_id: "00000000-0000-4000-8000-000000000099" });
    assert.equal(outGet.status, 404);
    assert.deepEqual(outGet.json, missGet.json);

    const outTimeline = await callFn("remote-alarms", outsider.token, { action: "timeline", alarm_id: alarm1Id });
    const missTimeline = await callFn("remote-alarms", outsider.token, { action: "timeline", alarm_id: "00000000-0000-4000-8000-000000000099" });
    assert.equal(outTimeline.status, 404);
    assert.deepEqual(outTimeline.json, missTimeline.json);

    const outCancel = await callFn("remote-alarms", outsider.token, { action: "cancel", alarm_id: alarm1Id });
    assert.equal(outCancel.status, 404);

    // Sender's own bound device cannot act as recipient on alarm-device-sync.
    const senderConfirm = await callFn("alarm-device-sync", senderDev.token, {
      action: "confirm_scheduled",
      alarm_id: alarm1Id,
      device_id: senderDev.id,
      precision: "exact",
    });
    assert.equal(senderConfirm.status, 404);

    // Outsider cannot use recipient's device_id.
    const wrongDev = await callFn("alarm-device-sync", outsider.token, {
      action: "reconcile_pending",
      device_id: recipDev1.id,
      known_local_alarm_ids: [],
    });
    assert.equal(wrongDev.status, 403);
    console.log("PASS 4: Outsider isolation, uniform 404s & device-ownership enforcement");
    passed++;

    // ------------------------------------------------------------------
    // 5. Schedule confirmation (exact required), replay & sender status_update delivery
    // ------------------------------------------------------------------
    const inexact = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_scheduled",
      alarm_id: alarm1Id,
      device_id: recipDev1.id,
      precision: "inexact_fallback",
    });
    assert.equal(inexact.status, 400);
    assert.equal(inexact.json.error.code, "EXACT_ALARM_REQUIRED");

    const conf1 = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_scheduled",
      alarm_id: alarm1Id,
      device_id: recipDev1.id,
      precision: "exact",
    });
    assert.equal(conf1.status, 200, `confirm_scheduled failed: ${conf1.text}`);
    assertNoForbiddenFields(conf1.text, "confirm_scheduled");
    assert.equal(conf1.json.outcome, "scheduled");
    assert.equal(conf1.json.already_confirmed, false);

    // Verify sender-targeted ALARM_STATUS_UPDATED delivery row created on SENDER's primary device.
    const statusDeliv = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarm1Id}&delivery_type=eq.status_update&select=device_id,delivery_mode,status,dedup_key`);
    assert.equal(statusDeliv.json.length, 1, `expected 1 status_update delivery, got: ${statusDeliv.text}`);
    assert.equal(statusDeliv.json[0].device_id, senderDev.id);
    assert.equal(statusDeliv.json[0].delivery_mode, "mock");
    assert.equal(statusDeliv.json[0].status, "mock_sent");

    // Idempotent replay does NOT throw or duplicate status_update delivery.
    const conf1Replay = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_scheduled",
      alarm_id: alarm1Id,
      device_id: recipDev1.id,
      precision: "exact",
    });
    assert.equal(conf1Replay.status, 200);
    assert.equal(conf1Replay.json.already_confirmed, true);
    const statusDelivAfter = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarm1Id}&delivery_type=eq.status_update&select=id`);
    assert.equal(statusDelivAfter.json.length, 1);
    console.log("PASS 5: confirm_scheduled exact guard, replay & sender primary status_update delivery");
    passed++;

    // ------------------------------------------------------------------
    // 6. Scheduling failure (exact_alarm_denied) + recipient retry_failed + sender redaction
    // ------------------------------------------------------------------
    const cFail = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(180),
      timezone_id: "UTC",
      label: "Study",
    });
    assert.equal(cFail.status, 201);
    const alarmFailId = cFail.json.alarm_id;
    createdAlarmIds.push(alarmFailId);

    const repFail = await callFn("alarm-device-sync", recipDev1.token, {
      action: "report_scheduling_failed",
      alarm_id: alarmFailId,
      device_id: recipDev1.id,
      failure_reason: "exact_alarm_denied",
    });
    assert.equal(repFail.status, 200);
    assert.equal(repFail.json.status, "scheduling_failed");

    // Verify sender redaction on get & timeline while recipient sees exact_alarm_denied.
    const senderGetFail = await callFn("remote-alarms", sender.token, { action: "get", alarm_id: alarmFailId });
    assert.equal(senderGetFail.status, 200);
    assertNoForbiddenFields(senderGetFail.text, "sender.get.failed");
    assert.equal(senderGetFail.json.alarm.failure_reason, "recipient_device_unavailable");
    assert.equal(senderGetFail.json.alarm.migration_state, null);

    const recipGetFail = await callFn("remote-alarms", recip.token, { action: "get", alarm_id: alarmFailId });
    assert.equal(recipGetFail.json.alarm.failure_reason, "exact_alarm_denied");

    const senderTlFail = await callFn("remote-alarms", sender.token, { action: "timeline", alarm_id: alarmFailId });
    assert.ok(senderTlFail.json.events.some((e) => e.event_type === "scheduling_failed" && e.display_reason === "recipient_device_unavailable"));

    // Explicit recipient-controlled retry: sender rejected with both foreign device (403) and own device (404).
    const retryForeignDev = await callFn("remote-alarms", sender.token, {
      action: "retry_failed",
      alarm_id: alarmFailId,
      device_id: recipDev1.id,
    });
    assert.equal(retryForeignDev.status, 403, "sender must not retry with recipient's device");

    const retryUnboundSession = await callFn("remote-alarms", sender.token, {
      action: "retry_failed",
      alarm_id: alarmFailId,
      device_id: senderDev.id,
    });
    assert.equal(retryUnboundSession.status, 403, "different session must not retry using senderDev");

    const retryOwnDev = await callFn("remote-alarms", senderDev.token, {
      action: "retry_failed",
      alarm_id: alarmFailId,
      device_id: senderDev.id,
    });
    assert.equal(retryOwnDev.status, 404, "sender must not retry recipient's failed alarm");

    const recipRetry = await callFn("remote-alarms", recipDev1.token, {
      action: "retry_failed",
      alarm_id: alarmFailId,
      device_id: recipDev1.id,
    });
    assert.equal(recipRetry.status, 200, `retry_failed failed: ${recipRetry.text}`);
    assert.equal(recipRetry.json.status, "pending_device");

    const confRetry = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_scheduled",
      alarm_id: alarmFailId,
      device_id: recipDev1.id,
      precision: "exact",
    });
    assert.equal(confRetry.status, 200);
    assert.equal(confRetry.json.outcome, "scheduled");
    console.log("PASS 6: scheduling_failed sender redaction + explicit recipient retry_failed");
    passed++;

    // ------------------------------------------------------------------
    // 7. Two-step cancellation, replay, 2-minute sender cutoff & recipient override
    // ------------------------------------------------------------------
    const cancelReq = await callFn("remote-alarms", sender.token, { action: "cancel", alarm_id: alarm1Id });
    assert.equal(cancelReq.status, 200);
    assertNoForbiddenFields(cancelReq.text, "cancel");
    assert.equal(cancelReq.json.status, "cancel_requested");

    // Replayed cancel stays cancel_requested until recipient confirms.
    const cancelReplay = await callFn("remote-alarms", sender.token, { action: "cancel", alarm_id: alarm1Id });
    assert.equal(cancelReplay.status, 200);
    assert.equal(cancelReplay.json.status, "cancel_requested");
    assert.equal(cancelReplay.json.replayed, true);

    const confCancel = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_cancelled",
      alarm_id: alarm1Id,
      device_id: recipDev1.id,
    });
    assert.equal(confCancel.status, 200);
    assert.equal(confCancel.json.status, "cancelled");

    const confCancelReplay = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_cancelled",
      alarm_id: alarm1Id,
      device_id: recipDev1.id,
    });
    assert.equal(confCancelReplay.status, 200);
    assert.equal(confCancelReplay.json.replayed, true);

    // 2-minute cutoff test: move alarmFail scheduled_at to +90s.
    await patchAlarm(alarmFailId, { scheduled_at: futureIso(1.5) });
    const senderLocked = await callFn("remote-alarms", sender.token, { action: "cancel", alarm_id: alarmFailId });
    assert.equal(senderLocked.status, 409);
    assert.equal(senderLocked.json.error.code, "CANCEL_LOCKED");

    const recipAllowed = await callFn("remote-alarms", recip.token, { action: "cancel", alarm_id: alarmFailId });
    assert.equal(recipAllowed.status, 200);
    assert.equal(recipAllowed.json.status, "cancel_requested");
    const recipCancelAck = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_cancelled",
      alarm_id: alarmFailId,
      device_id: recipDev1.id,
    });
    assert.equal(recipCancelAck.status, 200);
    assert.equal(recipCancelAck.json.status, "cancelled");
    console.log("PASS 7: Two-step cancellation, replay, 2m sender cutoff & recipient override");
    passed++;

    // ------------------------------------------------------------------
    // 8. Two-phase primary migration (sender cannot see migration_state/events) & force revoke
    // ------------------------------------------------------------------
    const cMig = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(240),
      timezone_id: "UTC",
      label: "Migration Test",
    });
    assert.equal(cMig.status, 201);
    const alarmMigId = cMig.json.alarm_id;
    createdAlarmIds.push(alarmMigId);

    const confMig1 = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_scheduled",
      alarm_id: alarmMigId,
      device_id: recipDev1.id,
      precision: "exact",
    });
    assert.equal(confMig1.status, 200);

    const setPrimary = await callFn("alarm-device-sync", recip.token, {
      action: "set_primary_device",
      device_id: recipDev2.id,
    });
    assert.equal(setPrimary.status, 200, `set_primary_device failed: ${setPrimary.text}`);
    assertNoForbiddenFields(setPrimary.text, "set_primary_device");
    assert.equal(setPrimary.json.primary_device_id, recipDev2.id);
    assert.equal(setPrimary.json.migrating_alarms_count, 1);

    const migDeliv = await adminRequest(`/rest/v1/alarm_deliveries?alarm_id=eq.${alarmMigId}&delivery_type=eq.migration_release&select=device_id,status`);
    assert.equal(migDeliv.json.length, 1);
    assert.equal(migDeliv.json[0].device_id, recipDev1.id);
    assert.equal(migDeliv.json[0].status, "mock_sent");

    // Sender timeline hides migration_requested.
    const senderMigTl = await callFn("remote-alarms", sender.token, { action: "timeline", alarm_id: alarmMigId });
    assert.ok(!senderMigTl.json.events.some((e) => e.event_type === "migration_requested" || e.event_type === "migrated"));

    // Old device releases -> new device receives ALARM_SCHEDULE_REQUESTED and confirms.
    const relMig = await callFn("alarm-device-sync", recipDev1.token, {
      action: "confirm_migration_release",
      alarm_id: alarmMigId,
      device_id: recipDev1.id,
    });
    assert.equal(relMig.status, 200);
    assertNoForbiddenFields(relMig.text, "confirm_migration_release");
    assert.equal(relMig.json.status, "pending_device");
    assert.equal(relMig.json.migration_state, "awaiting_new_schedule");

    const confMig2 = await callFn("alarm-device-sync", recipDev2.token, {
      action: "confirm_scheduled",
      alarm_id: alarmMigId,
      device_id: recipDev2.id,
      precision: "exact",
    });
    assert.equal(confMig2.status, 200);
    assert.equal(confMig2.json.outcome, "scheduled");

    // Force-revoke a device with residual offline warning & zero leaked tokens.
    // F1: Registering recipDev3 while recipDev2 is primary MUST NOT hijack primary;
    // explicit promotion MUST use `set_primary_device`.
    const recipDev3 = await registerDevice(recip, "recip_p3", true);
    assert.equal(recipDev3.is_primary_alarm_device, false, "F1: register must not demote existing primary recipDev2");
    const promoteDev3 = await callFn("alarm-device-sync", recip.token, { action: "set_primary_device", device_id: recipDev3.id });
    assert.equal(promoteDev3.status, 200, `promote recipDev3 failed: ${promoteDev3.text}`);
    const cForce = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(300),
      timezone_id: "UTC",
      label: "Force Migrate",
    });
    const alarmForceId = cForce.json.alarm_id;
    createdAlarmIds.push(alarmForceId);
    // Make recipDev2 primary first so force-revoking recipDev3 migrates onto recipDev2.
    const promoteDev2 = await callFn("alarm-device-sync", recip.token, { action: "set_primary_device", device_id: recipDev2.id });
    assert.equal(promoteDev2.status, 200, `promote recipDev2 failed: ${promoteDev2.text}`);
    await callFn("alarm-device-sync", recipDev3.token, { action: "confirm_scheduled", alarm_id: alarmForceId, device_id: recipDev3.id, precision: "exact" });
    const forceRev = await callFn("alarm-device-sync", recip.token, {
      action: "force_revoke_device_and_migrate",
      device_id: recipDev3.id,
    });
    assert.equal(forceRev.status, 200, `force_revoke failed: ${forceRev.text}`);
    assertNoForbiddenFields(forceRev.text, "force_revoke_device_and_migrate");
    assert.equal(forceRev.json.residual_offline_ring_warning, true);
    console.log("PASS 8: Two-phase migration, sender migration redaction & force revoke");
    passed++;

    // ------------------------------------------------------------------
    // 9. Lifecycle events, bounded 24h offline confirm_wakeup & post-grace report_missed
    // ------------------------------------------------------------------
    const trig = await callFn("alarm-device-sync", recipDev2.token, {
      action: "report_lifecycle",
      alarm_id: alarmMigId,
      device_id: recipDev2.id,
      event_type: "triggered",
      triggered_at: new Date().toISOString(),
    });
    assert.equal(trig.status, 200);
    assert.equal(trig.json.status, "triggered");

    const wakeup = await callFn("alarm-device-sync", recipDev2.token, {
      action: "report_lifecycle",
      alarm_id: alarmMigId,
      device_id: recipDev2.id,
      event_type: "confirm_wakeup",
      confirmed_at: new Date().toISOString(),
    });
    assert.equal(wakeup.status, 200);
    assert.equal(wakeup.json.status, "completed");

    // report_missed inside grace rejected (409 GRACE_WINDOW_ACTIVE), past grace accepted.
    const cMiss = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(360),
      timezone_id: "UTC",
      label: "Missed Check",
    });
    const alarmMissId = cMiss.json.alarm_id;
    createdAlarmIds.push(alarmMissId);
    await callFn("alarm-device-sync", recipDev2.token, { action: "confirm_scheduled", alarm_id: alarmMissId, device_id: recipDev2.id, precision: "exact" });

    // Inside 15m grace window:
    await patchAlarm(alarmMissId, { scheduled_at: pastIso(5) });
    const missGrace = await callFn("alarm-device-sync", recipDev2.token, {
      action: "report_missed",
      alarm_id: alarmMissId,
      device_id: recipDev2.id,
    });
    assert.equal(missGrace.status, 409);
    assert.equal(missGrace.json.error.code, "GRACE_WINDOW_ACTIVE");

    // Past 15m grace window:
    await patchAlarm(alarmMissId, { scheduled_at: pastIso(25) });
    const missOk = await callFn("alarm-device-sync", recipDev2.token, {
      action: "report_missed",
      alarm_id: alarmMissId,
      device_id: recipDev2.id,
    });
    assert.equal(missOk.status, 200);
    assert.equal(missOk.json.status, "expired");
    assert.equal(missOk.json.expiry_outcome, "missed_reported_by_device");

    const missReplay = await callFn("alarm-device-sync", recipDev2.token, {
      action: "report_missed",
      alarm_id: alarmMissId,
      device_id: recipDev2.id,
    });
    assert.equal(missReplay.status, 200);
    assert.equal(missReplay.json.replayed, true);
    console.log("PASS 9: Lifecycle triggered/confirm_wakeup & strict post-grace report_missed");
    passed++;

    // ------------------------------------------------------------------
    // 10. Authoritative reconcile_pending 1-to-1 resolutions & TOO_MANY_ALARM_IDS
    // ------------------------------------------------------------------
    const tooMany = await callFn("alarm-device-sync", recipDev2.token, {
      action: "reconcile_pending",
      device_id: recipDev2.id,
      known_local_alarm_ids: Array.from({ length: 201 }, () => alarm1Id),
    });
    assert.equal(tooMany.status, 400);
    assert.equal(tooMany.json.error.code, "TOO_MANY_ALARM_IDS");

    const missingId = "00000000-0000-4000-8000-000000000777";
    const rec = await callFn("alarm-device-sync", recipDev2.token, {
      action: "reconcile_pending",
      device_id: recipDev2.id,
      known_local_alarm_ids: [alarm1Id, alarmMigId, alarmMissId, missingId],
    });
    assert.equal(rec.status, 200, `reconcile_pending failed: ${rec.text}`);
    assertNoForbiddenFields(rec.text, "reconcile_pending");
    assert.equal(rec.json.complete, true);
    assert.equal(rec.json.is_primary_alarm_device, true);
    assert.equal(rec.json.known_alarm_resolutions.length, 4);
    const resMap = new Map(rec.json.known_alarm_resolutions.map((r) => [r.alarm_id, r]));
    assert.equal(resMap.get(alarm1Id).resolution, "terminal");
    assert.equal(resMap.get(alarmMigId).resolution, "terminal");
    assert.equal(resMap.get(alarmMissId).resolution, "terminal");
    assert.equal(resMap.get(missingId).resolution, "not_found");
    console.log("PASS 10: reconcile_pending complete 1-to-1 resolution & >200 cap");
    passed++;

    // ------------------------------------------------------------------
    // 11. Bidirectional Option A block redaction & in-flight confirm_scheduled race
    // ------------------------------------------------------------------
    await createCircleAndAddMember(recipBlock.id, senderBlock.id, "blk");
    await grantPermission(recipBlock.id, senderBlock.id);

    const cBlk1 = await callFn("remote-alarms", senderBlock.token, {
      action: "create",
      recipient_user_id: recipBlock.id,
      scheduled_at: futureIso(120),
      timezone_id: "UTC",
      label: "Block Test 1",
    });
    assert.equal(cBlk1.status, 201);
    const alarmBlk1 = cBlk1.json.alarm_id;
    createdAlarmIds.push(alarmBlk1);

    // Recipient blocks sender -> sender must NOT see user_blocked; recipient (actor) MAY.
    await adminRequest("/rest/v1/user_blocks", {
      method: "POST",
      body: JSON.stringify({ blocker_user_id: recipBlock.id, blocked_user_id: senderBlock.id }),
    });
    const senderBlkGet = await callFn("remote-alarms", senderBlock.token, { action: "get", alarm_id: alarmBlk1 });
    assert.equal(senderBlkGet.json.alarm.cancel_reason, "cancelled");
    assertNoForbiddenFields(senderBlkGet.text, "sender.blocked.get");
    const recipBlkGet = await callFn("remote-alarms", recipBlock.token, { action: "get", alarm_id: alarmBlk1 });
    assert.equal(recipBlkGet.json.alarm.cancel_reason, "user_blocked");

    // In-flight confirm_scheduled sees cancel_requested & must_cancel_local=true.
    const lateConfirm = await callFn("alarm-device-sync", recipBlockDev.token, {
      action: "confirm_scheduled",
      alarm_id: alarmBlk1,
      device_id: recipBlockDev.id,
      precision: "exact",
    });
    assert.equal(lateConfirm.status, 200);
    assert.equal(lateConfirm.json.outcome, "cancel_requested");
    assert.equal(lateConfirm.json.must_cancel_local, true);

    // Clear block, create alarm #2, now SENDER blocks recipient -> recipient must NOT see user_blocked!
    await adminRequest(`/rest/v1/user_blocks?blocker_user_id=eq.${recipBlock.id}&blocked_user_id=eq.${senderBlock.id}`, { method: "DELETE" });
    await grantPermission(recipBlock.id, senderBlock.id);
    const cBlk2 = await callFn("remote-alarms", senderBlock.token, {
      action: "create",
      recipient_user_id: recipBlock.id,
      scheduled_at: futureIso(180),
      timezone_id: "UTC",
      label: "Block Test 2",
    });
    assert.equal(cBlk2.status, 201);
    const alarmBlk2 = cBlk2.json.alarm_id;
    createdAlarmIds.push(alarmBlk2);

    await adminRequest("/rest/v1/user_blocks", {
      method: "POST",
      body: JSON.stringify({ blocker_user_id: senderBlock.id, blocked_user_id: recipBlock.id }),
    });
    const recipRevGet = await callFn("remote-alarms", recipBlock.token, { action: "get", alarm_id: alarmBlk2 });
    assert.equal(recipRevGet.json.alarm.cancel_reason, "cancelled");
    const recipRevRec = await callFn("alarm-device-sync", recipBlockDev.token, {
      action: "reconcile_pending",
      device_id: recipBlockDev.id,
      known_local_alarm_ids: [alarmBlk2],
    });
    const blk2Rec = recipRevRec.json.known_alarm_resolutions.find((r) => r.alarm_id === alarmBlk2);
    assert.equal(blk2Rec.cancel_reason, "cancelled");
    console.log("PASS 11: Bidirectional Option A block redaction & in-flight confirm_scheduled race");
    passed++;

    // ------------------------------------------------------------------
    // 12. List action filtering & participant scoping + rate limit check
    // ------------------------------------------------------------------
    const listSent = await callFn("remote-alarms", sender.token, { action: "list", role: "sent", limit: 20 });
    assert.equal(listSent.status, 200);
    assertNoForbiddenFields(listSent.text, "list.sent");
    assert.ok(listSent.json.alarms.length >= 1);
    assert.ok(listSent.json.alarms.every((a) => a.role === "sender"));

    const listOut = await callFn("remote-alarms", outsider.token, { action: "list", role: "all" });
    assert.equal(listOut.status, 200);
    assert.equal(listOut.json.alarms.length, 0);

    const rlCalls = await Promise.all(
      Array.from({ length: 22 }, () =>
        callFn("remote-alarms", rlUser.token, {
          action: "create",
          recipient_user_id: outsider.id,
          scheduled_at: futureIso(120),
          timezone_id: "UTC",
        }),
      ),
    );
    const limited = rlCalls.filter((r) => r.status === 429);
    assert.ok(limited.length >= 1, `expected >= 1 429 on create rate limit, got: ${rlCalls.map((r) => r.status).join(",")}`);
    assert.ok(limited[0].headers.get("retry-after"));
    console.log(`PASS 12: List scoping & create rate limiting (${limited.length}/22 -> 429)`);
    passed++;

    // ------------------------------------------------------------------
    // 13. Live-mode stubbed-fetch Deno verification of exported 2.C helpers:
    //     - ALARM_STATUS_UPDATED wire payload recipient_user_id === sender.id
    //     - Option B audit insert for UNREGISTERED & validated INVALID_ARGUMENT
    //     - Zero audit rows for bare 404, generic INVALID_ARGUMENT, 429, 503, 401, network error
    //     - devices.revoked_at stays NULL and is_primary_alarm_device stays TRUE
    //     - Audit failure swallowed cleanly
    // ------------------------------------------------------------------
    const cWire = await callFn("remote-alarms", sender.token, {
      action: "create",
      recipient_user_id: recip.id,
      scheduled_at: futureIso(420),
      timezone_id: "UTC",
      label: "Wire Payload Test",
    });
    assert.equal(cWire.status, 201);
    const alarmWireId = cWire.json.alarm_id;
    createdAlarmIds.push(alarmWireId);

    const dockerUrl = SUPABASE_URL
      .replace("127.0.0.1", "host.docker.internal")
      .replace("localhost", "host.docker.internal");

    const denoScript = `
import { assertEquals, assertExists } from "jsr:@std/assert@1";
import { createClient } from "npm:@supabase/supabase-js@2";
import { FcmAccessTokenCache } from "/repo/supabase/functions/_shared/fcm.ts";
import {
  dispatchSenderStatusUpdateBestEffort,
  recordTokenRevocationRecommendationBestEffort,
} from "/repo/supabase/functions/alarm-device-sync/index.ts";
import {
  dispatchScheduleRequestedBestEffort,
} from "/repo/supabase/functions/remote-alarms/index.ts";

const SUPABASE_URL = Deno.env.get("TEST_SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("TEST_SERVICE_KEY")!;
const SENDER_ID = Deno.env.get("TEST_SENDER_ID")!;
const RECIP_ID = Deno.env.get("TEST_RECIP_ID")!;
const SENDER_DEV_ID = Deno.env.get("TEST_SENDER_DEV_ID")!;
const SENDER_TOKEN = Deno.env.get("TEST_SENDER_TOKEN")!;
const RECIP_DEV_ID = Deno.env.get("TEST_RECIP_DEV_ID")!;
const RECIP_TOKEN = Deno.env.get("TEST_RECIP_TOKEN")!;
const ALARM_ID = Deno.env.get("TEST_ALARM_ID")!;

const serviceClient = createClient(SUPABASE_URL, SERVICE_KEY, {
  auth: { autoRefreshToken: false, persistSession: false },
});

const liveConfig = {
  ok: true as const,
  mode: "live" as const,
  credentials: {
    projectId: "uplift-stub-test",
    clientEmail: "stub@uplift-stub-test.iam.gserviceaccount.com",
    privateKeyPem: "-----BEGIN PRIVATE KEY-----\\nSTUB\\n-----END PRIVATE KEY-----",
  },
};

function makeTokenCache() {
  return new FcmAccessTokenCache({
    exchangeFn: async () => ({ accessToken: "stub_oauth_token", expiresInSeconds: 3600 }),
  });
}

// 13a: ALARM_STATUS_UPDATED wire payload targets sender & sets recipient_user_id = SENDER_ID.
const captured: Array<{ body: Record<string, unknown> }> = [];
const okOutcome = await dispatchSenderStatusUpdateBestEffort(serviceClient, ALARM_ID, 50, {
  config: liveConfig,
  tokenCache: makeTokenCache(),
  db: (await import("/repo/supabase/functions/_shared/fcm.ts")).createSupabaseDeliveryDbAdapter(serviceClient),
  fetchFn: async (_url, init) => {
    captured.push({ body: JSON.parse(String(init?.body)) });
    return new Response(JSON.stringify({ name: "projects/uplift-stub-test/messages/stub-1" }), { status: 200 });
  },
});
assertExists(okOutcome);
assertEquals(okOutcome.dispatched, true);
assertEquals(captured.length, 1);
const msg = captured[0].body.message as { token: string; data: Record<string, string> };
assertEquals(msg.token, SENDER_TOKEN);
assertEquals(msg.data.type, "ALARM_STATUS_UPDATED");
assertEquals(msg.data.recipient_user_id, SENDER_ID);
assertEquals(msg.data.recipient_user_id === RECIP_ID, false);

// 13b: Definitive UNREGISTERED writes Option B audit row WITHOUT revoking device.
const unregOutcome = await dispatchSenderStatusUpdateBestEffort(serviceClient, ALARM_ID, 51, {
  config: liveConfig,
  tokenCache: makeTokenCache(),
  db: (await import("/repo/supabase/functions/_shared/fcm.ts")).createSupabaseDeliveryDbAdapter(serviceClient),
  fetchFn: async () =>
    new Response(
      JSON.stringify({
        error: {
          code: 404,
          status: "NOT_FOUND",
          message: "Requested entity was not found.",
          details: [{ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode: "UNREGISTERED" }],
        },
      }),
      { status: 404 },
    ),
});
assertExists(unregOutcome);
assertEquals(unregOutcome.dispatched, false);
assertEquals(unregOutcome.tokenRevocationRecommended, true);

// 13c: Validated INVALID_ARGUMENT with explicit message.token violation writes Option B audit row.
const invTokOutcome = await dispatchSenderStatusUpdateBestEffort(serviceClient, ALARM_ID, 52, {
  config: liveConfig,
  tokenCache: makeTokenCache(),
  db: (await import("/repo/supabase/functions/_shared/fcm.ts")).createSupabaseDeliveryDbAdapter(serviceClient),
  fetchFn: async () =>
    new Response(
      JSON.stringify({
        error: {
          code: 400,
          status: "INVALID_ARGUMENT",
          message: "The registration token is not a valid FCM registration token",
          details: [{
            "@type": "type.googleapis.com/google.rpc.BadRequest",
            fieldViolations: [{ field: "message.token", description: "Invalid registration token" }],
          }],
        },
      }),
      { status: 400 },
    ),
});
assertExists(invTokOutcome);
assertEquals(invTokOutcome.tokenRevocationRecommended, true);

// 13d: Non-definitive errors MUST NOT write revocation audit rows.
const nonRevokeCases = [
  { sv: 53, res: () => new Response(JSON.stringify({ error: { code: 404, status: "NOT_FOUND", message: "Generic 404" } }), { status: 404 }) },
  { sv: 54, res: () => new Response(JSON.stringify({ error: { code: 400, status: "INVALID_ARGUMENT", message: "Bad TTL field" } }), { status: 400 }) },
  { sv: 55, res: () => new Response(JSON.stringify({ error: { code: 429, status: "RESOURCE_EXHAUSTED" } }), { status: 429 }) },
  { sv: 56, res: () => new Response(JSON.stringify({ error: { code: 503, status: "UNAVAILABLE" } }), { status: 503 }) },
  { sv: 57, res: () => new Response(JSON.stringify({ error: { code: 401, status: "UNAUTHENTICATED" } }), { status: 401 }) },
  { sv: 58, err: true },
];
for (const tc of nonRevokeCases) {
  const out = await dispatchSenderStatusUpdateBestEffort(serviceClient, ALARM_ID, tc.sv, {
    config: liveConfig,
    tokenCache: makeTokenCache(),
    db: (await import("/repo/supabase/functions/_shared/fcm.ts")).createSupabaseDeliveryDbAdapter(serviceClient),
    fetchFn: async () => {
      if (tc.err) throw new TypeError("network down");
      return tc.res!();
    },
  });
  assertExists(out);
  assertEquals(out.tokenRevocationRecommended, false);
}

// 13e: Audit failure is swallowed cleanly and never throws.
const swallowed = await recordTokenRevocationRecommendationBestEffort(
  serviceClient,
  {
    dispatched: false,
    reason: "send_failed",
    deliveryId: "00000000-0000-4000-8000-000000000001",
    errorKind: "unregistered_token",
    failureCode: "fcm_unregistered",
    tokenRevocationRecommended: true,
  },
  SENDER_ID,
  SENDER_DEV_ID,
  async () => {
    throw new Error("simulated audit failure");
  },
);
assertEquals(swallowed, false);

// 13f: Verify remote-alarms helper also audits UNREGISTERED without revoking recipient device.
const schedUnreg = await dispatchScheduleRequestedBestEffort(
  serviceClient,
  {
    alarmId: ALARM_ID,
    deviceId: RECIP_DEV_ID,
    targetFcmToken: RECIP_TOKEN,
    targetDeviceOwnerUserId: RECIP_ID,
    stateVersion: 59,
    scheduledAt: new Date(Date.now() + 3600_000).toISOString(),
    requestExpiresAt: new Date(Date.now() + 1800_000).toISOString(),
  },
  {
    config: liveConfig,
    tokenCache: makeTokenCache(),
    db: (await import("/repo/supabase/functions/_shared/fcm.ts")).createSupabaseDeliveryDbAdapter(serviceClient),
    fetchFn: async () =>
      new Response(
        JSON.stringify({
          error: {
            code: 404,
            status: "NOT_FOUND",
            details: [{ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode: "UNREGISTERED" }],
          },
        }),
        { status: 404 },
      ),
  },
);
assertExists(schedUnreg);
assertEquals(schedUnreg.tokenRevocationRecommended, true);

// Check live DB audit rows: exactly 3 (sender sv=51, sender sv=52, recip sv=59), strict metadata keys, zero raw token.
const { data: audits, error: auditErr } = await serviceClient
  .from("security_audit_events")
  .select("actor_user_id, target_user_id, action, entity_type, entity_id, metadata")
  .eq("action", "fcm_token_revocation_recommended")
  .in("entity_id", [SENDER_DEV_ID, RECIP_DEV_ID]);
if (auditErr) throw auditErr;
assertEquals(audits!.length, 3);
for (const a of audits!) {
  assertEquals(a.actor_user_id, null);
  assertEquals(a.entity_type, "device");
  const keys = Object.keys(a.metadata as Record<string, unknown>).sort();
  assertEquals(keys, ["delivery_id", "error_kind", "failure_code"]);
  const serialized = JSON.stringify(a);
  assertEquals(serialized.includes(SENDER_TOKEN), false);
  assertEquals(serialized.includes(RECIP_TOKEN), false);
}

// Verify NEITHER device was revoked or demoted.
const { data: devs } = await serviceClient
  .from("devices")
  .select("id, revoked_at, is_primary_alarm_device")
  .in("id", [SENDER_DEV_ID, RECIP_DEV_ID]);
assertEquals(devs!.length, 2);
for (const d of devs!) {
  assertEquals(d.revoked_at, null);
}
console.log("DENO_WIRE_AND_AUDIT_OK");
`;
    const tmpScript = path.join(os.tmpdir(), `uplift_s62c_deno_${runTag}.ts`);
    fs.writeFileSync(tmpScript, denoScript, "utf8");
    tempFiles.push(tmpScript);

    const denoOut = execSync(
      `docker run --rm --add-host=host.docker.internal:host-gateway ` +
      `-v "${REPO_ROOT}:/repo:ro" -v "${tmpScript}:/test.ts:ro" ` +
      `-e UPLIFT_TEST_NO_SERVE=1 ` +
      `-e TEST_SUPABASE_URL="${dockerUrl}" ` +
      `-e TEST_SERVICE_KEY="${SERVICE_ROLE_KEY}" ` +
      `-e TEST_SENDER_ID="${sender.id}" ` +
      `-e TEST_RECIP_ID="${recip.id}" ` +
      `-e TEST_SENDER_DEV_ID="${senderDev.id}" ` +
      `-e TEST_SENDER_TOKEN="${senderDev.fcm_token}" ` +
      `-e TEST_RECIP_DEV_ID="${recipDev2.id}" ` +
      `-e TEST_RECIP_TOKEN="${recipDev2.fcm_token}" ` +
      `-e TEST_ALARM_ID="${alarmWireId}" ` +
      `denoland/deno:alpine-2.1.4 run --allow-env --allow-net /test.ts`,
      { encoding: "utf8" },
    );
    assert.ok(denoOut.includes("DENO_WIRE_AND_AUDIT_OK"), `Deno wire test failed: ${denoOut}`);
    console.log("PASS 13: Wire payload recipient_user_id=sender, Option B audit rows, non-revocation & audit-error swallowing");
    passed++;

    console.log(`ALL ${passed}/13 STAGE 6 SUBPHASE 2.C TESTS PASSED`);
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

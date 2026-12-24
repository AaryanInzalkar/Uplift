/**
 * Uplift Stage 6 — Subphase 2.D Comprehensive Test Suite:
 * User Safety Edge Function & Circle Post-Commit Trigger-Cancellation FCM Hooks
 *
 * Tests `user-safety`, `circle-members`, and `circles` against local Supabase
 * (http://127.0.0.1:54321) with FCM_MODE=mock, plus direct failure-isolation and
 * chunking checks via Dockerized Deno importing the real exported helpers.
 *
 * NOTE: Uses mock FCM only — does NOT claim real Firebase delivery.
 * Cleans up ONLY its own ephemeral test users/rows in `finally` (no DB reset).
 */

import assert from "node:assert/strict";
import { execSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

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
const REPO_ROOT = process.cwd();

const createdUserIds = [];
const createdAlarmIds = [];
const createdCircleIds = [];
const tempFiles = [];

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
  const email = `s62d_${label}_${runTag}@example.test`;
  const password = "TestPass123!";
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: `S62D ${label}` },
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

function assertNoForbiddenSafetyFields(text, label) {
  for (const forbidden of [
    "fcm_token",
    "target_fcm_token",
    "affected_alarms",
    "delivery_id",
    "claim_token",
    "cancel_targets",
    "device_id",
    "tokenRevocationRecommended",
    "SERVICE_ROLE",
  ]) {
    assert.ok(!text.includes(forbidden), `${label} leaked forbidden field '${forbidden}': ${text}`);
  }
}

async function registerDevice(userId, tag) {
  return await rpcService("upsert_device_registration", {
    p_user_id: userId,
    p_platform: "android",
    p_fcm_token: `s62d_tok_${tag}_${runTag}`,
    p_device_name: `S62D ${tag}`,
    p_is_primary_alarm_device: true,
    p_notifications_enabled: true,
    p_exact_alarm_available: true,
  });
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

async function createCircle(ownerId, tag) {
  const circle = await rpcService("create_circle_tx", {
    p_owner_id: ownerId,
    p_name: `S62D ${tag} ${runTag}`,
    p_description: "Test",
    p_idempotency_key: `s62d-c-${tag}-${runTag}`,
  });
  createdCircleIds.push(circle.id);
  return circle.id;
}

async function addMember(circleId, userId, role = "member") {
  const res = await adminRequest("/rest/v1/circle_members", {
    method: "POST",
    body: JSON.stringify({ circle_id: circleId, user_id: userId, role }),
  });
  assert.ok(res.status >= 200 && res.status < 300, `addMember failed: ${res.text}`);
}

async function grantPermission(recipId, senderId) {
  await rpcService("upsert_alarm_permission_tx", {
    p_recipient_id: recipId,
    p_sender_id: senderId,
    p_enabled: true,
    p_daily_limit_override: 10,
    p_minimum_interval_override: 0,
    p_max_days_ahead_override: 14,
  });
}

async function createAlarm(senderId, recipId, offsetMinutes, tag, circleId = null) {
  const res = await rpcService("request_remote_alarm_tx", {
    p_sender_id: senderId,
    p_recipient_id: recipId,
    p_scheduled_at: new Date(Date.now() + offsetMinutes * 60_000).toISOString(),
    p_timezone_id: "UTC",
    p_label: `S62D ${tag}`,
    p_circle_id: circleId,
    p_repeat_rule: null,
    p_idempotency_key: `s62d-a-${tag}-${runTag}`,
    p_request_hash: `hash_${tag}`,
  });
  createdAlarmIds.push(res.alarm_id);
  return res.alarm_id;
}

async function getAlarmStatus(alarmId) {
  const res = await adminRequest(`/rest/v1/alarms?id=eq.${alarmId}&select=status,cancel_reason`);
  assert.equal(res.status, 200);
  return res.json[0];
}

async function getCancelDeliveries(alarmId) {
  const res = await adminRequest(
    `/rest/v1/alarm_deliveries?alarm_id=eq.${alarmId}&delivery_type=eq.cancel_request&select=id,device_id,delivery_mode,status`,
  );
  assert.equal(res.status, 200);
  return res.json;
}

async function getPermissionEnabled(recipId, senderId) {
  const res = await adminRequest(
    `/rest/v1/alarm_permissions?recipient_user_id=eq.${recipId}&sender_user_id=eq.${senderId}&select=enabled,revoked_at`,
  );
  assert.equal(res.status, 200);
  return res.json[0] ?? null;
}

async function getAuditEvents(actorId, targetId, action) {
  const res = await adminRequest(
    `/rest/v1/security_audit_events?actor_user_id=eq.${actorId}&target_user_id=eq.${targetId}&action=eq.${action}&select=id,metadata`,
  );
  assert.equal(res.status, 200);
  return res.json;
}

async function cleanup() {
  for (const tmp of tempFiles) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
  }
  for (const uid of createdUserIds) {
    await adminRequest(`/rest/v1/security_audit_events?or=(actor_user_id.eq.${uid},target_user_id.eq.${uid})`, { method: "DELETE" });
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
}

async function main() {
  let passed = 0;
  try {
    // 1. Static guard: zero revoke_device_registration or direct devices mutations in 2.D files.
    for (const rel of [
      "supabase/functions/user-safety/index.ts",
      "supabase/functions/circle-members/index.ts",
      "supabase/functions/circles/index.ts",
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

    const uA = await createConfirmedUser("a");
    const uB = await createConfirmedUser("b");
    const uC = await createConfirmedUser("c");
    const uD = await createConfirmedUser("d");
    const uE = await createConfirmedUser("e");
    const uRL = await createConfirmedUser("rl");

    for (const u of [uA, uB, uC, uD, uE]) {
      await relaxSettings(u.id);
    }
    const devA = await registerDevice(uA.id, "a");
    const devB = await registerDevice(uB.id, "b");
    const devC = await registerDevice(uC.id, "c");
    const devD = await registerDevice(uD.id, "d");
    const devE = await registerDevice(uE.id, "e");

    // 2. HTTP security & validation on user-safety.
    const opt = await callFn("user-safety", undefined, undefined, { method: "OPTIONS", omitContentType: true });
    assert.equal(opt.status, 200);
    for (const m of ["GET", "DELETE", "PATCH"]) {
      const badM = await callFn("user-safety", uA.token, undefined, { method: m, omitContentType: true });
      assert.equal(badM.status, 405, `user-safety ${m} must return 405`);
    }
    assert.equal((await callFn("user-safety", undefined, { action: "get_state", target_user_id: uB.id })).status, 401);
    assert.equal((await callFn("user-safety", "bad-jwt", { action: "get_state", target_user_id: uB.id })).status, 401);
    assert.equal((await callFn("user-safety", uA.token, undefined, { contentType: "text/plain", rawBody: "{}" })).status, 415);
    assert.equal((await callFn("user-safety", uA.token, undefined, { rawBody: JSON.stringify({ pad: "x".repeat(17_000) }) })).status, 413);
    assert.equal((await callFn("user-safety", uA.token, undefined, { rawBody: "{bad" })).status, 400);
    assert.equal((await callFn("user-safety", uA.token, undefined, { rawBody: "[]" })).status, 400);
    assert.equal((await callFn("user-safety", uA.token, { action: "unknown", target_user_id: uB.id })).status, 400);
    assert.equal((await callFn("user-safety", uA.token, { action: "block", target_user_id: "not-a-uuid" })).status, 400);
    assert.equal((await callFn("user-safety", uA.token, { action: "block", target_user_id: uA.id })).status, 400);
    assert.equal((await callFn("user-safety", uA.token, { action: "mute", target_user_id: uA.id })).status, 400);
    const missingUser = await callFn("user-safety", uA.token, {
      action: "block",
      target_user_id: "00000000-0000-4000-8000-000000000999",
    });
    assert.equal(missingUser.status, 404);
    assert.equal(missingUser.json.error.code, "USER_NOT_FOUND");
    console.log("PASS 2: user-safety auth, CORS, methods, Content-Type, body size, JSON, self-action & 404 USER_NOT_FOUND");
    passed++;

    // 3. Mute/unmute isolation, idempotency & actor-spoof defense.
    const cAB = await createCircle(uA.id, "ab");
    await addMember(cAB, uB.id, "member");
    await grantPermission(uA.id, uB.id);
    await grantPermission(uB.id, uA.id);

    const aAB_sched = await createAlarm(uA.id, uB.id, 120, "ab_sched");
    const aAB_pend = await createAlarm(uA.id, uB.id, 180, "ab_pend");
    const aBA_sched = await createAlarm(uB.id, uA.id, 120, "ba_sched");
    const aBA_pend = await createAlarm(uB.id, uA.id, 180, "ba_pend");

    await rpcService("confirm_alarm_scheduled_tx", {
      p_alarm_id: aAB_sched, p_recipient_id: uB.id, p_device_id: devB.id, p_precision: "exact",
    });
    await rpcService("confirm_alarm_scheduled_tx", {
      p_alarm_id: aBA_sched, p_recipient_id: uA.id, p_device_id: devA.id, p_precision: "exact",
    });

    const mute1 = await callFn("user-safety", uA.token, {
      action: "mute",
      target_user_id: uB.id,
      muter_user_id: uC.id, // spoof attempt -> MUST be ignored
    });
    assert.equal(mute1.status, 200);
    assert.deepEqual(mute1.json, { muted: true, target_user_id: uB.id });
    const mute2 = await callFn("user-safety", uA.token, { action: "mute", target_user_id: uB.id });
    assert.equal(mute2.status, 200);
    assert.equal((await getAuditEvents(uA.id, uB.id, "user_muted")).length, 1);

    // Confirm mute did NOT affect alarms, permissions, or uB's view of uA.
    assert.equal((await callFn("user-safety", uA.token, { action: "get_state", target_user_id: uB.id })).json.is_muted, true);
    assert.equal((await callFn("user-safety", uB.token, { action: "get_state", target_user_id: uA.id })).json.is_muted, false);
    assert.equal((await callFn("user-safety", uC.token, { action: "get_state", target_user_id: uB.id })).json.is_muted, false);
    assert.equal((await getPermissionEnabled(uB.id, uA.id)).enabled, true);
    assert.equal((await getAlarmStatus(aAB_sched)).status, "scheduled");

    const unmute1 = await callFn("user-safety", uA.token, { action: "unmute", target_user_id: uB.id });
    const unmute2 = await callFn("user-safety", uA.token, { action: "unmute", target_user_id: uB.id });
    assert.equal(unmute1.status, 200);
    assert.equal(unmute2.status, 200);
    assert.equal((await getAuditEvents(uA.id, uB.id, "user_unmuted")).length, 1);
    console.log("PASS 3: mute/unmute isolation, idempotency, spoof defense & stealth privacy");
    passed++;

    // 4. Bidirectional block -> atomic trigger + mock_sent cancel hints + stealth privacy + no device mutation.
    const blk1 = await callFn("user-safety", uA.token, {
      action: "block",
      target_user_id: uB.id,
      blocker_user_id: uC.id, // spoof attempt -> MUST be ignored
    });
    assert.equal(blk1.status, 200);
    assertNoForbiddenSafetyFields(blk1.text, "user-safety.block");
    assert.deepEqual(blk1.json, { blocked: true, target_user_id: uB.id });

    // Stealth-block privacy in both directions.
    assert.equal((await callFn("user-safety", uA.token, { action: "get_state", target_user_id: uB.id })).json.is_blocked, true);
    assert.equal((await callFn("user-safety", uB.token, { action: "get_state", target_user_id: uA.id })).json.is_blocked, false);

    // Mutual permissions revoked.
    assert.equal((await getPermissionEnabled(uA.id, uB.id)).enabled, false);
    assert.equal((await getPermissionEnabled(uB.id, uA.id)).enabled, false);

    // All 4 bidirectional pending_device + scheduled alarms -> cancel_requested (user_blocked) + mock_sent delivery!
    for (const [aid, expectedDev] of [
      [aAB_sched, devB.id],
      [aAB_pend, devB.id],
      [aBA_sched, devA.id],
      [aBA_pend, devA.id],
    ]) {
      const st = await getAlarmStatus(aid);
      assert.equal(st.status, "cancel_requested", `alarm ${aid} expected cancel_requested`);
      assert.equal(st.cancel_reason, "user_blocked");
      const delivs = await getCancelDeliveries(aid);
      assert.equal(delivs.length, 1, `expected 1 cancel_request delivery for ${aid}`);
      assert.equal(delivs[0].device_id, expectedDev);
      assert.equal(delivs[0].delivery_mode, "mock");
      assert.equal(delivs[0].status, "mock_sent");
    }

    // Verify zero device mutation.
    const devCheck = await adminRequest(`/rest/v1/devices?id=in.(${devA.id},${devB.id})&select=id,revoked_at,is_primary_alarm_device`);
    assert.ok(devCheck.json.every((d) => d.revoked_at === null && d.is_primary_alarm_device === true));
    console.log("PASS 4: Bidirectional block revokes perms, cancels 4 alarms, dispatches mock_sent hints & preserves devices");
    passed++;

    // 5. Block & unblock idempotency + zero duplicate deliveries/audits + no resurrection after unblock.
    const blk2 = await callFn("user-safety", uA.token, { action: "block", target_user_id: uB.id });
    assert.equal(blk2.status, 200);
    assert.equal((await getAuditEvents(uA.id, uB.id, "user_blocked")).length, 1);
    for (const aid of [aAB_sched, aAB_pend, aBA_sched, aBA_pend]) {
      assert.equal((await getCancelDeliveries(aid)).length, 1, "repeat block must not duplicate deliveries");
    }

    const unblk1 = await callFn("user-safety", uA.token, { action: "unblock", target_user_id: uB.id });
    const unblk2 = await callFn("user-safety", uA.token, { action: "unblock", target_user_id: uB.id });
    assert.equal(unblk1.status, 200);
    assert.equal(unblk2.status, 200);
    assert.equal((await getAuditEvents(uA.id, uB.id, "user_unblocked")).length, 1);
    assert.equal((await getPermissionEnabled(uA.id, uB.id)).enabled, false, "unblock must not resurrect permission");
    assert.equal((await getAlarmStatus(aAB_sched)).status, "cancel_requested", "unblock must not resurrect alarm");
    console.log("PASS 5: Block/unblock idempotency, zero duplicate audit/delivery rows & no resurrection");
    passed++;

    // 6. circle-members leave: shared Circle remains (no cancel) vs last shared Circle ends (cancel + mock_sent).
    const cShared1 = await createCircle(uC.id, "shared1");
    const cShared2 = await createCircle(uC.id, "shared2");
    await addMember(cShared1, uD.id, "member");
    await addMember(cShared2, uD.id, "member");
    await grantPermission(uC.id, uD.id);
    await grantPermission(uD.id, uC.id);
    const aCD = await createAlarm(uC.id, uD.id, 120, "cd_leave");
    const aDC = await createAlarm(uD.id, uC.id, 120, "dc_leave");
    await rpcService("confirm_alarm_scheduled_tx", {
      p_alarm_id: aCD, p_recipient_id: uD.id, p_device_id: devD.id, p_precision: "exact",
    });

    // Leave cShared1 while cShared2 remains shared -> NO revocation, NO cancel hints!
    const leave1 = await callFn("circle-members", uD.token, { action: "leave", circle_id: cShared1 });
    assert.equal(leave1.status, 200);
    assert.deepEqual(leave1.json, { left: true, circle_id: cShared1 });
    assert.equal((await getPermissionEnabled(uC.id, uD.id)).enabled, true);
    assert.equal((await getAlarmStatus(aCD)).status, "scheduled");
    assert.equal((await getCancelDeliveries(aCD)).length, 0);

    // Leave cShared2 (last shared Circle!) -> atomic revocation + cancel_requested + mock_sent hints!
    const leave2 = await callFn("circle-members", uD.token, { action: "leave", circle_id: cShared2 });
    assert.equal(leave2.status, 200);
    assert.equal((await getPermissionEnabled(uC.id, uD.id)).enabled, false);
    assert.equal((await getPermissionEnabled(uD.id, uC.id)).enabled, false);
    assert.equal((await getAlarmStatus(aCD)).status, "cancel_requested");
    assert.equal((await getAlarmStatus(aDC)).status, "cancel_requested");
    assert.equal((await getAlarmStatus(aCD)).cancel_reason, "circle_membership_ended");
    assert.equal((await getCancelDeliveries(aCD)).length, 1);
    assert.equal((await getCancelDeliveries(aCD))[0].status, "mock_sent");
    assert.equal((await getCancelDeliveries(aDC)).length, 1);
    assert.equal((await getCancelDeliveries(aDC))[0].status, "mock_sent");
    console.log("PASS 6: circle-members leave (shared Circle kept vs last shared Circle ends + mock_sent)");
    passed++;

    // 7. circle-members remove_member: unauthorized (403, 0 hints) vs authorized owner (200 + mock_sent).
    const cRem = await createCircle(uC.id, "rem");
    await addMember(cRem, uD.id, "member");
    await addMember(cRem, uE.id, "member");
    await grantPermission(uC.id, uD.id);
    const aDC_rem = await createAlarm(uD.id, uC.id, 240, "dc_rem");

    const unauthRem = await callFn("circle-members", uE.token, {
      action: "remove_member", circle_id: cRem, target_user_id: uD.id,
    });
    assert.equal(unauthRem.status, 403);
    assert.equal((await getAlarmStatus(aDC_rem)).status, "pending_device");
    assert.equal((await getCancelDeliveries(aDC_rem)).length, 0);

    const authRem = await callFn("circle-members", uC.token, {
      action: "remove_member", circle_id: cRem, target_user_id: uD.id,
    });
    assert.equal(authRem.status, 200);
    assert.deepEqual(authRem.json, { removed: true, user_id: uD.id });
    assert.equal((await getAlarmStatus(aDC_rem)).status, "cancel_requested");
    assert.equal((await getCancelDeliveries(aDC_rem)).length, 1);
    assert.equal((await getCancelDeliveries(aDC_rem))[0].status, "mock_sent");
    console.log("PASS 7: circle-members remove_member (403 zero hints vs owner 200 + mock_sent)");
    passed++;

    // 8. circles DELETE: non-owner (403, 0 hints) vs multi-member owner delete (shared kept, unshared cancelled).
    const cDel = await createCircle(uC.id, "del");
    const cKeep = await createCircle(uC.id, "keep");
    await addMember(cDel, uD.id, "member");
    await addMember(cDel, uE.id, "member");
    await addMember(cKeep, uE.id, "member"); // uC & uE still share cKeep!

    await grantPermission(uC.id, uD.id);
    await grantPermission(uC.id, uE.id);
    const aDC_del = await createAlarm(uD.id, uC.id, 300, "dc_del");
    const aEC_keep = await createAlarm(uE.id, uC.id, 360, "ec_keep");

    const nonOwnerDel = await callFn("circles", uD.token, { circle_id: cDel }, { method: "DELETE" });
    assert.equal(nonOwnerDel.status, 403);
    assert.equal((await getAlarmStatus(aDC_del)).status, "pending_device");
    assert.equal((await getCancelDeliveries(aDC_del)).length, 0);

    const ownerDel = await callFn("circles", uC.token, { circle_id: cDel }, { method: "DELETE" });
    assert.equal(ownerDel.status, 200);
    assert.deepEqual(ownerDel.json, { deleted: true, circle_id: cDel });
    assertNoForbiddenSafetyFields(ownerDel.text, "circles.DELETE");

    // uD lost last shared Circle -> cancelled + mock_sent.
    assert.equal((await getPermissionEnabled(uC.id, uD.id)).enabled, false);
    assert.equal((await getAlarmStatus(aDC_del)).status, "cancel_requested");
    assert.equal((await getCancelDeliveries(aDC_del)).length, 1);
    assert.equal((await getCancelDeliveries(aDC_del))[0].status, "mock_sent");

    // uE still shares cKeep -> unaffected!
    assert.equal((await getPermissionEnabled(uC.id, uE.id)).enabled, true);
    assert.equal((await getAlarmStatus(aEC_keep)).status, "pending_device");
    assert.equal((await getCancelDeliveries(aEC_keep)).length, 0);
    console.log("PASS 8: circles DELETE (non-owner 403 zero hints, multi-member cascade, shared Circle kept)");
    passed++;

    // 9. Concurrent-joiner reconciliation: DB trigger cancels even if FCM snapshot missed the user,
    //    and reconcile_pending authoritatively discovers cancel_requested -> confirm_cancelled seals cancelled.
    const cConc = await createCircle(uC.id, "conc");
    await addMember(cConc, uD.id, "member");
    await grantPermission(uD.id, uC.id);
    const aCD_conc = await createAlarm(uC.id, uD.id, 420, "cd_conc");
    // Delete directly via DB RPC (simulates empty/missed FCM snapshot).
    await rpcService("delete_circle_tx", { p_circle_id: cConc, p_actor_id: uC.id });
    assert.equal((await getAlarmStatus(aCD_conc)).status, "cancel_requested");
    assert.equal((await getCancelDeliveries(aCD_conc)).length, 0);

    const rec = await callFn("alarm-device-sync", uD.token, {
      action: "reconcile_pending",
      device_id: devD.id,
      known_local_alarm_ids: [aCD_conc],
    });
    assert.equal(rec.status, 200);
    const entry = rec.json.known_alarm_resolutions.find((r) => r.alarm_id === aCD_conc);
    assert.equal(entry.status, "cancel_requested");
    assert.equal(entry.cancel_reason, "circle_membership_ended");

    const ack = await callFn("alarm-device-sync", uD.token, {
      action: "confirm_cancelled",
      alarm_id: aCD_conc,
      device_id: devD.id,
    });
    assert.equal(ack.status, 200);
    assert.equal(ack.json.status, "cancelled");
    console.log("PASS 9: Concurrent-joiner race covered by authoritative trigger + reconcile_pending + confirm_cancelled");
    passed++;

    // 10. Rate limiting on user-safety mutate (>30/60s -> 429 + Retry-After).
    const rlCalls = await Promise.all(
      Array.from({ length: 32 }, () =>
        callFn("user-safety", uRL.token, { action: "mute", target_user_id: uE.id }),
      ),
    );
    const limited = rlCalls.filter((r) => r.status === 429);
    assert.ok(limited.length >= 1, `expected >= 1 429, got: ${rlCalls.map((r) => r.status).join(",")}`);
    assert.ok(limited[0].headers.get("retry-after"));
    console.log(`PASS 10: user-safety rate limiting enforced (${limited.length}/32 -> 429 with Retry-After)`);
    passed++;

    // 11. Failure isolation & chunking via Dockerized Deno importing actual exported 2.D helpers.
    const denoScript = `
import { assertEquals } from "jsr:@std/assert@1";
import {
  dispatchBlockCancelHintsBestEffort,
  writeSafetyAuditBestEffort,
} from "/repo/supabase/functions/user-safety/index.ts";
import {
  dispatchCircleMemberCancelHintsBestEffort,
} from "/repo/supabase/functions/circle-members/index.ts";
import {
  CIRCLE_DELETE_CANCEL_BATCH_SIZE,
  dispatchCircleDeleteCancelHintsBestEffort,
  snapshotCircleMemberIdsBestEffort,
} from "/repo/supabase/functions/circles/index.ts";

// 11a: Missing/invalid FCM_MODE never throws in any 2.D helper.
const invalidCfg = { ok: false as const, failureCode: "fcm_mode_invalid" as const, reason: "unset" };
const fakeDb = {
  claimDelivery: async () => { throw new Error("must not claim"); },
  finalizeDelivery: async () => { throw new Error("must not finalize"); },
};
const fakeClient = {
  from: () => { throw new Error("simulated DB/network error"); },
} as never;

assertEquals(await dispatchBlockCancelHintsBestEffort(fakeClient, "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222", { config: invalidCfg, db: fakeDb }), null);
assertEquals(await dispatchCircleMemberCancelHintsBestEffort(fakeClient, "11111111-1111-4111-8111-111111111111", { config: invalidCfg, db: fakeDb }), null);
assertEquals(await dispatchCircleDeleteCancelHintsBestEffort(fakeClient, ["11111111-1111-4111-8111-111111111111"], { config: invalidCfg, db: fakeDb }), null);

// 11b: Throwing client during dispatch is swallowed cleanly.
const mockCfg = { ok: true as const, mode: "mock" as const };
assertEquals(await dispatchBlockCancelHintsBestEffort(fakeClient, "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222", { config: mockCfg, db: fakeDb }), null);
assertEquals(await dispatchCircleMemberCancelHintsBestEffort(fakeClient, "11111111-1111-4111-8111-111111111111", { config: mockCfg, db: fakeDb }), null);

// 11c: Audit insert failure is swallowed cleanly.
assertEquals(
  await writeSafetyAuditBestEffort(
    fakeClient,
    { actorUserId: "11111111-1111-4111-8111-111111111111", action: "user_blocked" },
    async () => { throw new Error("audit down"); },
  ),
  false,
);

// 11d: Pre-delete circle_members snapshot failure returns [] without throwing.
assertEquals(await snapshotCircleMemberIdsBestEffort(fakeClient, "11111111-1111-4111-8111-111111111111"), []);

// 11e: Chunking splits 45 unique UUIDs into 3 batches of <= 20 (deduplicating repeats).
assertEquals(CIRCLE_DELETE_CANCEL_BATCH_SIZE, 20);
const ids = Array.from({ length: 45 }, (_, i) =>
  \`00000000-0000-4000-8000-\${String(i + 1).padStart(12, "0")}\`
);
ids.push(ids[0], ids[1]); // duplicates
const seenBatches: number[] = [];
const okClient = {
  from: () => ({
    select: () => ({
      eq: () => ({
        eq: () => ({
          or: (expr: string) => {
            const count = (expr.match(/00000000-0000-4000-8000-/g) ?? []).length / 2;
            seenBatches.push(count);
            return { gte: async () => ({ data: [], error: null }) };
          },
        }),
      }),
    }),
  }),
} as never;
const chunkRes = await dispatchCircleDeleteCancelHintsBestEffort(okClient, ids, { config: mockCfg, db: fakeDb });
assertEquals(chunkRes?.batches, 3);
assertEquals(seenBatches, [20, 20, 5]);
console.log("DENO_2D_ISOLATION_OK");
`;
    const tmpScript = path.join(os.tmpdir(), `uplift_s62d_deno_${runTag}.ts`);
    fs.writeFileSync(tmpScript, denoScript, "utf8");
    tempFiles.push(tmpScript);

    const denoOut = execSync(
      `docker run --rm -v "${REPO_ROOT}:/repo:ro" -v "${tmpScript}:/test.ts:ro" ` +
      `-e UPLIFT_TEST_NO_SERVE=1 denoland/deno:alpine-2.1.4 run --allow-env /test.ts`,
      { encoding: "utf8" },
    );
    assert.ok(denoOut.includes("DENO_2D_ISOLATION_OK"), `Deno 2.D isolation failed: ${denoOut}`);

    // Verify storage cleanup failure in circles/index.ts runs AFTER dispatchCircleDeleteCancelHintsBestEffort.
    const circlesSrc = fs.readFileSync(path.join(REPO_ROOT, "supabase/functions/circles/index.ts"), "utf8");
    const dispatchIdx = circlesSrc.indexOf("await dispatchCircleDeleteCancelHintsBestEffort(");
    const storageIdx = circlesSrc.indexOf(".storage");
    assert.ok(dispatchIdx > 0 && storageIdx > dispatchIdx, "DELETE cancel dispatch must run before storage cleanup");
    console.log("PASS 11: Failure isolation (FCM invalid/error, audit error, snapshot error, storage ordering) & 20-ID chunking");
    passed++;

    console.log(`ALL ${passed}/11 STAGE 6 SUBPHASE 2.D TESTS PASSED`);
  } finally {
    await cleanup();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

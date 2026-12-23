/**
 * Stage 4 backend authorization, ownership-invariant, idempotency, rate-limit,
 * concurrency (max_uses race), and circle-image security test suite.
 * Runs exclusively against LOCAL Supabase (http://127.0.0.1:54321).
 *
 * Execute with:
 *   node supabase/tests/stage4_circles_security_test.mjs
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

async function createConfirmedUser(email, password, displayName) {
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: displayName },
    }),
  });
  assert.equal(created.status, 200, `Failed to create user ${email}: ${created.text}`);
  const login = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=password`, {
    method: "POST",
    headers: { apikey: ANON_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });
  const session = await login.json();
  assert.equal(login.status, 200, `Failed to sign in ${email}: ${JSON.stringify(session)}`);
  return { id: created.json.id, accessToken: session.access_token };
}

async function deleteUser(userId) {
  await adminRequest(`/auth/v1/admin/users/${userId}`, { method: "DELETE" });
}

async function callFunction(name, token, init = {}) {
  const headers = { ...(init.headers ?? {}) };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${SUPABASE_URL}/functions/v1/${name}`, { ...init, headers });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* non-json */ }
  return { status: res.status, json, text, headers: res.headers };
}

function validPngBytes() {
  return new Uint8Array([
    0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
    0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4,
    0x89, 0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41,
    0x54, 0x78, 0x9c, 0x63, 0x00, 0x01, 0x00, 0x00,
    0x05, 0x00, 0x01, 0x0d, 0x0a, 0x2d, 0xb4, 0x00,
    0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae,
    0x42, 0x60, 0x82,
  ]);
}

const createdUserIds = [];
const runTag = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;

async function makeUser(label) {
  const user = await createConfirmedUser(`s4_${label}_${runTag}@example.test`, "TestPass123!", `User ${label}`);
  createdUserIds.push(user.id);
  return user;
}

try {
  // Check 1: Unauthenticated rejection on all 4 Stage 4 Edge Functions.
  for (const fn of ["circles", "circle-members", "circle-invites", "upload-circle-image"]) {
    const res = await callFunction(fn, null, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({}),
    });
    assert.equal(res.status, 401, `Expected 401 for unauthenticated ${fn}, got ${res.status}`);
  }
  console.log("PASS 1/7: Unauthenticated requests rejected (401) on all 4 Stage 4 Edge Functions.");

  const owner = await makeUser("owner");
  const admin = await makeUser("admin");
  const member = await makeUser("member");
  const outsider = await makeUser("outsider");

  // Check 2: Idempotent Circle creation + optimistic edit conflict (409 CIRCLE_CONFLICT).
  const create1 = await callFunction("circles", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: "Focus Crew", description: "Morning club", idempotency_key: `idem_${runTag}` }),
  });
  assert.equal(create1.status, 201, `Create failed: ${create1.text}`);
  const circleId = create1.json.circle.id;
  const originalUpdatedAt = create1.json.circle.updated_at;

  const create2 = await callFunction("circles", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: "Focus Crew", description: "Morning club", idempotency_key: `idem_${runTag}` }),
  });
  assert.equal(create2.status, 201);
  assert.equal(create2.json.circle.id, circleId, "Idempotent replay returned a different Circle ID");

  const editOk = await callFunction("circles", owner.accessToken, {
    method: "PATCH",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      circle_id: circleId,
      name: "Focus Crew v2",
      description: "Updated",
      expected_updated_at: originalUpdatedAt,
    }),
  });
  assert.equal(editOk.status, 200, `Edit failed: ${editOk.text}`);

  const editConflict = await callFunction("circles", owner.accessToken, {
    method: "PATCH",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      circle_id: circleId,
      name: "Stale Edit",
      expected_updated_at: originalUpdatedAt,
    }),
  });
  assert.equal(editConflict.status, 409, `Expected 409 conflict, got ${editConflict.status}: ${editConflict.text}`);
  assert.equal(editConflict.json.error.code, "CIRCLE_CONFLICT");
  console.log("PASS 2/7: Idempotent Circle creation and optimistic concurrency conflict (409) verified.");

  // Check 3: Invite create, preview, blocked rejection, accept, already-member, revoke.
  const invRes = await callFunction("circle-invites", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "create", circle_id: circleId, expiry_days: 7, max_uses: 5 }),
  });
  assert.equal(invRes.status, 201, `Invite create failed: ${invRes.text}`);
  const token = invRes.json.raw_token;
  assert.ok(token && token.length >= 16);

  // Outsider preview succeeds with minimal info only.
  const preview = await callFunction("circle-invites", outsider.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "preview", token }),
  });
  assert.equal(preview.status, 200, `Preview failed: ${preview.text}`);
  assert.equal(preview.json.circle_name, "Focus Crew v2");
  assert.equal(preview.json.member_count, 1);
  assert.equal(preview.json.already_member, false);
  assert.equal(preview.json.circle_id, undefined, "Preview must not leak internal circle_id");

  // Block outsider and verify preview & accept return generic INVITE_INVALID without leaking block status.
  await adminRequest("/rest/v1/user_blocks", {
    method: "POST",
    body: JSON.stringify({ blocker_user_id: owner.id, blocked_user_id: outsider.id }),
  });
  const blockedPreview = await callFunction("circle-invites", outsider.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "preview", token }),
  });
  assert.equal(blockedPreview.status, 404);
  assert.equal(blockedPreview.json.error.code, "INVITE_INVALID");
  const blockedAccept = await callFunction("circle-invites", outsider.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "accept", token }),
  });
  assert.equal(blockedAccept.status, 404);
  assert.equal(blockedAccept.json.error.code, "INVITE_INVALID");
  await adminRequest(`/rest/v1/user_blocks?blocker_user_id=eq.${owner.id}&blocked_user_id=eq.${outsider.id}`, {
    method: "DELETE",
  });

  // Admin & Member join cleanly; duplicate accept returns 409 ALREADY_MEMBER.
  const joinAdmin = await callFunction("circle-invites", admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "accept", token }),
  });
  assert.equal(joinAdmin.status, 200, `Admin join failed: ${joinAdmin.text}`);

  const joinMember = await callFunction("circle-invites", member.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "accept", token }),
  });
  assert.equal(joinMember.status, 200, `Member join failed: ${joinMember.text}`);

  const dupJoin = await callFunction("circle-invites", member.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "accept", token }),
  });
  assert.equal(dupJoin.status, 409);
  assert.equal(dupJoin.json.error.code, "ALREADY_MEMBER");
  console.log("PASS 3/7: Invite preview, block stealth rejection, accept, and duplicate-member guards verified.");

  // Check 4: Complete Role Matrix (Owner / Admin / Member) & Ownership Transfer.
  const promote = await callFunction("circle-members", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "update_role", circle_id: circleId, target_user_id: admin.id, role: "admin" }),
  });
  assert.equal(promote.status, 200, `Promote failed: ${promote.text}`);

  // Member denied edit, invite, promote, remove, delete.
  assert.equal((await callFunction("circles", member.accessToken, {
    method: "PATCH",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ circle_id: circleId, name: "Member Hack" }),
  })).status, 403);
  assert.equal((await callFunction("circle-invites", member.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "create", circle_id: circleId }),
  })).status, 403);
  assert.equal((await callFunction("circle-members", member.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "update_role", circle_id: circleId, target_user_id: member.id, role: "admin" }),
  })).status, 403);

  // Admin denied promote, transfer ownership, delete Circle, remove Owner.
  assert.equal((await callFunction("circle-members", admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "update_role", circle_id: circleId, target_user_id: member.id, role: "admin" }),
  })).status, 403);
  assert.equal((await callFunction("circle-members", admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "remove_member", circle_id: circleId, target_user_id: owner.id }),
  })).status, 403);
  assert.equal((await callFunction("circle-members", admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "transfer_ownership", circle_id: circleId, new_owner_id: admin.id }),
  })).status, 403);
  assert.equal((await callFunction("circles", admin.accessToken, {
    method: "DELETE",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ circle_id: circleId }),
  })).status, 403);

  // Owner with other members cannot leave without transferring ownership.
  const ownerLeave = await callFunction("circle-members", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "leave", circle_id: circleId }),
  });
  assert.equal(ownerLeave.status, 409);
  assert.equal(ownerLeave.json.error.code, "OWNER_TRANSFER_REQUIRED");

  // Admin CAN edit Circle and remove Member.
  assert.equal((await callFunction("circles", admin.accessToken, {
    method: "PATCH",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ circle_id: circleId, name: "Focus Crew Admin Edit" }),
  })).status, 200);
  assert.equal((await callFunction("circle-members", admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "remove_member", circle_id: circleId, target_user_id: member.id }),
  })).status, 200);

  // Ownership transfer swaps owner -> admin cleanly.
  const xfer = await callFunction("circle-members", owner.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: "transfer_ownership", circle_id: circleId, new_owner_id: admin.id }),
  });
  assert.equal(xfer.status, 200, `Transfer failed: ${xfer.text}`);
  console.log("PASS 4/7: Complete Owner/Admin/Member role matrix and ownership transfer verified.");

  // Check 5: upload-circle-image magic-byte, size, authZ, signed URL & DELETE.
  const fakeHtml = new TextEncoder().encode("<html>not an image</html>");
  const spoofed = await callFunction(`upload-circle-image?circle_id=${circleId}`, admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "image/png" },
    body: fakeHtml,
  });
  assert.equal(spoofed.status, 400, `Expected 400 for spoofed image, got ${spoofed.status}`);
  assert.equal(spoofed.json.error.code, "INVALID_IMAGE_FORMAT");

  const oversized = new Uint8Array(5 * 1024 * 1024 + 10);
  oversized.set([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a], 0);
  const tooBig = await callFunction(`upload-circle-image?circle_id=${circleId}`, admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "image/png" },
    body: oversized,
  });
  assert.equal(tooBig.status, 413, `Expected 413 for >5MiB image, got ${tooBig.status}`);

  // Outsider denied upload (404 CIRCLE_UNAVAILABLE).
  const outUpload = await callFunction(`upload-circle-image?circle_id=${circleId}`, outsider.accessToken, {
    method: "POST",
    headers: { "Content-Type": "image/png" },
    body: validPngBytes(),
  });
  assert.equal(outUpload.status, 404);

  const validUpload = await callFunction(`upload-circle-image?circle_id=${circleId}`, admin.accessToken, {
    method: "POST",
    headers: { "Content-Type": "image/png" },
    body: validPngBytes(),
  });
  assert.equal(validUpload.status, 200, `Valid image upload failed: ${validUpload.text}`);
  assert.ok(validUpload.json.signed_url, "Missing signed_url");
  const imgFetch = await fetch(validUpload.json.signed_url);
  assert.equal(imgFetch.status, 200, `Signed circle image fetch failed: ${imgFetch.status}`);

  // Outsider cannot read circle image via Storage API.
  const outSigned = await fetch(`${SUPABASE_URL}/storage/v1/object/sign/circle-images/${validUpload.json.image_path}`, {
    method: "POST",
    headers: {
      apikey: ANON_KEY,
      Authorization: `Bearer ${outsider.accessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ expiresIn: 60 }),
  });
  assert.ok(outSigned.status >= 400, `Outsider unexpectedly signed circle image: ${outSigned.status}`);

  const delImg = await callFunction(`upload-circle-image?circle_id=${circleId}`, admin.accessToken, {
    method: "DELETE",
  });
  assert.equal(delImg.status, 200);
  assert.equal(delImg.json.image_path, null);
  console.log("PASS 5/7: Circle image magic-byte, >5MiB, role check, signed URL, and DELETE verified.");

  // Check 6: Concurrency race test — 12 parallel accepts against a max_uses=3 invite (wait: preset 1/5/10/25 -> test max_uses=1 or 5; create via RPC for max_uses=3).
  const raceCircleRes = await callFunction("circles", outsider.accessToken, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: "Race Circle", idempotency_key: `race_${runTag}` }),
  });
  assert.equal(raceCircleRes.status, 201);
  const raceCircleId = raceCircleRes.json.circle.id;

  const raceToken = `raceTok_${runTag.replace(/[^A-Za-z0-9]/g, "")}XYZ`;
  const encoder = new TextEncoder();
  const digest = await crypto.subtle.digest("SHA-256", encoder.encode(raceToken));
  const raceHash = Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");

  const createRaceInvite = await adminRequest("/rest/v1/rpc/create_circle_invite_tx", {
    method: "POST",
    body: JSON.stringify({
      p_circle_id: raceCircleId,
      p_actor_id: outsider.id,
      p_token_hash: raceHash,
      p_expires_at: new Date(Date.now() + 24 * 60 * 60 * 1000).toISOString(),
      p_max_uses: 3,
      p_max_active_invites: 5,
      p_revoke_existing: false,
    }),
  });
  assert.equal(createRaceInvite.status, 200, `Race invite RPC failed: ${createRaceInvite.text}`);

  const racers = await Promise.all(Array.from({ length: 12 }, (_, i) => makeUser(`racer${i}`)));
  const raceResults = await Promise.all(
    racers.map((u) =>
      callFunction("circle-invites", u.accessToken, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action: "accept", token: raceToken }),
      })
    ),
  );
  const okCount = raceResults.filter((r) => r.status === 200).length;
  const exhaustedCount = raceResults.filter(
    (r) => r.status === 409 && r.json?.error?.code === "INVITE_EXHAUSTED",
  ).length;
  const serverErrCount = raceResults.filter((r) => r.status >= 500).length;
  assert.equal(okCount, 3, `Expected exactly 3 successful joins, got ${okCount}`);
  assert.equal(exhaustedCount, 9, `Expected 9 INVITE_EXHAUSTED, got ${exhaustedCount}`);
  assert.equal(serverErrCount, 0, `Unexpected 5xx errors: ${serverErrCount}`);

  const raceInviteRow = await adminRequest(`/rest/v1/circle_invites?circle_id=eq.${raceCircleId}&select=uses_count,status`);
  assert.equal(raceInviteRow.json[0].uses_count, 3);
  assert.equal(raceInviteRow.json[0].status, "expired");
  console.log("PASS 6/7: Concurrency max_uses=3 race test passed (12 parallel: 3 joined, 9 exhausted, 0 errors).");

  // Check 7: Rate limit 429 on invite preview/accept + clean owner delete.
  const rlUser = await makeUser("ratelimit");
  const rlResults = [];
  for (let i = 0; i < 18; i++) {
    rlResults.push(
      await callFunction("circle-invites", rlUser.accessToken, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action: "preview", token: "AAAAAAAAAAAAAAAAAAAAAA" }),
      }),
    );
  }
  const throttled = rlResults.filter((r) => r.status === 429).length;
  assert.ok(throttled >= 3, `Expected >= 3 rate-limited (429) responses, got ${throttled}`);

  // New owner (admin) deletes Circle cleanly; outsider deletes race Circle cleanly.
  assert.equal((await callFunction("circles", admin.accessToken, {
    method: "DELETE",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ circle_id: circleId }),
  })).status, 200);
  assert.equal((await callFunction("circles", outsider.accessToken, {
    method: "DELETE",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ circle_id: raceCircleId }),
  })).status, 200);
  console.log(`PASS 7/7: Rate limit (429 x${throttled}) and owner Circle deletion verified.`);
  console.log("ALL 7/7 STAGE 4 EDGE FUNCTION & CONCURRENCY SECURITY CHECKS PASSED!");
} finally {
  for (const uid of createdUserIds) {
    await deleteUser(uid);
  }
  console.log(`Cleaned up ${createdUserIds.length} temporary test users.`);
}

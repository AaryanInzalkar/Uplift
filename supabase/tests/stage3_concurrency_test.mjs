/**
 * Stage 3 backend concurrency, token-rebinding, rate-limit, and avatar security test suite.
 * Runs exclusively against LOCAL Supabase (http://127.0.0.1:54321).
 *
 * Reads local keys dynamically from `npx --yes supabase@3.7.0 status -o env` (never hardcoded).
 * Execute with:
 *   node supabase/tests/stage3_concurrency_test.mjs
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
  assert.ok(anonKey, "Missing local ANON_KEY/PUBLISHABLE_KEY from supabase status");
  assert.ok(serviceKey, "Missing local SERVICE_ROLE_KEY/SECRET_KEY from supabase status");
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

// Minimal valid 1x1 PNG binary
const VALID_PNG = Buffer.from(
  "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082",
  "hex",
);

// Minimal valid JPEG magic header + payload
const VALID_JPEG = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.alloc(64, 0x01)]);

// Minimal valid WebP header (RIFF....WEBP)
const VALID_WEBP = Buffer.concat([
  Buffer.from("RIFF", "ascii"),
  Buffer.from([0x24, 0x00, 0x00, 0x00]),
  Buffer.from("WEBP", "ascii"),
  Buffer.alloc(24, 0x00),
]);

async function main() {
  const stamp = Date.now();
  const userA = await createConfirmedUser(`conc_a_${stamp}@example.test`, "TestPass!123", "User A");
  const userB = await createConfirmedUser(`conc_b_${stamp}@example.test`, "TestPass!123", "User B");

  try {
    // 1. Unauthenticated rejection on all 3 Stage 3 Edge Functions.
    for (const fn of ["register-device", "check-username", "upload-avatar"]) {
      const res = await callFunction(fn, null, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({}),
      });
      assert.equal(res.status, 401, `${fn} must reject unauthenticated requests (got ${res.status})`);
    }
    console.log("PASS [1/6]: Unauthenticated calls rejected (401) across all 3 Edge Functions.");

    // 2. Atomic rate-limit RPC concurrency (20 parallel calls, limit = 5 -> exactly 5 allowed).
    const rlKey = `conc_rl_${stamp}`;
    const rlResults = await Promise.all(
      Array.from({ length: 20 }, () =>
        adminRequest("/rest/v1/rpc/check_and_increment_rate_limit", {
          method: "POST",
          body: JSON.stringify({ p_key: rlKey, p_window_seconds: 60, p_max_hits: 5 }),
        }),
      ),
    );
    const allowedCount = rlResults.filter((r) => r.status === 200 && r.json?.[0]?.allowed === true).length;
    const deniedCount = rlResults.filter((r) => r.status === 200 && r.json?.[0]?.allowed === false).length;
    assert.equal(allowedCount, 5, `Expected exactly 5 allowed hits, got ${allowedCount}`);
    assert.equal(deniedCount, 15, `Expected exactly 15 denied hits, got ${deniedCount}`);
    console.log("PASS [2/6]: Rate-limit RPC concurrency exact (5 allowed / 15 denied out of 20).");

    // 3. check-username rate limiting + non-enumeration.
    await adminRequest(`/rest/v1/profiles?id=eq.${userA.id}`, {
      method: "PATCH",
      body: JSON.stringify({ username: `taken_${stamp % 1000000}` }),
    });
    const availCheck = await callFunction("check-username", userB.accessToken, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username: `TAKEN_${stamp % 1000000}` }),
    });
    assert.equal(availCheck.status, 200, availCheck.text);
    assert.equal(availCheck.json.available, false);
    assert.deepEqual(Object.keys(availCheck.json).sort(), ["available", "normalized"]);

    const ownCheck = await callFunction("check-username", userA.accessToken, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username: `taken_${stamp % 1000000}` }),
    });
    assert.equal(ownCheck.json.available, true, "Caller's own username should count as available");

    // Exhaust check-username limit (30/min) with parallel burst of 34 additional requests.
    const burst = await Promise.all(
      Array.from({ length: 34 }, (_, i) =>
        callFunction("check-username", userB.accessToken, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ username: `free_${stamp % 100000}_${i}` }),
        }),
      ),
    );
    const rateLimitedHits = burst.filter((r) => r.status === 429).length;
    assert.ok(rateLimitedHits >= 5, `Expected check-username 429 enforcement, got ${rateLimitedHits}`);
    console.log(`PASS [3/6]: check-username case-insensitive check & 429 enforcement verified (${rateLimitedHits} throttled).`);

    // 4. Concurrent FCM token rebinding across User A and User B (16 simultaneous requests).
    const sharedToken = `mock_fcm_shared_${stamp}`;
    const rebindCalls = await Promise.all(
      Array.from({ length: 16 }, (_, i) => {
        const caller = i % 2 === 0 ? userA : userB;
        return callFunction("register-device", caller.accessToken, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            platform: "android",
            fcm_token: sharedToken,
            device_name: `Device ${i}`,
            is_primary_alarm_device: true,
          }),
        });
      }),
    );
    for (const r of rebindCalls) {
      assert.equal(r.status, 200, `Concurrent token rebind failed: ${r.status} ${r.text}`);
    }
    const activeTokenRows = await adminRequest(
      `/rest/v1/devices?fcm_token=eq.${encodeURIComponent(sharedToken)}&revoked_at=is.null&select=id,user_id,is_primary_alarm_device`,
    );
    assert.equal(activeTokenRows.json.length, 1, `Expected 1 active owner for shared token, got ${activeTokenRows.json.length}`);
    console.log("PASS [4/6]: Concurrent FCM token rebinding (16 parallel requests, 0 errors, 1 active owner).");

    // 5. Concurrent primary-device contention for User A (10 distinct tokens all requesting primary).
    const primaryCalls = await Promise.all(
      Array.from({ length: 10 }, (_, i) =>
        callFunction("register-device", userA.accessToken, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            platform: "android",
            fcm_token: `mock_fcm_primary_${stamp}_${i}`,
            device_name: `Phone ${i}`,
            is_primary_alarm_device: true,
          }),
        }),
      ),
    );
    for (const r of primaryCalls) {
      assert.equal(r.status, 200, `Concurrent primary claim failed: ${r.status} ${r.text}`);
    }
    const userAPrimaries = await adminRequest(
      `/rest/v1/devices?user_id=eq.${userA.id}&revoked_at=is.null&is_primary_alarm_device=eq.true&select=id`,
    );
    assert.equal(userAPrimaries.json.length, 1, `Expected exactly 1 active primary device for User A, got ${userAPrimaries.json.length}`);

    // Best-effort revoke check.
    const revokeRes = await callFunction("register-device", userA.accessToken, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action: "revoke", device_id: userAPrimaries.json[0].id }),
    });
    assert.equal(revokeRes.status, 200, revokeRes.text);
    assert.equal(revokeRes.json.revoked_count, 1);
    console.log("PASS [5/6]: Concurrent primary-device invariant (exactly 1 active primary) & revoke verified.");

    // 6. Avatar upload security suite: spoofed MIME, oversized file, valid PNG/JPEG/WebP, cross-user RLS, DELETE.
    const spoofedForm = new FormData();
    spoofedForm.append("file", new Blob(["<html><script>alert(1)</script></html>"], { type: "image/png" }), "evil.png");
    const spoofRes = await callFunction("upload-avatar", userA.accessToken, {
      method: "POST",
      body: spoofedForm,
    });
    assert.equal(spoofRes.status, 400, `Spoofed MIME payload must return 400, got ${spoofRes.status}`);
    assert.equal(spoofRes.json?.error?.code, "INVALID_IMAGE_FORMAT");

    const hugeBytes = Buffer.concat([VALID_PNG, Buffer.alloc(5 * 1024 * 1024 + 1024, 0x00)]);
    const hugeForm = new FormData();
    hugeForm.append("file", new Blob([hugeBytes], { type: "image/png" }), "huge.png");
    const hugeRes = await callFunction("upload-avatar", userA.accessToken, {
      method: "POST",
      body: hugeForm,
    });
    assert.ok(hugeRes.status === 413 || hugeRes.status === 400, `Oversized upload must be rejected, got ${hugeRes.status}`);

    const pngForm = new FormData();
    pngForm.append("file", new Blob([VALID_PNG], { type: "image/png" }), "avatar.png");
    const pngRes = await callFunction("upload-avatar", userA.accessToken, { method: "POST", body: pngForm });
    assert.equal(pngRes.status, 200, pngRes.text);
    assert.ok(pngRes.json.avatar_path.startsWith(`${userA.id}/`));
    assert.ok(pngRes.json.signed_url, "Expected signed URL for private avatar");
    const firstPath = pngRes.json.avatar_path;

    // Cross-user Storage read blocked for User B.
    const crossRead = await fetch(`${SUPABASE_URL}/storage/v1/object/authenticated/profile-avatars/${firstPath}`, {
      headers: { apikey: ANON_KEY, Authorization: `Bearer ${userB.accessToken}` },
    });
    assert.ok(crossRead.status === 400 || crossRead.status === 403 || crossRead.status === 404, `Cross-user avatar read must fail, got ${crossRead.status}`);

    // Upload JPEG & WebP to confirm magic-byte detection and old-object cleanup.
    const jpgForm = new FormData();
    jpgForm.append("file", new Blob([VALID_JPEG], { type: "application/octet-stream" }), "avatar.bin");
    const jpgRes = await callFunction("upload-avatar", userA.accessToken, { method: "POST", body: jpgForm });
    assert.equal(jpgRes.status, 200, jpgRes.text);
    assert.ok(jpgRes.json.avatar_path.endsWith(".jpg"));

    const webpForm = new FormData();
    webpForm.append("file", new Blob([VALID_WEBP], { type: "image/webp" }), "avatar.webp");
    const webpRes = await callFunction("upload-avatar", userA.accessToken, { method: "POST", body: webpForm });
    assert.equal(webpRes.status, 200, webpRes.text);
    assert.ok(webpRes.json.avatar_path.endsWith(".webp"));

    // Verify signed URL serves bytes.
    const signedFetch = await fetch(webpRes.json.signed_url);
    assert.equal(signedFetch.status, 200, `Signed avatar URL failed: ${signedFetch.status}`);

    // DELETE avatar.
    const delRes = await callFunction("upload-avatar", userA.accessToken, { method: "DELETE" });
    assert.equal(delRes.status, 200, delRes.text);
    assert.equal(delRes.json.avatar_path, null);
    console.log("PASS [6/6]: Avatar magic-byte validation, size limit, private signed URL, cross-user RLS & DELETE verified.");

    console.log("\nALL STAGE 3 CONCURRENCY & SECURITY TESTS PASSED (6/6).");
  } finally {
    await deleteUser(userA.id);
    await deleteUser(userB.id);
  }
}

main().catch((err) => {
  console.error("TEST FAILED:", err);
  process.exit(1);
});

/**
 * Uplift Stage 6 — Gate R1.2: Isolated ES256 JWT & JWKS Unit Test Suite
 *
 * Covers:
 *   F6  — Malformed JWT header/payload JSON (null, array, primitive, invalid JSON) -> 401
 *   F7  — Bounded JWKS cache state machine (5m TTL, 10s cooldown, 2s backoff, 3s timeout,
 *         single-flight coalescing, failure key preservation, env cold-start bootstrap,
 *         key rotation recovery during continuous unknown-kid traffic, stale in-flight)
 *   F8  — Explicit local issuer opt-in (`UPLIFT_ALLOW_LOCAL_JWT_ISSUERS=true`),
 *         loopback-only restriction, `SUPABASE_JWT_ISSUER` precedence, HTTPS immunity
 *   F10 — Real WebCrypto ECDSA P-256 (ES256) signed single-claim negative vectors proving
 *         each claim check executes POST-signature and reaches its exact rejection branch
 *
 * Pure in-memory unit tests — ZERO database or network mutations.
 */

import {
  createJwksCacheState,
  getAllowedJwtIssuers,
  JWKS_CACHE_TTL_MS,
  JWKS_FAILURE_BACKOFF_MS,
  JWKS_FETCH_TIMEOUT_MS,
  JWKS_SUCCESS_COOLDOWN_MS,
  verifySessionWithDeps,
  type EcJwk,
  type JwksCacheState,
  type VerifySessionDeps,
} from "../functions/_shared/supabase.ts";
import type { User } from "npm:@supabase/supabase-js@2";

function assert(cond: unknown, msg = "assertion failed"): asserts cond {
  if (!cond) throw new Error(`Assertion failed: ${msg}`);
}
function assertEquals<T>(actual: T, expected: T, msg?: string): void {
  if (actual !== expected) {
    throw new Error(`${msg ? msg + ": " : ""}expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
  }
}

function b64UrlEncode(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function b64UrlEncodeJson(value: unknown): string {
  return b64UrlEncode(new TextEncoder().encode(JSON.stringify(value)));
}

function b64UrlDecode(input: string): Uint8Array {
  const pad = input.length % 4 === 0 ? "" : "=".repeat(4 - (input.length % 4));
  const bin = atob(input.replace(/-/g, "+").replace(/_/g, "/") + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

interface Es256KeyPairWithJwk {
  kid: string;
  privateKey: CryptoKey;
  publicJwk: EcJwk;
}

async function generateEs256Key(kid: string): Promise<Es256KeyPairWithJwk> {
  const kp = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const exported = (await crypto.subtle.exportKey("jwk", kp.publicKey)) as EcJwk;
  const publicJwk: EcJwk = {
    kty: exported.kty,
    crv: exported.crv,
    x: exported.x,
    y: exported.y,
    kid,
    alg: "ES256",
    use: "sig",
  };
  return { kid, privateKey: kp.privateKey, publicJwk };
}

async function signEs256Jwt(
  key: Es256KeyPairWithJwk,
  payload: Record<string, unknown>,
  headerOverrides: Record<string, unknown> = {},
): Promise<string> {
  const header = { alg: "ES256", typ: "JWT", kid: key.kid, ...headerOverrides };
  const h = b64UrlEncodeJson(header);
  const p = b64UrlEncodeJson(payload);
  const sig = new Uint8Array(
    await crypto.subtle.sign(
      { name: "ECDSA", hash: "SHA-256" },
      key.privateKey,
      new TextEncoder().encode(`${h}.${p}`),
    ),
  );
  return `${h}.${p}.${b64UrlEncode(sig)}`;
}

async function signHs256Jwt(payload: Record<string, unknown>): Promise<string> {
  const h = b64UrlEncodeJson({ alg: "HS256", typ: "JWT", kid: "hs-key" });
  const p = b64UrlEncodeJson(payload);
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode("unit-test-hmac-secret-at-least-32-bytes-long"),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(`${h}.${p}`)));
  return `${h}.${p}.${b64UrlEncode(sig)}`;
}

function makeFakeClock(initialMs = 1_700_000_000_000) {
  let now = initialMs;
  let nextId = 1;
  const timers = new Map<number, { fireAt: number; cb: () => void }>();
  return {
    nowMs: () => now,
    nowSec: () => Math.floor(now / 1000),
    advanceBy(ms: number) {
      now += ms;
      for (const [id, t] of [...timers.entries()]) {
        if (t.fireAt <= now) {
          timers.delete(id);
          t.cb();
        }
      }
    },
    scheduleTimeout: (cb: () => void, ms: number): number => {
      const id = nextId++;
      timers.set(id, { fireAt: now + ms, cb });
      return id;
    },
    cancelTimeout: (id: number): void => {
      timers.delete(id);
    },
    pendingCount: () => timers.size,
  };
}

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (err: unknown) => void;
}
function deferred<T>(): Deferred<T> {
  let resolve!: (v: T) => void;
  let reject!: (e: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function makeReq(token: string | null): Request {
  const headers: Record<string, string> = {};
  if (token !== null) headers.Authorization = `Bearer ${token}`;
  return new Request("http://unit.local/fn", { method: "POST", headers });
}

const TEST_USER_ID = "11111111-1111-4111-8111-111111111111";
const TEST_OTHER_USER_ID = "22222222-2222-4222-8222-222222222222";
const TEST_SESSION_ID = "33333333-3333-4333-8333-333333333333";
const TEST_SUPA_URL = "https://proj.supabase.co";
const TEST_ISS = `${TEST_SUPA_URL}/auth/v1`;

function makeFakeUser(id = TEST_USER_ID): User {
  return {
    id,
    app_metadata: {},
    user_metadata: {},
    aud: "authenticated",
    created_at: "2026-01-01T00:00:00Z",
  } as User;
}

function baseClaims(nowSec: number, overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    sub: TEST_USER_ID,
    role: "authenticated",
    aud: "authenticated",
    iss: TEST_ISS,
    session_id: TEST_SESSION_ID,
    iat: nowSec - 10,
    exp: nowSec + 3600,
    amr: [{ method: "password", timestamp: nowSec - 10 }],
    ...overrides,
  };
}

function makeHarness(opts: {
  keys: EcJwk[];
  env?: Record<string, string | undefined>;
  clock?: ReturnType<typeof makeFakeClock>;
  jwksState?: JwksCacheState;
  fetchImpl?: (url: string, init?: RequestInit) => Promise<Response>;
  getUserImpl?: (token: string) => Promise<{ user: User | null; error: unknown }>;
}) {
  const clock = opts.clock ?? makeFakeClock();
  const jwksState = opts.jwksState ?? createJwksCacheState();
  const envMap: Record<string, string | undefined> = {
    SUPABASE_URL: TEST_SUPA_URL,
    ...opts.env,
  };
  let jwksFetchCount = 0;
  let getUserCalls = 0;
  const rejectReasons: string[] = [];

  const deps: VerifySessionDeps = {
    getEnv: (name) => envMap[name],
    fetchFn: async (url, init) => {
      jwksFetchCount++;
      if (opts.fetchImpl) return await opts.fetchImpl(url, init);
      return new Response(JSON.stringify({ keys: opts.keys }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    },
    getUserByToken: async (token) => {
      getUserCalls++;
      if (opts.getUserImpl) return await opts.getUserImpl(token);
      return { user: makeFakeUser(), error: null };
    },
    nowMs: clock.nowMs,
    jwksState,
    scheduleTimeout: clock.scheduleTimeout,
    cancelTimeout: clock.cancelTimeout,
    onRejectReason: (reason) => {
      rejectReasons.push(reason);
    },
  };

  return {
    deps,
    clock,
    jwksState,
    getJwksFetchCount: () => jwksFetchCount,
    getGetUserCalls: () => getUserCalls,
    getLastReason: () => rejectReasons[rejectReasons.length - 1] ?? null,
    resetCounters: () => {
      jwksFetchCount = 0;
      getUserCalls = 0;
      rejectReasons.length = 0;
    },
  };
}

// ----------------------------------------------------------------------------
// 1. Valid ES256 Baseline + F10 Post-Signature Negative Claim Vectors
// ----------------------------------------------------------------------------
Deno.test("F10: valid ES256 JWT passes signature, claims, and getUser", async () => {
  const key1 = await generateEs256Key("kid-1");
  const h = makeHarness({ keys: [key1.publicJwk] });
  const tok = await signEs256Jwt(key1, baseClaims(h.clock.nowSec()));
  const res = await verifySessionWithDeps(makeReq(tok), h.deps);
  assert(res.user !== null, "Expected valid user");
  assertEquals(res.user.id, TEST_USER_ID);
  assertEquals(res.sessionId, TEST_SESSION_ID);
  assertEquals(h.getJwksFetchCount(), 1);
  assertEquals(h.getGetUserCalls(), 1);
  assertEquals(h.getLastReason(), null);
});

Deno.test("F10: algorithm downgrade (HS256, none) and missing kid fail BEFORE JWKS fetch", async () => {
  const key1 = await generateEs256Key("kid-1");
  const h = makeHarness({ keys: [key1.publicJwk] });
  const nowSec = h.clock.nowSec();

  const hsTok = await signHs256Jwt(baseClaims(nowSec));
  const r1 = await verifySessionWithDeps(makeReq(hsTok), h.deps);
  assertEquals(r1.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "invalid_alg");

  const noneTok = `${b64UrlEncodeJson({ alg: "none", kid: "kid-1" })}.${b64UrlEncodeJson(baseClaims(nowSec))}.sig`;
  const r2 = await verifySessionWithDeps(makeReq(noneTok), h.deps);
  assertEquals(r2.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "invalid_alg");

  const noKidTok = await signEs256Jwt(key1, baseClaims(nowSec), { kid: "" });
  const r3 = await verifySessionWithDeps(makeReq(noKidTok), h.deps);
  assertEquals(r3.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "missing_kid");

  assertEquals(h.getJwksFetchCount(), 0);
  assertEquals(h.getGetUserCalls(), 0);
});

Deno.test("F10: real ES256-signed single-claim negative vectors pass signature check and hit intended branches", async () => {
  const key1 = await generateEs256Key("kid-1");
  const h = makeHarness({ keys: [key1.publicJwk] });
  const nowSec = h.clock.nowSec();

  // Warm JWKS cache with valid baseline token first.
  const okTok = await signEs256Jwt(key1, baseClaims(nowSec));
  const okRes = await verifySessionWithDeps(makeReq(okTok), h.deps);
  assert(okRes.user !== null, "Baseline ES256 token must succeed");
  assertEquals(h.getJwksFetchCount(), 1);
  h.resetCounters();

  const preGetUserCases: Array<[string, Record<string, unknown>, string]> = [
    ["expired", { exp: nowSec - 1 }, "expired"],
    ["exp_non_number", { exp: "9999999999" }, "expired"],
    ["future_nbf", { nbf: nowSec + 60 }, "not_yet_valid"],
    ["wrong_iss", { iss: "https://evil.example/auth/v1" }, "invalid_issuer"],
    ["wrong_aud_str", { aud: "anon" }, "invalid_audience"],
    ["wrong_aud_arr", { aud: ["anon", "service_role"] }, "invalid_audience"],
    ["wrong_aud_type", { aud: 123 }, "invalid_audience"],
    ["wrong_role_anon", { role: "anon" }, "invalid_role"],
    ["wrong_role_sr", { role: "service_role" }, "invalid_role"],
  ];

  for (const [label, override, expectedReason] of preGetUserCases) {
    h.resetCounters();
    const tok = await signEs256Jwt(key1, baseClaims(nowSec, override));
    const res = await verifySessionWithDeps(makeReq(tok), h.deps);
    assertEquals(res.errorResponse?.status, 401, `${label}: status`);
    assertEquals(h.getLastReason(), expectedReason, `${label}: reject reason`);
    assertEquals(h.getGetUserCalls(), 0, `${label}: must fail before getUser`);
  }

  // Corrupted signature (valid header + valid claims, flipped signature byte).
  h.resetCounters();
  const parts = okTok.split(".");
  const sig = b64UrlDecode(parts[2]);
  sig[0] ^= 0xff;
  const badSigTok = `${parts[0]}.${parts[1]}.${b64UrlEncode(sig)}`;
  const badSigRes = await verifySessionWithDeps(makeReq(badSigTok), h.deps);
  assertEquals(badSigRes.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "invalid_signature");
  assertEquals(h.getGetUserCalls(), 0);

  // Post-getUser checks: subject mismatch, missing/non-UUID session_id, getUser error.
  h.resetCounters();
  const subMismatchTok = await signEs256Jwt(key1, baseClaims(nowSec, { sub: TEST_OTHER_USER_ID }));
  const subRes = await verifySessionWithDeps(makeReq(subMismatchTok), h.deps);
  assertEquals(subRes.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "subject_mismatch");
  assertEquals(h.getGetUserCalls(), 1);

  h.resetCounters();
  const missingSidTok = await signEs256Jwt(key1, baseClaims(nowSec, { session_id: undefined }));
  const missSidRes = await verifySessionWithDeps(makeReq(missingSidTok), h.deps);
  assertEquals(missSidRes.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "invalid_session_id");
  assertEquals(h.getGetUserCalls(), 1);

  h.resetCounters();
  const badSidTok = await signEs256Jwt(key1, baseClaims(nowSec, { session_id: "not-a-uuid" }));
  const badSidRes = await verifySessionWithDeps(makeReq(badSidTok), h.deps);
  assertEquals(badSidRes.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "invalid_session_id");
  assertEquals(h.getGetUserCalls(), 1);

  const failUserH = makeHarness({
    keys: [key1.publicJwk],
    getUserImpl: async () => ({ user: null, error: new Error("session revoked") }),
  });
  const failUserRes = await verifySessionWithDeps(makeReq(okTok), failUserH.deps);
  assertEquals(failUserRes.errorResponse?.status, 401);
  assertEquals(failUserH.getLastReason(), "get_user_failed");
  assertEquals(failUserH.getGetUserCalls(), 1);
});

// ----------------------------------------------------------------------------
// 2. F6 — Malformed JWT Header & Payload Structures (Never 500 / TypeError)
// ----------------------------------------------------------------------------
Deno.test("F6: malformed JSON primitives, null, arrays, and invalid base64 return 401", async () => {
  const key1 = await generateEs256Key("kid-1");
  const h = makeHarness({ keys: [key1.publicJwk] });

  const badTokens: Array<[string, string]> = [
    ["null_null", "bnVsbA.bnVsbA.eA"],
    ["array_header", `${b64UrlEncodeJson([])}.${b64UrlEncodeJson({})}.eA`],
    ["array_payload", `${b64UrlEncodeJson({ alg: "ES256", kid: "kid-1" })}.${b64UrlEncodeJson([])}.eA`],
    ["num_header", `${b64UrlEncodeJson(123)}.${b64UrlEncodeJson({})}.eA`],
    ["str_payload", `${b64UrlEncodeJson({ alg: "ES256", kid: "kid-1" })}.${b64UrlEncodeJson("hello")}.eA`],
    ["bool_header", `${b64UrlEncodeJson(true)}.${b64UrlEncodeJson({})}.eA`],
    ["invalid_json", `${b64UrlEncode(new TextEncoder().encode("{bad"))}.${b64UrlEncodeJson({})}.eA`],
    ["bad_b64", "!!!.@@@.###"],
    ["two_parts", "abc.def"],
  ];

  for (const [label, tok] of badTokens) {
    const res = await verifySessionWithDeps(makeReq(tok), h.deps);
    assertEquals(res.errorResponse?.status, 401, `${label}: expected 401`);
    const body = await res.errorResponse!.json();
    assertEquals(body?.error?.code, "UNAUTHORIZED", `${label}: public error code`);
    assertEquals(h.getJwksFetchCount(), 0, `${label}: must not fetch JWKS`);
  }
});

// ----------------------------------------------------------------------------
// 3. F7 — JWKS Cache State Machine (Deterministic Fake Time & Promises)
// ----------------------------------------------------------------------------
Deno.test("F7: positive 5m TTL, expiry refresh, concurrent single-flight, and 10s cooldown", async () => {
  const key1 = await generateEs256Key("kid-1");
  const clock = makeFakeClock();
  let gate: Deferred<Response> | null = null;
  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: async () => {
      if (gate) return await gate.promise;
      return new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 });
    },
  });

  // 1. Initial fetch caches kid-1 for 5m.
  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  // 2. Cache hits within 5m TTL trigger 0 fetches.
  clock.advanceBy(JWKS_CACHE_TTL_MS - 1_000);
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  // 3. After 5m TTL expires, next request refreshes JWKS.
  clock.advanceBy(2_000);
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 2);

  // 4. Advance past 10s success cooldown, then fire 25 concurrent unknown-kid requests -> 1 fetch!
  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS + 100);
  gate = deferred<Response>();
  const unknownToks = await Promise.all(
    Array.from({ length: 25 }, async (_, i) =>
      await signEs256Jwt(key1, baseClaims(clock.nowSec()), { kid: `unknown-${i}` })),
  );
  const pending = Promise.all(unknownToks.map((t) => verifySessionWithDeps(makeReq(t), h.deps)));
  await Promise.resolve();
  assertEquals(h.getJwksFetchCount(), 3, "25 concurrent unknown kids must coalesce into 1 fetch");
  gate.resolve(new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 }));
  gate = null;
  const burstResults = await pending;
  assert(burstResults.every((r) => r.errorResponse?.status === 401));

  // 5. Additional unknown-kid requests within 10s cooldown -> 0 additional fetches.
  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS - 500);
  const suppressedTok = await signEs256Jwt(key1, baseClaims(clock.nowSec()), { kid: "unknown-after" });
  assertEquals((await verifySessionWithDeps(makeReq(suppressedTok), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 3);
});

Deno.test("F7: failed fetch & 3s timeout preserve valid cached keys, back off 2s, and recover", async () => {
  const key1 = await generateEs256Key("kid-1");
  const key2 = await generateEs256Key("kid-2");
  const clock = makeFakeClock();
  let mode: "ok_k1" | "fail_503" | "hang" | "ok_k1_k2" = "ok_k1";

  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: async (_url, init) => {
      if (mode === "ok_k1") {
        return new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 });
      }
      if (mode === "fail_503") {
        return new Response("down", { status: 503 });
      }
      if (mode === "hang") {
        return await new Promise<Response>((_res, rej) => {
          init?.signal?.addEventListener("abort", () => rej(new DOMException("aborted", "AbortError")));
        });
      }
      return new Response(JSON.stringify({ keys: [key1.publicJwk, key2.publicJwk] }), { status: 200 });
    },
  });

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const tok2 = await signEs256Jwt(key2, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  // Trigger 503 failure on unknown kid -> must preserve key1 and apply 2s backoff.
  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS + 100);
  mode = "fail_503";
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);
  // Cached key1 still works!
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);

  // Within 2s backoff -> suppressed.
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS - 200);
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);

  // After 2s backoff -> timeout test (3s abort -> 401, never 500, key1 preserved).
  clock.advanceBy(300);
  mode = "hang";
  const hangPromise = verifySessionWithDeps(makeReq(tok2), h.deps);
  await Promise.resolve();
  assertEquals(h.getJwksFetchCount(), 3);
  clock.advanceBy(JWKS_FETCH_TIMEOUT_MS + 10);
  const hangRes = await hangPromise;
  assertEquals(hangRes.errorResponse?.status, 401);
  assertEquals(h.getLastReason(), "unknown_kid");
  assertEquals(clock.pendingCount(), 0);
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);

  // Recovery after 2s failure backoff picks up rotated key2!
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS + 100);
  mode = "ok_k1_k2";
  assert((await verifySessionWithDeps(makeReq(tok2), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 4);
});

Deno.test("F7: key rotation discovered after 10s cooldown during continuous unknown-kid traffic", async () => {
  const key1 = await generateEs256Key("kid-1");
  const key2 = await generateEs256Key("kid-2");
  const clock = makeFakeClock();
  let rotated = false;

  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: async () => {
      const keys = rotated ? [key1.publicJwk, key2.publicJwk] : [key1.publicJwk];
      return new Response(JSON.stringify({ keys }), { status: 200 });
    },
  });

  // Attacker unknown kid refreshes at t=0.
  const attackerTok0 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }), { kid: "atk-0" });
  assertEquals((await verifySessionWithDeps(makeReq(attackerTok0), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 1);

  // GoTrue rotates keys immediately afterwards.
  rotated = true;
  const tok2 = await signEs256Jwt(key2, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));

  // During 10s cooldown, unknown kids AND kid-2 are suppressed (0 extra fetches).
  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS - 1);
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 1);

  // At t=10s, even an ATTACKER unknown kid triggers full keyset refresh and caches kid-2!
  clock.advanceBy(1);
  const attackerTok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }), { kid: "atk-1" });
  assertEquals((await verifySessionWithDeps(makeReq(attackerTok1), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);

  // Immediately afterwards, legitimate kid-2 succeeds with 0 extra fetches!
  assert((await verifySessionWithDeps(makeReq(tok2), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 2);
});

Deno.test("F7: SUPABASE_JWKS env bootstraps cold cache only and never overwrites live rotated keys", async () => {
  const key1 = await generateEs256Key("kid-1");
  const key2 = await generateEs256Key("kid-2");
  const clock = makeFakeClock();
  const h = makeHarness({
    keys: [key2.publicJwk],
    env: { SUPABASE_JWKS: JSON.stringify({ keys: [key1.publicJwk] }) },
    clock,
    fetchImpl: async () => new Response(JSON.stringify({ keys: [key2.publicJwk] }), { status: 200 }),
  });

  // Cold cache hit via env bootstrap -> 0 fetches!
  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 0);

  // Unknown kid-2 fetches live rotated keys (replaces env-bootstrapped key1).
  const tok2 = await signEs256Jwt(key2, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(tok2), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  // Env bootstrap MUST NOT re-inject old key1 after live swap!
  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS + 100);
  const resOld = await verifySessionWithDeps(makeReq(tok1), h.deps);
  assertEquals(resOld.errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);
});

Deno.test("F7: stale in-flight refresh completes cleanly without corrupting newer state", async () => {
  const key1 = await generateEs256Key("kid-1");
  const clock = makeFakeClock();
  const d1 = deferred<Response>();
  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: () => d1.promise,
  });

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const p1 = verifySessionWithDeps(makeReq(tok1), h.deps);
  await Promise.resolve();
  // Fire the 3s timeout while d1 is still unresolved.
  clock.advanceBy(JWKS_FETCH_TIMEOUT_MS + 1);
  const r1 = await p1;
  assertEquals(r1.errorResponse?.status, 401);
  assertEquals(h.jwksState.inFlightRefresh, null);

  // Now the stale promise resolves late — must NOT overwrite cache or throw.
  d1.resolve(new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 }));
  await Promise.resolve();
  await Promise.resolve();
  assertEquals(h.jwksState.cachedKeys.length, 0);
});

// ----------------------------------------------------------------------------
// 4. F8 — Explicit Local Issuer Opt-In (D2 Option A)
// ----------------------------------------------------------------------------
Deno.test("F8: strict issuer matching, explicit opt-in, loopback-only, and SUPABASE_JWT_ISSUER precedence", () => {
  const makeEnv = (m: Record<string, string | undefined>) => (k: string) => m[k];

  // Hosted HTTPS never allows loopback aliases even with opt-in flag.
  const hosted = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "https://proj.supabase.co",
    UPLIFT_ALLOW_LOCAL_JWT_ISSUERS: "true",
  }));
  assert(hosted.has("https://proj.supabase.co/auth/v1"));
  assert(!hosted.has("http://127.0.0.1:54321/auth/v1"));
  assert(!hosted.has("http://kong:8000/auth/v1"));

  // HTTP loopback WITHOUT opt-in does NOT allow aliases.
  const kongNoOpt = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "http://kong:8000",
  }));
  assert(kongNoOpt.has("http://kong:8000/auth/v1"));
  assert(!kongNoOpt.has("http://127.0.0.1:54321/auth/v1"));
  assert(!kongNoOpt.has("http://localhost:54321/auth/v1"));

  // HTTP loopback WITH explicit opt-in allows loopback aliases (and custom port).
  const kongOpt = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "http://kong:8000",
    UPLIFT_ALLOW_LOCAL_JWT_ISSUERS: "true",
  }));
  assert(kongOpt.has("http://kong:8000/auth/v1"));
  assert(kongOpt.has("http://127.0.0.1:54321/auth/v1"));
  assert(kongOpt.has("http://localhost:54321/auth/v1"));
  assert(!kongOpt.has("http://evil.example/auth/v1"));

  // Non-loopback HTTP NEVER gains loopback aliases even with opt-in flag.
  const nonLoop = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "http://internal-auth.corp:8000",
    UPLIFT_ALLOW_LOCAL_JWT_ISSUERS: "true",
  }));
  assert(nonLoop.has("http://internal-auth.corp:8000/auth/v1"));
  assert(!nonLoop.has("http://127.0.0.1:54321/auth/v1"));
  assert(!nonLoop.has("http://kong:8000/auth/v1"));

  // Explicit SUPABASE_JWT_ISSUER takes sole precedence over UPLIFT_JWT_ISSUER and everything else.
  const explicit = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "http://kong:8000",
    UPLIFT_ALLOW_LOCAL_JWT_ISSUERS: "true",
    UPLIFT_JWT_ISSUER: "https://issuer.secondary.example/auth/v1/",
    SUPABASE_JWT_ISSUER: "https://issuer.custom.example/auth/v1/",
  }));
  assertEquals(explicit.size, 1);
  assert(explicit.has("https://issuer.custom.example/auth/v1"));

  // UPLIFT_JWT_ISSUER serves as explicit override when SUPABASE_JWT_ISSUER is unset.
  const upliftExplicit = getAllowedJwtIssuers(makeEnv({
    SUPABASE_URL: "http://kong:8000",
    UPLIFT_ALLOW_LOCAL_JWT_ISSUERS: "true",
    UPLIFT_JWT_ISSUER: "http://127.0.0.1:55321/auth/v1/",
  }));
  assertEquals(upliftExplicit.size, 1);
  assert(upliftExplicit.has("http://127.0.0.1:55321/auth/v1"));
  assert(!upliftExplicit.has("http://kong:8000/auth/v1"));
});

// ----------------------------------------------------------------------------
// 5. P2-1 & P3-3 — Sync-Throw Recovery, Private-Key Rejection, Empty Keys & Post-TTL Backoff
// ----------------------------------------------------------------------------
Deno.test("P2-1: synchronous fetchFn throw clears inFlightRefresh and allows recovery", async () => {
  const key1 = await generateEs256Key("kid-sync-fetch");
  const clock = makeFakeClock();
  let shouldThrow = true;
  let fetchCalls = 0;

  const deps: VerifySessionDeps = {
    getEnv: (name) => (name === "SUPABASE_URL" ? TEST_SUPA_URL : undefined),
    fetchFn: (_url, _init) => {
      fetchCalls++;
      if (shouldThrow) {
        throw new TypeError("sync fetch boom");
      }
      return Promise.resolve(new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 }));
    },
    getUserByToken: async () => ({ user: makeFakeUser(), error: null }),
    nowMs: clock.nowMs,
    jwksState: createJwksCacheState(),
    scheduleTimeout: clock.scheduleTimeout,
    cancelTimeout: clock.cancelTimeout,
  };

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const r1 = await verifySessionWithDeps(makeReq(tok1), deps);
  assertEquals(r1.errorResponse?.status, 401);
  assertEquals(deps.jwksState.inFlightRefresh, null, "inFlightRefresh must be cleared after sync fetchFn throw");
  assertEquals(fetchCalls, 1);
  assertEquals(clock.pendingCount(), 0, "timeout timer must be cancelled in finally");

  // Failure backoff suppresses immediate retry.
  const rBackoff = await verifySessionWithDeps(makeReq(tok1), deps);
  assertEquals(rBackoff.errorResponse?.status, 401);
  assertEquals(fetchCalls, 1);

  // After backoff expires, a healthy fetch succeeds (cache is NOT wedged).
  shouldThrow = false;
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS + 100);
  const r2 = await verifySessionWithDeps(makeReq(tok1), deps);
  assert(r2.user !== null, "subsequent call must recover after sync fetchFn throw");
  assertEquals(fetchCalls, 2);
  assertEquals(deps.jwksState.inFlightRefresh, null);
});

Deno.test("P2-1: synchronous scheduleTimeout throw clears inFlightRefresh and allows recovery", async () => {
  const key1 = await generateEs256Key("kid-sync-sched");
  const clock = makeFakeClock();
  let throwOnSchedule = true;
  let fetchCalls = 0;

  const deps: VerifySessionDeps = {
    getEnv: (name) => (name === "SUPABASE_URL" ? TEST_SUPA_URL : undefined),
    fetchFn: async () => {
      fetchCalls++;
      return new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 });
    },
    getUserByToken: async () => ({ user: makeFakeUser(), error: null }),
    nowMs: clock.nowMs,
    jwksState: createJwksCacheState(),
    scheduleTimeout: (cb, ms) => {
      if (throwOnSchedule) {
        throw new RangeError("sync scheduleTimeout boom");
      }
      return clock.scheduleTimeout(cb, ms);
    },
    cancelTimeout: clock.cancelTimeout,
  };

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const r1 = await verifySessionWithDeps(makeReq(tok1), deps);
  assertEquals(r1.errorResponse?.status, 401);
  assertEquals(deps.jwksState.inFlightRefresh, null, "inFlightRefresh must be cleared after sync scheduleTimeout throw");
  assertEquals(fetchCalls, 0, "fetchFn must not run when scheduleTimeout threw first");

  // Failure backoff applies before retry.
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS - 100);
  const rBackoff = await verifySessionWithDeps(makeReq(tok1), deps);
  assertEquals(rBackoff.errorResponse?.status, 401);
  assertEquals(fetchCalls, 0);

  // After backoff expires and scheduleTimeout works, refresh succeeds cleanly.
  throwOnSchedule = false;
  clock.advanceBy(200);
  const r2 = await verifySessionWithDeps(makeReq(tok1), deps);
  assert(r2.user !== null, "subsequent call must recover after sync scheduleTimeout throw");
  assertEquals(fetchCalls, 1);
  assertEquals(deps.jwksState.inFlightRefresh, null);
});

Deno.test("P3-3: JWKS parser rejects entries containing private key material ('d') in env and live responses", async () => {
  const kp = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const privJwk = {
    ...(await crypto.subtle.exportKey("jwk", kp.privateKey)),
    kid: "kid-priv",
    alg: "ES256",
  } as EcJwk;
  assert("d" in privJwk, "test fixture must include private 'd' field");
  const privPair: Es256KeyPairWithJwk = { kid: "kid-priv", privateKey: kp.privateKey, publicJwk: privJwk };
  const pubKey = await generateEs256Key("kid-pub");

  const clock = makeFakeClock();
  const hEnv = makeHarness({
    keys: [],
    env: { SUPABASE_JWKS: JSON.stringify({ keys: [privJwk] }) },
    clock,
    fetchImpl: async () => new Response(JSON.stringify({ keys: [privJwk] }), { status: 200 }),
  });
  const privTok = await signEs256Jwt(privPair, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const rPriv = await verifySessionWithDeps(makeReq(privTok), hEnv.deps);
  assertEquals(rPriv.errorResponse?.status, 401);
  assertEquals(hEnv.getLastReason(), "unknown_kid");
  assertEquals(hEnv.jwksState.cachedKeys.length, 0);

  // Mixed live JWKS drops private entry and retains only the valid public entry.
  const hMixed = makeHarness({
    keys: [],
    clock,
    fetchImpl: async () => new Response(JSON.stringify({ keys: [privJwk, pubKey.publicJwk] }), { status: 200 }),
  });
  const pubTok = await signEs256Jwt(pubKey, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(pubTok), hMixed.deps)).user !== null);
  assertEquals(hMixed.jwksState.cachedKeys.length, 1);
  assertEquals(hMixed.jwksState.cachedKeys[0].kid, "kid-pub");
  const rPrivMixed = await verifySessionWithDeps(makeReq(privTok), hMixed.deps);
  assertEquals(rPrivMixed.errorResponse?.status, 401);
});

Deno.test("P3-3: HTTP 200 with empty keys array preserves valid cached keys and applies failure backoff", async () => {
  const key1 = await generateEs256Key("kid-1");
  const key2 = await generateEs256Key("kid-2");
  const clock = makeFakeClock();
  let returnEmpty = false;

  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: async () =>
      new Response(JSON.stringify({ keys: returnEmpty ? [] : [key1.publicJwk] }), { status: 200 }),
  });

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  const tok2 = await signEs256Jwt(key2, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 3600 }));
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  clock.advanceBy(JWKS_SUCCESS_COOLDOWN_MS + 100);
  returnEmpty = true;
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);
  assertEquals(h.jwksState.cachedKeys.length, 1);
  assertEquals(h.jwksState.cachedKeys[0].kid, "kid-1");

  // Cached key1 continues verifying with 0 extra fetches.
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 2);

  // Backoff suppresses another unknown-kid fetch during the 2s window.
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS - 200);
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 2);

  // After backoff expires, refresh is attempted again.
  clock.advanceBy(300);
  assertEquals((await verifySessionWithDeps(makeReq(tok2), h.deps)).errorResponse?.status, 401);
  assertEquals(h.getJwksFetchCount(), 3);
});

Deno.test("P3-3: post-TTL failed refresh preserves stale cached keys during backoff and recovers", async () => {
  const key1 = await generateEs256Key("kid-1");
  const key2 = await generateEs256Key("kid-2");
  const clock = makeFakeClock();
  let mode: "ok_k1" | "fail_503" | "ok_k1_k2" = "ok_k1";

  const h = makeHarness({
    keys: [key1.publicJwk],
    clock,
    fetchImpl: async () => {
      if (mode === "ok_k1") {
        return new Response(JSON.stringify({ keys: [key1.publicJwk] }), { status: 200 });
      }
      if (mode === "fail_503") {
        return new Response("upstream down", { status: 503 });
      }
      return new Response(JSON.stringify({ keys: [key1.publicJwk, key2.publicJwk] }), { status: 200 });
    },
  });

  const tok1 = await signEs256Jwt(key1, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 7200 }));
  const tok2 = await signEs256Jwt(key2, baseClaims(clock.nowSec(), { exp: clock.nowSec() + 7200 }));
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 1);

  // Expire positive cache TTL (5m) and fail refresh with 503.
  clock.advanceBy(JWKS_CACHE_TTL_MS + 1_000);
  assert(clock.nowMs() >= h.jwksState.cacheFreshUntilMs, "positive cache TTL must be expired");
  mode = "fail_503";
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null, "stale cached key1 must still verify after failed post-TTL refresh");
  assertEquals(h.getJwksFetchCount(), 2);

  // During failure backoff (while TTL remains expired), tok1 succeeds with 0 extra fetches.
  clock.advanceBy(JWKS_FAILURE_BACKOFF_MS - 200);
  assert(clock.nowMs() >= h.jwksState.cacheFreshUntilMs);
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 2);

  // After backoff expires and upstream recovers, both key1 and rotated key2 verify.
  clock.advanceBy(300);
  mode = "ok_k1_k2";
  assert((await verifySessionWithDeps(makeReq(tok2), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 3);
  assert((await verifySessionWithDeps(makeReq(tok1), h.deps)).user !== null);
  assertEquals(h.getJwksFetchCount(), 3);
});

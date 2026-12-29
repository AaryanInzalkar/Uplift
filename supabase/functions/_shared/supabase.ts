import { createClient, type SupabaseClient, type User } from "npm:@supabase/supabase-js@2";
import { toAlarmErrorResponse } from "./alarm-errors.ts";
import { errorResponse } from "./errors.ts";

function getEnv(name: string): string {
  const value = Deno.env.get(name)?.trim();
  if (!value) {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  return value;
}

function getOptionalEnv(name: string): string | undefined {
  return Deno.env.get(name);
}

export function createServiceClient(): SupabaseClient {
  return createClient(getEnv("SUPABASE_URL"), getEnv("SUPABASE_SERVICE_ROLE_KEY"), {
    auth: {
      autoRefreshToken: false,
      persistSession: false,
    },
  });
}

export type AuthResult =
  | { user: User; errorResponse: null }
  | { user: null; errorResponse: Response };

/**
 * Verifies the caller's JWT with Supabase Auth and derives the acting user ID strictly
 * from the verified token — never from request body parameters.
 */
export async function requireAuthenticatedUser(req: Request): Promise<AuthResult> {
  const authHeader = req.headers.get("Authorization")?.trim();
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Authentication is required."),
    };
  }

  const token = authHeader.slice("Bearer ".length).trim();
  if (!token) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Authentication token is missing."),
    };
  }

  const userClient = createClient(getEnv("SUPABASE_URL"), getEnv("SUPABASE_ANON_KEY"), {
    global: {
      headers: { Authorization: `Bearer ${token}` },
    },
    auth: {
      autoRefreshToken: false,
      persistSession: false,
    },
  });

  const { data, error } = await userClient.auth.getUser(token);
  if (error || !data?.user) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."),
    };
  }

  return { user: data.user, errorResponse: null };
}

export interface VerifiedSessionResultOk {
  user: User;
  sessionId: string;
  amr: ReadonlyArray<Record<string, unknown>>;
  errorResponse: null;
}

export interface VerifiedSessionResultErr {
  user: null;
  sessionId: null;
  amr: null;
  errorResponse: Response;
}

export type VerifiedSessionResult = VerifiedSessionResultOk | VerifiedSessionResultErr;

export type FreshAuthResult =
  | {
    user: User;
    sessionId: string;
    amrAuthenticatedAtIso: string;
    errorResponse: null;
  }
  | {
    user: null;
    sessionId: null;
    amrAuthenticatedAtIso: null;
    errorResponse: Response;
  };

export type EcJwk = JsonWebKey & { kid?: string; alg?: string };

export interface JwksCacheState {
  cachedKeys: ReadonlyArray<EcJwk>;
  cacheFreshUntilMs: number;
  nextAllowedRefreshAtMs: number;
  inFlightRefresh: Promise<void> | null;
  envBootstrapped: boolean;
}

export interface VerifySessionDeps {
  getEnv: (name: string) => string | undefined;
  fetchFn: (input: string, init?: RequestInit) => Promise<Response>;
  getUserByToken: (token: string) => Promise<{ user: User | null; error: unknown }>;
  nowMs: () => number;
  jwksState: JwksCacheState;
  scheduleTimeout?: (callback: () => void, ms: number) => number;
  cancelTimeout?: (id: number) => void;
  /** Diagnostic hook strictly for isolated unit tests — never surfaced in HTTP responses. */
  onRejectReason?: (reason: string) => void;
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const JWKS_CACHE_TTL_MS = 5 * 60 * 1000;
export const JWKS_SUCCESS_COOLDOWN_MS = 10_000;
export const JWKS_FAILURE_BACKOFF_MS = 2_000;
export const JWKS_FETCH_TIMEOUT_MS = 3_000;

export function createJwksCacheState(): JwksCacheState {
  return {
    cachedKeys: [],
    cacheFreshUntilMs: 0,
    nextAllowedRefreshAtMs: 0,
    inFlightRefresh: null,
    envBootstrapped: false,
  };
}

const defaultJwksCacheState = createJwksCacheState();

function isPlainJsonObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function decodeBase64Url(input: string): Uint8Array<ArrayBuffer> | null {
  if (!input || !/^[A-Za-z0-9_-]+$/.test(input)) {
    return null;
  }
  try {
    const pad = input.length % 4 === 0 ? "" : "=".repeat(4 - (input.length % 4));
    const binary = atob(input.replace(/-/g, "+").replace(/_/g, "/") + pad);
    const bytes = new Uint8Array(new ArrayBuffer(binary.length));
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

function parseJwksEntries(raw: unknown): Array<EcJwk> {
  const list = Array.isArray(raw)
    ? raw
    : (isPlainJsonObject(raw) && Array.isArray(raw.keys))
    ? raw.keys
    : [];
  return list.filter((entry): entry is EcJwk => {
    if (!isPlainJsonObject(entry)) return false;
    return entry.kty === "EC" && entry.crv === "P-256" && entry.alg === "ES256" && !("d" in entry);
  });
}

function findKeyByKid(keys: ReadonlyArray<EcJwk>, kid: string): EcJwk | null {
  return keys.find((k) => k.kid === kid) ?? null;
}

/**
 * Bounded O(1)-memory JWKS resolver with single-flight refresh, TTL, success cooldown,
 * failure backoff, fetch timeout, cold-start-only env bootstrap, and preservation of
 * previously cached valid keys across refresh failures.
 */
async function resolveEs256PublicJwk(
  kid: string,
  deps: Pick<
    VerifySessionDeps,
    "getEnv" | "fetchFn" | "nowMs" | "jwksState" | "scheduleTimeout" | "cancelTimeout"
  >,
): Promise<EcJwk | null> {
  const state = deps.jwksState;
  const now = deps.nowMs();

  // 1. [CACHE_HIT] Positive TTL cache hit.
  if (now < state.cacheFreshUntilMs) {
    const hit = findKeyByKid(state.cachedKeys, kid);
    if (hit) return hit;
  }

  // 2. [ENV_BOOTSTRAP] Seed cold cache once from SUPABASE_JWKS env; never overwrite live keys.
  if (!state.envBootstrapped && state.cachedKeys.length === 0) {
    state.envBootstrapped = true;
    const envRaw = deps.getEnv("SUPABASE_JWKS")?.trim();
    if (envRaw) {
      try {
        const envKeys = parseJwksEntries(JSON.parse(envRaw));
        if (envKeys.length > 0) {
          state.cachedKeys = envKeys;
          state.cacheFreshUntilMs = now + JWKS_CACHE_TTL_MS;
          const hit = findKeyByKid(envKeys, kid);
          if (hit) return hit;
        }
      } catch {
        // Ignore malformed env bootstrap and fall through to live JWKS fetch.
      }
    }
  }

  // 3. [COALESCED_WAIT] Share any active single-flight refresh.
  if (state.inFlightRefresh !== null) {
    await state.inFlightRefresh;
    return findKeyByKid(state.cachedKeys, kid);
  }

  // 4. [COOLDOWN_SUPPRESSED] Bound upstream fetch rate without per-kid negative cache.
  if (now < state.nextAllowedRefreshAtMs) {
    return findKeyByKid(state.cachedKeys, kid);
  }

  const supabaseUrl = deps.getEnv("SUPABASE_URL")?.trim();
  if (!supabaseUrl) {
    state.nextAllowedRefreshAtMs = deps.nowMs() + JWKS_FAILURE_BACKOFF_MS;
    return findKeyByKid(state.cachedKeys, kid);
  }

  const jwksUrl = `${supabaseUrl.replace(/\/+$/, "")}/auth/v1/.well-known/jwks.json`;
  const schedule = deps.scheduleTimeout ?? ((cb, ms) => Number(setTimeout(cb, ms)));
  const cancel = deps.cancelTimeout ?? ((id) => clearTimeout(id));

  // 5. [REFRESHING] Single-flight live fetch with explicit timeout.
  // Register `state.inFlightRefresh` BEFORE starting refresh work so synchronous
  // throws from `fetchFn` or `scheduleTimeout` always execute after registration
  // and reliably clear `state.inFlightRefresh` in `finally`.
  let startRefresh!: () => void;
  const startGate = new Promise<void>((resolve) => {
    startRefresh = resolve;
  });

  let refreshPromise: Promise<void> | null = null;
  refreshPromise = (async () => {
    await startGate;
    const controller = new AbortController();
    let timeoutId: ReturnType<typeof setTimeout> | number | undefined;
    let timedOut = false;

    try {
      let rejectTimeout!: (reason?: unknown) => void;
      const timeoutPromise = new Promise<never>((_, reject) => {
        rejectTimeout = reject;
      });
      // Schedule strictly outside the Promise executor so a synchronous throw
      // immediately aborts before `deps.fetchFn` is invoked.
      timeoutId = schedule(() => {
        timedOut = true;
        controller.abort();
        rejectTimeout(new Error("JWKS_FETCH_TIMEOUT"));
      }, JWKS_FETCH_TIMEOUT_MS);

      const resp = await Promise.race([
        deps.fetchFn(jwksUrl, { method: "GET", signal: controller.signal }),
        timeoutPromise,
      ]);

      if (!timedOut && resp.ok) {
        const liveKeys = parseJwksEntries(await resp.json());
        if (liveKeys.length > 0) {
          const completedAt = deps.nowMs();
          state.cachedKeys = liveKeys;
          state.cacheFreshUntilMs = completedAt + JWKS_CACHE_TTL_MS;
          state.nextAllowedRefreshAtMs = completedAt + JWKS_SUCCESS_COOLDOWN_MS;
          return;
        }
      }

      // Non-200 or empty/invalid payload: preserve cachedKeys and apply short failure backoff.
      state.nextAllowedRefreshAtMs = deps.nowMs() + JWKS_FAILURE_BACKOFF_MS;
    } catch {
      // Network error, timeout, or synchronous fetchFn/scheduleTimeout throw:
      // preserve cachedKeys and apply short failure backoff.
      state.nextAllowedRefreshAtMs = deps.nowMs() + JWKS_FAILURE_BACKOFF_MS;
    } finally {
      if (timeoutId !== undefined) {
        try {
          cancel(timeoutId as number);
        } catch {
          // Never allow cancelTimeout errors to prevent inFlightRefresh cleanup.
        }
      }
      if (state.inFlightRefresh === refreshPromise) {
        state.inFlightRefresh = null;
      }
    }
  })();

  state.inFlightRefresh = refreshPromise;
  startRefresh();
  await refreshPromise;
  return findKeyByKid(state.cachedKeys, kid);
}

function normalizeIssuer(value: string): string {
  return value.trim().replace(/\/+$/, "");
}

function isLoopbackHostname(hostname: string): boolean {
  const lower = hostname.toLowerCase();
  return lower === "kong" || lower === "127.0.0.1" || lower === "localhost" || lower === "::1" || lower === "[::1]";
}

/**
 * F8 (D2 Option A): Explicit issuer precedence and strict local-dev loopback opt-in.
 * - If `SUPABASE_JWT_ISSUER` is set, it is the sole allowed issuer.
 * - Otherwise, only `${SUPABASE_URL}/auth/v1` is allowed by default.
 * - HTTP loopback aliases are added ONLY when `UPLIFT_ALLOW_LOCAL_JWT_ISSUERS=true`
 *   AND `SUPABASE_URL` itself is an HTTP loopback URL (never for HTTPS/hosted URLs
 *   and never for non-loopback HTTP hosts).
 */
export function getAllowedJwtIssuers(
  envGet: (name: string) => string | undefined = getOptionalEnv,
): ReadonlySet<string> {
  const allowed = new Set<string>();
  const explicitIssuer = envGet("SUPABASE_JWT_ISSUER")?.trim() || envGet("UPLIFT_JWT_ISSUER")?.trim();
  if (explicitIssuer) {
    allowed.add(normalizeIssuer(explicitIssuer));
    return allowed;
  }

  const supabaseUrlRaw = envGet("SUPABASE_URL")?.trim();
  if (!supabaseUrlRaw) {
    return allowed;
  }
  const normalizedUrl = normalizeIssuer(supabaseUrlRaw);
  allowed.add(`${normalizedUrl}/auth/v1`);

  const allowLocalAliases = envGet("UPLIFT_ALLOW_LOCAL_JWT_ISSUERS")?.trim().toLowerCase() === "true";
  if (!allowLocalAliases) {
    return allowed;
  }

  try {
    const parsed = new URL(normalizedUrl);
    if (parsed.protocol === "http:" && isLoopbackHostname(parsed.hostname)) {
      allowed.add("http://127.0.0.1:54321/auth/v1");
      allowed.add("http://localhost:54321/auth/v1");
      allowed.add("http://kong:8000/auth/v1");
      if (parsed.port) {
        allowed.add(`http://127.0.0.1:${parsed.port}/auth/v1`);
        allowed.add(`http://localhost:${parsed.port}/auth/v1`);
      }
    }
  } catch {
    // Keep strict exact-match default only.
  }

  return allowed;
}

function hasAuthenticatedAudience(aud: unknown): boolean {
  if (typeof aud === "string") {
    return aud === "authenticated";
  }
  if (Array.isArray(aud)) {
    return aud.some((entry) => entry === "authenticated");
  }
  return false;
}

function failVerified(
  response: Response,
  reason: string,
  onRejectReason?: (reason: string) => void,
): VerifiedSessionResultErr {
  onRejectReason?.(reason);
  return {
    user: null,
    sessionId: null,
    amr: null,
    errorResponse: response,
  };
}

function failFresh(response: Response): FreshAuthResult {
  return {
    user: null,
    sessionId: null,
    amrAuthenticatedAtIso: null,
    errorResponse: response,
  };
}

/**
 * Dependency-injected ES256 JWT + live-session verifier (F6, F7, F8, F10).
 *
 * Verification order deliberately verifies the ES256 cryptographic signature BEFORE
 * evaluating JWT claims (`exp`, `nbf`, `iss`, `aud`, `role`), ensuring claim-rejection
 * branches are genuinely reached only by cryptographically signed tokens.
 */
export async function verifySessionWithDeps(
  req: Request,
  deps: VerifySessionDeps,
): Promise<VerifiedSessionResult> {
  const unauthorized = () => errorResponse(401, "UNAUTHORIZED", "Invalid or expired session.");
  const onReject = deps.onRejectReason;

  const authHeader = req.headers.get("Authorization")?.trim();
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return failVerified(errorResponse(401, "UNAUTHORIZED", "Authentication is required."), "missing_auth", onReject);
  }

  const token = authHeader.slice("Bearer ".length).trim();
  const parts = token.split(".");
  if (parts.length !== 3 || !parts[0] || !parts[1] || !parts[2]) {
    return failVerified(unauthorized(), "malformed_token", onReject);
  }

  const headerBytes = decodeBase64Url(parts[0]);
  const payloadBytes = decodeBase64Url(parts[1]);
  const sigBytes = decodeBase64Url(parts[2]);
  if (!headerBytes || !payloadBytes || !sigBytes) {
    return failVerified(unauthorized(), "malformed_token", onReject);
  }

  let parsedHeader: unknown;
  let parsedPayload: unknown;
  try {
    parsedHeader = JSON.parse(new TextDecoder().decode(headerBytes));
    parsedPayload = JSON.parse(new TextDecoder().decode(payloadBytes));
  } catch {
    return failVerified(unauthorized(), "malformed_json", onReject);
  }

  // F6: Validate decoded header and payload are non-null, non-array plain JSON objects.
  if (!isPlainJsonObject(parsedHeader) || !isPlainJsonObject(parsedPayload)) {
    return failVerified(unauthorized(), "malformed_json", onReject);
  }

  const header = parsedHeader;
  const payload = parsedPayload;

  // Strict ES256 allowlist (rejects HS256 downgrade, `none`, or missing `kid`).
  const alg = typeof header.alg === "string" ? header.alg : "";
  if (alg !== "ES256") {
    return failVerified(unauthorized(), "invalid_alg", onReject);
  }
  const kid = typeof header.kid === "string" ? header.kid.trim() : "";
  if (!kid) {
    return failVerified(unauthorized(), "missing_kid", onReject);
  }

  // Resolve EC P-256 public JWK (bounded single-flight JWKS state machine).
  const jwk = await resolveEs256PublicJwk(kid, deps);
  if (!jwk) {
    return failVerified(unauthorized(), "unknown_kid", onReject);
  }

  // Verify ES256 cryptographic signature BEFORE evaluating claims.
  let sigValid = false;
  try {
    const publicKey = await crypto.subtle.importKey(
      "jwk",
      jwk,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
    sigValid = await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      publicKey,
      sigBytes,
      new TextEncoder().encode(`${parts[0]}.${parts[1]}`),
    );
  } catch {
    sigValid = false;
  }

  if (!sigValid) {
    return failVerified(unauthorized(), "invalid_signature", onReject);
  }

  // Claim validation (strictly post-signature).
  const nowSec = Math.floor(deps.nowMs() / 1000);
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowSec) {
    return failVerified(unauthorized(), "expired", onReject);
  }
  if (payload.nbf !== undefined) {
    if (typeof payload.nbf !== "number" || !Number.isFinite(payload.nbf) || payload.nbf > nowSec + 5) {
      return failVerified(unauthorized(), "not_yet_valid", onReject);
    }
  }

  const iss = typeof payload.iss === "string" ? normalizeIssuer(payload.iss) : "";
  if (!iss || !getAllowedJwtIssuers(deps.getEnv).has(iss)) {
    return failVerified(unauthorized(), "invalid_issuer", onReject);
  }
  if (!hasAuthenticatedAudience(payload.aud)) {
    return failVerified(unauthorized(), "invalid_audience", onReject);
  }
  if (payload.role !== "authenticated") {
    return failVerified(unauthorized(), "invalid_role", onReject);
  }

  // Server-side session/revocation verification (local JWKS verify cannot detect logout).
  const { user, error } = await deps.getUserByToken(token);
  if (error || !user) {
    return failVerified(unauthorized(), "get_user_failed", onReject);
  }

  if (typeof payload.sub !== "string" || payload.sub !== user.id) {
    return failVerified(unauthorized(), "subject_mismatch", onReject);
  }

  const sessionId = typeof payload.session_id === "string" ? payload.session_id.trim().toLowerCase() : "";
  if (!UUID_REGEX.test(sessionId)) {
    return failVerified(unauthorized(), "invalid_session_id", onReject);
  }

  const amr = Array.isArray(payload.amr)
    ? payload.amr.filter((entry): entry is Record<string, unknown> => isPlainJsonObject(entry))
    : [];

  return {
    user,
    sessionId,
    amr,
    errorResponse: null,
  };
}

/**
 * Cryptographically verifies the caller's ES256 JWT against GoTrue JWKS and
 * validates issuer, audience, role, expiry/nbf, live server-side revocation via
 * `auth.getUser(token)`, `sub === user.id`, and UUID `session_id`.
 *
 * Never trusts unverified JWT payloads for session identity or AMR.
 */
export async function requireVerifiedSession(req: Request): Promise<VerifiedSessionResult> {
  return await verifySessionWithDeps(req, {
    getEnv: getOptionalEnv,
    fetchFn: (input, init) => fetch(input, init),
    getUserByToken: async (token) => {
      const userClient = createClient(getEnv("SUPABASE_URL"), getEnv("SUPABASE_ANON_KEY"), {
        global: {
          headers: { Authorization: `Bearer ${token}` },
        },
        auth: {
          autoRefreshToken: false,
          persistSession: false,
        },
      });
      const { data, error } = await userClient.auth.getUser(token);
      return { user: data?.user ?? null, error };
    },
    nowMs: () => Date.now(),
    jwksState: defaultJwksCacheState,
  });
}

/**
 * Pure helper checking that verified `claims.amr` contains a recent `password`
 * authentication timestamp (never trusts `iat`, `email/signup`, or `recovery`).
 */
export function assertFreshPasswordAmr(
  amr: ReadonlyArray<Record<string, unknown>>,
  maxAuthAgeSeconds = 300,
  nowSec = Math.floor(Date.now() / 1000),
): { ok: true; amrAuthenticatedAtIso: string } | { ok: false; errorResponse: Response } {
  const boundedMaxAge = Math.max(30, Math.min(Math.floor(maxAuthAgeSeconds), 900));
  let latestPasswordTs: number | null = null;
  for (const rec of amr) {
    if (rec.method === "password" && typeof rec.timestamp === "number" && Number.isFinite(rec.timestamp)) {
      if (latestPasswordTs === null || rec.timestamp > latestPasswordTs) {
        latestPasswordTs = rec.timestamp;
      }
    }
  }

  if (
    latestPasswordTs === null ||
    latestPasswordTs > nowSec + 5 ||
    (nowSec - latestPasswordTs) > boundedMaxAge
  ) {
    return {
      ok: false,
      errorResponse: errorResponse(403, "FRESH_AUTH_REQUIRED", "Please sign in again to complete this action."),
    };
  }

  return {
    ok: true,
    amrAuthenticatedAtIso: new Date(latestPasswordTs * 1000).toISOString(),
  };
}

/**
 * Path A fresh-authentication verifier (GoTrue v2.199.0 ES256 + authoritative server check):
 * Delegates full JWT & live-session validation to `requireVerifiedSession`, then pre-checks
 * that `claims.amr` contains a recent `password` authentication timestamp (NEVER trusts `iat`,
 * `email/signup`, or `recovery`).
 *
 * Callers MUST also verify freshness authoritatively in PostgreSQL via
 * `verify_fresh_password_session_tx` / `issue_device_re_enrollment_auth_tx`.
 */
export async function requireFreshAuthenticatedSession(
  req: Request,
  maxAuthAgeSeconds = 300,
): Promise<FreshAuthResult> {
  const verified = await requireVerifiedSession(req);
  if (!verified.user) {
    return failFresh(verified.errorResponse);
  }

  const freshCheck = assertFreshPasswordAmr(verified.amr, maxAuthAgeSeconds);
  if (!freshCheck.ok) {
    return failFresh(freshCheck.errorResponse);
  }

  return {
    user: verified.user,
    sessionId: verified.sessionId,
    amrAuthenticatedAtIso: freshCheck.amrAuthenticatedAtIso,
    errorResponse: null,
  };
}

/**
 * F3 / D1: Rejects permanently revoked sessions (recorded in `device_revocation_events`)
 * and dead GoTrue sessions for user-level Stage 6 Edge Function actions.
 * Fails closed on any RPC error.
 */
export async function assertSessionNotRevoked(
  serviceClient: SupabaseClient,
  userId: string,
  sessionId: string,
): Promise<Response | null> {
  const { error } = await serviceClient.rpc("assert_session_not_revoked_tx", {
    p_user_id: userId,
    p_session_id: sessionId,
  });
  if (error) {
    console.error("session_revocation_check_error", { code: error.code });
    return toAlarmErrorResponse(error);
  }
  return null;
}

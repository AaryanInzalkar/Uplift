import { createClient, type SupabaseClient, type User } from "npm:@supabase/supabase-js@2";
import { errorResponse } from "./errors.ts";

function getEnv(name: string): string {
  const value = Deno.env.get(name)?.trim();
  if (!value) {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  return value;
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

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const JWKS_CACHE_TTL_MS = 5 * 60 * 1000;
let cachedJwksKeys: ReadonlyArray<JsonWebKey & { kid?: string; alg?: string }> = [];
let cachedJwksExpiresAtMs = 0;

function decodeBase64Url(input: string): Uint8Array | null {
  if (!input || !/^[A-Za-z0-9_-]+$/.test(input)) {
    return null;
  }
  try {
    const pad = input.length % 4 === 0 ? "" : "=".repeat(4 - (input.length % 4));
    const binary = atob(input.replace(/-/g, "+").replace(/_/g, "/") + pad);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

function parseJwksEntries(raw: unknown): Array<JsonWebKey & { kid?: string; alg?: string }> {
  const list = Array.isArray(raw)
    ? raw
    : (raw && typeof raw === "object" && Array.isArray((raw as { keys?: unknown }).keys))
    ? (raw as { keys: unknown[] }).keys
    : [];
  return list.filter((entry): entry is JsonWebKey & { kid?: string; alg?: string } => {
    if (!entry || typeof entry !== "object") return false;
    const rec = entry as Record<string, unknown>;
    return rec.kty === "EC" && rec.crv === "P-256" && rec.alg === "ES256" && !("d" in rec);
  });
}

async function resolveEs256PublicJwk(
  kid: string,
): Promise<(JsonWebKey & { kid?: string; alg?: string }) | null> {
  const now = Date.now();
  if (cachedJwksExpiresAtMs > now) {
    const hit = cachedJwksKeys.find((k) => k.kid === kid);
    if (hit) return hit;
  }

  // First check SUPABASE_JWKS env (no network hop when populated).
  const envRaw = Deno.env.get("SUPABASE_JWKS")?.trim();
  if (envRaw) {
    try {
      const envKeys = parseJwksEntries(JSON.parse(envRaw));
      if (envKeys.length > 0) {
        cachedJwksKeys = envKeys;
        cachedJwksExpiresAtMs = now + JWKS_CACHE_TTL_MS;
        const hit = envKeys.find((k) => k.kid === kid);
        if (hit) return hit;
      }
    } catch {
      // Fall through to live JWKS endpoint.
    }
  }

  // Refresh from GoTrue public JWKS endpoint (supports key rotation).
  const jwksUrl = `${getEnv("SUPABASE_URL").replace(/\/+$/, "")}/auth/v1/.well-known/jwks.json`;
  const resp = await fetch(jwksUrl, { method: "GET" });
  if (!resp.ok) {
    return null;
  }
  const liveKeys = parseJwksEntries(await resp.json());
  if (liveKeys.length > 0) {
    cachedJwksKeys = liveKeys;
    cachedJwksExpiresAtMs = now + JWKS_CACHE_TTL_MS;
  }
  return liveKeys.find((k) => k.kid === kid) ?? null;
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
 * Path A fresh-authentication verifier (GoTrue v2.199.0 ES256 + authoritative server check):
 * 1. Cryptographically verifies the JWT signature using ES256 / ECDSA P-256 public JWKS
 *    (strictly rejects malformed, unsupported/HS256 downgrade, missing-kid, bad-signature,
 *    and expired tokens).
 * 2. Calls `auth.getUser(token)` so locally valid but revoked/logged-out sessions are rejected.
 * 3. Confirms `claims.sub === user.id`, extracts validated `session_id`, and pre-checks that
 *    `claims.amr` contains a recent `password` authentication timestamp (NEVER trusts `iat`).
 *
 * Callers MUST also verify freshness authoritatively in PostgreSQL via
 * `verify_fresh_password_session_tx` / `issue_device_re_enrollment_auth_tx`.
 */
export async function requireFreshAuthenticatedSession(
  req: Request,
  maxAuthAgeSeconds = 300,
): Promise<FreshAuthResult> {
  const boundedMaxAge = Math.max(30, Math.min(Math.floor(maxAuthAgeSeconds), 900));
  const authHeader = req.headers.get("Authorization")?.trim();
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Authentication is required."));
  }

  const token = authHeader.slice("Bearer ".length).trim();
  const parts = token.split(".");
  if (parts.length !== 3 || !parts[0] || !parts[1] || !parts[2]) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  const headerBytes = decodeBase64Url(parts[0]);
  const payloadBytes = decodeBase64Url(parts[1]);
  const sigBytes = decodeBase64Url(parts[2]);
  if (!headerBytes || !payloadBytes || !sigBytes) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  let header: Record<string, unknown>;
  let payload: Record<string, unknown>;
  try {
    header = JSON.parse(new TextDecoder().decode(headerBytes)) as Record<string, unknown>;
    payload = JSON.parse(new TextDecoder().decode(payloadBytes)) as Record<string, unknown>;
  } catch {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  // Strict ES256 allowlist (rejects HS256 downgrade, `none`, or missing `kid`).
  const alg = typeof header.alg === "string" ? header.alg : "";
  const kid = typeof header.kid === "string" ? header.kid.trim() : "";
  if (alg !== "ES256" || !kid) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  const nowSec = Math.floor(Date.now() / 1000);
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowSec) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  const jwk = await resolveEs256PublicJwk(kid);
  if (!jwk) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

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
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  // Server-side session/revocation verification (local JWKS verify cannot detect logout).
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
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  if (typeof payload.sub !== "string" || payload.sub !== data.user.id) {
    return failFresh(errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."));
  }

  const sessionId = typeof payload.session_id === "string" ? payload.session_id.trim().toLowerCase() : "";
  if (!UUID_REGEX.test(sessionId)) {
    return failFresh(
      errorResponse(403, "FRESH_AUTH_REQUIRED", "Please sign in again to complete this action."),
    );
  }

  // Pre-check `amr` password authentication timestamp (never uses `iat`, which advances on refresh).
  const amrList = Array.isArray(payload.amr) ? payload.amr : [];
  let latestPasswordTs: number | null = null;
  for (const entry of amrList) {
    if (!entry || typeof entry !== "object") continue;
    const rec = entry as Record<string, unknown>;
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
    return failFresh(
      errorResponse(403, "FRESH_AUTH_REQUIRED", "Please sign in again to complete this action."),
    );
  }

  return {
    user: data.user,
    sessionId,
    amrAuthenticatedAtIso: new Date(latestPasswordTs * 1000).toISOString(),
    errorResponse: null,
  };
}

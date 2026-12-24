import type { SupabaseClient } from "npm:@supabase/supabase-js@2";

/**
 * Uplift Stage 6 — Shared FCM HTTP v1 Signer, Protocol Validator & Delivery Dispatcher
 *
 * DELIVERY SEMANTICS (IMPORTANT):
 * - This module provides AT-LEAST-ONCE FCM delivery with database-enforced lease
 *   ownership (Migration 004: `claim_alarm_delivery_tx` / `finalize_alarm_delivery_tx`)
 *   — NOT exactly-once delivery.
 * - A worker may succeed in sending an FCM HTTP v1 request and crash before calling
 *   `finalize_alarm_delivery_tx()`. After `lease_expires_at` passes, a retry reclaims
 *   the SAME `delivery_id` and `dedup_key` and may send a duplicate FCM hint.
 * - Recipient devices MUST treat FCM strictly as an untrusted hint, deduplicate
 *   using stable delivery identity (`alarm_id`, `delivery_id`, `state_version`), and
 *   fetch authoritative state via `reconcile_pending`.
 * - Database transactions, advisory locks, and row locks are NEVER held across
 *   OAuth or FCM network requests.
 * - Never log private keys, access tokens, FCM tokens, service-account JSON, or
 *   Authorization headers.
 */

// ----------------------------------------------------------------------------
// 1. Constants & Strict Protocol Types
// ----------------------------------------------------------------------------
export const FCM_OAUTH_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
export const FCM_OAUTH_TOKEN_AUDIENCE = "https://oauth2.googleapis.com/token";
export const FCM_JWT_LIFETIME_SECONDS = 3600;
export const FCM_DEFAULT_TOKEN_REFRESH_MARGIN_SECONDS = 300;
export const FCM_DATA_PAYLOAD_MAX_BYTES = 4096;
export const FCM_MIN_TTL_SECONDS = 60;
export const FCM_MAX_TTL_SECONDS = 86_400;
export const FCM_DEFAULT_LEASE_SECONDS = 30;
export const FCM_DEFAULT_MAX_ATTEMPTS = 3;
export const FCM_MAX_TOKEN_LENGTH = 512;

export type FcmMessageType =
  | "ALARM_SCHEDULE_REQUESTED"
  | "ALARM_CANCEL_REQUESTED"
  | "ALARM_MIGRATION_RELEASE"
  | "ALARM_STATUS_UPDATED";

export type DeliveryType =
  | "schedule_request"
  | "cancel_request"
  | "migration_release"
  | "status_update";

export type DeliveryMode = "live" | "mock";
export type FcmPriority = "HIGH" | "NORMAL";

export interface FcmServiceAccountCredentials {
  readonly projectId: string;
  readonly clientEmail: string;
  readonly privateKeyPem: string;
}

export type FcmConfigResult =
  | { readonly ok: true; readonly mode: "mock" }
  | { readonly ok: true; readonly mode: "live"; readonly credentials: FcmServiceAccountCredentials }
  | {
    readonly ok: false;
    readonly failureCode: "fcm_mode_invalid" | "fcm_not_configured";
    readonly reason: string;
  };

export interface FcmMessagePolicy {
  readonly deliveryType: DeliveryType;
  readonly priority: FcmPriority;
  readonly defaultTtlSeconds: number;
  readonly maxTtlSeconds: number;
  readonly allowedKeys: readonly string[];
}

export const FCM_MESSAGE_POLICIES: Readonly<Record<FcmMessageType, FcmMessagePolicy>> = {
  ALARM_SCHEDULE_REQUESTED: {
    deliveryType: "schedule_request",
    priority: "HIGH",
    defaultTtlSeconds: 3600,
    maxTtlSeconds: 86_400,
    allowedKeys: [
      "type",
      "alarm_id",
      "delivery_id",
      "dedup_key",
      "state_version",
      "recipient_user_id",
      "scheduled_at",
      "request_expires_at",
      "sent_at",
    ],
  },
  ALARM_CANCEL_REQUESTED: {
    deliveryType: "cancel_request",
    priority: "HIGH",
    defaultTtlSeconds: 900,
    maxTtlSeconds: 3600,
    allowedKeys: [
      "type",
      "alarm_id",
      "delivery_id",
      "dedup_key",
      "state_version",
      "recipient_user_id",
      "sent_at",
    ],
  },
  ALARM_MIGRATION_RELEASE: {
    deliveryType: "migration_release",
    priority: "HIGH",
    defaultTtlSeconds: 900,
    maxTtlSeconds: 3600,
    allowedKeys: [
      "type",
      "alarm_id",
      "delivery_id",
      "dedup_key",
      "state_version",
      "recipient_user_id",
      "sent_at",
    ],
  },
  ALARM_STATUS_UPDATED: {
    deliveryType: "status_update",
    priority: "NORMAL",
    defaultTtlSeconds: 300,
    maxTtlSeconds: 1800,
    allowedKeys: [
      "type",
      "alarm_id",
      "delivery_id",
      "dedup_key",
      "state_version",
      "recipient_user_id",
      "sent_at",
    ],
  },
};

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const PROJECT_ID_REGEX = /^[a-z0-9][a-z0-9-]{4,62}[a-z0-9]$/;
const SIMPLE_EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const PLACEHOLDER_DELIVERY_ID = "00000000-0000-4000-8000-000000000000";

const textEncoder = new TextEncoder();

export class FcmProtocolError extends Error {
  readonly code: string;
  constructor(code: string, message: string) {
    super(message);
    this.name = "FcmProtocolError";
    this.code = code;
  }
}

export class FcmAuthError extends Error {
  readonly code: string;
  constructor(code: string, message: string) {
    super(message);
    this.name = "FcmAuthError";
    this.code = code;
  }
}

// ----------------------------------------------------------------------------
// 2. Explicit Fail-Closed Mode Configuration
// ----------------------------------------------------------------------------
function normalizePem(raw: string): string {
  return raw.replace(/\\n/g, "\n").trim();
}

function hasValidPkcs8PemEnvelope(pem: string): boolean {
  return (
    pem.includes("-----BEGIN PRIVATE KEY-----") &&
    pem.includes("-----END PRIVATE KEY-----") &&
    pem.indexOf("-----BEGIN PRIVATE KEY-----") < pem.indexOf("-----END PRIVATE KEY-----")
  );
}

/**
 * Resolves FCM configuration strictly and fails closed:
 * - `FCM_MODE=mock` -> explicit mock mode only (never calls Firebase).
 * - `FCM_MODE=live` -> requires complete, structurally valid service-account credentials.
 * - Missing or unknown `FCM_MODE` -> fails closed (`fcm_mode_invalid`).
 * - NEVER silently falls back from `live` or missing mode to `mock`.
 */
export function resolveFcmConfig(
  envGet: (name: string) => string | undefined = (name) => Deno.env.get(name),
): FcmConfigResult {
  const rawMode = envGet("FCM_MODE")?.trim().toLowerCase();
  if (!rawMode) {
    return {
      ok: false,
      failureCode: "fcm_mode_invalid",
      reason: "FCM_MODE must be explicitly set to 'mock' or 'live'.",
    };
  }
  if (rawMode === "mock") {
    return { ok: true, mode: "mock" };
  }
  if (rawMode !== "live") {
    return {
      ok: false,
      failureCode: "fcm_mode_invalid",
      reason: "FCM_MODE must be either 'mock' or 'live'.",
    };
  }

  const projectId = envGet("FCM_PROJECT_ID")?.trim() ?? "";
  const clientEmail = envGet("FCM_CLIENT_EMAIL")?.trim() ?? "";
  const privateKeyRaw = envGet("FCM_PRIVATE_KEY") ?? "";
  const privateKeyPem = normalizePem(privateKeyRaw);

  if (!projectId || !PROJECT_ID_REGEX.test(projectId)) {
    return {
      ok: false,
      failureCode: "fcm_not_configured",
      reason: "Missing or invalid FCM_PROJECT_ID for live mode.",
    };
  }
  if (!clientEmail || !SIMPLE_EMAIL_REGEX.test(clientEmail)) {
    return {
      ok: false,
      failureCode: "fcm_not_configured",
      reason: "Missing or invalid FCM_CLIENT_EMAIL for live mode.",
    };
  }
  if (!privateKeyPem || !hasValidPkcs8PemEnvelope(privateKeyPem)) {
    return {
      ok: false,
      failureCode: "fcm_not_configured",
      reason: "Missing or invalid PKCS#8 FCM_PRIVATE_KEY for live mode.",
    };
  }

  return {
    ok: true,
    mode: "live",
    credentials: { projectId, clientEmail, privateKeyPem },
  };
}

// ----------------------------------------------------------------------------
// 3. WebCrypto RS256 Google OAuth2 JWT Signing & Stampede-Safe Token Cache
// ----------------------------------------------------------------------------
function bytesToBase64Url(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function jsonToBase64Url(obj: unknown): string {
  return bytesToBase64Url(textEncoder.encode(JSON.stringify(obj)));
}

export function parsePkcs8PemToDer(pem: string): Uint8Array {
  const normalized = normalizePem(pem);
  if (!hasValidPkcs8PemEnvelope(normalized)) {
    throw new FcmAuthError("fcm_invalid_private_key", "Private key must be a PKCS#8 PEM block.");
  }
  const base64Body = normalized
    .replace("-----BEGIN PRIVATE KEY-----", "")
    .replace("-----END PRIVATE KEY-----", "")
    .replace(/\s+/g, "");
  if (!base64Body) {
    throw new FcmAuthError("fcm_invalid_private_key", "Private key PEM body is empty.");
  }
  let binary: string;
  try {
    binary = atob(base64Body);
  } catch {
    throw new FcmAuthError("fcm_invalid_private_key", "Private key PEM body is not valid Base64.");
  }
  const der = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    der[i] = binary.charCodeAt(i);
  }
  return der;
}

export async function importServiceAccountPrivateKey(pem: string): Promise<CryptoKey> {
  const der = parsePkcs8PemToDer(pem);
  const keyBuffer = new ArrayBuffer(der.byteLength);
  new Uint8Array(keyBuffer).set(der);
  try {
    return await crypto.subtle.importKey(
      "pkcs8",
      keyBuffer,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["sign"],
    );
  } catch {
    throw new FcmAuthError(
      "fcm_invalid_private_key",
      "Unable to import service-account private key for RS256 signing.",
    );
  }
}

export async function createServiceAccountJwt(
  credentials: FcmServiceAccountCredentials,
  nowEpochSeconds: number = Math.floor(Date.now() / 1000),
  preImportedKey?: CryptoKey,
): Promise<string> {
  const iat = Math.floor(nowEpochSeconds);
  const exp = iat + FCM_JWT_LIFETIME_SECONDS;
  const header = { alg: "RS256", typ: "JWT" };
  const payload = {
    iss: credentials.clientEmail,
    sub: credentials.clientEmail,
    scope: FCM_OAUTH_SCOPE,
    aud: FCM_OAUTH_TOKEN_AUDIENCE,
    iat,
    exp,
  };
  const signingInput = `${jsonToBase64Url(header)}.${jsonToBase64Url(payload)}`;
  const key = preImportedKey ?? (await importServiceAccountPrivateKey(credentials.privateKeyPem));
  const signature = await crypto.subtle.sign(
    { name: "RSASSA-PKCS1-v1_5" },
    key,
    textEncoder.encode(signingInput),
  );
  return `${signingInput}.${bytesToBase64Url(new Uint8Array(signature))}`;
}

export interface OAuthAccessTokenResult {
  readonly accessToken: string;
  readonly expiresInSeconds: number;
}

export async function exchangeJwtForAccessToken(
  assertionJwt: string,
  fetchFn: typeof fetch = fetch,
  timeoutMs = 10_000,
): Promise<OAuthAccessTokenResult> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  let res: Response;
  try {
    res = await fetchFn(FCM_OAUTH_TOKEN_AUDIENCE, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
        assertion: assertionJwt,
      }).toString(),
      signal: controller.signal,
    });
  } catch (err) {
    const isAbort = err instanceof DOMException && err.name === "AbortError";
    throw new FcmAuthError(
      isAbort ? "fcm_oauth_timeout" : "fcm_oauth_network_error",
      "OAuth token exchange request failed.",
    );
  } finally {
    clearTimeout(timer);
  }

  if (!res.ok) {
    throw new FcmAuthError(
      "fcm_oauth_rejected",
      `OAuth token endpoint rejected request with HTTP ${res.status}.`,
    );
  }

  let json: unknown;
  try {
    json = await res.json();
  } catch {
    throw new FcmAuthError("fcm_oauth_invalid_response", "OAuth response was not valid JSON.");
  }

  if (!json || typeof json !== "object") {
    throw new FcmAuthError("fcm_oauth_invalid_response", "OAuth response payload was malformed.");
  }
  const rec = json as Record<string, unknown>;
  const accessToken = typeof rec.access_token === "string" ? rec.access_token.trim() : "";
  const expiresInRaw = rec.expires_in;
  const expiresInSeconds = typeof expiresInRaw === "number" ? expiresInRaw : Number(expiresInRaw);

  if (!accessToken) {
    throw new FcmAuthError("fcm_oauth_invalid_response", "OAuth response missing access_token.");
  }
  if (!Number.isFinite(expiresInSeconds) || expiresInSeconds <= 0) {
    throw new FcmAuthError("fcm_oauth_invalid_response", "OAuth response has invalid expires_in.");
  }

  return { accessToken, expiresInSeconds: Math.floor(expiresInSeconds) };
}

interface CachedTokenEntry {
  readonly cacheKey: string;
  readonly accessToken: string;
  readonly expiresAtMs: number;
}

export interface FcmAccessTokenCacheOptions {
  readonly nowMs?: () => number;
  readonly refreshMarginSeconds?: number;
  readonly fetchFn?: typeof fetch;
  readonly exchangeFn?: (
    credentials: FcmServiceAccountCredentials,
    nowEpochSeconds: number,
  ) => Promise<OAuthAccessTokenResult>;
}

/**
 * In-memory access-token cache with safety refresh margin and single-flight
 * promise deduplication to prevent concurrent refresh stampedes.
 */
export class FcmAccessTokenCache {
  private entry: CachedTokenEntry | null = null;
  private inFlight: { cacheKey: string; promise: Promise<string> } | null = null;
  private readonly nowMs: () => number;
  private readonly refreshMarginMs: number;
  private readonly fetchFn: typeof fetch;
  private readonly exchangeFn?: FcmAccessTokenCacheOptions["exchangeFn"];

  constructor(options: FcmAccessTokenCacheOptions = {}) {
    this.nowMs = options.nowMs ?? (() => Date.now());
    const marginSec = options.refreshMarginSeconds ?? FCM_DEFAULT_TOKEN_REFRESH_MARGIN_SECONDS;
    if (!Number.isFinite(marginSec) || marginSec < 0) {
      throw new FcmAuthError("fcm_invalid_cache_config", "refreshMarginSeconds must be >= 0.");
    }
    this.refreshMarginMs = marginSec * 1000;
    this.fetchFn = options.fetchFn ?? fetch;
    this.exchangeFn = options.exchangeFn;
  }

  async getAccessToken(credentials: FcmServiceAccountCredentials): Promise<string> {
    const cacheKey = `${credentials.projectId}:${credentials.clientEmail}`;
    const now = this.nowMs();

    if (
      this.entry &&
      this.entry.cacheKey === cacheKey &&
      now < this.entry.expiresAtMs - this.refreshMarginMs
    ) {
      return this.entry.accessToken;
    }

    if (this.inFlight && this.inFlight.cacheKey === cacheKey) {
      return await this.inFlight.promise;
    }

    const promise = (async () => {
      const startMs = this.nowMs();
      const result = this.exchangeFn
        ? await this.exchangeFn(credentials, Math.floor(startMs / 1000))
        : await exchangeJwtForAccessToken(
          await createServiceAccountJwt(credentials, Math.floor(startMs / 1000)),
          this.fetchFn,
        );
      this.entry = {
        cacheKey,
        accessToken: result.accessToken,
        expiresAtMs: startMs + result.expiresInSeconds * 1000,
      };
      return result.accessToken;
    })();

    this.inFlight = { cacheKey, promise };
    try {
      return await promise;
    } finally {
      if (this.inFlight?.promise === promise) {
        this.inFlight = null;
      }
    }
  }

  invalidate(): void {
    this.entry = null;
  }
}

// ----------------------------------------------------------------------------
// 4. Strict 4-Type Data-Only Payload Protocol & Exact UTF-8 4 KB Limit
// ----------------------------------------------------------------------------
export function isValidUuid(value: unknown): value is string {
  return typeof value === "string" && UUID_REGEX.test(value.trim());
}

function isValidIsoTimestamp(value: unknown): value is string {
  if (typeof value !== "string") return false;
  const trimmed = value.trim();
  if (!trimmed || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/.test(trimmed)) return false;
  return !Number.isNaN(Date.parse(trimmed));
}

export function buildDeliveryDedupKey(
  deliveryType: DeliveryType,
  alarmId: string,
  deviceId: string,
  stateVersion: number,
): string {
  if (!isValidUuid(alarmId)) {
    throw new FcmProtocolError("invalid_alarm_id", "alarmId must be a valid UUID.");
  }
  if (!isValidUuid(deviceId)) {
    throw new FcmProtocolError("invalid_device_id", "deviceId must be a valid UUID.");
  }
  if (!Number.isInteger(stateVersion) || stateVersion < 1) {
    throw new FcmProtocolError("invalid_state_version", "stateVersion must be an integer >= 1.");
  }
  const validTypes: readonly string[] = [
    "schedule_request",
    "cancel_request",
    "migration_release",
    "status_update",
  ];
  if (!validTypes.includes(deliveryType)) {
    throw new FcmProtocolError("invalid_delivery_type", "Unsupported delivery type.");
  }
  const key = `${deliveryType}:${alarmId.trim().toLowerCase()}:${deviceId.trim().toLowerCase()}:v${stateVersion}`;
  if (key.length < 8 || key.length > 200) {
    throw new FcmProtocolError("invalid_dedup_key", "Generated dedup_key length is out of bounds.");
  }
  return key;
}

export function getSerializedUtf8ByteLength(data: Readonly<Record<string, string>>): number {
  return textEncoder.encode(JSON.stringify(data)).byteLength;
}

/**
 * Pure UTF-8 byte-limit assertion used by `validateAndBuildFcmDataPayload` and
 * unit-tested directly at exact 4096/4097-byte boundaries without weakening schemas.
 */
export function assertFcmDataPayloadWithinByteLimit(
  data: Readonly<Record<string, string>>,
  maxBytes: number = FCM_DATA_PAYLOAD_MAX_BYTES,
): number {
  const byteLength = getSerializedUtf8ByteLength(data);
  if (byteLength > maxBytes) {
    throw new FcmProtocolError(
      "payload_too_large",
      `Serialized FCM data payload (${byteLength} bytes) exceeds ${maxBytes} bytes.`,
    );
  }
  return byteLength;
}

export function isValidFcmMessageType(value: unknown): value is FcmMessageType {
  return (
    typeof value === "string" &&
    Object.prototype.hasOwnProperty.call(FCM_MESSAGE_POLICIES, value)
  );
}

/**
 * Strictly validates an FCM data-only payload against the 4 allowed schemas:
 * - Rejects unknown message types.
 * - Rejects ANY unknown / extra key (blocks labels, cancel_reason, device_id,
 *   fcm_token, notification, metadata, etc.).
 * - Validates UUIDs, state_version, dedup_key, and ISO-8601 timestamps.
 * - Enforces <= 4096 serialized UTF-8 bytes (`FCM_DATA_PAYLOAD_MAX_BYTES`).
 */
export function validateAndBuildFcmDataPayload(
  rawInput: Readonly<Record<string, unknown>>,
): Record<string, string> {
  if (!rawInput || typeof rawInput !== "object" || Array.isArray(rawInput)) {
    throw new FcmProtocolError("invalid_payload", "FCM data payload must be a plain object.");
  }

  const rawType = rawInput.type;
  if (!isValidFcmMessageType(rawType)) {
    throw new FcmProtocolError("invalid_message_type", "Unsupported FCM message type.");
  }

  const policy = FCM_MESSAGE_POLICIES[rawType];
  const allowedSet = new Set<string>(policy.allowedKeys);
  for (const key of Object.keys(rawInput)) {
    if (!allowedSet.has(key)) {
      throw new FcmProtocolError("unexpected_payload_key", `Unexpected FCM payload key: ${key}.`);
    }
  }

  const alarmId = rawInput.alarm_id;
  const deliveryId = rawInput.delivery_id;
  const dedupKey = rawInput.dedup_key;
  const recipientUserId = rawInput.recipient_user_id;
  const sentAt = rawInput.sent_at;
  const stateVersionRaw = rawInput.state_version;

  if (!isValidUuid(alarmId)) {
    throw new FcmProtocolError("invalid_alarm_id", "alarm_id must be a valid UUID.");
  }
  if (!isValidUuid(deliveryId)) {
    throw new FcmProtocolError("invalid_delivery_id", "delivery_id must be a valid UUID.");
  }
  if (!isValidUuid(recipientUserId)) {
    throw new FcmProtocolError("invalid_recipient_id", "recipient_user_id must be a valid UUID.");
  }
  if (typeof dedupKey !== "string" || dedupKey.trim().length < 8 || dedupKey.trim().length > 200) {
    throw new FcmProtocolError("invalid_dedup_key", "dedup_key must be 8..200 characters.");
  }
  if (!isValidIsoTimestamp(sentAt)) {
    throw new FcmProtocolError("invalid_timestamp", "sent_at must be a valid ISO-8601 timestamp.");
  }

  const stateVersionStr = typeof stateVersionRaw === "number"
    ? (Number.isInteger(stateVersionRaw) ? String(stateVersionRaw) : "")
    : (typeof stateVersionRaw === "string" ? stateVersionRaw.trim() : "");
  if (!/^[1-9][0-9]*$/.test(stateVersionStr)) {
    throw new FcmProtocolError("invalid_state_version", "state_version must be an integer >= 1.");
  }

  const data: Record<string, string> = {
    type: rawType,
    alarm_id: alarmId.trim().toLowerCase(),
    delivery_id: deliveryId.trim().toLowerCase(),
    dedup_key: dedupKey.trim(),
    state_version: stateVersionStr,
    recipient_user_id: recipientUserId.trim().toLowerCase(),
    sent_at: sentAt.trim(),
  };

  if (rawType === "ALARM_SCHEDULE_REQUESTED") {
    const scheduledAt = rawInput.scheduled_at;
    const requestExpiresAt = rawInput.request_expires_at;
    if (!isValidIsoTimestamp(scheduledAt)) {
      throw new FcmProtocolError("invalid_timestamp", "scheduled_at must be ISO-8601.");
    }
    if (!isValidIsoTimestamp(requestExpiresAt)) {
      throw new FcmProtocolError("invalid_timestamp", "request_expires_at must be ISO-8601.");
    }
    data.scheduled_at = scheduledAt.trim();
    data.request_expires_at = requestExpiresAt.trim();
  }

  // Enforce exact allowlist completeness and UTF-8 byte ceiling via shared helper.
  if (Object.keys(data).length !== policy.allowedKeys.length) {
    throw new FcmProtocolError("invalid_payload", "FCM data payload is missing required fields.");
  }

  assertFcmDataPayloadWithinByteLimit(data, FCM_DATA_PAYLOAD_MAX_BYTES);

  return data;
}

export interface FcmHttpV1RequestBody {
  readonly message: {
    readonly token: string;
    readonly data: Record<string, string>;
    readonly android: {
      readonly priority: FcmPriority;
      readonly ttl: string;
    };
  };
}

export interface BuildFcmRequestOptions {
  readonly ttlSeconds?: number;
  readonly priority?: FcmPriority;
}

export function buildFcmHttpV1Request(
  targetFcmToken: string,
  dataPayload: Readonly<Record<string, unknown>>,
  options: BuildFcmRequestOptions = {},
): FcmHttpV1RequestBody {
  const token = typeof targetFcmToken === "string" ? targetFcmToken.trim() : "";
  if (!token || token.length > FCM_MAX_TOKEN_LENGTH || /\s/.test(token)) {
    throw new FcmProtocolError("invalid_target_token", "Target FCM token is invalid.");
  }

  const validatedData = validateAndBuildFcmDataPayload(dataPayload);
  const policy = FCM_MESSAGE_POLICIES[validatedData.type as FcmMessageType];

  const priority = options.priority ?? policy.priority;
  if (priority !== "HIGH" && priority !== "NORMAL") {
    throw new FcmProtocolError("invalid_priority", "FCM priority must be HIGH or NORMAL.");
  }
  if (priority !== policy.priority) {
    throw new FcmProtocolError(
      "invalid_priority",
      `Message type ${validatedData.type} requires priority ${policy.priority}.`,
    );
  }

  const ttlSeconds = options.ttlSeconds ?? policy.defaultTtlSeconds;
  if (
    !Number.isInteger(ttlSeconds) ||
    ttlSeconds < FCM_MIN_TTL_SECONDS ||
    ttlSeconds > policy.maxTtlSeconds
  ) {
    throw new FcmProtocolError(
      "invalid_ttl",
      `TTL for ${validatedData.type} must be an integer between ${FCM_MIN_TTL_SECONDS} and ${policy.maxTtlSeconds} seconds.`,
    );
  }

  return {
    message: {
      token,
      data: validatedData,
      android: {
        priority,
        ttl: `${ttlSeconds}s`,
      },
    },
  };
}

// ----------------------------------------------------------------------------
// 5. Conservative Invalid-Token & FCM HTTP Error Classification
// ----------------------------------------------------------------------------
export type FcmErrorKind =
  | "unregistered_token"
  | "invalid_token"
  | "invalid_payload"
  | "auth_error"
  | "sender_mismatch"
  | "quota_exceeded"
  | "transient_unavailable"
  | "network_error"
  | "unknown";

export interface FcmErrorClassification {
  readonly kind: FcmErrorKind;
  readonly failureCode: string;
  readonly shouldRevokeToken: boolean;
  readonly retryable: boolean;
}

function extractFcmErrorDetails(body: unknown): {
  status: string | null;
  message: string;
  fcmErrorCode: string | null;
  hasTokenFieldViolation: boolean;
} {
  if (!body || typeof body !== "object") {
    return { status: null, message: "", fcmErrorCode: null, hasTokenFieldViolation: false };
  }
  const errObj = (body as Record<string, unknown>).error;
  if (!errObj || typeof errObj !== "object") {
    return { status: null, message: "", fcmErrorCode: null, hasTokenFieldViolation: false };
  }
  const rec = errObj as Record<string, unknown>;
  const status = typeof rec.status === "string" ? rec.status.trim().toUpperCase() : null;
  const message = typeof rec.message === "string" ? rec.message.trim() : "";
  let fcmErrorCode: string | null = null;
  let hasTokenFieldViolation = false;

  if (Array.isArray(rec.details)) {
    for (const detail of rec.details) {
      if (!detail || typeof detail !== "object") continue;
      const d = detail as Record<string, unknown>;
      if (d["@type"] === "type.googleapis.com/google.firebase.fcm.v1.FcmError") {
        if (typeof d.errorCode === "string") {
          fcmErrorCode = d.errorCode.trim().toUpperCase();
        }
      }
      if (d["@type"] === "type.googleapis.com/google.rpc.BadRequest" && Array.isArray(d.fieldViolations)) {
        for (const fv of d.fieldViolations) {
          if (fv && typeof fv === "object") {
            const field = (fv as Record<string, unknown>).field;
            if (field === "message.token" || field === "token") {
              hasTokenFieldViolation = true;
            }
          }
        }
      }
    }
  }

  return { status, message, fcmErrorCode, hasTokenFieldViolation };
}

/**
 * Pure, conservative classifier separated from any DB revocation mutation:
 * - `UNREGISTERED` -> eligible for token revocation.
 * - `INVALID_ARGUMENT` -> revokes ONLY when `payloadIndependentlyValidated === true`
 *   AND the FCM response explicitly proves the registration token itself is invalid.
 * - All other errors preserve the token.
 */
export function classifyFcmHttpError(
  httpStatus: number,
  responseBody: unknown,
  payloadIndependentlyValidated: boolean,
): FcmErrorClassification {
  const { status, message, fcmErrorCode, hasTokenFieldViolation } =
    extractFcmErrorDetails(responseBody);

  // Only an explicit FCM UNREGISTERED error code independently establishes an invalid token.
  // Bare HTTP 404 or generic NOT_FOUND MUST preserve the token.
  if (fcmErrorCode === "UNREGISTERED") {
    return {
      kind: "unregistered_token",
      failureCode: "fcm_unregistered",
      shouldRevokeToken: true,
      retryable: false,
    };
  }

  if (fcmErrorCode === "SENDER_ID_MISMATCH") {
    return {
      kind: "sender_mismatch",
      failureCode: "fcm_sender_mismatch",
      shouldRevokeToken: false,
      retryable: false,
    };
  }

  if (fcmErrorCode === "THIRD_PARTY_AUTH_ERROR" || httpStatus === 401 || httpStatus === 403) {
    return {
      kind: "auth_error",
      failureCode: "fcm_auth_error",
      shouldRevokeToken: false,
      retryable: false,
    };
  }

  if (fcmErrorCode === "QUOTA_EXCEEDED" || httpStatus === 429) {
    return {
      kind: "quota_exceeded",
      failureCode: "fcm_quota_exceeded",
      shouldRevokeToken: false,
      retryable: true,
    };
  }

  if (fcmErrorCode === "INVALID_ARGUMENT" || (httpStatus === 400 && status === "INVALID_ARGUMENT")) {
    const messageProvesInvalidToken =
      /not a valid fcm registration token|invalid registration token/i.test(message);
    if (payloadIndependentlyValidated && (hasTokenFieldViolation || messageProvesInvalidToken)) {
      return {
        kind: "invalid_token",
        failureCode: "fcm_invalid_token",
        shouldRevokeToken: true,
        retryable: false,
      };
    }
    return {
      kind: "invalid_payload",
      failureCode: "fcm_invalid_argument",
      shouldRevokeToken: false,
      retryable: false,
    };
  }

  if (
    fcmErrorCode === "UNAVAILABLE" ||
    fcmErrorCode === "INTERNAL" ||
    httpStatus === 500 ||
    httpStatus === 502 ||
    httpStatus === 503 ||
    httpStatus === 504
  ) {
    return {
      kind: "transient_unavailable",
      failureCode: "fcm_unavailable",
      shouldRevokeToken: false,
      retryable: true,
    };
  }

  if (httpStatus === 404) {
    return {
      kind: "unknown",
      failureCode: "fcm_not_found",
      shouldRevokeToken: false,
      retryable: false,
    };
  }

  return {
    kind: "unknown",
    failureCode: "fcm_send_failed",
    shouldRevokeToken: false,
    retryable: false,
  };
}

// ----------------------------------------------------------------------------
// 6. Migration 004 Delivery Claim / Finalize Adapter & Orchestrator
// ----------------------------------------------------------------------------
export type ClaimOutcome = "claimed" | "already_in_progress" | "terminal" | "exhausted";

export interface ClaimDeliveryInput {
  readonly alarmId: string;
  readonly deviceId: string;
  readonly deliveryType: DeliveryType;
  readonly dedupKey: string;
  readonly deliveryMode: DeliveryMode;
  readonly leaseSeconds: number;
  readonly maxAttempts: number;
}

export interface ClaimDeliveryResult {
  readonly claimed: boolean;
  readonly reclaimed: boolean;
  readonly outcome: ClaimOutcome;
  readonly deliveryId: string;
  readonly dedupKey: string;
  readonly deliveryMode: DeliveryMode;
  readonly status: string;
  readonly attemptCount: number;
  readonly claimToken?: string;
  readonly leaseExpiresAt?: string;
  readonly failureCode?: string | null;
}

export interface FinalizeDeliveryInput {
  readonly deliveryId: string;
  readonly claimToken: string;
  readonly status: "sent" | "mock_sent" | "failed";
  readonly fcmMessageId?: string | null;
  readonly failureCode?: string | null;
}

export interface FinalizeDeliveryResult {
  readonly finalized: boolean;
  readonly outcome: "finalized" | "already_terminal" | "stale_claim_token";
  readonly deliveryId: string;
  readonly dedupKey: string | null;
  readonly deliveryMode: DeliveryMode;
  readonly status: string;
  readonly attemptCount: number;
}

export interface AlarmDeliveryDbAdapter {
  claimDelivery(input: ClaimDeliveryInput): Promise<ClaimDeliveryResult>;
  finalizeDelivery(input: FinalizeDeliveryInput): Promise<FinalizeDeliveryResult>;
}

/**
 * Supabase service_role adapter matching Migration 004 RPC signatures exactly.
 * Uses zero DB locks across FCM network calls (claim and finalize are separate RPCs).
 */
export function createSupabaseDeliveryDbAdapter(
  serviceClient: SupabaseClient,
): AlarmDeliveryDbAdapter {
  return {
    async claimDelivery(input: ClaimDeliveryInput): Promise<ClaimDeliveryResult> {
      const { data, error } = await serviceClient.rpc("claim_alarm_delivery_tx", {
        p_alarm_id: input.alarmId,
        p_device_id: input.deviceId,
        p_delivery_type: input.deliveryType,
        p_dedup_key: input.dedupKey,
        p_delivery_mode: input.deliveryMode,
        p_lease_seconds: input.leaseSeconds,
        p_max_attempts: input.maxAttempts,
      });
      if (error || !data || typeof data !== "object") {
        throw new Error(error?.message || "DELIVERY_CLAIM_FAILED");
      }
      const r = data as Record<string, unknown>;
      return {
        claimed: Boolean(r.claimed),
        reclaimed: Boolean(r.reclaimed),
        outcome: r.outcome as ClaimOutcome,
        deliveryId: String(r.delivery_id),
        dedupKey: String(r.dedup_key),
        deliveryMode: r.delivery_mode as DeliveryMode,
        status: String(r.status),
        attemptCount: Number(r.attempt_count),
        claimToken: typeof r.claim_token === "string" ? r.claim_token : undefined,
        leaseExpiresAt: typeof r.lease_expires_at === "string" ? r.lease_expires_at : undefined,
        failureCode: typeof r.failure_code === "string" ? r.failure_code : null,
      };
    },

    async finalizeDelivery(input: FinalizeDeliveryInput): Promise<FinalizeDeliveryResult> {
      const { data, error } = await serviceClient.rpc("finalize_alarm_delivery_tx", {
        p_delivery_id: input.deliveryId,
        p_claim_token: input.claimToken,
        p_status: input.status,
        p_fcm_message_id: input.fcmMessageId ?? null,
        p_failure_code: input.failureCode ?? null,
      });
      if (error || !data || typeof data !== "object") {
        throw new Error(error?.message || "DELIVERY_FINALIZE_FAILED");
      }
      const r = data as Record<string, unknown>;
      return {
        finalized: Boolean(r.finalized),
        outcome: r.outcome as FinalizeDeliveryResult["outcome"],
        deliveryId: String(r.delivery_id),
        dedupKey: typeof r.dedup_key === "string" ? r.dedup_key : null,
        deliveryMode: r.delivery_mode as DeliveryMode,
        status: String(r.status),
        attemptCount: Number(r.attempt_count),
      };
    },
  };
}

export type AlarmHintInput =
  | {
    readonly messageType: "ALARM_SCHEDULE_REQUESTED";
    readonly alarmId: string;
    readonly deviceId: string;
    readonly targetFcmToken: string;
    readonly recipientUserId: string;
    readonly stateVersion: number;
    readonly scheduledAt: string;
    readonly requestExpiresAt: string;
    readonly ttlSeconds?: number;
  }
  | {
    readonly messageType:
      | "ALARM_CANCEL_REQUESTED"
      | "ALARM_MIGRATION_RELEASE"
      | "ALARM_STATUS_UPDATED";
    readonly alarmId: string;
    readonly deviceId: string;
    readonly targetFcmToken: string;
    readonly recipientUserId: string;
    readonly stateVersion: number;
    readonly ttlSeconds?: number;
  };

export type DispatchOutcome =
  | {
    readonly dispatched: true;
    readonly deliveryMode: DeliveryMode;
    readonly finalStatus: "sent" | "mock_sent";
    readonly deliveryId: string;
    readonly dedupKey: string;
    readonly messageId: string;
    readonly attemptCount: number;
    readonly finalized: boolean;
    readonly finalizeOutcome: FinalizeDeliveryResult["outcome"];
    readonly tokenRevocationRecommended: false;
  }
  | {
    readonly dispatched: false;
    readonly reason:
      | "config_invalid"
      | "already_in_progress"
      | "terminal"
      | "exhausted"
      | "send_failed"
      | "send_retryable_lease_retained"
      | "finalize_stale";
    readonly deliveryId?: string;
    readonly dedupKey?: string;
    readonly failureCode?: string;
    readonly tokenRevocationRecommended: boolean;
    readonly errorKind?: FcmErrorKind;
  };

export interface DispatchDependencies {
  readonly config: FcmConfigResult;
  readonly db: AlarmDeliveryDbAdapter;
  readonly tokenCache?: FcmAccessTokenCache;
  readonly fetchFn?: typeof fetch;
  readonly nowIso?: () => string;
  readonly leaseSeconds?: number;
  readonly maxAttempts?: number;
  readonly sendTimeoutMs?: number;
}

function toRawPayloadObject(
  hint: AlarmHintInput,
  deliveryId: string,
  dedupKey: string,
  sentAt: string,
): Record<string, unknown> {
  if (hint.messageType === "ALARM_SCHEDULE_REQUESTED") {
    return {
      type: hint.messageType,
      alarm_id: hint.alarmId,
      delivery_id: deliveryId,
      dedup_key: dedupKey,
      state_version: hint.stateVersion,
      recipient_user_id: hint.recipientUserId,
      scheduled_at: hint.scheduledAt,
      request_expires_at: hint.requestExpiresAt,
      sent_at: sentAt,
    };
  }
  return {
    type: hint.messageType,
    alarm_id: hint.alarmId,
    delivery_id: deliveryId,
    dedup_key: dedupKey,
    state_version: hint.stateVersion,
    recipient_user_id: hint.recipientUserId,
    sent_at: sentAt,
  };
}

/**
 * Safe at-least-once FCM hint dispatch orchestrator:
 * 1. Fails closed on missing/invalid FCM config (never falls back to mock).
 * 2. Independently validates the request & exact 4 KB UTF-8 payload BEFORE claiming.
 * 3. Claims atomically via Migration 004 `claim_alarm_delivery_tx`.
 * 4. NEVER sends if claim outcome is not `claimed`.
 * 5. Mock mode NEVER performs HTTP calls and finalizes strictly as `mock_sent`.
 * 6. Live mode sends FCM HTTP v1 with zero DB locks held and finalizes strictly as `sent`.
 * 7. Returns conservative `tokenRevocationRecommended` without mutating `devices`.
 */
export async function dispatchAlarmFcmHint(
  hint: AlarmHintInput,
  deps: DispatchDependencies,
): Promise<DispatchOutcome> {
  if (!deps.config.ok) {
    return {
      dispatched: false,
      reason: "config_invalid",
      failureCode: deps.config.failureCode,
      tokenRevocationRecommended: false,
    };
  }

  const policy = FCM_MESSAGE_POLICIES[hint.messageType];
  const dedupKey = buildDeliveryDedupKey(
    policy.deliveryType,
    hint.alarmId,
    hint.deviceId,
    hint.stateVersion,
  );
  const sentAt = (deps.nowIso ?? (() => new Date().toISOString()))();
  const leaseSeconds = deps.leaseSeconds ?? FCM_DEFAULT_LEASE_SECONDS;
  const maxAttempts = deps.maxAttempts ?? FCM_DEFAULT_MAX_ATTEMPTS;

  // Fail fast: independently validate payload & token BEFORE creating/claiming a DB row.
  buildFcmHttpV1Request(
    hint.targetFcmToken,
    toRawPayloadObject(hint, PLACEHOLDER_DELIVERY_ID, dedupKey, sentAt),
    { ttlSeconds: hint.ttlSeconds, priority: policy.priority },
  );

  // Step 1: Atomic DB claim (separate short transaction; released before any network I/O).
  const claim = await deps.db.claimDelivery({
    alarmId: hint.alarmId,
    deviceId: hint.deviceId,
    deliveryType: policy.deliveryType,
    dedupKey,
    deliveryMode: deps.config.mode,
    leaseSeconds,
    maxAttempts,
  });

  if (!claim.claimed || !claim.claimToken) {
    const nonClaimReason =
      claim.outcome === "already_in_progress"
        ? "already_in_progress"
        : claim.outcome === "exhausted"
          ? "exhausted"
          : "terminal";
    return {
      dispatched: false,
      reason: nonClaimReason,
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      failureCode: claim.failureCode ?? undefined,
      tokenRevocationRecommended: false,
    };
  }

  // Build exact final request using the stable claimed delivery_id.
  const fcmRequest = buildFcmHttpV1Request(
    hint.targetFcmToken,
    toRawPayloadObject(hint, claim.deliveryId, claim.dedupKey, sentAt),
    { ttlSeconds: hint.ttlSeconds, priority: policy.priority },
  );

  // Step 2a: Explicit mock mode — NEVER calls fetch; finalizes strictly as 'mock_sent'.
  if (deps.config.mode === "mock") {
    const mockMessageId = `mock:${claim.deliveryId}:a${claim.attemptCount}`;
    const fin = await deps.db.finalizeDelivery({
      deliveryId: claim.deliveryId,
      claimToken: claim.claimToken,
      status: "mock_sent",
      fcmMessageId: mockMessageId,
    });
    if (!fin.finalized) {
      return {
        dispatched: false,
        reason: "finalize_stale",
        deliveryId: claim.deliveryId,
        dedupKey: claim.dedupKey,
        tokenRevocationRecommended: false,
      };
    }
    return {
      dispatched: true,
      deliveryMode: "mock",
      finalStatus: "mock_sent",
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      messageId: mockMessageId,
      attemptCount: claim.attemptCount,
      finalized: fin.finalized,
      finalizeOutcome: fin.outcome,
      tokenRevocationRecommended: false,
    };
  }

  // Step 2b: Live mode — real FCM HTTP v1 send (zero DB locks held during network I/O).
  const fetchFn = deps.fetchFn ?? fetch;
  const tokenCache = deps.tokenCache ?? new FcmAccessTokenCache({ fetchFn });
  const timeoutMs = deps.sendTimeoutMs ?? 10_000;

  let accessToken: string;
  try {
    accessToken = await tokenCache.getAccessToken(deps.config.credentials);
  } catch (err) {
    const code = err instanceof FcmAuthError ? err.code : "fcm_oauth_failed";
    if (claim.attemptCount >= maxAttempts) {
      await deps.db.finalizeDelivery({
        deliveryId: claim.deliveryId,
        claimToken: claim.claimToken,
        status: "failed",
        failureCode: code,
      });
      return {
        dispatched: false,
        reason: "send_failed",
        deliveryId: claim.deliveryId,
        dedupKey: claim.dedupKey,
        failureCode: code,
        errorKind: "auth_error",
        tokenRevocationRecommended: false,
      };
    }
    return {
      dispatched: false,
      reason: "send_retryable_lease_retained",
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      failureCode: code,
      errorKind: "auth_error",
      tokenRevocationRecommended: false,
    };
  }

  const endpoint =
    `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(deps.config.credentials.projectId)}/messages:send`;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  let res: Response;
  try {
    res = await fetchFn(endpoint, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify(fcmRequest),
      signal: controller.signal,
    });
  } catch (err) {
    clearTimeout(timer);
    const isAbort = err instanceof DOMException && err.name === "AbortError";
    const failureCode = isAbort ? "fcm_timeout" : "fcm_network_error";
    if (claim.attemptCount >= maxAttempts) {
      await deps.db.finalizeDelivery({
        deliveryId: claim.deliveryId,
        claimToken: claim.claimToken,
        status: "failed",
        failureCode,
      });
      return {
        dispatched: false,
        reason: "send_failed",
        deliveryId: claim.deliveryId,
        dedupKey: claim.dedupKey,
        failureCode,
        errorKind: "network_error",
        tokenRevocationRecommended: false,
      };
    }
    // Ambiguous network outcome below maxAttempts: leave queued for lease-expiry retry.
    return {
      dispatched: false,
      reason: "send_retryable_lease_retained",
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      failureCode,
      errorKind: "network_error",
      tokenRevocationRecommended: false,
    };
  } finally {
    clearTimeout(timer);
  }

  let parsedBody: unknown = null;
  try {
    parsedBody = await res.json();
  } catch {
    parsedBody = null;
  }

  if (res.ok) {
    const msgId =
      parsedBody && typeof parsedBody === "object" && typeof (parsedBody as Record<string, unknown>).name === "string"
        ? ((parsedBody as Record<string, unknown>).name as string).trim()
        : "";
    if (!msgId || msgId.startsWith("mock:")) {
      // Ambiguous 2xx response without a valid live message ID: do NOT fabricate mock_sent or fake ID.
      return {
        dispatched: false,
        reason: "send_retryable_lease_retained",
        deliveryId: claim.deliveryId,
        dedupKey: claim.dedupKey,
        failureCode: "fcm_invalid_send_response",
        errorKind: "unknown",
        tokenRevocationRecommended: false,
      };
    }

    const fin = await deps.db.finalizeDelivery({
      deliveryId: claim.deliveryId,
      claimToken: claim.claimToken,
      status: "sent",
      fcmMessageId: msgId,
    });
    if (!fin.finalized) {
      return {
        dispatched: false,
        reason: "finalize_stale",
        deliveryId: claim.deliveryId,
        dedupKey: claim.dedupKey,
        tokenRevocationRecommended: false,
      };
    }
    return {
      dispatched: true,
      deliveryMode: "live",
      finalStatus: "sent",
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      messageId: msgId,
      attemptCount: claim.attemptCount,
      finalized: fin.finalized,
      finalizeOutcome: fin.outcome,
      tokenRevocationRecommended: false,
    };
  }

  // Non-2xx response: classify conservatively (payload was independently validated above).
  const classified = classifyFcmHttpError(res.status, parsedBody, true);
  if (classified.retryable && claim.attemptCount < maxAttempts) {
    return {
      dispatched: false,
      reason: "send_retryable_lease_retained",
      deliveryId: claim.deliveryId,
      dedupKey: claim.dedupKey,
      failureCode: classified.failureCode,
      errorKind: classified.kind,
      tokenRevocationRecommended: false,
    };
  }

  await deps.db.finalizeDelivery({
    deliveryId: claim.deliveryId,
    claimToken: claim.claimToken,
    status: "failed",
    failureCode: classified.failureCode,
  });

  return {
    dispatched: false,
    reason: "send_failed",
    deliveryId: claim.deliveryId,
    dedupKey: claim.dedupKey,
    failureCode: classified.failureCode,
    errorKind: classified.kind,
    tokenRevocationRecommended: classified.shouldRevokeToken,
  };
}

// ----------------------------------------------------------------------------
// 7. Post-Commit Trigger-Generated Cancellation Hint Discovery & Dispatch
//    Uses Migration 004 claiming exclusively (zero second claiming mechanism).
// ----------------------------------------------------------------------------
export interface CancelHintCandidateRow {
  readonly alarmId: string;
  readonly recipientUserId: string;
  readonly stateVersion: number;
  readonly deviceId: string | null;
  readonly fcmToken: string | null;
}

/**
 * Pure, testable preparation of cancellation hint dispatch inputs from raw
 * `cancel_requested` rows. Deduplicates by stable `dedup_key` and skips rows
 * lacking an active target device/token (without inventing reasons or labels).
 */
export function preparePendingCancelHintCandidates(
  rows: readonly CancelHintCandidateRow[],
): AlarmHintInput[] {
  const seen = new Set<string>();
  const hints: AlarmHintInput[] = [];

  for (const row of rows) {
    if (!row.deviceId || !row.fcmToken) continue;
    if (!isValidUuid(row.alarmId) || !isValidUuid(row.recipientUserId) || !isValidUuid(row.deviceId)) {
      continue;
    }
    if (!Number.isInteger(row.stateVersion) || row.stateVersion < 1) continue;

    const dedupKey = buildDeliveryDedupKey(
      "cancel_request",
      row.alarmId,
      row.deviceId,
      row.stateVersion,
    );
    if (seen.has(dedupKey)) continue;
    seen.add(dedupKey);

    hints.push({
      messageType: "ALARM_CANCEL_REQUESTED",
      alarmId: row.alarmId,
      deviceId: row.deviceId,
      targetFcmToken: row.fcmToken,
      recipientUserId: row.recipientUserId,
      stateVersion: row.stateVersion,
    });
  }

  return hints;
}

/**
 * Best-effort post-commit helper for later Edge Function endpoints (Subphase 2.D)
 * to discover recently trigger-cancelled alarms (`user_blocks` / `circle_members`)
 * and route every hint strictly through `dispatchAlarmFcmHint` (Migration 004).
 *
 * - Never throws (failed FCM must never reverse a committed DB revocation/block).
 * - Never holds DB locks during network I/O.
 * - Never performs device-token revocation mutations directly.
 */
export async function dispatchPendingTriggerCancelHints(
  serviceClient: SupabaseClient,
  affectedUserIds: readonly string[],
  deps: DispatchDependencies,
  lookbackMinutes = 5,
): Promise<{ readonly attempted: number; readonly dispatched: number; readonly failed: number }> {
  const validUserIds = [...new Set(affectedUserIds.filter((id) => isValidUuid(id)))];
  if (validUserIds.length === 0 || !deps.config.ok) {
    return { attempted: 0, dispatched: 0, failed: 0 };
  }

  const cutoffIso = new Date(Date.now() - Math.max(1, lookbackMinutes) * 60_000).toISOString();
  const idList = validUserIds.join(",");
  const { data: alarms, error: alarmsError } = await serviceClient
    .from("alarms")
    .select("id, recipient_user_id, scheduled_device_id, target_device_id, state_version")
    .eq("alarm_type", "remote")
    .eq("status", "cancel_requested")
    .or(`recipient_user_id.in.(${idList}),requested_by_user_id.in.(${idList})`)
    .gte("cancellation_requested_at", cutoffIso);

  if (alarmsError || !Array.isArray(alarms) || alarms.length === 0) {
    return { attempted: 0, dispatched: 0, failed: 0 };
  }

  const deviceIds = [
    ...new Set(
      alarms
        .map((a) => (a.scheduled_device_id ?? a.target_device_id) as string | null)
        .filter((id): id is string => isValidUuid(id)),
    ),
  ];
  if (deviceIds.length === 0) {
    return { attempted: 0, dispatched: 0, failed: 0 };
  }

  const { data: devices, error: devicesError } = await serviceClient
    .from("devices")
    .select("id, fcm_token")
    .in("id", deviceIds)
    .is("revoked_at", null);

  if (devicesError || !Array.isArray(devices) || devices.length === 0) {
    return { attempted: 0, dispatched: 0, failed: 0 };
  }

  const tokenByDeviceId = new Map<string, string>();
  for (const d of devices) {
    if (isValidUuid(d.id) && typeof d.fcm_token === "string" && d.fcm_token.trim().length > 0) {
      tokenByDeviceId.set(d.id.toLowerCase(), d.fcm_token.trim());
    }
  }

  const candidates = preparePendingCancelHintCandidates(
    alarms.map((a) => {
      const devId = (a.scheduled_device_id ?? a.target_device_id) as string | null;
      return {
        alarmId: String(a.id),
        recipientUserId: String(a.recipient_user_id),
        stateVersion: Number(a.state_version),
        deviceId: devId,
        fcmToken: devId ? (tokenByDeviceId.get(devId.toLowerCase()) ?? null) : null,
      };
    }),
  );

  let dispatched = 0;
  let failed = 0;
  for (const hint of candidates) {
    try {
      const res = await dispatchAlarmFcmHint(hint, deps);
      if (res.dispatched) {
        dispatched++;
      } else if (res.reason === "send_failed" || res.reason === "send_retryable_lease_retained") {
        failed++;
      }
    } catch {
      failed++;
    }
  }

  return { attempted: candidates.length, dispatched, failed };
}

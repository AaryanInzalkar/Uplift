import { toAlarmErrorResponse } from "../_shared/alarm-errors.ts";
import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import {
  assertFreshPasswordAmr,
  createServiceClient,
  requireVerifiedSession,
} from "../_shared/supabase.ts";

interface RegisterDeviceBody {
  action?: string;
  platform?: string;
  fcm_token?: string;
  target_fcm_token?: string;
  device_id?: string;
  re_enrollment_token?: string;
  device_name?: string;
  app_version?: string;
  os_version?: string;
  is_primary_alarm_device?: boolean;
  notifications_enabled?: boolean;
  exact_alarm_available?: boolean;
  [key: string]: unknown;
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_BODY_BYTES = 16_384;
const FRESH_AUTH_MAX_AGE_SECONDS = 300;
const RE_ENROLL_AUTH_TTL_SECONDS = 300;
const textEncoder = new TextEncoder();

// F9: Strict action-specific key allowlists for ALL 6 actions.
const REQUEST_RE_ENROLL_AUTH_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "device_id",
  "target_fcm_token",
]);

const RE_ENROLL_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "device_id",
  "re_enrollment_token",
  "platform",
  "fcm_token",
  "device_name",
  "app_version",
  "os_version",
  "is_primary_alarm_device",
  "notifications_enabled",
  "exact_alarm_available",
]);

const ROTATE_TOKEN_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "device_id",
  "fcm_token",
  "device_name",
  "app_version",
  "os_version",
  "notifications_enabled",
  "exact_alarm_available",
]);

const LOGOUT_REVOKE_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "device_id",
  "fcm_token",
]);

const REVOKE_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "device_id",
  "fcm_token",
]);

const REGISTER_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "platform",
  "fcm_token",
  "device_name",
  "app_version",
  "os_version",
  "is_primary_alarm_device",
  "notifications_enabled",
  "exact_alarm_available",
]);

function hasDisallowedKeys(body: Record<string, unknown>, allowed: ReadonlySet<string>): boolean {
  return Object.keys(body).some((key) => !allowed.has(key));
}

async function sha256Hex(value: string): Promise<string> {
  const bytes = textEncoder.encode(value);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}

function generateOpaqueTokenHex(): string {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

async function parseJsonBody(req: Request): Promise<
  | { ok: true; body: RegisterDeviceBody }
  | { ok: false; response: Response }
> {
  const contentType = req.headers.get("Content-Type")?.toLowerCase() ?? "";
  if (!contentType.includes("application/json")) {
    return {
      ok: false,
      response: errorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json."),
    };
  }
  const rawBody = await req.text();
  if (textEncoder.encode(rawBody).byteLength > MAX_BODY_BYTES) {
    return {
      ok: false,
      response: errorResponse(413, "PAYLOAD_TOO_LARGE", "Request body exceeds size limit."),
    };
  }
  try {
    const parsed: unknown = JSON.parse(rawBody);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {
        ok: false,
        response: errorResponse(400, "INVALID_JSON", "Request body must be a JSON object."),
      };
    }
    return { ok: true, body: parsed as RegisterDeviceBody };
  } catch {
    return {
      ok: false,
      response: errorResponse(400, "INVALID_JSON", "Request body must be valid JSON."),
    };
  }
}

Deno.serve(async (req: Request) => {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
    // F9: Authenticate strictly BEFORE reading or parsing the request body.
    const auth = await requireVerifiedSession(req);
    if (!auth.user) return auth.errorResponse;
    const callerSessionId = auth.sessionId;

    const parsed = await parseJsonBody(req);
    if (!parsed.ok) return parsed.response;
    const body = parsed.body;

    if (body.action !== undefined && typeof body.action !== "string") {
      return errorResponse(400, "INVALID_REQUEST", "action must be a string.");
    }
    const action = (body.action === undefined ? "register" : body.action).trim().toLowerCase();
    if (!action) {
      return errorResponse(400, "INVALID_REQUEST", "Unsupported action.");
    }

    const serviceClient = createServiceClient();

    // ------------------------------------------------------------------
    // 1. Server-authorized re-enrollment grant (Path A fresh auth)
    // ------------------------------------------------------------------
    if (action === "request_re_enrollment_auth") {
      const freshCheck = assertFreshPasswordAmr(auth.amr, FRESH_AUTH_MAX_AGE_SECONDS);
      if (!freshCheck.ok) return freshCheck.errorResponse;

      if (hasDisallowedKeys(body, REQUEST_RE_ENROLL_AUTH_ALLOWED_KEYS)) {
        return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in request_re_enrollment_auth request.");
      }

      const rateLimited = await enforceRateLimit(
        serviceClient,
        `register_device_reenroll_auth:${auth.user.id}`,
        60,
        10,
      );
      if (rateLimited) return rateLimited;

      const deviceId = typeof body.device_id === "string" ? body.device_id.trim().toLowerCase() : "";
      if (!UUID_REGEX.test(deviceId)) {
        return errorResponse(400, "VALIDATION_ERROR", "device_id must be a valid UUID.");
      }
      const targetToken = typeof body.target_fcm_token === "string" ? body.target_fcm_token.trim() : "";
      if (!targetToken || targetToken.length > 512) {
        return errorResponse(400, "VALIDATION_ERROR", "target_fcm_token is required (max 512 chars).");
      }

      const rawGrantToken = generateOpaqueTokenHex();
      const [authTokenHash, targetFcmTokenHash] = await Promise.all([
        sha256Hex(rawGrantToken),
        sha256Hex(targetToken),
      ]);

      const { data, error } = await serviceClient.rpc("issue_device_re_enrollment_auth_tx", {
        p_user_id: auth.user.id,
        p_device_id: deviceId,
        p_target_fcm_token_hash: targetFcmTokenHash,
        p_auth_token_hash: authTokenHash,
        p_session_id: callerSessionId,
        p_max_auth_age_seconds: FRESH_AUTH_MAX_AGE_SECONDS,
        p_ttl_seconds: RE_ENROLL_AUTH_TTL_SECONDS,
      });

      if (error || !data) {
        console.error("issue_re_enrollment_auth_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      return jsonResponse({
        device_id: data.device_id,
        re_enrollment_token: rawGrantToken,
        expires_at: data.expires_at,
      });
    }

    const rateLimited = await enforceRateLimit(
      serviceClient,
      `register_device:${auth.user.id}`,
      60,
      30,
    );
    if (rateLimited) return rateLimited;

    // ------------------------------------------------------------------
    // 2. Single-use authorized re-enrollment of a revoked device
    // ------------------------------------------------------------------
    if (action === "re_enroll") {
      if (hasDisallowedKeys(body, RE_ENROLL_ALLOWED_KEYS)) {
        return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in re_enroll request.");
      }

      const deviceId = typeof body.device_id === "string" ? body.device_id.trim().toLowerCase() : "";
      if (!UUID_REGEX.test(deviceId)) {
        return errorResponse(400, "VALIDATION_ERROR", "device_id must be a valid UUID.");
      }
      const grantToken = typeof body.re_enrollment_token === "string" ? body.re_enrollment_token.trim() : "";
      if (!/^[0-9a-f]{64}$/i.test(grantToken)) {
        return errorResponse(403, "RE_ENROLLMENT_AUTH_INVALID", "This device re-enrollment authorization is invalid or expired.");
      }
      const platform = typeof body.platform === "string" ? body.platform.trim().toLowerCase() : "";
      if (platform !== "android" && platform !== "ios") {
        return errorResponse(400, "VALIDATION_ERROR", "platform must be 'android' or 'ios'.");
      }
      const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : "";
      if (!fcmToken || fcmToken.length > 512) {
        return errorResponse(400, "VALIDATION_ERROR", "fcm_token is required (max 512 chars).");
      }

      const authTokenHash = await sha256Hex(grantToken.toLowerCase());
      const { data, error } = await serviceClient.rpc("re_enroll_revoked_device_v2_tx", {
        p_user_id: auth.user.id,
        p_caller_session_id: callerSessionId,
        p_device_id: deviceId,
        p_auth_token_hash: authTokenHash,
        p_platform: platform,
        p_new_fcm_token: fcmToken,
        p_device_name: typeof body.device_name === "string" ? body.device_name : null,
        p_app_version: typeof body.app_version === "string" ? body.app_version : null,
        p_os_version: typeof body.os_version === "string" ? body.os_version : null,
        p_is_primary_alarm_device:
          typeof body.is_primary_alarm_device === "boolean" ? body.is_primary_alarm_device : null,
        p_notifications_enabled:
          typeof body.notifications_enabled === "boolean" ? body.notifications_enabled : true,
        p_exact_alarm_available:
          typeof body.exact_alarm_available === "boolean" ? body.exact_alarm_available : false,
      });

      if (error || !data) {
        console.error("re_enroll_device_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const device = Array.isArray(data) ? data[0] : data;
      return jsonResponse({
        device_id: device.id,
        is_primary_alarm_device: device.is_primary_alarm_device,
        updated_at: device.updated_at,
      });
    }

    // ------------------------------------------------------------------
    // 3. In-place FCM token rotation (preserves id, primary status & FKs)
    // ------------------------------------------------------------------
    if (action === "rotate_token") {
      if (hasDisallowedKeys(body, ROTATE_TOKEN_ALLOWED_KEYS)) {
        return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in rotate_token request.");
      }

      const deviceId = typeof body.device_id === "string" ? body.device_id.trim().toLowerCase() : "";
      if (!UUID_REGEX.test(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }
      const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : "";
      if (!fcmToken || fcmToken.length > 512) {
        return errorResponse(400, "INVALID_REQUEST", "fcm_token is required (max 512 chars).");
      }

      if (body.device_name !== undefined && body.device_name !== null && typeof body.device_name !== "string") {
        return errorResponse(400, "INVALID_REQUEST", "device_name must be a string.");
      }
      if (body.app_version !== undefined && body.app_version !== null && typeof body.app_version !== "string") {
        return errorResponse(400, "INVALID_REQUEST", "app_version must be a string.");
      }
      if (body.os_version !== undefined && body.os_version !== null && typeof body.os_version !== "string") {
        return errorResponse(400, "INVALID_REQUEST", "os_version must be a string.");
      }
      if (
        body.notifications_enabled !== undefined &&
        body.notifications_enabled !== null &&
        typeof body.notifications_enabled !== "boolean"
      ) {
        return errorResponse(400, "INVALID_REQUEST", "notifications_enabled must be a boolean.");
      }
      if (
        body.exact_alarm_available !== undefined &&
        body.exact_alarm_available !== null &&
        typeof body.exact_alarm_available !== "boolean"
      ) {
        return errorResponse(400, "INVALID_REQUEST", "exact_alarm_available must be a boolean.");
      }

      const { data, error } = await serviceClient.rpc("rotate_device_fcm_token_tx", {
        p_user_id: auth.user.id,
        p_session_id: callerSessionId,
        p_device_id: deviceId,
        p_new_fcm_token: fcmToken,
        p_device_name: typeof body.device_name === "string" ? body.device_name : null,
        p_app_version: typeof body.app_version === "string" ? body.app_version : null,
        p_os_version: typeof body.os_version === "string" ? body.os_version : null,
        p_notifications_enabled:
          typeof body.notifications_enabled === "boolean" ? body.notifications_enabled : null,
        p_exact_alarm_available:
          typeof body.exact_alarm_available === "boolean" ? body.exact_alarm_available : null,
      });

      if (error || !data) {
        console.error("rotate_device_token_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const device = Array.isArray(data) ? data[0] : data;
      return jsonResponse({
        device_id: device.id,
        is_primary_alarm_device: device.is_primary_alarm_device,
        updated_at: device.updated_at,
      });
    }

    // ------------------------------------------------------------------
    // 4. Voluntary logout revocation (frees token slot + records history)
    // ------------------------------------------------------------------
    if (action === "logout_revoke") {
      if (hasDisallowedKeys(body, LOGOUT_REVOKE_ALLOWED_KEYS)) {
        return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in logout_revoke request.");
      }

      const deviceId = typeof body.device_id === "string" ? body.device_id.trim().toLowerCase() : null;
      const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : null;

      if (!deviceId && !fcmToken) {
        return errorResponse(400, "INVALID_REQUEST", "device_id or fcm_token is required.");
      }
      if (deviceId && !UUID_REGEX.test(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }
      if (fcmToken && fcmToken.length > 512) {
        return errorResponse(400, "INVALID_REQUEST", "Invalid token length.");
      }

      const { data: revokedCount, error } = await serviceClient.rpc("logout_revoke_device_tx", {
        p_user_id: auth.user.id,
        p_session_id: callerSessionId,
        p_device_id: deviceId,
        p_fcm_token: fcmToken,
      });

      if (error) {
        console.error("logout_revoke_device_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      return jsonResponse({ revoked: true, revoked_count: revokedCount ?? 0 });
    }

    // ------------------------------------------------------------------
    // 5. Security revoke device (session-checked + immutable history)
    // ------------------------------------------------------------------
    if (action === "revoke") {
      if (hasDisallowedKeys(body, REVOKE_ALLOWED_KEYS)) {
        return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in revoke request.");
      }

      const deviceId = typeof body.device_id === "string" ? body.device_id.trim().toLowerCase() : null;
      const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : null;

      if (!deviceId && !fcmToken) {
        return errorResponse(400, "VALIDATION_ERROR", "device_id or fcm_token is required.");
      }
      if (deviceId && !UUID_REGEX.test(deviceId)) {
        return errorResponse(400, "VALIDATION_ERROR", "device_id must be a valid UUID.");
      }
      if (fcmToken && fcmToken.length > 512) {
        return errorResponse(400, "VALIDATION_ERROR", "Invalid token length.");
      }

      const { data: revokedCount, error } = await serviceClient.rpc(
        "revoke_device_registration_v2_tx",
        {
          p_user_id: auth.user.id,
          p_caller_session_id: callerSessionId,
          p_device_id: deviceId,
          p_fcm_token: fcmToken,
        },
      );

      if (error) {
        console.error("revoke_device_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      return jsonResponse({ revoked: true, revoked_count: revokedCount ?? 0 });
    }

    // ------------------------------------------------------------------
    // 6. Session-bound device registration (fails closed on revoked/stale;
    //    F1: SQL never lets register demote an existing active primary)
    // ------------------------------------------------------------------
    if (action !== "register") {
      return errorResponse(400, "VALIDATION_ERROR", "Unsupported action.");
    }

    if (hasDisallowedKeys(body, REGISTER_ALLOWED_KEYS)) {
      return errorResponse(400, "INVALID_REQUEST", "Unsupported fields in register request.");
    }

    const platform = typeof body.platform === "string" ? body.platform.trim().toLowerCase() : "";
    if (platform !== "android" && platform !== "ios") {
      return errorResponse(400, "VALIDATION_ERROR", "platform must be 'android' or 'ios'.");
    }

    const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : "";
    if (!fcmToken || fcmToken.length > 512) {
      return errorResponse(400, "VALIDATION_ERROR", "fcm_token is required (max 512 chars).");
    }

    const { data, error } = await serviceClient.rpc("register_device_v2_tx", {
      p_user_id: auth.user.id,
      p_session_id: callerSessionId,
      p_platform: platform,
      p_fcm_token: fcmToken,
      p_device_name: typeof body.device_name === "string" ? body.device_name : null,
      p_app_version: typeof body.app_version === "string" ? body.app_version : null,
      p_os_version: typeof body.os_version === "string" ? body.os_version : null,
      p_is_primary_alarm_device:
        typeof body.is_primary_alarm_device === "boolean" ? body.is_primary_alarm_device : null,
      p_notifications_enabled:
        typeof body.notifications_enabled === "boolean" ? body.notifications_enabled : true,
      p_exact_alarm_available:
        typeof body.exact_alarm_available === "boolean" ? body.exact_alarm_available : false,
      p_max_auth_age_seconds: FRESH_AUTH_MAX_AGE_SECONDS,
    });

    if (error || !data) {
      console.error("upsert_device_error", { code: error?.code });
      return toAlarmErrorResponse(error);
    }

    const device = Array.isArray(data) ? data[0] : data;
    return jsonResponse({
      device_id: device.id,
      is_primary_alarm_device: device.is_primary_alarm_device,
      updated_at: device.updated_at,
    });
  } catch (err) {
    console.error("register_device_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
});

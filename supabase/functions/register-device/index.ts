import { toAlarmErrorResponse } from "../_shared/alarm-errors.ts";
import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import {
  createServiceClient,
  requireAuthenticatedUser,
  requireFreshAuthenticatedSession,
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
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_BODY_BYTES = 16_384;
const FRESH_AUTH_MAX_AGE_SECONDS = 300;
const RE_ENROLL_AUTH_TTL_SECONDS = 300;

async function sha256Hex(value: string): Promise<string> {
  const bytes = new TextEncoder().encode(value);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}

function generateOpaqueTokenHex(): string {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

Deno.serve(async (req: Request) => {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
    const rawBody = await req.text();
    if (new TextEncoder().encode(rawBody).length > MAX_BODY_BYTES) {
      return errorResponse(413, "PAYLOAD_TOO_LARGE", "Request body exceeds size limit.");
    }

    let body: RegisterDeviceBody;
    try {
      const parsed = JSON.parse(rawBody);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return errorResponse(400, "INVALID_JSON", "Request body must be a JSON object.");
      }
      body = parsed as RegisterDeviceBody;
    } catch {
      return errorResponse(400, "INVALID_JSON", "Request body must be valid JSON.");
    }

    const action = (typeof body.action === "string" ? body.action : "register").trim().toLowerCase();

    // ------------------------------------------------------------------
    // 1. Server-authorized re-enrollment grant (Path A fresh auth)
    // ------------------------------------------------------------------
    if (action === "request_re_enrollment_auth") {
      const freshAuth = await requireFreshAuthenticatedSession(req, FRESH_AUTH_MAX_AGE_SECONDS);
      if (!freshAuth.user) return freshAuth.errorResponse;

      const serviceClient = createServiceClient();
      const rateLimited = await enforceRateLimit(
        serviceClient,
        `register_device_reenroll_auth:${freshAuth.user.id}`,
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
        p_user_id: freshAuth.user.id,
        p_device_id: deviceId,
        p_target_fcm_token_hash: targetFcmTokenHash,
        p_auth_token_hash: authTokenHash,
        p_session_id: freshAuth.sessionId,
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

    const auth = await requireAuthenticatedUser(req);
    if (!auth.user) return auth.errorResponse;

    const serviceClient = createServiceClient();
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
      const { data, error } = await serviceClient.rpc("re_enroll_revoked_device_tx", {
        p_user_id: auth.user.id,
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
    // 3. Revoke device
    // ------------------------------------------------------------------
    if (action === "revoke") {
      const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : null;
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
        "revoke_device_registration",
        {
          p_user_id: auth.user.id,
          p_device_id: deviceId,
          p_fcm_token: fcmToken,
        },
      );

      if (error) {
        console.error("revoke_device_error", { code: error.code });
        return internalError();
      }

      return jsonResponse({ revoked: true, revoked_count: revokedCount ?? 0 });
    }

    // ------------------------------------------------------------------
    // 4. Ordinary device registration (fails closed on same-user revoked)
    // ------------------------------------------------------------------
    if (action !== "register") {
      return errorResponse(400, "VALIDATION_ERROR", "Unsupported action.");
    }

    const platform = typeof body.platform === "string" ? body.platform.trim().toLowerCase() : "";
    if (platform !== "android" && platform !== "ios") {
      return errorResponse(400, "VALIDATION_ERROR", "platform must be 'android' or 'ios'.");
    }

    const fcmToken = typeof body.fcm_token === "string" ? body.fcm_token.trim() : "";
    if (!fcmToken || fcmToken.length > 512) {
      return errorResponse(400, "VALIDATION_ERROR", "fcm_token is required (max 512 chars).");
    }

    const { data, error } = await serviceClient.rpc("upsert_device_registration", {
      p_user_id: auth.user.id,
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

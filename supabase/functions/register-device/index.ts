import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

interface RegisterDeviceBody {
  action?: string;
  platform?: string;
  fcm_token?: string;
  device_id?: string;
  device_name?: string;
  app_version?: string;
  os_version?: string;
  is_primary_alarm_device?: boolean;
  notifications_enabled?: boolean;
  exact_alarm_available?: boolean;
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

Deno.serve(async (req: Request) => {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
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

    let body: RegisterDeviceBody;
    try {
      body = (await req.json()) as RegisterDeviceBody;
    } catch {
      return errorResponse(400, "INVALID_JSON", "Request body must be valid JSON.");
    }

    const action = (body.action ?? "register").trim().toLowerCase();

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
      return internalError();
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

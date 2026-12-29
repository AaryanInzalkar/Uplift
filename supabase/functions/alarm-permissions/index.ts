import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { sanitizePublicObject, toAlarmErrorResponse } from "../_shared/alarm-errors.ts";
import {
  createSupabaseDeliveryDbAdapter,
  dispatchAlarmFcmHint,
  resolveFcmConfig,
} from "../_shared/fcm.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { isValidUuid } from "../_shared/storage-url.ts";
import {
  assertSessionNotRevoked,
  createServiceClient,
  requireVerifiedSession,
} from "../_shared/supabase.ts";

const MAX_BODY_BYTES = 16_384;
const textEncoder = new TextEncoder();

interface SafePermission {
  id: string;
  sender_user_id: string;
  enabled: boolean;
  allow_recurring: boolean;
  daily_limit_override: number | null;
  minimum_interval_override: number | null;
  max_days_ahead_override: number | null;
  revoked_at: string | null;
  updated_at: string;
}

function projectPermission(row: Record<string, unknown>): SafePermission {
  return {
    id: String(row.id),
    sender_user_id: String(row.sender_user_id),
    enabled: Boolean(row.enabled),
    allow_recurring: false,
    daily_limit_override:
      row.daily_limit_override === null || row.daily_limit_override === undefined
        ? null
        : Number(row.daily_limit_override),
    minimum_interval_override:
      row.minimum_interval_override === null || row.minimum_interval_override === undefined
        ? null
        : Number(row.minimum_interval_override),
    max_days_ahead_override:
      row.max_days_ahead_override === null || row.max_days_ahead_override === undefined
        ? null
        : Number(row.max_days_ahead_override),
    revoked_at: typeof row.revoked_at === "string" ? row.revoked_at : null,
    updated_at: String(row.updated_at),
  };
}

function isNullableIntInRange(value: unknown, min: number, max: number): value is number | null {
  if (value === undefined || value === null) return true;
  return typeof value === "number" && Number.isInteger(value) && value >= min && value <= max;
}

async function parseJsonBody(req: Request): Promise<
  | { ok: true; body: Record<string, unknown> }
  | { ok: false; response: Response }
> {
  const contentType = req.headers.get("Content-Type")?.toLowerCase() ?? "";
  if (!contentType.includes("application/json")) {
    return {
      ok: false,
      response: errorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json."),
    };
  }
  const raw = await req.text();
  if (textEncoder.encode(raw).byteLength > MAX_BODY_BYTES) {
    return {
      ok: false,
      response: errorResponse(413, "PAYLOAD_TOO_LARGE", "Request body exceeds maximum allowed size."),
    };
  }
  try {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {
        ok: false,
        response: errorResponse(400, "INVALID_JSON", "Request body must be a JSON object."),
      };
    }
    return { ok: true, body: parsed as Record<string, unknown> };
  } catch {
    return {
      ok: false,
      response: errorResponse(400, "INVALID_JSON", "Request body must be valid JSON."),
    };
  }
}

async function dispatchCancelTargetsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  recipientUserId: string,
  cancelTargets: Array<Record<string, unknown>>,
): Promise<void> {
  const fcmConfig = resolveFcmConfig();
  if (!fcmConfig.ok || cancelTargets.length === 0) return;

  try {
    const alarmIds = cancelTargets
      .map((t) => t.alarm_id)
      .filter((id): id is string => isValidUuid(id));
    if (alarmIds.length === 0) return;

    const { data: alarmRows } = await serviceClient
      .from("alarms")
      .select("id, state_version")
      .in("id", alarmIds);

    const versionByAlarm = new Map<string, number>();
    for (const row of alarmRows ?? []) {
      versionByAlarm.set(String(row.id), Number(row.state_version));
    }

    const dbAdapter = createSupabaseDeliveryDbAdapter(serviceClient);
    for (const t of cancelTargets) {
      const alarmId = t.alarm_id;
      const targetDeviceId = t.device_id;
      const fcmToken = t.fcm_token;
      const stateVersion = typeof alarmId === "string" ? versionByAlarm.get(alarmId) : undefined;
      if (!isValidUuid(alarmId) || !isValidUuid(targetDeviceId) || typeof fcmToken !== "string" || !stateVersion) {
        continue;
      }
      await dispatchAlarmFcmHint(
        {
          messageType: "ALARM_CANCEL_REQUESTED",
          alarmId,
          deviceId: targetDeviceId,
          targetFcmToken: fcmToken,
          recipientUserId,
          stateVersion,
        },
        { config: fcmConfig, db: dbAdapter },
      );
    }
  } catch (dispatchErr) {
    console.error("alarm_permissions_cancel_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
  }
}

Deno.serve(async (req: Request) => {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
    const auth = await requireVerifiedSession(req);
    if (!auth.user) return auth.errorResponse;
    const actorUserId = auth.user.id;
    const callerSessionId = auth.sessionId;

    const parsed = await parseJsonBody(req);
    if (!parsed.ok) return parsed.response;
    const body = parsed.body;

    const action = typeof body.action === "string" ? body.action.trim().toLowerCase() : "";
    if (!action) {
      return errorResponse(400, "INVALID_ACTION", "An action field is required.");
    }

    const serviceClient = createServiceClient();
    const rateKey =
      action === "list_trusted_contacts"
        ? `alarm_perms_read:${actorUserId}`
        : action === "check_eligibility"
          ? `alarm_perms_elig:${actorUserId}`
          : `alarm_perms_mutate:${actorUserId}`;
    const rateMax = action === "grant_or_update" || action === "revoke" ? 30 : 60;
    const rateLimited = await enforceRateLimit(serviceClient, rateKey, 60, rateMax);
    if (rateLimited) return rateLimited;

    // F3 / D1: Reject permanently revoked sessions across all alarm-permissions actions.
    const revokedErr = await assertSessionNotRevoked(serviceClient, actorUserId, callerSessionId);
    if (revokedErr) return revokedErr;

    // ------------------------------------------------------------------
    // 1. LIST TRUSTED CONTACTS (recipient's own alarm_permissions + safe profile identity)
    // ------------------------------------------------------------------
    if (action === "list_trusted_contacts") {
      const { data: perms, error: permError } = await serviceClient
        .from("alarm_permissions")
        .select("id, sender_user_id, enabled, allow_recurring, daily_limit_override, minimum_interval_override, max_days_ahead_override, revoked_at, updated_at")
        .eq("recipient_user_id", actorUserId)
        .order("enabled", { ascending: false })
        .order("updated_at", { ascending: false });

      if (permError) {
        console.error("alarm_permissions_list_error", { code: permError.code });
        return internalError();
      }

      const senderIds = [...new Set((perms ?? []).map((p) => String(p.sender_user_id)).filter(isValidUuid))];
      const profileById = new Map<string, { username: string; display_name: string; avatar_path: string | null }>();
      if (senderIds.length > 0) {
        const { data: profiles, error: profError } = await serviceClient
          .from("profiles")
          .select("id, username, display_name, avatar_path")
          .in("id", senderIds);
        if (profError) {
          console.error("alarm_permissions_profiles_error", { code: profError.code });
          return internalError();
        }
        for (const prof of profiles ?? []) {
          profileById.set(String(prof.id), {
            username: String(prof.username),
            display_name: String(prof.display_name),
            avatar_path: typeof prof.avatar_path === "string" ? prof.avatar_path : null,
          });
        }
      }

      const contacts = (perms ?? []).map((row) => {
        const safePerm = projectPermission(row as Record<string, unknown>);
        const prof = profileById.get(safePerm.sender_user_id);
        return {
          ...safePerm,
          sender: prof
            ? {
              user_id: safePerm.sender_user_id,
              username: prof.username,
              display_name: prof.display_name,
              avatar_path: prof.avatar_path,
            }
            : null,
        };
      });

      return jsonResponse(sanitizePublicObject({ contacts }));
    }

    // ------------------------------------------------------------------
    // 2. GRANT OR UPDATE PERMISSION
    // ------------------------------------------------------------------
    if (action === "grant_or_update") {
      if (body.allow_recurring === true) {
        return errorResponse(400, "RECURRING_NOT_SUPPORTED", "Recurring remote alarms are not supported yet.");
      }

      const senderUserId = body.sender_user_id;
      if (!isValidUuid(senderUserId) || senderUserId.toLowerCase() === actorUserId.toLowerCase()) {
        return errorResponse(400, "INVALID_PERMISSION_TARGET", "Choose another valid user.");
      }
      if (typeof body.enabled !== "boolean") {
        return errorResponse(400, "INVALID_REQUEST", "enabled must be a boolean.");
      }
      if (!isNullableIntInRange(body.daily_limit_override, 0, 20)) {
        return errorResponse(400, "INVALID_LIMIT", "daily_limit_override must be null or 0..20.");
      }
      if (!isNullableIntInRange(body.minimum_interval_override, 0, 1440)) {
        return errorResponse(400, "INVALID_INTERVAL", "minimum_interval_override must be null or 0..1440.");
      }
      if (!isNullableIntInRange(body.max_days_ahead_override, 0, 30)) {
        return errorResponse(400, "INVALID_HORIZON", "max_days_ahead_override must be null or 0..30.");
      }

      const { data, error } = await serviceClient.rpc("upsert_alarm_permission_tx", {
        p_recipient_id: actorUserId,
        p_sender_id: senderUserId,
        p_enabled: body.enabled,
        p_daily_limit_override: body.daily_limit_override ?? null,
        p_minimum_interval_override: body.minimum_interval_override ?? null,
        p_max_days_ahead_override: body.max_days_ahead_override ?? null,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_permissions_upsert_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const cancelTargets = Array.isArray(res.cancel_targets)
        ? (res.cancel_targets as Array<Record<string, unknown>>)
        : [];
      const permRow = (res.permission ?? {}) as Record<string, unknown>;

      // Post-commit best-effort FCM cancel hints when permission disabled.
      await dispatchCancelTargetsBestEffort(serviceClient, actorUserId, cancelTargets);

      return jsonResponse(
        sanitizePublicObject({
          permission: projectPermission(permRow),
          affected_alarms_count: cancelTargets.length,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 3. REVOKE PERMISSION (atomic cancel_requested + post-commit FCM hints)
    // ------------------------------------------------------------------
    if (action === "revoke") {
      const senderUserId = body.sender_user_id;
      if (!isValidUuid(senderUserId) || senderUserId.toLowerCase() === actorUserId.toLowerCase()) {
        return errorResponse(400, "INVALID_PERMISSION_TARGET", "Choose another valid user.");
      }

      const { data, error } = await serviceClient.rpc("revoke_alarm_permission_tx", {
        p_recipient_id: actorUserId,
        p_sender_id: senderUserId,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_permissions_revoke_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const cancelTargets = Array.isArray(res.cancel_targets)
        ? (res.cancel_targets as Array<Record<string, unknown>>)
        : [];

      await dispatchCancelTargetsBestEffort(serviceClient, actorUserId, cancelTargets);

      return jsonResponse(
        sanitizePublicObject({
          revoked: Boolean(res.revoked),
          affected_alarms_count: cancelTargets.length,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 4. CHECK ELIGIBILITY (strict non-enumerating sender check)
    // ------------------------------------------------------------------
    if (action === "check_eligibility") {
      const recipientUserId = body.recipient_user_id;
      if (!isValidUuid(recipientUserId)) {
        return errorResponse(400, "INVALID_REQUEST", "recipient_user_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("check_remote_alarm_eligibility_tx", {
        p_sender_id: actorUserId,
        p_recipient_id: recipientUserId,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_permissions_eligibility_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      return jsonResponse({
        can_request: Boolean(res.can_request),
        allow_recurring: false,
        max_days_ahead:
          res.max_days_ahead === null || res.max_days_ahead === undefined
            ? null
            : Number(res.max_days_ahead),
      });
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported alarm-permissions action.");
  } catch (err) {
    console.error("alarm_permissions_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
});

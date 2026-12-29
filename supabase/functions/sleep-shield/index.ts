import { writeAuditEvent } from "../_shared/audit.ts";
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
const MAX_QUIET_WINDOWS = 5;
const TIME_REGEX = /^([01]\d|2[0-3]):[0-5]\d(:[0-5]\d)?$/;
const textEncoder = new TextEncoder();

const READ_ACTIONS = new Set(["get", "list_devices"]);

interface SafeSettings {
  remote_alarms_enabled: boolean;
  daily_limit: number;
  minimum_interval_minutes: number;
  max_days_ahead: number;
  allow_recurring: boolean;
  follow_up_enabled: boolean;
  follow_up_delay_minutes: number | null;
  confirmation_method: string;
  updated_at: string;
}

interface SafeQuietWindow {
  id: string;
  label: string | null;
  start_time: string;
  end_time: string;
  days_of_week: number[];
  enabled: boolean;
  created_at: string;
  updated_at: string;
}

interface SafeDevice {
  id: string;
  platform: string;
  device_name: string | null;
  app_version: string | null;
  os_version: string | null;
  is_primary_alarm_device: boolean;
  notifications_enabled: boolean;
  exact_alarm_available: boolean;
  last_seen_at: string | null;
  revoked_at: string | null;
  updated_at: string;
}

function projectSettings(row: Record<string, unknown>): SafeSettings {
  return {
    remote_alarms_enabled: Boolean(row.remote_alarms_enabled),
    daily_limit: Number(row.daily_limit),
    minimum_interval_minutes: Number(row.minimum_interval_minutes),
    max_days_ahead: Number(row.max_days_ahead),
    allow_recurring: false,
    follow_up_enabled: Boolean(row.follow_up_enabled),
    follow_up_delay_minutes:
      row.follow_up_delay_minutes === null || row.follow_up_delay_minutes === undefined
        ? null
        : Number(row.follow_up_delay_minutes),
    confirmation_method: String(row.confirmation_method),
    updated_at: String(row.updated_at),
  };
}

function projectQuietWindow(row: Record<string, unknown>): SafeQuietWindow {
  return {
    id: String(row.id),
    label: typeof row.label === "string" ? row.label : null,
    start_time: String(row.start_time),
    end_time: String(row.end_time),
    days_of_week: Array.isArray(row.days_of_week) ? row.days_of_week.map(Number) : [],
    enabled: Boolean(row.enabled),
    created_at: String(row.created_at),
    updated_at: String(row.updated_at),
  };
}

function projectDevice(row: Record<string, unknown>): SafeDevice {
  return {
    id: String(row.id),
    platform: String(row.platform),
    device_name: typeof row.device_name === "string" ? row.device_name : null,
    app_version: typeof row.app_version === "string" ? row.app_version : null,
    os_version: typeof row.os_version === "string" ? row.os_version : null,
    is_primary_alarm_device: Boolean(row.is_primary_alarm_device),
    notifications_enabled: Boolean(row.notifications_enabled),
    exact_alarm_available: Boolean(row.exact_alarm_available),
    last_seen_at: typeof row.last_seen_at === "string" ? row.last_seen_at : null,
    revoked_at: typeof row.revoked_at === "string" ? row.revoked_at : null,
    updated_at: String(row.updated_at),
  };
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

function isIntInRange(value: unknown, min: number, max: number): value is number {
  return typeof value === "number" && Number.isInteger(value) && value >= min && value <= max;
}

function normalizeTime(value: string): string {
  const trimmed = value.trim();
  return trimmed.length === 5 ? `${trimmed}:00` : trimmed;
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
    const isRead = READ_ACTIONS.has(action);
    const rateLimited = await enforceRateLimit(
      serviceClient,
      isRead ? `sleep_shield_read:${actorUserId}` : `sleep_shield_mutate:${actorUserId}`,
      60,
      isRead ? 60 : 30,
    );
    if (rateLimited) return rateLimited;

    // F3: Reject permanently revoked sessions across all non-management actions.
    // (`set_primary_device` and `revoke_device` enforce `assert_device_management_session_tx`
    // atomically inside SQL, preserving `FRESH_AUTH_REQUIRED` vs `DEVICE_REVOKED_OR_INVALID`.)
    if (action !== "set_primary_device" && action !== "revoke_device") {
      const revokedErr = await assertSessionNotRevoked(serviceClient, actorUserId, callerSessionId);
      if (revokedErr) return revokedErr;
    }

    // ------------------------------------------------------------------
    // 1. GET (self Sleep Shield settings, quiet windows, active devices)
    // ------------------------------------------------------------------
    if (action === "get") {
      const [settingsRes, windowsRes, devicesRes] = await Promise.all([
        serviceClient
          .from("remote_alarm_settings")
          .select("remote_alarms_enabled, daily_limit, minimum_interval_minutes, max_days_ahead, allow_recurring, follow_up_enabled, follow_up_delay_minutes, confirmation_method, updated_at")
          .eq("user_id", actorUserId)
          .maybeSingle(),
        serviceClient
          .from("alarm_quiet_windows")
          .select("id, label, start_time, end_time, days_of_week, enabled, created_at, updated_at")
          .eq("user_id", actorUserId)
          .order("created_at", { ascending: true }),
        serviceClient
          .from("devices")
          .select("id, platform, device_name, app_version, os_version, is_primary_alarm_device, notifications_enabled, exact_alarm_available, last_seen_at, revoked_at, updated_at")
          .eq("user_id", actorUserId)
          .is("revoked_at", null)
          .order("is_primary_alarm_device", { ascending: false })
          .order("updated_at", { ascending: false }),
      ]);

      if (settingsRes.error || windowsRes.error || devicesRes.error) {
        console.error("sleep_shield_get_error", {
          settings: settingsRes.error?.code,
          windows: windowsRes.error?.code,
          devices: devicesRes.error?.code,
        });
        return internalError();
      }

      return jsonResponse(
        sanitizePublicObject({
          settings: settingsRes.data
            ? projectSettings(settingsRes.data as Record<string, unknown>)
            : null,
          quiet_windows: (windowsRes.data ?? []).map((w) =>
            projectQuietWindow(w as Record<string, unknown>)
          ),
          devices: (devicesRes.data ?? []).map((d) =>
            projectDevice(d as Record<string, unknown>)
          ),
        }),
      );
    }

    // ------------------------------------------------------------------
    // 2. LIST DEVICES (self devices, strictly no fcm_token)
    // ------------------------------------------------------------------
    if (action === "list_devices") {
      const { data, error } = await serviceClient
        .from("devices")
        .select("id, platform, device_name, app_version, os_version, is_primary_alarm_device, notifications_enabled, exact_alarm_available, last_seen_at, revoked_at, updated_at")
        .eq("user_id", actorUserId)
        .order("is_primary_alarm_device", { ascending: false })
        .order("updated_at", { ascending: false });

      if (error) {
        console.error("sleep_shield_list_devices_error", { code: error.code });
        return internalError();
      }

      return jsonResponse(
        sanitizePublicObject({
          devices: (data ?? []).map((d) => projectDevice(d as Record<string, unknown>)),
        }),
      );
    }

    // ------------------------------------------------------------------
    // 3. UPDATE SETTINGS
    // ------------------------------------------------------------------
    if (action === "update_settings") {
      if (body.allow_recurring === true) {
        return errorResponse(400, "RECURRING_NOT_SUPPORTED", "Recurring remote alarms are not supported yet.");
      }

      const remoteAlarmsEnabled = body.remote_alarms_enabled;
      const dailyLimit = body.daily_limit;
      const minInterval = body.minimum_interval_minutes;
      const maxDaysAhead = body.max_days_ahead;
      const followUpEnabled = body.follow_up_enabled;
      const followUpDelay = body.follow_up_delay_minutes;
      const confirmationMethod =
        typeof body.confirmation_method === "string"
          ? body.confirmation_method.trim().toLowerCase()
          : "";

      if (typeof remoteAlarmsEnabled !== "boolean") {
        return errorResponse(400, "INVALID_REQUEST", "remote_alarms_enabled must be a boolean.");
      }
      if (!isIntInRange(dailyLimit, 0, 20)) {
        return errorResponse(400, "INVALID_LIMIT", "daily_limit must be an integer between 0 and 20.");
      }
      if (!isIntInRange(minInterval, 0, 1440)) {
        return errorResponse(400, "INVALID_INTERVAL", "minimum_interval_minutes must be an integer between 0 and 1440.");
      }
      if (!isIntInRange(maxDaysAhead, 0, 30)) {
        return errorResponse(400, "INVALID_HORIZON", "max_days_ahead must be an integer between 0 and 30.");
      }
      if (typeof followUpEnabled !== "boolean") {
        return errorResponse(400, "INVALID_REQUEST", "follow_up_enabled must be a boolean.");
      }
      if (followUpEnabled) {
        if (!isIntInRange(followUpDelay, 1, 60)) {
          return errorResponse(400, "INVALID_FOLLOW_UP_DELAY", "follow_up_delay_minutes must be between 1 and 60.");
        }
      } else if (followUpDelay !== undefined && followUpDelay !== null && !isIntInRange(followUpDelay, 1, 60)) {
        return errorResponse(400, "INVALID_FOLLOW_UP_DELAY", "follow_up_delay_minutes must be null or between 1 and 60.");
      }
      if (confirmationMethod !== "maths" && confirmationMethod !== "one_tap") {
        return errorResponse(400, "INVALID_CONFIRMATION_METHOD", "confirmation_method must be 'maths' or 'one_tap'.");
      }

      const { data, error } = await serviceClient.rpc("update_remote_alarm_settings_tx", {
        p_user_id: actorUserId,
        p_remote_alarms_enabled: remoteAlarmsEnabled,
        p_daily_limit: dailyLimit,
        p_minimum_interval_minutes: minInterval,
        p_max_days_ahead: maxDaysAhead,
        p_follow_up_enabled: followUpEnabled,
        p_follow_up_delay_minutes: followUpEnabled ? followUpDelay : null,
        p_confirmation_method: confirmationMethod,
      });

      if (error) {
        console.error("sleep_shield_update_settings_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      const row = (Array.isArray(data) ? data[0] : data) as Record<string, unknown>;
      return jsonResponse(sanitizePublicObject({ settings: projectSettings(row) }));
    }

    // ------------------------------------------------------------------
    // 4. UPSERT QUIET WINDOW
    // ------------------------------------------------------------------
    if (action === "upsert_quiet_window") {
      const windowIdRaw = body.window_id;
      let windowId: string | null = null;
      if (windowIdRaw !== undefined && windowIdRaw !== null) {
        if (!isValidUuid(windowIdRaw)) {
          return errorResponse(400, "INVALID_REQUEST", "window_id must be a valid UUID.");
        }
        windowId = windowIdRaw;
      }

      const labelRaw = body.label;
      let label: string | null = null;
      if (labelRaw !== undefined && labelRaw !== null) {
        if (typeof labelRaw !== "string") {
          return errorResponse(400, "INVALID_QUIET_WINDOW_LABEL", "label must be a string.");
        }
        const trimmed = labelRaw.trim();
        if (trimmed.length > 60) {
          return errorResponse(400, "INVALID_QUIET_WINDOW_LABEL", "Quiet window label must be 60 characters or fewer.");
        }
        label = trimmed.length > 0 ? trimmed : null;
      }

      const startRaw = typeof body.start_time === "string" ? body.start_time.trim() : "";
      const endRaw = typeof body.end_time === "string" ? body.end_time.trim() : "";
      if (!TIME_REGEX.test(startRaw) || !TIME_REGEX.test(endRaw)) {
        return errorResponse(400, "INVALID_QUIET_WINDOW", "start_time and end_time must use HH:MM or HH:MM:SS format.");
      }
      const startTime = normalizeTime(startRaw);
      const endTime = normalizeTime(endRaw);
      if (startTime === endTime) {
        return errorResponse(400, "INVALID_QUIET_WINDOW", "Quiet window start and end times must differ.");
      }

      const daysRaw = body.days_of_week;
      if (!Array.isArray(daysRaw) || daysRaw.length < 1 || daysRaw.length > 7) {
        return errorResponse(400, "INVALID_QUIET_WINDOW_DAYS", "Select at least one valid day of the week (1-7).");
      }
      const uniqueDays = new Set<number>();
      for (const d of daysRaw) {
        if (!isIntInRange(d, 1, 7)) {
          return errorResponse(400, "INVALID_QUIET_WINDOW_DAYS", "Each day_of_week must be an integer between 1 and 7.");
        }
        uniqueDays.add(d);
      }
      const daysOfWeek = [...uniqueDays].sort((a, b) => a - b);

      let enabled = true;
      if (body.enabled !== undefined) {
        if (typeof body.enabled !== "boolean") {
          return errorResponse(400, "INVALID_REQUEST", "enabled must be a boolean.");
        }
        enabled = body.enabled;
      }

      const { data, error } = await serviceClient.rpc("upsert_alarm_quiet_window_tx", {
        p_user_id: actorUserId,
        p_window_id: windowId,
        p_label: label,
        p_start_time: startTime,
        p_end_time: endTime,
        p_days_of_week: daysOfWeek,
        p_enabled: enabled,
        p_max_windows: MAX_QUIET_WINDOWS,
      });

      if (error) {
        console.error("sleep_shield_upsert_qw_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      const row = (Array.isArray(data) ? data[0] : data) as Record<string, unknown>;
      await writeAuditEvent(serviceClient, {
        actorUserId,
        action: windowId ? "quiet_window_updated" : "quiet_window_created",
        entityType: "alarm_quiet_window",
        entityId: String(row.id),
      });

      return jsonResponse(sanitizePublicObject({ quiet_window: projectQuietWindow(row) }));
    }

    // ------------------------------------------------------------------
    // 5. DELETE QUIET WINDOW
    // ------------------------------------------------------------------
    if (action === "delete_quiet_window") {
      const windowId = body.window_id;
      if (!isValidUuid(windowId)) {
        return errorResponse(400, "INVALID_REQUEST", "window_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("delete_alarm_quiet_window_tx", {
        p_user_id: actorUserId,
        p_window_id: windowId,
      });

      if (error) {
        console.error("sleep_shield_delete_qw_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      if (data !== true) {
        return toAlarmErrorResponse("QUIET_WINDOW_NOT_FOUND");
      }

      await writeAuditEvent(serviceClient, {
        actorUserId,
        action: "quiet_window_deleted",
        entityType: "alarm_quiet_window",
        entityId: windowId,
      });

      return jsonResponse({ deleted: true, window_id: windowId });
    }

    // ------------------------------------------------------------------
    // 6. SET PRIMARY DEVICE (two-phase migration + post-commit FCM release hints)
    // ------------------------------------------------------------------
    if (action === "set_primary_device") {
      const deviceId = body.device_id;
      if (!isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("set_primary_device_and_start_migration_v2_tx", {
        p_user_id: actorUserId,
        p_caller_session_id: callerSessionId,
        p_new_primary_device_id: deviceId,
      });

      if (error || !data || typeof data !== "object") {
        console.error("sleep_shield_set_primary_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const result = data as Record<string, unknown>;
      const releaseTargets = Array.isArray(result.release_targets)
        ? (result.release_targets as Array<Record<string, unknown>>)
        : [];

      // Post-commit best-effort FCM release hints (never rolls back committed primary switch).
      const fcmConfig = resolveFcmConfig();
      if (fcmConfig.ok && releaseTargets.length > 0) {
        try {
          const alarmIds = releaseTargets
            .map((t) => t.alarm_id)
            .filter((id): id is string => isValidUuid(id));
          if (alarmIds.length > 0) {
            const { data: alarmRows } = await serviceClient
              .from("alarms")
              .select("id, state_version")
              .in("id", alarmIds);
            const versionByAlarm = new Map<string, number>();
            for (const row of alarmRows ?? []) {
              versionByAlarm.set(String(row.id), Number(row.state_version));
            }
            const dbAdapter = createSupabaseDeliveryDbAdapter(serviceClient);
            for (const t of releaseTargets) {
              const alarmId = t.alarm_id;
              const targetDeviceId = t.device_id;
              const fcmToken = t.fcm_token;
              const stateVersion = typeof alarmId === "string" ? versionByAlarm.get(alarmId) : undefined;
              if (!isValidUuid(alarmId) || !isValidUuid(targetDeviceId) || typeof fcmToken !== "string" || !stateVersion) {
                continue;
              }
              await dispatchAlarmFcmHint(
                {
                  messageType: "ALARM_MIGRATION_RELEASE",
                  alarmId,
                  deviceId: targetDeviceId,
                  targetFcmToken: fcmToken,
                  recipientUserId: actorUserId,
                  stateVersion,
                },
                { config: fcmConfig, db: dbAdapter },
              );
            }
          }
        } catch (dispatchErr) {
          console.error("sleep_shield_migration_hint_error", {
            name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
          });
        }
      }

      return jsonResponse(
        sanitizePublicObject({
          primary_device_id: String(result.primary_device_id),
          migrating_alarms_count: releaseTargets.length,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 7. REVOKE DEVICE (forced migration + honest residual risk disclosure)
    // ------------------------------------------------------------------
    if (action === "revoke_device") {
      const deviceId = body.device_id;
      if (!isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("revoke_device_and_force_migrate_v2_tx", {
        p_user_id: actorUserId,
        p_caller_session_id: callerSessionId,
        p_revoked_device_id: deviceId,
      });

      if (error || !data || typeof data !== "object") {
        console.error("sleep_shield_revoke_device_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const result = data as Record<string, unknown>;
      const scheduleTargets = Array.isArray(result.schedule_targets)
        ? (result.schedule_targets as Array<Record<string, unknown>>)
        : [];

      // Post-commit best-effort FCM schedule hints to new primary device.
      const fcmConfig = resolveFcmConfig();
      if (fcmConfig.ok && scheduleTargets.length > 0) {
        try {
          const alarmIds = scheduleTargets
            .map((t) => t.alarm_id)
            .filter((id): id is string => isValidUuid(id));
          if (alarmIds.length > 0) {
            const { data: alarmRows } = await serviceClient
              .from("alarms")
              .select("id, state_version, scheduled_at, request_expires_at")
              .in("id", alarmIds);
            const metaByAlarm = new Map<string, { stateVersion: number; scheduledAt: string; requestExpiresAt: string }>();
            for (const row of alarmRows ?? []) {
              metaByAlarm.set(String(row.id), {
                stateVersion: Number(row.state_version),
                scheduledAt: String(row.scheduled_at),
                requestExpiresAt: String(row.request_expires_at),
              });
            }
            const dbAdapter = createSupabaseDeliveryDbAdapter(serviceClient);
            for (const t of scheduleTargets) {
              const alarmId = t.alarm_id;
              const targetDeviceId = t.device_id;
              const fcmToken = t.fcm_token;
              const meta = typeof alarmId === "string" ? metaByAlarm.get(alarmId) : undefined;
              if (!isValidUuid(alarmId) || !isValidUuid(targetDeviceId) || typeof fcmToken !== "string" || !meta) {
                continue;
              }
              await dispatchAlarmFcmHint(
                {
                  messageType: "ALARM_SCHEDULE_REQUESTED",
                  alarmId,
                  deviceId: targetDeviceId,
                  targetFcmToken: fcmToken,
                  recipientUserId: actorUserId,
                  stateVersion: meta.stateVersion,
                  scheduledAt: meta.scheduledAt,
                  requestExpiresAt: meta.requestExpiresAt,
                },
                { config: fcmConfig, db: dbAdapter },
              );
            }
          }
        } catch (dispatchErr) {
          console.error("sleep_shield_force_migrate_hint_error", {
            name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
          });
        }
      }

      return jsonResponse(
        sanitizePublicObject({
          revoked_device_id: String(result.revoked_device_id),
          migrated_to_device_id:
            typeof result.migrated_to_device_id === "string" ? result.migrated_to_device_id : null,
          force_migrated_count: scheduleTargets.length,
          residual_offline_ring_risk: scheduleTargets.length > 0,
        }),
      );
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported sleep-shield action.");
  } catch (err) {
    console.error("sleep_shield_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
});

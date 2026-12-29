import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { sanitizePublicObject, toAlarmErrorResponse } from "../_shared/alarm-errors.ts";
import { writeAuditEvent, type AuditEventInput } from "../_shared/audit.ts";
import {
  createSupabaseDeliveryDbAdapter,
  dispatchAlarmFcmHint,
  resolveFcmConfig,
  type DispatchDependencies,
  type DispatchOutcome,
} from "../_shared/fcm.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { isValidUuid } from "../_shared/storage-url.ts";
import { createServiceClient, requireVerifiedSession } from "../_shared/supabase.ts";

/**
 * Uplift Stage 6 — Subphase 2.C: `alarm-device-sync` Edge Function
 *
 * FCM RECIPIENT IDENTITY SEMANTIC:
 * - In every FCM data payload, `recipient_user_id` MUST identify the owner of
 *   the target FCM device (`devices.user_id`) — the push recipient — so Android's
 *   fail-closed 4-layer account-isolation gate matches it against the currently
 *   signed-in Supabase user without special-case exceptions.
 * - For `ALARM_STATUS_UPDATED` sent to the SENDER's primary device:
 *     target device owner = `alarms.requested_by_user_id`
 *     FCM `recipient_user_id` = `alarms.requested_by_user_id`
 *     (NEVER `alarms.recipient_user_id`).
 * - For `ALARM_MIGRATION_RELEASE` and `ALARM_SCHEDULE_REQUESTED` dispatched during
 *   recipient device migration, the target device owner is `actorUserId` (the
 *   recipient who owns both devices).
 *
 * INVALID FCM TOKEN HANDLING (OPTION B):
 * - This function NEVER calls `revoke_device_registration` and NEVER mutates
 *   `public.devices` in response to an FCM failure.
 * - Only when `dispatchAlarmFcmHint` returns `tokenRevocationRecommended === true`
 *   (strictly `UNREGISTERED` or independently validated token-field
 *   `INVALID_ARGUMENT` in live mode), write a best-effort append-only
 *   `security_audit_events` row (`action = 'fcm_token_revocation_recommended'`).
 * - `security_audit_events` does NOT enforce per-`delivery_id` uniqueness;
 *   `alarm_deliveries` (`dedup_key UNIQUE`) is the authoritative per-delivery record.
 * - Never leak raw FCM tokens, internal delivery IDs, another user's device IDs,
 *   or `tokenRevocationRecommended` in HTTP responses.
 */

const MAX_BODY_BYTES = 16_384;
const MAX_KNOWN_ALARM_IDS = 200;
const textEncoder = new TextEncoder();

const ALLOWED_FAILURE_REASONS: ReadonlySet<string> = new Set([
  "exact_alarm_denied",
  "notifications_blocked",
  "device_unregistered",
  "local_scheduler_error",
]);

const ALLOWED_LIFECYCLE_EVENTS: ReadonlySet<string> = new Set([
  "triggered",
  "confirm_wakeup",
  "unconfirmed",
]);

const ALLOWED_UNCONFIRMED_REASONS: ReadonlySet<string> = new Set([
  "auto_silenced",
  "window_expired_local",
]);

export type AuditWriterFn = (
  serviceClient: ReturnType<typeof createServiceClient>,
  event: AuditEventInput,
) => Promise<void>;

function isValidIsoTimestamp(value: unknown): value is string {
  if (typeof value !== "string") return false;
  const trimmed = value.trim();
  if (!trimmed || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/.test(trimmed)) return false;
  return !Number.isNaN(Date.parse(trimmed));
}

function nullableString(value: unknown): string | null {
  return typeof value === "string" ? value : null;
}

/**
 * Option B best-effort append-only audit logger for definitive invalid FCM tokens.
 * - Never calls `revoke_device_registration` and never mutates `public.devices`.
 * - Metadata strictly limited to `{ delivery_id, error_kind, failure_code }`.
 * - Swallows all errors so audit failure never fails or rolls back the alarm operation.
 */
export async function recordTokenRevocationRecommendationBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  outcome: DispatchOutcome,
  targetDeviceOwnerUserId: string,
  targetDeviceId: string,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<boolean> {
  if (outcome.dispatched || !outcome.tokenRevocationRecommended) {
    return false;
  }

  try {
    await auditFn(serviceClient, {
      actorUserId: null,
      targetUserId: targetDeviceOwnerUserId,
      action: "fcm_token_revocation_recommended",
      entityType: "device",
      entityId: targetDeviceId,
      metadata: {
        delivery_id: outcome.deliveryId ?? null,
        error_kind: outcome.errorKind ?? null,
        failure_code: outcome.failureCode ?? null,
      },
    });
    return true;
  } catch (auditErr) {
    console.error("fcm_token_revocation_audit_error", {
      name: auditErr instanceof Error ? auditErr.name : "unknown",
    });
    return false;
  }
}

function resolveDispatchDeps(
  serviceClient: ReturnType<typeof createServiceClient>,
  depsOverride?: DispatchDependencies,
): DispatchDependencies | null {
  if (depsOverride) {
    return depsOverride.config.ok ? depsOverride : null;
  }
  const fcmConfig = resolveFcmConfig();
  if (!fcmConfig.ok) return null;
  return {
    config: fcmConfig,
    db: createSupabaseDeliveryDbAdapter(serviceClient),
  };
}

/**
 * Dispatches a best-effort `ALARM_STATUS_UPDATED` hint to the SENDER's active
 * primary device after a recipient device state transition commits.
 *
 * CRITICAL IDENTITY RULE:
 * - Target device owner = `alarms.requested_by_user_id`.
 * - FCM `recipient_user_id` = `alarms.requested_by_user_id` (NEVER `alarms.recipient_user_id`).
 */
export async function dispatchSenderStatusUpdateBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  alarmId: string,
  stateVersion: number,
  depsOverride?: DispatchDependencies,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<DispatchOutcome | null> {
  const deps = resolveDispatchDeps(serviceClient, depsOverride);
  if (!deps) return null;

  try {
    const { data: alarmRow, error: alarmError } = await serviceClient
      .from("alarms")
      .select("id, requested_by_user_id")
      .eq("id", alarmId)
      .eq("alarm_type", "remote")
      .maybeSingle();

    if (alarmError || !alarmRow || !isValidUuid(alarmRow.requested_by_user_id)) {
      return null;
    }

    const senderUserId = String(alarmRow.requested_by_user_id).toLowerCase();

    const { data: senderDevice, error: deviceError } = await serviceClient
      .from("devices")
      .select("id, user_id, fcm_token")
      .eq("user_id", senderUserId)
      .eq("is_primary_alarm_device", true)
      .is("revoked_at", null)
      .limit(1)
      .maybeSingle();

    if (
      deviceError ||
      !senderDevice ||
      !isValidUuid(senderDevice.id) ||
      typeof senderDevice.fcm_token !== "string" ||
      senderDevice.fcm_token.trim().length === 0
    ) {
      return null;
    }

    // `recipientUserId` MUST be the target FCM device owner (`senderUserId`).
    const outcome = await dispatchAlarmFcmHint(
      {
        messageType: "ALARM_STATUS_UPDATED",
        alarmId,
        deviceId: String(senderDevice.id),
        targetFcmToken: senderDevice.fcm_token.trim(),
        recipientUserId: senderUserId,
        stateVersion,
      },
      deps,
    );

    await recordTokenRevocationRecommendationBestEffort(
      serviceClient,
      outcome,
      senderUserId,
      String(senderDevice.id),
      auditFn,
    );

    return outcome;
  } catch (dispatchErr) {
    console.error("alarm_device_sync_status_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
    return null;
  }
}

async function dispatchMigrationReleaseTargetsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  recipientUserId: string,
  releaseTargets: Array<Record<string, unknown>>,
  depsOverride?: DispatchDependencies,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<void> {
  const deps = resolveDispatchDeps(serviceClient, depsOverride);
  if (!deps || releaseTargets.length === 0) return;

  try {
    const alarmIds = releaseTargets
      .map((t) => t.alarm_id)
      .filter((id): id is string => isValidUuid(id));
    if (alarmIds.length === 0) return;

    const { data: alarmRows } = await serviceClient
      .from("alarms")
      .select("id, state_version")
      .in("id", alarmIds);

    const versionByAlarm = new Map<string, number>();
    for (const row of alarmRows ?? []) {
      versionByAlarm.set(String(row.id).toLowerCase(), Number(row.state_version));
    }

    for (const target of releaseTargets) {
      const alarmId = target.alarm_id;
      const targetDeviceId = target.device_id;
      const fcmToken = target.fcm_token;
      const stateVersion =
        typeof alarmId === "string" ? versionByAlarm.get(alarmId.toLowerCase()) : undefined;
      if (
        !isValidUuid(alarmId) ||
        !isValidUuid(targetDeviceId) ||
        typeof fcmToken !== "string" ||
        fcmToken.trim().length === 0 ||
        !stateVersion
      ) {
        continue;
      }

      // `recipientUserId` is the target FCM device owner (the recipient user).
      const outcome = await dispatchAlarmFcmHint(
        {
          messageType: "ALARM_MIGRATION_RELEASE",
          alarmId,
          deviceId: targetDeviceId,
          targetFcmToken: fcmToken.trim(),
          recipientUserId,
          stateVersion,
        },
        deps,
      );

      await recordTokenRevocationRecommendationBestEffort(
        serviceClient,
        outcome,
        recipientUserId,
        targetDeviceId,
        auditFn,
      );
    }
  } catch (dispatchErr) {
    console.error("alarm_device_sync_migration_release_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
  }
}

async function dispatchScheduleTargetBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  params: {
    alarmId: string;
    deviceId: string;
    targetFcmToken: string;
    targetDeviceOwnerUserId: string;
    stateVersion: number;
    scheduledAt: string;
    requestExpiresAt: string;
  },
  depsOverride?: DispatchDependencies,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<void> {
  const deps = resolveDispatchDeps(serviceClient, depsOverride);
  if (!deps) return;

  try {
    // `recipientUserId` is the target FCM device owner (`devices.user_id`).
    const outcome = await dispatchAlarmFcmHint(
      {
        messageType: "ALARM_SCHEDULE_REQUESTED",
        alarmId: params.alarmId,
        deviceId: params.deviceId,
        targetFcmToken: params.targetFcmToken,
        recipientUserId: params.targetDeviceOwnerUserId,
        stateVersion: params.stateVersion,
        scheduledAt: params.scheduledAt,
        requestExpiresAt: params.requestExpiresAt,
      },
      deps,
    );

    await recordTokenRevocationRecommendationBestEffort(
      serviceClient,
      outcome,
      params.targetDeviceOwnerUserId,
      params.deviceId,
      auditFn,
    );
  } catch (dispatchErr) {
    console.error("alarm_device_sync_schedule_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
  }
}

/**
 * Enforces Option A bidirectional `user_blocked` redaction on device-sync
 * responses (`reconcile_pending`, `confirm_scheduled`).
 */
async function redactReverseBlockReasons(
  serviceClient: ReturnType<typeof createServiceClient>,
  actorUserId: string,
  alarmIds: readonly string[],
): Promise<Set<string>> {
  const uniqueIds = [...new Set(alarmIds.filter(isValidUuid).map((id) => id.toLowerCase()))];
  if (uniqueIds.length === 0) return new Set();

  const { data } = await serviceClient
    .from("alarms")
    .select("id, cancelled_by_user_id")
    .in("id", uniqueIds);

  const actorInitiatedIds = new Set<string>();
  for (const row of data ?? []) {
    const cancelledBy = nullableString(row.cancelled_by_user_id);
    if (cancelledBy && cancelledBy.toLowerCase() === actorUserId.toLowerCase()) {
      actorInitiatedIds.add(String(row.id).toLowerCase());
    }
  }
  return actorInitiatedIds;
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

export async function handleAlarmDeviceSyncRequest(req: Request): Promise<Response> {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
    const auth = await requireVerifiedSession(req);
    if (!auth.user) return auth.errorResponse;
    // Derive device-sync identity strictly from the verified ES256 JWT + live GoTrue session.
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
      action === "reconcile_pending"
        ? `alarm_sync_reconcile:${actorUserId}`
        : action === "set_primary_device" || action === "force_revoke_device_and_migrate"
          ? `alarm_sync_migrate:${actorUserId}`
          : `alarm_sync_mutate:${actorUserId}`;
    const rateMax =
      action === "reconcile_pending"
        ? 120
        : action === "set_primary_device" || action === "force_revoke_device_and_migrate"
          ? 20
          : 60;
    const rateLimited = await enforceRateLimit(serviceClient, rateKey, 60, rateMax);
    if (rateLimited) return rateLimited;

    // ------------------------------------------------------------------
    // 1. RECONCILE PENDING (complete authoritative 1-to-1 resolution)
    // ------------------------------------------------------------------
    if (action === "reconcile_pending") {
      const deviceId = body.device_id;
      if (!isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }

      let knownIds: string[] = [];
      if (body.known_local_alarm_ids !== undefined && body.known_local_alarm_ids !== null) {
        if (!Array.isArray(body.known_local_alarm_ids)) {
          return errorResponse(400, "INVALID_REQUEST", "known_local_alarm_ids must be an array of UUIDs.");
        }
        if (body.known_local_alarm_ids.length > MAX_KNOWN_ALARM_IDS) {
          return toAlarmErrorResponse("TOO_MANY_ALARM_IDS");
        }
        for (const id of body.known_local_alarm_ids) {
          if (!isValidUuid(id)) {
            return errorResponse(400, "INVALID_REQUEST", "Each known_local_alarm_id must be a valid UUID.");
          }
          knownIds.push(id.trim().toLowerCase());
        }
      }

      const { data, error } = await serviceClient.rpc("reconcile_device_alarms_v2_tx", {
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
        p_known_alarm_ids: knownIds,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_reconcile_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const activeAlarms = Array.isArray(res.active_alarms)
        ? (res.active_alarms as Array<Record<string, unknown>>)
        : [];
      const resolutions = Array.isArray(res.known_alarm_resolutions)
        ? (res.known_alarm_resolutions as Array<Record<string, unknown>>)
        : [];

      // Option A consistency: redact reverse-direction `user_blocked` cancel_reason.
      const blockedAlarmIds: string[] = [];
      for (const item of [...activeAlarms, ...resolutions]) {
        if (item.cancel_reason === "user_blocked" && isValidUuid(item.alarm_id)) {
          blockedAlarmIds.push(String(item.alarm_id));
        }
      }
      const actorInitiatedBlocks = await redactReverseBlockReasons(
        serviceClient,
        actorUserId,
        blockedAlarmIds,
      );

      const redactedActive = activeAlarms.map((item) => {
        if (
          item.cancel_reason === "user_blocked" &&
          !actorInitiatedBlocks.has(String(item.alarm_id).toLowerCase())
        ) {
          return { ...item, cancel_reason: "cancelled" };
        }
        return item;
      });
      const redactedResolutions = resolutions.map((item) => {
        if (
          item.cancel_reason === "user_blocked" &&
          !actorInitiatedBlocks.has(String(item.alarm_id).toLowerCase())
        ) {
          return { ...item, cancel_reason: "cancelled" };
        }
        return item;
      });

      return jsonResponse(
        sanitizePublicObject({
          complete: Boolean(res.complete),
          server_now: String(res.server_now),
          device_id: String(res.device_id),
          is_primary_alarm_device: Boolean(res.is_primary_alarm_device),
          active_alarms: redactedActive,
          known_alarm_resolutions: redactedResolutions,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 2. CONFIRM SCHEDULED (exact alarm required; authoritative reconcile still required on client)
    // ------------------------------------------------------------------
    if (action === "confirm_scheduled") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }
      const precision =
        body.precision === undefined || body.precision === null
          ? "exact"
          : (typeof body.precision === "string" ? body.precision.trim().toLowerCase() : "");
      if (precision !== "exact") {
        return toAlarmErrorResponse("EXACT_ALARM_REQUIRED");
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("confirm_alarm_scheduled_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
        p_precision: precision,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_confirm_scheduled_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = { ...(data as Record<string, unknown>) };

      if (res.reason === "user_blocked") {
        const actorInitiated = await redactReverseBlockReasons(
          serviceClient,
          actorUserId,
          [normalizedAlarmId],
        );
        if (!actorInitiated.has(normalizedAlarmId)) {
          res.reason = "cancelled";
        }
      }

      if (res.outcome === "scheduled" && res.already_confirmed !== true) {
        await dispatchSenderStatusUpdateBestEffort(
          serviceClient,
          normalizedAlarmId,
          Number(res.state_version),
        );
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 3. REPORT SCHEDULING FAILED
    // ------------------------------------------------------------------
    if (action === "report_scheduling_failed") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      const failureReason =
        typeof body.failure_reason === "string" ? body.failure_reason.trim().toLowerCase() : "";
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }
      if (!ALLOWED_FAILURE_REASONS.has(failureReason)) {
        return toAlarmErrorResponse("INVALID_FAILURE_REASON");
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("report_alarm_scheduling_failed_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
        p_failure_reason: failureReason,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_report_failed_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      if (res.replayed !== true) {
        await dispatchSenderStatusUpdateBestEffort(
          serviceClient,
          normalizedAlarmId,
          Number(res.state_version),
        );
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 4. CONFIRM CANCELLED (recipient-device acknowledgement seals cancelled / expired)
    // ------------------------------------------------------------------
    if (action === "confirm_cancelled") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("confirm_alarm_cancelled_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_confirm_cancelled_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      if (res.replayed !== true) {
        await dispatchSenderStatusUpdateBestEffort(
          serviceClient,
          normalizedAlarmId,
          Number(res.state_version),
        );
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 5. REPORT LIFECYCLE EVENT (triggered / confirm_wakeup / unconfirmed)
    // ------------------------------------------------------------------
    if (action === "report_lifecycle") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      const eventType =
        typeof body.event_type === "string" ? body.event_type.trim().toLowerCase() : "";
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }
      if (!ALLOWED_LIFECYCLE_EVENTS.has(eventType)) {
        return toAlarmErrorResponse("INVALID_EVENT_TYPE");
      }

      let triggeredAt: string | null = null;
      if (body.triggered_at !== undefined && body.triggered_at !== null) {
        if (!isValidIsoTimestamp(body.triggered_at)) {
          return toAlarmErrorResponse("INVALID_TIMESTAMP");
        }
        triggeredAt = new Date(body.triggered_at.trim()).toISOString();
      }

      let confirmedAt: string | null = null;
      if (body.confirmed_at !== undefined && body.confirmed_at !== null) {
        if (!isValidIsoTimestamp(body.confirmed_at)) {
          return toAlarmErrorResponse("INVALID_TIMESTAMP");
        }
        confirmedAt = new Date(body.confirmed_at.trim()).toISOString();
      }

      let unconfirmedReason: string | null = null;
      if (eventType === "unconfirmed") {
        const rawReason =
          typeof body.unconfirmed_reason === "string"
            ? body.unconfirmed_reason.trim().toLowerCase()
            : "";
        if (!ALLOWED_UNCONFIRMED_REASONS.has(rawReason)) {
          return toAlarmErrorResponse("INVALID_UNCONFIRMED_REASON");
        }
        unconfirmedReason = rawReason;
      }

      let wasAutoSilenced = false;
      if (body.was_auto_silenced !== undefined && body.was_auto_silenced !== null) {
        if (typeof body.was_auto_silenced !== "boolean") {
          return errorResponse(400, "INVALID_REQUEST", "was_auto_silenced must be a boolean.");
        }
        wasAutoSilenced = body.was_auto_silenced;
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("record_alarm_lifecycle_event_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
        p_event_type: eventType,
        p_triggered_at: triggeredAt,
        p_confirmed_at: confirmedAt,
        p_unconfirmed_reason: unconfirmedReason,
        p_was_auto_silenced: wasAutoSilenced,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_lifecycle_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      if (res.replayed !== true) {
        await dispatchSenderStatusUpdateBestEffort(
          serviceClient,
          normalizedAlarmId,
          Number(res.state_version),
        );
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 6. REPORT MISSED (strictly post-grace)
    // ------------------------------------------------------------------
    if (action === "report_missed") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }

      let reportedAt: string | null = null;
      if (body.reported_at !== undefined && body.reported_at !== null) {
        if (!isValidIsoTimestamp(body.reported_at)) {
          return toAlarmErrorResponse("INVALID_TIMESTAMP");
        }
        reportedAt = new Date(body.reported_at.trim()).toISOString();
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("record_alarm_missed_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
        p_reported_at: reportedAt,
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_report_missed_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      if (res.replayed !== true) {
        await dispatchSenderStatusUpdateBestEffort(
          serviceClient,
          normalizedAlarmId,
          Number(res.state_version),
        );
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 7. SET PRIMARY DEVICE (two-phase migration start + ALARM_MIGRATION_RELEASE hints)
    // ------------------------------------------------------------------
    if (action === "set_primary_device") {
      const deviceId = body.device_id;
      if (!isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("set_primary_device_and_start_migration_v2_tx", {
        p_user_id: actorUserId,
        p_caller_session_id: callerSessionId,
        p_new_primary_device_id: deviceId.trim().toLowerCase(),
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_set_primary_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const releaseTargets = Array.isArray(res.release_targets)
        ? (res.release_targets as Array<Record<string, unknown>>)
        : [];

      await dispatchMigrationReleaseTargetsBestEffort(
        serviceClient,
        actorUserId,
        releaseTargets,
      );

      return jsonResponse(
        sanitizePublicObject({
          primary_device_id: String(res.primary_device_id),
          migrating_alarms_count: releaseTargets.length,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 8. CONFIRM MIGRATION RELEASE (old device released -> notify new primary)
    // ------------------------------------------------------------------
    if (action === "confirm_migration_release") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }

      const normalizedAlarmId = alarmId.trim().toLowerCase();
      const { data, error } = await serviceClient.rpc("confirm_migration_release_v2_tx", {
        p_alarm_id: normalizedAlarmId,
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_old_device_id: deviceId.trim().toLowerCase(),
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_confirm_migration_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const targetDeviceId = res._target_device_id;
      const targetFcmToken = res._target_fcm_token;

      if (
        res.status === "pending_device" &&
        res.replayed !== true &&
        isValidUuid(targetDeviceId) &&
        typeof targetFcmToken === "string" &&
        targetFcmToken.trim().length > 0
      ) {
        const { data: alarmRow } = await serviceClient
          .from("alarms")
          .select("scheduled_at")
          .eq("id", normalizedAlarmId)
          .maybeSingle();

        if (alarmRow && typeof alarmRow.scheduled_at === "string") {
          await dispatchScheduleTargetBestEffort(serviceClient, {
            alarmId: normalizedAlarmId,
            deviceId: targetDeviceId,
            targetFcmToken: targetFcmToken.trim(),
            targetDeviceOwnerUserId: actorUserId,
            stateVersion: Number(res.state_version),
            scheduledAt: alarmRow.scheduled_at,
            requestExpiresAt: String(res.request_expires_at),
          });
        }
      }

      return jsonResponse(sanitizePublicObject(res));
    }

    // ------------------------------------------------------------------
    // 9. FORCE REVOKE DEVICE & MIGRATE (user-initiated explicit migration only;
    //    NEVER invoked automatically on FCM invalid-token responses)
    // ------------------------------------------------------------------
    if (action === "force_revoke_device_and_migrate") {
      const deviceId = body.device_id;
      if (!isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "device_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("revoke_device_and_force_migrate_v2_tx", {
        p_user_id: actorUserId,
        p_caller_session_id: callerSessionId,
        p_revoked_device_id: deviceId.trim().toLowerCase(),
      });

      if (error || !data || typeof data !== "object") {
        console.error("alarm_sync_force_revoke_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const scheduleTargets = Array.isArray(res.schedule_targets)
        ? (res.schedule_targets as Array<Record<string, unknown>>)
        : [];

      if (scheduleTargets.length > 0) {
        const alarmIds = scheduleTargets
          .map((t) => t.alarm_id)
          .filter((id): id is string => isValidUuid(id));
        const { data: alarmRows } = await serviceClient
          .from("alarms")
          .select("id, state_version, scheduled_at")
          .in("id", alarmIds);

        const alarmById = new Map<string, { state_version: number; scheduled_at: string }>();
        for (const row of alarmRows ?? []) {
          alarmById.set(String(row.id).toLowerCase(), {
            state_version: Number(row.state_version),
            scheduled_at: String(row.scheduled_at),
          });
        }

        for (const target of scheduleTargets) {
          const alarmId = target.alarm_id;
          const targetDeviceId = target.device_id;
          const fcmToken = target.fcm_token;
          const requestExpiresAt = target.request_expires_at;
          const meta =
            typeof alarmId === "string" ? alarmById.get(alarmId.toLowerCase()) : undefined;
          if (
            !isValidUuid(alarmId) ||
            !isValidUuid(targetDeviceId) ||
            typeof fcmToken !== "string" ||
            fcmToken.trim().length === 0 ||
            typeof requestExpiresAt !== "string" ||
            !meta
          ) {
            continue;
          }
          await dispatchScheduleTargetBestEffort(serviceClient, {
            alarmId,
            deviceId: targetDeviceId,
            targetFcmToken: fcmToken.trim(),
            targetDeviceOwnerUserId: actorUserId,
            stateVersion: meta.state_version,
            scheduledAt: meta.scheduled_at,
            requestExpiresAt,
          });
        }
      }

      return jsonResponse(
        sanitizePublicObject({
          revoked_device_id: String(res.revoked_device_id),
          migrated_to_device_id: nullableString(res.migrated_to_device_id),
          migrated_alarms_count: scheduleTargets.length,
          residual_offline_ring_warning: true,
        }),
      );
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported alarm-device-sync action.");
  } catch (err) {
    console.error("alarm_device_sync_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
}

if (!Deno.env.get("UPLIFT_TEST_NO_SERVE")) {
  Deno.serve(handleAlarmDeviceSyncRequest);
}

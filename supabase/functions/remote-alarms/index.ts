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
import {
  assertSessionNotRevoked,
  createServiceClient,
  requireVerifiedSession,
} from "../_shared/supabase.ts";

/**
 * Uplift Stage 6 — Subphase 2.C: `remote-alarms` Edge Function
 *
 * FCM RECIPIENT IDENTITY SEMANTIC:
 * - In every FCM data payload, `recipient_user_id` identifies the Uplift user
 *   who OWNS the target FCM device (`devices.user_id`) — the push recipient —
 *   so Android's fail-closed 4-layer account-isolation gate can match it against
 *   the signed-in user without exceptions.
 * - For `ALARM_SCHEDULE_REQUESTED` and `ALARM_CANCEL_REQUESTED` dispatched here,
 *   the target device belongs to `alarms.recipient_user_id`.
 *
 * INVALID FCM TOKEN HANDLING (OPTION B):
 * - This function NEVER calls `revoke_device_registration` and NEVER mutates
 *   `public.devices` in response to an FCM failure.
 * - When `dispatchAlarmFcmHint` returns `tokenRevocationRecommended === true`
 *   (strictly `UNREGISTERED` or independently validated token-field
 *   `INVALID_ARGUMENT` in live mode), we write a best-effort append-only
 *   `security_audit_events` row (`action = 'fcm_token_revocation_recommended'`).
 * - `security_audit_events` does NOT enforce per-`delivery_id` uniqueness;
 *   `alarm_deliveries` (`dedup_key UNIQUE`) is the authoritative per-delivery record.
 * - Never expose raw FCM tokens, internal delivery IDs, another user's device IDs,
 *   or `tokenRevocationRecommended` in HTTP responses.
 */

const MAX_BODY_BYTES = 16_384;
const textEncoder = new TextEncoder();

const ALLOWED_ALARM_STATUSES: ReadonlySet<string> = new Set([
  "pending_device",
  "scheduled",
  "scheduling_failed",
  "cancel_requested",
  "cancelled",
  "triggered",
  "completed",
  "unconfirmed",
  "expired",
  "rejected",
]);

const ALARM_SELECT_COLUMNS = [
  "id",
  "alarm_type",
  "requested_by_user_id",
  "recipient_user_id",
  "circle_id",
  "scheduled_at",
  "timezone_id",
  "label",
  "confirmation_method",
  "status",
  "state_version",
  "request_expires_at",
  "device_scheduled_at",
  "follow_up_enabled",
  "follow_up_delay_minutes",
  "triggered_at",
  "confirmed_at",
  "cancellation_requested_at",
  "cancelled_at",
  "cancelled_by_user_id",
  "cancel_reason",
  "failure_reason",
  "unconfirmed_reason",
  "expiry_outcome",
  "migration_state",
  "created_at",
  "updated_at",
].join(", ");

const SENDER_SAFE_CANCEL_REASONS: ReadonlySet<string> = new Set([
  "cancelled_by_sender",
  "cancelled_by_recipient",
  "request_expired",
]);

export type AuditWriterFn = (
  serviceClient: ReturnType<typeof createServiceClient>,
  event: AuditEventInput,
) => Promise<void>;

export interface ProjectedRemoteAlarm {
  readonly alarm_id: string;
  readonly role: "sender" | "recipient";
  readonly requested_by_user_id: string;
  readonly recipient_user_id: string;
  readonly circle_id: string | null;
  readonly scheduled_at: string;
  readonly timezone_id: string;
  readonly label: string | null;
  readonly confirmation_method: string;
  readonly status: string;
  readonly state_version: number;
  readonly request_expires_at: string | null;
  readonly device_scheduled_at: string | null;
  readonly cancellation_requested_at: string | null;
  readonly cancelled_at: string | null;
  readonly triggered_at: string | null;
  readonly confirmed_at: string | null;
  readonly follow_up_enabled: boolean;
  readonly follow_up_delay_minutes: number | null;
  readonly failure_reason: string | null;
  readonly cancel_reason: string | null;
  readonly unconfirmed_reason: string | null;
  readonly expiry_outcome: string | null;
  readonly migration_state: string | null;
  readonly created_at: string;
  readonly updated_at: string;
}

const SENDER_PAGE_ALLOWED_KEYS: ReadonlySet<string> = new Set([
  "action",
  "mode",
  "limit",
  "cursor_created_at",
  "cursor_id",
  "window_low_xid",
  "window_upper_xid",
  "cursor_xid",
]);

const MAX_UINT64 = 18446744073709551615n;

function parseUnsigned64Decimal(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  if (!/^[0-9]{1,20}$/.test(trimmed)) return null;
  const parsed = BigInt(trimmed);
  if (parsed < 0n || parsed > MAX_UINT64) return null;
  return parsed.toString();
}

const STRICT_ISO_TIMESTAMPTZ_REGEX =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-](?:0\d|1[0-5]):[0-5]\d)$/;

function parseStrictIsoTimestamptz(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  const match = STRICT_ISO_TIMESTAMPTZ_REGEX.exec(trimmed);
  if (!match) return null;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = Number(match[6]);
  if (year < 1 || month < 1 || month > 12 || hour > 23 || minute > 59 || second > 59) return null;
  const isLeap = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
  const daysInMonth = [31, isLeap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][month - 1];
  if (day < 1 || day > daysInMonth) return null;
  return trimmed;
}

function isValidIsoTimestamp(value: unknown): value is string {
  if (typeof value !== "string") return false;
  const trimmed = value.trim();
  if (!trimmed || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/.test(trimmed)) return false;
  return !Number.isNaN(Date.parse(trimmed));
}

function nullableString(value: unknown): string | null {
  return typeof value === "string" ? value : null;
}

function nullableNumber(value: unknown): number | null {
  if (value === null || value === undefined) return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

async function computeSha256Hex(input: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", textEncoder.encode(input));
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Audience-scoped privacy projection for remote alarm rows.
 * - Never exposes device IDs, FCM tokens, idempotency keys, `cancelled_by_user_id`,
 *   or internal `_*` fields.
 * - Sender receives strictly redacted failure/cancel/unconfirmed/expiry reasons and
 *   no migration state.
 * - Both directions enforce Option A `user_blocked` redaction: only the actor who
 *   initiated the block may see `cancel_reason = 'user_blocked'`.
 */
export function projectAlarmForViewer(
  row: Readonly<Record<string, unknown>>,
  viewerUserId: string,
): ProjectedRemoteAlarm {
  const senderId = String(row.requested_by_user_id);
  const recipientId = String(row.recipient_user_id);
  const isRecipient = recipientId.toLowerCase() === viewerUserId.toLowerCase();
  const cancelledBy = nullableString(row.cancelled_by_user_id);
  const rawCancelReason = nullableString(row.cancel_reason);
  const rawFailureReason = nullableString(row.failure_reason);
  const rawUnconfirmedReason = nullableString(row.unconfirmed_reason);
  const rawExpiryOutcome = nullableString(row.expiry_outcome);
  const rawStatus = String(row.status);
  const viewerInitiatedBlock =
    cancelledBy !== null && cancelledBy.toLowerCase() === viewerUserId.toLowerCase();

  let safeCancelReason: string | null = null;
  if (rawCancelReason !== null) {
    if (isRecipient) {
      if (rawCancelReason === "user_blocked" && !viewerInitiatedBlock) {
        safeCancelReason = "cancelled";
      } else {
        safeCancelReason = rawCancelReason;
      }
    } else {
      if (SENDER_SAFE_CANCEL_REASONS.has(rawCancelReason)) {
        safeCancelReason = rawCancelReason;
      } else if (rawCancelReason === "user_blocked" && viewerInitiatedBlock) {
        safeCancelReason = "user_blocked";
      } else {
        safeCancelReason = "cancelled";
      }
    }
  }

  return {
    alarm_id: String(row.id),
    role: isRecipient ? "recipient" : "sender",
    requested_by_user_id: senderId,
    recipient_user_id: recipientId,
    circle_id: nullableString(row.circle_id),
    scheduled_at: String(row.scheduled_at),
    timezone_id: String(row.timezone_id),
    label: nullableString(row.label),
    confirmation_method: String(row.confirmation_method),
    status: rawStatus,
    state_version: Number(row.state_version),
    request_expires_at: nullableString(row.request_expires_at),
    device_scheduled_at: nullableString(row.device_scheduled_at),
    cancellation_requested_at: nullableString(row.cancellation_requested_at),
    cancelled_at: nullableString(row.cancelled_at),
    triggered_at: nullableString(row.triggered_at),
    confirmed_at: nullableString(row.confirmed_at),
    follow_up_enabled: Boolean(row.follow_up_enabled),
    follow_up_delay_minutes: nullableNumber(row.follow_up_delay_minutes),
    failure_reason: isRecipient
      ? rawFailureReason
      : (rawFailureReason !== null ? "recipient_device_unavailable" : null),
    cancel_reason: safeCancelReason,
    unconfirmed_reason: isRecipient
      ? rawUnconfirmedReason
      : (rawStatus === "unconfirmed" ? "unconfirmed" : null),
    expiry_outcome: isRecipient
      ? rawExpiryOutcome
      : (rawStatus === "expired" ? "expired" : null),
    migration_state: isRecipient ? nullableString(row.migration_state) : null,
    created_at: String(row.created_at),
    updated_at: String(row.updated_at),
  };
}

/**
 * Option B best-effort append-only audit logger for definitive invalid FCM tokens.
 * - Never calls `revoke_device_registration` and never mutates `public.devices`.
 * - Never includes raw FCM tokens or secrets in `metadata`.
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

export async function dispatchScheduleRequestedBestEffort(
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
): Promise<DispatchOutcome | null> {
  const deps: DispatchDependencies | null = depsOverride ?? (() => {
    const fcmConfig = resolveFcmConfig();
    if (!fcmConfig.ok) return null;
    return {
      config: fcmConfig,
      db: createSupabaseDeliveryDbAdapter(serviceClient),
    };
  })();
  if (!deps || !deps.config.ok) return null;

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
    return outcome;
  } catch (dispatchErr) {
    console.error("remote_alarms_schedule_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
    return null;
  }
}

export async function dispatchCancelRequestedBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  params: {
    alarmId: string;
    deviceId: string;
    targetFcmToken: string;
    targetDeviceOwnerUserId: string;
    stateVersion: number;
  },
  depsOverride?: DispatchDependencies,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<DispatchOutcome | null> {
  const deps: DispatchDependencies | null = depsOverride ?? (() => {
    const fcmConfig = resolveFcmConfig();
    if (!fcmConfig.ok) return null;
    return {
      config: fcmConfig,
      db: createSupabaseDeliveryDbAdapter(serviceClient),
    };
  })();
  if (!deps || !deps.config.ok) return null;

  try {
    // `recipientUserId` is the target FCM device owner (`devices.user_id`).
    const outcome = await dispatchAlarmFcmHint(
      {
        messageType: "ALARM_CANCEL_REQUESTED",
        alarmId: params.alarmId,
        deviceId: params.deviceId,
        targetFcmToken: params.targetFcmToken,
        recipientUserId: params.targetDeviceOwnerUserId,
        stateVersion: params.stateVersion,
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
    return outcome;
  } catch (dispatchErr) {
    console.error("remote_alarms_cancel_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
    return null;
  }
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

export async function handleRemoteAlarmsRequest(req: Request): Promise<Response> {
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
      action === "list" || action === "list_sender_page" || action === "get" || action === "timeline"
        ? `remote_alarms_read:${actorUserId}`
        : action === "create"
          ? `remote_alarms_create:${actorUserId}`
          : `remote_alarms_mutate:${actorUserId}`;
    const rateMax = action === "create" ? 20 : action === "cancel" || action === "retry_failed" ? 30 : 60;
    const rateLimited = await enforceRateLimit(serviceClient, rateKey, 60, rateMax);
    if (rateLimited) return rateLimited;

    // F3: Reject permanently revoked sessions across all user-level actions.
    // (`retry_failed` enforces full device-session binding atomically inside SQL.)
    if (action !== "retry_failed") {
      const revokedErr = await assertSessionNotRevoked(serviceClient, actorUserId, callerSessionId);
      if (revokedErr) return revokedErr;
    }

    // ------------------------------------------------------------------
    // 1. CREATE REMOTE ALARM (one-shot only; pending_device until device confirms)
    // ------------------------------------------------------------------
    if (action === "create") {
      if (body.repeat_rule !== undefined && body.repeat_rule !== null) {
        return errorResponse(400, "RECURRING_NOT_SUPPORTED", "Recurring remote alarms are not supported yet.");
      }

      const recipientUserId = body.recipient_user_id;
      if (!isValidUuid(recipientUserId) || recipientUserId.toLowerCase() === actorUserId.toLowerCase()) {
        return errorResponse(400, "INVALID_REQUEST", "A valid recipient_user_id different from your account is required.");
      }

      const scheduledAtRaw = body.scheduled_at;
      if (!isValidIsoTimestamp(scheduledAtRaw)) {
        return errorResponse(400, "INVALID_SCHEDULE_TIME", "A valid ISO-8601 scheduled_at timestamp is required.");
      }
      const scheduledAtIso = new Date(scheduledAtRaw.trim()).toISOString();

      const timezoneId = typeof body.timezone_id === "string" ? body.timezone_id.trim() : "";
      if (!timezoneId || timezoneId.length > 64) {
        return errorResponse(400, "INVALID_TIMEZONE", "A valid IANA timezone identifier is required.");
      }

      let label: string | null = null;
      if (body.label !== undefined && body.label !== null) {
        if (typeof body.label !== "string") {
          return errorResponse(400, "INVALID_LABEL", "Alarm label must be a string.");
        }
        const trimmedLabel = body.label.trim();
        if (trimmedLabel.length > 100) {
          return errorResponse(400, "INVALID_LABEL", "Alarm label must be 100 characters or fewer.");
        }
        label = trimmedLabel.length > 0 ? trimmedLabel : null;
      }

      let circleId: string | null = null;
      if (body.circle_id !== undefined && body.circle_id !== null) {
        if (!isValidUuid(body.circle_id)) {
          return errorResponse(400, "INVALID_REQUEST", "circle_id must be a valid UUID.");
        }
        circleId = body.circle_id.trim().toLowerCase();
      }

      let idempotencyKey: string | null = null;
      if (body.idempotency_key !== undefined && body.idempotency_key !== null) {
        if (typeof body.idempotency_key !== "string") {
          return errorResponse(400, "INVALID_REQUEST", "idempotency_key must be a string.");
        }
        const trimmedKey = body.idempotency_key.trim();
        if (trimmedKey.length < 1 || trimmedKey.length > 128) {
          return errorResponse(400, "INVALID_REQUEST", "idempotency_key must be 1..128 characters.");
        }
        idempotencyKey = trimmedKey;
      }

      const normalizedRecipient = recipientUserId.trim().toLowerCase();
      const requestHash = idempotencyKey
        ? await computeSha256Hex(
          JSON.stringify({
            recipient_user_id: normalizedRecipient,
            scheduled_at: scheduledAtIso,
            timezone_id: timezoneId,
            label,
            circle_id: circleId,
          }),
        )
        : null;

      const { data, error } = await serviceClient.rpc("request_remote_alarm_tx", {
        p_sender_id: actorUserId,
        p_recipient_id: normalizedRecipient,
        p_scheduled_at: scheduledAtIso,
        p_timezone_id: timezoneId,
        p_label: label,
        p_circle_id: circleId,
        p_repeat_rule: null,
        p_idempotency_key: idempotencyKey,
        p_request_hash: requestHash,
      });

      if (error || !data || typeof data !== "object") {
        console.error("remote_alarms_create_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const replayed = res.replayed === true;
      const targetDeviceId = res._target_device_id;
      const targetFcmToken = res._target_fcm_token;
      const targetOwnerId = res._recipient_user_id;

      // Never claim scheduling succeeded here — status is `pending_device` until device confirms.
      if (
        !replayed &&
        isValidUuid(targetDeviceId) &&
        typeof targetFcmToken === "string" &&
        targetFcmToken.trim().length > 0 &&
        isValidUuid(targetOwnerId)
      ) {
        await dispatchScheduleRequestedBestEffort(serviceClient, {
          alarmId: String(res.alarm_id),
          deviceId: targetDeviceId,
          targetFcmToken: targetFcmToken.trim(),
          targetDeviceOwnerUserId: targetOwnerId,
          stateVersion: Number(res.state_version),
          scheduledAt: String(res.scheduled_at),
          requestExpiresAt: String(res.request_expires_at),
        });
      }

      return jsonResponse(
        sanitizePublicObject({
          alarm_id: String(res.alarm_id),
          status: String(res.status),
          state_version: Number(res.state_version),
          scheduled_at: String(res.scheduled_at),
          request_expires_at: String(res.request_expires_at),
          created_at: String(res.created_at),
          replayed,
        }),
        replayed ? 200 : 201,
      );
    }

    // ------------------------------------------------------------------
    // 2. CANCEL ALARM (unified two-step request -> cancel_requested)
    // ------------------------------------------------------------------
    if (action === "cancel") {
      const alarmId = body.alarm_id;
      if (!isValidUuid(alarmId)) {
        return errorResponse(400, "INVALID_REQUEST", "alarm_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient.rpc("request_cancel_alarm_tx", {
        p_alarm_id: alarmId.trim().toLowerCase(),
        p_actor_id: actorUserId,
      });

      if (error || !data || typeof data !== "object") {
        console.error("remote_alarms_cancel_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const status = String(res.status);
      const targetDeviceId = res._target_device_id;
      const targetFcmToken = res._target_fcm_token;
      const targetOwnerId = res._recipient_user_id;

      // Best-effort cancellation hint whenever the alarm awaits device acknowledgement.
      if (
        status === "cancel_requested" &&
        isValidUuid(targetDeviceId) &&
        typeof targetFcmToken === "string" &&
        targetFcmToken.trim().length > 0 &&
        isValidUuid(targetOwnerId)
      ) {
        await dispatchCancelRequestedBestEffort(serviceClient, {
          alarmId: String(res.alarm_id),
          deviceId: targetDeviceId,
          targetFcmToken: targetFcmToken.trim(),
          targetDeviceOwnerUserId: targetOwnerId,
          stateVersion: Number(res.state_version),
        });
      }

      return jsonResponse(
        sanitizePublicObject({
          alarm_id: String(res.alarm_id),
          status,
          state_version: Number(res.state_version),
          cancellation_requested_at: nullableString(res.cancellation_requested_at),
          replayed: res.replayed === true,
        }),
      );
    }

    // ------------------------------------------------------------------
    // 3. RETRY FAILED SCHEDULE (explicit recipient-controlled exact_alarm_denied retry)
    // ------------------------------------------------------------------
    if (action === "retry_failed") {
      const alarmId = body.alarm_id;
      const deviceId = body.device_id;
      if (!isValidUuid(alarmId) || !isValidUuid(deviceId)) {
        return errorResponse(400, "INVALID_REQUEST", "Valid alarm_id and device_id UUIDs are required.");
      }

      const { data, error } = await serviceClient.rpc("retry_failed_alarm_schedule_v2_tx", {
        p_alarm_id: alarmId.trim().toLowerCase(),
        p_recipient_id: actorUserId,
        p_session_id: callerSessionId,
        p_device_id: deviceId.trim().toLowerCase(),
      });

      if (error || !data || typeof data !== "object") {
        console.error("remote_alarms_retry_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      const res = data as Record<string, unknown>;
      const { data: devRow } = await serviceClient
        .from("devices")
        .select("id, fcm_token")
        .eq("id", deviceId.trim().toLowerCase())
        .eq("user_id", actorUserId)
        .is("revoked_at", null)
        .maybeSingle();

      if (devRow && typeof devRow.fcm_token === "string" && devRow.fcm_token.trim().length > 0) {
        await dispatchScheduleRequestedBestEffort(serviceClient, {
          alarmId: String(res.alarm_id),
          deviceId: String(devRow.id),
          targetFcmToken: devRow.fcm_token.trim(),
          targetDeviceOwnerUserId: actorUserId,
          stateVersion: Number(res.state_version),
          scheduledAt: String(res.scheduled_at),
          requestExpiresAt: String(res.request_expires_at),
        });
      }

      return jsonResponse(
        sanitizePublicObject({
          alarm_id: String(res.alarm_id),
          status: String(res.status),
          state_version: Number(res.state_version),
          request_expires_at: String(res.request_expires_at),
          scheduled_at: String(res.scheduled_at),
        }),
      );
    }

    // ------------------------------------------------------------------
    // 4. LIST REMOTE ALARMS (strictly participant-scoped & privacy-projected)
    // ------------------------------------------------------------------
    if (action === "list") {
      const roleRaw = typeof body.role === "string" ? body.role.trim().toLowerCase() : "all";
      if (roleRaw !== "all" && roleRaw !== "sent" && roleRaw !== "received") {
        return errorResponse(400, "INVALID_REQUEST", "role must be 'all', 'sent', or 'received'.");
      }

      let statusFilter: string | null = null;
      if (body.status !== undefined && body.status !== null) {
        if (typeof body.status !== "string" || !ALLOWED_ALARM_STATUSES.has(body.status.trim())) {
          return errorResponse(400, "INVALID_REQUEST", "Unsupported status filter.");
        }
        statusFilter = body.status.trim();
      }

      let limit = 50;
      if (body.limit !== undefined && body.limit !== null) {
        if (typeof body.limit !== "number" || !Number.isInteger(body.limit) || body.limit < 1 || body.limit > 100) {
          return errorResponse(400, "INVALID_REQUEST", "limit must be an integer between 1 and 100.");
        }
        limit = body.limit;
      }

      let query = serviceClient
        .from("alarms")
        .select(ALARM_SELECT_COLUMNS)
        .eq("alarm_type", "remote");

      if (roleRaw === "sent") {
        query = query.eq("requested_by_user_id", actorUserId);
      } else if (roleRaw === "received") {
        query = query.eq("recipient_user_id", actorUserId);
      } else {
        query = query.or(`requested_by_user_id.eq.${actorUserId},recipient_user_id.eq.${actorUserId}`);
      }

      if (statusFilter) {
        query = query.eq("status", statusFilter);
      }

      const { data, error } = await query
        .order("scheduled_at", { ascending: false })
        .order("id", { ascending: false })
        .limit(limit);

      if (error) {
        console.error("remote_alarms_list_error", { code: error.code });
        return internalError();
      }

      const alarms = (data ?? []).map((row) =>
        projectAlarmForViewer(row as unknown as Record<string, unknown>, actorUserId),
      );
      return jsonResponse(sanitizePublicObject({ alarms }));
    }

    // ------------------------------------------------------------------
    // 4b. LIST SENDER REMOTE ALARMS PAGE (Migration 007 frozen-window RPC)
    //     Sender identity is derived exclusively from the verified JWT.
    // ------------------------------------------------------------------
    if (action === "list_sender_page") {
      for (const key of Object.keys(body)) {
        if (!SENDER_PAGE_ALLOWED_KEYS.has(key)) {
          return errorResponse(400, "INVALID_REQUEST", "Unexpected field in list_sender_page request.");
        }
      }

      const mode = typeof body.mode === "string" ? body.mode.trim().toLowerCase() : "";
      if (mode !== "base" && mode !== "window") {
        return errorResponse(400, "INVALID_REQUEST", "mode must be 'base' or 'window'.");
      }

      let limit = 50;
      if (body.limit !== undefined && body.limit !== null) {
        if (typeof body.limit !== "number" || !Number.isInteger(body.limit) || body.limit < 1 || body.limit > 100) {
          return errorResponse(400, "INVALID_LIMIT", "limit must be an integer between 1 and 100.");
        }
        limit = body.limit;
      }

      let cursorCreatedAt: string | null = null;
      let cursorId: string | null = null;
      let windowLowXid: string | null = null;
      let windowUpperXid: string | null = null;
      let cursorXid: string | null = null;

      if (mode === "base") {
        if (
          (body.window_low_xid !== undefined && body.window_low_xid !== null) ||
          (body.window_upper_xid !== undefined && body.window_upper_xid !== null) ||
          (body.cursor_xid !== undefined && body.cursor_xid !== null)
        ) {
          return errorResponse(400, "INVALID_REQUEST", "Window parameters are not valid in base mode.");
        }

        const hasCursorCreatedAt = body.cursor_created_at !== undefined && body.cursor_created_at !== null;
        const hasCursorId = body.cursor_id !== undefined && body.cursor_id !== null;
        if (hasCursorCreatedAt !== hasCursorId) {
          return errorResponse(400, "INVALID_REQUEST", "cursor_created_at and cursor_id must be provided together.");
        }
        if (hasCursorCreatedAt) {
          const parsedCursorCreatedAt = parseStrictIsoTimestamptz(body.cursor_created_at);
          if (parsedCursorCreatedAt === null || !isValidUuid(body.cursor_id)) {
            return errorResponse(400, "INVALID_REQUEST", "Invalid base pagination cursor.");
          }
          cursorCreatedAt = parsedCursorCreatedAt;
          cursorId = body.cursor_id.trim().toLowerCase();
        }
      } else {
        if (body.cursor_created_at !== undefined && body.cursor_created_at !== null) {
          return errorResponse(400, "INVALID_REQUEST", "cursor_created_at is not valid in window mode.");
        }

        windowLowXid = parseUnsigned64Decimal(body.window_low_xid);
        if (windowLowXid === null) {
          return errorResponse(400, "INVALID_REQUEST", "window_low_xid must be an unsigned 64-bit decimal string.");
        }

        if (body.window_upper_xid !== undefined && body.window_upper_xid !== null) {
          windowUpperXid = parseUnsigned64Decimal(body.window_upper_xid);
          if (windowUpperXid === null || BigInt(windowUpperXid) < BigInt(windowLowXid)) {
            return errorResponse(400, "INVALID_REQUEST", "Invalid window_upper_xid bound.");
          }
        }

        const hasCursorXid = body.cursor_xid !== undefined && body.cursor_xid !== null;
        const hasCursorId = body.cursor_id !== undefined && body.cursor_id !== null;
        if (hasCursorXid !== hasCursorId) {
          return errorResponse(400, "INVALID_REQUEST", "cursor_xid and cursor_id must be provided together.");
        }
        if (hasCursorXid) {
          cursorXid = parseUnsigned64Decimal(body.cursor_xid);
          if (cursorXid === null || !isValidUuid(body.cursor_id)) {
            return errorResponse(400, "INVALID_REQUEST", "Invalid window pagination cursor.");
          }
          if (windowUpperXid === null) {
            return errorResponse(400, "INVALID_REQUEST", "window_upper_xid is required when cursor_xid is provided.");
          }
          if (BigInt(cursorXid) < BigInt(windowLowXid) || BigInt(cursorXid) >= BigInt(windowUpperXid)) {
            return errorResponse(400, "INVALID_REQUEST", "Window cursor XID is outside the frozen window.");
          }
          cursorId = body.cursor_id.trim().toLowerCase();
        }
      }

      const { data, error } = await serviceClient.rpc("list_sender_remote_alarms_page_tx", {
        p_sender_id: actorUserId,
        p_mode: mode,
        p_limit: limit,
        p_cursor_created_at: cursorCreatedAt,
        p_cursor_id: cursorId,
        p_window_low_xid: windowLowXid,
        p_window_upper_xid: windowUpperXid,
        p_cursor_xid: cursorXid,
      });

      if (error || !data || typeof data !== "object") {
        console.error("remote_alarms_list_sender_page_error", { code: error?.code });
        return toAlarmErrorResponse(error);
      }

      return jsonResponse(sanitizePublicObject(data as Record<string, unknown>));
    }

    // ------------------------------------------------------------------
    // 5. GET SINGLE REMOTE ALARM (uniform 404 ALARM_NOT_FOUND for non-participants)
    // ------------------------------------------------------------------
    if (action === "get") {
      const alarmId = body.alarm_id;
      if (!isValidUuid(alarmId)) {
        return errorResponse(400, "INVALID_REQUEST", "alarm_id must be a valid UUID.");
      }

      const { data, error } = await serviceClient
        .from("alarms")
        .select(ALARM_SELECT_COLUMNS)
        .eq("id", alarmId.trim().toLowerCase())
        .eq("alarm_type", "remote")
        .or(`requested_by_user_id.eq.${actorUserId},recipient_user_id.eq.${actorUserId}`)
        .maybeSingle();

      if (error) {
        console.error("remote_alarms_get_error", { code: error.code });
        return internalError();
      }

      if (!data) {
        return toAlarmErrorResponse("ALARM_NOT_FOUND");
      }

      return jsonResponse(
        sanitizePublicObject({
          alarm: projectAlarmForViewer(data as unknown as Record<string, unknown>, actorUserId),
        }),
      );
    }

    // ------------------------------------------------------------------
    // 6. GET AUDIENCE-SCOPED TIMELINE (uniform 404 for nonexistent/unauthorized)
    // ------------------------------------------------------------------
    if (action === "timeline") {
      const alarmId = body.alarm_id;
      if (!isValidUuid(alarmId)) {
        return errorResponse(400, "INVALID_REQUEST", "alarm_id must be a valid UUID.");
      }
      const normalizedAlarmId = alarmId.trim().toLowerCase();

      const { data: alarmCheck, error: checkError } = await serviceClient
        .from("alarms")
        .select("id")
        .eq("id", normalizedAlarmId)
        .eq("alarm_type", "remote")
        .or(`requested_by_user_id.eq.${actorUserId},recipient_user_id.eq.${actorUserId}`)
        .maybeSingle();

      if (checkError) {
        console.error("remote_alarms_timeline_check_error", { code: checkError.code });
        return internalError();
      }

      if (!alarmCheck) {
        return toAlarmErrorResponse("ALARM_NOT_FOUND");
      }

      const { data, error } = await serviceClient.rpc("get_alarm_timeline_tx", {
        p_alarm_id: normalizedAlarmId,
        p_viewer_id: actorUserId,
      });

      if (error) {
        console.error("remote_alarms_timeline_error", { code: error.code });
        return toAlarmErrorResponse(error);
      }

      const events = (Array.isArray(data) ? data : []).map((row) => {
        const r = row as Record<string, unknown>;
        return {
          id: String(r.id),
          event_type: String(r.event_type),
          occurrence_key: String(r.occurrence_key),
          actor_role: String(r.actor_role),
          created_at: String(r.created_at),
          display_reason: nullableString(r.display_reason),
        };
      });

      return jsonResponse(
        sanitizePublicObject({
          alarm_id: normalizedAlarmId,
          events,
        }),
      );
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported remote-alarms action.");
  } catch (err) {
    console.error("remote_alarms_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
}

if (!Deno.env.get("UPLIFT_TEST_NO_SERVE")) {
  Deno.serve(handleRemoteAlarmsRequest);
}

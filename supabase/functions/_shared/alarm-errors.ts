import { errorResponse } from "./errors.ts";

export type AlarmErrorCategory =
  | "auth"
  | "permission"
  | "validation"
  | "conflict"
  | "not_found"
  | "rate_limit"
  | "internal";

export interface MappedAlarmError {
  readonly category: AlarmErrorCategory;
  readonly status: number;
  readonly publicCode: string;
  readonly publicMessage: string;
  readonly internalCode: string;
}

interface ErrorMappingSpec {
  readonly category: AlarmErrorCategory;
  readonly status: number;
  readonly publicCode: string;
  readonly publicMessage: string;
}

const INTERNAL_FALLBACK: ErrorMappingSpec = {
  category: "internal",
  status: 500,
  publicCode: "INTERNAL_ERROR",
  publicMessage: "An unexpected error occurred. Please try again.",
};

/**
 * Deterministic SQL error code -> public HTTP error mapping for all Stage 6
 * Phase 1 (Migration 003) and Subphase 2.A0 (Migration 004) RPC exceptions.
 *
 * Security contract:
 * - Uniform non-enumerating messages for authorization/block/Circle denials.
 * - Generic conflict message for Sleep Shield rejections (never exposes exact limits
 *   or quiet-window schedules to senders).
 * - Internal delivery-claiming errors and unknown PostgreSQL exceptions ALWAYS map
 *   to generic 500 INTERNAL_ERROR without exposing SQL details or identifiers.
 */
const ALARM_RPC_ERROR_MAP: Readonly<Record<string, ErrorMappingSpec>> = {
  // 401 — Auth
  UNAUTHORIZED: {
    category: "auth",
    status: 401,
    publicCode: "UNAUTHORIZED",
    publicMessage: "Authentication is required.",
  },

  // 403 — Authorization (uniform non-enumerating messages)
  ALARM_PERMISSION_DENIED: {
    category: "permission",
    status: 403,
    publicCode: "ALARM_PERMISSION_DENIED",
    publicMessage: "You are not permitted to send a remote alarm to this person.",
  },
  CIRCLE_RELATIONSHIP_REQUIRED: {
    category: "permission",
    status: 403,
    publicCode: "CIRCLE_RELATIONSHIP_REQUIRED",
    publicMessage: "You must share an active Circle to grant this permission.",
  },
  DEVICE_REVOKED_OR_INVALID: {
    category: "permission",
    status: 403,
    publicCode: "DEVICE_REVOKED_OR_INVALID",
    publicMessage: "This device is not authorized for this action.",
  },
  DEVICE_SESSION_BINDING_REQUIRED: {
    category: "permission",
    status: 403,
    publicCode: "DEVICE_SESSION_BINDING_REQUIRED",
    publicMessage: "This device session must be re-registered before continuing.",
  },
  DEVICE_NOT_AUTHORIZED_FOR_ALARM: {
    category: "permission",
    status: 403,
    publicCode: "DEVICE_NOT_AUTHORIZED_FOR_ALARM",
    publicMessage: "This device is not authorized for this alarm.",
  },
  FRESH_AUTH_REQUIRED: {
    category: "permission",
    status: 403,
    publicCode: "FRESH_AUTH_REQUIRED",
    publicMessage: "Please sign in again to complete this action.",
  },
  RE_ENROLLMENT_AUTH_INVALID: {
    category: "permission",
    status: 403,
    publicCode: "RE_ENROLLMENT_AUTH_INVALID",
    publicMessage: "This device re-enrollment authorization is invalid or expired.",
  },

  // 404 — Non-enumerating resource lookup
  ALARM_NOT_FOUND: {
    category: "not_found",
    status: 404,
    publicCode: "ALARM_NOT_FOUND",
    publicMessage: "Alarm not found.",
  },
  QUIET_WINDOW_NOT_FOUND: {
    category: "not_found",
    status: 404,
    publicCode: "QUIET_WINDOW_NOT_FOUND",
    publicMessage: "Quiet window not found.",
  },

  // 409 — State / Sleep Shield / Idempotency conflicts
  SLEEP_SHIELD_CONFLICT: {
    category: "conflict",
    status: 409,
    publicCode: "SLEEP_SHIELD_CONFLICT",
    publicMessage: "This alarm cannot be scheduled due to the recipient's availability settings.",
  },
  IDEMPOTENCY_CONFLICT: {
    category: "conflict",
    status: 409,
    publicCode: "IDEMPOTENCY_CONFLICT",
    publicMessage: "This request key was already used with different details.",
  },
  RECIPIENT_DEVICE_UNAVAILABLE: {
    category: "conflict",
    status: 409,
    publicCode: "RECIPIENT_DEVICE_UNAVAILABLE",
    publicMessage: "The recipient does not currently have an available alarm device.",
  },
  CANCEL_LOCKED: {
    category: "conflict",
    status: 409,
    publicCode: "CANCEL_LOCKED",
    publicMessage: "This alarm can no longer be cancelled by the sender.",
  },
  GRACE_WINDOW_ACTIVE: {
    category: "conflict",
    status: 409,
    publicCode: "GRACE_WINDOW_ACTIVE",
    publicMessage: "This alarm is still within its recovery window.",
  },
  ALARM_EXPIRED_FINAL: {
    category: "conflict",
    status: 409,
    publicCode: "ALARM_EXPIRED_FINAL",
    publicMessage: "This alarm has already reached its final expired state.",
  },
  CONFIRMATION_REJECTED: {
    category: "conflict",
    status: 409,
    publicCode: "CONFIRMATION_REJECTED",
    publicMessage: "This wake-up confirmation could not be accepted.",
  },
  INVALID_STATE_TRANSITION: {
    category: "conflict",
    status: 409,
    publicCode: "INVALID_STATE_TRANSITION",
    publicMessage: "This action is not valid for the alarm's current state.",
  },
  ALARM_NOT_SCHEDULED: {
    category: "conflict",
    status: 409,
    publicCode: "ALARM_NOT_SCHEDULED",
    publicMessage: "This alarm was not scheduled on this device.",
  },
  QUIET_WINDOW_LIMIT_REACHED: {
    category: "conflict",
    status: 409,
    publicCode: "QUIET_WINDOW_LIMIT_REACHED",
    publicMessage: "You have reached the maximum number of quiet windows.",
  },
  FCM_TOKEN_IN_USE: {
    category: "conflict",
    status: 409,
    publicCode: "FCM_TOKEN_IN_USE",
    publicMessage: "This push registration token is already associated with another device.",
  },

  // 400 — Request validation
  INVALID_REQUEST: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_REQUEST",
    publicMessage: "The request is invalid.",
  },
  RECURRING_NOT_SUPPORTED: {
    category: "validation",
    status: 400,
    publicCode: "RECURRING_NOT_SUPPORTED",
    publicMessage: "Recurring remote alarms are not supported yet.",
  },
  INVALID_LABEL: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_LABEL",
    publicMessage: "Alarm label must be 100 characters or fewer.",
  },
  INVALID_SCHEDULE_TIME: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_SCHEDULE_TIME",
    publicMessage: "A valid scheduled time is required.",
  },
  INVALID_TIMEZONE: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_TIMEZONE",
    publicMessage: "A valid IANA timezone identifier is required.",
  },
  ALARM_LEAD_TIME_TOO_SHORT: {
    category: "validation",
    status: 400,
    publicCode: "ALARM_LEAD_TIME_TOO_SHORT",
    publicMessage: "Alarm time must be at least 5 minutes in the future.",
  },
  INVALID_LIMIT: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_LIMIT",
    publicMessage: "The requested limit value is out of range.",
  },
  INVALID_INTERVAL: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_INTERVAL",
    publicMessage: "The requested interval value is out of range.",
  },
  INVALID_HORIZON: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_HORIZON",
    publicMessage: "The requested scheduling horizon is out of range.",
  },
  INVALID_CONFIRMATION_METHOD: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_CONFIRMATION_METHOD",
    publicMessage: "Unsupported wake-up confirmation method.",
  },
  INVALID_FOLLOW_UP_DELAY: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_FOLLOW_UP_DELAY",
    publicMessage: "Follow-up delay must be between 1 and 60 minutes.",
  },
  INVALID_QUIET_WINDOW: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_QUIET_WINDOW",
    publicMessage: "Quiet window start and end times must differ.",
  },
  INVALID_QUIET_WINDOW_DAYS: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_QUIET_WINDOW_DAYS",
    publicMessage: "Select at least one valid day of the week.",
  },
  INVALID_QUIET_WINDOW_LABEL: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_QUIET_WINDOW_LABEL",
    publicMessage: "Quiet window label must be 60 characters or fewer.",
  },
  INVALID_PERMISSION_TARGET: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_PERMISSION_TARGET",
    publicMessage: "Choose another valid user.",
  },
  EXACT_ALARM_REQUIRED: {
    category: "validation",
    status: 400,
    publicCode: "EXACT_ALARM_REQUIRED",
    publicMessage: "Exact alarm permission is required to confirm scheduling.",
  },
  INVALID_FAILURE_REASON: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_FAILURE_REASON",
    publicMessage: "Unsupported scheduling failure reason.",
  },
  INVALID_EVENT_TYPE: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_EVENT_TYPE",
    publicMessage: "Unsupported alarm event type.",
  },
  INVALID_UNCONFIRMED_REASON: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_UNCONFIRMED_REASON",
    publicMessage: "Unsupported unconfirmed reason.",
  },
  INVALID_TIMESTAMP: {
    category: "validation",
    status: 400,
    publicCode: "INVALID_TIMESTAMP",
    publicMessage: "The provided timestamp is outside the valid range.",
  },
  TOO_MANY_ALARM_IDS: {
    category: "validation",
    status: 400,
    publicCode: "TOO_MANY_ALARM_IDS",
    publicMessage: "Too many alarm IDs provided in a single reconciliation request.",
  },

  // 429 — Rate limiting (if surfaced via error mapper)
  RATE_LIMITED: {
    category: "rate_limit",
    status: 429,
    publicCode: "RATE_LIMITED",
    publicMessage: "Too many requests. Please wait a moment and try again.",
  },
};

/**
 * Known internal-only SQL errors (Migration 004 delivery claiming / internal invariants).
 * Always mapped to generic 500 PUBLIC response while keeping internalCode for server logs.
 */
const INTERNAL_SQL_CODES: ReadonlySet<string> = new Set([
  "DELIVERY_DEDUP_MISMATCH",
  "DELIVERY_CLAIM_CONFLICT",
  "MOCK_DELIVERY_CANNOT_BE_MARKED_SENT",
  "LIVE_DELIVERY_CANNOT_BE_MARKED_MOCK_SENT",
  "DELIVERY_NOT_FOUND",
  "DEVICE_NOT_FOUND",
  "INVALID_ALARM_ID",
  "INVALID_DEVICE_ID",
  "INVALID_DELIVERY_ID",
  "INVALID_DELIVERY_TYPE",
  "INVALID_DELIVERY_STATUS",
  "INVALID_DELIVERY_MODE",
  "INVALID_DEDUP_KEY",
  "INVALID_CLAIM_TOKEN",
  "INVALID_LEASE_SECONDS",
  "INVALID_MAX_ATTEMPTS",
  "INVALID_FINALIZE_ARGUMENTS",
  "ALARM_IMMUTABLE_COLUMN_MODIFIED",
  "ALARM_PHYSICAL_DELETE_FORBIDDEN",
]);

const SENSITIVE_KEY_NAMES: ReadonlySet<string> = new Set([
  "fcm_token",
  "target_fcm_token",
  "target_fcm_token_hash",
  "re_enrollment_token",
  "auth_token_hash",
  "private_key",
  "access_token",
  "client_email",
  "service_role_key",
  "authorization",
  "claim_token",
  "raw_token",
  "token_hash",
]);

function extractCandidateCode(err: unknown): string | null {
  if (typeof err === "string") {
    return err.trim() || null;
  }
  if (err && typeof err === "object") {
    const rec = err as Record<string, unknown>;
    if (typeof rec.message === "string" && rec.message.trim().length > 0) {
      return rec.message.trim();
    }
    if (typeof rec.code === "string" && rec.code.trim().length > 0) {
      return rec.code.trim();
    }
  }
  return null;
}

/**
 * Deterministically maps an RPC error or exception to a safe public error descriptor.
 * Keeps `internalCode` strictly separate from public HTTP messages.
 */
export function mapAlarmRpcError(err: unknown): MappedAlarmError {
  const raw = extractCandidateCode(err);
  if (raw && Object.prototype.hasOwnProperty.call(ALARM_RPC_ERROR_MAP, raw)) {
    const spec = ALARM_RPC_ERROR_MAP[raw];
    return {
      ...spec,
      internalCode: raw,
    };
  }
  if (raw && INTERNAL_SQL_CODES.has(raw)) {
    return {
      ...INTERNAL_FALLBACK,
      internalCode: raw,
    };
  }
  return {
    ...INTERNAL_FALLBACK,
    internalCode: "UNKNOWN_ERROR",
  };
}

/**
 * Converts an RPC error or exception into a safe, non-leaking HTTP JSON Response.
 * Never includes `internalCode`, SQL messages, stack traces, or tokens in the body.
 */
export function toAlarmErrorResponse(
  err: unknown,
  extraHeaders: Record<string, string> = {},
): Response {
  const mapped = mapAlarmRpcError(err);
  return errorResponse(mapped.status, mapped.publicCode, mapped.publicMessage, extraHeaders);
}

/**
 * Recursively strips all internal `_*` fields and sensitive keys (tokens, secrets,
 * signing credentials, claim tokens) from HTTP-facing response objects without
 * mutating the input value.
 */
export function sanitizePublicObject<T>(value: T): T {
  if (value === null || value === undefined) {
    return value;
  }
  if (Array.isArray(value)) {
    return value.map((item) => sanitizePublicObject(item)) as unknown as T;
  }
  if (typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [key, val] of Object.entries(value as Record<string, unknown>)) {
      if (key.startsWith("_")) continue;
      if (SENSITIVE_KEY_NAMES.has(key.toLowerCase())) continue;
      out[key] = sanitizePublicObject(val);
    }
    return out as T;
  }
  return value;
}

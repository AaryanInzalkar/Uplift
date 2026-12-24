import { writeAuditEvent, type AuditEventInput } from "../_shared/audit.ts";
import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import {
  createSupabaseDeliveryDbAdapter,
  dispatchPendingTriggerCancelHints,
  resolveFcmConfig,
  type DispatchDependencies,
} from "../_shared/fcm.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { isValidUuid } from "../_shared/storage-url.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

/**
 * Uplift Stage 6 — Subphase 2.D: `user-safety` Edge Function
 *
 * SECURITY & PRIVACY GUARANTEES:
 * - Actor identity is derived exclusively from the verified Supabase JWT (`auth.user.id`).
 *   Any caller-supplied `actor_user_id`, `blocker_user_id`, `muter_user_id`, or `user_id`
 *   is ignored.
 * - Stealth-block privacy: `get_state` exposes ONLY the caller's own block/mute rows
 *   toward `target_user_id`, never whether the target blocked or muted the caller.
 * - Block atomicity: PostgreSQL trigger `on_user_block_revoke_remote_alarms`
 *   (`AFTER INSERT ON public.user_blocks`) is the authority for mutual permission
 *   revocation and bidirectional `pending_device`/`scheduled` -> `cancel_requested`
 *   transitions. On duplicate `block`, `ON CONFLICT DO NOTHING` skips insertion,
 *   so the trigger does not re-fire and no duplicate audit row is emitted.
 * - Post-commit FCM hints: best-effort `dispatchPendingTriggerCancelHints` runs
 *   outside any DB transaction/lock using Migration 004 delivery claiming. It NEVER
 *   fails or rolls back a committed block, NEVER calls `revoke_device_registration`,
 *   and NEVER mutates `public.devices`.
 * - Response privacy: `block` returns only `{ blocked: true, target_user_id }` —
 *   never affected alarm counts, delivery IDs, FCM tokens, or peer device details.
 *
 * DEFERRED PHASE 7 NOTE (Option B):
 * - `_shared/fcm.ts` `dispatchPendingTriggerCancelHints` and the 2.B Edge Functions
 *   do not yet emit `fcm_token_revocation_recommended` audit events; integrating
 *   that Option B audit callback uniformly across 2.A/2.B/2.D is a mandatory task
 *   before Phase 7 live FCM activation.
 *
 * FUTURE PRODUCT REQUIREMENT (NOT IMPLEMENTED IN 2.D):
 * - Sleep Shield master toggle (`remote_alarms_enabled = FALSE`) will be updated
 *   later so disabling remote alarms blocks new requests, prevents `pending_device`
 *   from becoming scheduled, transitions existing `scheduled` alarms to
 *   `cancel_requested` (requiring device acknowledgement), and never resurrects
 *   cancelled alarms when re-enabled.
 */

const MAX_BODY_BYTES = 16_384;
const textEncoder = new TextEncoder();

export type AuditWriterFn = (
  serviceClient: ReturnType<typeof createServiceClient>,
  event: AuditEventInput,
) => Promise<void>;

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

export async function writeSafetyAuditBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  event: AuditEventInput,
  auditFn: AuditWriterFn = writeAuditEvent,
): Promise<boolean> {
  try {
    await auditFn(serviceClient, event);
    return true;
  } catch (auditErr) {
    console.error("user_safety_audit_error", {
      name: auditErr instanceof Error ? auditErr.name : "unknown",
    });
    return false;
  }
}

export async function dispatchBlockCancelHintsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  actorUserId: string,
  targetUserId: string,
  depsOverride?: DispatchDependencies,
): Promise<{ attempted: number; dispatched: number; failed: number } | null> {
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
    return await dispatchPendingTriggerCancelHints(
      serviceClient,
      [actorUserId, targetUserId],
      deps,
    );
  } catch (dispatchErr) {
    console.error("user_safety_cancel_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
    return null;
  }
}

export async function handleUserSafetyRequest(req: Request): Promise<Response> {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST") {
    return methodNotAllowed();
  }

  try {
    const auth = await requireAuthenticatedUser(req);
    if (!auth.user) return auth.errorResponse;
    // Derive actor identity exclusively from verified JWT.
    const actorUserId = auth.user.id;

    const parsed = await parseJsonBody(req);
    if (!parsed.ok) return parsed.response;
    const body = parsed.body;

    const action = typeof body.action === "string" ? body.action.trim().toLowerCase() : "";
    if (!action) {
      return errorResponse(400, "INVALID_ACTION", "An action field is required.");
    }

    const serviceClient = createServiceClient();
    const isRead = action === "get_state";
    const rateLimited = await enforceRateLimit(
      serviceClient,
      isRead ? `user_safety_read:${actorUserId}` : `user_safety_mutate:${actorUserId}`,
      60,
      isRead ? 60 : 30,
    );
    if (rateLimited) return rateLimited;

    const rawTarget = body.target_user_id;
    if (!isValidUuid(rawTarget)) {
      return errorResponse(400, "INVALID_REQUEST", "target_user_id must be a valid UUID.");
    }
    const targetUserId = rawTarget.trim().toLowerCase();
    if (targetUserId === actorUserId.toLowerCase()) {
      return errorResponse(400, "INVALID_REQUEST", "You cannot perform this action on your own account.");
    }

    // ------------------------------------------------------------------
    // 1. GET_STATE (stealth-block privacy: caller's own rows only)
    // ------------------------------------------------------------------
    if (action === "get_state") {
      const [blockRes, muteRes] = await Promise.all([
        serviceClient
          .from("user_blocks")
          .select("blocked_user_id")
          .eq("blocker_user_id", actorUserId)
          .eq("blocked_user_id", targetUserId)
          .maybeSingle(),
        serviceClient
          .from("user_mutes")
          .select("muted_user_id")
          .eq("muter_user_id", actorUserId)
          .eq("muted_user_id", targetUserId)
          .maybeSingle(),
      ]);

      if (blockRes.error || muteRes.error) {
        console.error("user_safety_get_state_error", {
          blockCode: blockRes.error?.code,
          muteCode: muteRes.error?.code,
        });
        return internalError();
      }

      return jsonResponse({
        target_user_id: targetUserId,
        is_blocked: Boolean(blockRes.data),
        is_muted: Boolean(muteRes.data),
      });
    }

    // ------------------------------------------------------------------
    // 2. BLOCK (idempotent insert -> atomic DB trigger -> best-effort cancel hints)
    // ------------------------------------------------------------------
    if (action === "block") {
      const { data, error } = await serviceClient
        .from("user_blocks")
        .upsert(
          {
            blocker_user_id: actorUserId,
            blocked_user_id: targetUserId,
          },
          {
            onConflict: "blocker_user_id,blocked_user_id",
            ignoreDuplicates: true,
          },
        )
        .select("blocked_user_id");

      if (error) {
        if (error.code === "23503") {
          return errorResponse(404, "USER_NOT_FOUND", "User not found.");
        }
        console.error("user_safety_block_error", { code: error.code });
        return internalError();
      }

      const insertedNew = Array.isArray(data) && data.length > 0;
      if (insertedNew) {
        await dispatchBlockCancelHintsBestEffort(serviceClient, actorUserId, targetUserId);
        await writeSafetyAuditBestEffort(serviceClient, {
          actorUserId,
          targetUserId,
          action: "user_blocked",
          entityType: "user_block",
          entityId: targetUserId,
          metadata: {},
        });
      }

      return jsonResponse({
        blocked: true,
        target_user_id: targetUserId,
      });
    }

    // ------------------------------------------------------------------
    // 3. UNBLOCK (idempotent; NEVER resurrects revoked permissions or alarms)
    // ------------------------------------------------------------------
    if (action === "unblock") {
      const { data, error } = await serviceClient
        .from("user_blocks")
        .delete()
        .eq("blocker_user_id", actorUserId)
        .eq("blocked_user_id", targetUserId)
        .select("blocked_user_id");

      if (error) {
        console.error("user_safety_unblock_error", { code: error.code });
        return internalError();
      }

      const deletedRow = Array.isArray(data) && data.length > 0;
      if (deletedRow) {
        await writeSafetyAuditBestEffort(serviceClient, {
          actorUserId,
          targetUserId,
          action: "user_unblocked",
          entityType: "user_block",
          entityId: targetUserId,
          metadata: {},
        });
      }

      return jsonResponse({
        blocked: false,
        target_user_id: targetUserId,
      });
    }

    // ------------------------------------------------------------------
    // 4. MUTE (idempotent; isolated from remote alarms & permissions)
    // ------------------------------------------------------------------
    if (action === "mute") {
      const { data, error } = await serviceClient
        .from("user_mutes")
        .upsert(
          {
            muter_user_id: actorUserId,
            muted_user_id: targetUserId,
          },
          {
            onConflict: "muter_user_id,muted_user_id",
            ignoreDuplicates: true,
          },
        )
        .select("muted_user_id");

      if (error) {
        if (error.code === "23503") {
          return errorResponse(404, "USER_NOT_FOUND", "User not found.");
        }
        console.error("user_safety_mute_error", { code: error.code });
        return internalError();
      }

      const insertedNew = Array.isArray(data) && data.length > 0;
      if (insertedNew) {
        await writeSafetyAuditBestEffort(serviceClient, {
          actorUserId,
          targetUserId,
          action: "user_muted",
          entityType: "user_mute",
          entityId: targetUserId,
          metadata: {},
        });
      }

      return jsonResponse({
        muted: true,
        target_user_id: targetUserId,
      });
    }

    // ------------------------------------------------------------------
    // 5. UNMUTE (idempotent; isolated from remote alarms & permissions)
    // ------------------------------------------------------------------
    if (action === "unmute") {
      const { data, error } = await serviceClient
        .from("user_mutes")
        .delete()
        .eq("muter_user_id", actorUserId)
        .eq("muted_user_id", targetUserId)
        .select("muted_user_id");

      if (error) {
        console.error("user_safety_unmute_error", { code: error.code });
        return internalError();
      }

      const deletedRow = Array.isArray(data) && data.length > 0;
      if (deletedRow) {
        await writeSafetyAuditBestEffort(serviceClient, {
          actorUserId,
          targetUserId,
          action: "user_unmuted",
          entityType: "user_mute",
          entityId: targetUserId,
          metadata: {},
        });
      }

      return jsonResponse({
        muted: false,
        target_user_id: targetUserId,
      });
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported user-safety action.");
  } catch (err) {
    console.error("user_safety_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
}

if (!Deno.env.get("UPLIFT_TEST_NO_SERVE")) {
  Deno.serve(handleUserSafetyRequest);
}

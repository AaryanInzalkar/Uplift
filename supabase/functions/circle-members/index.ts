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
 * Post-commit best-effort FCM cancellation-hint hook for Stage 6 remote alarms
 * transitioned to `cancel_requested` by `on_circle_member_deleted_check_alarm_permissions`.
 * Never throws, never rolls back committed membership changes, never mutates `devices`,
 * and never logs user/device identifiers.
 *
 * DEFERRED PHASE 7 NOTE (Option B):
 * `dispatchPendingTriggerCancelHints` does not yet emit `fcm_token_revocation_recommended`
 * audit events; integrate uniformly before Phase 7 live FCM activation.
 */
export async function dispatchCircleMemberCancelHintsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  affectedUserId: string,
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
      [affectedUserId],
      deps,
    );
  } catch (dispatchErr) {
    console.error("circle_members_cancel_hint_error", {
      name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
    });
    return null;
  }
}

function mapMemberRpcError(message: string): Response | null {
  switch (message) {
    case "CIRCLE_UNAVAILABLE":
      return errorResponse(404, "CIRCLE_UNAVAILABLE", "This Circle is no longer available.");
    case "MEMBER_NOT_FOUND":
      return errorResponse(404, "MEMBER_NOT_FOUND", "That member is no longer in this Circle.");
    case "INSUFFICIENT_ROLE":
      return errorResponse(403, "INSUFFICIENT_ROLE", "You do not have permission for this action.");
    case "INVALID_ROLE":
      return errorResponse(400, "INVALID_ROLE", "Invalid role specified.");
    case "INVALID_OWNER_TARGET":
      return errorResponse(400, "INVALID_OWNER_TARGET", "Choose another active member as the new owner.");
    case "OWNER_TRANSFER_REQUIRED":
      return errorResponse(
        409,
        "OWNER_TRANSFER_REQUIRED",
        "Transfer ownership to another member before leaving this Circle.",
      );
    case "SOLE_OWNER_MUST_DELETE":
      return errorResponse(
        409,
        "SOLE_OWNER_MUST_DELETE",
        "You are the only member left. Delete the Circle instead of leaving.",
      );
    default:
      return null;
  }
}

export async function handleCircleMembersRequest(req: Request): Promise<Response> {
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
      `circle_members:${auth.user.id}`,
      3600,
      60,
    );
    if (rateLimited) return rateLimited;

    let body: Record<string, unknown>;
    try {
      const parsed = await req.json();
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return errorResponse(400, "INVALID_JSON", "Invalid request payload.");
      }
      body = parsed as Record<string, unknown>;
    } catch {
      return errorResponse(400, "INVALID_JSON", "Invalid request payload.");
    }

    const action = typeof body.action === "string" ? body.action.trim() : "";
    const circleId = body.circle_id;
    if (!isValidUuid(circleId)) {
      return errorResponse(400, "INVALID_CIRCLE_ID", "A valid Circle ID is required.");
    }

    if (action === "update_role") {
      const targetUserId = body.target_user_id;
      const newRole = typeof body.role === "string" ? body.role.trim().toLowerCase() : "";
      if (!isValidUuid(targetUserId)) {
        return errorResponse(400, "INVALID_USER_ID", "A valid member ID is required.");
      }
      if (newRole !== "admin" && newRole !== "member") {
        return errorResponse(400, "INVALID_ROLE", "Role must be admin or member.");
      }

      const { error } = await serviceClient.rpc("update_circle_member_role_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_target_user_id: targetUserId,
        p_new_role: newRole,
      });
      if (error) {
        const mapped = mapMemberRpcError(error.message);
        if (mapped) return mapped;
        console.error("update_circle_member_role_error", { code: error.code });
        return internalError();
      }
      return jsonResponse({ updated: true, role: newRole });
    }

    if (action === "transfer_ownership") {
      const newOwnerId = body.new_owner_id;
      if (!isValidUuid(newOwnerId)) {
        return errorResponse(400, "INVALID_USER_ID", "A valid member ID is required.");
      }

      const { error } = await serviceClient.rpc("transfer_circle_ownership_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_new_owner_id: newOwnerId,
      });
      if (error) {
        const mapped = mapMemberRpcError(error.message);
        if (mapped) return mapped;
        console.error("transfer_circle_ownership_error", { code: error.code });
        return internalError();
      }
      return jsonResponse({ transferred: true, new_owner_id: newOwnerId });
    }

    if (action === "remove_member") {
      const targetUserId = body.target_user_id;
      if (!isValidUuid(targetUserId)) {
        return errorResponse(400, "INVALID_USER_ID", "A valid member ID is required.");
      }

      const { error } = await serviceClient.rpc("remove_or_leave_circle_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_target_user_id: targetUserId,
      });
      if (error) {
        const mapped = mapMemberRpcError(error.message);
        if (mapped) return mapped;
        console.error("remove_circle_member_error", { code: error.code });
        return internalError();
      }
      await dispatchCircleMemberCancelHintsBestEffort(serviceClient, targetUserId);
      return jsonResponse({ removed: true, user_id: targetUserId });
    }

    if (action === "leave") {
      const { error } = await serviceClient.rpc("remove_or_leave_circle_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_target_user_id: auth.user.id,
      });
      if (error) {
        const mapped = mapMemberRpcError(error.message);
        if (mapped) return mapped;
        console.error("leave_circle_error", { code: error.code });
        return internalError();
      }
      await dispatchCircleMemberCancelHintsBestEffort(serviceClient, auth.user.id);
      return jsonResponse({ left: true, circle_id: circleId });
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported circle-members action.");
  } catch (err) {
    console.error("circle_members_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
}

if (!Deno.env.get("UPLIFT_TEST_NO_SERVE")) {
  Deno.serve(handleCircleMembersRequest);
}

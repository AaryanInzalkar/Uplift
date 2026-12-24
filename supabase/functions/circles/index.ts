import { writeAuditEvent } from "../_shared/audit.ts";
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

const CIRCLE_IMAGES_BUCKET = "circle-images";
const MAX_OWNED_CIRCLES = 10;
const MAX_MEMBERSHIPS = 20;
export const CIRCLE_DELETE_CANCEL_BATCH_SIZE = 20;

/**
 * Best-effort pre-delete member snapshot for post-commit FCM cancel hints.
 *
 * CONCURRENT-JOINER RACE (KNOWN LIMITATION — DO NOT CHANGE `delete_circle_tx` IN 2.D):
 * A user joining immediately before `delete_circle_tx` locks the Circle row may be
 * absent from this snapshot. The PostgreSQL trigger remains authoritative for atomic
 * permission revocation and `cancel_requested` transitions; subsequent authoritative
 * `reconcile_pending` discovers cancellations for any device missed by the snapshot.
 * Never claims FCM delivery is guaranteed, and never logs member UUIDs.
 *
 * DEFERRED PHASE 7 NOTE (Option B):
 * `dispatchPendingTriggerCancelHints` does not yet emit `fcm_token_revocation_recommended`
 * audit events; integrate uniformly before Phase 7 live FCM activation.
 */
export async function snapshotCircleMemberIdsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  circleId: string,
): Promise<string[]> {
  try {
    const { data, error } = await serviceClient
      .from("circle_members")
      .select("user_id")
      .eq("circle_id", circleId);
    if (error || !Array.isArray(data)) {
      console.error("circle_delete_snapshot_error", { code: error?.code ?? "unknown" });
      return [];
    }
    return data
      .map((row) => (typeof row.user_id === "string" ? row.user_id : ""))
      .filter((id) => isValidUuid(id));
  } catch (snapshotErr) {
    console.error("circle_delete_snapshot_error", {
      name: snapshotErr instanceof Error ? snapshotErr.name : "unknown",
    });
    return [];
  }
}

export async function dispatchCircleDeleteCancelHintsBestEffort(
  serviceClient: ReturnType<typeof createServiceClient>,
  affectedUserIds: readonly string[],
  depsOverride?: DispatchDependencies,
  batchSize = CIRCLE_DELETE_CANCEL_BATCH_SIZE,
): Promise<{ batches: number; attempted: number; dispatched: number; failed: number } | null> {
  const uniqueIds = [
    ...new Set(
      affectedUserIds
        .filter((id) => isValidUuid(id))
        .map((id) => id.trim().toLowerCase()),
    ),
  ];
  if (uniqueIds.length === 0) return null;

  const deps: DispatchDependencies | null = depsOverride ?? (() => {
    const fcmConfig = resolveFcmConfig();
    if (!fcmConfig.ok) return null;
    return {
      config: fcmConfig,
      db: createSupabaseDeliveryDbAdapter(serviceClient),
    };
  })();
  if (!deps || !deps.config.ok) return null;

  const safeBatchSize = Math.max(1, Math.min(20, Math.floor(batchSize)));
  let batches = 0;
  let attempted = 0;
  let dispatched = 0;
  let failed = 0;

  for (let i = 0; i < uniqueIds.length; i += safeBatchSize) {
    const chunk = uniqueIds.slice(i, i + safeBatchSize);
    batches++;
    try {
      const res = await dispatchPendingTriggerCancelHints(serviceClient, chunk, deps);
      attempted += res.attempted;
      dispatched += res.dispatched;
      failed += res.failed;
    } catch (dispatchErr) {
      console.error("circles_delete_cancel_hint_error", {
        name: dispatchErr instanceof Error ? dispatchErr.name : "unknown",
      });
    }
  }

  return { batches, attempted, dispatched, failed };
}

function mapCircleRpcError(message: string): Response | null {
  switch (message) {
    case "INVALID_CIRCLE_NAME":
      return errorResponse(400, "INVALID_CIRCLE_NAME", "Circle name must be between 2 and 60 characters.");
    case "INVALID_CIRCLE_DESCRIPTION":
      return errorResponse(400, "INVALID_CIRCLE_DESCRIPTION", "Description must be 240 characters or fewer.");
    case "INVALID_IDEMPOTENCY_KEY":
      return errorResponse(400, "INVALID_IDEMPOTENCY_KEY", "A valid idempotency key is required.");
    case "CIRCLE_LIMIT_REACHED":
      return errorResponse(409, "CIRCLE_LIMIT_REACHED", "You have reached the maximum number of Circles.");
    case "CIRCLE_UNAVAILABLE":
      return errorResponse(404, "CIRCLE_UNAVAILABLE", "This Circle is no longer available.");
    case "INSUFFICIENT_ROLE":
      return errorResponse(403, "INSUFFICIENT_ROLE", "You do not have permission for this action.");
    case "CIRCLE_CONFLICT":
      return errorResponse(409, "CIRCLE_CONFLICT", "This Circle was updated elsewhere. Reload and try again.");
    default:
      return null;
  }
}

async function readJsonBody(req: Request): Promise<Record<string, unknown> | null> {
  try {
    const parsed = await req.json();
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return null;
    return parsed as Record<string, unknown>;
  } catch {
    return null;
  }
}

export async function handleCirclesRequest(req: Request): Promise<Response> {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST" && req.method !== "PATCH" && req.method !== "DELETE") {
    return methodNotAllowed();
  }

  try {
    const auth = await requireAuthenticatedUser(req);
    if (!auth.user) return auth.errorResponse;

    const serviceClient = createServiceClient();

    if (req.method === "POST") {
      const rateLimited = await enforceRateLimit(
        serviceClient,
        `circles_create:${auth.user.id}`,
        3600,
        10,
      );
      if (rateLimited) return rateLimited;

      const body = await readJsonBody(req);
      if (!body) {
        return errorResponse(400, "INVALID_JSON", "Invalid request payload.");
      }

      const name = typeof body.name === "string" ? body.name.trim() : "";
      const description = typeof body.description === "string" ? body.description.trim() : null;
      const idempotencyKey =
        typeof body.idempotency_key === "string" ? body.idempotency_key.trim() : "";

      if (name.length < 2 || name.length > 60) {
        return errorResponse(400, "INVALID_CIRCLE_NAME", "Circle name must be between 2 and 60 characters.");
      }
      if (description && description.length > 240) {
        return errorResponse(400, "INVALID_CIRCLE_DESCRIPTION", "Description must be 240 characters or fewer.");
      }
      if (idempotencyKey.length < 8 || idempotencyKey.length > 128) {
        return errorResponse(400, "INVALID_IDEMPOTENCY_KEY", "A valid idempotency key is required.");
      }

      const { data, error } = await serviceClient.rpc("create_circle_tx", {
        p_owner_id: auth.user.id,
        p_name: name,
        p_description: description || null,
        p_idempotency_key: idempotencyKey,
        p_max_owned: MAX_OWNED_CIRCLES,
        p_max_memberships: MAX_MEMBERSHIPS,
      });

      if (error) {
        const mapped = mapCircleRpcError(error.message);
        if (mapped) return mapped;
        console.error("create_circle_rpc_error", { code: error.code });
        return internalError();
      }

      return jsonResponse({ circle: data }, 201);
    }

    const rateLimited = await enforceRateLimit(
      serviceClient,
      `circles_mutate:${auth.user.id}`,
      3600,
      30,
    );
    if (rateLimited) return rateLimited;

    if (req.method === "PATCH") {
      const body = await readJsonBody(req);
      if (!body) {
        return errorResponse(400, "INVALID_JSON", "Invalid request payload.");
      }

      const circleId = body.circle_id;
      if (!isValidUuid(circleId)) {
        return errorResponse(400, "INVALID_CIRCLE_ID", "A valid Circle ID is required.");
      }
      const name = typeof body.name === "string" ? body.name.trim() : "";
      const description = typeof body.description === "string" ? body.description.trim() : null;
      const expectedUpdatedAt =
        typeof body.expected_updated_at === "string" && body.expected_updated_at.trim().length > 0
          ? body.expected_updated_at.trim()
          : null;

      if (expectedUpdatedAt && Number.isNaN(Date.parse(expectedUpdatedAt))) {
        return errorResponse(400, "INVALID_TIMESTAMP", "Invalid concurrency timestamp.");
      }

      const { data, error } = await serviceClient.rpc("update_circle_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_name: name,
        p_description: description || null,
        p_expected_updated_at: expectedUpdatedAt,
      });

      if (error) {
        const mapped = mapCircleRpcError(error.message);
        if (mapped) return mapped;
        console.error("update_circle_rpc_error", { code: error.code });
        return internalError();
      }

      return jsonResponse({ circle: data });
    }

    // DELETE
    const url = new URL(req.url);
    const body = await readJsonBody(req);
    const circleId = url.searchParams.get("circle_id") ?? body?.circle_id;
    if (!isValidUuid(circleId)) {
      return errorResponse(400, "INVALID_CIRCLE_ID", "A valid Circle ID is required.");
    }

    // Best-effort pre-delete snapshot (failure never blocks Circle deletion).
    const preDeleteMemberIds = await snapshotCircleMemberIdsBestEffort(serviceClient, circleId);

    const { data: deletedImagePath, error } = await serviceClient.rpc("delete_circle_tx", {
      p_circle_id: circleId,
      p_actor_id: auth.user.id,
    });

    if (error) {
      const mapped = mapCircleRpcError(error.message);
      if (mapped) return mapped;
      console.error("delete_circle_rpc_error", { code: error.code });
      return internalError();
    }

    // Post-commit best-effort FCM cancel hints run immediately and independently of storage cleanup.
    await dispatchCircleDeleteCancelHintsBestEffort(
      serviceClient,
      [auth.user.id, ...preDeleteMemberIds],
    );

    if (typeof deletedImagePath === "string" && deletedImagePath.length > 0) {
      try {
        const { error: removeError } = await serviceClient.storage
          .from(CIRCLE_IMAGES_BUCKET)
          .remove([deletedImagePath]);
        if (removeError) {
          await writeAuditEvent(serviceClient, {
            actorUserId: auth.user.id,
            action: "storage_orphan_cleanup_pending",
            entityType: "circle_image",
            entityId: circleId,
            metadata: { bucket: CIRCLE_IMAGES_BUCKET },
          });
        }
      } catch (storageErr) {
        console.error("circle_delete_storage_cleanup_error", {
          name: storageErr instanceof Error ? storageErr.name : "unknown",
        });
      }
    }

    return jsonResponse({ deleted: true, circle_id: circleId });
  } catch (err) {
    console.error("circles_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
}

if (!Deno.env.get("UPLIFT_TEST_NO_SERVE")) {
  Deno.serve(handleCirclesRequest);
}

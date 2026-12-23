import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { isValidUuid } from "../_shared/storage-url.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

const MAX_ACTIVE_INVITES = 5;
const MAX_MEMBERS_PER_CIRCLE = 25;
const MAX_MEMBERSHIPS_PER_USER = 20;
const ALLOWED_EXPIRY_DAYS = new Set([1, 7, 30]);
const ALLOWED_MAX_USES = new Set([1, 5, 10, 25]);
const TOKEN_REGEX = /^[A-Za-z0-9_-]{16,64}$/;

function generateHighEntropyToken(): string {
  const bytes = new Uint8Array(16); // 128 bits entropy -> 22 base64url chars
  crypto.getRandomValues(bytes);
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

async function sha256Hex(input: string): Promise<string> {
  const data = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function mapInviteRpcError(message: string): Response | null {
  switch (message) {
    case "CIRCLE_UNAVAILABLE":
      return errorResponse(404, "CIRCLE_UNAVAILABLE", "This Circle is no longer available.");
    case "INSUFFICIENT_ROLE":
      return errorResponse(403, "INSUFFICIENT_ROLE", "You do not have permission for this action.");
    case "ACTIVE_INVITE_LIMIT_REACHED":
      return errorResponse(
        409,
        "ACTIVE_INVITE_LIMIT_REACHED",
        "This Circle already has the maximum number of active invites. Revoke one first.",
      );
    case "INVITE_INVALID":
      return errorResponse(404, "INVITE_INVALID", "This invite link or code is invalid.");
    case "INVITE_EXPIRED":
      return errorResponse(410, "INVITE_EXPIRED", "This invite link has expired.");
    case "INVITE_EXHAUSTED":
      return errorResponse(409, "INVITE_EXHAUSTED", "This invite link has reached its usage limit.");
    case "ALREADY_MEMBER":
      return errorResponse(409, "ALREADY_MEMBER", "You are already a member of this Circle.");
    case "MEMBER_LIMIT_REACHED":
      return errorResponse(409, "MEMBER_LIMIT_REACHED", "This Circle is currently full.");
    case "CIRCLE_LIMIT_REACHED":
      return errorResponse(409, "CIRCLE_LIMIT_REACHED", "You have reached the maximum number of Circles.");
    default:
      return null;
  }
}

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

    if (action === "create") {
      const rateLimited = await enforceRateLimit(
        serviceClient,
        `circle_invites_create:${auth.user.id}`,
        3600,
        20,
      );
      if (rateLimited) return rateLimited;

      const circleId = body.circle_id;
      if (!isValidUuid(circleId)) {
        return errorResponse(400, "INVALID_CIRCLE_ID", "A valid Circle ID is required.");
      }

      const expiryDays = typeof body.expiry_days === "number" ? body.expiry_days : 7;
      const maxUses = typeof body.max_uses === "number" ? body.max_uses : 10;
      const revokeExisting = body.revoke_existing === true;

      if (!ALLOWED_EXPIRY_DAYS.has(expiryDays)) {
        return errorResponse(400, "INVALID_INVITE_EXPIRY", "Choose 1, 7, or 30 days expiry.");
      }
      if (!ALLOWED_MAX_USES.has(maxUses)) {
        return errorResponse(400, "INVALID_INVITE_MAX_USES", "Choose 1, 5, 10, or 25 max uses.");
      }

      const rawToken = generateHighEntropyToken();
      const tokenHash = await sha256Hex(rawToken);
      const expiresAt = new Date(Date.now() + expiryDays * 24 * 60 * 60 * 1000).toISOString();

      const { data, error } = await serviceClient.rpc("create_circle_invite_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_token_hash: tokenHash,
        p_expires_at: expiresAt,
        p_max_uses: maxUses,
        p_max_active_invites: MAX_ACTIVE_INVITES,
        p_revoke_existing: revokeExisting,
      });

      if (error) {
        const mapped = mapInviteRpcError(error.message);
        if (mapped) return mapped;
        console.error("create_circle_invite_error", { code: error.code });
        return internalError();
      }

      return jsonResponse(
        {
          invite: data,
          raw_token: rawToken,
          invite_url: `uplift://circles/join?token=${rawToken}`,
        },
        201,
      );
    }

    if (action === "revoke") {
      const rateLimited = await enforceRateLimit(
        serviceClient,
        `circle_invites_create:${auth.user.id}`,
        3600,
        20,
      );
      if (rateLimited) return rateLimited;

      const circleId = body.circle_id;
      const inviteId = body.invite_id;
      if (!isValidUuid(circleId) || !isValidUuid(inviteId)) {
        return errorResponse(400, "INVALID_INVITE_ID", "Valid Circle and Invite IDs are required.");
      }

      const { error } = await serviceClient.rpc("revoke_circle_invite_tx", {
        p_circle_id: circleId,
        p_actor_id: auth.user.id,
        p_invite_id: inviteId,
      });

      if (error) {
        const mapped = mapInviteRpcError(error.message);
        if (mapped) return mapped;
        console.error("revoke_circle_invite_error", { code: error.code });
        return internalError();
      }

      return jsonResponse({ revoked: true, invite_id: inviteId });
    }

    if (action === "preview" || action === "accept") {
      // Tight rate limit prevents brute-forcing invite tokens.
      const rateLimited = await enforceRateLimit(
        serviceClient,
        `circle_invites_redeem:${auth.user.id}`,
        900,
        15,
      );
      if (rateLimited) return rateLimited;

      const rawToken = typeof body.token === "string" ? body.token.trim() : "";
      if (!TOKEN_REGEX.test(rawToken)) {
        return errorResponse(404, "INVITE_INVALID", "This invite link or code is invalid.");
      }
      const tokenHash = await sha256Hex(rawToken);

      if (action === "preview") {
        const { data, error } = await serviceClient.rpc("preview_circle_invite_tx", {
          p_user_id: auth.user.id,
          p_token_hash: tokenHash,
        });

        if (error) {
          console.error("preview_circle_invite_error", { code: error.code });
          return internalError();
        }

        const payload = data as Record<string, unknown>;
        const status = payload?.status;
        if (status === "expired") {
          return errorResponse(410, "INVITE_EXPIRED", "This invite link has expired.");
        }
        if (status === "exhausted") {
          return errorResponse(409, "INVITE_EXHAUSTED", "This invite link has reached its usage limit.");
        }
        if (status !== "valid") {
          return errorResponse(404, "INVITE_INVALID", "This invite link or code is invalid.");
        }

        return jsonResponse({
          circle_name: payload.circle_name,
          member_count: payload.member_count,
          expires_at: payload.expires_at,
          already_member: payload.already_member === true,
        });
      }

      // action === "accept"
      const { data, error } = await serviceClient.rpc("redeem_circle_invite_tx", {
        p_user_id: auth.user.id,
        p_token_hash: tokenHash,
        p_max_members: MAX_MEMBERS_PER_CIRCLE,
        p_max_memberships: MAX_MEMBERSHIPS_PER_USER,
      });

      if (error) {
        const mapped = mapInviteRpcError(error.message);
        if (mapped) return mapped;
        console.error("redeem_circle_invite_error", { code: error.code });
        return internalError();
      }

      return jsonResponse(data);
    }

    return errorResponse(400, "INVALID_ACTION", "Unsupported circle-invites action.");
  } catch (err) {
    console.error("circle_invites_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
});

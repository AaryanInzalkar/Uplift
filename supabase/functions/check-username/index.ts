import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

const USERNAME_REGEX = /^[a-zA-Z0-9_]{3,30}$/;

interface CheckUsernameBody {
  username?: string;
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
    const rateLimited = await enforceRateLimit(
      serviceClient,
      `check_username:${auth.user.id}`,
      60,
      30,
    );
    if (rateLimited) return rateLimited;

    let body: CheckUsernameBody;
    try {
      body = (await req.json()) as CheckUsernameBody;
    } catch {
      return errorResponse(400, "INVALID_JSON", "Request body must be valid JSON.");
    }

    const rawUsername = typeof body.username === "string" ? body.username.trim() : "";
    if (!USERNAME_REGEX.test(rawUsername)) {
      return errorResponse(
        400,
        "INVALID_USERNAME",
        "Username must be 3–30 characters using letters, numbers, or underscores.",
      );
    }

    const normalized = rawUsername.toLowerCase();
    const { data, error } = await serviceClient
      .from("profiles")
      .select("id")
      .ilike("username", normalized)
      .neq("id", auth.user.id)
      .limit(1);

    if (error) {
      console.error("check_username_query_error", { code: error.code });
      return internalError();
    }

    return jsonResponse({
      available: !data || data.length === 0,
      normalized,
    });
  } catch (err) {
    console.error("check_username_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
});

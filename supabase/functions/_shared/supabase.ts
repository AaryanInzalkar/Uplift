import { createClient, type SupabaseClient, type User } from "npm:@supabase/supabase-js@2";
import { errorResponse } from "./errors.ts";

function getEnv(name: string): string {
  const value = Deno.env.get(name)?.trim();
  if (!value) {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  return value;
}

export function createServiceClient(): SupabaseClient {
  return createClient(getEnv("SUPABASE_URL"), getEnv("SUPABASE_SERVICE_ROLE_KEY"), {
    auth: {
      autoRefreshToken: false,
      persistSession: false,
    },
  });
}

export type AuthResult =
  | { user: User; errorResponse: null }
  | { user: null; errorResponse: Response };

/**
 * Verifies the caller's JWT with Supabase Auth and derives the acting user ID strictly
 * from the verified token — never from request body parameters.
 */
export async function requireAuthenticatedUser(req: Request): Promise<AuthResult> {
  const authHeader = req.headers.get("Authorization")?.trim();
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Authentication is required."),
    };
  }

  const token = authHeader.slice("Bearer ".length).trim();
  if (!token) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Authentication token is missing."),
    };
  }

  const userClient = createClient(getEnv("SUPABASE_URL"), getEnv("SUPABASE_ANON_KEY"), {
    global: {
      headers: { Authorization: `Bearer ${token}` },
    },
    auth: {
      autoRefreshToken: false,
      persistSession: false,
    },
  });

  const { data, error } = await userClient.auth.getUser(token);
  if (error || !data?.user) {
    return {
      user: null,
      errorResponse: errorResponse(401, "UNAUTHORIZED", "Invalid or expired session."),
    };
  }

  return { user: data.user, errorResponse: null };
}

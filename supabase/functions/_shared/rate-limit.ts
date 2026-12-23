import type { SupabaseClient } from "npm:@supabase/supabase-js@2";
import { errorResponse } from "./errors.ts";

interface RateLimitRow {
  allowed: boolean;
  current_hits: number;
  reset_at: string;
}

/**
 * Atomic PostgreSQL-backed rate limiter (no Redis required for MVP).
 * Returns a 429 Response when the limit is exceeded, or null if permitted.
 */
export async function enforceRateLimit(
  serviceClient: SupabaseClient,
  key: string,
  windowSeconds: number,
  maxHits: number,
): Promise<Response | null> {
  const { data, error } = await serviceClient.rpc("check_and_increment_rate_limit", {
    p_key: key,
    p_window_seconds: windowSeconds,
    p_max_hits: maxHits,
  });

  if (error) {
    console.error("rate_limit_rpc_error", { code: error.code });
    return errorResponse(503, "SERVICE_UNAVAILABLE", "Unable to process request right now.");
  }

  const row = (Array.isArray(data) ? data[0] : data) as RateLimitRow | undefined;
  if (!row) {
    return errorResponse(503, "SERVICE_UNAVAILABLE", "Unable to process request right now.");
  }

  if (!row.allowed) {
    const resetMs = new Date(row.reset_at).getTime();
    const retryAfterSec = Math.max(1, Math.ceil((resetMs - Date.now()) / 1000));
    return errorResponse(
      429,
      "RATE_LIMITED",
      "Too many requests. Please wait a moment and try again.",
      { "Retry-After": String(retryAfterSec) },
    );
  }

  return null;
}

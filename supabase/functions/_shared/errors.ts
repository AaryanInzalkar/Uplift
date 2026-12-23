import { jsonResponse } from "./cors.ts";

export interface ApiErrorPayload {
  error: {
    code: string;
    message: string;
  };
}

export function errorResponse(
  status: number,
  code: string,
  message: string,
  extraHeaders: Record<string, string> = {},
): Response {
  const payload: ApiErrorPayload = { error: { code, message } };
  return jsonResponse(payload, status, extraHeaders);
}

export function methodNotAllowed(): Response {
  return errorResponse(405, "METHOD_NOT_ALLOWED", "HTTP method is not allowed for this endpoint.");
}

export function internalError(): Response {
  return errorResponse(500, "INTERNAL_ERROR", "An unexpected error occurred. Please try again.");
}

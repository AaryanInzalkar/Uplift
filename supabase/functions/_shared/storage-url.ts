/**
 * Rewrites Docker-internal `http://kong:8000` signed Storage URLs to a host-reachable
 * local URL during local Supabase development. Never modifies HTTPS URLs.
 */
export function normalizeLocalSignedUrl(signedUrl: string | null, req: Request): string | null {
  if (!signedUrl) return null;
  try {
    const parsed = new URL(signedUrl);
    if (parsed.hostname === "kong") {
      const forwardedHost = req.headers.get("x-forwarded-host")?.split(",")[0]?.trim();
      const forwardedPort = req.headers.get("x-forwarded-port")?.split(",")[0]?.trim();
      const forwardedProto = req.headers.get("x-forwarded-proto")?.split(",")[0]?.trim() || "http";
      if (
        forwardedHost &&
        !forwardedHost.startsWith("kong") &&
        forwardedPort &&
        forwardedPort !== "8000"
      ) {
        parsed.protocol = `${forwardedProto}:`;
        parsed.hostname = forwardedHost.split(":")[0];
        parsed.port = forwardedPort;
      } else {
        parsed.protocol = "http:";
        parsed.hostname = "127.0.0.1";
        parsed.port = "54321";
      }
      return parsed.toString();
    }
    return signedUrl;
  } catch {
    return signedUrl;
  }
}

export function isValidUuid(value: unknown): value is string {
  return (
    typeof value === "string" &&
    /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/.test(value)
  );
}

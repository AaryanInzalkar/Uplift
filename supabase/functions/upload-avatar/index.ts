import { writeAuditEvent } from "../_shared/audit.ts";
import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { detectImageType, MAX_AVATAR_BYTES } from "../_shared/image-validation.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

const BUCKET_NAME = "profile-avatars";
const SIGNED_URL_TTL_SECONDS = 3600;

function normalizeLocalSignedUrl(signedUrl: string | null, req: Request): string | null {
  if (!signedUrl) return null;
  try {
    const parsed = new URL(signedUrl);
    if (parsed.hostname === "kong") {
      const forwardedHost = req.headers.get("x-forwarded-host")?.split(",")[0]?.trim();
      const forwardedPort = req.headers.get("x-forwarded-port")?.split(",")[0]?.trim();
      const forwardedProto = req.headers.get("x-forwarded-proto")?.split(",")[0]?.trim() || "http";
      if (forwardedHost && !forwardedHost.startsWith("kong") && forwardedPort && forwardedPort !== "8000") {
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

async function readUploadBytes(req: Request): Promise<Uint8Array | Response> {
  const contentType = req.headers.get("content-type")?.toLowerCase() ?? "";

  if (contentType.includes("multipart/form-data")) {
    let formData: FormData;
    try {
      formData = await req.formData();
    } catch {
      return errorResponse(400, "INVALID_MULTIPART", "Unable to parse uploaded file.");
    }
    const file = formData.get("file");
    if (!(file instanceof File)) {
      return errorResponse(400, "MISSING_FILE", "Multipart field 'file' is required.");
    }
    if (file.size === 0) {
      return errorResponse(400, "EMPTY_FILE", "Uploaded image cannot be empty.");
    }
    if (file.size > MAX_AVATAR_BYTES) {
      return errorResponse(413, "FILE_TOO_LARGE", "Avatar image must be 5 MB or smaller.");
    }
    return new Uint8Array(await file.arrayBuffer());
  }

  const contentLength = Number(req.headers.get("content-length") ?? "0");
  if (contentLength > MAX_AVATAR_BYTES) {
    return errorResponse(413, "FILE_TOO_LARGE", "Avatar image must be 5 MB or smaller.");
  }

  const buffer = await req.arrayBuffer();
  if (buffer.byteLength === 0) {
    return errorResponse(400, "EMPTY_FILE", "Uploaded image cannot be empty.");
  }
  if (buffer.byteLength > MAX_AVATAR_BYTES) {
    return errorResponse(413, "FILE_TOO_LARGE", "Avatar image must be 5 MB or smaller.");
  }
  return new Uint8Array(buffer);
}

Deno.serve(async (req: Request) => {
  const preflight = handleCorsPreflight(req);
  if (preflight) return preflight;

  if (req.method !== "POST" && req.method !== "DELETE") {
    return methodNotAllowed();
  }

  try {
    const auth = await requireAuthenticatedUser(req);
    if (!auth.user) return auth.errorResponse;

    const serviceClient = createServiceClient();
    const rateLimited = await enforceRateLimit(
      serviceClient,
      `upload_avatar:${auth.user.id}`,
      3600,
      10,
    );
    if (rateLimited) return rateLimited;

    const { data: existingProfile, error: profileError } = await serviceClient
      .from("profiles")
      .select("avatar_path")
      .eq("id", auth.user.id)
      .single();

    if (profileError) {
      console.error("avatar_profile_read_error", { code: profileError.code });
      return internalError();
    }

    const previousAvatarPath = existingProfile?.avatar_path ?? null;

    if (req.method === "DELETE") {
      const { error: updateError } = await serviceClient
        .from("profiles")
        .update({ avatar_path: null })
        .eq("id", auth.user.id);

      if (updateError) {
        console.error("avatar_clear_error", { code: updateError.code });
        return internalError();
      }

      if (previousAvatarPath) {
        await serviceClient.storage.from(BUCKET_NAME).remove([previousAvatarPath]);
      }

      await writeAuditEvent(serviceClient, {
        actorUserId: auth.user.id,
        targetUserId: auth.user.id,
        action: "avatar_removed",
        entityType: "profile",
        entityId: auth.user.id,
      });

      return jsonResponse({ avatar_path: null, signed_url: null });
    }

    const uploadResult = await readUploadBytes(req);
    if (uploadResult instanceof Response) return uploadResult;

    const detected = detectImageType(uploadResult);
    if (!detected) {
      return errorResponse(
        400,
        "INVALID_IMAGE_FORMAT",
        "Only valid JPEG, PNG, or WebP images are allowed.",
      );
    }

    const objectPath = `${auth.user.id}/${crypto.randomUUID()}.${detected.extension}`;
    const { error: uploadError } = await serviceClient.storage
      .from(BUCKET_NAME)
      .upload(objectPath, uploadResult, {
        contentType: detected.mimeType,
        upsert: false,
      });

    if (uploadError) {
      console.error("avatar_storage_upload_error", { message: uploadError.message });
      return internalError();
    }

    const { error: updateError } = await serviceClient
      .from("profiles")
      .update({ avatar_path: objectPath })
      .eq("id", auth.user.id);

    if (updateError) {
      await serviceClient.storage.from(BUCKET_NAME).remove([objectPath]);
      console.error("avatar_profile_update_error", { code: updateError.code });
      return internalError();
    }

    if (previousAvatarPath && previousAvatarPath !== objectPath) {
      await serviceClient.storage.from(BUCKET_NAME).remove([previousAvatarPath]);
    }

    const { data: signedData } = await serviceClient.storage
      .from(BUCKET_NAME)
      .createSignedUrl(objectPath, SIGNED_URL_TTL_SECONDS);

    await writeAuditEvent(serviceClient, {
      actorUserId: auth.user.id,
      targetUserId: auth.user.id,
      action: "avatar_updated",
      entityType: "profile",
      entityId: auth.user.id,
      metadata: {
        mime_type: detected.mimeType,
        size_bytes: uploadResult.byteLength,
      },
    });

    return jsonResponse({
      avatar_path: objectPath,
      signed_url: normalizeLocalSignedUrl(signedData?.signedUrl ?? null, req),
    });
  } catch (err) {
    console.error("upload_avatar_unhandled", { name: err instanceof Error ? err.name : "unknown" });
    return internalError();
  }
});

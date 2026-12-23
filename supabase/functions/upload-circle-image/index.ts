import { writeAuditEvent } from "../_shared/audit.ts";
import { handleCorsPreflight, jsonResponse } from "../_shared/cors.ts";
import { errorResponse, internalError, methodNotAllowed } from "../_shared/errors.ts";
import { detectImageType, MAX_AVATAR_BYTES } from "../_shared/image-validation.ts";
import { enforceRateLimit } from "../_shared/rate-limit.ts";
import { isValidUuid, normalizeLocalSignedUrl } from "../_shared/storage-url.ts";
import { createServiceClient, requireAuthenticatedUser } from "../_shared/supabase.ts";

const BUCKET_NAME = "circle-images";
const SIGNED_URL_TTL_SECONDS = 3600;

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
      return errorResponse(413, "FILE_TOO_LARGE", "Circle image must be 5 MB or smaller.");
    }
    return new Uint8Array(await file.arrayBuffer());
  }

  const contentLength = Number(req.headers.get("content-length") ?? "0");
  if (contentLength > MAX_AVATAR_BYTES) {
    return errorResponse(413, "FILE_TOO_LARGE", "Circle image must be 5 MB or smaller.");
  }

  const buffer = await req.arrayBuffer();
  if (buffer.byteLength === 0) {
    return errorResponse(400, "EMPTY_FILE", "Uploaded image cannot be empty.");
  }
  if (buffer.byteLength > MAX_AVATAR_BYTES) {
    return errorResponse(413, "FILE_TOO_LARGE", "Circle image must be 5 MB or smaller.");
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

    const url = new URL(req.url);
    const circleId = url.searchParams.get("circle_id") ?? req.headers.get("x-circle-id");
    if (!isValidUuid(circleId)) {
      return errorResponse(400, "INVALID_CIRCLE_ID", "A valid Circle ID is required.");
    }

    const serviceClient = createServiceClient();
    const rateLimited = await enforceRateLimit(
      serviceClient,
      `upload_circle_image:${auth.user.id}`,
      3600,
      15,
    );
    if (rateLimited) return rateLimited;

    // Verify caller is owner or admin of the target Circle.
    const { data: membership, error: memberError } = await serviceClient
      .from("circle_members")
      .select("role")
      .eq("circle_id", circleId)
      .eq("user_id", auth.user.id)
      .maybeSingle();

    if (memberError) {
      console.error("circle_image_member_check_error", { code: memberError.code });
      return internalError();
    }
    if (!membership) {
      return errorResponse(404, "CIRCLE_UNAVAILABLE", "This Circle is no longer available.");
    }
    if (membership.role !== "owner" && membership.role !== "admin") {
      return errorResponse(403, "INSUFFICIENT_ROLE", "Only Circle owners and admins can update the image.");
    }

    const { data: circle, error: circleError } = await serviceClient
      .from("circles")
      .select("image_path")
      .eq("id", circleId)
      .single();

    if (circleError) {
      return errorResponse(404, "CIRCLE_UNAVAILABLE", "This Circle is no longer available.");
    }

    const previousImagePath = circle?.image_path ?? null;

    if (req.method === "DELETE") {
      const { error: updateError } = await serviceClient
        .from("circles")
        .update({ image_path: null })
        .eq("id", circleId);

      if (updateError) {
        console.error("circle_image_clear_error", { code: updateError.code });
        return internalError();
      }

      if (previousImagePath) {
        await serviceClient.storage.from(BUCKET_NAME).remove([previousImagePath]);
      }

      await writeAuditEvent(serviceClient, {
        actorUserId: auth.user.id,
        action: "circle_image_removed",
        entityType: "circle",
        entityId: circleId,
      });

      return jsonResponse({ image_path: null, signed_url: null });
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

    const objectPath = `${circleId}/${crypto.randomUUID()}.${detected.extension}`;
    const { error: uploadError } = await serviceClient.storage
      .from(BUCKET_NAME)
      .upload(objectPath, uploadResult, {
        contentType: detected.mimeType,
        upsert: false,
      });

    if (uploadError) {
      console.error("circle_image_upload_error", { message: uploadError.message });
      return internalError();
    }

    const { error: updateError } = await serviceClient
      .from("circles")
      .update({ image_path: objectPath })
      .eq("id", circleId);

    if (updateError) {
      await serviceClient.storage.from(BUCKET_NAME).remove([objectPath]);
      console.error("circle_image_update_error", { code: updateError.code });
      return internalError();
    }

    if (previousImagePath && previousImagePath !== objectPath) {
      await serviceClient.storage.from(BUCKET_NAME).remove([previousImagePath]);
    }

    const { data: signedData } = await serviceClient.storage
      .from(BUCKET_NAME)
      .createSignedUrl(objectPath, SIGNED_URL_TTL_SECONDS);

    await writeAuditEvent(serviceClient, {
      actorUserId: auth.user.id,
      action: "circle_image_updated",
      entityType: "circle",
      entityId: circleId,
      metadata: {
        mime_type: detected.mimeType,
        size_bytes: uploadResult.byteLength,
      },
    });

    return jsonResponse({
      image_path: objectPath,
      signed_url: normalizeLocalSignedUrl(signedData?.signedUrl ?? null, req),
    });
  } catch (err) {
    console.error("upload_circle_image_unhandled", {
      name: err instanceof Error ? err.name : "unknown",
    });
    return internalError();
  }
});

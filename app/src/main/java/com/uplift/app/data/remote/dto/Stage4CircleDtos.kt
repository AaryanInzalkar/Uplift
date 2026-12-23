package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class CirclePreviewMemberDto(
    @SerialName("user_id") val userId: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("avatar_path") val avatarPath: String? = null,
)

@Serializable
data class MyCircleSummaryDto(
    val id: String,
    val name: String,
    val description: String? = null,
    @SerialName("image_path") val imagePath: String? = null,
    @SerialName("owner_user_id") val ownerUserId: String,
    @SerialName("my_role") val myRole: String,
    @SerialName("member_count") val memberCount: Int,
    @SerialName("preview_members") val previewMembers: List<CirclePreviewMemberDto> = emptyList(),
    @SerialName("latest_activity_type") val latestActivityType: String? = null,
    @SerialName("latest_activity_at") val latestActivityAt: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class CircleRowDto(
    val id: String,
    val name: String,
    val description: String? = null,
    @SerialName("image_path") val imagePath: String? = null,
    @SerialName("owner_user_id") val ownerUserId: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class CircleMemberWithProfileDto(
    @SerialName("circle_id") val circleId: String,
    @SerialName("user_id") val userId: String,
    val role: String,
    @SerialName("joined_at") val joinedAt: String,
    val username: String,
    @SerialName("display_name") val displayName: String,
    val bio: String? = null,
    @SerialName("avatar_path") val avatarPath: String? = null,
)

@Serializable
data class CircleInviteDto(
    val id: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("created_by") val createdBy: String? = null,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("max_uses") val maxUses: Int,
    @SerialName("uses_count") val usesCount: Int,
    val status: String,
    @SerialName("revoked_at") val revokedAt: String? = null,
    @SerialName("created_at") val createdAt: String,
)

@Serializable
data class CircleActivityDto(
    val id: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("actor_user_id") val actorUserId: String? = null,
    @SerialName("target_user_id") val targetUserId: String? = null,
    @SerialName("event_type") val eventType: String,
    val summary: JsonElement? = null,
    @SerialName("created_at") val createdAt: String,
)

// --- Edge Function payloads ---

@Serializable
data class CreateCircleRequestDto(
    val name: String,
    val description: String? = null,
    @SerialName("idempotency_key") val idempotencyKey: String,
)

@Serializable
data class UpdateCircleRequestDto(
    @SerialName("circle_id") val circleId: String,
    val name: String,
    val description: String? = null,
    @SerialName("expected_updated_at") val expectedUpdatedAt: String? = null,
)

@Serializable
data class CircleResponseEnvelopeDto(
    val circle: CircleRowDto,
)

@Serializable
data class DeleteCircleRequestDto(
    @SerialName("circle_id") val circleId: String,
)

@Serializable
data class UploadCircleImageResponseDto(
    @SerialName("image_path") val imagePath: String? = null,
    @SerialName("signed_url") val signedUrl: String? = null,
)

@Serializable
data class CreateInviteRequestDto(
    val action: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("expiry_days") val expiryDays: Int,
    @SerialName("max_uses") val maxUses: Int,
    @SerialName("revoke_existing") val revokeExisting: Boolean,
)

@Serializable
data class CreateInviteResponseDto(
    val invite: CircleInviteDto,
    @SerialName("raw_token") val rawToken: String,
    @SerialName("invite_url") val inviteUrl: String,
)

@Serializable
data class RevokeInviteRequestDto(
    val action: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("invite_id") val inviteId: String,
)

@Serializable
data class TokenInviteRequestDto(
    val action: String,
    val token: String,
)

@Serializable
data class InvitePreviewResponseDto(
    @SerialName("circle_name") val circleName: String,
    @SerialName("member_count") val memberCount: Int,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("already_member") val alreadyMember: Boolean = false,
)

@Serializable
data class AcceptInviteResponseDto(
    @SerialName("circle_id") val circleId: String,
    @SerialName("circle_name") val circleName: String,
)

@Serializable
data class UpdateMemberRoleRequestDto(
    val action: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("target_user_id") val targetUserId: String,
    val role: String,
)

@Serializable
data class TransferOwnershipRequestDto(
    val action: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("new_owner_id") val newOwnerId: String,
)

@Serializable
data class RemoveOrLeaveMemberRequestDto(
    val action: String,
    @SerialName("circle_id") val circleId: String,
    @SerialName("target_user_id") val targetUserId: String? = null,
)

@Serializable
data class UserBlockDto(
    @SerialName("blocker_user_id") val blockerUserId: String,
    @SerialName("blocked_user_id") val blockedUserId: String,
)

@Serializable
data class UserMuteDto(
    @SerialName("muter_user_id") val muterUserId: String,
    @SerialName("muted_user_id") val mutedUserId: String,
)

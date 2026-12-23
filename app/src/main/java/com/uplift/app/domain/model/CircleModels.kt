package com.uplift.app.domain.model

enum class CircleRole(val wireValue: String) {
    OWNER("owner"),
    ADMIN("admin"),
    MEMBER("member"),
    ;

    val canEditCircle: Boolean get() = this == OWNER || this == ADMIN
    val canManageInvites: Boolean get() = this == OWNER || this == ADMIN
    val canDeleteCircle: Boolean get() = this == OWNER
    val canTransferOwnership: Boolean get() = this == OWNER
    val canChangeRoles: Boolean get() = this == OWNER

    fun canRemove(targetRole: CircleRole): Boolean = when (this) {
        OWNER -> targetRole != OWNER
        ADMIN -> targetRole == MEMBER
        MEMBER -> false
    }

    companion object {
        fun fromWire(raw: String?): CircleRole =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: MEMBER
    }
}

enum class CircleActivityType(val wireValue: String) {
    CIRCLE_CREATED("circle_created"),
    MEMBER_JOINED("member_joined"),
    MEMBER_LEFT("member_left"),
    MEMBER_REMOVED("member_removed"),
    ROLE_CHANGED("role_changed"),
    OWNERSHIP_TRANSFERRED("ownership_transferred"),
    WAKEUP_CONFIRMED("wakeup_confirmed"),
    TASK_COMPLETED("task_completed"),
    CHALLENGE_COMPLETED("challenge_completed"),
    ACHIEVEMENT_EARNED("achievement_earned"),
    ;

    companion object {
        fun fromWire(raw: String?): CircleActivityType =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: CIRCLE_CREATED
    }
}

data class CircleMemberPreview(
    val userId: String,
    val displayName: String,
    val avatarPath: String? = null,
    val avatarSignedUrl: String? = null,
)

data class Circle(
    val id: String,
    val name: String,
    val description: String?,
    val imagePath: String?,
    val imageSignedUrl: String? = null,
    val ownerUserId: String,
    val myRole: CircleRole,
    val memberCount: Int,
    val previewMembers: List<CircleMemberPreview> = emptyList(),
    val latestActivityType: CircleActivityType? = null,
    val latestActivityAt: String? = null,
    val createdAt: String,
    val updatedAt: String,
)

data class CircleMember(
    val circleId: String,
    val userId: String,
    val role: CircleRole,
    val joinedAt: String,
    val username: String,
    val displayName: String,
    val bio: String?,
    val avatarPath: String?,
    val avatarSignedUrl: String? = null,
)

data class CircleInvite(
    val id: String,
    val circleId: String,
    val createdBy: String?,
    val expiresAt: String,
    val maxUses: Int,
    val usesCount: Int,
    val status: String,
    val revokedAt: String?,
    val createdAt: String,
)

/**
 * One-time response returned only when creating or regenerating an invite link.
 * [rawToken] and [inviteUrl] must NEVER be persisted to Room or logs.
 */
data class CreatedCircleInvite(
    val invite: CircleInvite,
    val rawToken: String,
    val inviteUrl: String,
)

data class CircleInvitePreview(
    val circleName: String,
    val memberCount: Int,
    val expiresAt: String,
    val alreadyMember: Boolean,
)

data class CircleActivity(
    val id: String,
    val circleId: String,
    val actorUserId: String?,
    val targetUserId: String?,
    val eventType: CircleActivityType,
    val summaryJson: String,
    val createdAt: String,
)

data class MemberRelationshipState(
    val isMuted: Boolean = false,
    val isBlocked: Boolean = false,
)

data class JoinCircleOutcome(
    val circleId: String,
    val circleName: String,
)

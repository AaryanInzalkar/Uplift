package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "cached_circles")
data class CachedCircleEntity(
    @PrimaryKey
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "description") val description: String?,
    @ColumnInfo(name = "image_path") val imagePath: String?,
    @ColumnInfo(name = "owner_user_id") val ownerUserId: String,
    @ColumnInfo(name = "my_role") val myRole: String,
    @ColumnInfo(name = "member_count") val memberCount: Int,
    @ColumnInfo(name = "preview_members_json") val previewMembersJson: String,
    @ColumnInfo(name = "latest_activity_type") val latestActivityType: String?,
    @ColumnInfo(name = "latest_activity_at") val latestActivityAt: String?,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(name = "synced_at_epoch_ms") val syncedAtEpochMs: Long,
)

@Entity(
    tableName = "cached_circle_members",
    primaryKeys = ["circle_id", "user_id"],
    indices = [Index(value = ["circle_id"])],
)
data class CachedCircleMemberEntity(
    @ColumnInfo(name = "circle_id") val circleId: String,
    @ColumnInfo(name = "user_id") val userId: String,
    @ColumnInfo(name = "role") val role: String,
    @ColumnInfo(name = "joined_at") val joinedAt: String,
    @ColumnInfo(name = "username") val username: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "bio") val bio: String?,
    @ColumnInfo(name = "avatar_path") val avatarPath: String?,
    @ColumnInfo(name = "synced_at_epoch_ms") val syncedAtEpochMs: Long,
)

@Entity(
    tableName = "cached_circle_activities",
    indices = [Index(value = ["circle_id", "created_at", "id"])],
)
data class CachedCircleActivityEntity(
    @PrimaryKey
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "circle_id") val circleId: String,
    @ColumnInfo(name = "actor_user_id") val actorUserId: String?,
    @ColumnInfo(name = "target_user_id") val targetUserId: String?,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "summary_json") val summaryJson: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
)

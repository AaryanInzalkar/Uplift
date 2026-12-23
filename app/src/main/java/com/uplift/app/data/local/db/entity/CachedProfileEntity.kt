package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Minimal cached profile snapshot for the currently signed-in user.
 * Strictly wiped by [com.uplift.app.core.security.AccountTransitionBarrier] on logout
 * or account switch.
 */
@Entity(tableName = "cached_profiles")
data class CachedProfileEntity(
    @PrimaryKey
    val id: String,
    val username: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    val bio: String?,
    @ColumnInfo(name = "avatar_path")
    val avatarPath: String?,
    @ColumnInfo(name = "onboarding_completed_at")
    val onboardingCompletedAt: String?,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

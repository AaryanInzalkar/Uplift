package com.uplift.app.domain.repository

import android.net.Uri
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile

data class UsernameAvailability(
    val available: Boolean,
    val normalized: String,
)

interface ProfileRepository {
    suspend fun getCachedProfile(userId: String): UserProfile?
    suspend fun fetchProfile(userId: String): AppResult<UserProfile>
    suspend fun checkUsernameAvailability(username: String): AppResult<UsernameAvailability>
    suspend fun updateProfile(
        userId: String,
        displayName: String,
        username: String,
        bio: String?,
        markOnboardingComplete: Boolean = false,
    ): AppResult<UserProfile>
    suspend fun markOnboardingCompleted(userId: String): AppResult<UserProfile>
    suspend fun syncInitialUserSettings(
        userId: String,
        timezoneId: String,
        locale: String,
    ): AppResult<Unit>
    suspend fun uploadAvatar(userId: String, imageUri: Uri): AppResult<UserProfile>
    suspend fun removeAvatar(userId: String): AppResult<UserProfile>
    suspend fun getSignedAvatarUrl(avatarPath: String): String?
}

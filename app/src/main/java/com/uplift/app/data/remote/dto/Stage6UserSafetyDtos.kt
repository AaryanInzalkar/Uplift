package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UserSafetyActionRequestDto(
    val action: String,
    @SerialName("target_user_id")
    val targetUserId: String,
)

@Serializable
data class UserSafetyStateResponseDto(
    @SerialName("target_user_id")
    val targetUserId: String,
    @SerialName("is_blocked")
    val isBlocked: Boolean,
    @SerialName("is_muted")
    val isMuted: Boolean,
)

@Serializable
data class UserSafetyBlockResponseDto(
    val blocked: Boolean,
    @SerialName("target_user_id")
    val targetUserId: String,
)

@Serializable
data class UserSafetyMuteResponseDto(
    val muted: Boolean,
    @SerialName("target_user_id")
    val targetUserId: String,
)

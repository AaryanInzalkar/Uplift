package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ProfileDto(
    val id: String,
    val username: String,
    @SerialName("display_name")
    val displayName: String,
    val bio: String? = null,
    @SerialName("avatar_path")
    val avatarPath: String? = null,
    @SerialName("onboarding_completed_at")
    val onboardingCompletedAt: String? = null,
)

@Serializable
data class UpdateProfileDto(
    val username: String,
    @SerialName("display_name")
    val displayName: String,
    val bio: String? = null,
    @SerialName("onboarding_completed_at")
    val onboardingCompletedAt: String? = null,
)

@Serializable
data class MarkOnboardingCompleteDto(
    @SerialName("onboarding_completed_at")
    val onboardingCompletedAt: String,
)

@Serializable
data class UpdateUserSettingsDto(
    @SerialName("timezone_id")
    val timezoneId: String,
    val locale: String,
)

@Serializable
data class CheckUsernameRequestDto(
    val username: String,
)

@Serializable
data class CheckUsernameResponseDto(
    val available: Boolean,
    val normalized: String,
)

@Serializable
data class UploadAvatarResponseDto(
    @SerialName("avatar_path")
    val avatarPath: String? = null,
    @SerialName("signed_url")
    val signedUrl: String? = null,
)

@Serializable
data class RegisterDeviceRequestDto(
    val action: String = "register",
    val platform: String = "android",
    @SerialName("fcm_token")
    val fcmToken: String,
    @SerialName("device_name")
    val deviceName: String? = null,
    @SerialName("app_version")
    val appVersion: String? = null,
    @SerialName("os_version")
    val osVersion: String? = null,
    @SerialName("is_primary_alarm_device")
    val isPrimaryAlarmDevice: Boolean? = null,
    @SerialName("notifications_enabled")
    val notificationsEnabled: Boolean = true,
    @SerialName("exact_alarm_available")
    val exactAlarmAvailable: Boolean = false,
)

@Serializable
data class RotateDeviceTokenRequestDto(
    val action: String = "rotate_token",
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("fcm_token")
    val fcmToken: String,
    @SerialName("device_name")
    val deviceName: String? = null,
    @SerialName("app_version")
    val appVersion: String? = null,
    @SerialName("os_version")
    val osVersion: String? = null,
    @SerialName("notifications_enabled")
    val notificationsEnabled: Boolean? = null,
    @SerialName("exact_alarm_available")
    val exactAlarmAvailable: Boolean? = null,
)

@Serializable
data class LogoutRevokeDeviceRequestDto(
    val action: String = "logout_revoke",
    @SerialName("device_id")
    val deviceId: String? = null,
    @SerialName("fcm_token")
    val fcmToken: String? = null,
)

@Serializable
data class RevokeDeviceRequestDto(
    val action: String = "revoke",
    @SerialName("fcm_token")
    val fcmToken: String? = null,
    @SerialName("device_id")
    val deviceId: String? = null,
)

@Serializable
data class RegisterDeviceResponseDto(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("is_primary_alarm_device")
    val isPrimaryAlarmDevice: Boolean,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class RevokeDeviceResponseDto(
    val revoked: Boolean,
    @SerialName("revoked_count")
    val revokedCount: Int = 0,
)

@Serializable
data class RequestReEnrollmentAuthRequestDto(
    val action: String = "request_re_enrollment_auth",
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("target_fcm_token")
    val targetFcmToken: String,
)

@Serializable
data class RequestReEnrollmentAuthResponseDto(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("re_enrollment_token")
    val reEnrollmentToken: String,
    @SerialName("expires_at")
    val expiresAt: String,
)

@Serializable
data class ReEnrollDeviceRequestDto(
    val action: String = "re_enroll",
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("re_enrollment_token")
    val reEnrollmentToken: String,
    val platform: String = "android",
    @SerialName("fcm_token")
    val fcmToken: String,
    @SerialName("device_name")
    val deviceName: String? = null,
    @SerialName("app_version")
    val appVersion: String? = null,
    @SerialName("os_version")
    val osVersion: String? = null,
    @SerialName("is_primary_alarm_device")
    val isPrimaryAlarmDevice: Boolean? = null,
    @SerialName("notifications_enabled")
    val notificationsEnabled: Boolean = true,
    @SerialName("exact_alarm_available")
    val exactAlarmAvailable: Boolean = false,
)

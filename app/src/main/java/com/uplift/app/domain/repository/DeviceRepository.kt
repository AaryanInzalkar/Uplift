package com.uplift.app.domain.repository

import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.domain.model.AppResult

enum class DeviceRegistrationReason {
    COLD_START,
    ON_START,
    TOKEN_ROTATED,
    CAPABILITY_CHANGED,
    POST_AUTH,
    RECOVERY_AFTER_REVOKED,
}

data class DeviceReEnrollmentAuth(
    val deviceId: String,
    val reEnrollmentToken: String,
    val expiresAt: String,
)

interface DeviceRepository {
    suspend fun registerCurrentDevice(): AppResult<String>
    suspend fun ensureDeviceRegistered(reason: DeviceRegistrationReason): AppResult<StoredDeviceIdentity>
    suspend fun onFcmTokenRotated(newToken: String): AppResult<StoredDeviceIdentity>
    suspend fun requestDeviceReEnrollmentAuth(
        revokedDeviceId: String,
        overrideFcmToken: String? = null,
    ): AppResult<DeviceReEnrollmentAuth>
    suspend fun reEnrollRevokedDevice(
        revokedDeviceId: String,
        reEnrollmentToken: String,
        overrideFcmToken: String? = null,
    ): AppResult<StoredDeviceIdentity>
    suspend fun handleDeviceRevokedOrInvalid(ownerUserId: String, rejectedDeviceId: String)
    fun currentDeviceIdentityForUser(ownerUserId: String): StoredDeviceIdentity?
    suspend fun revokeCurrentDeviceBestEffort()
}

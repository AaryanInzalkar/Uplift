package com.uplift.app.domain.repository

import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.domain.model.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class DeviceRegistrationReason {
    COLD_START,
    ON_START,
    TOKEN_ROTATED,
    CAPABILITY_CHANGED,
    /**
     * Explicit post-authentication registration reason.
     *
     * Security invariant: NEVER bypasses local revoked-device state or backend R6
     * re-enrollment authorization. Reactivating an existing revoked device requires
     * [DeviceRepository.requestDeviceReEnrollmentAuth] + [DeviceRepository.reEnrollRevokedDevice].
     */
    POST_AUTH,
    SESSION_BINDING,
    RECOVERY_AFTER_REVOKED,
}

sealed interface DeviceSessionStatus {
    data object Unregistered : DeviceSessionStatus
    data class Active(
        val ownerUserId: String,
        val deviceId: String,
        val isPrimaryAlarmDevice: Boolean,
    ) : DeviceSessionStatus
    data class SessionBindingRequired(
        val ownerUserId: String,
        val deviceId: String,
    ) : DeviceSessionStatus
    data class RevokedReauthRequired(
        val ownerUserId: String,
        val revokedDeviceId: String,
    ) : DeviceSessionStatus
    data class ReEnrollmentRequired(
        val ownerUserId: String,
        val revokedDeviceId: String,
    ) : DeviceSessionStatus
}

data class DeviceReEnrollmentAuth(
    val deviceId: String,
    val reEnrollmentToken: String,
    val expiresAt: String,
)

interface DeviceRepository {
    val deviceSessionStatus: StateFlow<DeviceSessionStatus>
        get() = MutableStateFlow(DeviceSessionStatus.Unregistered)

    suspend fun registerCurrentDevice(): AppResult<String>
    suspend fun ensureDeviceRegistered(reason: DeviceRegistrationReason): AppResult<StoredDeviceIdentity>
    suspend fun onFcmTokenRotated(newToken: String): AppResult<StoredDeviceIdentity>
    suspend fun syncPendingTokenRotation(expectedOwnerUserId: String): AppResult<StoredDeviceIdentity> =
        ensureDeviceRegistered(DeviceRegistrationReason.TOKEN_ROTATED)
    suspend fun attemptSingleSessionBinding(
        ownerUserId: String,
        deviceId: String,
    ): AppResult<StoredDeviceIdentity> =
        ensureDeviceRegistered(DeviceRegistrationReason.SESSION_BINDING)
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

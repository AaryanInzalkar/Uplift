package com.uplift.app.core.security

/**
 * Local identity and last-synced capability metadata for the registered Android alarm device.
 *
 * Security contract: MUST NEVER store raw FCM registration tokens or token hashes.
 */
data class StoredDeviceIdentity(
    val deviceId: String,
    val ownerUserId: String,
    val isPrimaryAlarmDevice: Boolean,
    val lastSyncedNotificationsEnabled: Boolean? = null,
    val lastSyncedExactAlarmAvailable: Boolean? = null,
    val lastSyncedAppVersion: String? = null,
    val lastSyncedOsVersion: String? = null,
    val lastRegisteredAtEpochMs: Long? = null,
)

/**
 * Safe revoked-device metadata retained locally after `DEVICE_REVOKED_OR_INVALID` so the
 * app preserves the revoked device identity for re-authentication/re-enrollment without
 * storing any raw FCM tokens or token hashes.
 */
data class StoredRevokedDeviceState(
    val ownerUserId: String,
    val revokedDeviceId: String,
    val revokedAtEpochMs: Long,
)

/**
 * Synchronous store for [StoredDeviceIdentity], cleared under [AccountTransitionBarrier]
 * on logout or account switch.
 */
interface DeviceIdentityStore {
    fun getIdentity(): StoredDeviceIdentity?

    /**
     * Owner-isolated lookup returning the stored identity ONLY when [ownerUserId]
     * is non-blank and matches the stored owner; returns `null` otherwise.
     */
    fun getForUser(ownerUserId: String): StoredDeviceIdentity?

    fun saveIdentity(identity: StoredDeviceIdentity): Boolean
    fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean
    fun clear(): Boolean

    /**
     * Owner-isolated lookup returning revoked device metadata ONLY when [ownerUserId]
     * is non-blank and matches the stored revoked owner.
     */
    fun getRevokedStateForUser(ownerUserId: String): StoredRevokedDeviceState? = null

    /**
     * Atomically clears the active device identity and pending-rotation flag while persisting
     * safe revoked-device metadata so higher layers retain `revokedDeviceId` and fail closed.
     */
    fun markRevoked(ownerUserId: String, revokedDeviceId: String, revokedAtEpochMs: Long): Boolean = clear()

    /**
     * Persists a safe, owner-scoped pending FCM token rotation indicator without storing
     * raw FCM tokens or token hashes.
     */
    fun markPendingPushRotation(ownerUserId: String, requestedAtEpochMs: Long): Boolean = false

    /**
     * Returns `true` ONLY when [ownerUserId] matches the owner of a pending push rotation.
     */
    fun hasPendingPushRotationForUser(ownerUserId: String): Boolean = false

    /**
     * Clears the pending push rotation indicator for [ownerUserId].
     */
    fun clearPendingPushRotation(ownerUserId: String): Boolean = true
}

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
}

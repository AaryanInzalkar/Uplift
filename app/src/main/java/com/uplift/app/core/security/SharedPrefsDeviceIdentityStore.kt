package com.uplift.app.core.security

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [DeviceIdentityStore] backed by a dedicated private `SharedPreferences` file using
 * strictly synchronous `.commit()` writes (never async `.apply()`).
 *
 * Security contract: stores only device identity and last-synced capability metadata.
 * Never stores FCM tokens or token hashes.
 */
@Singleton
class SharedPrefsDeviceIdentityStore internal constructor(
    private val prefs: SharedPreferences,
) : DeviceIdentityStore {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    override fun getIdentity(): StoredDeviceIdentity? {
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val ownerUserId = prefs.getString(KEY_OWNER_USER_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val isPrimary = prefs.getBoolean(KEY_IS_PRIMARY_ALARM_DEVICE, false)
        val lastNotif = if (prefs.contains(KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED)) {
            prefs.getBoolean(KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED, false)
        } else {
            null
        }
        val lastExact = if (prefs.contains(KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE)) {
            prefs.getBoolean(KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE, false)
        } else {
            null
        }
        val lastAppVersion = prefs.getString(KEY_LAST_SYNCED_APP_VERSION, null)
        val lastOsVersion = prefs.getString(KEY_LAST_SYNCED_OS_VERSION, null)
        val lastRegisteredAt = if (prefs.contains(KEY_LAST_REGISTERED_AT_EPOCH_MS)) {
            prefs.getLong(KEY_LAST_REGISTERED_AT_EPOCH_MS, 0L)
        } else {
            null
        }
        return StoredDeviceIdentity(
            deviceId = deviceId,
            ownerUserId = ownerUserId,
            isPrimaryAlarmDevice = isPrimary,
            lastSyncedNotificationsEnabled = lastNotif,
            lastSyncedExactAlarmAvailable = lastExact,
            lastSyncedAppVersion = lastAppVersion,
            lastSyncedOsVersion = lastOsVersion,
            lastRegisteredAtEpochMs = lastRegisteredAt,
        )
    }

    override fun getForUser(ownerUserId: String): StoredDeviceIdentity? {
        val normalized = ownerUserId.trim()
        if (normalized.isEmpty()) return null
        val current = getIdentity() ?: return null
        return current.takeIf { it.ownerUserId == normalized }
    }

    override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
        if (identity.deviceId.isBlank() || identity.ownerUserId.isBlank()) {
            return false
        }
        val editor = prefs.edit()
            .putString(KEY_DEVICE_ID, identity.deviceId.trim())
            .putString(KEY_OWNER_USER_ID, identity.ownerUserId.trim())
            .putBoolean(KEY_IS_PRIMARY_ALARM_DEVICE, identity.isPrimaryAlarmDevice)

        if (identity.lastSyncedNotificationsEnabled != null) {
            editor.putBoolean(
                KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED,
                identity.lastSyncedNotificationsEnabled,
            )
        } else {
            editor.remove(KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED)
        }

        if (identity.lastSyncedExactAlarmAvailable != null) {
            editor.putBoolean(
                KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE,
                identity.lastSyncedExactAlarmAvailable,
            )
        } else {
            editor.remove(KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE)
        }

        if (identity.lastSyncedAppVersion != null) {
            editor.putString(KEY_LAST_SYNCED_APP_VERSION, identity.lastSyncedAppVersion)
        } else {
            editor.remove(KEY_LAST_SYNCED_APP_VERSION)
        }

        if (identity.lastSyncedOsVersion != null) {
            editor.putString(KEY_LAST_SYNCED_OS_VERSION, identity.lastSyncedOsVersion)
        } else {
            editor.remove(KEY_LAST_SYNCED_OS_VERSION)
        }

        if (identity.lastRegisteredAtEpochMs != null) {
            editor.putLong(KEY_LAST_REGISTERED_AT_EPOCH_MS, identity.lastRegisteredAtEpochMs)
        } else {
            editor.remove(KEY_LAST_REGISTERED_AT_EPOCH_MS)
        }

        return editor.commit()
    }

    override fun updatePrimaryStatus(
        ownerUserId: String,
        deviceId: String,
        isPrimary: Boolean,
    ): Boolean {
        if (ownerUserId.isBlank() || deviceId.isBlank()) {
            return false
        }
        val current = getIdentity() ?: return false
        if (current.ownerUserId != ownerUserId.trim() || current.deviceId != deviceId.trim()) {
            return false
        }
        return prefs.edit()
            .putBoolean(KEY_IS_PRIMARY_ALARM_DEVICE, isPrimary)
            .commit()
    }

    override fun clear(): Boolean = prefs.edit().clear().commit()

    companion object {
        const val PREFS_NAME = "uplift_device_identity"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_OWNER_USER_ID = "owner_user_id"
        private const val KEY_IS_PRIMARY_ALARM_DEVICE = "is_primary_alarm_device"
        private const val KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED = "last_synced_notifications_enabled"
        private const val KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE = "last_synced_exact_alarm_available"
        private const val KEY_LAST_SYNCED_APP_VERSION = "last_synced_app_version"
        private const val KEY_LAST_SYNCED_OS_VERSION = "last_synced_os_version"
        private const val KEY_LAST_REGISTERED_AT_EPOCH_MS = "last_registered_at_epoch_ms"
    }
}

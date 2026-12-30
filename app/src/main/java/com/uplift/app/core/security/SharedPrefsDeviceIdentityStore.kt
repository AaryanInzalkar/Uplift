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
        return current.takeIf { it.ownerUserId.equals(normalized, ignoreCase = true) }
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

        // Atomically clear any prior revoked state and pending rotation indicator.
        editor.remove(KEY_REVOKED_OWNER_USER_ID)
            .remove(KEY_REVOKED_DEVICE_ID)
            .remove(KEY_REVOKED_AT_EPOCH_MS)
            .remove(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID)
            .remove(KEY_PENDING_PUSH_ROTATION_AT_EPOCH_MS)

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
        if (!current.ownerUserId.equals(ownerUserId.trim(), ignoreCase = true) ||
            !current.deviceId.equals(deviceId.trim(), ignoreCase = true)
        ) {
            return false
        }
        return prefs.edit()
            .putBoolean(KEY_IS_PRIMARY_ALARM_DEVICE, isPrimary)
            .commit()
    }

    override fun clear(): Boolean = prefs.edit().clear().commit()

    override fun getRevokedStateForUser(ownerUserId: String): StoredRevokedDeviceState? {
        val normalized = ownerUserId.trim()
        if (normalized.isEmpty()) return null
        val storedOwner = prefs.getString(KEY_REVOKED_OWNER_USER_ID, null)?.takeIf { it.isNotBlank() }
            ?: return null
        if (!storedOwner.equals(normalized, ignoreCase = true)) return null
        val revokedDeviceId = prefs.getString(KEY_REVOKED_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val revokedAt = prefs.getLong(KEY_REVOKED_AT_EPOCH_MS, 0L)
        return StoredRevokedDeviceState(
            ownerUserId = storedOwner,
            revokedDeviceId = revokedDeviceId,
            revokedAtEpochMs = revokedAt,
        )
    }

    override fun markRevoked(
        ownerUserId: String,
        revokedDeviceId: String,
        revokedAtEpochMs: Long,
    ): Boolean {
        val normalizedOwner = ownerUserId.trim()
        val normalizedDeviceId = revokedDeviceId.trim()
        if (normalizedOwner.isEmpty() || normalizedDeviceId.isEmpty()) {
            return false
        }
        return prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_OWNER_USER_ID)
            .remove(KEY_IS_PRIMARY_ALARM_DEVICE)
            .remove(KEY_LAST_SYNCED_NOTIFICATIONS_ENABLED)
            .remove(KEY_LAST_SYNCED_EXACT_ALARM_AVAILABLE)
            .remove(KEY_LAST_SYNCED_APP_VERSION)
            .remove(KEY_LAST_SYNCED_OS_VERSION)
            .remove(KEY_LAST_REGISTERED_AT_EPOCH_MS)
            .remove(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID)
            .remove(KEY_PENDING_PUSH_ROTATION_AT_EPOCH_MS)
            .putString(KEY_REVOKED_OWNER_USER_ID, normalizedOwner)
            .putString(KEY_REVOKED_DEVICE_ID, normalizedDeviceId)
            .putLong(KEY_REVOKED_AT_EPOCH_MS, revokedAtEpochMs)
            .commit()
    }

    override fun markPendingPushRotation(
        ownerUserId: String,
        requestedAtEpochMs: Long,
    ): Boolean {
        val normalizedOwner = ownerUserId.trim()
        if (normalizedOwner.isEmpty()) return false
        return prefs.edit()
            .putString(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID, normalizedOwner)
            .putLong(KEY_PENDING_PUSH_ROTATION_AT_EPOCH_MS, requestedAtEpochMs)
            .commit()
    }

    override fun hasPendingPushRotationForUser(ownerUserId: String): Boolean {
        val normalized = ownerUserId.trim()
        if (normalized.isEmpty()) return false
        val storedOwner = prefs.getString(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID, null)
            ?.takeIf { it.isNotBlank() }
            ?: return false
        return storedOwner.equals(normalized, ignoreCase = true)
    }

    override fun clearPendingPushRotation(ownerUserId: String): Boolean {
        val normalized = ownerUserId.trim()
        if (normalized.isEmpty()) return false
        val storedOwner = prefs.getString(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID, null)
            ?.takeIf { it.isNotBlank() }
        if (storedOwner != null && !storedOwner.equals(normalized, ignoreCase = true)) {
            return true
        }
        return prefs.edit()
            .remove(KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID)
            .remove(KEY_PENDING_PUSH_ROTATION_AT_EPOCH_MS)
            .commit()
    }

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
        private const val KEY_REVOKED_OWNER_USER_ID = "revoked_owner_user_id"
        private const val KEY_REVOKED_DEVICE_ID = "revoked_device_id"
        private const val KEY_REVOKED_AT_EPOCH_MS = "revoked_at_epoch_ms"
        private const val KEY_PENDING_PUSH_ROTATION_OWNER_USER_ID = "pending_push_rotation_owner_user_id"
        private const val KEY_PENDING_PUSH_ROTATION_AT_EPOCH_MS = "pending_push_rotation_at_epoch_ms"
    }
}

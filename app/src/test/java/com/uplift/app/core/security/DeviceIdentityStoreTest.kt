package com.uplift.app.core.security

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdentityStoreTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private var clearAll = false
            private val updates = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) updates[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) updates[key] = value
            }
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) updates[key] = value
            }
            override fun remove(key: String?) = apply {
                if (key != null) removals += key
            }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                updates.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    @Test
    fun saveReadUpdateClear_andOwnerIsolationAcrossAllEightFields() {
        val store = SharedPrefsDeviceIdentityStore(InMemorySharedPreferences())
        assertNull(store.getIdentity())
        assertNull(store.getForUser("user-1"))

        assertFalse(store.saveIdentity(StoredDeviceIdentity("", "user-1", true)))
        assertFalse(store.saveIdentity(StoredDeviceIdentity("dev-1", "   ", true)))
        assertNull(store.getIdentity())

        val fullIdentity = StoredDeviceIdentity(
            deviceId = "dev-1",
            ownerUserId = "user-1",
            isPrimaryAlarmDevice = true,
            lastSyncedNotificationsEnabled = true,
            lastSyncedExactAlarmAvailable = false,
            lastSyncedAppVersion = "1.0.0",
            lastSyncedOsVersion = "16",
            lastRegisteredAtEpochMs = 1_798_075_800_000L,
        )
        assertTrue(store.saveIdentity(fullIdentity))
        assertEquals(fullIdentity, store.getIdentity())
        assertEquals(fullIdentity, store.getForUser("user-1"))
        assertEquals(fullIdentity, store.getForUser("  user-1  "))
        assertNull(store.getForUser("other-user"))
        assertNull(store.getForUser("   "))

        // Updating optional fields to null must remove stored keys (not return stale values or defaults).
        val clearedOptional = fullIdentity.copy(
            lastSyncedNotificationsEnabled = null,
            lastSyncedExactAlarmAvailable = null,
            lastSyncedAppVersion = null,
            lastSyncedOsVersion = null,
            lastRegisteredAtEpochMs = null,
        )
        assertTrue(store.saveIdentity(clearedOptional))
        assertEquals(clearedOptional, store.getForUser("user-1"))

        // Mismatched owner or device must not mutate primary flag.
        assertFalse(store.updatePrimaryStatus("other-user", "dev-1", isPrimary = false))
        assertFalse(store.updatePrimaryStatus("user-1", "other-dev", isPrimary = false))
        assertEquals(true, store.getIdentity()?.isPrimaryAlarmDevice)

        assertTrue(store.updatePrimaryStatus("user-1", "dev-1", isPrimary = false))
        assertEquals(false, store.getIdentity()?.isPrimaryAlarmDevice)

        assertTrue(store.clear())
        assertNull(store.getIdentity())
        assertNull(store.getForUser("user-1"))
    }

    @Test
    fun storedDeviceIdentity_containsExactEightApprovedFieldsAndZeroTokenOrHashFields() {
        val fieldNames = StoredDeviceIdentity::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name.lowercase() }
        assertTrue(
            "StoredDeviceIdentity must contain zero token/hash/fcm fields; found=$fieldNames",
            fieldNames.none { name -> "token" in name || "hash" in name || "fcm" in name },
        )
        assertEquals(
            setOf(
                "deviceid",
                "owneruserid",
                "isprimaryalarmdevice",
                "lastsyncednotificationsenabled",
                "lastsyncedexactalarmavailable",
                "lastsyncedappversion",
                "lastsyncedosversion",
                "lastregisteredatepochms",
            ),
            fieldNames.toSet(),
        )
    }

    @Test
    fun markRevoked_atomicallyClearsActiveIdentityAndPendingRotation_andPreservesRevokedDeviceId() {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val identity = StoredDeviceIdentity(
            deviceId = "dev-revoked-1",
            ownerUserId = "user-1",
            isPrimaryAlarmDevice = true,
            lastSyncedNotificationsEnabled = true,
            lastSyncedExactAlarmAvailable = true,
            lastSyncedAppVersion = "1.0.0",
            lastSyncedOsVersion = "16",
            lastRegisteredAtEpochMs = 1_000L,
        )
        assertTrue(store.saveIdentity(identity))
        assertTrue(store.markPendingPushRotation("user-1", 1_500L))
        assertTrue(store.hasPendingPushRotationForUser("user-1"))

        assertFalse(store.markRevoked(" ", "dev-revoked-1", 2_000L))
        assertFalse(store.markRevoked("user-1", " ", 2_000L))

        assertTrue(store.markRevoked("user-1", "dev-revoked-1", 2_000L))
        assertNull(store.getIdentity())
        assertNull(store.getForUser("user-1"))
        assertFalse(store.hasPendingPushRotationForUser("user-1"))
        assertEquals(
            StoredRevokedDeviceState("user-1", "dev-revoked-1", 2_000L),
            store.getRevokedStateForUser("user-1"),
        )
        assertNull(store.getRevokedStateForUser("user-2"))

        // Zero token/hash/fcm keys stored in preferences.
        assertTrue(prefs.all.keys.none { k -> "token" in k.lowercase() || "hash" in k.lowercase() || "fcm" in k.lowercase() })

        // Saving a fresh identity atomically clears revoked state.
        assertTrue(store.saveIdentity(identity.copy(deviceId = "dev-2")))
        assertNull(store.getRevokedStateForUser("user-1"))
        assertEquals("dev-2", store.getForUser("user-1")?.deviceId)
    }

    @Test
    fun pendingPushRotation_isOwnerIsolated_clearedOnSaveAndClear_andStoresNoTokens() {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        assertFalse(store.markPendingPushRotation("  ", 100L))
        assertTrue(store.markPendingPushRotation("user-a", 100L))
        assertTrue(store.hasPendingPushRotationForUser("user-a"))
        assertTrue(store.hasPendingPushRotationForUser(" user-a "))
        assertFalse(store.hasPendingPushRotationForUser("user-b"))

        // Clearing for a different user must not erase user-a's flag.
        assertTrue(store.clearPendingPushRotation("user-b"))
        assertTrue(store.hasPendingPushRotationForUser("user-a"))

        // Zero token/hash/fcm keys stored in preferences.
        assertTrue(prefs.all.keys.none { k -> "token" in k.lowercase() || "hash" in k.lowercase() || "fcm" in k.lowercase() })

        assertTrue(store.clearPendingPushRotation("user-a"))
        assertFalse(store.hasPendingPushRotationForUser("user-a"))

        assertTrue(store.markPendingPushRotation("user-a", 200L))
        assertTrue(store.clear())
        assertFalse(store.hasPendingPushRotationForUser("user-a"))
        assertNull(store.getRevokedStateForUser("user-a"))
    }

    @Test
    fun mixedCaseUuidOwnerAndDeviceLookups_matchSameAccountAndRejectOtherAccount() {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val lowerUser = "11111111-1111-4111-8111-111111111111"
        val upperUser = "11111111-1111-4111-8111-111111111111".uppercase()
        val otherUser = "22222222-2222-4222-8222-222222222222"
        val lowerDev = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val upperDev = lowerDev.uppercase()

        assertTrue(store.saveIdentity(StoredDeviceIdentity(lowerDev, lowerUser, isPrimaryAlarmDevice = true)))
        assertEquals(lowerDev, store.getForUser(upperUser)?.deviceId)
        assertNull(store.getForUser(otherUser))

        assertTrue(store.updatePrimaryStatus(upperUser, upperDev, isPrimary = false))
        assertEquals(false, store.getForUser(lowerUser)?.isPrimaryAlarmDevice)
        assertFalse(store.updatePrimaryStatus(otherUser, upperDev, isPrimary = true))

        assertTrue(store.markPendingPushRotation(lowerUser, 500L))
        assertTrue(store.hasPendingPushRotationForUser(upperUser))
        assertFalse(store.hasPendingPushRotationForUser(otherUser))
        assertTrue(store.clearPendingPushRotation(otherUser))
        assertTrue(store.hasPendingPushRotationForUser(lowerUser))
        assertTrue(store.clearPendingPushRotation(upperUser))
        assertFalse(store.hasPendingPushRotationForUser(lowerUser))

        assertTrue(store.markRevoked(lowerUser, lowerDev, 900L))
        assertEquals(lowerDev, store.getRevokedStateForUser(upperUser)?.revokedDeviceId)
        assertNull(store.getRevokedStateForUser(otherUser))
    }
}

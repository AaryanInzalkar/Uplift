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
}

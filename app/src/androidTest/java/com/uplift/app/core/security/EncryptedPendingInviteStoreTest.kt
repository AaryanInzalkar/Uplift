package com.uplift.app.core.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.uplift.app.core.config.AppConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class EncryptedPendingInviteStoreTest {

    private class MutableClock(var instant: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = instant
    }

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var cryptoManager: AeadCryptoManager
    private lateinit var clock: MutableClock
    private lateinit var store: EncryptedPendingInviteStore

    private val rawToken = "AbCdEf1234567890_-xy"

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fileName = "test_pending_invite_${System.nanoTime()}"
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { context.preferencesDataStoreFile(fileName) },
        )
        cryptoManager = AeadCryptoManager(context)
        clock = MutableClock(Instant.parse("2026-12-23T12:00:00Z"))
        store = EncryptedPendingInviteStore(dataStore, cryptoManager, AppConfig(), clock)
    }

    @After
    fun tearDown() {
        runBlocking { dataStore.edit { it.clear() } }
        scope.cancel()
    }

    @Test
    fun pendingInvite_roundTripsEncryptedAndNotPlaintext() = runBlocking {
        store.savePendingToken(token = rawToken, currentUserId = null)

        val storedCipher = dataStore.data.first()[EncryptedPendingInviteStore.PENDING_INVITE_KEY]
        assertTrue(storedCipher != null && !storedCipher.contains(rawToken))

        val loaded = store.peekForUser(activeUserId = "user-b")
        assertEquals(PendingInviteLoadResult.Valid(rawToken), loaded)
    }

    @Test
    fun pendingInvite_expiresAfter30MinutesAndSelfClears() = runBlocking {
        store.savePendingToken(token = rawToken, currentUserId = null)
        clock.instant = clock.instant.plusSeconds(31L * 60L)

        val loaded = store.peekForUser(activeUserId = "user-a")
        assertEquals(PendingInviteLoadResult.Expired, loaded)
        assertNull(dataStore.data.first()[EncryptedPendingInviteStore.PENDING_INVITE_KEY])
    }

    @Test
    fun pendingInvite_ownerMismatchDiscardedForDifferentAccount() = runBlocking {
        store.savePendingToken(token = rawToken, currentUserId = "user-a")

        val loadedForB = store.peekForUser(activeUserId = "user-b")
        assertEquals(PendingInviteLoadResult.None, loadedForB)
        assertNull(dataStore.data.first()[EncryptedPendingInviteStore.PENDING_INVITE_KEY])
    }

    @Test
    fun pendingInvite_corruptedOrWrongAadCiphertextClearsSafely() = runBlocking {
        val wrongAadCipher = cryptoManager.encrypt(
            rawToken.toByteArray(Charsets.UTF_8),
            EncryptedSessionManager.SESSION_AAD,
        )
        dataStore.edit { prefs ->
            prefs[EncryptedPendingInviteStore.PENDING_INVITE_KEY] = wrongAadCipher
        }

        val loaded = store.peekForUser(activeUserId = "user-a")
        assertEquals(PendingInviteLoadResult.Expired, loaded)
        assertNull(dataStore.data.first()[EncryptedPendingInviteStore.PENDING_INVITE_KEY])
    }
}

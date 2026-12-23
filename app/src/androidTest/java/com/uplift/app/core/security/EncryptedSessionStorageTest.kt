package com.uplift.app.core.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

@RunWith(AndroidJUnit4::class)
class EncryptedSessionStorageTest {

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var cryptoManager: AeadCryptoManager
    private lateinit var barrierStore: SharedPrefsBarrierStateStore
    private lateinit var sessionManager: EncryptedSessionManager
    private lateinit var codeVerifierCache: EncryptedCodeVerifierCache

    private val testSession = UserSession(
        accessToken = "test_access_token_value",
        refreshToken = "test_refresh_token_value",
        expiresIn = 3600L,
        tokenType = "bearer",
    )

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fileName = "test_secure_auth_${System.nanoTime()}"
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { context.preferencesDataStoreFile(fileName) },
        )
        barrierStore = SharedPrefsBarrierStateStore(context)
        barrierStore.commitState(cleanupInProgress = false, lastActiveUserId = null, failedStageName = null)
        cryptoManager = AeadCryptoManager(context)
        sessionManager = EncryptedSessionManager(dataStore, cryptoManager, barrierStore)
        codeVerifierCache = EncryptedCodeVerifierCache(dataStore, cryptoManager)
    }

    @After
    fun tearDown() {
        runBlocking {
            dataStore.edit { it.clear() }
        }
        barrierStore.commitState(cleanupInProgress = false, lastActiveUserId = null, failedStageName = null)
        scope.cancel()
    }

    @Test
    fun sessionAndPkceVerifier_roundTripEncryptedAndNotPlaintext() = runBlocking {
        sessionManager.saveSession(testSession)
        codeVerifierCache.saveCodeVerifier("pkce_secret_verifier_123")

        val storedCipher = dataStore.data.first()[EncryptedSessionManager.SESSION_KEY]
        assertNotNull(storedCipher)
        assertTrue(!storedCipher!!.contains(testSession.accessToken))
        assertTrue(!storedCipher.contains(testSession.refreshToken))

        val loadedSession = sessionManager.loadSession()
        assertNotNull(loadedSession)
        assertEquals(testSession.accessToken, loadedSession!!.accessToken)
        assertEquals(testSession.refreshToken, loadedSession.refreshToken)
        assertEquals(testSession.expiresAt, loadedSession.expiresAt)

        assertEquals("pkce_secret_verifier_123", codeVerifierCache.loadCodeVerifier())
    }

    @Test
    fun corruptedDataStoreCiphertext_recoversSafelyAndWipesEntry() = runBlocking {
        dataStore.edit { prefs ->
            prefs[EncryptedSessionManager.SESSION_KEY] = "NOT_VALID_CIPHERTEXT!!!"
            prefs[EncryptedCodeVerifierCache.CODE_VERIFIER_KEY] = "YWJjZA=="
        }

        assertNull(sessionManager.loadSession())
        assertNull(dataStore.data.first()[EncryptedSessionManager.SESSION_KEY])

        assertNull(codeVerifierCache.loadCodeVerifier())
        assertNull(dataStore.data.first()[EncryptedCodeVerifierCache.CODE_VERIFIER_KEY])

        // Storage remains usable after corruption recovery.
        sessionManager.saveSession(testSession)
        assertEquals(testSession.accessToken, sessionManager.loadSession()?.accessToken)
    }

    @Test
    fun corruptedKeysetPrefs_recoversKeystoreAndWipesUnreadableCiphertext() = runBlocking {
        sessionManager.saveSession(testSession)
        assertNotNull(dataStore.data.first()[EncryptedSessionManager.SESSION_KEY])

        // Corrupt the persisted Tink keyset JSON synchronously.
        context.getSharedPreferences(AeadCryptoManager.KEYSET_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(AeadCryptoManager.KEYSET_NAME, "deadbeef-corrupted-keyset")
            .commit()

        val freshCrypto = AeadCryptoManager(context)
        val freshSessionManager = EncryptedSessionManager(dataStore, freshCrypto, barrierStore)

        // Old unreadable ciphertext must be cleared and a new session must encrypt cleanly.
        assertNull(freshSessionManager.loadSession())
        assertNull(dataStore.data.first()[EncryptedSessionManager.SESSION_KEY])

        freshSessionManager.saveSession(testSession)
        assertEquals(testSession.accessToken, freshSessionManager.loadSession()?.accessToken)
    }

    @Test
    fun barrierDirtyFlag_blocksSessionLoadFailClosed() = runBlocking {
        sessionManager.saveSession(testSession)
        barrierStore.commitState(cleanupInProgress = true, lastActiveUserId = "user-a", failedStageName = "CLEAR_ROOM_DB")

        assertNull(sessionManager.loadSession())
    }

    @Test
    fun deletedKeystoreMasterKeyAlias_recoversAndWipesUnreadableCiphertext() = runBlocking {
        sessionManager.saveSession(testSession)
        assertNotNull(dataStore.data.first()[EncryptedSessionManager.SESSION_KEY])

        // Delete ONLY the Android Keystore master key alias while keeping Tink keyset prefs intact.
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        assertTrue(keyStore.containsAlias(AeadCryptoManager.KEYSTORE_ALIAS))
        keyStore.deleteEntry(AeadCryptoManager.KEYSTORE_ALIAS)

        val freshCrypto = AeadCryptoManager(context)
        val freshSessionManager = EncryptedSessionManager(dataStore, freshCrypto, barrierStore)

        // Old ciphertext cannot decrypt under the new master key, so it must be wiped cleanly.
        assertNull(freshSessionManager.loadSession())
        assertNull(dataStore.data.first()[EncryptedSessionManager.SESSION_KEY])

        freshSessionManager.saveSession(testSession)
        assertEquals(testSession.accessToken, freshSessionManager.loadSession()?.accessToken)
    }
}

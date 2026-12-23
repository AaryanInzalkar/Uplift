package com.uplift.app.core.security

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Custom `supabase-kt 3.1.4` [SessionManager] storing sessions inside Tink-encrypted
 * Jetpack DataStore (`uplift_secure_auth`).
 *
 * Verified requirements:
 * - `Json { encodeDefaults = true }` is mandatory so `UserSession` default fields
 *   (including `expiresAt`) round-trip accurately.
 * - Checks [BarrierStateStore.isCleanupInProgress] BEFORE returning any session to prevent
 *   `ProcessLifecycleOwner` foreground reloads from exposing stale tokens during cleanup.
 * - Never logs tokens or serialized session payloads.
 */
@Singleton
class EncryptedSessionManager @Inject constructor(
    @Named("secureAuthDataStore") private val dataStore: DataStore<Preferences>,
    private val cryptoManager: AeadCryptoManager,
    private val barrierStateStore: BarrierStateStore,
) : SessionManager {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    init {
        cryptoManager.registerKeysetResetListener {
            runBlocking {
                runCatching { clearAllEncryptedAuth() }
            }
        }
    }

    override suspend fun saveSession(session: UserSession) {
        if (barrierStateStore.isCleanupInProgress) {
            return
        }
        val serialized = json.encodeToString(session).toByteArray(Charsets.UTF_8)
        val encrypted = cryptoManager.encrypt(serialized, SESSION_AAD)
        dataStore.edit { prefs ->
            prefs[SESSION_KEY] = encrypted
        }
    }

    override suspend fun loadSession(): UserSession? {
        if (barrierStateStore.isCleanupInProgress) {
            return null
        }
        val encrypted = dataStore.data.first()[SESSION_KEY] ?: return null
        return when (val result = cryptoManager.decrypt(encrypted, SESSION_AAD)) {
            is DecryptResult.Success -> {
                try {
                    json.decodeFromString<UserSession>(result.plaintext.toString(Charsets.UTF_8))
                } catch (_: Exception) {
                    deleteSession()
                    null
                }
            }
            is DecryptResult.Corrupted -> {
                deleteSession()
                null
            }
        }
    }

    override suspend fun deleteSession() {
        dataStore.edit { prefs ->
            prefs.remove(SESSION_KEY)
        }
    }

    suspend fun clearAllEncryptedAuth() {
        dataStore.edit { prefs ->
            prefs.clear()
        }
    }

    companion object {
        val SESSION_KEY = stringPreferencesKey("encrypted_user_session")
        val SESSION_AAD = "uplift.auth.session.v1".toByteArray(Charsets.UTF_8)
    }
}

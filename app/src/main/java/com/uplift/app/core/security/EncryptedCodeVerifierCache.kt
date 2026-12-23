package com.uplift.app.core.security

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.jan.supabase.auth.CodeVerifierCache
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Encrypted PKCE [CodeVerifierCache] stored in the same Tink-encrypted DataStore
 * (`uplift_secure_auth`) using distinct AEAD Associated Data.
 */
@Singleton
class EncryptedCodeVerifierCache @Inject constructor(
    @Named("secureAuthDataStore") private val dataStore: DataStore<Preferences>,
    private val cryptoManager: AeadCryptoManager,
) : CodeVerifierCache {

    override suspend fun saveCodeVerifier(codeVerifier: String) {
        val encrypted = cryptoManager.encrypt(
            plaintext = codeVerifier.toByteArray(Charsets.UTF_8),
            associatedData = PKCE_AAD,
        )
        dataStore.edit { prefs ->
            prefs[CODE_VERIFIER_KEY] = encrypted
        }
    }

    override suspend fun loadCodeVerifier(): String? {
        val encrypted = dataStore.data.first()[CODE_VERIFIER_KEY] ?: return null
        return when (val result = cryptoManager.decrypt(encrypted, PKCE_AAD)) {
            is DecryptResult.Success -> result.plaintext.toString(Charsets.UTF_8)
            is DecryptResult.Corrupted -> {
                deleteCodeVerifier()
                null
            }
        }
    }

    override suspend fun deleteCodeVerifier() {
        dataStore.edit { prefs ->
            prefs.remove(CODE_VERIFIER_KEY)
        }
    }

    companion object {
        val CODE_VERIFIER_KEY = stringPreferencesKey("encrypted_pkce_verifier")
        val PKCE_AAD = "uplift.auth.pkce.v1".toByteArray(Charsets.UTF_8)
    }
}

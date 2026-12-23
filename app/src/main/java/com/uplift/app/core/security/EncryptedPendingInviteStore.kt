package com.uplift.app.core.security

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.uplift.app.core.config.AppConfig
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Clock
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Serializable
data class PendingInviteEnvelope(
    val token: String,
    val expiresAtEpochMs: Long,
    val ownerUserId: String? = null,
)

sealed interface PendingInviteLoadResult {
    data object None : PendingInviteLoadResult
    data class Valid(val token: String) : PendingInviteLoadResult
    data object Expired : PendingInviteLoadResult
}

/**
 * Process-death-safe, short-lived Tink-encrypted store for a pending Circle invite token
 * (Requirement C).
 *
 * Security invariants:
 * - Stored in the existing `uplift_secure_auth` DataStore with a dedicated key and distinct AEAD AAD.
 * - Strictly expires after [AppConfig.pendingInviteDeepLinkTtlMinutes] (30 min).
 * - If captured while authenticated as User A (`ownerUserId = A`), silently discarded for User B.
 * - Cleared automatically on logout/account switch (`clearAllEncryptedAuth`), Tink keyset reset,
 *   expiry, corruption, Accept & Join, or Decline.
 * - Never persisted in Room, Navigation args, `SavedStateHandle`, or logs.
 */
@Singleton
class EncryptedPendingInviteStore @Inject constructor(
    @Named("secureAuthDataStore") private val dataStore: DataStore<Preferences>,
    private val cryptoManager: AeadCryptoManager,
    private val appConfig: AppConfig,
    private val clock: Clock,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun savePendingToken(token: String, currentUserId: String?) {
        val ttlMs = appConfig.pendingInviteDeepLinkTtlMinutes * 60_000L
        val envelope = PendingInviteEnvelope(
            token = token,
            expiresAtEpochMs = clock.millis() + ttlMs,
            ownerUserId = currentUserId,
        )
        val encrypted = cryptoManager.encrypt(
            plaintext = json.encodeToString(envelope).toByteArray(Charsets.UTF_8),
            associatedData = PENDING_INVITE_AAD,
        )
        dataStore.edit { prefs ->
            prefs[PENDING_INVITE_KEY] = encrypted
        }
    }

    suspend fun hasPendingToken(): Boolean =
        dataStore.data.first()[PENDING_INVITE_KEY] != null

    /**
     * Reads the pending invite token without clearing a valid entry (so `JoinCircleScreen` can
     * survive configuration change / process death before the user taps Accept or Decline).
     * Automatically clears corrupted, expired, or cross-account entries.
     */
    suspend fun peekForUser(activeUserId: String): PendingInviteLoadResult {
        val encrypted = dataStore.data.first()[PENDING_INVITE_KEY]
            ?: return PendingInviteLoadResult.None

        val envelope = when (val result = cryptoManager.decrypt(encrypted, PENDING_INVITE_AAD)) {
            is DecryptResult.Success -> {
                try {
                    json.decodeFromString<PendingInviteEnvelope>(
                        result.plaintext.toString(Charsets.UTF_8),
                    )
                } catch (_: Exception) {
                    clear()
                    return PendingInviteLoadResult.Expired
                }
            }
            is DecryptResult.Corrupted -> {
                clear()
                return PendingInviteLoadResult.Expired
            }
        }

        // Cross-account isolation: User B must never inherit a link captured under User A.
        if (envelope.ownerUserId != null && envelope.ownerUserId != activeUserId) {
            clear()
            return PendingInviteLoadResult.None
        }

        if (clock.millis() >= envelope.expiresAtEpochMs) {
            clear()
            return PendingInviteLoadResult.Expired
        }

        return PendingInviteLoadResult.Valid(envelope.token)
    }

    suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(PENDING_INVITE_KEY)
        }
    }

    companion object {
        val PENDING_INVITE_KEY = stringPreferencesKey("encrypted_pending_circle_invite")
        val PENDING_INVITE_AAD = "uplift.circle.pending_invite.v1".toByteArray(Charsets.UTF_8)
    }
}

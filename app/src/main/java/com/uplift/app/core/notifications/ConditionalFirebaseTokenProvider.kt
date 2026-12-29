package com.uplift.app.core.notifications

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.uplift.app.BuildConfig
import com.uplift.app.data.remote.api.RemoteApiValidators
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Thrown when Firebase is unconfigured in a release build (fail-closed policy).
 */
class FirebaseMessagingNotConfiguredException :
    IllegalStateException("Firebase Messaging is not configured for this build.")

/**
 * Thrown when Firebase is configured but token fetch/rotation fails or returns an invalid token.
 * Never includes raw token values or substrings in its message.
 */
class FcmTokenUnavailableException(
    message: String = "Unable to retrieve push registration token.",
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal interface FirebaseMessagingClient {
    fun isConfigured(): Boolean
    suspend fun fetchToken(): String
    suspend fun deleteToken()
}

internal class AndroidFirebaseMessagingClient(
    context: Context,
) : FirebaseMessagingClient {
    private val appContext = context.applicationContext

    override fun isConfigured(): Boolean = FirebaseApp.getApps(appContext).isNotEmpty()

    override suspend fun fetchToken(): String =
        FirebaseMessaging.getInstance().token.awaitCancellable()

    override suspend fun deleteToken() {
        FirebaseMessaging.getInstance().deleteToken().awaitCancellable()
    }
}

private suspend fun <T> Task<T>.awaitCancellable(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            val error = task.exception
            when {
                error != null -> continuation.resumeWithException(error)
                task.isCanceled -> continuation.cancel()
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    continuation.resume(task.result as T)
                }
            }
        }
    }

/**
 * Environment-aware [FcmTokenProvider] preserving the existing 2-method interface unchanged.
 *
 * Failure policy matrix:
 * - Unconfigured + Debug: delegates to [MockFcmTokenProvider] (dev fallback permitted).
 * - Unconfigured + Release: throws [FirebaseMessagingNotConfiguredException] (fail closed).
 * - Configured + fetch/rotate succeeds: validates and returns Firebase token.
 * - Configured + fetch/rotate fails (or invalid token): throws [FcmTokenUnavailableException]
 *   and NEVER falls back to mock tokens in either Debug or Release.
 *
 * Cancellation and fatal [Error]s always propagate unswallowed. Raw tokens are never logged
 * or embedded in exception messages.
 */
@Singleton
class ConditionalFirebaseTokenProvider internal constructor(
    private val firebaseClient: FirebaseMessagingClient,
    private val mockProvider: FcmTokenProvider,
    private val isDebugBuild: Boolean,
) : FcmTokenProvider {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        mockProvider: MockFcmTokenProvider,
    ) : this(
        firebaseClient = AndroidFirebaseMessagingClient(context),
        mockProvider = mockProvider,
        isDebugBuild = BuildConfig.DEBUG,
    )

    override suspend fun getToken(): String {
        if (!firebaseClient.isConfigured()) {
            return if (isDebugBuild) {
                mockProvider.getToken()
            } else {
                throw FirebaseMessagingNotConfiguredException()
            }
        }
        return fetchAndValidateFirebaseToken()
    }

    override suspend fun rotateToken(): String {
        if (!firebaseClient.isConfigured()) {
            return if (isDebugBuild) {
                mockProvider.rotateToken()
            } else {
                throw FirebaseMessagingNotConfiguredException()
            }
        }
        try {
            firebaseClient.deleteToken()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            throw FcmTokenUnavailableException("Unable to rotate push registration token.", e)
        }
        return fetchAndValidateFirebaseToken()
    }

    private suspend fun fetchAndValidateFirebaseToken(): String {
        val raw = try {
            firebaseClient.fetchToken()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            throw FcmTokenUnavailableException("Unable to retrieve push registration token.", e)
        }
        val trimmed = raw.trim()
        if (
            trimmed.isEmpty() ||
            trimmed.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH ||
            trimmed.any { it.isWhitespace() }
        ) {
            throw FcmTokenUnavailableException("Received invalid push registration token.")
        }
        return trimmed
    }
}

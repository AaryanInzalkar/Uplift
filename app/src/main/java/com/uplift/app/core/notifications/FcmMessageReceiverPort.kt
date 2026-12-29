package com.uplift.app.core.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Port receiving strictly validated FCM alarm command hints.
 *
 * Durability contract (for 3.D.2+ implementations):
 * - MUST perform only fast local operations (e.g., Room lookup, DataStore flag write,
 *   `WorkManager.enqueueUniqueWork(...).await()` waiting for `Operation.State.SUCCESS`).
 * - MUST NEVER perform network requests or wait for server reconciliation inside this port.
 * - MUST NOT claim enqueue durability until `Operation` completion succeeds.
 */
interface FcmDataIngressPort {
    suspend fun onValidAlarmPayload(payload: FcmAlarmPayload)
}

/**
 * Port receiving OS/Firebase-initiated FCM token rotations (`FirebaseMessagingService.onNewToken`).
 *
 * Separate from [FcmTokenProvider] so client-side token fetching remains minimal and unchanged.
 * Same fast local-only durability contract as [FcmDataIngressPort].
 */
interface FcmTokenRotationPort {
    suspend fun onNewFcmToken(newToken: String)
}

sealed interface FcmCallbackHandoffResult {
    data object Completed : FcmCallbackHandoffResult
    data object TimedOut : FcmCallbackHandoffResult
    data class Failed(val exceptionType: String) : FcmCallbackHandoffResult
}

/**
 * Bounded synchronous executor for local-only handoff work invoked from
 * [UpliftFirebaseMessagingService] on Firebase's background executor thread.
 */
interface FcmCallbackExecutor {
    fun executeLocalHandoff(
        timeoutMs: Long = DEFAULT_LOCAL_HANDOFF_TIMEOUT_MS,
        block: suspend () -> Unit,
    ): FcmCallbackHandoffResult

    companion object {
        const val DEFAULT_LOCAL_HANDOFF_TIMEOUT_MS = 2_000L
    }
}

/**
 * Executes a short, bounded local handoff on the calling Firebase background thread.
 *
 * Cooperative-timeout contract:
 * - The timeout relies on cooperative coroutine cancellation (`withTimeout`).
 * - `withTimeout` cannot forcibly terminate uncooperative blocking I/O.
 * - `runBlocking` may exceed the nominal `timeoutMs` if the invoked block does not cooperate.
 * - A [FcmCallbackHandoffResult.TimedOut] result does not prove that a concurrent local side
 *   effect did not commit at the timeout boundary.
 * - Future WorkManager integrations MUST use suspending completion APIs such as
 *   `Operation.await()`, never blocking `Operation.result.get()`.
 *
 * Exception-isolation guarantees:
 * - Returns [FcmCallbackHandoffResult.TimedOut] on [TimeoutCancellationException].
 * - Rethrows any non-timeout [CancellationException].
 * - Captures non-fatal [Exception] into [FcmCallbackHandoffResult.Failed] using class name only
 *   (never logging exception messages that could contain raw tokens or payloads).
 * - NEVER catches [Throwable] or [Error] so fatal JVM errors propagate normally.
 */
@Singleton
class BoundedLocalFcmCallbackExecutor @Inject constructor() : FcmCallbackExecutor {
    override fun executeLocalHandoff(
        timeoutMs: Long,
        block: suspend () -> Unit,
    ): FcmCallbackHandoffResult {
        require(timeoutMs > 0L) { "timeoutMs must be > 0" }
        return try {
            runBlocking {
                withTimeout(timeoutMs) {
                    block()
                }
            }
            FcmCallbackHandoffResult.Completed
        } catch (_: TimeoutCancellationException) {
            FcmCallbackHandoffResult.TimedOut
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            FcmCallbackHandoffResult.Failed(e::class.java.simpleName.ifBlank { "Exception" })
        }
    }
}

/**
 * Subphase 3.D.1 safe no-op ingress port. Replaced in Subphase 3.D.2.
 */
@Singleton
class NoOpFcmDataIngressPort @Inject constructor() : FcmDataIngressPort {
    override suspend fun onValidAlarmPayload(payload: FcmAlarmPayload) = Unit
}

/**
 * Subphase 3.D.1 safe no-op token rotation port. Replaced in Subphase 3.D.3.
 */
@Singleton
class NoOpFcmTokenRotationPort @Inject constructor() : FcmTokenRotationPort {
    override suspend fun onNewFcmToken(newToken: String) = Unit
}

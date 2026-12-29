package com.uplift.app.platform.alarm.remote

import android.os.SystemClock
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.SenderAlarmRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Result of a single foreground sender-alarm refresh trigger evaluation.
 */
sealed interface ForegroundRefreshTriggerOutcome {
    data object SkippedUnauthenticated : ForegroundRefreshTriggerOutcome
    data object SkippedAccountFence : ForegroundRefreshTriggerOutcome
    data object SkippedCooldown : ForegroundRefreshTriggerOutcome
    data object SkippedFresh : ForegroundRefreshTriggerOutcome
    data object DispatchedPendingRecovery : ForegroundRefreshTriggerOutcome
    data object DispatchedStaleRefresh : ForegroundRefreshTriggerOutcome
    data class FailedRequestRefresh(val error: AppError) : ForegroundRefreshTriggerOutcome
    data class FailedDispatch(val cause: Throwable) : ForegroundRefreshTriggerOutcome
}

/**
 * Triggers sender-side remote-alarm refreshes when the app enters the foreground or
 * completes account-ready authentication, delegating all network execution to WorkManager
 * via [SenderAlarmRefreshScheduler].
 */
interface SenderAlarmForegroundRefreshTrigger {
    /**
     * Launches [triggerIfNeeded] internally on `@Named("applicationScope")` so navigation
     * or ViewModel disposal (e.g., `popUpTo(0)` after login/bootstrap) cannot cancel an
     * in-flight Room generation commit or WorkManager enqueue.
     */
    fun triggerAsync()

    /**
     * Evaluates the durable sender-refresh ledger, enforces account fencing and monotonic
     * cooldown, and dispatches through [SenderAlarmRefreshScheduler] when pending or stale.
     */
    suspend fun triggerIfNeeded(): ForegroundRefreshTriggerOutcome
}

/**
 * Default WorkManager-only implementation of [SenderAlarmForegroundRefreshTrigger].
 *
 * Concurrency, fencing, and durability invariants:
 * - **WorkManager-only (D1):** Performs zero direct HTTP calls and introduces no second
 *   execution engine. All refreshes flow through [SenderAlarmRefreshScheduler.enqueuePendingRefresh]
 *   preserving `NetworkType.CONNECTED` constraints, exponential backoff, and account-tag cleanup.
 * - **Bounded memory:** Stores at most a single [LastDispatchRecord] in an [AtomicReference]
 *   (O(1) memory across arbitrary account switches), never an unbounded map keyed by
 *   `(owner, transitionGeneration)`.
 * - **Cooldown scope:** Records [LastDispatchRecord] ONLY after a successful WorkManager
 *   enqueue (`DispatchedPendingRecovery` or `DispatchedStaleRefresh`). Never records cooldown
 *   for `SkippedFresh`, `SkippedUnauthenticated`, `SkippedAccountFence`, failed requests,
 *   or failed enqueues.
 * - **Lock ordering:** Strictly preserves
 *   `cleanupPersistenceLock -> cleanupGate(shared) -> Room transaction`.
 *   `cleanupPersistenceLock` is NEVER held across WorkManager enqueue I/O.
 * - **Honest account-switch micro-window:** Re-checking [isFenceIntact] immediately before
 *   [SenderAlarmRefreshScheduler.enqueuePendingRefresh] narrows the post-Room switch window
 *   but cannot eliminate the irreducible micro-window before `enqueueUniqueWork().await()`
 *   completes. The definitive security boundary remains [SenderAlarmRefreshWorkerExecutor]
 *   and [SenderAlarmRefreshCoordinator], which fail closed with zero HTTP calls and zero
 *   Room writes for stale accounts.
 * - **WorkManager `RUNNING` liveness:** Preserves the scheduler's behavior of appending a
 *   follow-up worker when an earlier worker is `RUNNING`; cooldown suppresses subsequent
 *   rapid foreground attempts.
 * - **Benign FCM race:** Stale check-then-act (`getRefreshState` -> `requestRefresh`) is
 *   intentionally non-atomic; concurrent FCM `ALARM_STATUS_UPDATED` ingress can cause one
 *   redundant generation increment with zero lost updates or security impact.
 * - **Wall vs. monotonic clocks:** Uses wall-clock [Clock] for durable freshness
 *   ([freshnessWindowMs])—treating backward wall-clock jumps (`nowMs < lastCompletedAtEpochMs`)
 *   as stale—and [monotonicTimeMs] for rapid-trigger cooldown ([minTriggerIntervalMs]).
 * - **Cancellation:** Always propagates [CancellationException] unswallowed.
 */
@Singleton
class DefaultSenderAlarmForegroundRefreshTrigger internal constructor(
    private val senderAlarmRepository: SenderAlarmRepository,
    private val senderAlarmRefreshScheduler: SenderAlarmRefreshScheduler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val clock: Clock,
    @Named("applicationScope") private val applicationScope: CoroutineScope,
    private val monotonicTimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val freshnessWindowMs: Long = DEFAULT_FRESHNESS_WINDOW_MS,
    private val minTriggerIntervalMs: Long = DEFAULT_MIN_TRIGGER_INTERVAL_MS,
) : SenderAlarmForegroundRefreshTrigger {

    @Inject
    constructor(
        senderAlarmRepository: SenderAlarmRepository,
        senderAlarmRefreshScheduler: SenderAlarmRefreshScheduler,
        accountTransitionBarrier: AccountTransitionBarrier,
        authRepository: AuthRepository,
        clock: Clock,
        @Named("applicationScope") applicationScope: CoroutineScope,
    ) : this(
        senderAlarmRepository = senderAlarmRepository,
        senderAlarmRefreshScheduler = senderAlarmRefreshScheduler,
        accountTransitionBarrier = accountTransitionBarrier,
        authRepository = authRepository,
        clock = clock,
        applicationScope = applicationScope,
        monotonicTimeMs = { SystemClock.elapsedRealtime() },
        freshnessWindowMs = DEFAULT_FRESHNESS_WINDOW_MS,
        minTriggerIntervalMs = DEFAULT_MIN_TRIGGER_INTERVAL_MS,
    )

    private data class LastDispatchRecord(
        val ownerUserId: String,
        val transitionGeneration: Long,
        val dispatchedAtMonoMs: Long,
    )

    private val perAccountLocks = ConcurrentHashMap<String, Mutex>()
    private val lastDispatchRecord = AtomicReference<LastDispatchRecord?>(null)

    init {
        require(freshnessWindowMs > 0L) { "freshnessWindowMs must be > 0" }
        require(minTriggerIntervalMs >= 0L) { "minTriggerIntervalMs must be >= 0" }
    }

    override fun triggerAsync() {
        applicationScope.launch {
            try {
                triggerIfNeeded()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Fail closed without crashing the process on unexpected pre-lock runtime failures.
            }
        }
    }

    override suspend fun triggerIfNeeded(): ForegroundRefreshTriggerOutcome {
        val rawAuthUser = authRepository.currentUserIdOrNull()?.trim()
        if (rawAuthUser.isNullOrEmpty() || !RemoteApiValidators.isValidUuid(rawAuthUser)) {
            return ForegroundRefreshTriggerOutcome.SkippedUnauthenticated
        }
        val owner = rawAuthUser.lowercase()
        val transitionGen = accountTransitionBarrier.currentTransitionGeneration()
        if (!isFenceIntact(owner, transitionGen)) {
            return ForegroundRefreshTriggerOutcome.SkippedAccountFence
        }

        val mutex = perAccountLocks.computeIfAbsent(owner) { Mutex() }
        return mutex.withLock {
            if (!isFenceIntact(owner, transitionGen)) {
                return@withLock ForegroundRefreshTriggerOutcome.SkippedAccountFence
            }

            if (isWithinCooldown(owner, transitionGen)) {
                return@withLock ForegroundRefreshTriggerOutcome.SkippedCooldown
            }

            val currentState = try {
                senderAlarmRepository.getRefreshState(owner)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return@withLock ForegroundRefreshTriggerOutcome.FailedDispatch(e)
            }

            if (currentState != null && currentState.isPending) {
                // Pending recovery path: never inflate requestedGeneration.
                if (!isFenceIntact(owner, transitionGen)) {
                    return@withLock ForegroundRefreshTriggerOutcome.SkippedAccountFence
                }
                return@withLock enqueueAndRecord(
                    owner = owner,
                    transitionGen = transitionGen,
                    successOutcome = ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery,
                )
            }

            val nowMs = clock.instant().toEpochMilli()
            val lastCompletedAtMs = currentState?.lastCompletedAtEpochMs
            if (
                currentState != null &&
                lastCompletedAtMs != null &&
                nowMs >= lastCompletedAtMs &&
                (nowMs - lastCompletedAtMs) < freshnessWindowMs
            ) {
                // Fresh ledger: never request, never enqueue, never record cooldown.
                return@withLock ForegroundRefreshTriggerOutcome.SkippedFresh
            }

            // Stale, uninitialized, or backward wall-clock jump: durably request before enqueueing.
            val requestResult = try {
                senderAlarmRepository.requestRefresh(owner)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return@withLock ForegroundRefreshTriggerOutcome.FailedDispatch(e)
            }
            if (requestResult is AppResult.Failure) {
                return@withLock ForegroundRefreshTriggerOutcome.FailedRequestRefresh(requestResult.error)
            }

            // Narrow post-Room switch window immediately before WorkManager enqueue I/O.
            if (!isFenceIntact(owner, transitionGen)) {
                return@withLock ForegroundRefreshTriggerOutcome.SkippedAccountFence
            }

            enqueueAndRecord(
                owner = owner,
                transitionGen = transitionGen,
                successOutcome = ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh,
            )
        }
    }

    private suspend fun enqueueAndRecord(
        owner: String,
        transitionGen: Long,
        successOutcome: ForegroundRefreshTriggerOutcome,
    ): ForegroundRefreshTriggerOutcome {
        try {
            senderAlarmRefreshScheduler.enqueuePendingRefresh(owner)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // Preserve the committed pending generation in Room and do NOT record cooldown.
            return ForegroundRefreshTriggerOutcome.FailedDispatch(e)
        }
        recordDispatch(owner, transitionGen)
        return successOutcome
    }

    private fun isWithinCooldown(owner: String, transitionGen: Long): Boolean {
        val last = lastDispatchRecord.get() ?: return false
        if (last.ownerUserId != owner || last.transitionGeneration != transitionGen) {
            return false
        }
        val elapsedMs = monotonicTimeMs() - last.dispatchedAtMonoMs
        return elapsedMs in 0L until minTriggerIntervalMs
    }

    private fun recordDispatch(owner: String, transitionGen: Long) {
        val candidate = LastDispatchRecord(
            ownerUserId = owner,
            transitionGeneration = transitionGen,
            dispatchedAtMonoMs = monotonicTimeMs(),
        )
        lastDispatchRecord.updateAndGet { current ->
            if (current == null || transitionGen >= current.transitionGeneration) {
                candidate
            } else {
                current
            }
        }
    }

    private fun isFenceIntact(
        normalizedOwner: String,
        expectedTransitionGeneration: Long,
    ): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        if (accountTransitionBarrier.currentTransitionGeneration() != expectedTransitionGeneration) return false
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return false
        if (!authUser.equals(normalizedOwner, ignoreCase = true)) return false
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return false
        return activeUser.equals(normalizedOwner, ignoreCase = true)
    }

    companion object {
        const val DEFAULT_FRESHNESS_WINDOW_MS = 300_000L
        const val DEFAULT_MIN_TRIGGER_INTERVAL_MS = 15_000L
    }
}

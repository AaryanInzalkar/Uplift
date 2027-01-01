package com.uplift.app.platform.alarm.remote

import android.os.SystemClock
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.repository.AuthRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Non-sensitive trigger reasons identifying why a foreground recipient reconciliation
 * pass was requested. Only the static [wireReason] string is forwarded to WorkManager.
 */
enum class RecipientForegroundSyncReason(val wireReason: String) {
    APP_FOREGROUND("fcm_foreground_app_start"),
    AUTH_READY("fcm_foreground_auth_ready"),
    DEVICE_READY("fcm_foreground_device_ready"),
}

/**
 * Outcome of a single foreground recipient reconciliation trigger evaluation.
 *
 * NOTE: [Dispatched] means ONLY that [RemoteAlarmSyncScheduler] accepted the enqueue
 * request (or coalesced it with existing pending work). It does NOT mean reconciliation
 * has completed, backend state is fresh, or any remote alarm is safe to ring.
 */
sealed interface RecipientForegroundSyncOutcome {
    data object SkippedUnauthenticated : RecipientForegroundSyncOutcome
    data object SkippedAccountFence : RecipientForegroundSyncOutcome
    data object SkippedDeviceRevoked : RecipientForegroundSyncOutcome
    data object SkippedNoDeviceIdentity : RecipientForegroundSyncOutcome
    data object SkippedCooldown : RecipientForegroundSyncOutcome
    data class Dispatched(val reason: RecipientForegroundSyncReason) : RecipientForegroundSyncOutcome
    data class FailedDispatch(val cause: Throwable) : RecipientForegroundSyncOutcome
}

/**
 * Coordinates foreground, auth-ready, and device-ready recipient remote-alarm
 * reconciliation requests strictly through the existing WorkManager pipeline
 * ([RemoteAlarmSyncScheduler]).
 */
interface RecipientAlarmForegroundSyncTrigger {
    /**
     * Launches [triggerIfNeeded] asynchronously on `@Named("applicationScope")` so
     * Activity/ViewModel disposal (e.g., `popUpTo(0)`) cannot cancel eligibility checks
     * or WorkManager enqueue acceptance.
     */
    fun triggerAsync(reason: RecipientForegroundSyncReason)

    /**
     * Evaluates fail-closed account, cleanup, transition-generation, revocation, device-identity,
     * and monotonic cooldown guards, then enqueues via [RemoteAlarmSyncScheduler] when eligible.
     */
    suspend fun triggerIfNeeded(
        reason: RecipientForegroundSyncReason,
    ): RecipientForegroundSyncOutcome
}

/**
 * Default WorkManager-only implementation of [RecipientAlarmForegroundSyncTrigger].
 *
 * Security, durability, and concurrency invariants:
 * - **WorkManager-only:** Performs zero direct HTTP calls, zero Room mutations, and zero
 *   `AlarmManager` operations. All reconciliation flows through
 *   [RemoteAlarmSyncScheduler.enqueueReconcileAndFlushForUser], preserving
 *   `NetworkType.CONNECTED` constraints, exponential backoff, and `account:<owner>` cleanup tags.
 * - **Enqueue acceptance != completion:** Returning [RecipientForegroundSyncOutcome.Dispatched]
 *   indicates ONLY that WorkManager accepted/coalesced the request — NEVER that reconciliation
 *   succeeded, backend state is fresh, or any `PENDING_SYNC` alarm may ring.
 * - **No freshness suppression:** Intentionally omits any multi-minute freshness window so
 *   missed cancellations, migration releases, and `request_expires_at` deadlines converge rapidly.
 * - **Bounded monotonic cooldown:** Stores at most one [LastDispatchRecord] in an
 *   [AtomicReference] (`O(1)` memory) using [monotonicTimeMs] (`SystemClock.elapsedRealtime()`),
 *   scoped by `(ownerUserId, transitionGeneration, deviceId)`. Records cooldown ONLY after
 *   successful WorkManager enqueue acceptance — never after skipped, rejected, cancelled, or
 *   failed calls.
 * - **Primary-device invariant:** Intentionally allows active non-primary devices
 *   (`isPrimaryAlarmDevice == false`) so demoted devices still reconcile cancellations and
 *   migration releases in foreground.
 * - **Lock ordering:** Never acquires `cleanupPersistenceLock`, `cleanupGate`,
 *   `registrationMutex`, per-alarm mutexes, or Room transactions while evaluating or awaiting
 *   WorkManager enqueue.
 * - **Privacy & cancellation:** Logs zero identifiers, tokens, or payloads; propagates
 *   [CancellationException] unswallowed.
 */
@Singleton
class DefaultRecipientAlarmForegroundSyncTrigger internal constructor(
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    @Named("applicationScope") private val applicationScope: CoroutineScope,
    private val monotonicTimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val minTriggerIntervalMs: Long = DEFAULT_MIN_TRIGGER_INTERVAL_MS,
) : RecipientAlarmForegroundSyncTrigger {

    @Inject
    constructor(
        syncScheduler: RemoteAlarmSyncScheduler,
        accountTransitionBarrier: AccountTransitionBarrier,
        authRepository: AuthRepository,
        deviceIdentityStore: DeviceIdentityStore,
        @Named("applicationScope") applicationScope: CoroutineScope,
    ) : this(
        syncScheduler = syncScheduler,
        accountTransitionBarrier = accountTransitionBarrier,
        authRepository = authRepository,
        deviceIdentityStore = deviceIdentityStore,
        applicationScope = applicationScope,
        monotonicTimeMs = { SystemClock.elapsedRealtime() },
        minTriggerIntervalMs = DEFAULT_MIN_TRIGGER_INTERVAL_MS,
    )

    private data class LastDispatchRecord(
        val ownerUserId: String,
        val transitionGeneration: Long,
        val deviceId: String,
        val dispatchedAtMonoMs: Long,
    )

    private val perAccountLocks = ConcurrentHashMap<String, Mutex>()
    private val lastDispatchRecord = AtomicReference<LastDispatchRecord?>(null)

    init {
        require(minTriggerIntervalMs >= 0L) { "minTriggerIntervalMs must be >= 0" }
    }

    override fun triggerAsync(reason: RecipientForegroundSyncReason) {
        applicationScope.launch {
            try {
                triggerIfNeeded(reason)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Fail closed without crashing the process on unexpected runtime failures.
            }
        }
    }

    override suspend fun triggerIfNeeded(
        reason: RecipientForegroundSyncReason,
    ): RecipientForegroundSyncOutcome {
        // Capture transition generation FIRST before reading auth, barrier, or device state.
        val transitionGen = accountTransitionBarrier.currentTransitionGeneration()

        val rawAuthUser = authRepository.currentUserIdOrNull()?.trim()
        if (rawAuthUser.isNullOrEmpty() || !RemoteApiValidators.isValidUuid(rawAuthUser)) {
            return RecipientForegroundSyncOutcome.SkippedUnauthenticated
        }
        val owner = rawAuthUser.lowercase()

        val initialCheck = evaluateFence(
            normalizedOwner = owner,
            expectedTransitionGeneration = transitionGen,
            expectedDeviceId = null,
        )
        val expectedDeviceId = when (initialCheck) {
            is FenceCheckResult.Ok -> initialCheck.deviceId
            is FenceCheckResult.Rejected -> return initialCheck.outcome
        }

        val mutex = perAccountLocks.computeIfAbsent(owner) { Mutex() }
        return mutex.withLock {
            val lockedCheck = evaluateFence(
                normalizedOwner = owner,
                expectedTransitionGeneration = transitionGen,
                expectedDeviceId = expectedDeviceId,
            )
            if (lockedCheck is FenceCheckResult.Rejected) {
                return@withLock lockedCheck.outcome
            }

            if (isWithinCooldown(owner, transitionGen, expectedDeviceId)) {
                return@withLock RecipientForegroundSyncOutcome.SkippedCooldown
            }

            // Revalidate immediately before awaiting WorkManager enqueue I/O.
            val preEnqueueCheck = evaluateFence(
                normalizedOwner = owner,
                expectedTransitionGeneration = transitionGen,
                expectedDeviceId = expectedDeviceId,
            )
            if (preEnqueueCheck is FenceCheckResult.Rejected) {
                return@withLock preEnqueueCheck.outcome
            }

            try {
                syncScheduler.enqueueReconcileAndFlushForUser(
                    ownerUserId = owner,
                    triggerReason = reason.wireReason,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                // Never record cooldown on rejected/failed enqueue so the next foreground retries.
                return@withLock RecipientForegroundSyncOutcome.FailedDispatch(e)
            }

            recordDispatch(owner, transitionGen, expectedDeviceId)
            RecipientForegroundSyncOutcome.Dispatched(reason)
        }
    }

    private sealed interface FenceCheckResult {
        data class Ok(val deviceId: String) : FenceCheckResult
        data class Rejected(val outcome: RecipientForegroundSyncOutcome) : FenceCheckResult
    }

    private fun evaluateFence(
        normalizedOwner: String,
        expectedTransitionGeneration: Long,
        expectedDeviceId: String?,
    ): FenceCheckResult {
        if (accountTransitionBarrier.isCleanupPending()) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        }
        if (accountTransitionBarrier.currentTransitionGeneration() != expectedTransitionGeneration) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        }
        val authUser = authRepository.currentUserIdOrNull()?.trim()
            ?: return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        if (!authUser.equals(normalizedOwner, ignoreCase = true)) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        }
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim()
            ?: return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        if (!activeUser.equals(normalizedOwner, ignoreCase = true)) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        }
        if (deviceIdentityStore.getRevokedStateForUser(normalizedOwner) != null) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedDeviceRevoked)
        }
        // Intentionally permit non-primary active devices so demoted devices reconcile
        // cancellations and migration releases when returning to foreground.
        val identity = deviceIdentityStore.getForUser(normalizedOwner)
            ?: return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedNoDeviceIdentity)
        val currentDeviceId = identity.deviceId.trim().lowercase()
        if (currentDeviceId.isEmpty()) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedNoDeviceIdentity)
        }
        if (expectedDeviceId != null && currentDeviceId != expectedDeviceId) {
            return FenceCheckResult.Rejected(RecipientForegroundSyncOutcome.SkippedAccountFence)
        }
        return FenceCheckResult.Ok(currentDeviceId)
    }

    private fun isWithinCooldown(
        owner: String,
        transitionGen: Long,
        deviceId: String,
    ): Boolean {
        val last = lastDispatchRecord.get() ?: return false
        if (
            last.ownerUserId != owner ||
            last.transitionGeneration != transitionGen ||
            last.deviceId != deviceId
        ) {
            return false
        }
        val elapsedMs = monotonicTimeMs() - last.dispatchedAtMonoMs
        return elapsedMs in 0L until minTriggerIntervalMs
    }

    private fun recordDispatch(
        owner: String,
        transitionGen: Long,
        deviceId: String,
    ) {
        val candidate = LastDispatchRecord(
            ownerUserId = owner,
            transitionGeneration = transitionGen,
            deviceId = deviceId,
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

    companion object {
        const val DEFAULT_MIN_TRIGGER_INTERVAL_MS = 15_000L
    }
}

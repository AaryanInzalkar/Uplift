package com.uplift.app.platform.alarm.remote

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.repository.AuthRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * Pure JVM-testable executor for [RemoteAlarmOutboxWorker].
 *
 * Security, durability & N1 recovery invariants:
 * - Fails closed (`Result.success()`) with zero outbox/reconciler/scheduler calls if cleanup
 *   is pending, `owner_user_id` input is missing/invalid, authenticated/active owner does
 *   not match (case-insensitively), or the device is locally revoked.
 * - When `CONFIRM_SCHEDULED` succeeds and deletes its outbox row, the local alarm remains
 *   durably persisted in Room as `enabled = true, status = SCHEDULED, syncStatus = PENDING_SYNC,
 *   requiresReconcileBeforeRing = true` with no remaining pending/in-flight `CONFIRM_SCHEDULED`
 *   outbox row. [RemoteAlarmOutboxProcessor.flushDueItems] inspects this durable Room state on
 *   every non-paused pass, so even if process death or WorkManager constraint preemption interrupts
 *   this worker and restarts it with `runAttemptCount == 0` and an empty outbox,
 *   `summary.requiresFollowUpReconcile` remains `true` until authoritative reconciliation completes.
 * - On transient follow-up reconciliation failure (`RetryableFailure`), durable recovery is
 *   delegated to the account-scoped [RemoteAlarmSyncWorker] via
 *   `syncScheduler.enqueueReconcileAndFlushForUser(owner, "outbox_followup_reconcile")`
 *   (awaiting WorkManager `Operation.await()`).
 * - If delegating/scheduling itself fails transiently with a non-cancellation [Exception],
 *   retries are strictly bounded to [maxRetryAttempts] (`MAX_RETRY_ATTEMPTS = 5`).
 * - Never swallows `CancellationException` or fatal `Error`.
 */
internal class RemoteAlarmOutboxWorkerExecutor(
    private val outboxProcessor: RemoteAlarmOutboxProcessor,
    private val reconciler: RemoteAlarmReconciler,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val maxRetryAttempts: Int = RemoteAlarmOutboxWorker.MAX_RETRY_ATTEMPTS,
) {
    suspend fun execute(
        rawOwnerUserId: String?,
        runAttemptCount: Int,
    ): ListenableWorker.Result {
        val owner = validateActiveOwner(rawOwnerUserId) ?: return ListenableWorker.Result.success()
        if (runAttemptCount >= maxRetryAttempts) {
            return ListenableWorker.Result.failure()
        }

        val summary = outboxProcessor.flushDueItems(expectedOwnerUserId = owner)
        // Primary durable signal: summary.requiresFollowUpReconcile (backed by Room PENDING_SYNC +
        // requiresReconcileBeforeRing state even across process death and runAttemptCount == 0 restarts).
        // Secondary fallback: runAttemptCount > 0 covers double-fault retries for non-CONFIRM_SCHEDULED
        // follow-up reconciles whose outbox rows were already cleared on the prior attempt.
        val needsFollowUpReconcile = summary.requiresFollowUpReconcile ||
            (!summary.pausedAuth && runAttemptCount > 0)
        if (!needsFollowUpReconcile) {
            return ListenableWorker.Result.success()
        }
        if (!isOwnerFenceAndDeviceIntact(owner)) {
            return ListenableWorker.Result.success()
        }

        return when (reconciler.reconcileForCurrentUser(expectedOwnerUserId = owner)) {
            RemoteReconcileOutcome.RetryableFailure -> {
                if (!isOwnerFenceAndDeviceIntact(owner)) {
                    return ListenableWorker.Result.success()
                }
                try {
                    syncScheduler.enqueueReconcileAndFlushForUser(
                        ownerUserId = owner,
                        triggerReason = WorkManagerRemoteAlarmSyncScheduler.REASON_OUTBOX_FOLLOWUP_RECONCILE,
                    )
                    ListenableWorker.Result.success()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    boundedRetry(runAttemptCount)
                }
            }
            RemoteReconcileOutcome.DeviceRevoked,
            RemoteReconcileOutcome.SessionBindingBlocked,
            RemoteReconcileOutcome.SkippedUnauthenticated,
            is RemoteReconcileOutcome.Success,
            -> ListenableWorker.Result.success()
        }
    }

    private fun validateActiveOwner(rawOwnerUserId: String?): String? {
        if (!RemoteApiValidators.isValidUuid(rawOwnerUserId)) {
            return null
        }
        val owner = rawOwnerUserId!!.trim().lowercase()
        return if (isOwnerFenceAndDeviceIntact(owner)) owner else null
    }

    private fun isOwnerFenceAndDeviceIntact(normalizedOwner: String): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return false
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return false
        if (!authUser.equals(normalizedOwner, ignoreCase = true) ||
            !activeUser.equals(normalizedOwner, ignoreCase = true)
        ) {
            return false
        }
        return deviceIdentityStore.getRevokedStateForUser(normalizedOwner) == null
    }

    private fun boundedRetry(runAttemptCount: Int): ListenableWorker.Result =
        if (runAttemptCount + 1 < maxRetryAttempts) {
            ListenableWorker.Result.retry()
        } else {
            ListenableWorker.Result.failure()
        }
}

/**
 * Connected worker flushing due durable remote-alarm outbox entries and running at most ONE
 * follow-up authoritative reconciliation pass when required (e.g., after `confirm_scheduled`),
 * delegating transient follow-up recovery durably to [RemoteAlarmSyncWorker].
 */
@HiltWorker
class RemoteAlarmOutboxWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val outboxProcessor: RemoteAlarmOutboxProcessor,
    private val reconciler: RemoteAlarmReconciler,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = outboxProcessor,
            reconciler = reconciler,
            syncScheduler = syncScheduler,
            accountTransitionBarrier = accountTransitionBarrier,
            authRepository = authRepository,
            deviceIdentityStore = deviceIdentityStore,
        ).execute(
            rawOwnerUserId = inputData.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_OWNER_USER_ID),
            runAttemptCount = runAttemptCount,
        )

    companion object {
        const val MAX_RETRY_ATTEMPTS = 5
    }
}

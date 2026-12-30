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

/**
 * Pure JVM-testable executor for [RemoteAlarmSyncWorker].
 *
 * Security & retry invariants:
 * - Fails closed (`Result.success()`) with zero reconciler/outbox/network calls if cleanup
 *   is pending, `owner_user_id` input is missing/invalid, either authenticated user or
 *   barrier active user does not match (case-insensitively), or the device is locally revoked.
 * - Revalidates ownership and non-revoked state across phase transitions (reconcile -> outbox
 *   -> follow-up reconcile).
 * - Bounds transient retries strictly to [maxRetryAttempts] (`MAX_RETRY_ATTEMPTS = 5`).
 * - Never swallows `CancellationException` or fatal `Error`.
 */
internal class RemoteAlarmSyncWorkerExecutor(
    private val reconciler: RemoteAlarmReconciler,
    private val outboxProcessor: RemoteAlarmOutboxProcessor,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val maxRetryAttempts: Int = RemoteAlarmSyncWorker.MAX_RETRY_ATTEMPTS,
) {
    suspend fun execute(
        rawOwnerUserId: String?,
        runAttemptCount: Int,
    ): ListenableWorker.Result {
        val owner = validateActiveOwner(rawOwnerUserId) ?: return ListenableWorker.Result.success()
        if (runAttemptCount >= maxRetryAttempts) {
            return ListenableWorker.Result.failure()
        }

        return when (reconciler.reconcileForCurrentUser(expectedOwnerUserId = owner)) {
            RemoteReconcileOutcome.RetryableFailure -> boundedRetry(runAttemptCount)
            RemoteReconcileOutcome.DeviceRevoked,
            RemoteReconcileOutcome.SessionBindingBlocked,
            RemoteReconcileOutcome.SkippedUnauthenticated,
            -> ListenableWorker.Result.success()
            is RemoteReconcileOutcome.Success -> {
                if (!isOwnerFenceAndDeviceIntact(owner)) {
                    return ListenableWorker.Result.success()
                }
                val flushSummary = outboxProcessor.flushDueItems(expectedOwnerUserId = owner)
                if (flushSummary.requiresFollowUpReconcile) {
                    if (!isOwnerFenceAndDeviceIntact(owner)) {
                        return ListenableWorker.Result.success()
                    }
                    when (reconciler.reconcileForCurrentUser(expectedOwnerUserId = owner)) {
                        RemoteReconcileOutcome.RetryableFailure -> boundedRetry(runAttemptCount)
                        RemoteReconcileOutcome.DeviceRevoked,
                        RemoteReconcileOutcome.SessionBindingBlocked,
                        RemoteReconcileOutcome.SkippedUnauthenticated,
                        is RemoteReconcileOutcome.Success,
                        -> ListenableWorker.Result.success()
                    }
                } else {
                    ListenableWorker.Result.success()
                }
            }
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
 * Authoritative connected sync worker:
 * 1. Validates expected account ownership, cleanup fence, and non-revoked device state.
 * 2. Runs `reconcile_pending` first (also handles reconcile-first confirmation-window checks).
 * 3. Flushes due durable outbox items with frozen payloads.
 * 4. Runs at most ONE follow-up `reconcile_pending` pass if `confirm_scheduled` succeeded
 *    so `PENDING_SYNC -> SYNCED` completes deterministically without unbounded loops.
 */
@HiltWorker
class RemoteAlarmSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val reconciler: RemoteAlarmReconciler,
    private val outboxProcessor: RemoteAlarmOutboxProcessor,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        RemoteAlarmSyncWorkerExecutor(
            reconciler = reconciler,
            outboxProcessor = outboxProcessor,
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

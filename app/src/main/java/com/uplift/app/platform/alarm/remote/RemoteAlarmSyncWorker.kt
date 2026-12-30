package com.uplift.app.platform.alarm.remote

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.domain.repository.AuthRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Authoritative connected sync worker:
 * 1. Runs `reconcile_pending` first (also handles reconcile-first confirmation-window checks).
 * 2. Flushes due durable outbox items with frozen payloads.
 * 3. Runs at most ONE follow-up `reconcile_pending` pass if `confirm_scheduled` succeeded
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
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (accountTransitionBarrier.isCleanupPending() || authRepository.currentUserIdOrNull().isNullOrBlank()) {
            return Result.success()
        }
        return when (reconciler.reconcileForCurrentUser()) {
            RemoteReconcileOutcome.RetryableFailure -> boundedRetry()
            RemoteReconcileOutcome.DeviceRevoked,
            RemoteReconcileOutcome.SessionBindingBlocked,
            RemoteReconcileOutcome.SkippedUnauthenticated,
            -> Result.success()
            is RemoteReconcileOutcome.Success -> {
                val flushSummary = outboxProcessor.flushDueItems()
                if (flushSummary.requiresFollowUpReconcile) {
                    when (reconciler.reconcileForCurrentUser()) {
                        RemoteReconcileOutcome.RetryableFailure -> boundedRetry()
                        RemoteReconcileOutcome.DeviceRevoked,
                        RemoteReconcileOutcome.SessionBindingBlocked,
                        RemoteReconcileOutcome.SkippedUnauthenticated,
                        is RemoteReconcileOutcome.Success,
                        -> Result.success()
                    }
                } else {
                    Result.success()
                }
            }
        }
    }

    private fun boundedRetry(): Result =
        if (runAttemptCount + 1 < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()

    companion object {
        const val MAX_RETRY_ATTEMPTS = 5
    }
}

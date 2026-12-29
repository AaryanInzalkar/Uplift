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
 * Connected worker flushing due durable remote-alarm outbox entries and running at most ONE
 * follow-up authoritative reconciliation pass when required (e.g., after `confirm_scheduled`).
 */
@HiltWorker
class RemoteAlarmOutboxWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val outboxProcessor: RemoteAlarmOutboxProcessor,
    private val reconciler: RemoteAlarmReconciler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (accountTransitionBarrier.isCleanupPending() || authRepository.currentUserIdOrNull().isNullOrBlank()) {
            return Result.success()
        }
        val summary = outboxProcessor.flushDueItems()
        if (summary.requiresFollowUpReconcile) {
            val followUp = reconciler.reconcileForCurrentUser()
            if (followUp is RemoteReconcileOutcome.RetryableFailure) {
                return Result.retry()
            }
        }
        return Result.success()
    }
}

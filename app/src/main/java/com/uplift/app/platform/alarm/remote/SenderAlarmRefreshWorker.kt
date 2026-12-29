package com.uplift.app.platform.alarm.remote

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.repository.AuthRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Pure JVM-testable executor for [SenderAlarmRefreshWorker].
 *
 * Security & retry invariants:
 * - Fails closed (`Result.success()`) with zero coordinator calls if cleanup is pending,
 *   the input owner UUID is missing/invalid, or either authenticated user / active barrier
 *   owner does not match.
 * - Maps [SenderRefreshOutcome.MorePendingAfterPassCap] directly to `Result.retry()` so no
 *   worker -> scheduler continuation cycle exists and cancelled cleanup workers cannot
 *   re-enqueue stale follow-up work.
 * - Never swallows `CancellationException`.
 */
internal class SenderAlarmRefreshWorkerExecutor(
    private val coordinator: SenderAlarmRefreshCoordinator,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) {
    suspend fun execute(rawOwnerUserId: String?): ListenableWorker.Result {
        if (accountTransitionBarrier.isCleanupPending()) {
            return ListenableWorker.Result.success()
        }
        if (!RemoteApiValidators.isValidUuid(rawOwnerUserId)) {
            return ListenableWorker.Result.success()
        }
        val owner = rawOwnerUserId!!.trim().lowercase()
        val authUser = authRepository.currentUserIdOrNull()?.trim()
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (
            authUser == null || !authUser.equals(owner, ignoreCase = true) ||
            activeUser == null || !activeUser.equals(owner, ignoreCase = true)
        ) {
            return ListenableWorker.Result.success()
        }

        return when (coordinator.refreshIfPending(owner)) {
            is SenderRefreshOutcome.UpToDate,
            is SenderRefreshOutcome.Completed,
            SenderRefreshOutcome.SkippedAccountFence,
            is SenderRefreshOutcome.FailedUnauthenticated,
            is SenderRefreshOutcome.PermanentFailure,
            -> ListenableWorker.Result.success()

            is SenderRefreshOutcome.MorePendingAfterPassCap,
            is SenderRefreshOutcome.RetryableFailure,
            -> ListenableWorker.Result.retry()
        }
    }
}

/**
 * Connected WorkManager worker executing durable sender-side remote-alarm refreshes
 * via [SenderAlarmRefreshCoordinator].
 */
@HiltWorker
class SenderAlarmRefreshWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val coordinator: SenderAlarmRefreshCoordinator,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        SenderAlarmRefreshWorkerExecutor(
            coordinator = coordinator,
            accountTransitionBarrier = accountTransitionBarrier,
            authRepository = authRepository,
        ).execute(
            rawOwnerUserId = inputData.getString(WorkManagerSenderAlarmRefreshScheduler.INPUT_OWNER_USER_ID),
        )
}

package com.uplift.app.platform.alarm

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * Pure JVM-testable executor for [AlarmReconciliationWorker].
 *
 * Concurrency & retry invariants:
 * - Always rethrows [CancellationException] so WorkManager/coroutine cancellation is preserved.
 * - Never catches fatal JVM [Error] (only non-fatal [Exception]).
 * - Bounds transient retries strictly to [maxRetryAttempts] (`MAX_RETRY_ATTEMPTS = 5`).
 */
internal class AlarmReconciliationWorkerExecutor(
    private val coordinator: AlarmTriggerCoordinator,
    private val maxRetryAttempts: Int = AlarmReconciliationWorker.MAX_RETRY_ATTEMPTS,
) {
    suspend fun execute(
        triggerAction: String?,
        runAttemptCount: Int,
    ): ListenableWorker.Result {
        if (runAttemptCount >= maxRetryAttempts) {
            return ListenableWorker.Result.failure()
        }
        return try {
            coordinator.reconcileAllEnabledAlarms(triggerAction = triggerAction)
            ListenableWorker.Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (runAttemptCount + 1 < maxRetryAttempts) {
                ListenableWorker.Result.retry()
            } else {
                ListenableWorker.Result.failure()
            }
        }
    }
}

@HiltWorker
class AlarmReconciliationWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val coordinator: AlarmTriggerCoordinator,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        AlarmReconciliationWorkerExecutor(
            coordinator = coordinator,
        ).execute(
            triggerAction = inputData.getString(KEY_TRIGGER_ACTION),
            runAttemptCount = runAttemptCount,
        )

    companion object {
        const val UNIQUE_WORK_NAME = "uplift_alarm_reconciliation"
        const val KEY_TRIGGER_ACTION = "trigger_action"
        const val MAX_RETRY_ATTEMPTS = 5
    }
}

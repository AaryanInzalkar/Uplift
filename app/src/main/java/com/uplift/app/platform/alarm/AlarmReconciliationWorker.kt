package com.uplift.app.platform.alarm

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class AlarmReconciliationWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val coordinator: AlarmTriggerCoordinator,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            val triggerAction = inputData.getString(KEY_TRIGGER_ACTION)
            coordinator.reconcileAllEnabledAlarms(triggerAction = triggerAction)
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "uplift_alarm_reconciliation"
        const val KEY_TRIGGER_ACTION = "trigger_action"
    }
}

package com.uplift.app.platform.alarm.remote

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WorkManager scheduling abstraction for remote-alarm reconciliation, outbox flushing,
 * and delayed confirmation-window expiry checks.
 */
interface RemoteAlarmSyncScheduler {
    fun enqueueReconcileAndFlush(triggerReason: String)
    fun enqueueOutboxFlush(delayMs: Long = 0L)
    fun enqueueConfirmationWindowCheck(
        alarmId: String,
        deadlineEpochMs: Long,
        nowEpochMs: Long,
    )
}

@Singleton
class WorkManagerRemoteAlarmSyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteAlarmSyncScheduler {

    private val connectedConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override fun enqueueReconcileAndFlush(triggerReason: String) {
        val request = OneTimeWorkRequestBuilder<RemoteAlarmSyncWorker>()
            .setConstraints(connectedConstraints)
            .setInputData(workDataOf(INPUT_TRIGGER_REASON to triggerReason))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                UNIQUE_SYNC_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
    }

    override fun enqueueOutboxFlush(delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<RemoteAlarmOutboxWorker>()
            .setConstraints(connectedConstraints)
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                UNIQUE_OUTBOX_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
    }

    override fun enqueueConfirmationWindowCheck(
        alarmId: String,
        deadlineEpochMs: Long,
        nowEpochMs: Long,
    ) {
        val normalizedAlarmId = alarmId.trim().lowercase()
        val delayMs = ((deadlineEpochMs - nowEpochMs) + CONFIRM_WINDOW_SAFETY_BUFFER_MS)
            .coerceAtLeast(CONFIRM_WINDOW_SAFETY_BUFFER_MS)
        val request = OneTimeWorkRequestBuilder<RemoteAlarmSyncWorker>()
            .setConstraints(connectedConstraints)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    INPUT_TRIGGER_REASON to REASON_CONFIRMATION_WINDOW_EXPIRED,
                    INPUT_ALARM_ID to normalizedAlarmId,
                ),
            )
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                confirmationWindowWorkName(normalizedAlarmId),
                ExistingWorkPolicy.REPLACE,
                request,
            )
    }

    companion object {
        const val UNIQUE_SYNC_WORK_NAME = "uplift_remote_alarm_sync"
        const val UNIQUE_OUTBOX_WORK_NAME = "uplift_remote_alarm_outbox"
        const val CONFIRM_WINDOW_WORK_PREFIX = "uplift_remote_confirm_window_"
        const val INPUT_TRIGGER_REASON = "trigger_reason"
        const val INPUT_ALARM_ID = "alarm_id"
        const val REASON_CONFIRMATION_WINDOW_EXPIRED = "confirmation_window_expired"
        const val CONFIRM_WINDOW_SAFETY_BUFFER_MS = 2_000L

        fun confirmationWindowWorkName(alarmId: String): String =
            "$CONFIRM_WINDOW_WORK_PREFIX${alarmId.trim().lowercase()}"
    }
}

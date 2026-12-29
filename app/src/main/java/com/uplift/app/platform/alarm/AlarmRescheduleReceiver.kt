package com.uplift.app.platform.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

/**
 * Exported receiver for allowlisted system broadcasts ONLY:
 * - Post-unlock `BOOT_COMPLETED` (no Direct Boot mirror in Stage 5)
 * - `MY_PACKAGE_REPLACED`
 * - `TIME_SET`
 * - `TIMEZONE_CHANGED`
 * - `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`
 *
 * Never trusts intent extras and never starts a `mediaPlayback` foreground service here.
 * Delegates all Room reads and rescheduling to [AlarmReconciliationWorker].
 */
class AlarmRescheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in ALLOWED_ACTIONS) return

        val work = OneTimeWorkRequestBuilder<AlarmReconciliationWorker>()
            .setInputData(workDataOf(AlarmReconciliationWorker.KEY_TRIGGER_ACTION to action))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                AlarmReconciliationWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                work,
            )
    }

    companion object {
        private const val ACTION_EXACT_ALARM_STATE_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_STATE_CHANGED,
        )
    }
}

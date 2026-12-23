package com.uplift.app.platform.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.uplift.app.MainActivity
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.SchedulingPrecision
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

interface AlarmScheduler {
    fun scheduleAlarmTrigger(
        alarmId: String,
        alarmRequestCode: Int,
        kind: AlarmInstanceKind,
        triggerAtEpochMs: Long,
        allowApproximateFallback: Boolean,
        snoozeCount: Int = 0,
    ): SchedulingPrecision

    fun scheduleRingTimeout(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        autoSilenceAtEpochMs: Long,
    )

    fun cancelPrimary(alarmRequestCode: Int)
    fun cancelSnooze(alarmRequestCode: Int)
    fun cancelFollowUp(alarmRequestCode: Int)
    fun cancelRingTimeout(alarmRequestCode: Int)
    fun cancelAllForAlarm(alarmRequestCode: Int)
}

@Singleton
class AndroidAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val permissionChecker: AlarmPermissionChecker,
) : AlarmScheduler {

    private val alarmManager: AlarmManager
        get() = context.getSystemService(AlarmManager::class.java)

    override fun scheduleAlarmTrigger(
        alarmId: String,
        alarmRequestCode: Int,
        kind: AlarmInstanceKind,
        triggerAtEpochMs: Long,
        allowApproximateFallback: Boolean,
        snoozeCount: Int,
    ): SchedulingPrecision {
        val action = when (kind) {
            AlarmInstanceKind.PRIMARY -> AlarmActions.ACTION_TRIGGER_PRIMARY
            AlarmInstanceKind.SNOOZE -> AlarmActions.ACTION_TRIGGER_SNOOZE
            AlarmInstanceKind.FOLLOW_UP -> AlarmActions.ACTION_TRIGGER_FOLLOW_UP
        }
        val requestCode = requestCodeFor(alarmRequestCode, kind)
        val operation = buildTriggerPendingIntent(
            action = action,
            requestCode = requestCode,
            alarmId = alarmId,
            instanceId = null,
            snoozeCount = snoozeCount,
        )

        val exactAllowed = permissionChecker.canScheduleExactAlarms()
        if (exactAllowed) {
            try {
                val showIntent = PendingIntent.getActivity(
                    context,
                    requestCode,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(AlarmActions.EXTRA_OPEN_ALARM_ID, alarmId)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAtEpochMs, showIntent),
                    operation,
                )
                return SchedulingPrecision.EXACT
            } catch (_: SecurityException) {
                // Fall through if permission was revoked between check and schedule.
            }
        }

        return if (allowApproximateFallback) {
            runCatching {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtEpochMs,
                    operation,
                )
                SchedulingPrecision.INEXACT_FALLBACK
            }.getOrDefault(SchedulingPrecision.UNSCHEDULED)
        } else {
            SchedulingPrecision.UNSCHEDULED
        }
    }

    override fun scheduleRingTimeout(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        autoSilenceAtEpochMs: Long,
    ) {
        val requestCode = requestCodeForTimeout(alarmRequestCode)
        val operation = buildTriggerPendingIntent(
            action = AlarmActions.ACTION_RING_TIMEOUT,
            requestCode = requestCode,
            alarmId = alarmId,
            instanceId = instanceId,
            snoozeCount = 0,
        )
        if (permissionChecker.canScheduleExactAlarms()) {
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    autoSilenceAtEpochMs,
                    operation,
                )
                return
            } catch (_: SecurityException) {
                // Degrade to inexact allow-while-idle timeout if permission revoked.
            }
        }
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                autoSilenceAtEpochMs,
                operation,
            )
        }
    }

    override fun cancelPrimary(alarmRequestCode: Int) {
        cancelSlot(AlarmActions.ACTION_TRIGGER_PRIMARY, requestCodeFor(alarmRequestCode, AlarmInstanceKind.PRIMARY))
    }

    override fun cancelSnooze(alarmRequestCode: Int) {
        cancelSlot(AlarmActions.ACTION_TRIGGER_SNOOZE, requestCodeFor(alarmRequestCode, AlarmInstanceKind.SNOOZE))
    }

    override fun cancelFollowUp(alarmRequestCode: Int) {
        cancelSlot(AlarmActions.ACTION_TRIGGER_FOLLOW_UP, requestCodeFor(alarmRequestCode, AlarmInstanceKind.FOLLOW_UP))
    }

    override fun cancelRingTimeout(alarmRequestCode: Int) {
        cancelSlot(AlarmActions.ACTION_RING_TIMEOUT, requestCodeForTimeout(alarmRequestCode))
    }

    override fun cancelAllForAlarm(alarmRequestCode: Int) {
        cancelPrimary(alarmRequestCode)
        cancelSnooze(alarmRequestCode)
        cancelFollowUp(alarmRequestCode)
        cancelRingTimeout(alarmRequestCode)
    }

    private fun cancelSlot(action: String, requestCode: Int) {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).apply {
            this.action = action
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (pi != null) {
            alarmManager.cancel(pi)
            pi.cancel()
        }
    }

    private fun buildTriggerPendingIntent(
        action: String,
        requestCode: Int,
        alarmId: String,
        instanceId: String?,
        snoozeCount: Int,
    ): PendingIntent {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).apply {
            this.action = action
            putExtra(AlarmActions.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmActions.EXTRA_SNOOZE_COUNT, snoozeCount)
            if (instanceId != null) {
                putExtra(AlarmActions.EXTRA_INSTANCE_ID, instanceId)
            }
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        fun requestCodeFor(alarmRequestCode: Int, kind: AlarmInstanceKind): Int =
            alarmRequestCode * 4 + when (kind) {
                AlarmInstanceKind.PRIMARY -> 0
                AlarmInstanceKind.SNOOZE -> 1
                AlarmInstanceKind.FOLLOW_UP -> 2
            }

        fun requestCodeForTimeout(alarmRequestCode: Int): Int =
            alarmRequestCode * 4 + 3
    }
}

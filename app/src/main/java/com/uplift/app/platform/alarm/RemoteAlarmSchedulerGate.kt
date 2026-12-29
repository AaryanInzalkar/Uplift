package com.uplift.app.platform.alarm

import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager.AlarmLockToken
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Result of fail-closed remote-alarm ringing eligibility verification.
 */
sealed interface RemoteRingEligibility {
    data object Eligible : RemoteRingEligibility
    data class Denied(val reason: String) : RemoteRingEligibility
}

/**
 * Lock-verified, exact-only scheduling gate for remote alarms.
 *
 * - Every mutating operation validates active coroutine-owned [AlarmLockToken] via
 *   [RemoteAlarmStateLockManager.assertActiveToken] before touching [AlarmScheduler].
 * - Remote alarms are strictly exact-only (`allowApproximateFallback = false`).
 * - Stage 5 personal alarms continue using [AlarmScheduler] directly without alteration.
 */
@Singleton
class RemoteAlarmSchedulerGate @Inject constructor(
    private val lockManager: RemoteAlarmStateLockManager,
    private val scheduler: AlarmScheduler,
    private val permissionChecker: AlarmPermissionChecker,
) {

    fun evaluateRemoteRingEligibility(
        alarm: LocalAlarm,
        isCurrentPrimaryDevice: Boolean,
    ): RemoteRingEligibility {
        if (alarm.alarmType != AlarmType.REMOTE) {
            return RemoteRingEligibility.Denied("NOT_REMOTE_ALARM")
        }
        if (!isCurrentPrimaryDevice) {
            return RemoteRingEligibility.Denied("NOT_PRIMARY_ALARM_DEVICE")
        }
        if (!alarm.enabled) {
            return RemoteRingEligibility.Denied("ALARM_DISABLED")
        }
        if (alarm.syncStatus != AlarmSyncStatus.SYNCED) {
            return RemoteRingEligibility.Denied("SYNC_NOT_CONFIRMED")
        }
        if (alarm.requiresReconcileBeforeRing) {
            return RemoteRingEligibility.Denied("REQUIRES_RECONCILE")
        }
        if (alarm.serverStatus != SERVER_STATUS_SCHEDULED) {
            return RemoteRingEligibility.Denied("SERVER_STATUS_NOT_SCHEDULED")
        }
        if (alarm.primaryTriggeredAtEpochMs != null) {
            return RemoteRingEligibility.Denied("PRIMARY_ALREADY_TRIGGERED")
        }
        return RemoteRingEligibility.Eligible
    }

    suspend fun scheduleRemotePrimaryLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        triggerAtEpochMs: Long,
    ): SchedulingPrecision {
        lockManager.assertActiveToken(token, alarm.id)
        require(alarm.alarmType == AlarmType.REMOTE) {
            "RemoteAlarmSchedulerGate accepts REMOTE alarms only."
        }
        if (!permissionChecker.canScheduleExactAlarms()) {
            return SchedulingPrecision.UNSCHEDULED
        }
        return scheduler.scheduleAlarmTrigger(
            alarmId = alarm.id,
            alarmRequestCode = alarm.alarmRequestCode,
            kind = AlarmInstanceKind.PRIMARY,
            triggerAtEpochMs = triggerAtEpochMs,
            allowApproximateFallback = false,
        )
    }

    suspend fun scheduleRemoteSnoozeLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        triggerAtEpochMs: Long,
        snoozeCount: Int,
    ): SchedulingPrecision {
        lockManager.assertActiveToken(token, alarm.id)
        require(alarm.alarmType == AlarmType.REMOTE) {
            "RemoteAlarmSchedulerGate accepts REMOTE alarms only."
        }
        require(snoozeCount in 1..alarm.maxSnoozeCount) {
            "snoozeCount=$snoozeCount out of bounds (1..${alarm.maxSnoozeCount})"
        }
        if (!permissionChecker.canScheduleExactAlarms()) {
            return SchedulingPrecision.UNSCHEDULED
        }
        return scheduler.scheduleAlarmTrigger(
            alarmId = alarm.id,
            alarmRequestCode = alarm.alarmRequestCode,
            kind = AlarmInstanceKind.SNOOZE,
            triggerAtEpochMs = triggerAtEpochMs,
            allowApproximateFallback = false,
            snoozeCount = snoozeCount,
        )
    }

    suspend fun scheduleRemoteFollowUpLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        triggerAtEpochMs: Long,
    ): SchedulingPrecision {
        lockManager.assertActiveToken(token, alarm.id)
        require(alarm.alarmType == AlarmType.REMOTE) {
            "RemoteAlarmSchedulerGate accepts REMOTE alarms only."
        }
        if (!permissionChecker.canScheduleExactAlarms()) {
            return SchedulingPrecision.UNSCHEDULED
        }
        return scheduler.scheduleAlarmTrigger(
            alarmId = alarm.id,
            alarmRequestCode = alarm.alarmRequestCode,
            kind = AlarmInstanceKind.FOLLOW_UP,
            triggerAtEpochMs = triggerAtEpochMs,
            allowApproximateFallback = false,
        )
    }

    suspend fun scheduleRemoteRingTimeoutLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        instanceId: String,
        autoSilenceAtEpochMs: Long,
    ) {
        lockManager.assertActiveToken(token, alarm.id)
        require(alarm.alarmType == AlarmType.REMOTE) {
            "RemoteAlarmSchedulerGate accepts REMOTE alarms only."
        }
        scheduler.scheduleRingTimeout(
            alarmId = alarm.id,
            instanceId = instanceId,
            alarmRequestCode = alarm.alarmRequestCode,
            autoSilenceAtEpochMs = autoSilenceAtEpochMs,
        )
    }

    suspend fun cancelAllRemoteSlotsLocked(
        token: AlarmLockToken,
        alarmId: String,
        alarmRequestCode: Int,
    ) {
        lockManager.assertActiveToken(token, alarmId)
        scheduler.cancelAllForAlarm(alarmRequestCode)
    }

    companion object {
        const val SERVER_STATUS_SCHEDULED = "scheduled"
    }
}

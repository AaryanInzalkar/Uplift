package com.uplift.app.platform.alarm

import android.content.Intent
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager.AlarmLockToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class RemoteAlarmSchedulerGateTest {

    private fun forgedToken(alarmId: String): AlarmLockToken = Proxy.newProxyInstance(
        AlarmLockToken::class.java.classLoader,
        arrayOf(AlarmLockToken::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAlarmId" -> alarmId
            "toString" -> "ForgedToken($alarmId)"
            "hashCode" -> alarmId.hashCode()
            "equals" -> false
            else -> null
        }
    } as AlarmLockToken

    private class FakePermissionChecker(var exactGranted: Boolean = true) : AlarmPermissionChecker {
        override fun getCapabilityStatus(): AlarmCapabilityStatus = AlarmCapabilityStatus(
            canScheduleExactAlarms = exactGranted,
            areNotificationsEnabled = true,
            isRingingChannelEnabled = true,
            isFallbackChannelEnabled = true,
            canUseFullScreenIntent = true,
            isIgnoringBatteryOptimizations = true,
        )
        override fun canScheduleExactAlarms(): Boolean = exactGranted
        override fun areNotificationsEnabled(): Boolean = true
        override fun isChannelEnabled(channelId: String): Boolean = true
        override fun canUseFullScreenIntent(): Boolean = true
        override fun isIgnoringBatteryOptimizations(): Boolean = true
        override fun createExactAlarmSettingsIntent(): Intent = Intent()
        override fun createNotificationSettingsIntent(): Intent = Intent()
        override fun createFullScreenIntentSettingsIntent(): Intent = Intent()
        override fun createBatteryOptimizationSettingsIntent(): Intent = Intent()
    }

    private class RecordingScheduler : AlarmScheduler {
        var lastKind: AlarmInstanceKind? = null
        var lastAllowApproximate: Boolean? = null
        var lastSnoozeCount: Int? = null
        var timeoutCalls: Int = 0
        var cancelAllCalls: Int = 0

        override fun scheduleAlarmTrigger(
            alarmId: String,
            alarmRequestCode: Int,
            kind: AlarmInstanceKind,
            triggerAtEpochMs: Long,
            allowApproximateFallback: Boolean,
            snoozeCount: Int,
        ): SchedulingPrecision {
            lastKind = kind
            lastAllowApproximate = allowApproximateFallback
            lastSnoozeCount = snoozeCount
            return SchedulingPrecision.EXACT
        }

        override fun scheduleRingTimeout(
            alarmId: String,
            instanceId: String,
            alarmRequestCode: Int,
            autoSilenceAtEpochMs: Long,
        ) {
            timeoutCalls++
        }

        override fun cancelPrimary(alarmRequestCode: Int) = Unit
        override fun cancelSnooze(alarmRequestCode: Int) = Unit
        override fun cancelFollowUp(alarmRequestCode: Int) = Unit
        override fun cancelRingTimeout(alarmRequestCode: Int) = Unit
        override fun cancelAllForAlarm(alarmRequestCode: Int) {
            cancelAllCalls++
        }
    }

    private fun remoteAlarm(
        id: String = "remote-1",
        alarmType: AlarmType = AlarmType.REMOTE,
        enabled: Boolean = true,
        syncStatus: AlarmSyncStatus = AlarmSyncStatus.SYNCED,
        requiresReconcile: Boolean = false,
        serverStatus: String? = "scheduled",
        primaryTriggeredAtEpochMs: Long? = null,
    ) = LocalAlarm(
        id = id,
        ownerUserId = "user-1",
        alarmRequestCode = 7,
        alarmType = alarmType,
        hour = 7,
        minute = 0,
        enabled = enabled,
        status = AlarmStatus.SCHEDULED,
        syncStatus = syncStatus,
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = 1_000L,
        serverStatus = serverStatus,
        requiresReconcileBeforeRing = requiresReconcile,
        primaryTriggeredAtEpochMs = primaryTriggeredAtEpochMs,
    )

    @Test
    fun evaluateRemoteRingEligibility_allowsOnlyValidSyncedScheduledPrimaryAlarm() {
        val gate = RemoteAlarmSchedulerGate(
            RemoteAlarmStateLockManager(),
            RecordingScheduler(),
            FakePermissionChecker(true),
        )
        assertEquals(
            RemoteRingEligibility.Eligible,
            gate.evaluateRemoteRingEligibility(remoteAlarm(), isCurrentPrimaryDevice = true),
        )
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(alarmType = AlarmType.PERSONAL), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(), isCurrentPrimaryDevice = false) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(enabled = false), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(syncStatus = AlarmSyncStatus.PENDING_SYNC), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(requiresReconcile = true), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(serverStatus = "cancel_requested"), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(serverStatus = null), true) is RemoteRingEligibility.Denied)
        assertTrue(gate.evaluateRemoteRingEligibility(remoteAlarm(primaryTriggeredAtEpochMs = 5_000L), true) is RemoteRingEligibility.Denied)
    }

    @Test
    fun scheduleRemotePrimaryAndSnooze_enforceExactOnlyNoApproximateFallback() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        val scheduler = RecordingScheduler()
        val permissions = FakePermissionChecker(exactGranted = false)
        val gate = RemoteAlarmSchedulerGate(lockManager, scheduler, permissions)
        val alarm = remoteAlarm()

        lockManager.withAlarmLock(alarm.id) { token ->
            assertEquals(
                SchedulingPrecision.UNSCHEDULED,
                gate.scheduleRemotePrimaryLocked(token, alarm, 100_000L),
            )
            assertEquals(
                SchedulingPrecision.UNSCHEDULED,
                gate.scheduleRemoteSnoozeLocked(token, alarm, 100_000L, snoozeCount = 1),
            )
            assertEquals(null, scheduler.lastAllowApproximate)

            permissions.exactGranted = true
            assertEquals(
                SchedulingPrecision.EXACT,
                gate.scheduleRemotePrimaryLocked(token, alarm, 100_000L),
            )
            assertEquals(AlarmInstanceKind.PRIMARY, scheduler.lastKind)
            assertFalse(scheduler.lastAllowApproximate!!)

            assertEquals(
                SchedulingPrecision.EXACT,
                gate.scheduleRemoteSnoozeLocked(token, alarm, 160_000L, snoozeCount = 2),
            )
            assertEquals(AlarmInstanceKind.SNOOZE, scheduler.lastKind)
            assertEquals(2, scheduler.lastSnoozeCount)
            assertFalse(scheduler.lastAllowApproximate!!)

            gate.scheduleRemoteRingTimeoutLocked(token, alarm, "inst-1", 200_000L)
            assertEquals(1, scheduler.timeoutCalls)
            gate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
            assertEquals(1, scheduler.cancelAllCalls)
        }
    }

    @Test
    fun lockedOperations_rejectForgedEscapedTransferredAndMismatchedTokens() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        val scheduler = RecordingScheduler()
        val gate = RemoteAlarmSchedulerGate(lockManager, scheduler, FakePermissionChecker(true))
        val alarm = remoteAlarm()

        val proxyBlocked = runCatching { forgedToken(alarm.id) }.exceptionOrNull() is IllegalArgumentException
        assertTrue("JVM Proxy must reject sealed AlarmLockToken forgery", proxyBlocked)

        var escaped: AlarmLockToken? = null
        var childRejected = false
        var wrongAlarmRejected = false
        lockManager.withAlarmLock(alarm.id) { token ->
            escaped = token
            launch(Dispatchers.Default) {
                childRejected = runCatching {
                    gate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
                }.exceptionOrNull() is IllegalStateException
            }.join()
            wrongAlarmRejected = runCatching {
                gate.cancelAllRemoteSlotsLocked(token, "other-alarm", alarm.alarmRequestCode)
            }.exceptionOrNull() is IllegalStateException
        }
        assertTrue(childRejected)
        assertTrue(wrongAlarmRejected)

        val escapedRejected = runCatching {
            gate.scheduleRemoteRingTimeoutLocked(escaped!!, alarm, "inst-1", 200_000L)
        }.exceptionOrNull() is IllegalStateException
        assertTrue(escapedRejected)
        assertEquals(0, scheduler.cancelAllCalls)
        assertEquals(0, scheduler.timeoutCalls)
    }
}

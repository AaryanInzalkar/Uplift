package com.uplift.app.domain.alarm

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.LocalAlarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmStateMachineTest {

    private val config = AppConfig()
    private val baseTime = 1_700_000_000_000L

    private fun alarm(
        snoozeEnabled: Boolean = true,
        snoozeDurationMinutes: Int = 10,
        maxSnoozeCount: Int = 3,
        followUpEnabled: Boolean = true,
        followUpDelayMinutes: Int? = 10,
    ) = LocalAlarm(
        id = "alarm-1",
        ownerUserId = "user-1",
        alarmRequestCode = 1,
        hour = 7,
        minute = 0,
        snoozeEnabled = snoozeEnabled,
        snoozeDurationMinutes = snoozeDurationMinutes,
        maxSnoozeCount = maxSnoozeCount,
        followUpEnabled = followUpEnabled,
        followUpDelayMinutes = followUpDelayMinutes,
        createdAtEpochMs = baseTime,
        updatedAtEpochMs = baseTime,
    )

    private fun ringingInstance(snoozeCount: Int = 0) = AlarmOccurrenceInstance(
        id = "inst-1",
        alarmId = "alarm-1",
        ownerUserId = "user-1",
        instanceKind = AlarmInstanceKind.PRIMARY,
        scheduledForEpochMs = baseTime,
        state = AlarmInstanceState.RINGING,
        snoozeCount = snoozeCount,
        triggeredAtEpochMs = baseTime,
        autoSilenceAtEpochMs = baseTime + config.maxAlarmRingDurationMinutes * 60_000L,
        createdAtEpochMs = baseTime,
    )

    @Test
    fun dismissByUser_marksUnconfirmed_opens15MinWindow_andArmsFollowUp() {
        val stopAt = baseTime + 30_000L
        val res = AlarmStateMachine.dismissByUser(ringingInstance(), alarm(), stopAt, config)
        assertTrue(res is AlarmStateMachine.TransitionResult.Updated)
        val updated = res as AlarmStateMachine.TransitionResult.Updated
        assertEquals(AlarmInstanceState.UNCONFIRMED, updated.instance.state)
        assertEquals(AlarmResolutionReason.USER_STOPPED, updated.instance.resolutionReason)
        assertNull(updated.instance.confirmedAtEpochMs)
        assertEquals(stopAt + 15 * 60_000L, updated.instance.confirmationDeadlineEpochMs)
        assertEquals(stopAt + 10 * 60_000L, updated.followUpTriggerAtEpochMs)
        assertTrue(updated.shouldStopRinging)
        assertTrue(updated.shouldCancelTimeout)
        assertTrue(updated.shouldCancelSnooze)
    }

    @Test
    fun autoSilence_closesConfirmationWindowImmediately_andArmsSeparateFollowUp() {
        val autoSilenceAt = baseTime + 15 * 60_000L
        // Too early -> rejected
        val tooEarly = AlarmStateMachine.autoSilence(ringingInstance(), alarm(), autoSilenceAt - 1L, config)
        assertTrue(tooEarly is AlarmStateMachine.TransitionResult.Rejected)

        val res = AlarmStateMachine.autoSilence(ringingInstance(), alarm(), autoSilenceAt, config)
        assertTrue(res is AlarmStateMachine.TransitionResult.Updated)
        val updated = res as AlarmStateMachine.TransitionResult.Updated
        assertEquals(AlarmInstanceState.UNCONFIRMED, updated.instance.state)
        assertEquals(AlarmResolutionReason.AUTO_SILENCED, updated.instance.resolutionReason)
        assertNull(updated.instance.confirmationDeadlineEpochMs)
        assertFalse(updated.instance.canConfirmAt(autoSilenceAt))
        assertEquals(autoSilenceAt + 10 * 60_000L, updated.followUpTriggerAtEpochMs)
    }

    @Test
    fun snooze_isDistinctFromFollowUp_andEnforcesMax3Snoozes() {
        val first = AlarmStateMachine.snooze(ringingInstance(snoozeCount = 0), alarm(), baseTime + 10_000L)
        assertTrue(first is AlarmStateMachine.TransitionResult.Updated)
        val updated = first as AlarmStateMachine.TransitionResult.Updated
        assertEquals(AlarmInstanceState.SNOOZED, updated.instance.state)
        assertEquals(1, updated.instance.snoozeCount)
        assertNull(updated.followUpTriggerAtEpochMs)
        assertNotNull(updated.snoozeTriggerAtEpochMs)

        val exhausted = AlarmStateMachine.snooze(ringingInstance(snoozeCount = 3), alarm(), baseTime + 10_000L)
        assertTrue(exhausted is AlarmStateMachine.TransitionResult.Rejected)
    }

    @Test
    fun confirmWakeUp_worksWithin15MinWindow_rejectsAfterExpiry_andCancelsFollowUp() {
        val stopAt = baseTime + 10_000L
        val dismissed = (AlarmStateMachine.dismissByUser(ringingInstance(), alarm(), stopAt, config)
            as AlarmStateMachine.TransitionResult.Updated).instance

        val confirmed = AlarmStateMachine.confirmWakeUp(dismissed, stopAt + 14 * 60_000L)
        assertTrue(confirmed is AlarmStateMachine.TransitionResult.Updated)
        val c = confirmed as AlarmStateMachine.TransitionResult.Updated
        assertEquals(AlarmInstanceState.CONFIRMED, c.instance.state)
        assertTrue(c.shouldCancelFollowUp)
        assertTrue(c.shouldCancelSnooze)
        assertTrue(c.shouldCancelTimeout)

        // Idempotent repeat confirmation
        val repeat = AlarmStateMachine.confirmWakeUp(c.instance, stopAt + 20 * 60_000L)
        assertTrue(repeat is AlarmStateMachine.TransitionResult.Updated)

        // Expired confirmation window rejected
        val expired = AlarmStateMachine.confirmWakeUp(dismissed, stopAt + 15 * 60_000L + 1L)
        assertTrue(expired is AlarmStateMachine.TransitionResult.Rejected)
    }
}

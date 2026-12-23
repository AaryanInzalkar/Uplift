package com.uplift.app.domain.alarm

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.LocalAlarm

/**
 * Pure state-transition engine enforcing strict Stage 5 invariants:
 * - Manual dismissal (`USER_STOPPED`) stops ringing and marks `UNCONFIRMED`, opening a
 *   15-minute confirmation window and arming Follow-Up (if enabled). Never confirms wake-up.
 * - Persisted auto-silence (`AUTO_SILENCED`) marks `UNCONFIRMED`, **closes the original
 *   occurrence's confirmation window immediately** (`confirmationDeadlineEpochMs = null`),
 *   and arms a separate Follow-Up occurrence (if enabled).
 * - Snooze (`SNOOZED`) is strictly distinct from Follow-Up, requires `snoozeCount < maxSnoozeCount`,
 *   and does NOT arm Follow-Up.
 * - Confirmation (`USER_CONFIRMED`) works while `RINGING` or while `UNCONFIRMED` within the
 *   confirmation window, is idempotent, and cancels pending Snooze and Follow-Up.
 */
object AlarmStateMachine {

    sealed interface TransitionResult {
        data class Updated(
            val instance: AlarmOccurrenceInstance,
            val shouldStopRinging: Boolean = false,
            val shouldCancelTimeout: Boolean = false,
            val shouldCancelSnooze: Boolean = false,
            val shouldCancelFollowUp: Boolean = false,
            val followUpTriggerAtEpochMs: Long? = null,
            val snoozeTriggerAtEpochMs: Long? = null,
        ) : TransitionResult

        data class Rejected(val reason: String) : TransitionResult
    }

    fun dismissByUser(
        instance: AlarmOccurrenceInstance,
        alarm: LocalAlarm,
        nowEpochMs: Long,
        config: AppConfig = AppConfig(),
    ): TransitionResult {
        if (instance.state != AlarmInstanceState.RINGING) {
            return TransitionResult.Rejected("Only a ringing alarm can be stopped.")
        }
        val windowMs = config.wakeUpConfirmationWindowMinutes * 60_000L
        val followUpAtMs = if (alarm.followUpEnabled) {
            val delayMin = alarm.followUpDelayMinutes ?: config.defaultFollowUpDelayMinutes
            nowEpochMs + delayMin * 60_000L
        } else {
            null
        }
        return TransitionResult.Updated(
            instance = instance.copy(
                state = AlarmInstanceState.UNCONFIRMED,
                resolutionReason = AlarmResolutionReason.USER_STOPPED,
                stoppedAtEpochMs = nowEpochMs,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = nowEpochMs + windowMs,
                followUpAtEpochMs = followUpAtMs,
            ),
            shouldStopRinging = true,
            shouldCancelTimeout = true,
            shouldCancelSnooze = true,
            followUpTriggerAtEpochMs = followUpAtMs,
        )
    }

    fun autoSilence(
        instance: AlarmOccurrenceInstance,
        alarm: LocalAlarm,
        nowEpochMs: Long,
        config: AppConfig = AppConfig(),
    ): TransitionResult {
        if (instance.state != AlarmInstanceState.RINGING) {
            return TransitionResult.Rejected("Instance is not actively ringing.")
        }
        val deadline = instance.autoSilenceAtEpochMs
        if (deadline != null && nowEpochMs < deadline) {
            return TransitionResult.Rejected("Auto-silence deadline has not elapsed yet.")
        }
        // Decision 1: Auto-silence closes the original occurrence's confirmation window immediately.
        val followUpAtMs = if (alarm.followUpEnabled) {
            val delayMin = alarm.followUpDelayMinutes ?: config.defaultFollowUpDelayMinutes
            nowEpochMs + delayMin * 60_000L
        } else {
            null
        }
        return TransitionResult.Updated(
            instance = instance.copy(
                state = AlarmInstanceState.UNCONFIRMED,
                resolutionReason = AlarmResolutionReason.AUTO_SILENCED,
                stoppedAtEpochMs = nowEpochMs,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = null,
                followUpAtEpochMs = followUpAtMs,
            ),
            shouldStopRinging = true,
            shouldCancelTimeout = true,
            shouldCancelSnooze = true,
            followUpTriggerAtEpochMs = followUpAtMs,
        )
    }

    fun supersedeByNewAlarm(
        instance: AlarmOccurrenceInstance,
        alarm: LocalAlarm,
        nowEpochMs: Long,
        config: AppConfig = AppConfig(),
    ): TransitionResult {
        if (instance.state != AlarmInstanceState.RINGING) {
            return TransitionResult.Rejected("Instance is not actively ringing.")
        }
        val windowMs = config.wakeUpConfirmationWindowMinutes * 60_000L
        val followUpAtMs = if (alarm.followUpEnabled) {
            val delayMin = alarm.followUpDelayMinutes ?: config.defaultFollowUpDelayMinutes
            nowEpochMs + delayMin * 60_000L
        } else {
            null
        }
        return TransitionResult.Updated(
            instance = instance.copy(
                state = AlarmInstanceState.UNCONFIRMED,
                resolutionReason = AlarmResolutionReason.SUPERSEDED,
                stoppedAtEpochMs = nowEpochMs,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = nowEpochMs + windowMs,
                followUpAtEpochMs = followUpAtMs,
            ),
            shouldStopRinging = true,
            shouldCancelTimeout = true,
            followUpTriggerAtEpochMs = followUpAtMs,
        )
    }

    fun snooze(
        instance: AlarmOccurrenceInstance,
        alarm: LocalAlarm,
        nowEpochMs: Long,
    ): TransitionResult {
        if (instance.state != AlarmInstanceState.RINGING) {
            return TransitionResult.Rejected("Only a ringing alarm can be snoozed.")
        }
        if (!alarm.snoozeEnabled) {
            return TransitionResult.Rejected("Snooze is turned off for this alarm.")
        }
        if (instance.snoozeCount >= alarm.maxSnoozeCount) {
            return TransitionResult.Rejected("Maximum snoozes reached.")
        }
        val nextCount = instance.snoozeCount + 1
        val snoozeAtMs = nowEpochMs + alarm.snoozeDurationMinutes * 60_000L
        return TransitionResult.Updated(
            instance = instance.copy(
                state = AlarmInstanceState.SNOOZED,
                resolutionReason = AlarmResolutionReason.SNOOZED,
                snoozeCount = nextCount,
                snoozeUntilEpochMs = snoozeAtMs,
                stoppedAtEpochMs = nowEpochMs,
                followUpAtEpochMs = null,
            ),
            shouldStopRinging = true,
            shouldCancelTimeout = true,
            shouldCancelFollowUp = false,
            snoozeTriggerAtEpochMs = snoozeAtMs,
        )
    }

    fun confirmWakeUp(
        instance: AlarmOccurrenceInstance,
        nowEpochMs: Long,
    ): TransitionResult {
        if (instance.state == AlarmInstanceState.CONFIRMED) {
            return TransitionResult.Updated(
                instance = instance,
                shouldStopRinging = false,
                shouldCancelTimeout = true,
                shouldCancelSnooze = true,
                shouldCancelFollowUp = true,
            )
        }
        if (!instance.canConfirmAt(nowEpochMs)) {
            return TransitionResult.Rejected("The confirmation window for this alarm has closed.")
        }
        val wasRinging = instance.state == AlarmInstanceState.RINGING
        return TransitionResult.Updated(
            instance = instance.copy(
                state = AlarmInstanceState.CONFIRMED,
                resolutionReason = AlarmResolutionReason.USER_CONFIRMED,
                stoppedAtEpochMs = instance.stoppedAtEpochMs ?: nowEpochMs,
                confirmedAtEpochMs = nowEpochMs,
                followUpAtEpochMs = null,
                snoozeUntilEpochMs = null,
            ),
            shouldStopRinging = wasRinging,
            shouldCancelTimeout = true,
            shouldCancelSnooze = true,
            shouldCancelFollowUp = true,
        )
    }
}

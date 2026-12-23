package com.uplift.app.domain.alarm

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

sealed interface AlarmValidationResult {
    data object Valid : AlarmValidationResult
    data class Invalid(val message: String) : AlarmValidationResult
}

object AlarmValidators {

    fun validateDraft(
        draft: SaveLocalAlarmDraft,
        existingAlarmCount: Int,
        zoneId: ZoneId,
        now: Instant,
        config: AppConfig = AppConfig(),
    ): AlarmValidationResult {
        if (draft.id == null && existingAlarmCount >= config.maxLocalAlarmsPerUser) {
            return AlarmValidationResult.Invalid(
                "You can keep up to ${config.maxLocalAlarmsPerUser} local alarms on this device.",
            )
        }
        if (draft.hour !in 0..23 || draft.minute !in 0..59) {
            return AlarmValidationResult.Invalid("Choose a valid alarm time.")
        }
        val trimmedLabel = draft.label?.trim().orEmpty()
        if (trimmedLabel.length > config.maxAlarmLabelLength) {
            return AlarmValidationResult.Invalid(
                "Alarm label must be ${config.maxAlarmLabelLength} characters or fewer.",
            )
        }
        if (draft.snoozeEnabled && draft.snoozeDurationMinutes !in config.snoozeDurationPresetMinutes) {
            return AlarmValidationResult.Invalid("Choose a supported snooze duration.")
        }
        if (draft.maxSnoozeCount < 0 || draft.maxSnoozeCount > config.defaultMaxSnoozeCount) {
            return AlarmValidationResult.Invalid(
                "Maximum snoozes must be between 0 and ${config.defaultMaxSnoozeCount}.",
            )
        }
        if (draft.followUpEnabled) {
            val delay = draft.followUpDelayMinutes
            if (delay == null || delay !in config.followUpDelayPresetMinutes) {
                return AlarmValidationResult.Invalid("Choose a supported follow-up delay.")
            }
        }
        if (!AlarmRepeatMask.isRecurring(draft.repeatDaysMask)) {
            if (draft.scheduledDateIso != null) {
                val parsed = runCatching { LocalDate.parse(draft.scheduledDateIso) }.getOrNull()
                    ?: return AlarmValidationResult.Invalid("Choose a valid alarm date.")
                val nextTrigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
                    hour = draft.hour,
                    minute = draft.minute,
                    scheduledDateIso = parsed.toString(),
                    repeatDaysMask = AlarmRepeatMask.NONE,
                    zoneId = zoneId,
                    now = now,
                )
                if (nextTrigger == null) {
                    return AlarmValidationResult.Invalid("Choose a time in the future.")
                }
            }
        }
        return AlarmValidationResult.Valid
    }
}

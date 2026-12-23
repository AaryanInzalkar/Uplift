package com.uplift.app.domain.alarm

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmValidatorsTest {

    private val zone = ZoneId.of("Asia/Kolkata")
    private val now = ZonedDateTime.of(2026, 12, 23, 8, 0, 0, 0, zone).toInstant()
    private val config = AppConfig()

    @Test
    fun validOneShotDraft_passes() {
        val result = AlarmValidators.validateDraft(
            draft = SaveLocalAlarmDraft(
                hour = 9,
                minute = 0,
                scheduledDateIso = "2026-12-23",
                label = "Morning study",
            ),
            existingAlarmCount = 0,
            zoneId = zone,
            now = now,
            config = config,
        )
        assertTrue(result is AlarmValidationResult.Valid)
    }

    @Test
    fun newAlarmAtLimit_isRejected() {
        val result = AlarmValidators.validateDraft(
            draft = SaveLocalAlarmDraft(hour = 9, minute = 0),
            existingAlarmCount = config.maxLocalAlarmsPerUser,
            zoneId = zone,
            now = now,
            config = config,
        )
        assertTrue(result is AlarmValidationResult.Invalid)
    }

    @Test
    fun labelTooLong_isRejected() {
        val result = AlarmValidators.validateDraft(
            draft = SaveLocalAlarmDraft(
                hour = 9,
                minute = 0,
                label = "a".repeat(config.maxAlarmLabelLength + 1),
            ),
            existingAlarmCount = 0,
            zoneId = zone,
            now = now,
            config = config,
        )
        assertTrue(result is AlarmValidationResult.Invalid)
    }

    @Test
    fun pastOneShot_isRejected() {
        val result = AlarmValidators.validateDraft(
            draft = SaveLocalAlarmDraft(
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-23",
                repeatDaysMask = AlarmRepeatMask.NONE,
            ),
            existingAlarmCount = 0,
            zoneId = zone,
            now = now,
            config = config,
        )
        assertTrue(result is AlarmValidationResult.Invalid)
    }

    @Test
    fun followUpEnabledWithInvalidPreset_isRejected() {
        val result = AlarmValidators.validateDraft(
            draft = SaveLocalAlarmDraft(
                hour = 9,
                minute = 0,
                followUpEnabled = true,
                followUpDelayMinutes = 12,
            ),
            existingAlarmCount = 0,
            zoneId = zone,
            now = now,
            config = config,
        )
        assertTrue(result is AlarmValidationResult.Invalid)
    }
}

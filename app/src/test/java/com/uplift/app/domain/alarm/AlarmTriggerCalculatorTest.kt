package com.uplift.app.domain.alarm

import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.LocalAlarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmTriggerCalculatorTest {

    private val kolkata = ZoneId.of("Asia/Kolkata")
    private val newYork = ZoneId.of("America/New_York")

    @Test
    fun oneShot_sameDayFutureTime_schedulesToday() {
        val now = ZonedDateTime.of(2026, 12, 23, 6, 0, 0, 0, kolkata).toInstant()
        val trigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = 7,
            minute = 30,
            scheduledDateIso = "2026-12-23",
            repeatDaysMask = AlarmRepeatMask.NONE,
            zoneId = kolkata,
            now = now,
        )
        val expected = ZonedDateTime.of(2026, 12, 23, 7, 30, 0, 0, kolkata).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun oneShot_inferredDate_pastTimeRollsToTomorrow() {
        val now = ZonedDateTime.of(2026, 12, 23, 9, 0, 0, 0, kolkata).toInstant()
        val trigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = 7,
            minute = 30,
            scheduledDateIso = null,
            repeatDaysMask = AlarmRepeatMask.NONE,
            zoneId = kolkata,
            now = now,
        )
        val expected = ZonedDateTime.of(2026, 12, 24, 7, 30, 0, 0, kolkata).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun oneShot_explicitPastDate_returnsNull() {
        val now = ZonedDateTime.of(2026, 12, 23, 9, 0, 0, 0, kolkata).toInstant()
        val trigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = 7,
            minute = 30,
            scheduledDateIso = "2026-12-23",
            repeatDaysMask = AlarmRepeatMask.NONE,
            zoneId = kolkata,
            now = now,
        )
        assertNull(trigger)
    }

    @Test
    fun recurring_weekdaysMask_skipsWeekend() {
        // Friday 2026-12-25 10:00 -> next weekday is Monday 2026-12-28 06:45
        val now = ZonedDateTime.of(2026, 12, 25, 10, 0, 0, 0, kolkata).toInstant()
        val weekdays = AlarmRepeatMask.toMask(
            setOf(
                DayOfWeek.MONDAY,
                DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY,
                DayOfWeek.THURSDAY,
                DayOfWeek.FRIDAY,
            ),
        )
        val trigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = 6,
            minute = 45,
            scheduledDateIso = null,
            repeatDaysMask = weekdays,
            zoneId = kolkata,
            now = now,
        )
        val expected = ZonedDateTime.of(2026, 12, 28, 6, 45, 0, 0, kolkata).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun recurring_dstSpringForwardGap_resolvesValidLocalTime() {
        // America/New_York 2026-03-08 02:30 does not exist (jumps 02:00 -> 03:00 EDT).
        val now = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, newYork).toInstant()
        val trigger = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = 2,
            minute = 30,
            scheduledDateIso = null,
            repeatDaysMask = AlarmRepeatMask.ALL_DAYS,
            zoneId = newYork,
            now = now,
        )
        val resolved = Instant.ofEpochMilli(trigger!!).atZone(newYork)
        assertEquals(LocalDate.of(2026, 3, 8), resolved.toLocalDate())
        assertEquals(LocalTime.of(3, 30), resolved.toLocalTime())
    }

    @Test
    fun reconciliation_timezoneChange_anchorsPersonalAlarmToNewWallClock() {
        val alarm = LocalAlarm(
            id = "a1",
            ownerUserId = "u1",
            alarmRequestCode = 1,
            hour = 7,
            minute = 0,
            scheduledDateIso = null,
            repeatDaysMask = AlarmRepeatMask.ALL_DAYS,
            timezoneId = kolkata.id,
            enabled = true,
            createdAtEpochMs = 0L,
            updatedAtEpochMs = 0L,
        )
        val now = ZonedDateTime.of(2026, 12, 23, 6, 0, 0, 0, newYork).toInstant()
        val decision = AlarmTriggerCalculator.evaluateReconciliation(
            alarm = alarm,
            now = now,
            currentZoneId = newYork,
            graceWindowMinutes = 2,
        )
        assertTrue(decision is AlarmTriggerCalculator.ReconciliationDecision.Reschedule)
        val reschedule = decision as AlarmTriggerCalculator.ReconciliationDecision.Reschedule
        assertEquals(newYork.id, reschedule.timezoneId)
        assertEquals(
            ZonedDateTime.of(2026, 12, 23, 7, 0, 0, 0, newYork).toInstant().toEpochMilli(),
            reschedule.triggerAtEpochMs,
        )
    }

    @Test
    fun reconciliation_oneShotWithinGraceWindow_isDue_andBeyondGraceWindow_isMissed() {
        val alarm = LocalAlarm(
            id = "a2",
            ownerUserId = "u1",
            alarmRequestCode = 2,
            hour = 7,
            minute = 0,
            scheduledDateIso = "2026-12-23",
            repeatDaysMask = AlarmRepeatMask.NONE,
            timezoneId = kolkata.id,
            enabled = true,
            createdAtEpochMs = 0L,
            updatedAtEpochMs = 0L,
        )
        val oneMinLate = ZonedDateTime.of(2026, 12, 23, 7, 1, 0, 0, kolkata).toInstant()
        val fiveMinLate = ZonedDateTime.of(2026, 12, 23, 7, 5, 0, 0, kolkata).toInstant()

        assertEquals(
            AlarmTriggerCalculator.ReconciliationDecision.DueWithinGraceWindow,
            AlarmTriggerCalculator.evaluateReconciliation(alarm, oneMinLate, kolkata, graceWindowMinutes = 2),
        )
        assertEquals(
            AlarmTriggerCalculator.ReconciliationDecision.MarkMissed,
            AlarmTriggerCalculator.evaluateReconciliation(alarm, fiveMinLate, kolkata, graceWindowMinutes = 2),
        )
    }
}

package com.uplift.app.domain.alarm

import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.LocalAlarm
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Pure Kotlin trigger-time calculator anchored to local wall-clock time (`hour`, `minute`)
 * in the alarm's IANA timezone (or device timezone when reconciling local personal alarms).
 *
 * Handles:
 * - One-shot alarms (with optional `YYYY-MM-DD` date)
 * - Recurring weekday bitmask alarms (`Mon=1 .. Sun=64`)
 * - DST spring-forward gaps (`ZonedDateTime.of(date, time, zone)` resolves forward to valid time)
 * - DST fall-back overlaps (chooses the earlier valid offset for that local clock time)
 * - Clock jumps forward/backward with an explicit grace window for one-shot alarms
 */
object AlarmTriggerCalculator {

    fun calculateNextTriggerEpochMs(
        hour: Int,
        minute: Int,
        scheduledDateIso: String?,
        repeatDaysMask: Int,
        zoneId: ZoneId,
        now: Instant,
    ): Long? {
        require(hour in 0..23) { "Hour must be 0..23, got $hour" }
        require(minute in 0..59) { "Minute must be 0..59, got $minute" }

        val localTime = LocalTime.of(hour, minute)
        val nowZoned = now.atZone(zoneId)

        if (!AlarmRepeatMask.isRecurring(repeatDaysMask)) {
            val targetDate = scheduledDateIso?.let { raw ->
                runCatching { LocalDate.parse(raw) }.getOrNull()
            } ?: run {
                val todayCandidate = ZonedDateTime.of(nowZoned.toLocalDate(), localTime, zoneId)
                if (todayCandidate.toInstant().isAfter(now)) {
                    nowZoned.toLocalDate()
                } else {
                    nowZoned.toLocalDate().plusDays(1)
                }
            }
            val candidate = ZonedDateTime.of(targetDate, localTime, zoneId).toInstant()
            return if (candidate.isAfter(now)) candidate.toEpochMilli() else null
        }

        val days = AlarmRepeatMask.toDays(repeatDaysMask)
        // Search up to 8 days ahead (covers today after DST/current instant plus full week).
        for (dayOffset in 0..7) {
            val date = nowZoned.toLocalDate().plusDays(dayOffset.toLong())
            if (date.dayOfWeek !in days) continue
            val candidate = ZonedDateTime.of(date, localTime, zoneId).toInstant()
            if (candidate.isAfter(now)) {
                return candidate.toEpochMilli()
            }
        }
        return null
    }

    /**
     * Reconciles an existing enabled alarm after boot, app update, timezone change, or clock change.
     * Personal alarms remain wall-clock anchored to [currentZoneId].
     */
    sealed interface ReconciliationDecision {
        data class Reschedule(val triggerAtEpochMs: Long, val timezoneId: String) : ReconciliationDecision
        data object DueWithinGraceWindow : ReconciliationDecision
        data object MarkMissed : ReconciliationDecision
        data object SkipDisabled : ReconciliationDecision
    }

    fun evaluateReconciliation(
        alarm: LocalAlarm,
        now: Instant,
        currentZoneId: ZoneId,
        graceWindowMinutes: Long,
    ): ReconciliationDecision {
        if (!alarm.enabled) return ReconciliationDecision.SkipDisabled

        val targetZone = if (alarm.alarmType.name == "PERSONAL") {
            currentZoneId
        } else {
            runCatching { ZoneId.of(alarm.timezoneId) }.getOrDefault(currentZoneId)
        }

        if (alarm.isRecurring) {
            val nextMs = calculateNextTriggerEpochMs(
                hour = alarm.hour,
                minute = alarm.minute,
                scheduledDateIso = null,
                repeatDaysMask = alarm.repeatDaysMask,
                zoneId = targetZone,
                now = now,
            ) ?: return ReconciliationDecision.MarkMissed
            return ReconciliationDecision.Reschedule(nextMs, targetZone.id)
        }

        // One-shot alarm: evaluate its intended local wall-clock time.
        val intendedInstant = alarm.scheduledDateIso?.let { raw ->
            runCatching {
                ZonedDateTime.of(LocalDate.parse(raw), LocalTime.of(alarm.hour, alarm.minute), targetZone)
                    .toInstant()
            }.getOrNull()
        } ?: alarm.nextTriggerAtEpochMs?.let(Instant::ofEpochMilli)
            ?: return ReconciliationDecision.MarkMissed

        return when {
            intendedInstant.isAfter(now) ->
                ReconciliationDecision.Reschedule(intendedInstant.toEpochMilli(), targetZone.id)
            Duration.between(intendedInstant, now) <= Duration.ofMinutes(graceWindowMinutes) ->
                ReconciliationDecision.DueWithinGraceWindow
            else ->
                ReconciliationDecision.MarkMissed
        }
    }

    /**
     * Suggests the `YYYY-MM-DD` date string for a one-shot alarm created at [now] in [zoneId].
     */
    fun inferDefaultOneShotDateIso(hour: Int, minute: Int, zoneId: ZoneId, now: Instant): String {
        val nowZoned = now.atZone(zoneId)
        val todayCandidate = ZonedDateTime.of(nowZoned.toLocalDate(), LocalTime.of(hour, minute), zoneId)
        val targetDate = if (todayCandidate.toInstant().isAfter(now)) {
            nowZoned.toLocalDate()
        } else {
            nowZoned.toLocalDate().plusDays(1)
        }
        return targetDate.toString()
    }
}

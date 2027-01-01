package com.uplift.app.domain.model

import java.time.DayOfWeek
import java.time.ZoneId

enum class AlarmType {
    PERSONAL,
    REMOTE,
}

enum class ConfirmationMethod {
    MATHS,
    ONE_TAP,
}

enum class SchedulingPrecision {
    EXACT,
    INEXACT_FALLBACK,
    UNSCHEDULED,
}

enum class AlarmStatus {
    SCHEDULED,
    DISABLED,
    COMPLETED,
    UNCONFIRMED,
    MISSED,
    SCHEDULING_FAILED,
    CANCELLED,
}

enum class AlarmInstanceKind {
    PRIMARY,
    SNOOZE,
    FOLLOW_UP,
}

enum class AlarmInstanceState {
    RINGING,
    SNOOZED,
    CONFIRMED,
    UNCONFIRMED,
    MISSED,
    CANCELLED,
}

enum class AlarmDeliveryMode {
    FOREGROUND_SERVICE,
    FALLBACK_AUDIBLE_NOTIFICATION,
    BLOCKED_NO_PERMISSION,
}

enum class AlarmResolutionReason {
    USER_CONFIRMED,
    USER_STOPPED,
    AUTO_SILENCED,
    SNOOZED,
    SUPERSEDED,
    CANCELLED,
    MISSED,
}

enum class AlarmSyncStatus {
    LOCAL_ONLY,
    PENDING_SYNC,
    SYNCED,
}

/**
 * Write-ahead local trigger evidence for remote alarms.
 * Records OS API acceptance state only; never proves human perception.
 */
enum class AlarmTriggerEvidence {
    NONE,
    TRIGGER_ACCEPTED,
    ALERT_STARTING,
    ALERT_DISPATCHED,
}

/**
 * Per-occurrence remote synchronization state for alarm instances.
 * Preserves local wake-up confirmation durably even if server rejects past the 15-min window.
 */
enum class InstanceServerSyncState {
    LOCAL_ONLY,
    PENDING_SYNC,
    SYNCED,
    REJECTED_WINDOW_CLOSED,
}

/**
 * Bitmask representation for weekly repeat days (`Mon=1 .. Sun=64`; `0` = one-shot).
 */
object AlarmRepeatMask {
    const val NONE = 0
    const val ALL_DAYS = 0b111_1111

    fun bitFor(day: DayOfWeek): Int = 1 shl (day.value - 1)

    fun toMask(days: Set<DayOfWeek>): Int = days.fold(0) { acc, day -> acc or bitFor(day) }

    fun toDays(mask: Int): Set<DayOfWeek> = buildSet {
        for (day in DayOfWeek.entries) {
            if ((mask and bitFor(day)) != 0) add(day)
        }
    }

    fun isRecurring(mask: Int): Boolean = (mask and ALL_DAYS) != 0

    fun formatSummary(mask: Int): String {
        val days = toDays(mask)
        return when {
            days.isEmpty() -> "Once"
            days.size == 7 -> "Every day"
            days == setOf(
                DayOfWeek.MONDAY,
                DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY,
                DayOfWeek.THURSDAY,
                DayOfWeek.FRIDAY,
            ) -> "Weekdays"
            days == setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) -> "Weekends"
            else -> days.sortedBy { it.value }.joinToString(", ") { day ->
                when (day) {
                    DayOfWeek.MONDAY -> "Mon"
                    DayOfWeek.TUESDAY -> "Tue"
                    DayOfWeek.WEDNESDAY -> "Wed"
                    DayOfWeek.THURSDAY -> "Thu"
                    DayOfWeek.FRIDAY -> "Fri"
                    DayOfWeek.SATURDAY -> "Sat"
                    DayOfWeek.SUNDAY -> "Sun"
                }
            }
        }
    }
}

data class LocalAlarm(
    val id: String,
    val ownerUserId: String,
    val alarmRequestCode: Int,
    val alarmType: AlarmType = AlarmType.PERSONAL,
    val circleId: String? = null,
    val senderDisplayName: String? = null,
    val label: String? = null,
    val hour: Int,
    val minute: Int,
    val scheduledDateIso: String? = null,
    val repeatDaysMask: Int = AlarmRepeatMask.NONE,
    val timezoneId: String = ZoneId.systemDefault().id,
    val nextTriggerAtEpochMs: Long? = null,
    val enabled: Boolean = true,
    val confirmationMethod: ConfirmationMethod = ConfirmationMethod.MATHS,
    val snoozeEnabled: Boolean = true,
    val snoozeDurationMinutes: Int = 10,
    val maxSnoozeCount: Int = 3,
    val followUpEnabled: Boolean = false,
    val followUpDelayMinutes: Int? = null,
    val vibrateEnabled: Boolean = true,
    val schedulingPrecision: SchedulingPrecision = SchedulingPrecision.UNSCHEDULED,
    val status: AlarmStatus = AlarmStatus.DISABLED,
    val syncStatus: AlarmSyncStatus = AlarmSyncStatus.LOCAL_ONLY,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val requestedByUserId: String? = null,
    val remoteStateVersion: Long = 0L,
    val serverStatus: String? = null,
    val migrationState: String = "none",
    val scheduledDeviceId: String? = null,
    val requestExpiresAtEpochMs: Long? = null,
    val serverScheduledAtEpochMs: Long? = null,
    /**
     * Sole canonical, immutable (write-once) timestamp of the first confirmed OS alert dispatch
     * (`ALERT_DISPATCHED`) for the PRIMARY occurrence. Never written at `TRIGGER_ACCEPTED`/
     * `ALERT_STARTING`, and never overwritten on `SNOOZE`. Snooze occurrences read this
     * canonical anchor through their parent [LocalAlarm].
     */
    val primaryTriggeredAtEpochMs: Long? = null,
    val requiresReconcileBeforeRing: Boolean = false,
    val lastReconciledAtEpochMs: Long? = null,
    /**
     * Privacy-redacted local cancel reason persisted on `cancel_requested`/`cancelled` for UI
     * display. Never stores unredacted reverse-direction `user_blocked`; cleared on account cleanup.
     */
    val cancelReason: String? = null,
) {
    val isRecurring: Boolean get() = AlarmRepeatMask.isRecurring(repeatDaysMask)
    val repeatDays: Set<DayOfWeek> get() = AlarmRepeatMask.toDays(repeatDaysMask)
}

data class AlarmOccurrenceInstance(
    val id: String,
    val alarmId: String,
    val ownerUserId: String,
    val instanceKind: AlarmInstanceKind,
    val scheduledForEpochMs: Long,
    val state: AlarmInstanceState,
    val deliveryMode: AlarmDeliveryMode? = null,
    val resolutionReason: AlarmResolutionReason? = null,
    val snoozeCount: Int = 0,
    val snoozeUntilEpochMs: Long? = null,
    val followUpAtEpochMs: Long? = null,
    val triggeredAtEpochMs: Long? = null,
    val autoSilenceAtEpochMs: Long? = null,
    val stoppedAtEpochMs: Long? = null,
    val confirmedAtEpochMs: Long? = null,
    val confirmationDeadlineEpochMs: Long? = null,
    val createdAtEpochMs: Long,
    val triggerEvidence: AlarmTriggerEvidence = AlarmTriggerEvidence.NONE,
    val serverSyncState: InstanceServerSyncState = InstanceServerSyncState.LOCAL_ONLY,
) {
    fun canConfirmAt(nowEpochMs: Long): Boolean = when (state) {
        AlarmInstanceState.RINGING -> true
        AlarmInstanceState.UNCONFIRMED ->
            confirmationDeadlineEpochMs != null && nowEpochMs <= confirmationDeadlineEpochMs
        else -> false
    }

    fun canSnooze(alarm: LocalAlarm): Boolean =
        state == AlarmInstanceState.RINGING &&
            alarm.snoozeEnabled &&
            snoozeCount < alarm.maxSnoozeCount
}

data class AlarmCapabilityStatus(
    val canScheduleExactAlarms: Boolean,
    val areNotificationsEnabled: Boolean,
    val isRingingChannelEnabled: Boolean,
    val isFallbackChannelEnabled: Boolean,
    val canUseFullScreenIntent: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
) {
    val hasAnyNotificationBlock: Boolean
        get() = !areNotificationsEnabled || !isRingingChannelEnabled
}

data class AlarmPreferences(
    val defaultConfirmationMethod: ConfirmationMethod = ConfirmationMethod.MATHS,
    val defaultSnoozeEnabled: Boolean = true,
    val defaultSnoozeDurationMinutes: Int = 10,
    val defaultFollowUpEnabled: Boolean = false,
    val defaultFollowUpDelayMinutes: Int = 10,
    val defaultVibrateEnabled: Boolean = true,
)

data class MathChallenge(
    val prompt: String,
    val expectedAnswer: Int,
) {
    fun verifyAnswer(rawInput: String): Boolean {
        val parsed = rawInput.trim().toIntOrNull() ?: return false
        return parsed == expectedAnswer
    }
}

data class SaveLocalAlarmDraft(
    val id: String? = null,
    val hour: Int,
    val minute: Int,
    val scheduledDateIso: String? = null,
    val repeatDaysMask: Int = AlarmRepeatMask.NONE,
    val label: String? = null,
    val confirmationMethod: ConfirmationMethod = ConfirmationMethod.MATHS,
    val snoozeEnabled: Boolean = true,
    val snoozeDurationMinutes: Int = 10,
    val maxSnoozeCount: Int = 3,
    val followUpEnabled: Boolean = false,
    val followUpDelayMinutes: Int? = null,
    val vibrateEnabled: Boolean = true,
    val allowApproximateFallback: Boolean = false,
    val timezoneId: String? = null,
)

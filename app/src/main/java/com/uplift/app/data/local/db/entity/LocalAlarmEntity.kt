package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision

@Entity(
    tableName = "local_alarms",
    indices = [
        Index(value = ["owner_user_id", "enabled", "next_trigger_at_epoch_ms"]),
        Index(value = ["alarm_request_code"], unique = true),
        Index(value = ["owner_user_id", "alarm_type", "requires_reconcile_before_ring"]),
    ],
)
data class LocalAlarmEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "alarm_request_code")
    val alarmRequestCode: Int,
    @ColumnInfo(name = "alarm_type")
    val alarmType: String,
    @ColumnInfo(name = "circle_id")
    val circleId: String?,
    @ColumnInfo(name = "sender_display_name")
    val senderDisplayName: String?,
    @ColumnInfo(name = "label")
    val label: String?,
    @ColumnInfo(name = "hour")
    val hour: Int,
    @ColumnInfo(name = "minute")
    val minute: Int,
    @ColumnInfo(name = "scheduled_date_iso")
    val scheduledDateIso: String?,
    @ColumnInfo(name = "repeat_days_mask")
    val repeatDaysMask: Int,
    @ColumnInfo(name = "timezone_id")
    val timezoneId: String,
    @ColumnInfo(name = "next_trigger_at_epoch_ms")
    val nextTriggerAtEpochMs: Long?,
    @ColumnInfo(name = "enabled")
    val enabled: Boolean,
    @ColumnInfo(name = "confirmation_method")
    val confirmationMethod: String,
    @ColumnInfo(name = "snooze_enabled")
    val snoozeEnabled: Boolean,
    @ColumnInfo(name = "snooze_duration_minutes")
    val snoozeDurationMinutes: Int,
    @ColumnInfo(name = "max_snooze_count")
    val maxSnoozeCount: Int,
    @ColumnInfo(name = "follow_up_enabled")
    val followUpEnabled: Boolean,
    @ColumnInfo(name = "follow_up_delay_minutes")
    val followUpDelayMinutes: Int?,
    @ColumnInfo(name = "vibrate_enabled")
    val vibrateEnabled: Boolean,
    @ColumnInfo(name = "scheduling_precision")
    val schedulingPrecision: String,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "sync_status")
    val syncStatus: String,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
    @ColumnInfo(name = "requested_by_user_id")
    val requestedByUserId: String? = null,
    @ColumnInfo(name = "remote_state_version", defaultValue = "0")
    val remoteStateVersion: Long = 0L,
    @ColumnInfo(name = "server_status")
    val serverStatus: String? = null,
    @ColumnInfo(name = "migration_state", defaultValue = "'none'")
    val migrationState: String = "none",
    @ColumnInfo(name = "scheduled_device_id")
    val scheduledDeviceId: String? = null,
    @ColumnInfo(name = "request_expires_at_epoch_ms")
    val requestExpiresAtEpochMs: Long? = null,
    @ColumnInfo(name = "server_scheduled_at_epoch_ms")
    val serverScheduledAtEpochMs: Long? = null,
    /**
     * Sole canonical, immutable (write-once) timestamp of the first confirmed OS alert dispatch
     * (`ALERT_DISPATCHED`) for the PRIMARY occurrence. Never written at `TRIGGER_ACCEPTED`/
     * `ALERT_STARTING`, and never overwritten on `SNOOZE`. Snooze occurrences read this
     * canonical anchor through their parent [LocalAlarmEntity].
     */
    @ColumnInfo(name = "primary_triggered_at_epoch_ms")
    val primaryTriggeredAtEpochMs: Long? = null,
    @ColumnInfo(name = "requires_reconcile_before_ring", defaultValue = "0")
    val requiresReconcileBeforeRing: Boolean = false,
    @ColumnInfo(name = "last_reconciled_at_epoch_ms")
    val lastReconciledAtEpochMs: Long? = null,
    /**
     * Privacy-redacted local cancel reason persisted on `cancel_requested`/`cancelled` for UI
     * display. Never stores unredacted reverse-direction `user_blocked`; cleared on account cleanup.
     */
    @ColumnInfo(name = "cancel_reason")
    val cancelReason: String? = null,
) {
    fun toDomain(): LocalAlarm = LocalAlarm(
        id = id,
        ownerUserId = ownerUserId,
        alarmRequestCode = alarmRequestCode,
        alarmType = runCatching { AlarmType.valueOf(alarmType) }.getOrDefault(AlarmType.PERSONAL),
        circleId = circleId,
        senderDisplayName = senderDisplayName,
        label = label,
        hour = hour,
        minute = minute,
        scheduledDateIso = scheduledDateIso,
        repeatDaysMask = repeatDaysMask,
        timezoneId = timezoneId,
        nextTriggerAtEpochMs = nextTriggerAtEpochMs,
        enabled = enabled,
        confirmationMethod = runCatching { ConfirmationMethod.valueOf(confirmationMethod) }
            .getOrDefault(ConfirmationMethod.MATHS),
        snoozeEnabled = snoozeEnabled,
        snoozeDurationMinutes = snoozeDurationMinutes,
        maxSnoozeCount = maxSnoozeCount,
        followUpEnabled = followUpEnabled,
        followUpDelayMinutes = followUpDelayMinutes,
        vibrateEnabled = vibrateEnabled,
        schedulingPrecision = runCatching { SchedulingPrecision.valueOf(schedulingPrecision) }
            .getOrDefault(SchedulingPrecision.UNSCHEDULED),
        status = runCatching { AlarmStatus.valueOf(status) }.getOrDefault(AlarmStatus.DISABLED),
        syncStatus = runCatching { AlarmSyncStatus.valueOf(syncStatus) }
            .getOrDefault(AlarmSyncStatus.LOCAL_ONLY),
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        requestedByUserId = requestedByUserId,
        remoteStateVersion = remoteStateVersion,
        serverStatus = serverStatus,
        migrationState = migrationState,
        scheduledDeviceId = scheduledDeviceId,
        requestExpiresAtEpochMs = requestExpiresAtEpochMs,
        serverScheduledAtEpochMs = serverScheduledAtEpochMs,
        primaryTriggeredAtEpochMs = primaryTriggeredAtEpochMs,
        requiresReconcileBeforeRing = requiresReconcileBeforeRing,
        lastReconciledAtEpochMs = lastReconciledAtEpochMs,
        cancelReason = cancelReason,
    )

    companion object {
        fun fromDomain(alarm: LocalAlarm): LocalAlarmEntity = LocalAlarmEntity(
            id = alarm.id,
            ownerUserId = alarm.ownerUserId,
            alarmRequestCode = alarm.alarmRequestCode,
            alarmType = alarm.alarmType.name,
            circleId = alarm.circleId,
            senderDisplayName = alarm.senderDisplayName,
            label = alarm.label,
            hour = alarm.hour,
            minute = alarm.minute,
            scheduledDateIso = alarm.scheduledDateIso,
            repeatDaysMask = alarm.repeatDaysMask,
            timezoneId = alarm.timezoneId,
            nextTriggerAtEpochMs = alarm.nextTriggerAtEpochMs,
            enabled = alarm.enabled,
            confirmationMethod = alarm.confirmationMethod.name,
            snoozeEnabled = alarm.snoozeEnabled,
            snoozeDurationMinutes = alarm.snoozeDurationMinutes,
            maxSnoozeCount = alarm.maxSnoozeCount,
            followUpEnabled = alarm.followUpEnabled,
            followUpDelayMinutes = alarm.followUpDelayMinutes,
            vibrateEnabled = alarm.vibrateEnabled,
            schedulingPrecision = alarm.schedulingPrecision.name,
            status = alarm.status.name,
            syncStatus = alarm.syncStatus.name,
            createdAtEpochMs = alarm.createdAtEpochMs,
            updatedAtEpochMs = alarm.updatedAtEpochMs,
            requestedByUserId = alarm.requestedByUserId,
            remoteStateVersion = alarm.remoteStateVersion,
            serverStatus = alarm.serverStatus,
            migrationState = alarm.migrationState,
            scheduledDeviceId = alarm.scheduledDeviceId,
            requestExpiresAtEpochMs = alarm.requestExpiresAtEpochMs,
            serverScheduledAtEpochMs = alarm.serverScheduledAtEpochMs,
            primaryTriggeredAtEpochMs = alarm.primaryTriggeredAtEpochMs,
            requiresReconcileBeforeRing = alarm.requiresReconcileBeforeRing,
            lastReconciledAtEpochMs = alarm.lastReconciledAtEpochMs,
            cancelReason = alarm.cancelReason,
        )
    }
}

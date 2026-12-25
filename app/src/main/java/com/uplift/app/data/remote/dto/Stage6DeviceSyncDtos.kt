package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class SchedulingFailureReasonWire {
    @SerialName("exact_alarm_denied")
    EXACT_ALARM_DENIED,

    @SerialName("notifications_blocked")
    NOTIFICATIONS_BLOCKED,

    @SerialName("device_unregistered")
    DEVICE_UNREGISTERED,

    @SerialName("local_scheduler_error")
    LOCAL_SCHEDULER_ERROR,
}

@Serializable
enum class RemoteLifecycleEventTypeWire {
    @SerialName("triggered")
    TRIGGERED,

    @SerialName("confirm_wakeup")
    CONFIRM_WAKEUP,

    @SerialName("unconfirmed")
    UNCONFIRMED,
}

@Serializable
enum class UnconfirmedReasonWire {
    @SerialName("auto_silenced")
    AUTO_SILENCED,

    @SerialName("window_expired_local")
    WINDOW_EXPIRED_LOCAL,
}

// --- alarm-device-sync requests ---

@Serializable
data class ReconcilePendingRequestDto(
    val action: String = "reconcile_pending",
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("known_local_alarm_ids")
    val knownLocalAlarmIds: List<String> = emptyList(),
)

@Serializable
data class ConfirmScheduledRequestDto(
    val action: String = "confirm_scheduled",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
    val precision: String = "exact",
)

@Serializable
data class ReportSchedulingFailedRequestDto(
    val action: String = "report_scheduling_failed",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("failure_reason")
    val failureReason: SchedulingFailureReasonWire,
)

@Serializable
data class ConfirmCancelledRequestDto(
    val action: String = "confirm_cancelled",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
)

@Serializable
data class ReportLifecycleRequestDto(
    val action: String = "report_lifecycle",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("event_type")
    val eventType: RemoteLifecycleEventTypeWire,
    @SerialName("triggered_at")
    val triggeredAt: String? = null,
    @SerialName("confirmed_at")
    val confirmedAt: String? = null,
    @SerialName("unconfirmed_reason")
    val unconfirmedReason: UnconfirmedReasonWire? = null,
    @SerialName("was_auto_silenced")
    val wasAutoSilenced: Boolean = false,
)

@Serializable
data class ReportMissedRequestDto(
    val action: String = "report_missed",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("reported_at")
    val reportedAt: String? = null,
)

@Serializable
data class ConfirmMigrationReleaseRequestDto(
    val action: String = "confirm_migration_release",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
)

// --- alarm-device-sync responses ---

@Serializable
data class ReconcileActiveAlarmDto(
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("state_version")
    val stateVersion: Long,
    val status: String,
    @SerialName("cancel_reason")
    val cancelReason: String? = null,
    @SerialName("migration_state")
    val migrationState: String = "none",
    @SerialName("assigned_to_this_device")
    val assignedToThisDevice: Boolean,
    @SerialName("scheduled_at")
    val scheduledAt: String,
    @SerialName("request_expires_at")
    val requestExpiresAt: String? = null,
    @SerialName("timezone_id")
    val timezoneId: String,
    @SerialName("circle_id")
    val circleId: String? = null,
    val label: String? = null,
    @SerialName("sender_display_name")
    val senderDisplayName: String? = null,
    @SerialName("requested_by_user_id")
    val requestedByUserId: String,
    @SerialName("confirmation_method")
    val confirmationMethod: String,
    @SerialName("follow_up_enabled")
    val followUpEnabled: Boolean,
    @SerialName("follow_up_delay_minutes")
    val followUpDelayMinutes: Int? = null,
)

@Serializable
data class KnownAlarmResolutionDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val resolution: String,
    @SerialName("state_version")
    val stateVersion: Long,
    val status: String? = null,
    @SerialName("expiry_outcome")
    val expiryOutcome: String? = null,
    @SerialName("cancel_reason")
    val cancelReason: String? = null,
    @SerialName("migration_state")
    val migrationState: String? = null,
    @SerialName("assigned_to_this_device")
    val assignedToThisDevice: Boolean,
)

@Serializable
data class ReconcilePendingResponseDto(
    val complete: Boolean,
    @SerialName("server_now")
    val serverNow: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("is_primary_alarm_device")
    val isPrimaryAlarmDevice: Boolean,
    @SerialName("active_alarms")
    val activeAlarms: List<ReconcileActiveAlarmDto>,
    @SerialName("known_alarm_resolutions")
    val knownAlarmResolutions: List<KnownAlarmResolutionDto>,
)

@Serializable
data class ConfirmScheduledResponseDto(
    val outcome: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("must_cancel_local")
    val mustCancelLocal: Boolean,
    @SerialName("already_confirmed")
    val alreadyConfirmed: Boolean = false,
    @SerialName("scheduled_at")
    val scheduledAt: String? = null,
    val reason: String? = null,
    @SerialName("expiry_outcome")
    val expiryOutcome: String? = null,
)

@Serializable
data class ReportSchedulingFailedResponseDto(
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("failure_reason")
    val failureReason: String? = null,
    val replayed: Boolean = false,
)

@Serializable
data class ConfirmCancelledResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("expiry_outcome")
    val expiryOutcome: String? = null,
    @SerialName("cancelled_at")
    val cancelledAt: String? = null,
    val replayed: Boolean = false,
)

@Serializable
data class ReportLifecycleResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("triggered_at")
    val triggeredAt: String? = null,
    @SerialName("confirmed_at")
    val confirmedAt: String? = null,
    @SerialName("unconfirmed_reason")
    val unconfirmedReason: String? = null,
    val replayed: Boolean = false,
)

@Serializable
data class ReportMissedResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("expiry_outcome")
    val expiryOutcome: String,
    @SerialName("state_version")
    val stateVersion: Long,
    val replayed: Boolean = false,
)

@Serializable
data class ConfirmMigrationReleaseResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("migration_state")
    val migrationState: String? = null,
    @SerialName("request_expires_at")
    val requestExpiresAt: String? = null,
    val replayed: Boolean = false,
)

/**
 * Distinct response contract for `alarm-device-sync` `action = "force_revoke_device_and_migrate"`.
 * Intentionally NOT unified with `SleepShieldRevokeDeviceResponseDto` from `sleep-shield`.
 */
@Serializable
data class ForceRevokeDeviceMigrateResponseDto(
    @SerialName("revoked_device_id")
    val revokedDeviceId: String,
    @SerialName("migrated_to_device_id")
    val migratedToDeviceId: String? = null,
    @SerialName("migrated_alarms_count")
    val migratedAlarmsCount: Int,
    @SerialName("residual_offline_ring_warning")
    val residualOfflineRingWarning: Boolean,
)

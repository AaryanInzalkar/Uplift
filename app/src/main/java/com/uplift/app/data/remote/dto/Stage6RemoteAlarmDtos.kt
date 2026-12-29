package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RemoteAlarmListRoleWire {
    @SerialName("all")
    ALL,

    @SerialName("sent")
    SENT,

    @SerialName("received")
    RECEIVED,
}

@Serializable
enum class RemoteAlarmStatusWire {
    @SerialName("pending_device")
    PENDING_DEVICE,

    @SerialName("scheduled")
    SCHEDULED,

    @SerialName("scheduling_failed")
    SCHEDULING_FAILED,

    @SerialName("cancel_requested")
    CANCEL_REQUESTED,

    @SerialName("cancelled")
    CANCELLED,

    @SerialName("triggered")
    TRIGGERED,

    @SerialName("completed")
    COMPLETED,

    @SerialName("unconfirmed")
    UNCONFIRMED,

    @SerialName("expired")
    EXPIRED,

    @SerialName("rejected")
    REJECTED,
}

// --- remote-alarms requests ---

/**
 * One-shot remote alarm creation payload (`repeat_rule` intentionally omitted for Stage 6).
 */
@Serializable
data class CreateRemoteAlarmRequestDto(
    val action: String = "create",
    @SerialName("recipient_user_id")
    val recipientUserId: String,
    @SerialName("scheduled_at")
    val scheduledAt: String,
    @SerialName("timezone_id")
    val timezoneId: String,
    val label: String? = null,
    @SerialName("circle_id")
    val circleId: String? = null,
    @SerialName("idempotency_key")
    val idempotencyKey: String? = null,
)

@Serializable
data class AlarmIdActionRequestDto(
    val action: String,
    @SerialName("alarm_id")
    val alarmId: String,
)

@Serializable
data class RetryFailedRemoteAlarmRequestDto(
    val action: String = "retry_failed",
    @SerialName("alarm_id")
    val alarmId: String,
    @SerialName("device_id")
    val deviceId: String,
)

@Serializable
data class ListRemoteAlarmsRequestDto(
    val action: String = "list",
    val role: RemoteAlarmListRoleWire = RemoteAlarmListRoleWire.ALL,
    val status: RemoteAlarmStatusWire? = null,
    val limit: Int? = null,
)

@Serializable
enum class ListSenderAlarmsPageModeWire(val wireValue: String) {
    @SerialName("base")
    BASE("base"),

    @SerialName("window")
    WINDOW("window"),
}

@Serializable
data class ListSenderAlarmsPageRequestDto(
    val action: String = "list_sender_page",
    val mode: ListSenderAlarmsPageModeWire,
    val limit: Int? = null,
    @SerialName("cursor_created_at")
    val cursorCreatedAt: String? = null,
    @SerialName("cursor_id")
    val cursorId: String? = null,
    @SerialName("window_low_xid")
    val windowLowXid: String? = null,
    @SerialName("window_upper_xid")
    val windowUpperXid: String? = null,
    @SerialName("cursor_xid")
    val cursorXid: String? = null,
)

// --- remote-alarms responses ---

@Serializable
data class CreateRemoteAlarmResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("scheduled_at")
    val scheduledAt: String,
    @SerialName("request_expires_at")
    val requestExpiresAt: String,
    @SerialName("created_at")
    val createdAt: String,
    val replayed: Boolean = false,
)

@Serializable
data class CancelRemoteAlarmResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("cancellation_requested_at")
    val cancellationRequestedAt: String? = null,
    val replayed: Boolean = false,
)

@Serializable
data class RetryFailedRemoteAlarmResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("request_expires_at")
    val requestExpiresAt: String,
    @SerialName("scheduled_at")
    val scheduledAt: String,
)

@Serializable
data class ProjectedRemoteAlarmDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val role: String,
    @SerialName("requested_by_user_id")
    val requestedByUserId: String,
    @SerialName("recipient_user_id")
    val recipientUserId: String,
    @SerialName("circle_id")
    val circleId: String? = null,
    @SerialName("scheduled_at")
    val scheduledAt: String,
    @SerialName("timezone_id")
    val timezoneId: String,
    val label: String? = null,
    @SerialName("confirmation_method")
    val confirmationMethod: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("request_expires_at")
    val requestExpiresAt: String? = null,
    @SerialName("device_scheduled_at")
    val deviceScheduledAt: String? = null,
    @SerialName("cancellation_requested_at")
    val cancellationRequestedAt: String? = null,
    @SerialName("cancelled_at")
    val cancelledAt: String? = null,
    @SerialName("triggered_at")
    val triggeredAt: String? = null,
    @SerialName("confirmed_at")
    val confirmedAt: String? = null,
    @SerialName("follow_up_enabled")
    val followUpEnabled: Boolean,
    @SerialName("follow_up_delay_minutes")
    val followUpDelayMinutes: Int? = null,
    @SerialName("failure_reason")
    val failureReason: String? = null,
    @SerialName("cancel_reason")
    val cancelReason: String? = null,
    @SerialName("unconfirmed_reason")
    val unconfirmedReason: String? = null,
    @SerialName("expiry_outcome")
    val expiryOutcome: String? = null,
    @SerialName("migration_state")
    val migrationState: String? = null,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class ListRemoteAlarmsResponseDto(
    val alarms: List<ProjectedRemoteAlarmDto> = emptyList(),
)

/**
 * Exact 23 sender-safe fields returned by Migration 007 `list_sender_remote_alarms_page_tx`.
 * Distinct from [ProjectedRemoteAlarmDto]: emits `role = "sent"`, `stopped_at`, and
 * `last_change_xid`, and omits recipient-private/redacted reason fields.
 */
@Serializable
data class SenderRemoteAlarmPageItemDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val role: String,
    @SerialName("requested_by_user_id")
    val requestedByUserId: String,
    @SerialName("recipient_user_id")
    val recipientUserId: String,
    @SerialName("circle_id")
    val circleId: String? = null,
    @SerialName("scheduled_at")
    val scheduledAt: String,
    @SerialName("timezone_id")
    val timezoneId: String,
    val label: String? = null,
    @SerialName("confirmation_method")
    val confirmationMethod: String,
    val status: String,
    @SerialName("state_version")
    val stateVersion: Long,
    @SerialName("request_expires_at")
    val requestExpiresAt: String? = null,
    @SerialName("device_scheduled_at")
    val deviceScheduledAt: String? = null,
    @SerialName("follow_up_enabled")
    val followUpEnabled: Boolean,
    @SerialName("follow_up_delay_minutes")
    val followUpDelayMinutes: Int? = null,
    @SerialName("triggered_at")
    val triggeredAt: String? = null,
    @SerialName("stopped_at")
    val stoppedAt: String? = null,
    @SerialName("confirmed_at")
    val confirmedAt: String? = null,
    @SerialName("cancellation_requested_at")
    val cancellationRequestedAt: String? = null,
    @SerialName("cancelled_at")
    val cancelledAt: String? = null,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("updated_at")
    val updatedAt: String,
    @SerialName("last_change_xid")
    val lastChangeXid: String,
)

@Serializable
data class SenderAlarmPageCursorDto(
    @SerialName("created_at")
    val createdAt: String? = null,
    val xid: String? = null,
    val id: String,
)

@Serializable
data class ListSenderAlarmsPageResponseDto(
    val mode: String,
    val alarms: List<SenderRemoteAlarmPageItemDto> = emptyList(),
    @SerialName("has_more")
    val hasMore: Boolean,
    @SerialName("next_cursor")
    val nextCursor: SenderAlarmPageCursorDto? = null,
    @SerialName("base_xmin")
    val baseXmin: String? = null,
    @SerialName("p1_end_xmax")
    val p1EndXmax: String? = null,
    @SerialName("window_low_xid")
    val windowLowXid: String? = null,
    @SerialName("window_upper_xid")
    val windowUpperXid: String? = null,
    @SerialName("current_snapshot_xmin")
    val currentSnapshotXmin: String? = null,
)

@Serializable
data class GetRemoteAlarmResponseDto(
    val alarm: ProjectedRemoteAlarmDto,
)

@Serializable
data class AlarmTimelineEventDto(
    val id: String,
    @SerialName("event_type")
    val eventType: String,
    @SerialName("occurrence_key")
    val occurrenceKey: String,
    @SerialName("actor_role")
    val actorRole: String,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("display_reason")
    val displayReason: String? = null,
)

@Serializable
data class AlarmTimelineResponseDto(
    @SerialName("alarm_id")
    val alarmId: String,
    val events: List<AlarmTimelineEventDto> = emptyList(),
)

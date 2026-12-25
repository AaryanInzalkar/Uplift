package com.uplift.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RemoteConfirmationMethodWire {
    @SerialName("maths")
    MATHS,

    @SerialName("one_tap")
    ONE_TAP,
}

// --- sleep-shield & alarm-permissions requests ---

@Serializable
data class SleepShieldActionRequestDto(
    val action: String,
)

@Serializable
data class UpdateSleepShieldSettingsRequestDto(
    val action: String = "update_settings",
    @SerialName("remote_alarms_enabled")
    val remoteAlarmsEnabled: Boolean,
    @SerialName("daily_limit")
    val dailyLimit: Int,
    @SerialName("minimum_interval_minutes")
    val minimumIntervalMinutes: Int,
    @SerialName("max_days_ahead")
    val maxDaysAhead: Int,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("follow_up_enabled")
    val followUpEnabled: Boolean,
    @SerialName("follow_up_delay_minutes")
    val followUpDelayMinutes: Int? = null,
    @SerialName("confirmation_method")
    val confirmationMethod: RemoteConfirmationMethodWire,
)

@Serializable
data class UpsertQuietWindowRequestDto(
    val action: String = "upsert_quiet_window",
    @SerialName("window_id")
    val windowId: String? = null,
    val label: String? = null,
    @SerialName("start_time")
    val startTime: String,
    @SerialName("end_time")
    val endTime: String,
    @SerialName("days_of_week")
    val daysOfWeek: List<Int>,
    val enabled: Boolean = true,
)

@Serializable
data class DeleteQuietWindowRequestDto(
    val action: String = "delete_quiet_window",
    @SerialName("window_id")
    val windowId: String,
)

/**
 * Shared request payload for `set_primary_device`, `revoke_device`, and
 * `force_revoke_device_and_migrate`.
 */
@Serializable
data class DeviceIdActionRequestDto(
    val action: String,
    @SerialName("device_id")
    val deviceId: String,
)

@Serializable
data class AlarmPermissionsActionRequestDto(
    val action: String = "list_trusted_contacts",
)

@Serializable
data class GrantOrUpdateAlarmPermissionRequestDto(
    val action: String = "grant_or_update",
    @SerialName("sender_user_id")
    val senderUserId: String,
    val enabled: Boolean,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("daily_limit_override")
    val dailyLimitOverride: Int? = null,
    @SerialName("minimum_interval_override")
    val minimumIntervalOverride: Int? = null,
    @SerialName("max_days_ahead_override")
    val maxDaysAheadOverride: Int? = null,
)

@Serializable
data class RevokeAlarmPermissionRequestDto(
    val action: String = "revoke",
    @SerialName("sender_user_id")
    val senderUserId: String,
)

@Serializable
data class CheckEligibilityRequestDto(
    val action: String = "check_eligibility",
    @SerialName("recipient_user_id")
    val recipientUserId: String,
)

// --- sleep-shield responses ---

@Serializable
data class SleepShieldSettingsDto(
    @SerialName("remote_alarms_enabled")
    val remoteAlarmsEnabled: Boolean,
    @SerialName("daily_limit")
    val dailyLimit: Int,
    @SerialName("minimum_interval_minutes")
    val minimumIntervalMinutes: Int,
    @SerialName("max_days_ahead")
    val maxDaysAhead: Int,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("follow_up_enabled")
    val followUpEnabled: Boolean,
    @SerialName("follow_up_delay_minutes")
    val followUpDelayMinutes: Int? = null,
    @SerialName("confirmation_method")
    val confirmationMethod: String,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class QuietWindowDto(
    val id: String,
    val label: String? = null,
    @SerialName("start_time")
    val startTime: String,
    @SerialName("end_time")
    val endTime: String,
    @SerialName("days_of_week")
    val daysOfWeek: List<Int>,
    val enabled: Boolean,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class RegisteredDeviceDto(
    val id: String,
    val platform: String,
    @SerialName("device_name")
    val deviceName: String? = null,
    @SerialName("app_version")
    val appVersion: String? = null,
    @SerialName("os_version")
    val osVersion: String? = null,
    @SerialName("is_primary_alarm_device")
    val isPrimaryAlarmDevice: Boolean,
    @SerialName("notifications_enabled")
    val notificationsEnabled: Boolean,
    @SerialName("exact_alarm_available")
    val exactAlarmAvailable: Boolean,
    @SerialName("last_seen_at")
    val lastSeenAt: String? = null,
    @SerialName("revoked_at")
    val revokedAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class SleepShieldGetResponseDto(
    val settings: SleepShieldSettingsDto? = null,
    @SerialName("quiet_windows")
    val quietWindows: List<QuietWindowDto> = emptyList(),
    val devices: List<RegisteredDeviceDto> = emptyList(),
)

@Serializable
data class SleepShieldDevicesResponseDto(
    val devices: List<RegisteredDeviceDto> = emptyList(),
)

@Serializable
data class UpdateSleepShieldSettingsResponseDto(
    val settings: SleepShieldSettingsDto,
)

@Serializable
data class UpsertQuietWindowResponseDto(
    @SerialName("quiet_window")
    val quietWindow: QuietWindowDto,
)

@Serializable
data class DeleteQuietWindowResponseDto(
    val deleted: Boolean,
    @SerialName("window_id")
    val windowId: String,
)

@Serializable
data class SetPrimaryDeviceResponseDto(
    @SerialName("primary_device_id")
    val primaryDeviceId: String,
    @SerialName("migrating_alarms_count")
    val migratingAlarmsCount: Int,
)

/**
 * Distinct response contract for `sleep-shield` `action = "revoke_device"`.
 * Intentionally NOT unified with `ForceRevokeDeviceMigrateResponseDto` from
 * `alarm-device-sync`.
 */
@Serializable
data class SleepShieldRevokeDeviceResponseDto(
    @SerialName("revoked_device_id")
    val revokedDeviceId: String,
    @SerialName("migrated_to_device_id")
    val migratedToDeviceId: String? = null,
    @SerialName("force_migrated_count")
    val forceMigratedCount: Int,
    @SerialName("residual_offline_ring_risk")
    val residualOfflineRingRisk: Boolean,
)

// --- alarm-permissions responses ---

@Serializable
data class TrustedContactSenderDto(
    @SerialName("user_id")
    val userId: String,
    val username: String,
    @SerialName("display_name")
    val displayName: String,
    @SerialName("avatar_path")
    val avatarPath: String? = null,
)

@Serializable
data class AlarmPermissionDto(
    val id: String,
    @SerialName("sender_user_id")
    val senderUserId: String,
    val enabled: Boolean,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("daily_limit_override")
    val dailyLimitOverride: Int? = null,
    @SerialName("minimum_interval_override")
    val minimumIntervalOverride: Int? = null,
    @SerialName("max_days_ahead_override")
    val maxDaysAheadOverride: Int? = null,
    @SerialName("revoked_at")
    val revokedAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String,
)

@Serializable
data class TrustedContactPermissionDto(
    val id: String,
    @SerialName("sender_user_id")
    val senderUserId: String,
    val enabled: Boolean,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("daily_limit_override")
    val dailyLimitOverride: Int? = null,
    @SerialName("minimum_interval_override")
    val minimumIntervalOverride: Int? = null,
    @SerialName("max_days_ahead_override")
    val maxDaysAheadOverride: Int? = null,
    @SerialName("revoked_at")
    val revokedAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String,
    val sender: TrustedContactSenderDto? = null,
)

@Serializable
data class ListTrustedContactsResponseDto(
    val contacts: List<TrustedContactPermissionDto> = emptyList(),
)

@Serializable
data class GrantOrUpdateAlarmPermissionResponseDto(
    val permission: AlarmPermissionDto,
    @SerialName("affected_alarms_count")
    val affectedAlarmsCount: Int,
)

@Serializable
data class RevokeAlarmPermissionResponseDto(
    val revoked: Boolean,
    @SerialName("affected_alarms_count")
    val affectedAlarmsCount: Int,
)

@Serializable
data class CheckEligibilityResponseDto(
    @SerialName("can_request")
    val canRequest: Boolean,
    @SerialName("allow_recurring")
    val allowRecurring: Boolean = false,
    @SerialName("max_days_ahead")
    val maxDaysAhead: Int? = null,
)

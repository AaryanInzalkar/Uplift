package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Per-account durable refresh generation ledger for sender-side remote-alarm refreshes.
 *
 * All comparisons and completion acknowledgements MUST pair `(generation_epoch, generation)`
 * so an overflow rollover never allows an older-epoch pass to clobber a newer epoch.
 */
@Entity(tableName = "sender_refresh_state")
data class SenderRefreshStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "generation_epoch", defaultValue = "0")
    val generationEpoch: Long = 0L,
    @ColumnInfo(name = "requested_generation", defaultValue = "0")
    val requestedGeneration: Long = 0L,
    @ColumnInfo(name = "completed_generation", defaultValue = "0")
    val completedGeneration: Long = 0L,
    @ColumnInfo(name = "last_base_xmin")
    val lastBaseXmin: String? = null,
    @ColumnInfo(name = "last_p1_end_xmax")
    val lastP1EndXmax: String? = null,
    @ColumnInfo(name = "last_window_upper_xid")
    val lastWindowUpperXid: String? = null,
    @ColumnInfo(name = "last_completed_at_epoch_ms")
    val lastCompletedAtEpochMs: Long? = null,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

/**
 * Dedicated Room cache for sender-owned remote alarms returned by Migration 007's
 * `list_sender_remote_alarms_page_tx` (via `SenderAlarmFullRefreshFetcher`).
 *
 * Strictly separated from `local_alarms` (recipient/personal device alarms that drive
 * `AlarmManager`) and strictly excludes recipient-private/device-private fields.
 */
@Entity(
    tableName = "cached_sent_remote_alarms",
    primaryKeys = ["owner_user_id", "alarm_id"],
    indices = [
        Index(value = ["owner_user_id", "created_at_epoch_ms", "alarm_id"]),
        Index(value = ["owner_user_id", "status", "scheduled_at_epoch_ms"]),
    ],
)
data class CachedSentRemoteAlarmEntity(
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "alarm_id")
    val alarmId: String,
    @ColumnInfo(name = "recipient_user_id")
    val recipientUserId: String,
    @ColumnInfo(name = "circle_id")
    val circleId: String?,
    @ColumnInfo(name = "scheduled_at_iso")
    val scheduledAtIso: String,
    @ColumnInfo(name = "scheduled_at_epoch_ms")
    val scheduledAtEpochMs: Long,
    @ColumnInfo(name = "timezone_id")
    val timezoneId: String,
    @ColumnInfo(name = "label")
    val label: String?,
    @ColumnInfo(name = "confirmation_method")
    val confirmationMethod: String,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "state_version")
    val stateVersion: Long,
    @ColumnInfo(name = "request_expires_at_iso")
    val requestExpiresAtIso: String?,
    @ColumnInfo(name = "device_scheduled_at_iso")
    val deviceScheduledAtIso: String?,
    @ColumnInfo(name = "follow_up_enabled")
    val followUpEnabled: Boolean,
    @ColumnInfo(name = "follow_up_delay_minutes")
    val followUpDelayMinutes: Int?,
    @ColumnInfo(name = "triggered_at_iso")
    val triggeredAtIso: String?,
    @ColumnInfo(name = "stopped_at_iso")
    val stoppedAtIso: String?,
    @ColumnInfo(name = "confirmed_at_iso")
    val confirmedAtIso: String?,
    @ColumnInfo(name = "cancellation_requested_at_iso")
    val cancellationRequestedAtIso: String?,
    @ColumnInfo(name = "cancelled_at_iso")
    val cancelledAtIso: String?,
    @ColumnInfo(name = "created_at_iso")
    val createdAtIso: String,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_iso")
    val updatedAtIso: String,
    @ColumnInfo(name = "last_change_xid")
    val lastChangeXid: String,
    @ColumnInfo(name = "synced_at_epoch_ms")
    val syncedAtEpochMs: Long,
)

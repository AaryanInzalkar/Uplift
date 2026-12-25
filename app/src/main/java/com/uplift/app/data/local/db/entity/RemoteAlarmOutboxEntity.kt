package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class RemoteOutboxActionType {
    CONFIRM_SCHEDULED,
    REPORT_SCHEDULING_FAILED,
    CONFIRM_CANCELLED,
    CONFIRM_MIGRATION_RELEASE,
    REPORT_TRIGGERED,
    CONFIRM_WAKEUP,
    REPORT_UNCONFIRMED,
    REPORT_MISSED,
}

enum class RemoteOutboxStatus {
    PENDING,
    IN_FLIGHT,
    TERMINAL_FAILED,
}

/**
 * Durable outbox entry for remote-alarm server acknowledgements and lifecycle reports.
 *
 * `payload_json` is frozen at enqueue time so WorkManager retries never alter timestamps
 * or request bodies. `(owner_user_id, dedup_key)` is strictly UNIQUE.
 */
@Entity(
    tableName = "remote_alarm_outbox",
    indices = [
        Index(value = ["owner_user_id", "dedup_key"], unique = true),
        Index(value = ["owner_user_id", "status", "next_attempt_at_epoch_ms"]),
        Index(value = ["alarm_id", "status"]),
    ],
)
data class RemoteAlarmOutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "alarm_id")
    val alarmId: String,
    @ColumnInfo(name = "dedup_key")
    val dedupKey: String,
    @ColumnInfo(name = "action_type")
    val actionType: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "status", defaultValue = "'PENDING'")
    val status: String = RemoteOutboxStatus.PENDING.name,
    @ColumnInfo(name = "attempt_count", defaultValue = "0")
    val attemptCount: Int = 0,
    @ColumnInfo(name = "next_attempt_at_epoch_ms")
    val nextAttemptAtEpochMs: Long,
    @ColumnInfo(name = "last_error_code")
    val lastErrorCode: String? = null,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

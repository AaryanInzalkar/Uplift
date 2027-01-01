package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Deduplication table recording already-processed FCM alarm data-message hints.
 *
 * Keyed on `dedup_key` (emitted alongside `delivery_id` by `_shared/fcm.ts`), retaining
 * `delivery_id` and bounding table growth via `expires_at_epoch_ms` and its dedicated index.
 */
@Entity(
    tableName = "fcm_delivery_dedup",
    indices = [
        Index(value = ["expires_at_epoch_ms"]),
        Index(value = ["owner_user_id", "received_at_epoch_ms"]),
        Index(value = ["alarm_id"]),
    ],
)
data class FcmDeliveryDedupEntity(
    @PrimaryKey
    @ColumnInfo(name = "dedup_key")
    val dedupKey: String,
    @ColumnInfo(name = "delivery_id")
    val deliveryId: String,
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "alarm_id")
    val alarmId: String,
    @ColumnInfo(name = "message_type")
    val messageType: String,
    @ColumnInfo(name = "state_version")
    val stateVersion: Long,
    @ColumnInfo(name = "received_at_epoch_ms")
    val receivedAtEpochMs: Long,
    @ColumnInfo(name = "expires_at_epoch_ms")
    val expiresAtEpochMs: Long,
)

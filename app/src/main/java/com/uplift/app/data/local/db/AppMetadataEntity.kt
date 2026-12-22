package com.uplift.app.data.local.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Minimal bootstrap metadata table so the Room database compiles cleanly in Stage 1.
 * Feature tables (local alarms, sync outbox, celebration media) are added in Stages 5–7.
 */
@Entity(tableName = "app_metadata")
data class AppMetadataEntity(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,
    @ColumnInfo(name = "value")
    val value: String,
)

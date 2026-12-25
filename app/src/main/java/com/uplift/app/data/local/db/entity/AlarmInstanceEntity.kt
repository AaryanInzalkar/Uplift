package com.uplift.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.uplift.app.domain.model.AlarmDeliveryMode
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.InstanceServerSyncState

@Entity(
    tableName = "alarm_instances",
    foreignKeys = [
        ForeignKey(
            entity = LocalAlarmEntity::class,
            parentColumns = ["id"],
            childColumns = ["alarm_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["alarm_id", "created_at_epoch_ms"]),
        Index(value = ["owner_user_id", "state"]),
    ],
)
data class AlarmInstanceEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "alarm_id")
    val alarmId: String,
    @ColumnInfo(name = "owner_user_id")
    val ownerUserId: String,
    @ColumnInfo(name = "instance_kind")
    val instanceKind: String,
    @ColumnInfo(name = "scheduled_for_epoch_ms")
    val scheduledForEpochMs: Long,
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "delivery_mode")
    val deliveryMode: String?,
    @ColumnInfo(name = "resolution_reason")
    val resolutionReason: String?,
    @ColumnInfo(name = "snooze_count")
    val snoozeCount: Int,
    @ColumnInfo(name = "snooze_until_epoch_ms")
    val snoozeUntilEpochMs: Long?,
    @ColumnInfo(name = "follow_up_at_epoch_ms")
    val followUpAtEpochMs: Long?,
    @ColumnInfo(name = "triggered_at_epoch_ms")
    val triggeredAtEpochMs: Long?,
    @ColumnInfo(name = "auto_silence_at_epoch_ms")
    val autoSilenceAtEpochMs: Long?,
    @ColumnInfo(name = "stopped_at_epoch_ms")
    val stoppedAtEpochMs: Long?,
    @ColumnInfo(name = "confirmed_at_epoch_ms")
    val confirmedAtEpochMs: Long?,
    @ColumnInfo(name = "confirmation_deadline_epoch_ms")
    val confirmationDeadlineEpochMs: Long?,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "trigger_evidence", defaultValue = "'NONE'")
    val triggerEvidence: String = AlarmTriggerEvidence.NONE.name,
    @ColumnInfo(name = "server_sync_state", defaultValue = "'LOCAL_ONLY'")
    val serverSyncState: String = InstanceServerSyncState.LOCAL_ONLY.name,
) {
    fun toDomain(): AlarmOccurrenceInstance = AlarmOccurrenceInstance(
        id = id,
        alarmId = alarmId,
        ownerUserId = ownerUserId,
        instanceKind = runCatching { AlarmInstanceKind.valueOf(instanceKind) }
            .getOrDefault(AlarmInstanceKind.PRIMARY),
        scheduledForEpochMs = scheduledForEpochMs,
        state = runCatching { AlarmInstanceState.valueOf(state) }
            .getOrDefault(AlarmInstanceState.UNCONFIRMED),
        deliveryMode = deliveryMode?.let { runCatching { AlarmDeliveryMode.valueOf(it) }.getOrNull() },
        resolutionReason = resolutionReason?.let {
            runCatching { AlarmResolutionReason.valueOf(it) }.getOrNull()
        },
        snoozeCount = snoozeCount,
        snoozeUntilEpochMs = snoozeUntilEpochMs,
        followUpAtEpochMs = followUpAtEpochMs,
        triggeredAtEpochMs = triggeredAtEpochMs,
        autoSilenceAtEpochMs = autoSilenceAtEpochMs,
        stoppedAtEpochMs = stoppedAtEpochMs,
        confirmedAtEpochMs = confirmedAtEpochMs,
        confirmationDeadlineEpochMs = confirmationDeadlineEpochMs,
        createdAtEpochMs = createdAtEpochMs,
        triggerEvidence = runCatching { AlarmTriggerEvidence.valueOf(triggerEvidence) }
            .getOrDefault(AlarmTriggerEvidence.NONE),
        serverSyncState = runCatching { InstanceServerSyncState.valueOf(serverSyncState) }
            .getOrDefault(InstanceServerSyncState.LOCAL_ONLY),
    )

    companion object {
        fun fromDomain(instance: AlarmOccurrenceInstance): AlarmInstanceEntity = AlarmInstanceEntity(
            id = instance.id,
            alarmId = instance.alarmId,
            ownerUserId = instance.ownerUserId,
            instanceKind = instance.instanceKind.name,
            scheduledForEpochMs = instance.scheduledForEpochMs,
            state = instance.state.name,
            deliveryMode = instance.deliveryMode?.name,
            resolutionReason = instance.resolutionReason?.name,
            snoozeCount = instance.snoozeCount,
            snoozeUntilEpochMs = instance.snoozeUntilEpochMs,
            followUpAtEpochMs = instance.followUpAtEpochMs,
            triggeredAtEpochMs = instance.triggeredAtEpochMs,
            autoSilenceAtEpochMs = instance.autoSilenceAtEpochMs,
            stoppedAtEpochMs = instance.stoppedAtEpochMs,
            confirmedAtEpochMs = instance.confirmedAtEpochMs,
            confirmationDeadlineEpochMs = instance.confirmationDeadlineEpochMs,
            createdAtEpochMs = instance.createdAtEpochMs,
            triggerEvidence = instance.triggerEvidence.name,
            serverSyncState = instance.serverSyncState.name,
        )
    }
}

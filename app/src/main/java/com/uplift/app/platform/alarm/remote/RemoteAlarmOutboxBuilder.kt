package com.uplift.app.platform.alarm.remote

import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.dto.ConfirmCancelledRequestDto
import com.uplift.app.data.remote.dto.ConfirmMigrationReleaseRequestDto
import com.uplift.app.data.remote.dto.ConfirmScheduledRequestDto
import com.uplift.app.data.remote.dto.RemoteLifecycleEventTypeWire
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.ReportMissedRequestDto
import com.uplift.app.data.remote.dto.ReportSchedulingFailedRequestDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Constructs durable [RemoteAlarmOutboxEntity] rows with deterministic deduplication keys
 * and frozen JSON request payloads serialized ONCE at enqueue time.
 *
 * Retries MUST send [RemoteAlarmOutboxEntity.payloadJson] verbatim without regenerating timestamps.
 */
@Singleton
class RemoteAlarmOutboxBuilder @Inject constructor(
    @Named("edgeApiJson") private val json: Json,
) {

    fun confirmScheduled(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        stateVersion: Long,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ConfirmScheduledRequestDto(
                action = "confirm_scheduled",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                precision = "exact",
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "confirm_scheduled:$normAlarmId:$normDeviceId:v$stateVersion",
            actionType = RemoteOutboxActionType.CONFIRM_SCHEDULED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun reportSchedulingFailed(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        stateVersion: Long,
        reason: SchedulingFailureReasonWire,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ReportSchedulingFailedRequestDto(
                action = "report_scheduling_failed",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                failureReason = reason,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "report_scheduling_failed:$normAlarmId:$normDeviceId:${reason.name.lowercase()}:v$stateVersion",
            actionType = RemoteOutboxActionType.REPORT_SCHEDULING_FAILED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun confirmCancelled(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        stateVersion: Long,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ConfirmCancelledRequestDto(
                action = "confirm_cancelled",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "confirm_cancelled:$normAlarmId:$normDeviceId:v$stateVersion",
            actionType = RemoteOutboxActionType.CONFIRM_CANCELLED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun confirmMigrationRelease(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        stateVersion: Long,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ConfirmMigrationReleaseRequestDto(
                action = "confirm_migration_release",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "confirm_migration_release:$normAlarmId:$normDeviceId:v$stateVersion",
            actionType = RemoteOutboxActionType.CONFIRM_MIGRATION_RELEASE,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun reportTriggered(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        triggeredAtEpochMs: Long,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ReportLifecycleRequestDto(
                action = "report_lifecycle",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                eventType = RemoteLifecycleEventTypeWire.TRIGGERED,
                triggeredAt = Instant.ofEpochMilli(triggeredAtEpochMs).toString(),
                wasAutoSilenced = false,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "report_triggered:$normAlarmId:$normDeviceId",
            actionType = RemoteOutboxActionType.REPORT_TRIGGERED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun confirmWakeup(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        primaryTriggeredAtEpochMs: Long,
        confirmedAtEpochMs: Long,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ReportLifecycleRequestDto(
                action = "report_lifecycle",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                triggeredAt = Instant.ofEpochMilli(primaryTriggeredAtEpochMs).toString(),
                confirmedAt = Instant.ofEpochMilli(confirmedAtEpochMs).toString(),
                wasAutoSilenced = false,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "confirm_wakeup:$normAlarmId:$normDeviceId",
            actionType = RemoteOutboxActionType.CONFIRM_WAKEUP,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun reportUnconfirmed(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        primaryTriggeredAtEpochMs: Long?,
        reason: UnconfirmedReasonWire,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ReportLifecycleRequestDto(
                action = "report_lifecycle",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                eventType = RemoteLifecycleEventTypeWire.UNCONFIRMED,
                triggeredAt = primaryTriggeredAtEpochMs?.let { Instant.ofEpochMilli(it).toString() },
                unconfirmedReason = reason,
                wasAutoSilenced = reason == UnconfirmedReasonWire.AUTO_SILENCED,
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "report_unconfirmed:$normAlarmId:$normDeviceId:${reason.name.lowercase()}",
            actionType = RemoteOutboxActionType.REPORT_UNCONFIRMED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    fun reportMissed(
        ownerUserId: String,
        alarmId: String,
        deviceId: String,
        reportedAtIso: String,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity {
        val normAlarmId = alarmId.trim().lowercase()
        val normDeviceId = deviceId.trim().lowercase()
        val payload = json.encodeToString(
            ReportMissedRequestDto(
                action = "report_missed",
                alarmId = normAlarmId,
                deviceId = normDeviceId,
                reportedAt = reportedAtIso.trim(),
            ),
        )
        return buildEntity(
            ownerUserId = ownerUserId,
            alarmId = normAlarmId,
            dedupKey = "report_missed:$normAlarmId:$normDeviceId",
            actionType = RemoteOutboxActionType.REPORT_MISSED,
            payloadJson = payload,
            nowEpochMs = nowEpochMs,
        )
    }

    private fun buildEntity(
        ownerUserId: String,
        alarmId: String,
        dedupKey: String,
        actionType: RemoteOutboxActionType,
        payloadJson: String,
        nowEpochMs: Long,
    ): RemoteAlarmOutboxEntity = RemoteAlarmOutboxEntity(
        id = UUID.randomUUID().toString(),
        ownerUserId = ownerUserId.trim(),
        alarmId = alarmId,
        dedupKey = dedupKey,
        actionType = actionType.name,
        payloadJson = payloadJson,
        status = RemoteOutboxStatus.PENDING.name,
        attemptCount = 0,
        nextAttemptAtEpochMs = nowEpochMs,
        lastErrorCode = null,
        createdAtEpochMs = nowEpochMs,
        updatedAtEpochMs = nowEpochMs,
    )
}

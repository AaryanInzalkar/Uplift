package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.ConfirmCancelledRequestDto
import com.uplift.app.data.remote.dto.ConfirmCancelledResponseDto
import com.uplift.app.data.remote.dto.ConfirmMigrationReleaseRequestDto
import com.uplift.app.data.remote.dto.ConfirmMigrationReleaseResponseDto
import com.uplift.app.data.remote.dto.ConfirmScheduledRequestDto
import com.uplift.app.data.remote.dto.ConfirmScheduledResponseDto
import com.uplift.app.data.remote.dto.DeviceIdActionRequestDto
import com.uplift.app.data.remote.dto.ForceRevokeDeviceMigrateResponseDto
import com.uplift.app.data.remote.dto.ReconcilePendingRequestDto
import com.uplift.app.data.remote.dto.ReconcilePendingResponseDto
import com.uplift.app.data.remote.dto.RemoteLifecycleEventTypeWire
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.ReportLifecycleResponseDto
import com.uplift.app.data.remote.dto.ReportMissedRequestDto
import com.uplift.app.data.remote.dto.ReportMissedResponseDto
import com.uplift.app.data.remote.dto.ReportSchedulingFailedRequestDto
import com.uplift.app.data.remote.dto.ReportSchedulingFailedResponseDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.SetPrimaryDeviceResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface AlarmDeviceSyncApi {
    suspend fun reconcilePending(
        deviceId: String,
        knownLocalAlarmIds: List<String> = emptyList(),
    ): AppResult<ReconcilePendingResponseDto>

    suspend fun confirmScheduled(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmScheduledResponseDto>

    suspend fun reportSchedulingFailed(
        alarmId: String,
        deviceId: String,
        failureReason: SchedulingFailureReasonWire,
    ): AppResult<ReportSchedulingFailedResponseDto>

    suspend fun confirmCancelled(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmCancelledResponseDto>

    suspend fun reportLifecycle(
        request: ReportLifecycleRequestDto,
    ): AppResult<ReportLifecycleResponseDto>

    suspend fun reportMissed(
        alarmId: String,
        deviceId: String,
        reportedAtIso: String? = null,
    ): AppResult<ReportMissedResponseDto>

    suspend fun setPrimaryDevice(deviceId: String): AppResult<SetPrimaryDeviceResponseDto>

    suspend fun confirmMigrationRelease(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmMigrationReleaseResponseDto>

    suspend fun forceRevokeDeviceAndMigrate(
        deviceId: String,
    ): AppResult<ForceRevokeDeviceMigrateResponseDto>
}

@Singleton
class AlarmDeviceSyncApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : AlarmDeviceSyncApi {

    override suspend fun reconcilePending(
        deviceId: String,
        knownLocalAlarmIds: List<String>,
    ): AppResult<ReconcilePendingResponseDto> {
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (knownLocalAlarmIds.size > RemoteApiValidators.MAX_KNOWN_LOCAL_ALARM_IDS) {
            return AppResult.Failure(
                AppError.Validation("Too many alarm IDs provided in a single reconciliation request."),
            )
        }
        val normalizedIds = ArrayList<String>(knownLocalAlarmIds.size)
        for (id in knownLocalAlarmIds) {
            if (!RemoteApiValidators.isValidUuid(id)) {
                return AppResult.Failure(AppError.Validation("Each alarm ID must be a valid UUID."))
            }
            normalizedIds.add(id.trim().lowercase())
        }

        val normalizedDeviceId = deviceId.trim().lowercase()
        val requestedDistinctIds = normalizedIds.toSet()
        val encoded = json.encodeToString(
            ReconcilePendingRequestDto(
                action = "reconcile_pending",
                deviceId = normalizedDeviceId,
                knownLocalAlarmIds = normalizedIds,
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ReconcilePendingResponseDto>(json, res.data.body) { dto ->
                val activeIds = dto.activeAlarms.map { it.alarmId.trim().lowercase() }
                val resolvedIds = dto.knownAlarmResolutions.map { it.alarmId.trim().lowercase() }
                dto.complete &&
                    RemoteApiValidators.isValidUuid(dto.deviceId) &&
                    dto.deviceId.equals(normalizedDeviceId, ignoreCase = true) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.serverNow) &&
                    activeIds.size == activeIds.toSet().size &&
                    dto.activeAlarms.all { item ->
                        RemoteApiValidators.isValidUuid(item.alarmId) &&
                            RemoteApiValidators.isValidStateVersion(item.stateVersion) &&
                            item.status in ACTIVE_ALARM_STATUSES &&
                            item.migrationState in VALID_MIGRATION_STATES &&
                            item.confirmationMethod in VALID_CONFIRMATION_METHODS &&
                            RemoteApiValidators.isValidIsoTimestamp(item.scheduledAt) &&
                            (item.requestExpiresAt == null || RemoteApiValidators.isValidIsoTimestamp(item.requestExpiresAt)) &&
                            (item.circleId == null || RemoteApiValidators.isValidUuid(item.circleId)) &&
                            item.timezoneId.isNotBlank() &&
                            RemoteApiValidators.isValidUuid(item.requestedByUserId)
                    } &&
                    dto.knownAlarmResolutions.all { item ->
                        RemoteApiValidators.isValidUuid(item.alarmId) &&
                            item.resolution in VALID_RESOLUTIONS &&
                            when (item.resolution) {
                                "not_found" ->
                                    item.stateVersion == 0L &&
                                        item.status == null &&
                                        item.migrationState == null
                                "active", "reassigned_to_other_device" ->
                                    RemoteApiValidators.isValidStateVersion(item.stateVersion) &&
                                        item.status in ACTIVE_ALARM_STATUSES &&
                                        (item.migrationState == null || item.migrationState in VALID_MIGRATION_STATES)
                                "terminal" ->
                                    RemoteApiValidators.isValidStateVersion(item.stateVersion) &&
                                        item.status in TERMINAL_RESOLUTION_STATUSES &&
                                        (item.migrationState == null || item.migrationState in VALID_MIGRATION_STATES)
                                else -> false
                            }
                    } &&
                    resolvedIds.size == requestedDistinctIds.size &&
                    resolvedIds.toSet() == requestedDistinctIds
            }
        }
    }

    override suspend fun confirmScheduled(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmScheduledResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        val encoded = json.encodeToString(
            ConfirmScheduledRequestDto(
                action = "confirm_scheduled",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
                precision = "exact",
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ConfirmScheduledResponseDto>(json, res.data.body) { dto ->
                dto.outcome in VALID_CONFIRM_OUTCOMES && RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun reportSchedulingFailed(
        alarmId: String,
        deviceId: String,
        failureReason: SchedulingFailureReasonWire,
    ): AppResult<ReportSchedulingFailedResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        val encoded = json.encodeToString(
            ReportSchedulingFailedRequestDto(
                action = "report_scheduling_failed",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
                failureReason = failureReason,
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ReportSchedulingFailedResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun confirmCancelled(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmCancelledResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        val encoded = json.encodeToString(
            ConfirmCancelledRequestDto(
                action = "confirm_cancelled",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ConfirmCancelledResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) && RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun reportLifecycle(
        request: ReportLifecycleRequestDto,
    ): AppResult<ReportLifecycleResponseDto> {
        if (!RemoteApiValidators.isValidUuid(request.alarmId) || !RemoteApiValidators.isValidUuid(request.deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        if (request.triggeredAt != null && !RemoteApiValidators.isValidIsoTimestamp(request.triggeredAt)) {
            return AppResult.Failure(AppError.Validation("The provided timestamp is outside the valid range."))
        }
        if (request.confirmedAt != null && !RemoteApiValidators.isValidIsoTimestamp(request.confirmedAt)) {
            return AppResult.Failure(AppError.Validation("The provided timestamp is outside the valid range."))
        }
        when (request.eventType) {
            RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP -> {
                if (request.wasAutoSilenced) {
                    return AppResult.Failure(AppError.ConfirmationRejected)
                }
                if (request.confirmedAt == null) {
                    return AppResult.Failure(AppError.Validation("A valid confirmation timestamp is required."))
                }
            }
            RemoteLifecycleEventTypeWire.UNCONFIRMED -> {
                if (request.unconfirmedReason == null) {
                    return AppResult.Failure(AppError.Validation("Unsupported unconfirmed reason."))
                }
            }
            RemoteLifecycleEventTypeWire.TRIGGERED -> Unit
        }

        val normalized = request.copy(
            action = "report_lifecycle",
            alarmId = request.alarmId.trim().lowercase(),
            deviceId = request.deviceId.trim().lowercase(),
            triggeredAt = request.triggeredAt?.trim(),
            confirmedAt = request.confirmedAt?.trim(),
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ReportLifecycleResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) && RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun reportMissed(
        alarmId: String,
        deviceId: String,
        reportedAtIso: String?,
    ): AppResult<ReportMissedResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        if (reportedAtIso != null && !RemoteApiValidators.isValidIsoTimestamp(reportedAtIso)) {
            return AppResult.Failure(AppError.Validation("The provided timestamp is outside the valid range."))
        }
        val encoded = json.encodeToString(
            ReportMissedRequestDto(
                action = "report_missed",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
                reportedAt = reportedAtIso?.trim(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ReportMissedResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) && RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun setPrimaryDevice(deviceId: String): AppResult<SetPrimaryDeviceResponseDto> {
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        val encoded = json.encodeToString(
            DeviceIdActionRequestDto(
                action = "set_primary_device",
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<SetPrimaryDeviceResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.primaryDeviceId) && dto.migratingAlarmsCount >= 0
            }
        }
    }

    override suspend fun confirmMigrationRelease(
        alarmId: String,
        deviceId: String,
    ): AppResult<ConfirmMigrationReleaseResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        val encoded = json.encodeToString(
            ConfirmMigrationReleaseRequestDto(
                action = "confirm_migration_release",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ConfirmMigrationReleaseResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) && RemoteApiValidators.isValidStateVersion(dto.stateVersion)
            }
        }
    }

    override suspend fun forceRevokeDeviceAndMigrate(
        deviceId: String,
    ): AppResult<ForceRevokeDeviceMigrateResponseDto> {
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        val encoded = json.encodeToString(
            DeviceIdActionRequestDto(
                action = "force_revoke_device_and_migrate",
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ForceRevokeDeviceMigrateResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.revokedDeviceId) &&
                    (dto.migratedToDeviceId == null || RemoteApiValidators.isValidUuid(dto.migratedToDeviceId)) &&
                    dto.migratedAlarmsCount >= 0
            }
        }
    }

    companion object {
        const val FUNCTION_NAME = "alarm-device-sync"
        private val ACTIVE_ALARM_STATUSES = setOf(
            "pending_device",
            "scheduled",
            "cancel_requested",
        )
        private val TERMINAL_RESOLUTION_STATUSES = setOf(
            "scheduling_failed",
            "cancelled",
            "triggered",
            "completed",
            "unconfirmed",
            "expired",
            "rejected",
        )
        private val VALID_MIGRATION_STATES = setOf(
            "none",
            "awaiting_old_cancel",
            "awaiting_new_schedule",
        )
        private val VALID_CONFIRMATION_METHODS = setOf(
            "maths",
            "one_tap",
        )
        private val VALID_RESOLUTIONS = setOf(
            "active",
            "reassigned_to_other_device",
            "terminal",
            "not_found",
        )
        private val VALID_CONFIRM_OUTCOMES = setOf(
            "scheduled",
            "cancel_requested",
            "terminal",
            "reassigned",
        )
    }
}

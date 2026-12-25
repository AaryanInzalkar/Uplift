package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.AlarmIdActionRequestDto
import com.uplift.app.data.remote.dto.AlarmTimelineResponseDto
import com.uplift.app.data.remote.dto.CancelRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.CreateRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.CreateRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.GetRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsRequestDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsResponseDto
import com.uplift.app.data.remote.dto.RetryFailedRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.RetryFailedRemoteAlarmResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface RemoteAlarmApi {
    suspend fun createRemoteAlarm(request: CreateRemoteAlarmRequestDto): AppResult<CreateRemoteAlarmResponseDto>
    suspend fun cancelRemoteAlarm(alarmId: String): AppResult<CancelRemoteAlarmResponseDto>
    suspend fun retryFailedRemoteAlarm(alarmId: String, deviceId: String): AppResult<RetryFailedRemoteAlarmResponseDto>
    suspend fun listRemoteAlarms(
        request: ListRemoteAlarmsRequestDto = ListRemoteAlarmsRequestDto(),
    ): AppResult<ListRemoteAlarmsResponseDto>
    suspend fun getRemoteAlarm(alarmId: String): AppResult<GetRemoteAlarmResponseDto>
    suspend fun getAlarmTimeline(alarmId: String): AppResult<AlarmTimelineResponseDto>
}

@Singleton
class RemoteAlarmApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : RemoteAlarmApi {

    override suspend fun createRemoteAlarm(
        request: CreateRemoteAlarmRequestDto,
    ): AppResult<CreateRemoteAlarmResponseDto> {
        if (!RemoteApiValidators.isValidUuid(request.recipientUserId)) {
            return AppResult.Failure(AppError.Validation("A valid recipient user ID is required."))
        }
        if (!RemoteApiValidators.isValidIsoTimestamp(request.scheduledAt)) {
            return AppResult.Failure(AppError.Validation("A valid scheduled time is required."))
        }
        val timezoneId = request.timezoneId.trim()
        if (timezoneId.isEmpty() || timezoneId.length > RemoteApiValidators.MAX_TIMEZONE_LENGTH) {
            return AppResult.Failure(AppError.Validation("A valid IANA timezone identifier is required."))
        }
        val label = request.label?.trim()?.takeIf { it.isNotEmpty() }
        if (label != null && label.length > RemoteApiValidators.MAX_LABEL_LENGTH) {
            return AppResult.Failure(AppError.Validation("Alarm label must be 100 characters or fewer."))
        }
        val circleId = request.circleId?.trim()?.takeIf { it.isNotEmpty() }
        if (circleId != null && !RemoteApiValidators.isValidUuid(circleId)) {
            return AppResult.Failure(AppError.Validation("The Circle ID is invalid."))
        }
        val idempotencyKey = request.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (idempotencyKey != null && idempotencyKey.length > RemoteApiValidators.MAX_IDEMPOTENCY_KEY_LENGTH) {
            return AppResult.Failure(AppError.Validation("The request key is invalid."))
        }

        val normalized = request.copy(
            action = "create",
            recipientUserId = request.recipientUserId.trim().lowercase(),
            scheduledAt = request.scheduledAt.trim(),
            timezoneId = timezoneId,
            label = label,
            circleId = circleId?.lowercase(),
            idempotencyKey = idempotencyKey,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<CreateRemoteAlarmResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) &&
                    dto.stateVersion >= 1L &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.scheduledAt) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.requestExpiresAt) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.createdAt)
            }
        }
    }

    override suspend fun cancelRemoteAlarm(alarmId: String): AppResult<CancelRemoteAlarmResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId)) {
            return AppResult.Failure(AppError.Validation("The alarm ID is invalid."))
        }
        val encoded = json.encodeToString(
            AlarmIdActionRequestDto(action = "cancel", alarmId = alarmId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<CancelRemoteAlarmResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) &&
                    dto.stateVersion >= 1L &&
                    (dto.cancellationRequestedAt == null || RemoteApiValidators.isValidIsoTimestamp(dto.cancellationRequestedAt))
            }
        }
    }

    override suspend fun retryFailedRemoteAlarm(
        alarmId: String,
        deviceId: String,
    ): AppResult<RetryFailedRemoteAlarmResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId) || !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("Valid alarm and device IDs are required."))
        }
        val encoded = json.encodeToString(
            RetryFailedRemoteAlarmRequestDto(
                action = "retry_failed",
                alarmId = alarmId.trim().lowercase(),
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RetryFailedRemoteAlarmResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) &&
                    dto.stateVersion >= 1L &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.requestExpiresAt) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.scheduledAt)
            }
        }
    }

    override suspend fun listRemoteAlarms(
        request: ListRemoteAlarmsRequestDto,
    ): AppResult<ListRemoteAlarmsResponseDto> {
        val limit = request.limit
        if (limit != null && limit !in 1..RemoteApiValidators.MAX_LIST_LIMIT) {
            return AppResult.Failure(AppError.Validation("List limit must be between 1 and 100."))
        }
        val encoded = json.encodeToString(request.copy(action = "list"))
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ListRemoteAlarmsResponseDto>(json, res.data.body) { dto ->
                dto.alarms.all { alarm ->
                    RemoteApiValidators.isValidUuid(alarm.alarmId) &&
                        alarm.stateVersion >= 1L &&
                        RemoteApiValidators.isValidIsoTimestamp(alarm.scheduledAt) &&
                        RemoteApiValidators.isValidIsoTimestamp(alarm.createdAt) &&
                        RemoteApiValidators.isValidIsoTimestamp(alarm.updatedAt)
                }
            }
        }
    }

    override suspend fun getRemoteAlarm(alarmId: String): AppResult<GetRemoteAlarmResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId)) {
            return AppResult.Failure(AppError.Validation("The alarm ID is invalid."))
        }
        val encoded = json.encodeToString(
            AlarmIdActionRequestDto(action = "get", alarmId = alarmId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<GetRemoteAlarmResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarm.alarmId) &&
                    dto.alarm.stateVersion >= 1L &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.alarm.scheduledAt)
            }
        }
    }

    override suspend fun getAlarmTimeline(alarmId: String): AppResult<AlarmTimelineResponseDto> {
        if (!RemoteApiValidators.isValidUuid(alarmId)) {
            return AppResult.Failure(AppError.Validation("The alarm ID is invalid."))
        }
        val encoded = json.encodeToString(
            AlarmIdActionRequestDto(action = "timeline", alarmId = alarmId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<AlarmTimelineResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.alarmId) &&
                    dto.events.all { ev ->
                        RemoteApiValidators.isValidUuid(ev.id) &&
                            RemoteApiValidators.isValidIsoTimestamp(ev.createdAt)
                    }
            }
        }
    }

    companion object {
        const val FUNCTION_NAME = "remote-alarms"
    }
}

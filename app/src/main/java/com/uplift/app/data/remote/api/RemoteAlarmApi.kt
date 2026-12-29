package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.AlarmIdActionRequestDto
import com.uplift.app.data.remote.dto.AlarmTimelineResponseDto
import com.uplift.app.data.remote.dto.CancelRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.CreateRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.CreateRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.GetRemoteAlarmResponseDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsRequestDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsResponseDto
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageModeWire
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageRequestDto
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageResponseDto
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
    suspend fun listSenderAlarmsPage(
        request: ListSenderAlarmsPageRequestDto,
    ): AppResult<ListSenderAlarmsPageResponseDto>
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

    override suspend fun listSenderAlarmsPage(
        request: ListSenderAlarmsPageRequestDto,
    ): AppResult<ListSenderAlarmsPageResponseDto> {
        val limit = request.limit
        if (limit != null && limit !in 1..RemoteApiValidators.MAX_LIST_LIMIT) {
            return AppResult.Failure(AppError.Validation("List limit must be between 1 and 100."))
        }

        val normalizedRequest: ListSenderAlarmsPageRequestDto = when (request.mode) {
            ListSenderAlarmsPageModeWire.BASE -> {
                if (request.windowLowXid != null || request.windowUpperXid != null || request.cursorXid != null) {
                    return AppResult.Failure(AppError.Validation("Window parameters are not valid in base mode."))
                }
                val hasCreated = request.cursorCreatedAt != null
                val hasId = request.cursorId != null
                if (hasCreated != hasId) {
                    return AppResult.Failure(AppError.Validation("Base cursor fields must be provided together."))
                }
                if (hasCreated && (!RemoteApiValidators.isValidIsoTimestamp(request.cursorCreatedAt) || !RemoteApiValidators.isValidUuid(request.cursorId))) {
                    return AppResult.Failure(AppError.Validation("Invalid base pagination cursor."))
                }
                request.copy(
                    action = "list_sender_page",
                    cursorCreatedAt = request.cursorCreatedAt?.trim(),
                    cursorId = request.cursorId?.trim()?.lowercase(),
                )
            }
            ListSenderAlarmsPageModeWire.WINDOW -> {
                if (request.cursorCreatedAt != null) {
                    return AppResult.Failure(AppError.Validation("cursor_created_at is not valid in window mode."))
                }
                val lowXid = parseUnsigned64(request.windowLowXid)
                    ?: return AppResult.Failure(AppError.Validation("window_low_xid must be an unsigned 64-bit decimal."))
                val upperXid = if (request.windowUpperXid != null) {
                    val parsed = parseUnsigned64(request.windowUpperXid)
                        ?: return AppResult.Failure(AppError.Validation("window_upper_xid must be an unsigned 64-bit decimal."))
                    if (parsed < lowXid) {
                        return AppResult.Failure(AppError.Validation("window_upper_xid must be >= window_low_xid."))
                    }
                    parsed
                } else {
                    null
                }
                val hasCursorXid = request.cursorXid != null
                val hasCursorId = request.cursorId != null
                if (hasCursorXid != hasCursorId) {
                    return AppResult.Failure(AppError.Validation("Window cursor fields must be provided together."))
                }
                val cursorXid = if (hasCursorXid) {
                    val parsed = parseUnsigned64(request.cursorXid)
                        ?: return AppResult.Failure(AppError.Validation("Invalid window pagination cursor."))
                    if (!RemoteApiValidators.isValidUuid(request.cursorId)) {
                        return AppResult.Failure(AppError.Validation("Invalid window pagination cursor."))
                    }
                    if (upperXid == null) {
                        return AppResult.Failure(AppError.Validation("window_upper_xid is required with cursor_xid."))
                    }
                    parsed
                } else {
                    null
                }
                request.copy(
                    action = "list_sender_page",
                    windowLowXid = lowXid.toString(),
                    windowUpperXid = upperXid?.toString(),
                    cursorXid = cursorXid?.toString(),
                    cursorId = request.cursorId?.trim()?.lowercase(),
                )
            }
        }

        val encoded = json.encodeToString(normalizedRequest)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ListSenderAlarmsPageResponseDto>(json, res.data.body) { dto ->
                validateSenderPageResponse(dto, request.mode)
            }
        }
    }

    private fun validateSenderPageResponse(
        dto: ListSenderAlarmsPageResponseDto,
        expectedMode: ListSenderAlarmsPageModeWire,
    ): Boolean {
        if (dto.mode != expectedMode.wireValue) return false
        if (dto.baseXmin != null && parseUnsigned64(dto.baseXmin) == null) return false
        if (dto.p1EndXmax != null && parseUnsigned64(dto.p1EndXmax) == null) return false
        if (dto.windowLowXid != null && parseUnsigned64(dto.windowLowXid) == null) return false
        if (dto.windowUpperXid != null && parseUnsigned64(dto.windowUpperXid) == null) return false
        if (dto.currentSnapshotXmin != null && parseUnsigned64(dto.currentSnapshotXmin) == null) return false

        if (expectedMode == ListSenderAlarmsPageModeWire.WINDOW) {
            val low = parseUnsigned64(dto.windowLowXid) ?: return false
            val upper = parseUnsigned64(dto.windowUpperXid) ?: return false
            if (upper < low) return false
        }

        val rowsValid = dto.alarms.all { alarm ->
            RemoteApiValidators.isValidUuid(alarm.alarmId) &&
                alarm.role == "sent" &&
                RemoteApiValidators.isValidUuid(alarm.requestedByUserId) &&
                RemoteApiValidators.isValidUuid(alarm.recipientUserId) &&
                (alarm.circleId == null || RemoteApiValidators.isValidUuid(alarm.circleId)) &&
                alarm.stateVersion >= 1L &&
                RemoteApiValidators.isValidIsoTimestamp(alarm.scheduledAt) &&
                RemoteApiValidators.isValidIsoTimestamp(alarm.createdAt) &&
                RemoteApiValidators.isValidIsoTimestamp(alarm.updatedAt) &&
                (alarm.requestExpiresAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.requestExpiresAt)) &&
                (alarm.deviceScheduledAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.deviceScheduledAt)) &&
                (alarm.triggeredAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.triggeredAt)) &&
                (alarm.stoppedAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.stoppedAt)) &&
                (alarm.confirmedAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.confirmedAt)) &&
                (alarm.cancellationRequestedAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.cancellationRequestedAt)) &&
                (alarm.cancelledAt == null || RemoteApiValidators.isValidIsoTimestamp(alarm.cancelledAt)) &&
                parseUnsigned64(alarm.lastChangeXid) != null
        }
        if (!rowsValid) return false

        return if (dto.hasMore) {
            val cursor = dto.nextCursor ?: return false
            if (dto.alarms.isEmpty() || !RemoteApiValidators.isValidUuid(cursor.id)) return false
            when (expectedMode) {
                ListSenderAlarmsPageModeWire.BASE -> RemoteApiValidators.isValidIsoTimestamp(cursor.createdAt)
                ListSenderAlarmsPageModeWire.WINDOW -> parseUnsigned64(cursor.xid) != null
            }
        } else {
            dto.nextCursor == null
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
        private val UNSIGNED_DECIMAL_REGEX = Regex("^[0-9]{1,20}$")

        internal fun parseUnsigned64(raw: String?): ULong? {
            val trimmed = raw?.trim().orEmpty()
            if (!UNSIGNED_DECIMAL_REGEX.matches(trimmed)) return null
            return trimmed.toULongOrNull()
        }
    }
}

package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.DeleteQuietWindowRequestDto
import com.uplift.app.data.remote.dto.DeleteQuietWindowResponseDto
import com.uplift.app.data.remote.dto.DeviceIdActionRequestDto
import com.uplift.app.data.remote.dto.SetPrimaryDeviceResponseDto
import com.uplift.app.data.remote.dto.SleepShieldActionRequestDto
import com.uplift.app.data.remote.dto.SleepShieldDevicesResponseDto
import com.uplift.app.data.remote.dto.SleepShieldGetResponseDto
import com.uplift.app.data.remote.dto.SleepShieldRevokeDeviceResponseDto
import com.uplift.app.data.remote.dto.UpdateSleepShieldSettingsRequestDto
import com.uplift.app.data.remote.dto.UpdateSleepShieldSettingsResponseDto
import com.uplift.app.data.remote.dto.UpsertQuietWindowRequestDto
import com.uplift.app.data.remote.dto.UpsertQuietWindowResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface SleepShieldApi {
    suspend fun getSleepShield(): AppResult<SleepShieldGetResponseDto>
    suspend fun listDevices(): AppResult<SleepShieldDevicesResponseDto>
    suspend fun updateSettings(
        request: UpdateSleepShieldSettingsRequestDto,
    ): AppResult<UpdateSleepShieldSettingsResponseDto>
    suspend fun upsertQuietWindow(
        request: UpsertQuietWindowRequestDto,
    ): AppResult<UpsertQuietWindowResponseDto>
    suspend fun deleteQuietWindow(windowId: String): AppResult<DeleteQuietWindowResponseDto>
    suspend fun setPrimaryDevice(deviceId: String): AppResult<SetPrimaryDeviceResponseDto>
    suspend fun revokeDevice(deviceId: String): AppResult<SleepShieldRevokeDeviceResponseDto>
}

@Singleton
class SleepShieldApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : SleepShieldApi {

    override suspend fun getSleepShield(): AppResult<SleepShieldGetResponseDto> {
        val encoded = json.encodeToString(SleepShieldActionRequestDto(action = "get"))
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<SleepShieldGetResponseDto>(json, res.data.body) { dto ->
                dto.quietWindows.all { RemoteApiValidators.isValidUuid(it.id) } &&
                    dto.devices.all { RemoteApiValidators.isValidUuid(it.id) }
            }
        }
    }

    override suspend fun listDevices(): AppResult<SleepShieldDevicesResponseDto> {
        val encoded = json.encodeToString(SleepShieldActionRequestDto(action = "list_devices"))
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<SleepShieldDevicesResponseDto>(json, res.data.body) { dto ->
                dto.devices.all { RemoteApiValidators.isValidUuid(it.id) }
            }
        }
    }

    override suspend fun updateSettings(
        request: UpdateSleepShieldSettingsRequestDto,
    ): AppResult<UpdateSleepShieldSettingsResponseDto> {
        if (request.allowRecurring) {
            return AppResult.Failure(AppError.RecurringNotSupported)
        }
        if (request.dailyLimit !in 0..20) {
            return AppResult.Failure(AppError.Validation("The requested limit value is out of range."))
        }
        if (request.minimumIntervalMinutes !in 0..1440) {
            return AppResult.Failure(AppError.Validation("The requested interval value is out of range."))
        }
        if (request.maxDaysAhead !in 0..30) {
            return AppResult.Failure(AppError.Validation("The requested scheduling horizon is out of range."))
        }
        if (request.followUpEnabled) {
            if (request.followUpDelayMinutes == null || request.followUpDelayMinutes !in 1..60) {
                return AppResult.Failure(AppError.Validation("Follow-up delay must be between 1 and 60 minutes."))
            }
        } else if (request.followUpDelayMinutes != null && request.followUpDelayMinutes !in 1..60) {
            return AppResult.Failure(AppError.Validation("Follow-up delay must be between 1 and 60 minutes."))
        }

        val encoded = json.encodeToString(request.copy(action = "update_settings", allowRecurring = false))
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<UpdateSleepShieldSettingsResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidIsoTimestamp(dto.settings.updatedAt)
            }
        }
    }

    override suspend fun upsertQuietWindow(
        request: UpsertQuietWindowRequestDto,
    ): AppResult<UpsertQuietWindowResponseDto> {
        val windowId = request.windowId?.trim()?.takeIf { it.isNotEmpty() }
        if (windowId != null && !RemoteApiValidators.isValidUuid(windowId)) {
            return AppResult.Failure(AppError.Validation("The quiet window ID is invalid."))
        }
        val label = request.label?.trim()?.takeIf { it.isNotEmpty() }
        if (label != null && label.length > RemoteApiValidators.MAX_QUIET_WINDOW_LABEL_LENGTH) {
            return AppResult.Failure(AppError.Validation("Quiet window label must be 60 characters or fewer."))
        }
        if (!RemoteApiValidators.isValidTimeHhMm(request.startTime) ||
            !RemoteApiValidators.isValidTimeHhMm(request.endTime)
        ) {
            return AppResult.Failure(AppError.Validation("Quiet window start and end times must use HH:MM format."))
        }
        val startNorm = RemoteApiValidators.normalizeTimeToHhMmSs(request.startTime)
        val endNorm = RemoteApiValidators.normalizeTimeToHhMmSs(request.endTime)
        if (startNorm == endNorm) {
            return AppResult.Failure(AppError.Validation("Quiet window start and end times must differ."))
        }
        if (!RemoteApiValidators.validateQuietWindowDays(request.daysOfWeek)) {
            return AppResult.Failure(AppError.Validation("Select at least one valid day of the week."))
        }

        val normalized = request.copy(
            action = "upsert_quiet_window",
            windowId = windowId?.lowercase(),
            label = label,
            startTime = startNorm,
            endTime = endNorm,
            daysOfWeek = request.daysOfWeek.distinct().sorted(),
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<UpsertQuietWindowResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.quietWindow.id)
            }
        }
    }

    override suspend fun deleteQuietWindow(windowId: String): AppResult<DeleteQuietWindowResponseDto> {
        if (!RemoteApiValidators.isValidUuid(windowId)) {
            return AppResult.Failure(AppError.Validation("The quiet window ID is invalid."))
        }
        val encoded = json.encodeToString(
            DeleteQuietWindowRequestDto(
                action = "delete_quiet_window",
                windowId = windowId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<DeleteQuietWindowResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.windowId)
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

    override suspend fun revokeDevice(deviceId: String): AppResult<SleepShieldRevokeDeviceResponseDto> {
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        val encoded = json.encodeToString(
            DeviceIdActionRequestDto(
                action = "revoke_device",
                deviceId = deviceId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<SleepShieldRevokeDeviceResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.revokedDeviceId) &&
                    (dto.migratedToDeviceId == null || RemoteApiValidators.isValidUuid(dto.migratedToDeviceId)) &&
                    dto.forceMigratedCount >= 0
            }
        }
    }

    companion object {
        const val FUNCTION_NAME = "sleep-shield"
    }
}

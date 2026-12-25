package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.AlarmPermissionsActionRequestDto
import com.uplift.app.data.remote.dto.CheckEligibilityRequestDto
import com.uplift.app.data.remote.dto.CheckEligibilityResponseDto
import com.uplift.app.data.remote.dto.GrantOrUpdateAlarmPermissionRequestDto
import com.uplift.app.data.remote.dto.GrantOrUpdateAlarmPermissionResponseDto
import com.uplift.app.data.remote.dto.ListTrustedContactsResponseDto
import com.uplift.app.data.remote.dto.RevokeAlarmPermissionRequestDto
import com.uplift.app.data.remote.dto.RevokeAlarmPermissionResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface AlarmPermissionsApi {
    suspend fun listTrustedContacts(): AppResult<ListTrustedContactsResponseDto>
    suspend fun grantOrUpdatePermission(
        request: GrantOrUpdateAlarmPermissionRequestDto,
    ): AppResult<GrantOrUpdateAlarmPermissionResponseDto>
    suspend fun revokePermission(senderUserId: String): AppResult<RevokeAlarmPermissionResponseDto>
    suspend fun checkEligibility(recipientUserId: String): AppResult<CheckEligibilityResponseDto>
}

@Singleton
class AlarmPermissionsApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : AlarmPermissionsApi {

    override suspend fun listTrustedContacts(): AppResult<ListTrustedContactsResponseDto> {
        val encoded = json.encodeToString(AlarmPermissionsActionRequestDto(action = "list_trusted_contacts"))
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<ListTrustedContactsResponseDto>(json, res.data.body) { dto ->
                dto.contacts.all {
                    RemoteApiValidators.isValidUuid(it.id) &&
                        RemoteApiValidators.isValidUuid(it.senderUserId)
                }
            }
        }
    }

    override suspend fun grantOrUpdatePermission(
        request: GrantOrUpdateAlarmPermissionRequestDto,
    ): AppResult<GrantOrUpdateAlarmPermissionResponseDto> {
        if (request.allowRecurring) {
            return AppResult.Failure(AppError.RecurringNotSupported)
        }
        if (!RemoteApiValidators.isValidUuid(request.senderUserId)) {
            return AppResult.Failure(AppError.Validation("Choose another valid user."))
        }
        if (request.dailyLimitOverride != null && request.dailyLimitOverride !in 0..20) {
            return AppResult.Failure(AppError.Validation("The requested limit value is out of range."))
        }
        if (request.minimumIntervalOverride != null && request.minimumIntervalOverride !in 0..1440) {
            return AppResult.Failure(AppError.Validation("The requested interval value is out of range."))
        }
        if (request.maxDaysAheadOverride != null && request.maxDaysAheadOverride !in 0..30) {
            return AppResult.Failure(AppError.Validation("The requested scheduling horizon is out of range."))
        }

        val normalized = request.copy(
            action = "grant_or_update",
            senderUserId = request.senderUserId.trim().lowercase(),
            allowRecurring = false,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<GrantOrUpdateAlarmPermissionResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.permission.id) &&
                    RemoteApiValidators.isValidUuid(dto.permission.senderUserId) &&
                    dto.affectedAlarmsCount >= 0
            }
        }
    }

    override suspend fun revokePermission(senderUserId: String): AppResult<RevokeAlarmPermissionResponseDto> {
        if (!RemoteApiValidators.isValidUuid(senderUserId)) {
            return AppResult.Failure(AppError.Validation("Choose another valid user."))
        }
        val encoded = json.encodeToString(
            RevokeAlarmPermissionRequestDto(
                action = "revoke",
                senderUserId = senderUserId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RevokeAlarmPermissionResponseDto>(json, res.data.body) { dto ->
                dto.affectedAlarmsCount >= 0
            }
        }
    }

    override suspend fun checkEligibility(recipientUserId: String): AppResult<CheckEligibilityResponseDto> {
        if (!RemoteApiValidators.isValidUuid(recipientUserId)) {
            return AppResult.Failure(AppError.Validation("A valid recipient user ID is required."))
        }
        val encoded = json.encodeToString(
            CheckEligibilityRequestDto(
                action = "check_eligibility",
                recipientUserId = recipientUserId.trim().lowercase(),
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<CheckEligibilityResponseDto>(json, res.data.body)
        }
    }

    companion object {
        const val FUNCTION_NAME = "alarm-permissions"
    }
}

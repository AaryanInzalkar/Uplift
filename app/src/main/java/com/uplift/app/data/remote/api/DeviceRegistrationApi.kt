package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.LogoutRevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.ReEnrollDeviceRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceResponseDto
import com.uplift.app.data.remote.dto.RequestReEnrollmentAuthRequestDto
import com.uplift.app.data.remote.dto.RequestReEnrollmentAuthResponseDto
import com.uplift.app.data.remote.dto.RevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.RevokeDeviceResponseDto
import com.uplift.app.data.remote.dto.RotateDeviceTokenRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface DeviceRegistrationApi {
    suspend fun registerDevice(request: RegisterDeviceRequestDto): AppResult<RegisterDeviceResponseDto>
    suspend fun rotateDeviceToken(request: RotateDeviceTokenRequestDto): AppResult<RegisterDeviceResponseDto>
    suspend fun requestReEnrollmentAuth(
        request: RequestReEnrollmentAuthRequestDto,
    ): AppResult<RequestReEnrollmentAuthResponseDto>
    suspend fun reEnrollDevice(request: ReEnrollDeviceRequestDto): AppResult<RegisterDeviceResponseDto>
    suspend fun logoutRevokeDevice(request: LogoutRevokeDeviceRequestDto): AppResult<RevokeDeviceResponseDto>
    suspend fun revokeDevice(request: RevokeDeviceRequestDto): AppResult<RevokeDeviceResponseDto>
}

@Singleton
class DeviceRegistrationApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : DeviceRegistrationApi {

    override suspend fun registerDevice(
        request: RegisterDeviceRequestDto,
    ): AppResult<RegisterDeviceResponseDto> {
        val action = request.action.trim().lowercase()
        val platform = request.platform.trim().lowercase()
        val token = request.fcmToken.trim()
        if (action != "register") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (platform != "android" && platform != "ios") {
            return AppResult.Failure(AppError.Validation("Unsupported device platform."))
        }
        if (token.isEmpty() || token.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }

        val normalized = request.copy(
            action = "register",
            platform = platform,
            fcmToken = token,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RegisterDeviceResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.deviceId) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.updatedAt)
            }
        }
    }

    override suspend fun rotateDeviceToken(
        request: RotateDeviceTokenRequestDto,
    ): AppResult<RegisterDeviceResponseDto> {
        val action = request.action.trim().lowercase()
        val deviceId = request.deviceId.trim().lowercase()
        val token = request.fcmToken.trim()
        if (action != "rotate_token") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (token.isEmpty() || token.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }

        val normalized = request.copy(
            action = "rotate_token",
            deviceId = deviceId,
            fcmToken = token,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RegisterDeviceResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.deviceId) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.updatedAt)
            }
        }
    }

    override suspend fun requestReEnrollmentAuth(
        request: RequestReEnrollmentAuthRequestDto,
    ): AppResult<RequestReEnrollmentAuthResponseDto> {
        val action = request.action.trim().lowercase()
        val deviceId = request.deviceId.trim().lowercase()
        val targetToken = request.targetFcmToken.trim()
        if (action != "request_re_enrollment_auth") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (targetToken.isEmpty() || targetToken.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }
        val encoded = json.encodeToString(
            request.copy(
                action = "request_re_enrollment_auth",
                deviceId = deviceId,
                targetFcmToken = targetToken,
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RequestReEnrollmentAuthResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.deviceId) &&
                    HEX_64_REGEX.matches(dto.reEnrollmentToken) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.expiresAt)
            }
        }
    }

    override suspend fun reEnrollDevice(
        request: ReEnrollDeviceRequestDto,
    ): AppResult<RegisterDeviceResponseDto> {
        val action = request.action.trim().lowercase()
        val deviceId = request.deviceId.trim().lowercase()
        val grantToken = request.reEnrollmentToken.trim().lowercase()
        val platform = request.platform.trim().lowercase()
        val token = request.fcmToken.trim()
        if (action != "re_enroll") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (!RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (!HEX_64_REGEX.matches(grantToken)) {
            return AppResult.Failure(AppError.ReEnrollmentAuthInvalid)
        }
        if (platform != "android" && platform != "ios") {
            return AppResult.Failure(AppError.Validation("Unsupported device platform."))
        }
        if (token.isEmpty() || token.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }
        val encoded = json.encodeToString(
            request.copy(
                action = "re_enroll",
                deviceId = deviceId,
                reEnrollmentToken = grantToken,
                platform = platform,
                fcmToken = token,
            ),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RegisterDeviceResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.deviceId) &&
                    RemoteApiValidators.isValidIsoTimestamp(dto.updatedAt)
            }
        }
    }

    override suspend fun logoutRevokeDevice(
        request: LogoutRevokeDeviceRequestDto,
    ): AppResult<RevokeDeviceResponseDto> {
        val action = request.action.trim().lowercase()
        val deviceId = request.deviceId?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val token = request.fcmToken?.trim()?.takeIf { it.isNotEmpty() }
        if (action != "logout_revoke") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (deviceId == null && token == null) {
            return AppResult.Failure(AppError.Validation("A device ID or push token is required."))
        }
        if (deviceId != null && !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (token != null && token.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }

        val normalized = request.copy(
            action = "logout_revoke",
            deviceId = deviceId,
            fcmToken = token,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postDeviceRevokeDuringCleanup(encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RevokeDeviceResponseDto>(json, res.data.body) { dto ->
                dto.revokedCount >= 0
            }
        }
    }

    override suspend fun revokeDevice(
        request: RevokeDeviceRequestDto,
    ): AppResult<RevokeDeviceResponseDto> {
        val action = request.action.trim().lowercase()
        val deviceId = request.deviceId?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val token = request.fcmToken?.trim()?.takeIf { it.isNotEmpty() }
        if (action != "revoke") {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        if (deviceId == null && token == null) {
            return AppResult.Failure(AppError.Validation("A device ID or push token is required."))
        }
        if (deviceId != null && !RemoteApiValidators.isValidUuid(deviceId)) {
            return AppResult.Failure(AppError.Validation("The device ID is invalid."))
        }
        if (token != null && token.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH) {
            return AppResult.Failure(AppError.Validation("Invalid push registration token."))
        }

        val normalized = request.copy(
            action = "revoke",
            deviceId = deviceId,
            fcmToken = token,
        )
        val encoded = json.encodeToString(normalized)
        return when (val res = transport.postDeviceRevokeDuringCleanup(encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<RevokeDeviceResponseDto>(json, res.data.body) { dto ->
                dto.revokedCount >= 0
            }
        }
    }

    companion object {
        const val FUNCTION_NAME = "register-device"
        private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)
    }
}

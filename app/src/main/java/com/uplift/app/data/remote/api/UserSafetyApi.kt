package com.uplift.app.data.remote.api

import com.uplift.app.data.remote.dto.UserSafetyActionRequestDto
import com.uplift.app.data.remote.dto.UserSafetyBlockResponseDto
import com.uplift.app.data.remote.dto.UserSafetyMuteResponseDto
import com.uplift.app.data.remote.dto.UserSafetyStateResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

interface UserSafetyApi {
    suspend fun getState(targetUserId: String): AppResult<UserSafetyStateResponseDto>
    suspend fun block(targetUserId: String): AppResult<UserSafetyBlockResponseDto>
    suspend fun unblock(targetUserId: String): AppResult<UserSafetyBlockResponseDto>
    suspend fun mute(targetUserId: String): AppResult<UserSafetyMuteResponseDto>
    suspend fun unmute(targetUserId: String): AppResult<UserSafetyMuteResponseDto>
}

@Singleton
class UserSafetyApiImpl @Inject constructor(
    private val transport: EdgeFunctionTransport,
    @Named("edgeApiJson") private val json: Json,
) : UserSafetyApi {

    override suspend fun getState(targetUserId: String): AppResult<UserSafetyStateResponseDto> {
        if (!RemoteApiValidators.isValidUuid(targetUserId)) {
            return AppResult.Failure(AppError.Validation("A valid target user ID is required."))
        }
        val encoded = json.encodeToString(
            UserSafetyActionRequestDto(action = "get_state", targetUserId = targetUserId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<UserSafetyStateResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.targetUserId)
            }
        }
    }

    override suspend fun block(targetUserId: String): AppResult<UserSafetyBlockResponseDto> =
        postBlockAction("block", targetUserId)

    override suspend fun unblock(targetUserId: String): AppResult<UserSafetyBlockResponseDto> =
        postBlockAction("unblock", targetUserId)

    override suspend fun mute(targetUserId: String): AppResult<UserSafetyMuteResponseDto> =
        postMuteAction("mute", targetUserId)

    override suspend fun unmute(targetUserId: String): AppResult<UserSafetyMuteResponseDto> =
        postMuteAction("unmute", targetUserId)

    private suspend fun postBlockAction(
        action: String,
        targetUserId: String,
    ): AppResult<UserSafetyBlockResponseDto> {
        if (!RemoteApiValidators.isValidUuid(targetUserId)) {
            return AppResult.Failure(AppError.Validation("A valid target user ID is required."))
        }
        val encoded = json.encodeToString(
            UserSafetyActionRequestDto(action = action, targetUserId = targetUserId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<UserSafetyBlockResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.targetUserId)
            }
        }
    }

    private suspend fun postMuteAction(
        action: String,
        targetUserId: String,
    ): AppResult<UserSafetyMuteResponseDto> {
        if (!RemoteApiValidators.isValidUuid(targetUserId)) {
            return AppResult.Failure(AppError.Validation("A valid target user ID is required."))
        }
        val encoded = json.encodeToString(
            UserSafetyActionRequestDto(action = action, targetUserId = targetUserId.trim().lowercase()),
        )
        return when (val res = transport.postJson(FUNCTION_NAME, encoded)) {
            is AppResult.Failure -> res
            is AppResult.Success -> decodeEdgeResponse<UserSafetyMuteResponseDto>(json, res.data.body) { dto ->
                RemoteApiValidators.isValidUuid(dto.targetUserId)
            }
        }
    }

    companion object {
        const val FUNCTION_NAME = "user-safety"
    }
}

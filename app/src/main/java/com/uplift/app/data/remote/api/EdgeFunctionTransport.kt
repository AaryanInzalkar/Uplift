package com.uplift.app.data.remote.api

import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import io.github.jan.supabase.functions.functions
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

data class EdgeFunctionHttpResponse(
    val statusCode: Int,
    val body: String,
)

interface EdgeFunctionTransport {
    suspend fun postJson(
        functionName: String,
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse>

    /**
     * Narrowly scoped entrypoint reserved strictly for best-effort `register-device`
     * `"logout_revoke"` or `"revoke"` requests during logout/account-transition cleanup.
     * Still enforces configured client, authenticated session, UTF-8 16,384-byte limit, and
     * cleanup-action payload verification.
     */
    suspend fun postDeviceRevokeDuringCleanup(
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse>
}

@Singleton
class SupabaseEdgeFunctionTransport @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
    private val authRepository: AuthRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
) : EdgeFunctionTransport {

    private val actionJson = Json { ignoreUnknownKeys = true }

    override suspend fun postJson(
        functionName: String,
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse> =
        executePostJson(
            functionName = functionName,
            jsonBody = jsonBody,
            allowCleanupPending = false,
        )

    override suspend fun postDeviceRevokeDuringCleanup(
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse> {
        if (!isRevokeActionPayload(jsonBody)) {
            return AppResult.Failure(AppError.Validation("The request is invalid."))
        }
        return executePostJson(
            functionName = DeviceRegistrationApiImpl.FUNCTION_NAME,
            jsonBody = jsonBody,
            allowCleanupPending = true,
        )
    }

    private suspend fun executePostJson(
        functionName: String,
        jsonBody: String,
        allowCleanupPending: Boolean,
    ): AppResult<EdgeFunctionHttpResponse> {
        if (!clientProvider.isConfigured) {
            return AppResult.Failure(AppError.NotConfigured)
        }
        if (!allowCleanupPending && accountTransitionBarrier.isCleanupPending()) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        if (authRepository.currentUserIdOrNull().isNullOrBlank()) {
            return AppResult.Failure(AppError.Unauthorized)
        }

        val payloadBytes = jsonBody.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > RemoteApiValidators.MAX_BODY_BYTES) {
            return AppResult.Failure(AppError.Validation("The request payload is too large."))
        }

        return try {
            val response = clientProvider.requireClient().functions.invoke(functionName) {
                method = HttpMethod.Post
                contentType(ContentType.Application.Json)
                setBody(ByteArrayContent(payloadBytes, ContentType.Application.Json))
            }
            val statusCode = response.status.value
            val rawBody = response.bodyAsText()
            if (!response.status.isSuccess()) {
                return AppResult.Failure(ApiErrorMapper.mapEdgeErrorBody(statusCode, rawBody))
            }
            AppResult.Success(EdgeFunctionHttpResponse(statusCode = statusCode, body = rawBody))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    private fun isRevokeActionPayload(rawJson: String): Boolean = runCatching {
        val root = actionJson.parseToJsonElement(rawJson) as? JsonObject ?: return false
        val action = root["action"] as? JsonPrimitive ?: return false
        if (!action.isString) return false
        val normalized = action.content.trim().lowercase()
        normalized == "logout_revoke" || normalized == "revoke"
    }.getOrDefault(false)
}

internal inline fun <reified T> decodeEdgeResponse(
    json: Json,
    rawBody: String,
    crossinline validate: (T) -> Boolean = { true },
): AppResult<T> {
    if (rawBody.isBlank()) {
        return AppResult.Failure(AppError.Unknown())
    }
    val parsed = try {
        json.decodeFromString<T>(rawBody)
    } catch (_: Throwable) {
        return AppResult.Failure(AppError.Unknown())
    }
    if (!validate(parsed)) {
        return AppResult.Failure(AppError.Unknown())
    }
    return AppResult.Success(parsed)
}

package com.uplift.app.data.remote.api

import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

data class RecordedEdgeCall(
    val functionName: String,
    val jsonBody: String,
    val viaDeviceRevokeCleanupPath: Boolean,
) {
    fun bodyAsJsonObject(): JsonObject = Json.parseToJsonElement(jsonBody).jsonObject
}

class FakeEdgeFunctionTransport(
    private val handler: suspend (RecordedEdgeCall) -> AppResult<EdgeFunctionHttpResponse> = {
        AppResult.Failure(AppError.Unknown("No scripted response."))
    },
) : EdgeFunctionTransport {

    val calls = mutableListOf<RecordedEdgeCall>()

    override suspend fun postJson(
        functionName: String,
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse> {
        val call = RecordedEdgeCall(
            functionName = functionName,
            jsonBody = jsonBody,
            viaDeviceRevokeCleanupPath = false,
        )
        calls.add(call)
        return handler(call)
    }

    override suspend fun postDeviceRevokeDuringCleanup(
        jsonBody: String,
    ): AppResult<EdgeFunctionHttpResponse> {
        val call = RecordedEdgeCall(
            functionName = DeviceRegistrationApiImpl.FUNCTION_NAME,
            jsonBody = jsonBody,
            viaDeviceRevokeCleanupPath = true,
        )
        calls.add(call)
        return handler(call)
    }

    fun lastCall(): RecordedEdgeCall = calls.last()
}

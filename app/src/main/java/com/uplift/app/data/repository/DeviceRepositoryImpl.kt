package com.uplift.app.data.repository

import android.os.Build
import com.uplift.app.BuildConfig
import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceResponseDto
import com.uplift.app.data.remote.dto.RevokeDeviceRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.DeviceRepository
import io.github.jan.supabase.functions.functions
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeviceRepositoryImpl @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
    private val fcmTokenProvider: FcmTokenProvider,
) : DeviceRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun registerCurrentDevice(): AppResult<String> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val token = fcmTokenProvider.getToken()
            val response = clientProvider.requireClient().functions.invoke(
                function = "register-device",
                body = RegisterDeviceRequestDto(
                    platform = "android",
                    fcmToken = token,
                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                    appVersion = BuildConfig.VERSION_NAME,
                    osVersion = Build.VERSION.RELEASE,
                    notificationsEnabled = false, // Stage 5 wires OS notification status
                    exactAlarmAvailable = false, // Stage 5 wires SCHEDULE_EXACT_ALARM status
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val parsed = json.decodeFromString<RegisterDeviceResponseDto>(response.bodyAsText())
            AppResult.Success(parsed.deviceId)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun revokeCurrentDeviceBestEffort() {
        val client = clientProvider.clientOrNull() ?: return
        runCatching {
            val token = fcmTokenProvider.getToken()
            client.functions.invoke(
                function = "register-device",
                body = RevokeDeviceRequestDto(
                    action = "revoke",
                    fcmToken = token,
                ),
            )
        }
    }
}

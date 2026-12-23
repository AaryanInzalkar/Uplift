package com.uplift.app.data.repository

import android.content.Context
import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.data.local.db.dao.CachedProfileDao
import com.uplift.app.data.local.db.entity.CachedProfileEntity
import com.uplift.app.data.remote.dto.CheckUsernameRequestDto
import com.uplift.app.data.remote.dto.CheckUsernameResponseDto
import com.uplift.app.data.remote.dto.MarkOnboardingCompleteDto
import com.uplift.app.data.remote.dto.ProfileDto
import com.uplift.app.data.remote.dto.UpdateProfileDto
import com.uplift.app.data.remote.dto.UpdateUserSettingsDto
import com.uplift.app.data.remote.dto.UploadAvatarResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.repository.UsernameAvailability
import com.uplift.app.domain.validation.ProfileValidators
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.functions.functions
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.storage.storage
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours

@Singleton
class ProfileRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clientProvider: SupabaseClientProvider,
    private val cachedProfileDao: CachedProfileDao,
    private val appConfig: AppConfig,
    private val clock: Clock,
) : ProfileRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun getCachedProfile(userId: String): UserProfile? =
        cachedProfileDao.getById(userId)?.toDomain()

    override suspend fun fetchProfile(userId: String): AppResult<UserProfile> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val dto = clientProvider.requireClient().postgrest
                .from("profiles")
                .select {
                    filter { eq("id", userId) }
                }
                .decodeSingle<ProfileDto>()
            val signedUrl = dto.avatarPath?.let { getSignedAvatarUrl(it) }
            val profile = dto.toDomain(signedUrl)
            cachedProfileDao.upsert(profile.toEntity(clock.millis()))
            AppResult.Success(profile)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun checkUsernameAvailability(
        username: String,
    ): AppResult<UsernameAvailability> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        val validationError = ProfileValidators.validateUsername(username, appConfig)
        if (validationError != null) {
            return AppResult.Failure(AppError.InvalidUsername)
        }
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "check-username",
                body = CheckUsernameRequestDto(username = username.trim()),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val payload = json.decodeFromString<CheckUsernameResponseDto>(response.bodyAsText())
            AppResult.Success(
                UsernameAvailability(
                    available = payload.available,
                    normalized = payload.normalized,
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun updateProfile(
        userId: String,
        displayName: String,
        username: String,
        bio: String?,
        markOnboardingComplete: Boolean,
    ): AppResult<UserProfile> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val existingOnboarding = cachedProfileDao.getById(userId)?.onboardingCompletedAt
            val onboardingValue = if (markOnboardingComplete) {
                existingOnboarding ?: Instant.now(clock).toString()
            } else {
                existingOnboarding
            }
            val dto = clientProvider.requireClient().postgrest
                .from("profiles")
                .update(
                    UpdateProfileDto(
                        username = ProfileValidators.normalizeUsername(username),
                        displayName = displayName.trim(),
                        bio = bio?.trim()?.ifEmpty { null },
                        onboardingCompletedAt = onboardingValue,
                    ),
                ) {
                    select()
                    filter { eq("id", userId) }
                }
                .decodeSingle<ProfileDto>()
            val signedUrl = dto.avatarPath?.let { getSignedAvatarUrl(it) }
            val profile = dto.toDomain(signedUrl)
            cachedProfileDao.upsert(profile.toEntity(clock.millis()))
            AppResult.Success(profile)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun markOnboardingCompleted(userId: String): AppResult<UserProfile> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val dto = clientProvider.requireClient().postgrest
                .from("profiles")
                .update(
                    MarkOnboardingCompleteDto(
                        onboardingCompletedAt = Instant.now(clock).toString(),
                    ),
                ) {
                    select()
                    filter { eq("id", userId) }
                }
                .decodeSingle<ProfileDto>()
            val signedUrl = dto.avatarPath?.let { getSignedAvatarUrl(it) }
            val profile = dto.toDomain(signedUrl)
            cachedProfileDao.upsert(profile.toEntity(clock.millis()))
            AppResult.Success(profile)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun syncInitialUserSettings(
        userId: String,
        timezoneId: String,
        locale: String,
    ): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            clientProvider.requireClient().postgrest
                .from("user_settings")
                .update(
                    UpdateUserSettingsDto(
                        timezoneId = timezoneId.ifBlank { "UTC" },
                        locale = locale.ifBlank { "en" },
                    ),
                ) {
                    filter { eq("user_id", userId) }
                }
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun uploadAvatar(userId: String, imageUri: Uri): AppResult<UserProfile> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(imageUri)?.use { input ->
                    val maxBytes = appConfig.maxAvatarUploadBytes.toInt()
                    val output = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(chunk)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            return@withContext null to AppError.FileTooLarge
                        }
                        output.write(chunk, 0, read)
                    }
                    val buffer = output.toByteArray()
                    if (buffer.isEmpty()) {
                        return@withContext null to AppError.InvalidImageFormat
                    }
                    buffer to null
                } ?: (null to AppError.InvalidImageFormat)
            }

            val payload = bytes.first ?: return AppResult.Failure(bytes.second ?: AppError.InvalidImageFormat)
            val mimeType = context.contentResolver.getType(imageUri)
                ?.takeIf { it in appConfig.allowedAvatarMimeTypes }
                ?: "application/octet-stream"

            val response = clientProvider.requireClient().functions.invoke(
                function = "upload-avatar",
                body = payload,
                headers = Headers.build {
                    append(HttpHeaders.ContentType, mimeType)
                },
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val parsed = json.decodeFromString<UploadAvatarResponseDto>(response.bodyAsText())
            val signedUrl = parsed.signedUrl?.let(clientProvider::normalizeSignedUrlForClient)
                ?: parsed.avatarPath?.let { getSignedAvatarUrl(it) }

            val current = cachedProfileDao.getById(userId)?.toDomain()
            if (current != null) {
                val updated = current.copy(
                    avatarPath = parsed.avatarPath,
                    avatarSignedUrl = signedUrl,
                )
                cachedProfileDao.upsert(updated.toEntity(clock.millis()))
                AppResult.Success(updated)
            } else {
                fetchProfile(userId)
            }
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun removeAvatar(userId: String): AppResult<UserProfile> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke("upload-avatar") {
                method = HttpMethod.Delete
                contentType(ContentType.Application.Json)
            }
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val current = cachedProfileDao.getById(userId)?.toDomain()
            if (current != null) {
                val updated = current.copy(avatarPath = null, avatarSignedUrl = null)
                cachedProfileDao.upsert(updated.toEntity(clock.millis()))
                AppResult.Success(updated)
            } else {
                fetchProfile(userId)
            }
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun getSignedAvatarUrl(avatarPath: String): String? {
        val client = clientProvider.clientOrNull() ?: return null
        return runCatching {
            val raw = client.storage
                .from(AVATARS_BUCKET)
                .createSignedUrl(path = avatarPath, expiresIn = 1.hours)
            clientProvider.normalizeSignedUrlForClient(raw)
        }.getOrNull()
    }

    private fun ProfileDto.toDomain(signedUrl: String?) = UserProfile(
        id = id,
        username = username,
        displayName = displayName,
        bio = bio,
        avatarPath = avatarPath,
        avatarSignedUrl = signedUrl,
        onboardingCompletedAt = onboardingCompletedAt,
    )

    private fun CachedProfileEntity.toDomain() = UserProfile(
        id = id,
        username = username,
        displayName = displayName,
        bio = bio,
        avatarPath = avatarPath,
        onboardingCompletedAt = onboardingCompletedAt,
    )

    private fun UserProfile.toEntity(updatedAtEpochMs: Long) = CachedProfileEntity(
        id = id,
        username = username,
        displayName = displayName,
        bio = bio,
        avatarPath = avatarPath,
        onboardingCompletedAt = onboardingCompletedAt,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    companion object {
        const val AVATARS_BUCKET = "profile-avatars"
    }
}

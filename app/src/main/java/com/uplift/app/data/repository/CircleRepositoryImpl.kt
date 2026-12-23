package com.uplift.app.data.repository

import android.content.Context
import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.data.local.db.dao.CachedCircleDao
import com.uplift.app.data.local.db.entity.CachedCircleActivityEntity
import com.uplift.app.data.local.db.entity.CachedCircleEntity
import com.uplift.app.data.local.db.entity.CachedCircleMemberEntity
import com.uplift.app.data.remote.dto.AcceptInviteResponseDto
import com.uplift.app.data.remote.dto.CircleActivityDto
import com.uplift.app.data.remote.dto.CircleInviteDto
import com.uplift.app.data.remote.dto.CircleMemberWithProfileDto
import com.uplift.app.data.remote.dto.CirclePreviewMemberDto
import com.uplift.app.data.remote.dto.CircleResponseEnvelopeDto
import com.uplift.app.data.remote.dto.CircleRowDto
import com.uplift.app.data.remote.dto.CreateCircleRequestDto
import com.uplift.app.data.remote.dto.CreateInviteRequestDto
import com.uplift.app.data.remote.dto.CreateInviteResponseDto
import com.uplift.app.data.remote.dto.InvitePreviewResponseDto
import com.uplift.app.data.remote.dto.MyCircleSummaryDto
import com.uplift.app.data.remote.dto.RemoveOrLeaveMemberRequestDto
import com.uplift.app.data.remote.dto.RevokeInviteRequestDto
import com.uplift.app.data.remote.dto.TokenInviteRequestDto
import com.uplift.app.data.remote.dto.TransferOwnershipRequestDto
import com.uplift.app.data.remote.dto.UpdateCircleRequestDto
import com.uplift.app.data.remote.dto.UpdateMemberRoleRequestDto
import com.uplift.app.data.remote.dto.UploadCircleImageResponseDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleActivity
import com.uplift.app.domain.model.CircleActivityType
import com.uplift.app.domain.model.CircleInvite
import com.uplift.app.domain.model.CircleInvitePreview
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.CircleMemberPreview
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.model.CreatedCircleInvite
import com.uplift.app.domain.model.JoinCircleOutcome
import com.uplift.app.domain.repository.CircleRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.functions.functions
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.storage.storage
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours

@Singleton
class CircleRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clientProvider: SupabaseClientProvider,
    private val cachedCircleDao: CachedCircleDao,
    private val appConfig: AppConfig,
    private val clock: Clock,
) : CircleRepository {

    private val json = Json { ignoreUnknownKeys = true }

    private data class CachedSignedUrl(val url: String, val expiresAtEpochMs: Long)

    // In-memory TTL cache (45 min < 60 min Storage expiry); wiped on logout/account switch.
    private val signedUrlCache = ConcurrentHashMap<String, CachedSignedUrl>()

    override fun observeCircles(): Flow<List<Circle>> =
        cachedCircleDao.observeCircles().map { rows ->
            rows.map { it.toDomain() }
        }

    override fun observeCircle(circleId: String): Flow<Circle?> =
        cachedCircleDao.observeCircle(circleId).map { it?.toDomain() }

    override fun observeCircleMembers(circleId: String): Flow<List<CircleMember>> =
        cachedCircleDao.observeMembers(circleId).map { rows ->
            rows.map { it.toDomain() }
        }

    override fun observeCircleActivities(circleId: String): Flow<List<CircleActivity>> =
        cachedCircleDao.observeActivities(circleId).map { rows ->
            rows.map { it.toDomain() }
        }

    override suspend fun refreshCircles(): AppResult<List<Circle>> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val dtos = clientProvider.requireClient().postgrest
                .rpc("get_my_circles_summary")
                .decodeList<MyCircleSummaryDto>()

            val nowMs = clock.millis()
            val entities = dtos.map { dto ->
                CachedCircleEntity(
                    id = dto.id,
                    name = dto.name,
                    description = dto.description,
                    imagePath = dto.imagePath,
                    ownerUserId = dto.ownerUserId,
                    myRole = dto.myRole,
                    memberCount = dto.memberCount,
                    previewMembersJson = json.encodeToString(dto.previewMembers),
                    latestActivityType = dto.latestActivityType,
                    latestActivityAt = dto.latestActivityAt,
                    createdAt = dto.createdAt,
                    updatedAt = dto.updatedAt,
                    syncedAtEpochMs = nowMs,
                )
            }
            // Authoritative set-difference purge (Requirement B).
            cachedCircleDao.replaceAllCircles(entities)

            // Pre-sign Circle images & preview avatars best-effort.
            val domainCircles = entities.map { entity ->
                val signedImage = entity.imagePath?.let { getOrSignUrl(CIRCLE_IMAGES_BUCKET, it) }
                val base = entity.toDomain(signedImageUrl = signedImage)
                base.copy(
                    previewMembers = base.previewMembers.map { preview ->
                        preview.copy(
                            avatarSignedUrl = preview.avatarPath?.let {
                                getOrSignUrl(AVATARS_BUCKET, it)
                            },
                        )
                    },
                )
            }
            AppResult.Success(domainCircles)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun refreshCircleDetail(circleId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val client = clientProvider.requireClient()
            val circleRows = client.postgrest
                .from("circles")
                .select { filter { eq("id", circleId) } }
                .decodeList<CircleRowDto>()

            val circleDto = circleRows.firstOrNull()
            if (circleDto == null) {
                // Membership revoked or Circle deleted — purge stale cache immediately (Requirement B).
                cachedCircleDao.deleteCircleCascade(circleId)
                return AppResult.Failure(AppError.CircleUnavailable)
            }

            val memberDtos = client.postgrest
                .rpc(
                    function = "get_circle_members_with_profiles",
                    parameters = buildJsonObject { put("p_circle_id", circleId) },
                )
                .decodeList<CircleMemberWithProfileDto>()

            if (memberDtos.isEmpty()) {
                cachedCircleDao.deleteCircleCascade(circleId)
                return AppResult.Failure(AppError.CircleUnavailable)
            }

            val activityDtos = client.postgrest
                .from("circle_activities")
                .select {
                    filter { eq("circle_id", circleId) }
                    order(column = "created_at", order = Order.DESCENDING)
                    order(column = "id", order = Order.DESCENDING)
                    limit(DEFAULT_ACTIVITY_PAGE_SIZE.toLong())
                }
                .decodeList<CircleActivityDto>()

            val nowMs = clock.millis()
            val existingRole = cachedCircleDao.getCircleById(circleId)?.myRole
                ?: CircleRole.MEMBER.wireValue

            // Refresh summary from memberDtos + circleDto while preserving authoritative role on refreshCircles.
            val currentSummary = client.postgrest
                .rpc("get_my_circles_summary")
                .decodeList<MyCircleSummaryDto>()
                .firstOrNull { it.id == circleId }

            val myRole = currentSummary?.myRole ?: existingRole
            val previewList = memberDtos.take(4).map {
                CirclePreviewMemberDto(
                    userId = it.userId,
                    displayName = it.displayName,
                    avatarPath = it.avatarPath,
                )
            }

            cachedCircleDao.upsertCircle(
                CachedCircleEntity(
                    id = circleDto.id,
                    name = circleDto.name,
                    description = circleDto.description,
                    imagePath = circleDto.imagePath,
                    ownerUserId = circleDto.ownerUserId,
                    myRole = myRole,
                    memberCount = memberDtos.size,
                    previewMembersJson = json.encodeToString(previewList),
                    latestActivityType = activityDtos.firstOrNull()?.eventType,
                    latestActivityAt = activityDtos.firstOrNull()?.createdAt,
                    createdAt = circleDto.createdAt,
                    updatedAt = circleDto.updatedAt,
                    syncedAtEpochMs = nowMs,
                ),
            )
            cachedCircleDao.replaceCircleMembers(
                circleId = circleId,
                members = memberDtos.map { dto ->
                    CachedCircleMemberEntity(
                        circleId = dto.circleId,
                        userId = dto.userId,
                        role = dto.role,
                        joinedAt = dto.joinedAt,
                        username = dto.username,
                        displayName = dto.displayName,
                        bio = dto.bio,
                        avatarPath = dto.avatarPath,
                        syncedAtEpochMs = nowMs,
                    )
                },
            )
            cachedCircleDao.replaceCircleActivities(
                circleId = circleId,
                activities = activityDtos.map { it.toEntity() },
            )

            // Pre-warm signed URLs best-effort so images render crisply.
            circleDto.imagePath?.let { getOrSignUrl(CIRCLE_IMAGES_BUCKET, it) }
            memberDtos.forEach { member ->
                member.avatarPath?.let { getOrSignUrl(AVATARS_BUCKET, it) }
            }

            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun loadMoreActivities(
        circleId: String,
        beforeCreatedAt: String,
        beforeId: String,
        pageSize: Int,
    ): AppResult<Boolean> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val dtos = clientProvider.requireClient().postgrest
                .from("circle_activities")
                .select {
                    filter {
                        eq("circle_id", circleId)
                        lt("created_at", beforeCreatedAt)
                    }
                    order(column = "created_at", order = Order.DESCENDING)
                    order(column = "id", order = Order.DESCENDING)
                    limit(pageSize.toLong())
                }
                .decodeList<CircleActivityDto>()
                .filterNot { it.createdAt == beforeCreatedAt && it.id == beforeId }

            if (dtos.isNotEmpty()) {
                cachedCircleDao.upsertActivities(dtos.map { it.toEntity() })
            }
            AppResult.Success(dtos.size >= pageSize)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun createCircle(
        name: String,
        description: String?,
        idempotencyKey: String,
    ): AppResult<Circle> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circles",
                body = CreateCircleRequestDto(
                    name = name.trim(),
                    description = description?.trim()?.ifEmpty { null },
                    idempotencyKey = idempotencyKey,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val dto = json.decodeFromString<CircleResponseEnvelopeDto>(response.bodyAsText()).circle
            refreshCircleDetail(dto.id)
            val cached = cachedCircleDao.getCircleById(dto.id)?.toDomain()
            AppResult.Success(
                cached ?: Circle(
                    id = dto.id,
                    name = dto.name,
                    description = dto.description,
                    imagePath = dto.imagePath,
                    ownerUserId = dto.ownerUserId,
                    myRole = CircleRole.OWNER,
                    memberCount = 1,
                    createdAt = dto.createdAt,
                    updatedAt = dto.updatedAt,
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun updateCircle(
        circleId: String,
        name: String,
        description: String?,
        expectedUpdatedAt: String?,
    ): AppResult<Circle> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke("circles") {
                method = HttpMethod.Patch
                contentType(ContentType.Application.Json)
                setBody(
                    UpdateCircleRequestDto(
                        circleId = circleId,
                        name = name.trim(),
                        description = description?.trim()?.ifEmpty { null },
                        expectedUpdatedAt = expectedUpdatedAt,
                    ),
                )
            }
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val dto = json.decodeFromString<CircleResponseEnvelopeDto>(response.bodyAsText()).circle
            refreshCircleDetail(circleId)
            val cached = cachedCircleDao.getCircleById(circleId)?.toDomain()
            AppResult.Success(
                cached ?: Circle(
                    id = dto.id,
                    name = dto.name,
                    description = dto.description,
                    imagePath = dto.imagePath,
                    ownerUserId = dto.ownerUserId,
                    myRole = CircleRole.ADMIN,
                    memberCount = 1,
                    createdAt = dto.createdAt,
                    updatedAt = dto.updatedAt,
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun deleteCircle(circleId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circles?circle_id=$circleId",
            ) {
                method = HttpMethod.Delete
                contentType(ContentType.Application.Json)
            }
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            cachedCircleDao.deleteCircleCascade(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun uploadCircleImage(circleId: String, imageUri: Uri): AppResult<String?> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val bytesResult = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(imageUri)?.use { input ->
                    val maxBytes = appConfig.maxCircleImageUploadBytes.toInt()
                    val output = ByteArrayOutputStream()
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
            val payload = bytesResult.first
                ?: return AppResult.Failure(bytesResult.second ?: AppError.InvalidImageFormat)

            val mimeType = context.contentResolver.getType(imageUri)
                ?.takeIf { it in appConfig.allowedAvatarMimeTypes }
                ?: "application/octet-stream"

            val response = clientProvider.requireClient().functions.invoke(
                function = "upload-circle-image?circle_id=$circleId",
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
            val parsed = json.decodeFromString<UploadCircleImageResponseDto>(response.bodyAsText())
            val signedUrl = parsed.signedUrl?.let(clientProvider::normalizeSignedUrlForClient)
            if (parsed.imagePath != null && signedUrl != null) {
                signedUrlCache["$CIRCLE_IMAGES_BUCKET:${parsed.imagePath}"] =
                    CachedSignedUrl(signedUrl, clock.millis() + SIGNED_URL_CACHE_TTL_MS)
            }
            refreshCircleDetail(circleId)
            AppResult.Success(signedUrl)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun removeCircleImage(circleId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "upload-circle-image?circle_id=$circleId",
            ) {
                method = HttpMethod.Delete
                contentType(ContentType.Application.Json)
            }
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            refreshCircleDetail(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun fetchCircleInvites(circleId: String): AppResult<List<CircleInvite>> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            // Explicit column projection excludes token_hash (not granted to authenticated role).
            val dtos = clientProvider.requireClient().postgrest
                .from("circle_invites")
                .select(
                    columns = io.github.jan.supabase.postgrest.query.Columns.list(
                        "id",
                        "circle_id",
                        "created_by",
                        "expires_at",
                        "max_uses",
                        "uses_count",
                        "status",
                        "revoked_at",
                        "created_at",
                    ),
                ) {
                    filter { eq("circle_id", circleId) }
                    order(column = "created_at", order = Order.DESCENDING)
                }
                .decodeList<CircleInviteDto>()
            AppResult.Success(dtos.map { it.toDomain() })
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun createInvite(
        circleId: String,
        expiryDays: Int,
        maxUses: Int,
        revokeExisting: Boolean,
    ): AppResult<CreatedCircleInvite> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-invites",
                body = CreateInviteRequestDto(
                    action = "create",
                    circleId = circleId,
                    expiryDays = expiryDays,
                    maxUses = maxUses,
                    revokeExisting = revokeExisting,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val parsed = json.decodeFromString<CreateInviteResponseDto>(response.bodyAsText())
            AppResult.Success(
                CreatedCircleInvite(
                    invite = parsed.invite.toDomain(),
                    rawToken = parsed.rawToken,
                    inviteUrl = parsed.inviteUrl,
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun revokeInvite(circleId: String, inviteId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-invites",
                body = RevokeInviteRequestDto(
                    action = "revoke",
                    circleId = circleId,
                    inviteId = inviteId,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun previewInvite(token: String): AppResult<CircleInvitePreview> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-invites",
                body = TokenInviteRequestDto(action = "preview", token = token.trim()),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val parsed = json.decodeFromString<InvitePreviewResponseDto>(response.bodyAsText())
            AppResult.Success(
                CircleInvitePreview(
                    circleName = parsed.circleName,
                    memberCount = parsed.memberCount,
                    expiresAt = parsed.expiresAt,
                    alreadyMember = parsed.alreadyMember,
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun acceptInvite(token: String): AppResult<JoinCircleOutcome> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-invites",
                body = TokenInviteRequestDto(action = "accept", token = token.trim()),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            val parsed = json.decodeFromString<AcceptInviteResponseDto>(response.bodyAsText())
            refreshCircleDetail(parsed.circleId)
            AppResult.Success(
                JoinCircleOutcome(circleId = parsed.circleId, circleName = parsed.circleName),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun updateMemberRole(
        circleId: String,
        targetUserId: String,
        newRole: CircleRole,
    ): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-members",
                body = UpdateMemberRoleRequestDto(
                    action = "update_role",
                    circleId = circleId,
                    targetUserId = targetUserId,
                    role = newRole.wireValue,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            refreshCircleDetail(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun transferOwnership(
        circleId: String,
        newOwnerId: String,
    ): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-members",
                body = TransferOwnershipRequestDto(
                    action = "transfer_ownership",
                    circleId = circleId,
                    newOwnerId = newOwnerId,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            refreshCircleDetail(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun removeMember(circleId: String, targetUserId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-members",
                body = RemoveOrLeaveMemberRequestDto(
                    action = "remove_member",
                    circleId = circleId,
                    targetUserId = targetUserId,
                ),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            refreshCircleDetail(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun leaveCircle(circleId: String): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val response = clientProvider.requireClient().functions.invoke(
                function = "circle-members",
                body = RemoveOrLeaveMemberRequestDto(action = "leave", circleId = circleId),
            )
            if (!response.status.isSuccess()) {
                return AppResult.Failure(
                    ApiErrorMapper.mapEdgeErrorBody(response.status.value, response.bodyAsText()),
                )
            }
            cachedCircleDao.deleteCircleCascade(circleId)
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override fun clearMemoryCaches() {
        signedUrlCache.clear()
    }

    private suspend fun getOrSignUrl(bucket: String, path: String): String? {
        val cacheKey = "$bucket:$path"
        val nowMs = clock.millis()
        signedUrlCache[cacheKey]?.let { entry ->
            if (nowMs < entry.expiresAtEpochMs) {
                return entry.url
            }
        }
        val client = clientProvider.clientOrNull() ?: return null
        return runCatching {
            val raw = client.storage.from(bucket).createSignedUrl(path = path, expiresIn = 1.hours)
            val normalized = clientProvider.normalizeSignedUrlForClient(raw)
            signedUrlCache[cacheKey] = CachedSignedUrl(normalized, nowMs + SIGNED_URL_CACHE_TTL_MS)
            normalized
        }.getOrNull()
    }

    private fun CachedCircleEntity.toDomain(signedImageUrl: String? = null): Circle {
        val previews = runCatching {
            json.decodeFromString<List<CirclePreviewMemberDto>>(previewMembersJson)
        }.getOrDefault(emptyList()).map { dto ->
            val cachedUrl = dto.avatarPath?.let { path ->
                signedUrlCache["$AVATARS_BUCKET:$path"]
                    ?.takeIf { clock.millis() < it.expiresAtEpochMs }?.url
            }
            CircleMemberPreview(
                userId = dto.userId,
                displayName = dto.displayName,
                avatarPath = dto.avatarPath,
                avatarSignedUrl = cachedUrl,
            )
        }
        val resolvedImage = signedImageUrl ?: imagePath?.let { path ->
            signedUrlCache["$CIRCLE_IMAGES_BUCKET:$path"]
                ?.takeIf { clock.millis() < it.expiresAtEpochMs }?.url
        }
        return Circle(
            id = id,
            name = name,
            description = description,
            imagePath = imagePath,
            imageSignedUrl = resolvedImage,
            ownerUserId = ownerUserId,
            myRole = CircleRole.fromWire(myRole),
            memberCount = memberCount,
            previewMembers = previews,
            latestActivityType = latestActivityType?.let(CircleActivityType::fromWire),
            latestActivityAt = latestActivityAt,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun CachedCircleMemberEntity.toDomain(): CircleMember {
        val cachedUrl = avatarPath?.let { path ->
            signedUrlCache["$AVATARS_BUCKET:$path"]
                ?.takeIf { clock.millis() < it.expiresAtEpochMs }?.url
        }
        return CircleMember(
            circleId = circleId,
            userId = userId,
            role = CircleRole.fromWire(role),
            joinedAt = joinedAt,
            username = username,
            displayName = displayName,
            bio = bio,
            avatarPath = avatarPath,
            avatarSignedUrl = cachedUrl,
        )
    }

    private fun CachedCircleActivityEntity.toDomain() = CircleActivity(
        id = id,
        circleId = circleId,
        actorUserId = actorUserId,
        targetUserId = targetUserId,
        eventType = CircleActivityType.fromWire(eventType),
        summaryJson = summaryJson,
        createdAt = createdAt,
    )

    private fun CircleActivityDto.toEntity() = CachedCircleActivityEntity(
        id = id,
        circleId = circleId,
        actorUserId = actorUserId,
        targetUserId = targetUserId,
        eventType = eventType,
        summaryJson = summary?.toString() ?: "{}",
        createdAt = createdAt,
    )

    private fun CircleInviteDto.toDomain() = CircleInvite(
        id = id,
        circleId = circleId,
        createdBy = createdBy,
        expiresAt = expiresAt,
        maxUses = maxUses,
        usesCount = usesCount,
        status = status,
        revokedAt = revokedAt,
        createdAt = createdAt,
    )

    companion object {
        const val CIRCLE_IMAGES_BUCKET = "circle-images"
        const val AVATARS_BUCKET = "profile-avatars"
        const val DEFAULT_ACTIVITY_PAGE_SIZE = 20
        private const val SIGNED_URL_CACHE_TTL_MS = 45L * 60L * 1000L
    }
}

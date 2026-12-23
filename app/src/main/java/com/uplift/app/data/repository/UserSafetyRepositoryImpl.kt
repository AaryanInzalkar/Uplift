package com.uplift.app.data.repository

import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.data.remote.dto.UserBlockDto
import com.uplift.app.data.remote.dto.UserMuteDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.MemberRelationshipState
import com.uplift.app.domain.repository.UserSafetyRepository
import io.github.jan.supabase.postgrest.postgrest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UserSafetyRepositoryImpl @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
) : UserSafetyRepository {

    override suspend fun getRelationshipState(
        currentUserId: String,
        targetUserId: String,
    ): AppResult<MemberRelationshipState> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val postgrest = clientProvider.requireClient().postgrest
            val mutes = postgrest.from("user_mutes")
                .select {
                    filter {
                        eq("muter_user_id", currentUserId)
                        eq("muted_user_id", targetUserId)
                    }
                }
                .decodeList<UserMuteDto>()

            val blocks = postgrest.from("user_blocks")
                .select {
                    filter {
                        eq("blocker_user_id", currentUserId)
                        eq("blocked_user_id", targetUserId)
                    }
                }
                .decodeList<UserBlockDto>()

            AppResult.Success(
                MemberRelationshipState(
                    isMuted = mutes.isNotEmpty(),
                    isBlocked = blocks.isNotEmpty(),
                ),
            )
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun setMuted(
        currentUserId: String,
        targetUserId: String,
        muted: Boolean,
    ): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val postgrest = clientProvider.requireClient().postgrest
            if (muted) {
                postgrest.from("user_mutes").upsert(
                    UserMuteDto(muterUserId = currentUserId, mutedUserId = targetUserId),
                )
            } else {
                postgrest.from("user_mutes").delete {
                    filter {
                        eq("muter_user_id", currentUserId)
                        eq("muted_user_id", targetUserId)
                    }
                }
            }
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun setBlocked(
        currentUserId: String,
        targetUserId: String,
        blocked: Boolean,
    ): AppResult<Unit> {
        if (!clientProvider.isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val postgrest = clientProvider.requireClient().postgrest
            if (blocked) {
                postgrest.from("user_blocks").upsert(
                    UserBlockDto(blockerUserId = currentUserId, blockedUserId = targetUserId),
                )
            } else {
                postgrest.from("user_blocks").delete {
                    filter {
                        eq("blocker_user_id", currentUserId)
                        eq("blocked_user_id", targetUserId)
                    }
                }
            }
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }
}

package com.uplift.app.domain.repository

import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.MemberRelationshipState

/**
 * Manages the caller's own `user_mutes` and `user_blocks` rows under Stage 3 RLS.
 */
interface UserSafetyRepository {
    suspend fun getRelationshipState(currentUserId: String, targetUserId: String): AppResult<MemberRelationshipState>
    suspend fun setMuted(currentUserId: String, targetUserId: String, muted: Boolean): AppResult<Unit>
    suspend fun setBlocked(currentUserId: String, targetUserId: String, blocked: Boolean): AppResult<Unit>
}

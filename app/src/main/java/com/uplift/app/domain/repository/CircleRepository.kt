package com.uplift.app.domain.repository

import android.net.Uri
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleActivity
import com.uplift.app.domain.model.CircleInvite
import com.uplift.app.domain.model.CircleInvitePreview
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.model.CreatedCircleInvite
import com.uplift.app.domain.model.JoinCircleOutcome
import kotlinx.coroutines.flow.Flow

interface CircleRepository {

    fun observeCircles(): Flow<List<Circle>>
    fun observeCircle(circleId: String): Flow<Circle?>
    fun observeCircleMembers(circleId: String): Flow<List<CircleMember>>
    fun observeCircleActivities(circleId: String): Flow<List<CircleActivity>>

    /** Authoritative backend sync with Room set-difference purge (Requirement B). */
    suspend fun refreshCircles(): AppResult<List<Circle>>

    /** Authoritative detail/member/activity sync; purges stale Circle if membership was revoked. */
    suspend fun refreshCircleDetail(circleId: String): AppResult<Unit>

    suspend fun loadMoreActivities(
        circleId: String,
        beforeCreatedAt: String,
        beforeId: String,
        pageSize: Int = 20,
    ): AppResult<Boolean>

    suspend fun createCircle(
        name: String,
        description: String?,
        idempotencyKey: String,
    ): AppResult<Circle>

    suspend fun updateCircle(
        circleId: String,
        name: String,
        description: String?,
        expectedUpdatedAt: String?,
    ): AppResult<Circle>

    suspend fun deleteCircle(circleId: String): AppResult<Unit>

    suspend fun uploadCircleImage(circleId: String, imageUri: Uri): AppResult<String?>

    suspend fun removeCircleImage(circleId: String): AppResult<Unit>

    suspend fun fetchCircleInvites(circleId: String): AppResult<List<CircleInvite>>

    suspend fun createInvite(
        circleId: String,
        expiryDays: Int,
        maxUses: Int,
        revokeExisting: Boolean = false,
    ): AppResult<CreatedCircleInvite>

    suspend fun revokeInvite(circleId: String, inviteId: String): AppResult<Unit>

    suspend fun previewInvite(token: String): AppResult<CircleInvitePreview>

    suspend fun acceptInvite(token: String): AppResult<JoinCircleOutcome>

    suspend fun updateMemberRole(
        circleId: String,
        targetUserId: String,
        newRole: CircleRole,
    ): AppResult<Unit>

    suspend fun transferOwnership(
        circleId: String,
        newOwnerId: String,
    ): AppResult<Unit>

    suspend fun removeMember(
        circleId: String,
        targetUserId: String,
    ): AppResult<Unit>

    suspend fun leaveCircle(circleId: String): AppResult<Unit>

    /** Clears in-memory signed URL cache (called on logout/account switch). */
    fun clearMemoryCaches()
}

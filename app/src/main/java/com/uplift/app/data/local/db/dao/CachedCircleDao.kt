package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.uplift.app.data.local.db.entity.CachedCircleActivityEntity
import com.uplift.app.data.local.db.entity.CachedCircleEntity
import com.uplift.app.data.local.db.entity.CachedCircleMemberEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CachedCircleDao {

    @Query("SELECT * FROM cached_circles ORDER BY COALESCE(latest_activity_at, updated_at) DESC, id DESC")
    fun observeCircles(): Flow<List<CachedCircleEntity>>

    @Query("SELECT * FROM cached_circles WHERE id = :circleId LIMIT 1")
    fun observeCircle(circleId: String): Flow<CachedCircleEntity?>

    @Query("SELECT * FROM cached_circles WHERE id = :circleId LIMIT 1")
    suspend fun getCircleById(circleId: String): CachedCircleEntity?

    @Query(
        """
        SELECT * FROM cached_circle_members
        WHERE circle_id = :circleId
        ORDER BY CASE role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END ASC, joined_at ASC
        """,
    )
    fun observeMembers(circleId: String): Flow<List<CachedCircleMemberEntity>>

    @Query(
        """
        SELECT * FROM cached_circle_activities
        WHERE circle_id = :circleId
        ORDER BY created_at DESC, id DESC
        """,
    )
    fun observeActivities(circleId: String): Flow<List<CachedCircleActivityEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCircles(circles: List<CachedCircleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCircle(circle: CachedCircleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMembers(members: List<CachedCircleMemberEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertActivities(activities: List<CachedCircleActivityEntity>)

    @Query("DELETE FROM cached_circles WHERE id NOT IN (:activeIds)")
    suspend fun deleteCirclesNotIn(activeIds: List<String>)

    @Query("DELETE FROM cached_circle_members WHERE circle_id NOT IN (:activeIds)")
    suspend fun deleteMembersForCirclesNotIn(activeIds: List<String>)

    @Query("DELETE FROM cached_circle_activities WHERE circle_id NOT IN (:activeIds)")
    suspend fun deleteActivitiesForCirclesNotIn(activeIds: List<String>)

    @Query("DELETE FROM cached_circles WHERE id = :circleId")
    suspend fun deleteCircle(circleId: String)

    @Query("DELETE FROM cached_circle_members WHERE circle_id = :circleId")
    suspend fun deleteMembersForCircle(circleId: String)

    @Query("DELETE FROM cached_circle_activities WHERE circle_id = :circleId")
    suspend fun deleteActivitiesForCircle(circleId: String)

    @Query("DELETE FROM cached_circles")
    suspend fun clearAllCircles()

    @Query("DELETE FROM cached_circle_members")
    suspend fun clearAllMembers()

    @Query("DELETE FROM cached_circle_activities")
    suspend fun clearAllActivities()

    @Query("SELECT COUNT(*) FROM cached_circles")
    suspend fun countAllCircles(): Int

    @Query("SELECT COUNT(*) FROM cached_circle_members")
    suspend fun countAllMembers(): Int

    @Query("SELECT COUNT(*) FROM cached_circle_activities")
    suspend fun countAllActivities(): Int

    /**
     * Authoritative set-difference reconciliation (Requirement B):
     * purges any Circles (and dependent members/activities) the user is no longer part of,
     * even if a Realtime DELETE event was missed.
     */
    @Transaction
    suspend fun replaceAllCircles(serverCircles: List<CachedCircleEntity>) {
        if (serverCircles.isEmpty()) {
            clearAllCircles()
            clearAllMembers()
            clearAllActivities()
            return
        }
        val activeIds = serverCircles.map { it.id }
        deleteCirclesNotIn(activeIds)
        deleteMembersForCirclesNotIn(activeIds)
        deleteActivitiesForCirclesNotIn(activeIds)
        upsertCircles(serverCircles)
    }

    @Transaction
    suspend fun replaceCircleMembers(circleId: String, members: List<CachedCircleMemberEntity>) {
        deleteMembersForCircle(circleId)
        if (members.isNotEmpty()) {
            upsertMembers(members)
        }
    }

    @Transaction
    suspend fun replaceCircleActivities(circleId: String, activities: List<CachedCircleActivityEntity>) {
        deleteActivitiesForCircle(circleId)
        if (activities.isNotEmpty()) {
            upsertActivities(activities)
        }
    }

    @Transaction
    suspend fun deleteCircleCascade(circleId: String) {
        deleteCircle(circleId)
        deleteMembersForCircle(circleId)
        deleteActivitiesForCircle(circleId)
    }
}

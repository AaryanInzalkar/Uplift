package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SenderRemoteAlarmDao {

    // --- Durable sender refresh generation ledger ---

    @Query("SELECT * FROM sender_refresh_state WHERE owner_user_id = :ownerUserId LIMIT 1")
    suspend fun getRefreshState(ownerUserId: String): SenderRefreshStateEntity?

    @Query("SELECT * FROM sender_refresh_state WHERE owner_user_id = :ownerUserId LIMIT 1")
    fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshStateEntity?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRefreshStateIgnore(entity: SenderRefreshStateEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRefreshState(entity: SenderRefreshStateEntity)

    /**
     * Atomically advances `completed_generation` and its snapshot metadata ONLY when
     * `generation_epoch` matches [expectedEpoch], `completed_generation < :completedGeneration`,
     * AND `:completedGeneration <= requested_generation`, preventing old-epoch clobbering,
     * out-of-order lower-generation metadata overwrites, and unrequested future acknowledgements.
     */
    @Query(
        """
        UPDATE sender_refresh_state
        SET completed_generation = :completedGeneration,
            last_base_xmin = :baseXmin,
            last_p1_end_xmax = :p1EndXmax,
            last_window_upper_xid = :windowUpperXid,
            last_completed_at_epoch_ms = :completedAtEpochMs,
            updated_at_epoch_ms = :completedAtEpochMs
        WHERE owner_user_id = :ownerUserId
          AND generation_epoch = :expectedEpoch
          AND completed_generation < :completedGeneration
          AND :completedGeneration <= requested_generation
        """,
    )
    suspend fun acknowledgeCompletedGeneration(
        ownerUserId: String,
        expectedEpoch: Long,
        completedGeneration: Long,
        baseXmin: String,
        p1EndXmax: String,
        windowUpperXid: String,
        completedAtEpochMs: Long,
    ): Int

    @Query("SELECT COUNT(*) FROM sender_refresh_state")
    suspend fun countAllRefreshStates(): Int

    // --- Cached sent remote alarms (strictly isolated from local_alarms) ---

    @Query(
        """
        SELECT * FROM cached_sent_remote_alarms
        WHERE owner_user_id = :ownerUserId
        ORDER BY created_at_epoch_ms DESC, alarm_id DESC
        """,
    )
    fun observeSentAlarms(ownerUserId: String): Flow<List<CachedSentRemoteAlarmEntity>>

    @Query("SELECT * FROM cached_sent_remote_alarms WHERE owner_user_id = :ownerUserId")
    suspend fun getSentAlarmsForUser(ownerUserId: String): List<CachedSentRemoteAlarmEntity>

    @Query(
        """
        SELECT * FROM cached_sent_remote_alarms
        WHERE owner_user_id = :ownerUserId
          AND alarm_id = :alarmId
        LIMIT 1
        """,
    )
    suspend fun getSentAlarm(
        ownerUserId: String,
        alarmId: String,
    ): CachedSentRemoteAlarmEntity?

    @Query("SELECT alarm_id FROM cached_sent_remote_alarms WHERE owner_user_id = :ownerUserId")
    suspend fun getSentAlarmIdsForUser(ownerUserId: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSentAlarms(entities: List<CachedSentRemoteAlarmEntity>)

    @Query(
        """
        DELETE FROM cached_sent_remote_alarms
        WHERE owner_user_id = :ownerUserId
          AND alarm_id IN (:alarmIds)
        """,
    )
    suspend fun deleteSentAlarmsByIds(
        ownerUserId: String,
        alarmIds: List<String>,
    ): Int

    @Query("DELETE FROM cached_sent_remote_alarms WHERE owner_user_id = :ownerUserId")
    suspend fun deleteAllSentAlarmsForUser(ownerUserId: String): Int

    @Query("SELECT COUNT(*) FROM cached_sent_remote_alarms")
    suspend fun countAllSentAlarms(): Int
}

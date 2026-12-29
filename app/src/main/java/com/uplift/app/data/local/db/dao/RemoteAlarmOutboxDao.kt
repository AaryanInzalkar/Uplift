package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity

@Dao
interface RemoteAlarmOutboxDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: RemoteAlarmOutboxEntity): Long

    @Query(
        """
        SELECT * FROM remote_alarm_outbox
        WHERE owner_user_id = :ownerUserId
          AND dedup_key = :dedupKey
        LIMIT 1
        """,
    )
    suspend fun getByDedupKey(ownerUserId: String, dedupKey: String): RemoteAlarmOutboxEntity?

    @Query(
        """
        SELECT * FROM remote_alarm_outbox
        WHERE alarm_id = :alarmId
        ORDER BY created_at_epoch_ms ASC
        """,
    )
    suspend fun getByAlarmId(alarmId: String): List<RemoteAlarmOutboxEntity>

    @Query(
        """
        SELECT * FROM remote_alarm_outbox
        WHERE owner_user_id = :ownerUserId
          AND status = 'PENDING'
          AND next_attempt_at_epoch_ms <= :nowEpochMs
        ORDER BY next_attempt_at_epoch_ms ASC, created_at_epoch_ms ASC
        LIMIT :limit
        """,
    )
    suspend fun getDueItems(
        ownerUserId: String,
        nowEpochMs: Long,
        limit: Int = 50,
    ): List<RemoteAlarmOutboxEntity>

    @Query(
        """
        UPDATE remote_alarm_outbox
        SET status = :status,
            attempt_count = :attemptCount,
            next_attempt_at_epoch_ms = :nextAttemptAtEpochMs,
            last_error_code = :lastErrorCode,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id = :id
        """,
    )
    suspend fun updateAttemptState(
        id: String,
        status: String,
        attemptCount: Int,
        nextAttemptAtEpochMs: Long,
        lastErrorCode: String?,
        updatedAtEpochMs: Long,
    )

    @Query("DELETE FROM remote_alarm_outbox WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM remote_alarm_outbox WHERE alarm_id = :alarmId")
    suspend fun deleteByAlarmId(alarmId: String)

    @Query("SELECT COUNT(*) FROM remote_alarm_outbox")
    suspend fun countAll(): Int

    @Query(
        """
        UPDATE remote_alarm_outbox
        SET status = 'PENDING',
            updated_at_epoch_ms = :nowEpochMs
        WHERE owner_user_id = :ownerUserId
          AND status = 'IN_FLIGHT'
        """,
    )
    suspend fun resetAllInFlightToPending(
        ownerUserId: String,
        nowEpochMs: Long,
    ): Int

    @Query(
        """
        DELETE FROM remote_alarm_outbox
        WHERE alarm_id = :alarmId
          AND action_type IN (:actionTypes)
        """,
    )
    suspend fun deleteByAlarmIdAndActions(
        alarmId: String,
        actionTypes: List<String>,
    ): Int

    @Query(
        """
        SELECT MIN(next_attempt_at_epoch_ms) FROM remote_alarm_outbox
        WHERE owner_user_id = :ownerUserId
          AND status = 'PENDING'
        """,
    )
    suspend fun getNextPendingAttemptEpochMs(ownerUserId: String): Long?

    @Query(
        """
        SELECT COUNT(*) FROM remote_alarm_outbox
        WHERE owner_user_id = :ownerUserId
          AND status = 'PENDING'
        """,
    )
    suspend fun countPendingForUser(ownerUserId: String): Int

    @Query(
        """
        DELETE FROM remote_alarm_outbox
        WHERE alarm_id = :alarmId
          AND status = 'TERMINAL_FAILED'
          AND action_type IN (:actionTypes)
        """,
    )
    suspend fun deleteTerminalFailedByAlarmIdAndActions(
        alarmId: String,
        actionTypes: List<String>,
    ): Int
}

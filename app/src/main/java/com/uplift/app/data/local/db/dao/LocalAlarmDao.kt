package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalAlarmDao {

    @Query(
        """
        SELECT * FROM local_alarms
        WHERE owner_user_id = :ownerUserId
        ORDER BY enabled DESC, COALESCE(next_trigger_at_epoch_ms, 9223372036854775807) ASC, created_at_epoch_ms DESC
        """,
    )
    fun observeAlarms(ownerUserId: String): Flow<List<LocalAlarmEntity>>

    @Query(
        """
        SELECT * FROM local_alarms
        WHERE owner_user_id = :ownerUserId
          AND enabled = 1
          AND next_trigger_at_epoch_ms IS NOT NULL
        ORDER BY next_trigger_at_epoch_ms ASC
        LIMIT 1
        """,
    )
    fun observeNextUpcomingAlarm(ownerUserId: String): Flow<LocalAlarmEntity?>

    @Query("SELECT * FROM local_alarms WHERE id = :alarmId LIMIT 1")
    fun observeAlarm(alarmId: String): Flow<LocalAlarmEntity?>

    @Query("SELECT * FROM local_alarms WHERE id = :alarmId LIMIT 1")
    suspend fun getAlarm(alarmId: String): LocalAlarmEntity?

    @Query("SELECT * FROM local_alarms WHERE owner_user_id = :ownerUserId")
    suspend fun getAlarmsForUser(ownerUserId: String): List<LocalAlarmEntity>

    @Query("SELECT * FROM local_alarms WHERE owner_user_id = :ownerUserId AND enabled = 1")
    suspend fun getEnabledAlarmsForUser(ownerUserId: String): List<LocalAlarmEntity>

    @Query("SELECT * FROM local_alarms")
    suspend fun getAllAlarms(): List<LocalAlarmEntity>

    @Query("SELECT COUNT(*) FROM local_alarms WHERE owner_user_id = :ownerUserId")
    suspend fun countAlarmsForUser(ownerUserId: String): Int

    @Query("SELECT COALESCE(MAX(alarm_request_code), 0) + 1 FROM local_alarms")
    suspend fun nextRequestCode(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlarm(entity: LocalAlarmEntity)

    @Query("DELETE FROM local_alarms WHERE id = :alarmId")
    suspend fun deleteAlarmById(alarmId: String)

    @Query("SELECT COUNT(*) FROM local_alarms")
    suspend fun countAllAlarms(): Int

    // --- Alarm occurrence instances ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInstance(entity: AlarmInstanceEntity)

    @Query("SELECT * FROM alarm_instances WHERE id = :instanceId LIMIT 1")
    suspend fun getInstance(instanceId: String): AlarmInstanceEntity?

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE alarm_id = :alarmId
        ORDER BY created_at_epoch_ms DESC
        LIMIT 1
        """,
    )
    fun observeLatestInstance(alarmId: String): Flow<AlarmInstanceEntity?>

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE alarm_id = :alarmId
        ORDER BY created_at_epoch_ms DESC
        LIMIT 20
        """,
    )
    fun observeInstances(alarmId: String): Flow<List<AlarmInstanceEntity>>

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE owner_user_id = :ownerUserId AND state = 'RINGING'
        ORDER BY triggered_at_epoch_ms DESC
        LIMIT 1
        """,
    )
    fun observeActiveRingingInstance(ownerUserId: String): Flow<AlarmInstanceEntity?>

    @Query("SELECT * FROM alarm_instances WHERE state = 'RINGING' ORDER BY triggered_at_epoch_ms DESC")
    suspend fun getAllRingingInstances(): List<AlarmInstanceEntity>

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE owner_user_id = :ownerUserId
          AND state = 'UNCONFIRMED'
          AND confirmation_deadline_epoch_ms IS NOT NULL
          AND confirmation_deadline_epoch_ms >= :nowEpochMs
        ORDER BY stopped_at_epoch_ms DESC
        LIMIT 1
        """,
    )
    fun observeOpenConfirmationInstance(
        ownerUserId: String,
        nowEpochMs: Long,
    ): Flow<AlarmInstanceEntity?>

    @Query("SELECT COUNT(*) FROM alarm_instances")
    suspend fun countAllInstances(): Int

    // --- Stage 6: Remote alarm & latest-occurrence queries ---

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE alarm_id = :alarmId
        ORDER BY created_at_epoch_ms DESC
        LIMIT 1
        """,
    )
    suspend fun getLatestInstance(alarmId: String): AlarmInstanceEntity?

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE alarm_id = :alarmId
          AND instance_kind = 'PRIMARY'
        ORDER BY created_at_epoch_ms DESC
        LIMIT 1
        """,
    )
    suspend fun getLatestPrimaryInstance(alarmId: String): AlarmInstanceEntity?

    @Query(
        """
        SELECT * FROM local_alarms
        WHERE owner_user_id = :ownerUserId
          AND alarm_type = 'REMOTE'
        """,
    )
    suspend fun getRemoteAlarmsForUser(ownerUserId: String): List<LocalAlarmEntity>

    @Query(
        """
        UPDATE local_alarms
        SET requires_reconcile_before_ring = 1
        WHERE owner_user_id = :ownerUserId
          AND alarm_type = 'REMOTE'
        """,
    )
    suspend fun markAllRemoteAlarmsRequireReconcile(ownerUserId: String): Int

    @Query(
        """
        SELECT la.* FROM local_alarms la
        WHERE la.owner_user_id = :ownerUserId
          AND la.alarm_type = 'REMOTE'
          AND (
              SELECT ai.state FROM alarm_instances ai
              WHERE ai.alarm_id = la.id
              ORDER BY ai.created_at_epoch_ms DESC
              LIMIT 1
          ) = 'SNOOZED'
        """,
    )
    suspend fun getActiveSnoozedRemoteAlarms(ownerUserId: String): List<LocalAlarmEntity>

    @Query(
        """
        SELECT id FROM local_alarms
        WHERE owner_user_id = :ownerUserId
          AND alarm_type = 'REMOTE'
        """,
    )
    suspend fun getRemoteAlarmIdsForUser(ownerUserId: String): List<String>

    @Query(
        """
        SELECT la.id FROM local_alarms la
        WHERE la.owner_user_id = :ownerUserId
          AND la.alarm_type = 'REMOTE'
          AND (
              la.requires_reconcile_before_ring = 1
              OR la.sync_status != 'SYNCED'
              OR la.status NOT IN ('CANCELLED', 'COMPLETED', 'MISSED')
              OR la.server_status IS NULL
              OR la.server_status IN ('pending_device', 'scheduled', 'cancel_requested', 'triggered')
              OR EXISTS (
                  SELECT 1 FROM remote_alarm_outbox ro
                  WHERE ro.alarm_id = la.id
                    AND ro.status IN ('PENDING', 'IN_FLIGHT')
              )
              OR EXISTS (
                  SELECT 1 FROM alarm_instances ai
                  WHERE ai.alarm_id = la.id
                    AND (
                        ai.state IN ('RINGING', 'SNOOZED')
                        OR (ai.state = 'UNCONFIRMED' AND ai.resolution_reason IN ('USER_STOPPED', 'SUPERSEDED'))
                        OR ai.server_sync_state = 'PENDING_SYNC'
                    )
              )
          )
        """,
    )
    suspend fun getReconcilableRemoteAlarmIdsForUser(ownerUserId: String): List<String>

    @Query(
        """
        SELECT * FROM alarm_instances
        WHERE alarm_id = :alarmId
        ORDER BY created_at_epoch_ms DESC
        """,
    )
    suspend fun getInstancesForAlarm(alarmId: String): List<AlarmInstanceEntity>

    @Query(
        """
        SELECT ai.* FROM alarm_instances ai
        INNER JOIN local_alarms la ON la.id = ai.alarm_id
        WHERE la.owner_user_id = :ownerUserId
          AND la.alarm_type = 'REMOTE'
          AND ai.state = 'UNCONFIRMED'
          AND ai.resolution_reason IN ('USER_STOPPED', 'SUPERSEDED')
          AND ai.confirmation_deadline_epoch_ms IS NOT NULL
          AND ai.confirmation_deadline_epoch_ms <= :nowEpochMs
        ORDER BY ai.confirmation_deadline_epoch_ms ASC
        """,
    )
    suspend fun getUnconfirmedUserStoppedRemoteInstances(
        ownerUserId: String,
        nowEpochMs: Long,
    ): List<AlarmInstanceEntity>
}

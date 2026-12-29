package com.uplift.app.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.InstanceServerSyncState
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteAlarmOutboxTransactionTest {

    private lateinit var db: UpliftDatabase
    private lateinit var txRunner: RoomAlarmTransactionRunner

    private val userId = "11111111-1111-4111-8111-111111111111"
    private val alarmId = "55555555-5555-4555-8555-555555555555"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, UpliftDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        txRunner = RoomAlarmTransactionRunner(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun transactionRollback_revertsCoupledAlarmInstanceAndOutboxWrites() = runTest {
        val alarm = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = alarmId,
                ownerUserId = userId,
                alarmRequestCode = 1,
                alarmType = AlarmType.REMOTE,
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-26",
                timezoneId = "UTC",
                schedulingPrecision = SchedulingPrecision.EXACT,
                status = AlarmStatus.SCHEDULED,
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L,
            ),
        )
        val instance = AlarmInstanceEntity(
            id = "inst-1",
            alarmId = alarmId,
            ownerUserId = userId,
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = 1_000L,
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = null,
            resolutionReason = null,
            snoozeCount = 0,
            snoozeUntilEpochMs = null,
            followUpAtEpochMs = null,
            triggeredAtEpochMs = 1_000L,
            autoSilenceAtEpochMs = 900_000L,
            stoppedAtEpochMs = null,
            confirmedAtEpochMs = null,
            confirmationDeadlineEpochMs = null,
            createdAtEpochMs = 1_000L,
            triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )
        val outbox = RemoteAlarmOutboxEntity(
            id = "ob-1",
            ownerUserId = userId,
            alarmId = alarmId,
            dedupKey = "report_triggered:$alarmId:dev-1",
            actionType = RemoteOutboxActionType.REPORT_TRIGGERED.name,
            payloadJson = """{"action":"report_lifecycle"}""",
            status = RemoteOutboxStatus.PENDING.name,
            attemptCount = 0,
            nextAttemptAtEpochMs = 1_000L,
            lastErrorCode = null,
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )

        val failed = runCatching {
            txRunner.runInTransaction {
                db.localAlarmDao().upsertAlarm(alarm)
                db.localAlarmDao().upsertInstance(instance)
                db.remoteAlarmOutboxDao().insertIgnore(outbox)
                throw IllegalStateException("Simulated crash before commit")
            }
        }
        assertTrue(failed.isFailure)
        assertNull(db.localAlarmDao().getAlarm(alarmId))
        assertEquals(0, db.localAlarmDao().countAllInstances())
        assertEquals(0, db.remoteAlarmOutboxDao().countAll())
    }

    @Test
    fun additiveDaoQueries_resetInFlight_dedup_filterByAction_andFindExpiredUserStopped() = runTest {
        val alarm = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = alarmId,
                ownerUserId = userId,
                alarmRequestCode = 2,
                alarmType = AlarmType.REMOTE,
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-26",
                timezoneId = "UTC",
                schedulingPrecision = SchedulingPrecision.EXACT,
                status = AlarmStatus.UNCONFIRMED,
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L,
            ),
        )
        db.localAlarmDao().upsertAlarm(alarm)
        db.localAlarmDao().upsertInstance(
            AlarmInstanceEntity(
                id = "inst-exp",
                alarmId = alarmId,
                ownerUserId = userId,
                instanceKind = AlarmInstanceKind.PRIMARY.name,
                scheduledForEpochMs = 1_000L,
                state = AlarmInstanceState.UNCONFIRMED.name,
                deliveryMode = null,
                resolutionReason = AlarmResolutionReason.USER_STOPPED.name,
                snoozeCount = 0,
                snoozeUntilEpochMs = null,
                followUpAtEpochMs = null,
                triggeredAtEpochMs = 1_000L,
                autoSilenceAtEpochMs = null,
                stoppedAtEpochMs = 2_000L,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = 5_000L,
                createdAtEpochMs = 1_000L,
                triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
            ),
        )

        assertEquals(listOf(alarmId), db.localAlarmDao().getRemoteAlarmIdsForUser(userId))
        assertEquals(1, db.localAlarmDao().getInstancesForAlarm(alarmId).size)
        assertEquals(1, db.localAlarmDao().getUnconfirmedUserStoppedRemoteInstances(userId, 6_000L).size)
        assertEquals(0, db.localAlarmDao().getUnconfirmedUserStoppedRemoteInstances(userId, 4_000L).size)

        val item = RemoteAlarmOutboxEntity(
            id = "ob-inflight",
            ownerUserId = userId,
            alarmId = alarmId,
            dedupKey = "k1",
            actionType = RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
            payloadJson = "{}",
            status = RemoteOutboxStatus.IN_FLIGHT.name,
            attemptCount = 0,
            nextAttemptAtEpochMs = 2_000L,
            lastErrorCode = null,
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        assertTrue(db.remoteAlarmOutboxDao().insertIgnore(item) > 0L)
        assertEquals(-1L, db.remoteAlarmOutboxDao().insertIgnore(item.copy(id = "ob-dup")))
        assertEquals(1, db.remoteAlarmOutboxDao().resetAllInFlightToPending(userId, 3_000L))
        assertEquals(1, db.remoteAlarmOutboxDao().countPendingForUser(userId))
        assertEquals(2_000L, db.remoteAlarmOutboxDao().getNextPendingAttemptEpochMs(userId))
        assertEquals(
            1,
            db.remoteAlarmOutboxDao().deleteByAlarmIdAndActions(
                alarmId,
                listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
            ),
        )
        assertEquals(0, db.remoteAlarmOutboxDao().countPendingForUser(userId))

        // Verify SUPERSEDED + exact deadline boundary (<=) and getReconcilableRemoteAlarmIdsForUser.
        db.localAlarmDao().upsertInstance(
            AlarmInstanceEntity(
                id = "inst-sup",
                alarmId = alarmId,
                ownerUserId = userId,
                instanceKind = AlarmInstanceKind.PRIMARY.name,
                scheduledForEpochMs = 1_000L,
                state = AlarmInstanceState.UNCONFIRMED.name,
                deliveryMode = null,
                resolutionReason = AlarmResolutionReason.SUPERSEDED.name,
                snoozeCount = 0,
                snoozeUntilEpochMs = null,
                followUpAtEpochMs = null,
                triggeredAtEpochMs = 1_000L,
                autoSilenceAtEpochMs = null,
                stoppedAtEpochMs = 2_000L,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = 5_000L,
                createdAtEpochMs = 1_500L,
                triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
            ),
        )
        assertEquals(2, db.localAlarmDao().getUnconfirmedUserStoppedRemoteInstances(userId, 5_000L).size)
        assertEquals(listOf(alarmId), db.localAlarmDao().getReconcilableRemoteAlarmIdsForUser(userId))

        // Verify deleteTerminalFailedByAlarmIdAndActions removes only TERMINAL_FAILED rows.
        val terminalHandshake = item.copy(
            id = "ob-term",
            dedupKey = "k-term",
            actionType = RemoteOutboxActionType.CONFIRM_CANCELLED.name,
            status = RemoteOutboxStatus.TERMINAL_FAILED.name,
        )
        val pendingHandshake = item.copy(
            id = "ob-pend",
            dedupKey = "k-pend",
            actionType = RemoteOutboxActionType.CONFIRM_CANCELLED.name,
            status = RemoteOutboxStatus.PENDING.name,
        )
        db.remoteAlarmOutboxDao().insertIgnore(terminalHandshake)
        db.remoteAlarmOutboxDao().insertIgnore(pendingHandshake)
        assertEquals(
            1,
            db.remoteAlarmOutboxDao().deleteTerminalFailedByAlarmIdAndActions(
                alarmId,
                listOf(RemoteOutboxActionType.CONFIRM_CANCELLED.name),
            ),
        )
        assertEquals(1, db.remoteAlarmOutboxDao().countPendingForUser(userId))

        // Verify foreign key ON DELETE CASCADE cleans alarm_instances when parent alarm is deleted.
        db.localAlarmDao().deleteAlarmById(alarmId)
        assertEquals(0, db.localAlarmDao().countAllInstances())
    }

    @Test
    fun transactionRollback_revertsAlarmUpdateAndReportUnconfirmedOutboxInsert() = runTest {
        val initialAlarm = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = alarmId,
                ownerUserId = userId,
                alarmRequestCode = 3,
                alarmType = AlarmType.REMOTE,
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-26",
                timezoneId = "UTC",
                schedulingPrecision = SchedulingPrecision.EXACT,
                status = AlarmStatus.UNCONFIRMED,
                serverStatus = "triggered",
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L,
            ),
        )
        db.localAlarmDao().upsertAlarm(initialAlarm)
        val failed = runCatching {
            txRunner.runInTransaction {
                db.localAlarmDao().upsertAlarm(initialAlarm.copy(serverStatus = "expired", status = AlarmStatus.MISSED.name))
                db.remoteAlarmOutboxDao().insertIgnore(
                    RemoteAlarmOutboxEntity(
                        id = "ob-unconf",
                        ownerUserId = userId,
                        alarmId = alarmId,
                        dedupKey = "report_unconfirmed:$alarmId:dev-1:window_expired_local",
                        actionType = RemoteOutboxActionType.REPORT_UNCONFIRMED.name,
                        payloadJson = """{"action":"report_lifecycle","unconfirmed_reason":"window_expired_local"}""",
                        status = RemoteOutboxStatus.PENDING.name,
                        attemptCount = 0,
                        nextAttemptAtEpochMs = 2_000L,
                        lastErrorCode = null,
                        createdAtEpochMs = 2_000L,
                        updatedAtEpochMs = 2_000L,
                    ),
                )
                throw IllegalStateException("Simulated rollback after expiry insert")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals("triggered", db.localAlarmDao().getAlarm(alarmId)?.serverStatus)
        assertEquals(AlarmStatus.UNCONFIRMED.name, db.localAlarmDao().getAlarm(alarmId)?.status)
        assertEquals(0, db.remoteAlarmOutboxDao().countAll())
    }

    @Test
    fun getReconcilableRemoteAlarmIdsForUser_includesRecoverableAndExcludesTerminalSyncedAlarms() = runTest {
        val recoverableId = "55555555-5555-4555-8555-555555555501"
        val completedId = "55555555-5555-4555-8555-555555555502"
        val cancelledId = "55555555-5555-4555-8555-555555555503"
        val missedId = "55555555-5555-4555-8555-555555555504"

        fun remoteAlarm(
            id: String,
            reqCode: Int,
            status: AlarmStatus,
            serverStatus: String,
            syncStatus: AlarmSyncStatus = AlarmSyncStatus.SYNCED,
            requiresReconcile: Boolean = false,
            enabled: Boolean = false,
        ) = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = id,
                ownerUserId = userId,
                alarmRequestCode = reqCode,
                alarmType = AlarmType.REMOTE,
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-26",
                timezoneId = "UTC",
                enabled = enabled,
                schedulingPrecision = SchedulingPrecision.EXACT,
                status = status,
                syncStatus = syncStatus,
                serverStatus = serverStatus,
                requiresReconcileBeforeRing = requiresReconcile,
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L,
            ),
        )

        db.localAlarmDao().upsertAlarm(
            remoteAlarm(recoverableId, 11, AlarmStatus.SCHEDULED, "scheduled", enabled = true),
        )
        db.localAlarmDao().upsertAlarm(
            remoteAlarm(completedId, 12, AlarmStatus.COMPLETED, "completed"),
        )
        db.localAlarmDao().upsertAlarm(
            remoteAlarm(cancelledId, 13, AlarmStatus.CANCELLED, "cancelled"),
        )
        db.localAlarmDao().upsertAlarm(
            remoteAlarm(missedId, 14, AlarmStatus.MISSED, "expired"),
        )

        // Seed terminal SYNCED instances on terminal alarms to confirm they do not re-include them.
        listOf(
            completedId to (AlarmInstanceState.CONFIRMED to AlarmResolutionReason.USER_CONFIRMED),
            cancelledId to (AlarmInstanceState.CANCELLED to AlarmResolutionReason.CANCELLED),
            missedId to (AlarmInstanceState.UNCONFIRMED to AlarmResolutionReason.AUTO_SILENCED),
        ).forEachIndexed { idx, (aid, pair) ->
            db.localAlarmDao().upsertInstance(
                AlarmInstanceEntity(
                    id = "inst-term-$idx",
                    alarmId = aid,
                    ownerUserId = userId,
                    instanceKind = AlarmInstanceKind.PRIMARY.name,
                    scheduledForEpochMs = 1_000L,
                    state = pair.first.name,
                    deliveryMode = null,
                    resolutionReason = pair.second.name,
                    snoozeCount = 0,
                    snoozeUntilEpochMs = null,
                    followUpAtEpochMs = null,
                    triggeredAtEpochMs = 1_000L,
                    autoSilenceAtEpochMs = null,
                    stoppedAtEpochMs = 2_000L,
                    confirmedAtEpochMs = if (pair.first == AlarmInstanceState.CONFIRMED) 2_000L else null,
                    confirmationDeadlineEpochMs = null,
                    createdAtEpochMs = 1_000L,
                    triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
                    serverSyncState = InstanceServerSyncState.SYNCED.name,
                ),
            )
        }

        val reconcilable = db.localAlarmDao().getReconcilableRemoteAlarmIdsForUser(userId)
        assertEquals(listOf(recoverableId), reconcilable)
    }
}

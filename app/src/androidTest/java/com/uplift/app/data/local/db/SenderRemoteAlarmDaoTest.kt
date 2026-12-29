package com.uplift.app.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SenderRemoteAlarmDaoTest {

    private lateinit var db: UpliftDatabase
    private lateinit var dao: SenderRemoteAlarmDao
    private lateinit var txRunner: RoomAlarmTransactionRunner

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val recipient = "33333333-3333-4333-8333-333333333333"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, UpliftDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.senderRemoteAlarmDao()
        txRunner = RoomAlarmTransactionRunner(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun acknowledgeCompletedGeneration_succeedsWhenCompletedEqualsRequestedAndUpdatesAllMetadata() = runTest {
        val initial = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 1L,
            requestedGeneration = 3L,
            completedGeneration = 1L,
            lastBaseXmin = "100",
            lastP1EndXmax = "110",
            lastWindowUpperXid = "115",
            lastCompletedAtEpochMs = 1_000L,
            updatedAtEpochMs = 2_000L,
        )
        dao.upsertRefreshState(initial)

        val updated = dao.acknowledgeCompletedGeneration(
            ownerUserId = userA,
            expectedEpoch = 1L,
            completedGeneration = 3L,
            baseXmin = "200",
            p1EndXmax = "220",
            windowUpperXid = "225",
            completedAtEpochMs = 9_000L,
        )

        assertEquals(1, updated)
        assertEquals(
            initial.copy(
                completedGeneration = 3L,
                lastBaseXmin = "200",
                lastP1EndXmax = "220",
                lastWindowUpperXid = "225",
                lastCompletedAtEpochMs = 9_000L,
                updatedAtEpochMs = 9_000L,
            ),
            dao.getRefreshState(userA),
        )
    }

    @Test
    fun acknowledgeCompletedGeneration_succeedsForIntermediateMonotonicProgress() = runTest {
        dao.upsertRefreshState(
            SenderRefreshStateEntity(
                ownerUserId = userA,
                generationEpoch = 1L,
                requestedGeneration = 5L,
                completedGeneration = 1L,
                updatedAtEpochMs = 1_000L,
            ),
        )

        assertEquals(
            1,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 1L,
                completedGeneration = 3L,
                baseXmin = "300",
                p1EndXmax = "310",
                windowUpperXid = "315",
                completedAtEpochMs = 3_000L,
            ),
        )
        val afterMid = dao.getRefreshState(userA)
        assertEquals(3L, afterMid?.completedGeneration)
        assertEquals(5L, afterMid?.requestedGeneration)
        assertEquals("300", afterMid?.lastBaseXmin)
        assertEquals(3_000L, afterMid?.lastCompletedAtEpochMs)

        assertEquals(
            1,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 1L,
                completedGeneration = 5L,
                baseXmin = "500",
                p1EndXmax = "510",
                windowUpperXid = "515",
                completedAtEpochMs = 5_000L,
            ),
        )
        val afterFinal = dao.getRefreshState(userA)
        assertEquals(5L, afterFinal?.completedGeneration)
        assertEquals(5L, afterFinal?.requestedGeneration)
        assertEquals("515", afterFinal?.lastWindowUpperXid)
        assertEquals(5_000L, afterFinal?.updatedAtEpochMs)
    }

    @Test
    fun acknowledgeCompletedGeneration_rejectsCompletedGreaterThanRequestedWithoutMutatingMetadata() = runTest {
        val stateA = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 1L,
            requestedGeneration = 3L,
            completedGeneration = 1L,
            lastBaseXmin = "100",
            lastP1EndXmax = "110",
            lastWindowUpperXid = "115",
            lastCompletedAtEpochMs = 1_000L,
            updatedAtEpochMs = 2_000L,
        )
        val stateB = SenderRefreshStateEntity(
            ownerUserId = userB,
            generationEpoch = 0L,
            requestedGeneration = 0L,
            completedGeneration = 0L,
            lastBaseXmin = null,
            lastP1EndXmax = null,
            lastWindowUpperXid = null,
            lastCompletedAtEpochMs = null,
            updatedAtEpochMs = 500L,
        )
        dao.upsertRefreshState(stateA)
        dao.upsertRefreshState(stateB)

        val rowsA = dao.acknowledgeCompletedGeneration(
            ownerUserId = userA,
            expectedEpoch = 1L,
            completedGeneration = 4L,
            baseXmin = "999",
            p1EndXmax = "999",
            windowUpperXid = "999",
            completedAtEpochMs = 9_999L,
        )
        assertEquals(0, rowsA)
        assertEquals(stateA, dao.getRefreshState(userA))

        val rowsB = dao.acknowledgeCompletedGeneration(
            ownerUserId = userB,
            expectedEpoch = 0L,
            completedGeneration = 1L,
            baseXmin = "999",
            p1EndXmax = "999",
            windowUpperXid = "999",
            completedAtEpochMs = 9_999L,
        )
        assertEquals(0, rowsB)
        assertEquals(stateB, dao.getRefreshState(userB))
    }

    @Test
    fun acknowledgeCompletedGeneration_rejectsWrongOwnerAndIsolatesAccounts() = runTest {
        val stateA = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 1L,
            requestedGeneration = 3L,
            completedGeneration = 1L,
            lastBaseXmin = "10",
            lastP1EndXmax = "11",
            lastWindowUpperXid = "12",
            lastCompletedAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        val stateB = stateA.copy(ownerUserId = userB)
        dao.upsertRefreshState(stateA)
        dao.upsertRefreshState(stateB)

        val unknownOwner = "99999999-9999-4999-8999-999999999999"
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = unknownOwner,
                expectedEpoch = 1L,
                completedGeneration = 3L,
                baseXmin = "99",
                p1EndXmax = "99",
                windowUpperXid = "99",
                completedAtEpochMs = 9_000L,
            ),
        )
        assertEquals(stateA, dao.getRefreshState(userA))
        assertEquals(stateB, dao.getRefreshState(userB))

        assertEquals(
            1,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userB,
                expectedEpoch = 1L,
                completedGeneration = 3L,
                baseXmin = "50",
                p1EndXmax = "55",
                windowUpperXid = "60",
                completedAtEpochMs = 7_000L,
            ),
        )
        assertEquals(stateA, dao.getRefreshState(userA))
        assertEquals(
            stateB.copy(
                completedGeneration = 3L,
                lastBaseXmin = "50",
                lastP1EndXmax = "55",
                lastWindowUpperXid = "60",
                lastCompletedAtEpochMs = 7_000L,
                updatedAtEpochMs = 7_000L,
            ),
            dao.getRefreshState(userB),
        )
    }

    @Test
    fun acknowledgeCompletedGeneration_rejectsWrongEpochBothStaleAndFutureWithoutMutatingMetadata() = runTest {
        val state = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 2L,
            requestedGeneration = 4L,
            completedGeneration = 1L,
            lastBaseXmin = "100",
            lastP1EndXmax = "105",
            lastWindowUpperXid = "110",
            lastCompletedAtEpochMs = 2_000L,
            updatedAtEpochMs = 2_500L,
        )
        dao.upsertRefreshState(state)

        // Stale epoch
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 1L,
                completedGeneration = 4L,
                baseXmin = "200",
                p1EndXmax = "205",
                windowUpperXid = "210",
                completedAtEpochMs = 8_000L,
            ),
        )
        assertEquals(state, dao.getRefreshState(userA))

        // Future epoch
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 3L,
                completedGeneration = 4L,
                baseXmin = "200",
                p1EndXmax = "205",
                windowUpperXid = "210",
                completedAtEpochMs = 8_000L,
            ),
        )
        assertEquals(state, dao.getRefreshState(userA))
    }

    @Test
    fun acknowledgeCompletedGeneration_rejectsAlreadyAcknowledgedAndNonMonotonicWithoutMutatingMetadata() = runTest {
        val state = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 1L,
            requestedGeneration = 5L,
            completedGeneration = 3L,
            lastBaseXmin = "150",
            lastP1EndXmax = "160",
            lastWindowUpperXid = "165",
            lastCompletedAtEpochMs = 5_000L,
            updatedAtEpochMs = 5_000L,
        )
        dao.upsertRefreshState(state)

        // Already acknowledged
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 1L,
                completedGeneration = 3L,
                baseXmin = "999",
                p1EndXmax = "999",
                windowUpperXid = "999",
                completedAtEpochMs = 9_000L,
            ),
        )
        assertEquals(state, dao.getRefreshState(userA))

        // Non-monotonic / lower generation
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(
                ownerUserId = userA,
                expectedEpoch = 1L,
                completedGeneration = 2L,
                baseXmin = "999",
                p1EndXmax = "999",
                windowUpperXid = "999",
                completedAtEpochMs = 9_000L,
            ),
        )
        assertEquals(state, dao.getRefreshState(userA))
    }

    @Test
    fun refreshStateAndSentAlarmQueries_enforceOwnerIsolationOrderingAndTransactionRollback() = runTest {
        val initial = SenderRefreshStateEntity(
            ownerUserId = userA,
            generationEpoch = 1L,
            requestedGeneration = 2L,
            completedGeneration = 0L,
            updatedAtEpochMs = 1_000L,
        )
        assertTrue(dao.insertRefreshStateIgnore(initial) > 0L)
        assertEquals(-1L, dao.insertRefreshStateIgnore(initial.copy(requestedGeneration = 99L)))
        assertEquals(initial, dao.observeRefreshState(userA).first())
        assertEquals(1, dao.countAllRefreshStates())

        val alarmOld = sentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000001", createdAtMs = 1_000L, label = "Old")
        val alarmSameTsLow = sentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002", createdAtMs = 2_000L, label = "SameLow")
        val alarmSameTsHigh = sentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000003", createdAtMs = 2_000L, label = "SameHigh")
        val alarmOtherUser = sentAlarm(userB, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002", createdAtMs = 9_000L, label = "UserB")

        dao.upsertSentAlarms(listOf(alarmOld, alarmSameTsLow, alarmSameTsHigh, alarmOtherUser))
        assertEquals(4, dao.countAllSentAlarms())

        // Ordering: created_at_epoch_ms DESC, alarm_id DESC
        val observedA = dao.observeSentAlarms(userA).first()
        assertEquals(
            listOf(
                "aaaaaaaa-aaaa-4aaa-8aaa-000000000003",
                "aaaaaaaa-aaaa-4aaa-8aaa-000000000002",
                "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
            ),
            observedA.map { it.alarmId },
        )
        assertEquals(3, dao.getSentAlarmsForUser(userA).size)
        assertEquals(3, dao.getSentAlarmIdsForUser(userA).size)
        assertEquals("UserB", dao.getSentAlarm(userB, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002")?.label)
        assertEquals("SameLow", dao.getSentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002")?.label)

        // Cross-owner delete does not affect userB
        assertEquals(
            0,
            dao.deleteSentAlarmsByIds(userA, listOf("non-existent-for-user-a")),
        )
        assertEquals(1, dao.deleteSentAlarmsByIds(userA, listOf("aaaaaaaa-aaaa-4aaa-8aaa-000000000002")))
        assertNull(dao.getSentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002"))
        assertEquals("UserB", dao.getSentAlarm(userB, "aaaaaaaa-aaaa-4aaa-8aaa-000000000002")?.label)

        // Atomic rollback of acknowledgement + sent-alarm upsert
        val failed = runCatching {
            txRunner.runInTransaction {
                dao.upsertSentAlarms(
                    listOf(sentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000099", createdAtMs = 5_000L, label = "RolledBack")),
                )
                val acked = dao.acknowledgeCompletedGeneration(
                    ownerUserId = userA,
                    expectedEpoch = 1L,
                    completedGeneration = 2L,
                    baseXmin = "400",
                    p1EndXmax = "410",
                    windowUpperXid = "420",
                    completedAtEpochMs = 6_000L,
                )
                assertEquals(1, acked)
                throw IllegalStateException("Simulated crash before commit")
            }
        }
        assertTrue(failed.isFailure)
        assertNull(dao.getSentAlarm(userA, "aaaaaaaa-aaaa-4aaa-8aaa-000000000099"))
        assertEquals(initial, dao.getRefreshState(userA))

        // Scoped deleteAllSentAlarmsForUser preserves userB
        assertEquals(2, dao.deleteAllSentAlarmsForUser(userA))
        assertEquals(0, dao.getSentAlarmsForUser(userA).size)
        assertEquals(1, dao.getSentAlarmsForUser(userB).size)
        assertEquals(1, dao.countAllSentAlarms())
    }

    private fun sentAlarm(
        ownerUserId: String,
        alarmId: String,
        createdAtMs: Long,
        label: String,
    ) = CachedSentRemoteAlarmEntity(
        ownerUserId = ownerUserId,
        alarmId = alarmId,
        recipientUserId = recipient,
        circleId = null,
        scheduledAtIso = "2026-12-28T07:00:00Z",
        scheduledAtEpochMs = 1798441200000L,
        timezoneId = "UTC",
        label = label,
        confirmationMethod = "maths",
        status = "scheduled",
        stateVersion = 1L,
        requestExpiresAtIso = "2026-12-28T06:55:00Z",
        deviceScheduledAtIso = "2026-12-27T01:00:01Z",
        followUpEnabled = false,
        followUpDelayMinutes = null,
        triggeredAtIso = null,
        stoppedAtIso = null,
        confirmedAtIso = null,
        cancellationRequestedAtIso = null,
        cancelledAtIso = null,
        createdAtIso = "2026-12-27T01:00:00Z",
        createdAtEpochMs = createdAtMs,
        updatedAtIso = "2026-12-27T01:00:00Z",
        lastChangeXid = "100",
        syncedAtEpochMs = createdAtMs,
    )
}

package com.uplift.app.data.repository

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import com.uplift.app.data.remote.api.CompleteSenderAlarmSnapshot
import com.uplift.app.data.remote.api.SenderAlarmRevisionContract
import com.uplift.app.data.remote.dto.SenderRemoteAlarmPageItemDto
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshGeneration
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.SenderSnapshotCommitResult
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SenderAlarmRepositoryImplTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val recipient = "33333333-3333-4333-8333-333333333333"
    private val circleId = "44444444-4444-4444-8444-444444444444"
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC)

    private class FakeBarrierStore(
        @Volatile override var isCleanupInProgress: Boolean = false,
        @Volatile override var lastActiveUserId: String? = null,
        @Volatile override var failedStageName: String? = null,
    ) : BarrierStateStore {
        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    /**
     * In-memory transactional double mirroring exact SQL semantics of `SenderRemoteAlarmDao`,
     * including L1 monotonic epoch-guarded `acknowledgeCompletedGeneration` and L3 bounds checks.
     */
    private class FakeSenderRemoteAlarmDao : SenderRemoteAlarmDao {
        val refreshStates = LinkedHashMap<String, SenderRefreshStateEntity>()
        val sentAlarms = LinkedHashMap<Pair<String, String>, CachedSentRemoteAlarmEntity>()
        val deleteChunkSizes = mutableListOf<Int>()
        var failOnUpsertAlarms: Boolean = false
        var failOnAcknowledge: Boolean = false
        private val refreshFlow = MutableStateFlow<Map<String, SenderRefreshStateEntity>>(emptyMap())
        private val sentFlow = MutableStateFlow<Map<Pair<String, String>, CachedSentRemoteAlarmEntity>>(emptyMap())

        fun snapshotAll(): Pair<Map<String, SenderRefreshStateEntity>, Map<Pair<String, String>, CachedSentRemoteAlarmEntity>> =
            LinkedHashMap(refreshStates) to LinkedHashMap(sentAlarms)

        fun restoreAll(snap: Pair<Map<String, SenderRefreshStateEntity>, Map<Pair<String, String>, CachedSentRemoteAlarmEntity>>) {
            refreshStates.clear(); refreshStates.putAll(snap.first)
            sentAlarms.clear(); sentAlarms.putAll(snap.second)
            emit()
        }

        fun clearAll() {
            refreshStates.clear()
            sentAlarms.clear()
            emit()
        }

        private fun emit() {
            refreshFlow.value = LinkedHashMap(refreshStates)
            sentFlow.value = LinkedHashMap(sentAlarms)
        }

        override suspend fun getRefreshState(ownerUserId: String) = refreshStates[ownerUserId]
        override fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshStateEntity?> =
            refreshFlow.map { it[ownerUserId] }

        override suspend fun insertRefreshStateIgnore(entity: SenderRefreshStateEntity): Long {
            if (entity.ownerUserId in refreshStates) return -1L
            refreshStates[entity.ownerUserId] = entity
            emit()
            return 1L
        }

        override suspend fun upsertRefreshState(entity: SenderRefreshStateEntity) {
            refreshStates[entity.ownerUserId] = entity
            emit()
        }

        override suspend fun acknowledgeCompletedGeneration(
            ownerUserId: String,
            expectedEpoch: Long,
            completedGeneration: Long,
            baseXmin: String,
            p1EndXmax: String,
            windowUpperXid: String,
            completedAtEpochMs: Long,
        ): Int {
            if (failOnAcknowledge) throw RuntimeException("Simulated ack DB failure")
            val cur = refreshStates[ownerUserId] ?: return 0
            // Exact SQL WHERE clause: owner_user_id = :ownerUserId AND generation_epoch = :expectedEpoch
            //   AND completed_generation < :completedGeneration AND :completedGeneration <= requested_generation
            if (cur.generationEpoch != expectedEpoch ||
                cur.completedGeneration >= completedGeneration ||
                completedGeneration > cur.requestedGeneration
            ) {
                return 0
            }
            refreshStates[ownerUserId] = cur.copy(
                completedGeneration = completedGeneration,
                lastBaseXmin = baseXmin,
                lastP1EndXmax = p1EndXmax,
                lastWindowUpperXid = windowUpperXid,
                lastCompletedAtEpochMs = completedAtEpochMs,
                updatedAtEpochMs = completedAtEpochMs,
            )
            emit()
            return 1
        }

        override suspend fun countAllRefreshStates(): Int = refreshStates.size

        override fun observeSentAlarms(ownerUserId: String): Flow<List<CachedSentRemoteAlarmEntity>> =
            sentFlow.map { map ->
                map.values.filter { it.ownerUserId == ownerUserId }
                    .sortedWith(compareByDescending<CachedSentRemoteAlarmEntity> { it.createdAtEpochMs }.thenByDescending { it.alarmId })
            }

        override suspend fun getSentAlarmsForUser(ownerUserId: String): List<CachedSentRemoteAlarmEntity> =
            sentAlarms.values.filter { it.ownerUserId == ownerUserId }

        override suspend fun getSentAlarm(ownerUserId: String, alarmId: String) =
            sentAlarms[ownerUserId to alarmId]

        override suspend fun getSentAlarmIdsForUser(ownerUserId: String): List<String> =
            sentAlarms.values.filter { it.ownerUserId == ownerUserId }.map { it.alarmId }

        override suspend fun upsertSentAlarms(entities: List<CachedSentRemoteAlarmEntity>) {
            if (failOnUpsertAlarms) throw RuntimeException("Simulated upsert DB failure")
            for (e in entities) sentAlarms[e.ownerUserId to e.alarmId] = e
            emit()
        }

        override suspend fun deleteSentAlarmsByIds(ownerUserId: String, alarmIds: List<String>): Int {
            check(alarmIds.isNotEmpty()) { "deleteSentAlarmsByIds must never receive an empty list" }
            check(alarmIds.size <= SenderAlarmRepositoryImpl.DELETE_CHUNK_SIZE) { "Chunk exceeded 500 IDs: ${alarmIds.size}" }
            deleteChunkSizes += alarmIds.size
            var removed = 0
            for (id in alarmIds) {
                if (sentAlarms.remove(ownerUserId to id) != null) removed++
            }
            emit()
            return removed
        }

        override suspend fun deleteAllSentAlarmsForUser(ownerUserId: String): Int {
            val keys = sentAlarms.keys.filter { it.first == ownerUserId }
            keys.forEach { sentAlarms.remove(it) }
            emit()
            return keys.size
        }

        override suspend fun countAllSentAlarms(): Int = sentAlarms.size
    }

    private class RollbackTxRunner(
        private val dao: FakeSenderRemoteAlarmDao,
        private val onTransactionEntered: (suspend () -> Unit)? = null,
    ) : AlarmTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
            val before = dao.snapshotAll()
            return try {
                onTransactionEntered?.invoke()
                block()
            } catch (t: Throwable) {
                dao.restoreAll(before)
                throw t
            }
        }
    }

    private fun dto(
        alarmId: String,
        senderId: String = userA,
        recipientId: String = recipient,
        circle: String? = circleId,
        status: String = "scheduled",
        stateVersion: Long = 1L,
        lastChangeXid: String = "100",
        label: String? = "Wake",
        createdAt: String = "2026-12-27T01:00:00Z",
    ) = SenderRemoteAlarmPageItemDto(
        alarmId = alarmId,
        role = "sent",
        requestedByUserId = senderId,
        recipientUserId = recipientId,
        circleId = circle,
        scheduledAt = "2026-12-28T07:00:00Z",
        timezoneId = "UTC",
        label = label,
        confirmationMethod = "maths",
        status = status,
        stateVersion = stateVersion,
        requestExpiresAt = "2026-12-28T06:55:00Z",
        deviceScheduledAt = "2026-12-27T01:00:01Z",
        followUpEnabled = false,
        followUpDelayMinutes = null,
        triggeredAt = null,
        stoppedAt = null,
        confirmedAt = null,
        cancellationRequestedAt = null,
        cancelledAt = null,
        createdAt = createdAt,
        updatedAt = createdAt,
        lastChangeXid = lastChangeXid,
    )

    private fun snapshot(
        owner: String = userA,
        alarms: List<SenderRemoteAlarmPageItemDto>,
        baseXmin: String = "100",
        p1EndXmax: String = "105",
        windowUpperXid: String = "106",
    ) = CompleteSenderAlarmSnapshot(
        senderUserId = owner,
        baseXmin = baseXmin,
        p1EndXmax = p1EndXmax,
        windowUpperXid = windowUpperXid,
        alarms = alarms,
        basePagesFetched = 1,
        windowPagesFetched = 1,
    )

    private fun buildRepo(
        dao: FakeSenderRemoteAlarmDao = FakeSenderRemoteAlarmDao(),
        store: FakeBarrierStore = FakeBarrierStore(lastActiveUserId = userA),
        authUser: () -> String? = { userA },
        lockManager: RemoteAlarmStateLockManager = RemoteAlarmStateLockManager(),
        onTransactionEntered: (suspend () -> Unit)? = null,
    ): Triple<SenderAlarmRepositoryImpl, AccountTransitionBarrier, FakeSenderRemoteAlarmDao> {
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        lockManager.withExclusiveCleanupLock { dao.clearAll() }
                    }
                }
            },
        )
        val auth = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { authUser() } }
        val repo = SenderAlarmRepositoryImpl(
            dao,
            RollbackTxRunner(dao, onTransactionEntered),
            barrier,
            lockManager,
            auth,
            fixedClock,
        )
        return Triple(repo, barrier, dao)
    }

    @Test
    fun requestRefresh_advancesMonotonicallyRollsOverEpochAndFailsClosedOnExhaustion() = runTest {
        val (repo, _, dao) = buildRepo()

        val r1 = (repo.requestRefresh(userA) as AppResult.Success).data
        assertEquals(0L, r1.generationEpoch)
        assertEquals(1L, r1.requestedGeneration)
        assertEquals(0L, r1.completedGeneration)
        assertTrue(r1.isPending)

        val r2 = (repo.requestRefresh(userA) as AppResult.Success).data
        assertEquals(0L, r2.generationEpoch)
        assertEquals(2L, r2.requestedGeneration)

        // Epoch rollover when requestedGeneration == Long.MAX_VALUE
        dao.refreshStates[userA] = dao.refreshStates[userA]!!.copy(
            generationEpoch = 0L,
            requestedGeneration = Long.MAX_VALUE,
            completedGeneration = Long.MAX_VALUE,
        )
        val rolled = (repo.requestRefresh(userA) as AppResult.Success).data
        assertEquals(1L, rolled.generationEpoch)
        assertEquals(1L, rolled.requestedGeneration)
        assertEquals(0L, rolled.completedGeneration)
        assertTrue(rolled.isPending)

        // Exhaustion when BOTH epoch and requestedGeneration are Long.MAX_VALUE -> fail closed
        dao.refreshStates[userA] = dao.refreshStates[userA]!!.copy(
            generationEpoch = Long.MAX_VALUE,
            requestedGeneration = Long.MAX_VALUE,
            completedGeneration = 0L,
        )
        val exhausted = repo.requestRefresh(userA)
        assertTrue(exhausted is AppResult.Failure)
        assertEquals(Long.MAX_VALUE, dao.refreshStates[userA]!!.generationEpoch)
        assertEquals(Long.MAX_VALUE, dao.refreshStates[userA]!!.requestedGeneration)
    }

    @Test
    fun l1_outOfOrderAndOldEpochCompletionsNeverOverwriteNewerMetadataOrCache() = runTest {
        val (repo, barrier, dao) = buildRepo()
        val id1 = "aaaaaaaa-0000-4000-8000-000000000001"
        val id2 = "aaaaaaaa-0000-4000-8000-000000000002"
        val gen = barrier.currentTransitionGeneration()

        repo.requestRefresh(userA) // (0, 1)
        repo.requestRefresh(userA) // (0, 2)

        // Direct DAO check: higher gen (0, 2) completes first, then older (0, 1) must touch 0 rows.
        assertEquals(
            1,
            dao.acknowledgeCompletedGeneration(userA, 0L, 2L, "200", "205", "210", 2_000L),
        )
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(userA, 0L, 1L, "100", "105", "110", 1_000L),
        )
        val after = dao.getRefreshState(userA)!!
        assertEquals(2L, after.completedGeneration)
        assertEquals("200", after.lastBaseXmin)
        assertEquals("205", after.lastP1EndXmax)
        assertEquals("210", after.lastWindowUpperXid)
        assertEquals(2_000L, after.lastCompletedAtEpochMs)

        // Repository check: commit for superseded (0, 1) skips cache upsert/prune and leaves metadata untouched.
        val superseded = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1))),
        ) as SenderSnapshotCommitResult.Committed
        assertFalse(superseded.generationAcknowledged)
        assertEquals(0, superseded.upsertedCount)
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())

        // Rollover to epoch 1: old epoch (0, 3) must not overwrite epoch 1 metadata or cache.
        dao.refreshStates[userA] = after.copy(generationEpoch = 1L, requestedGeneration = 1L, completedGeneration = 0L)
        val oldEpoch = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 3L), snapshot(alarms = listOf(dto(id2))),
        ) as SenderSnapshotCommitResult.Committed
        assertFalse(oldEpoch.generationAcknowledged)
        assertEquals(1L, dao.getRefreshState(userA)!!.generationEpoch)
        assertEquals(0L, dao.getRefreshState(userA)!!.completedGeneration)
        assertEquals("210", dao.getRefreshState(userA)!!.lastWindowUpperXid)
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())
    }

    @Test
    fun l3_pruningSkipsEmptyInputChunksOver999IdsAndPreservesOtherAccount() = runTest {
        val (repo, barrier, dao) = buildRepo()
        val gen = barrier.currentTransitionGeneration()
        repo.requestRefresh(userA)

        // Seed 1,250 stale alarms for userA and 1 alarm for userB.
        val staleEntities = (0 until 1_250).map { i ->
            val id = UUID.nameUUIDFromBytes("stale-$i".toByteArray()).toString()
            CachedSentRemoteAlarmEntity(
                ownerUserId = userA, alarmId = id, recipientUserId = recipient, circleId = null,
                scheduledAtIso = "2026-12-28T07:00:00Z", scheduledAtEpochMs = 1L, timezoneId = "UTC",
                label = "S$i", confirmationMethod = "maths", status = "scheduled", stateVersion = 1L,
                requestExpiresAtIso = null, deviceScheduledAtIso = null, followUpEnabled = false,
                followUpDelayMinutes = null, triggeredAtIso = null, stoppedAtIso = null,
                confirmedAtIso = null, cancellationRequestedAtIso = null, cancelledAtIso = null,
                createdAtIso = "2026-12-27T01:00:00Z", createdAtEpochMs = 1L,
                updatedAtIso = "2026-12-27T01:00:00Z", lastChangeXid = "50", syncedAtEpochMs = 1L,
            )
        }
        dao.upsertSentAlarms(staleEntities)
        dao.upsertSentAlarms(listOf(staleEntities.first().copy(ownerUserId = userB, alarmId = "bbbbbbbb-0000-4000-8000-000000000001")))

        // Empty snapshot prunes all 1,250 stale userA alarms in 500/500/250 chunks while preserving userB.
        val res = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = emptyList()),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(1_250, res.prunedCount)
        assertEquals(listOf(500, 500, 250), dao.deleteChunkSizes)
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())
        assertEquals(1, dao.getSentAlarmsForUser(userB).size)

        // Next commit with zero stale rows must NOT invoke deleteSentAlarmsByIds at all.
        dao.deleteChunkSizes.clear()
        repo.requestRefresh(userA)
        val res2 = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 2L), snapshot(alarms = emptyList()),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(0, res2.prunedCount)
        assertTrue(dao.deleteChunkSizes.isEmpty())
    }

    @Test
    fun monotonicReconciliationAndRollbackProtectCacheAndMetadata() = runTest {
        val (repo, barrier, dao) = buildRepo()
        val id1 = "aaaaaaaa-0000-4000-8000-000000000001"
        val gen = barrier.currentTransitionGeneration()

        // Initial commit: version=2, xid=200, circle=circleId
        repo.requestRefresh(userA)
        val initial = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 1L),
            snapshot(alarms = listOf(dto(id1, stateVersion = 2L, lastChangeXid = "200", status = "scheduled"))),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(1, initial.upsertedCount)

        // Pre-008 -> Post-008 compatibility bump: v=2 (circle=C, xid=200) -> v=3 (circle=null, xid=205) replaces cleanly.
        repo.requestRefresh(userA)
        val post008 = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 2L),
            snapshot(alarms = listOf(dto(id1, circle = null, stateVersion = 3L, lastChangeXid = "205", status = "scheduled"))),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(1, post008.upsertedCount)
        assertNull(dao.getSentAlarm(userA, id1)!!.circleId)
        assertEquals(3L, dao.getSentAlarm(userA, id1)!!.stateVersion)
        assertEquals("205", dao.getSentAlarm(userA, id1)!!.lastChangeXid)

        // Higher state_version with LOWER XID (reverse-XID multi-table commit) replaces cleanly!
        repo.requestRefresh(userA)
        val reverseXid = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 3L),
            snapshot(alarms = listOf(dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "150", status = "cancel_requested"))),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(1, reverseXid.upsertedCount)
        assertEquals(4L, dao.getSentAlarm(userA, id1)!!.stateVersion)
        assertEquals("150", dao.getSentAlarm(userA, id1)!!.lastChangeXid)
        assertEquals("cancel_requested", dao.getSentAlarm(userA, id1)!!.status)

        // Lower state_version with HIGHER XID is safely retained (no downgrade).
        repo.requestRefresh(userA)
        val downgrade = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 4L),
            snapshot(alarms = listOf(dto(id1, circle = circleId, stateVersion = 3L, lastChangeXid = "999", status = "scheduled"))),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(0, downgrade.upsertedCount)
        assertEquals(4L, dao.getSentAlarm(userA, id1)!!.stateVersion)
        assertEquals("150", dao.getSentAlarm(userA, id1)!!.lastChangeXid)
        assertEquals("cancel_requested", dao.getSentAlarm(userA, id1)!!.status)
        assertNull(dao.getSentAlarm(userA, id1)!!.circleId)

        // Equal-version identical row (with equivalent +00:00 ISO offset) is idempotent.
        repo.requestRefresh(userA)
        val same = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 5L),
            snapshot(
                alarms = listOf(
                    dto(
                        id1,
                        circle = null,
                        stateVersion = 4L,
                        lastChangeXid = "150",
                        status = "cancel_requested",
                        createdAt = "2026-12-27T01:00:00+00:00",
                    ),
                ),
            ),
        ) as SenderSnapshotCommitResult.Committed
        assertEquals(0, same.upsertedCount)
        assertTrue(same.generationAcknowledged)

        // Equal-version disagreements on ANY sender-safe field roll back atomically; completedGeneration stays 5.
        repo.requestRefresh(userA)
        val equalVersionClashes = listOf(
            dto(id1, circle = circleId, stateVersion = 4L, lastChangeXid = "150", status = "cancel_requested"),
            dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "210", status = "cancel_requested"),
            dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "210", status = "cancelled"),
            dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "150", status = "cancel_requested", label = "TAMPERED"),
            dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "150", status = "cancel_requested").copy(triggeredAt = "2026-12-28T07:00:01Z"),
            dto(id1, circle = null, stateVersion = 4L, lastChangeXid = "150", status = "cancel_requested").copy(updatedAt = "2026-12-27T01:00:09Z"),
        )
        for (clashDto in equalVersionClashes) {
            val res = repo.persistCompleteSnapshotAndAcknowledge(
                userA, gen, SenderRefreshGeneration(0L, 6L),
                snapshot(alarms = listOf(clashDto)),
            )
            assertTrue("Expected ContradictoryState for $clashDto", res is SenderSnapshotCommitResult.ContradictoryState)
            assertEquals(5L, dao.getRefreshState(userA)!!.completedGeneration)
        }

        // Immutable field mismatch (recipient changed) rolls back.
        val badImm = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 6L),
            snapshot(alarms = listOf(dto(id1, recipientId = userB, circle = null, stateVersion = 5L, lastChangeXid = "220"))),
        )
        assertTrue(badImm is SenderSnapshotCommitResult.ContradictoryState)

        // All 7 optional timestamps reject blank/malformed values and roll back.
        val badOptional = listOf(
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(requestExpiresAt = ""),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(deviceScheduledAt = "bad"),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(triggeredAt = "  "),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(stoppedAt = "not-a-date"),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(confirmedAt = ""),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(cancellationRequestedAt = "oops"),
            dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220").copy(cancelledAt = "invalid"),
        )
        for (bad in badOptional) {
            val res = repo.persistCompleteSnapshotAndAcknowledge(
                userA, gen, SenderRefreshGeneration(0L, 6L),
                snapshot(alarms = listOf(bad)),
            )
            assertTrue("Expected ContradictoryState for invalid optional timestamp $bad", res is SenderSnapshotCommitResult.ContradictoryState)
            assertEquals(5L, dao.getRefreshState(userA)!!.completedGeneration)
        }
        assertFalse(SenderAlarmRevisionContract.sameOptionalInstant("bad-1", "bad-2"))

        // Corrupt cached timestamp or XID in Room fails closed and rolls back.
        val goodCached = dao.getSentAlarm(userA, id1)!!
        dao.sentAlarms[userA to id1] = goodCached.copy(triggeredAtIso = "CORRUPT")
        assertTrue(
            repo.persistCompleteSnapshotAndAcknowledge(
                userA, gen, SenderRefreshGeneration(0L, 6L),
                snapshot(alarms = listOf(dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220"))),
            ) is SenderSnapshotCommitResult.ContradictoryState,
        )
        dao.sentAlarms[userA to id1] = goodCached.copy(lastChangeXid = "NOT_A_XID")
        assertTrue(
            repo.persistCompleteSnapshotAndAcknowledge(
                userA, gen, SenderRefreshGeneration(0L, 6L),
                snapshot(alarms = listOf(dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "220"))),
            ) is SenderSnapshotCommitResult.ContradictoryState,
        )
        dao.sentAlarms[userA to id1] = goodCached

        // DB failure on acknowledge rolls back BOTH cache upsert and metadata!
        dao.failOnAcknowledge = true
        val dbErr = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 6L),
            snapshot(alarms = listOf(dto(id1, circle = null, stateVersion = 5L, lastChangeXid = "230", status = "cancelled"))),
        )
        assertTrue(dbErr is SenderSnapshotCommitResult.PersistenceError)
        assertEquals(4L, dao.getSentAlarm(userA, id1)!!.stateVersion)
        assertEquals(5L, dao.getRefreshState(userA)!!.completedGeneration)
    }

    @Test
    fun l4_unrequestedFutureGenerationIsRejectedWithoutAdvancingMetadata() = runTest {
        val (repo, barrier, dao) = buildRepo()
        val gen = barrier.currentTransitionGeneration()
        val id1 = "aaaaaaaa-0000-4000-8000-000000000001"

        repo.requestRefresh(userA) // (0, req=1, comp=0)

        // Direct DAO check: future generation > requested_generation updates 0 rows and leaves metadata untouched.
        assertEquals(
            0,
            dao.acknowledgeCompletedGeneration(userA, 0L, 2L, "900", "905", "910", 9_000L),
        )
        assertEquals(0L, dao.getRefreshState(userA)!!.completedGeneration)
        assertNull(dao.getRefreshState(userA)!!.lastWindowUpperXid)

        // Repository check: unrequested future generation returns ContradictoryState and mutates neither cache nor ledger.
        val futureCommit = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 2L),
            snapshot(alarms = listOf(dto(id1)), baseXmin = "900", p1EndXmax = "905", windowUpperXid = "910"),
        )
        assertTrue(futureCommit is SenderSnapshotCommitResult.ContradictoryState)
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())
        assertEquals(0L, dao.getRefreshState(userA)!!.completedGeneration)
        assertNull(dao.getRefreshState(userA)!!.lastWindowUpperXid)

        // Valid requested generation == 1 succeeds and records metadata.
        val valid = repo.persistCompleteSnapshotAndAcknowledge(
            userA, gen, SenderRefreshGeneration(0L, 1L),
            snapshot(alarms = listOf(dto(id1)), baseXmin = "100", p1EndXmax = "105", windowUpperXid = "110"),
        ) as SenderSnapshotCommitResult.Committed
        assertTrue(valid.generationAcknowledged)
        assertEquals(1L, dao.getRefreshState(userA)!!.completedGeneration)
        assertEquals("110", dao.getRefreshState(userA)!!.lastWindowUpperXid)
    }

    @Test
    fun accountFenceRejectsInvalidMismatchedStaleAndDirtyStatesAndRacesCleanupSafely() = runBlocking {
        val store = FakeBarrierStore(lastActiveUserId = userA)
        var currentAuth: String? = userA
        val commitStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        var blockCommitTx = false

        val (repo, barrier, dao) = buildRepo(
            store = store,
            authUser = { currentAuth },
            onTransactionEntered = {
                if (blockCommitTx) {
                    commitStarted.complete(Unit)
                    allowFinish.await()
                }
            },
        )
        val gen = barrier.currentTransitionGeneration()
        val id1 = "aaaaaaaa-0000-4000-8000-000000000001"
        repo.requestRefresh(userA)

        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge("", gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1)))),
        )
        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge(userA, gen + 1, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1)))),
        )
        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge(userB, gen, SenderRefreshGeneration(0L, 1L), snapshot(owner = userB, alarms = emptyList())),
        )

        currentAuth = userB
        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge(userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1)))),
        )
        currentAuth = userA

        store.isCleanupInProgress = true
        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge(userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1)))),
        )
        store.isCleanupInProgress = false
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())

        // L5 deterministic commit-boundary overlap: hold commit INSIDE the fenced Room transaction
        // while account switch starts and prove switch waits until commit releases cleanupPersistenceLock + cleanupGate.
        blockCommitTx = true
        withTimeout(5_000L) {
            val commitJob = async(Dispatchers.Default) {
                repo.persistCompleteSnapshotAndAcknowledge(
                    userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1))),
                )
            }
            commitStarted.await()

            val switchJob = async(Dispatchers.Default) {
                barrier.ensureReadyForAccount(userB)
            }
            // Wait deterministically for switchJob to contend on cleanupPersistenceLock (not completed, userA ledger still intact).
            repeat(50) { yield() }
            assertFalse("Account switch must block while fenced commit is inside transaction", switchJob.isCompleted)
            assertNotNull("userA refresh state must not be wiped while commit holds shared lock", dao.getRefreshState(userA))

            allowFinish.complete(Unit)
            val commitRes = commitJob.await()
            assertTrue(commitRes is SenderSnapshotCommitResult.Committed)
            assertEquals(BarrierResult.Clean, switchJob.await())
        }
        blockCommitTx = false
        assertEquals(userB, store.lastActiveUserId)
        assertTrue("userA alarms must be empty after account switch cleanup", dao.getSentAlarmsForUser(userA).isEmpty())
        assertNull("userA refresh state must be wiped after account switch cleanup", dao.getRefreshState(userA))

        // Stale-generation commit after switch must be rejected by account fence.
        assertEquals(
            SenderSnapshotCommitResult.RejectedByAccountFence,
            repo.persistCompleteSnapshotAndAcknowledge(
                userA, gen, SenderRefreshGeneration(0L, 1L), snapshot(alarms = listOf(dto(id1))),
            ),
        )
        assertTrue(dao.getSentAlarmsForUser(userA).isEmpty())
    }

    @Test
    fun l5_concurrentRequestRefreshSerializesWithoutLostUpdates() = runBlocking {
        val (repo, barrier, dao) = buildRepo(
            onTransactionEntered = { yield() },
        )

        val results = withTimeout(5_000L) {
            (1..16).map {
                async(Dispatchers.Default) {
                    repo.requestRefresh(userA)
                }
            }.awaitAll()
        }

        assertTrue(results.all { it is AppResult.Success })
        val gens = results.map { (it as AppResult.Success).data.requestedGeneration }.toSet()
        assertEquals((1L..16L).toSet(), gens)
        val finalState = dao.getRefreshState(userA)!!
        assertEquals(16L, finalState.requestedGeneration)
        assertEquals(0L, finalState.completedGeneration)
        assertEquals(0L, finalState.generationEpoch)

        // Switching accounts clears userA refresh state and never leaks it to userB.
        assertEquals(BarrierResult.Clean, barrier.ensureReadyForAccount(userB))
        assertNull(dao.getRefreshState(userA))
        assertNull(dao.getRefreshState(userB))
    }
}

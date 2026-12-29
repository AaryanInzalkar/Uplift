package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import com.uplift.app.data.remote.dto.CreateRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsRequestDto
import com.uplift.app.data.remote.api.RemoteAlarmApi
import com.uplift.app.data.remote.api.SenderAlarmFullRefreshFetcher
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageModeWire
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageRequestDto
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageResponseDto
import com.uplift.app.data.remote.dto.SenderRemoteAlarmPageItemDto
import com.uplift.app.data.repository.SenderAlarmRepositoryImpl
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

class SenderAlarmRefreshCoordinatorTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val recipient = "33333333-3333-4333-8333-333333333333"
    private val alarm1 = "aaaaaaaa-0000-4000-8000-000000000001"
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC)

    private class InMemoryStore(
        @Volatile override var isCleanupInProgress: Boolean = false,
        @Volatile override var lastActiveUserId: String? = null,
        @Volatile override var failedStageName: String? = null,
    ) : BarrierStateStore {
        override fun commitState(cleanupInProgress: Boolean, lastActiveUserId: String?, failedStageName: String?): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    private class SimpleDao : SenderRemoteAlarmDao {
        val refreshStates = LinkedHashMap<String, SenderRefreshStateEntity>()
        val sentAlarms = LinkedHashMap<Pair<String, String>, CachedSentRemoteAlarmEntity>()

        override suspend fun getRefreshState(ownerUserId: String) = refreshStates[ownerUserId]
        override fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshStateEntity?> = emptyFlow()
        override suspend fun insertRefreshStateIgnore(entity: SenderRefreshStateEntity): Long {
            if (entity.ownerUserId in refreshStates) return -1L
            refreshStates[entity.ownerUserId] = entity
            return 1L
        }
        override suspend fun upsertRefreshState(entity: SenderRefreshStateEntity) {
            refreshStates[entity.ownerUserId] = entity
        }
        override suspend fun acknowledgeCompletedGeneration(
            ownerUserId: String, expectedEpoch: Long, completedGeneration: Long,
            baseXmin: String, p1EndXmax: String, windowUpperXid: String, completedAtEpochMs: Long,
        ): Int {
            val cur = refreshStates[ownerUserId] ?: return 0
            if (cur.generationEpoch != expectedEpoch || cur.completedGeneration >= completedGeneration) return 0
            refreshStates[ownerUserId] = cur.copy(
                completedGeneration = completedGeneration,
                lastBaseXmin = baseXmin,
                lastP1EndXmax = p1EndXmax,
                lastWindowUpperXid = windowUpperXid,
                lastCompletedAtEpochMs = completedAtEpochMs,
                updatedAtEpochMs = completedAtEpochMs,
            )
            return 1
        }
        override suspend fun countAllRefreshStates() = refreshStates.size
        override fun observeSentAlarms(ownerUserId: String): Flow<List<CachedSentRemoteAlarmEntity>> = emptyFlow()
        override suspend fun getSentAlarmsForUser(ownerUserId: String) = sentAlarms.values.filter { it.ownerUserId == ownerUserId }
        override suspend fun getSentAlarm(ownerUserId: String, alarmId: String) = sentAlarms[ownerUserId to alarmId]
        override suspend fun getSentAlarmIdsForUser(ownerUserId: String) = sentAlarms.values.filter { it.ownerUserId == ownerUserId }.map { it.alarmId }
        override suspend fun upsertSentAlarms(entities: List<CachedSentRemoteAlarmEntity>) {
            entities.forEach { sentAlarms[it.ownerUserId to it.alarmId] = it }
        }
        override suspend fun deleteSentAlarmsByIds(ownerUserId: String, alarmIds: List<String>): Int {
            check(alarmIds.isNotEmpty() && alarmIds.size <= 500)
            var count = 0
            alarmIds.forEach { if (sentAlarms.remove(ownerUserId to it) != null) count++ }
            return count
        }
        override suspend fun deleteAllSentAlarmsForUser(ownerUserId: String): Int {
            val keys = sentAlarms.keys.filter { it.first == ownerUserId }
            keys.forEach { sentAlarms.remove(it) }
            return keys.size
        }
        override suspend fun countAllSentAlarms() = sentAlarms.size
    }

    private class FakeApi(
        private val handler: suspend (ListSenderAlarmsPageRequestDto) -> AppResult<ListSenderAlarmsPageResponseDto>,
    ) : RemoteAlarmApi {
        val requests = mutableListOf<ListSenderAlarmsPageRequestDto>()
        override suspend fun listSenderAlarmsPage(request: ListSenderAlarmsPageRequestDto): AppResult<ListSenderAlarmsPageResponseDto> {
            synchronized(requests) { requests += request }
            return handler(request)
        }
        override suspend fun createRemoteAlarm(request: CreateRemoteAlarmRequestDto) = error("unused")
        override suspend fun cancelRemoteAlarm(alarmId: String) = error("unused")
        override suspend fun retryFailedRemoteAlarm(alarmId: String, deviceId: String) = error("unused")
        override suspend fun listRemoteAlarms(request: ListRemoteAlarmsRequestDto) = error("unused")
        override suspend fun getRemoteAlarm(alarmId: String) = error("unused")
        override suspend fun getAlarmTimeline(alarmId: String) = error("unused")
    }

    private fun item(version: Long = 1L, xid: String = "100", status: String = "scheduled") =
        SenderRemoteAlarmPageItemDto(
            alarmId = alarm1, role = "sent", requestedByUserId = userA, recipientUserId = recipient,
            circleId = null, scheduledAt = "2026-12-28T07:00:00Z", timezoneId = "UTC", label = "Wake",
            confirmationMethod = "maths", status = status, stateVersion = version,
            requestExpiresAt = "2026-12-28T06:55:00Z", deviceScheduledAt = "2026-12-27T01:00:01Z",
            followUpEnabled = false, followUpDelayMinutes = null, triggeredAt = null, stoppedAt = null,
            confirmedAt = null, cancellationRequestedAt = null, cancelledAt = null,
            createdAt = "2026-12-27T01:00:00Z", updatedAt = "2026-12-27T01:00:00Z", lastChangeXid = xid,
        )

    private fun harness(
        api: RemoteAlarmApi,
        authUser: () -> String? = { userA },
        store: InMemoryStore = InMemoryStore(lastActiveUserId = userA),
    ): Triple<SenderAlarmRefreshCoordinator, SimpleDao, AccountTransitionBarrier> {
        val dao = SimpleDao()
        val lockManager = RemoteAlarmStateLockManager()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        lockManager.withExclusiveCleanupLock {
                            dao.refreshStates.clear()
                            dao.sentAlarms.clear()
                        }
                    }
                }
            },
        )
        val auth = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { authUser() } }
        val tx = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        }
        val repo = SenderAlarmRepositoryImpl(dao, tx, barrier, lockManager, auth, fixedClock)
        val coordinator = SenderAlarmRefreshCoordinator(repo, SenderAlarmFullRefreshFetcher(api), barrier, auth)
        return Triple(coordinator, dao, barrier)
    }

    @Test
    fun requestDuringActivePass_drainsInTwoPasses_andEnforcesMaxDrainPassCap() = runBlocking {
        val passCounter = AtomicInteger(0)
        lateinit var coordinator: SenderAlarmRefreshCoordinator
        val api = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    val p = passCounter.incrementAndGet()
                    if (p == 1) {
                        // Simulate a new refresh arriving mid-pass 1 (req 1 -> 2).
                        coordinator.requestRefresh(userA)
                    }
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(item(version = p.toLong(), xid = "${100 + p}")), false, baseXmin = "100", p1EndXmax = "105"))
                }
                ListSenderAlarmsPageModeWire.WINDOW -> {
                    AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (coord, dao, _) = harness(api)
        coordinator = coord

        assertTrue(coord.requestRefresh(userA) is AppResult.Success)
        val outcome = coord.refreshIfPending(userA, maxDrainPasses = 3)
        assertTrue(outcome is SenderRefreshOutcome.Completed)
        val done = outcome as SenderRefreshOutcome.Completed
        assertEquals(2, done.passesCompleted)
        assertEquals(2L, done.latestState.completedGeneration)
        assertEquals(2L, done.latestState.requestedGeneration)
        assertEquals(2L, dao.getSentAlarm(userA, alarm1)!!.stateVersion)

        // Now verify maxDrainPasses = 3 returns MorePendingAfterPassCap while leaving pending intent intact.
        val capApi = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    coordinator.requestRefresh(userA) // continuously bump requestedGeneration
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(item()), false, baseXmin = "100", p1EndXmax = "105"))
                }
                ListSenderAlarmsPageModeWire.WINDOW -> {
                    AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (capCoord, capDao, _) = harness(capApi)
        coordinator = capCoord
        capCoord.requestRefresh(userA)
        val capOutcome = capCoord.refreshIfPending(userA, maxDrainPasses = 3)
        assertTrue(capOutcome is SenderRefreshOutcome.MorePendingAfterPassCap)
        assertEquals(3, (capOutcome as SenderRefreshOutcome.MorePendingAfterPassCap).passesCompleted)
        assertTrue(capDao.getRefreshState(userA)!!.requestedGeneration > capDao.getRefreshState(userA)!!.completedGeneration)
    }

    @Test
    fun transientAndIncompleteSnapshotFailuresPreservePendingIntentAndRestartFromBasePage1() = runBlocking {
        var attempt = 0
        val api = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    attempt++
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(item()), false, baseXmin = "100", p1EndXmax = "106"))
                }
                ListSenderAlarmsPageModeWire.WINDOW -> when (attempt) {
                    // Attempt 1: F2 incomplete coverage (window_upper_xid=100 < p1_end_xmax=106)
                    1 -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "100"))
                    // Attempt 2: transient network error mid-window
                    2 -> AppResult.Failure(AppError.NetworkUnavailable)
                    // Attempt 3: clean complete snapshot
                    else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (coord, dao, _) = harness(api)
        coord.requestRefresh(userA)

        val r1 = coord.refreshIfPending(userA)
        assertTrue(r1 is SenderRefreshOutcome.RetryableFailure)
        assertEquals(0L, dao.getRefreshState(userA)!!.completedGeneration)
        assertTrue(dao.sentAlarms.isEmpty())

        val r2 = coord.refreshIfPending(userA)
        assertTrue(r2 is SenderRefreshOutcome.RetryableFailure)
        assertEquals(0L, dao.getRefreshState(userA)!!.completedGeneration)
        assertTrue(dao.sentAlarms.isEmpty())

        val r3 = coord.refreshIfPending(userA)
        assertTrue(r3 is SenderRefreshOutcome.Completed)
        assertEquals(1L, dao.getRefreshState(userA)!!.completedGeneration)
        assertEquals(1, dao.sentAlarms.size)
        // Verify each retry restarted at BASE with null cursors
        val baseCalls = api.requests.filter { it.mode == ListSenderAlarmsPageModeWire.BASE }
        assertEquals(3, baseCalls.size)
        assertTrue(baseCalls.all { it.cursorCreatedAt == null && it.cursorId == null })
    }

    @Test
    fun duplicateConcurrentRunsSerializeAndAuthFailureFailsClosed() = runBlocking {
        val baseStarted = CompletableDeferred<Unit>()
        val releaseBase = CompletableDeferred<Unit>()
        val baseCount = AtomicInteger(0)
        val api = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    baseCount.incrementAndGet()
                    baseStarted.complete(Unit)
                    releaseBase.await()
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(item()), false, baseXmin = "100", p1EndXmax = "105"))
                }
                ListSenderAlarmsPageModeWire.WINDOW -> {
                    AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (coord, _, _) = harness(api)
        coord.requestRefresh(userA)

        withTimeout(5_000L) {
            val j1 = async(Dispatchers.Default) { coord.refreshIfPending(userA) }
            baseStarted.await()
            val j2 = async(Dispatchers.Default) { coord.refreshIfPending(userA) }
            releaseBase.complete(Unit)
            val o1 = j1.await()
            val o2 = j2.await()
            assertTrue(o1 is SenderRefreshOutcome.Completed)
            assertTrue(o2 is SenderRefreshOutcome.UpToDate)
            assertEquals(1, baseCount.get())
        }

        // Auth failure (Unauthorized) returns FailedUnauthenticated and preserves pending state.
        val unauthApi = FakeApi { AppResult.Failure(AppError.Unauthorized) }
        val (unauthCoord, unauthDao, _) = harness(unauthApi)
        unauthCoord.requestRefresh(userA)
        assertTrue(unauthCoord.refreshIfPending(userA) is SenderRefreshOutcome.FailedUnauthenticated)
        assertEquals(0L, unauthDao.getRefreshState(userA)!!.completedGeneration)
    }

    @Test
    fun accountSwitchDuringSuspendedNetworkFetch_doesNotDeadlockAndDiscardsStaleSnapshot() = runBlocking {
        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        var authUser: String? = userA
        val store = InMemoryStore(lastActiveUserId = userA)

        val api = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    fetchStarted.complete(Unit)
                    releaseFetch.await()
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(item()), false, baseXmin = "100", p1EndXmax = "105"))
                }
                ListSenderAlarmsPageModeWire.WINDOW -> {
                    AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (coord, dao, barrier) = harness(api, authUser = { authUser }, store = store)
        coord.requestRefresh(userA)

        withTimeout(5_000L) {
            val refreshJob = async(Dispatchers.Default) { coord.refreshIfPending(userA) }
            fetchStarted.await()

            // Switch account WHILE network fetch is suspended -> proves no security/DB lock held during HTTP!
            authUser = userB
            assertEquals(BarrierResult.Clean, barrier.ensureReadyForAccount(userB))

            releaseFetch.complete(Unit)
            assertEquals(SenderRefreshOutcome.SkippedAccountFence, refreshJob.await())
            assertTrue(dao.sentAlarms.isEmpty())
            assertTrue(dao.refreshStates.isEmpty())
        }
    }

    @Test
    fun epochRolloverDuringActivePass_doesNotClobberNewEpochAndConvergesOnPass2() = runBlocking {
        val baseCalls = AtomicInteger(0)
        lateinit var daoRef: SimpleDao
        val api = FakeApi { req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> {
                    val call = baseCalls.incrementAndGet()
                    if (call == 1) {
                        // Roll over mid-fetch from (0, MAX) to (1, 1, completed=0)
                        daoRef.refreshStates[userA] = daoRef.refreshStates[userA]!!.copy(
                            generationEpoch = 1L,
                            requestedGeneration = 1L,
                            completedGeneration = 0L,
                        )
                    }
                    AppResult.Success(
                        ListSenderAlarmsPageResponseDto("base", listOf(item(version = call.toLong(), xid = "${100 + call}")), false, baseXmin = "100", p1EndXmax = "105"),
                    )
                }
                ListSenderAlarmsPageModeWire.WINDOW -> {
                    AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "100", windowUpperXid = "106"))
                }
            }
        }
        val (coord, dao, _) = harness(api)
        daoRef = dao
        dao.refreshStates[userA] = SenderRefreshStateEntity(
            ownerUserId = userA, generationEpoch = 0L, requestedGeneration = Long.MAX_VALUE,
            completedGeneration = 0L, updatedAtEpochMs = 1L,
        )

        val outcome = coord.refreshIfPending(userA, maxDrainPasses = 3)
        assertTrue(outcome is SenderRefreshOutcome.Completed)
        val done = outcome as SenderRefreshOutcome.Completed
        assertEquals(2, done.passesCompleted)
        assertEquals(1L, done.latestState.generationEpoch)
        assertEquals(1L, done.latestState.requestedGeneration)
        assertEquals(1L, done.latestState.completedGeneration)
    }
}

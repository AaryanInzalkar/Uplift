package com.uplift.app.platform.alarm.remote

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.DeviceEnvironment
import com.uplift.app.core.notifications.DeviceEnvironmentProvider
import com.uplift.app.core.notifications.FcmAlarmPayload
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.notifications.Stage6FcmDataIngressPort
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import com.uplift.app.data.remote.api.DeviceRegistrationApi
import com.uplift.app.data.remote.api.SenderAlarmFullRefreshFetcher
import com.uplift.app.data.remote.dto.RegisterDeviceResponseDto
import com.uplift.app.data.repository.DeviceRepositoryImpl
import com.uplift.app.data.repository.SenderAlarmRepositoryImpl
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.SenderAlarmRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SenderAlarmForegroundRefreshTriggerTest {

    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"
    private val deviceIdA = "33333333-3333-4333-8333-333333333333"
    private val alarmId = "44444444-4444-4444-8444-444444444444"
    private val deliveryId = "55555555-5555-4555-8555-555555555555"

    private class MutableClock(
        initialEpochMs: Long = 1_767_000_000_000L,
        private val zoneId: ZoneId = ZoneOffset.UTC,
    ) : Clock() {
        val epochMs = AtomicLong(initialEpochMs)

        override fun getZone(): ZoneId = zoneId
        override fun withZone(zone: ZoneId): Clock = MutableClock(epochMs.get(), zone)
        override fun instant(): Instant = Instant.ofEpochMilli(epochMs.get())
    }

    private class InMemoryBarrierStore(
        isCleanupInProgress: Boolean = false,
        lastActiveUserId: String? = null,
        failedStageName: String? = null,
    ) : BarrierStateStore {
        private val lock = Any()

        @Volatile
        override var isCleanupInProgress: Boolean = isCleanupInProgress

        @Volatile
        override var lastActiveUserId: String? = lastActiveUserId

        @Volatile
        override var failedStageName: String? = failedStageName

        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            synchronized(lock) {
                isCleanupInProgress = cleanupInProgress
                this.lastActiveUserId = lastActiveUserId
                this.failedStageName = failedStageName
                return true
            }
        }
    }

    private class InMemorySenderRemoteAlarmDao : SenderRemoteAlarmDao {
        private val mutex = Mutex()
        val refreshStates = MutableStateFlow<Map<String, SenderRefreshStateEntity>>(emptyMap())
        val sentAlarms = MutableStateFlow<Map<Pair<String, String>, CachedSentRemoteAlarmEntity>>(emptyMap())

        override suspend fun getRefreshState(ownerUserId: String): SenderRefreshStateEntity? =
            refreshStates.value[ownerUserId]

        override fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshStateEntity?> =
            refreshStates.map { it[ownerUserId] }

        override suspend fun insertRefreshStateIgnore(entity: SenderRefreshStateEntity): Long = mutex.withLock {
            if (entity.ownerUserId in refreshStates.value) return@withLock -1L
            refreshStates.value = refreshStates.value + (entity.ownerUserId to entity)
            1L
        }

        override suspend fun upsertRefreshState(entity: SenderRefreshStateEntity) = mutex.withLock {
            refreshStates.value = refreshStates.value + (entity.ownerUserId to entity)
        }

        override suspend fun acknowledgeCompletedGeneration(
            ownerUserId: String,
            expectedEpoch: Long,
            completedGeneration: Long,
            baseXmin: String,
            p1EndXmax: String,
            windowUpperXid: String,
            completedAtEpochMs: Long,
        ): Int = mutex.withLock {
            val existing = refreshStates.value[ownerUserId] ?: return@withLock 0
            if (
                existing.generationEpoch != expectedEpoch ||
                existing.completedGeneration >= completedGeneration ||
                completedGeneration > existing.requestedGeneration
            ) {
                return@withLock 0
            }
            refreshStates.value = refreshStates.value + (
                ownerUserId to existing.copy(
                    completedGeneration = completedGeneration,
                    lastBaseXmin = baseXmin,
                    lastP1EndXmax = p1EndXmax,
                    lastWindowUpperXid = windowUpperXid,
                    lastCompletedAtEpochMs = completedAtEpochMs,
                    updatedAtEpochMs = completedAtEpochMs,
                )
                )
            1
        }

        override suspend fun countAllRefreshStates(): Int = refreshStates.value.size

        override fun observeSentAlarms(ownerUserId: String): Flow<List<CachedSentRemoteAlarmEntity>> =
            sentAlarms.map { map -> map.values.filter { it.ownerUserId == ownerUserId } }

        override suspend fun getSentAlarmsForUser(ownerUserId: String): List<CachedSentRemoteAlarmEntity> =
            sentAlarms.value.values.filter { it.ownerUserId == ownerUserId }

        override suspend fun getSentAlarm(ownerUserId: String, alarmId: String): CachedSentRemoteAlarmEntity? =
            sentAlarms.value[ownerUserId to alarmId]

        override suspend fun getSentAlarmIdsForUser(ownerUserId: String): List<String> =
            getSentAlarmsForUser(ownerUserId).map { it.alarmId }

        override suspend fun upsertSentAlarms(entities: List<CachedSentRemoteAlarmEntity>) = mutex.withLock {
            val next = sentAlarms.value.toMutableMap()
            entities.forEach { next[it.ownerUserId to it.alarmId] = it }
            sentAlarms.value = next
        }

        override suspend fun deleteSentAlarmsByIds(ownerUserId: String, alarmIds: List<String>): Int = 0

        override suspend fun deleteAllSentAlarmsForUser(ownerUserId: String): Int = mutex.withLock {
            val before = sentAlarms.value.size
            sentAlarms.value = sentAlarms.value.filterKeys { it.first != ownerUserId }
            before - sentAlarms.value.size
        }

        override suspend fun countAllSentAlarms(): Int = sentAlarms.value.size
    }

    private class FakeWorkManagerClient(
        @Volatile var statesToReturn: List<WorkInfo.State> = emptyList(),
        @Volatile var enqueueException: Throwable? = null,
        @Volatile var onEnqueue: ((String) -> Unit)? = null,
    ) : SenderRefreshWorkManagerClient {
        data class EnqueueCall(
            val uniqueWorkName: String,
            val policy: ExistingWorkPolicy,
            val request: OneTimeWorkRequest,
        )

        private val lock = Any()
        val enqueueCalls = mutableListOf<EnqueueCall>()
        val cancelledTags = mutableListOf<String>()

        override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> =
            statesToReturn

        override suspend fun enqueueUniqueWork(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            enqueueException?.let { throw it }
            synchronized(lock) {
                enqueueCalls += EnqueueCall(uniqueWorkName, policy, request)
            }
            onEnqueue?.invoke(uniqueWorkName)
        }

        override suspend fun cancelAllWorkByTag(tag: String) {
            synchronized(lock) {
                cancelledTags += tag
            }
        }
    }

    private class InMemoryDeviceIdentityStore : DeviceIdentityStore {
        private val ref = AtomicReference<StoredDeviceIdentity?>(null)
        override fun getIdentity(): StoredDeviceIdentity? = ref.get()
        override fun getForUser(ownerUserId: String): StoredDeviceIdentity? {
            val normalized = ownerUserId.trim()
            if (normalized.isEmpty()) return null
            val current = ref.get() ?: return null
            return current.takeIf { it.ownerUserId == normalized }
        }
        override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
            ref.set(identity)
            return true
        }
        override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean = false
        override fun clear(): Boolean {
            ref.set(null)
            return true
        }
    }

    private class DirectTransactionRunner : AlarmTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
    }

    private class TestHarness(
        initialUser: String? = "11111111-1111-4111-8111-111111111111",
        lastActiveUserId: String? = initialUser,
        cleanupInProgress: Boolean = false,
        initialWallMs: Long = 1_767_000_000_000L,
        initialMonoMs: Long = 100_000L,
    ) {
        val currentAuthUser = AtomicReference<String?>(initialUser)
        val wallClock = MutableClock(initialWallMs)
        val monoMs = AtomicLong(initialMonoMs)
        val barrierStore = InMemoryBarrierStore(cleanupInProgress, lastActiveUserId)
        val dao = InMemorySenderRemoteAlarmDao()
        val lockManager = RemoteAlarmStateLockManager()
        val fakeWorkClient = FakeWorkManagerClient()
        val scheduler = WorkManagerSenderAlarmRefreshScheduler(fakeWorkClient)
        val authRepository: AuthRepository = mockk {
            every { currentUserIdOrNull() } answers { currentAuthUser.get() }
        }
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        scheduler.cancelSenderRefreshWorkBestEffort(barrierStore.lastActiveUserId)
                    } else if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        lockManager.withExclusiveCleanupLock {
                            dao.refreshStates.value = emptyMap()
                            dao.sentAlarms.value = emptyMap()
                        }
                    }
                }
            },
        )
        val repository = SenderAlarmRepositoryImpl(
            dao = dao,
            transactionRunner = DirectTransactionRunner(),
            accountTransitionBarrier = barrier,
            lockManager = lockManager,
            authRepository = authRepository,
            clock = wallClock,
        )
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun newTrigger(
            repo: SenderAlarmRepository = repository,
            sched: SenderAlarmRefreshScheduler = scheduler,
            scope: CoroutineScope = appScope,
            freshnessMs: Long = DefaultSenderAlarmForegroundRefreshTrigger.DEFAULT_FRESHNESS_WINDOW_MS,
            cooldownMs: Long = DefaultSenderAlarmForegroundRefreshTrigger.DEFAULT_MIN_TRIGGER_INTERVAL_MS,
        ) = DefaultSenderAlarmForegroundRefreshTrigger(
            senderAlarmRepository = repo,
            senderAlarmRefreshScheduler = sched,
            accountTransitionBarrier = barrier,
            authRepository = authRepository,
            clock = wallClock,
            applicationScope = scope,
            monotonicTimeMs = { monoMs.get() },
            freshnessWindowMs = freshnessMs,
            minTriggerIntervalMs = cooldownMs,
        )

        fun close() {
            appScope.cancel()
        }
    }

    private fun statusUpdated(owner: String) = FcmAlarmPayload.StatusUpdated(
        alarmId = alarmId,
        deliveryId = deliveryId,
        dedupKey = "status_updated:$alarmId:v2",
        stateVersion = 2,
        recipientUserId = owner,
        sentAtIso = "2026-12-29T05:00:00Z",
    )

    // 1. Empty ledger causes one generation request and one enqueue.
    @Test
    fun emptyLedger_requestsGenerationAndEnqueuesOnce() = runTest {
        val h = TestHarness()
        try {
            val trigger = h.newTrigger()
            val outcome = trigger.triggerIfNeeded()

            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, outcome)
            val state = h.dao.getRefreshState(ownerA)!!
            assertEquals(0L, state.generationEpoch)
            assertEquals(1L, state.requestedGeneration)
            assertEquals(0L, state.completedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
            assertEquals(
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                h.fakeWorkClient.enqueueCalls.single().policy,
            )
            assertEquals(
                WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerA),
                h.fakeWorkClient.enqueueCalls.single().uniqueWorkName,
            )
        } finally {
            h.close()
        }
    }

    // 2. Fresh ledger returns SkippedFresh.
    @Test
    fun freshLedger_returnsSkippedFreshWithoutRequestOrEnqueue() = runTest {
        val h = TestHarness()
        try {
            val now = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 2L,
                    completedGeneration = 2L,
                    lastCompletedAtEpochMs = now - 60_000L,
                    updatedAtEpochMs = now - 60_000L,
                ),
            )
            val trigger = h.newTrigger()
            val outcome = trigger.triggerIfNeeded()

            assertEquals(ForegroundRefreshTriggerOutcome.SkippedFresh, outcome)
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 3. Fresh ledger does not record cooldown.
    @Test
    fun freshLedger_doesNotRecordCooldown() = runTest {
        val h = TestHarness()
        try {
            val baseWall = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 1L,
                    completedGeneration = 1L,
                    lastCompletedAtEpochMs = baseWall - 299_000L,
                    updatedAtEpochMs = baseWall - 299_000L,
                ),
            )
            val trigger = h.newTrigger()

            assertEquals(ForegroundRefreshTriggerOutcome.SkippedFresh, trigger.triggerIfNeeded())
            // Advance wall clock past 5 minutes while monotonic clock advances only 100ms (< 15s cooldown).
            h.wallClock.epochMs.addAndGet(2_000L)
            h.monoMs.addAndGet(100L)

            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 4. Stale ledger causes a generation request and enqueue.
    @Test
    fun staleLedger_atOrBeyondFreshnessWindow_requestsAndEnqueues() = runTest {
        val h = TestHarness()
        try {
            val now = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 3L,
                    completedGeneration = 3L,
                    lastCompletedAtEpochMs = now - 300_000L,
                    updatedAtEpochMs = now - 300_000L,
                ),
            )
            val trigger = h.newTrigger()
            val outcome = trigger.triggerIfNeeded()

            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, outcome)
            assertEquals(4L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 5. Backward wall-clock jump is treated as stale.
    @Test
    fun backwardWallClockJump_isTreatedAsStale() = runTest {
        val h = TestHarness()
        try {
            val now = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 1L,
                    completedGeneration = 1L,
                    lastCompletedAtEpochMs = now + 120_000L, // Future relative to wall clock
                    updatedAtEpochMs = now + 120_000L,
                ),
            )
            val trigger = h.newTrigger()
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 6. Rapid foreground calls are suppressed by monotonic cooldown.
    @Test
    fun rapidForegroundCalls_suppressedByMonotonicCooldownUntilElapsed() = runTest {
        val h = TestHarness()
        try {
            val trigger = h.newTrigger()
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())

            h.monoMs.addAndGet(14_999L)
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedCooldown, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)

            h.monoMs.addAndGet(1L) // exactly 15,000ms elapsed
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(2, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 7. Pending recovery does not increment requested generation.
    @Test
    fun pendingRecovery_enqueuesWithoutIncrementingRequestedGeneration() = runTest {
        val h = TestHarness()
        try {
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 3L,
                    completedGeneration = 1L,
                    lastCompletedAtEpochMs = h.wallClock.epochMs.get(),
                    updatedAtEpochMs = h.wallClock.epochMs.get(),
                ),
            )
            val trigger = h.newTrigger()
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery, trigger.triggerIfNeeded())
            assertEquals(3L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 8 & 9. RUNNING worker permits first follow-up enqueue; subsequent rapid attempt is cooldown-suppressed.
    @Test
    fun runningWorker_permitsFirstFollowUpAndCooldownSuppressesSecondRapidAttempt() = runTest {
        val h = TestHarness()
        try {
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 2L,
                    completedGeneration = 1L,
                    updatedAtEpochMs = h.wallClock.epochMs.get(),
                ),
            )
            h.fakeWorkClient.statesToReturn = listOf(WorkInfo.State.RUNNING)
            val trigger = h.newTrigger()

            // Test 8: first foreground enqueue proceeds despite RUNNING worker (required for liveness).
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery, trigger.triggerIfNeeded())
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
            assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, h.fakeWorkClient.enqueueCalls.single().policy)
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)

            // Test 9: immediate second foreground attempt is suppressed by monotonic cooldown.
            h.monoMs.addAndGet(5_000L)
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedCooldown, trigger.triggerIfNeeded())
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 10. ENQUEUED worker coalesces repeated requests without generation inflation.
    @Test
    fun enqueuedWorkerDuringBackoff_coalescesRepeatedForegroundEventsWithoutInflation() = runTest {
        val h = TestHarness()
        try {
            val trigger = h.newTrigger()
            // Initial empty-ledger trigger commits req=1 and enqueues work.
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)

            // WorkManager now holds ENQUEUED work (e.g., sitting in exponential backoff).
            h.fakeWorkClient.statesToReturn = listOf(WorkInfo.State.ENQUEUED)

            repeat(3) {
                h.monoMs.addAndGet(20_000L) // past 15s cooldown every time
                assertEquals(ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery, trigger.triggerIfNeeded())
            }
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 11. Process recreation preserves durable pending state and does not duplicate work.
    @Test
    fun processRecreation_preservesDurablePendingStateWithoutDuplicateWorkOrInflation() = runTest {
        val h = TestHarness()
        try {
            val firstProcessTrigger = h.newTrigger()
            assertEquals(
                ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh,
                firstProcessTrigger.triggerIfNeeded(),
            )
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)

            // Simulate process death & cold restart: brand-new trigger instance (no in-memory cooldown),
            // same persisted Room ledger (req=1, comp=0), same persisted WorkManager ENQUEUED job.
            h.fakeWorkClient.statesToReturn = listOf(WorkInfo.State.ENQUEUED)
            val restartedTrigger = h.newTrigger()
            assertEquals(
                ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery,
                restartedTrigger.triggerIfNeeded(),
            )
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 12. FCM and foreground concurrency does not lose generation updates.
    @Test
    fun fcmAndForegroundConcurrency_preservesAllGenerationUpdates() = runBlocking {
        val h = TestHarness()
        try {
            val coordinator = SenderAlarmRefreshCoordinator(
                repository = h.repository,
                fullRefreshFetcher = mockk<SenderAlarmFullRefreshFetcher>(relaxed = true),
                accountTransitionBarrier = h.barrier,
                authRepository = h.authRepository,
            )
            val fcmPort = Stage6FcmDataIngressPort(
                senderAlarmRefreshCoordinator = coordinator,
                senderAlarmRefreshScheduler = h.scheduler,
                recipientFcmCommandIngress = mockk(relaxed = true),
                accountTransitionBarrier = h.barrier,
                authRepository = h.authRepository,
            )

            // Subcase A: fresh ledger read -> SkippedFresh, followed immediately by FCM -> req advances cleanly.
            val now = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 1L,
                    completedGeneration = 1L,
                    lastCompletedAtEpochMs = now - 10_000L,
                    updatedAtEpochMs = now - 10_000L,
                ),
            )
            val trigger = h.newTrigger()
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedFresh, trigger.triggerIfNeeded())
            fcmPort.onValidAlarmPayload(statusUpdated(ownerA))
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)

            // Subcase B: concurrent stale foreground trigger + burst of FCM updates -> zero lost increments.
            h.wallClock.epochMs.addAndGet(400_000L)
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 2L,
                    completedGeneration = 2L,
                    lastCompletedAtEpochMs = now,
                    updatedAtEpochMs = now,
                ),
            )
            val fgJob = async(Dispatchers.IO) { trigger.triggerIfNeeded() }
            val fcmJobs = (1..5).map {
                async(Dispatchers.IO) { fcmPort.onValidAlarmPayload(statusUpdated(ownerA)) }
            }
            val fgOutcome = fgJob.await()
            fcmJobs.awaitAll()

            val finalReq = h.dao.getRefreshState(ownerA)!!.requestedGeneration
            val expectedMin = if (fgOutcome == ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh) 8L else 7L
            assertEquals(expectedMin, finalReq)
        } finally {
            h.close()
        }
    }

    // 13. Account A to B transition fails stale Account A operations closed.
    @Test
    fun accountSwitchMidTrigger_failsStaleAccountAClosedBeforeEnqueue() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val enteredRequest = CompletableDeferred<Unit>()
            val releaseRequest = CompletableDeferred<Unit>()
            val suspendingRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
                    val result = h.repository.requestRefresh(expectedOwnerUserId)
                    if (expectedOwnerUserId == ownerA) {
                        enteredRequest.complete(Unit)
                        releaseRequest.await()
                    }
                    return result
                }
            }
            val trigger = h.newTrigger(repo = suspendingRepo)
            val jobA = async(Dispatchers.IO) { trigger.triggerIfNeeded() }

            enteredRequest.await()
            // Perform complete A -> B switch (cleanup finishes; isCleanupPending becomes false again).
            h.currentAuthUser.set(ownerB)
            h.barrier.ensureReadyForAccount(ownerB)
            releaseRequest.complete(Unit)

            assertEquals(ForegroundRefreshTriggerOutcome.SkippedAccountFence, jobA.await())
            assertTrue(
                "Account A must not be enqueued after A->B transition completes",
                h.fakeWorkClient.enqueueCalls.none {
                    it.uniqueWorkName == WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerA)
                },
            )
            // Account B must still succeed immediately with zero cooldown contamination.
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(
                WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerB),
                h.fakeWorkClient.enqueueCalls.last().uniqueWorkName,
            )
        } finally {
            h.close()
        }
    }

    // 14. Concurrent Account A and B triggers do not contaminate cooldown.
    @Test
    fun concurrentAccountAAndBTriggers_doNotContaminateCooldown() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val trigger = h.newTrigger()
            // Account A dispatches first.
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())

            // Switch immediately to Account B within the 15s cooldown window.
            h.monoMs.addAndGet(100L)
            h.currentAuthUser.set(ownerB)
            h.barrier.ensureReadyForAccount(ownerB)

            // Account B must dispatch cleanly (not suppressed by Account A's cooldown).
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            // Repeated call for Account B within 15s IS suppressed by Account B's cooldown.
            h.monoMs.addAndGet(100L)
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedCooldown, trigger.triggerIfNeeded())

            val names = h.fakeWorkClient.enqueueCalls.map { it.uniqueWorkName }
            assertEquals(
                listOf(
                    WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerA),
                    WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerB),
                ),
                names,
            )
        } finally {
            h.close()
        }
    }

    // 15. Logout during trigger fails closed.
    @Test
    fun logoutDuringTrigger_failsClosedWithoutEnqueue() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val enteredRequest = CompletableDeferred<Unit>()
            val releaseRequest = CompletableDeferred<Unit>()
            val suspendingRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
                    val res = h.repository.requestRefresh(expectedOwnerUserId)
                    enteredRequest.complete(Unit)
                    releaseRequest.await()
                    return res
                }
            }
            val trigger = h.newTrigger(repo = suspendingRepo)
            val triggerJob = async(Dispatchers.IO) { trigger.triggerIfNeeded() }

            enteredRequest.await()
            val logoutJob = async(Dispatchers.IO) {
                h.barrier.beginLogoutAndCleanup { h.currentAuthUser.set(null) }
            }
            // Wait briefly for barrier dirty flag to commit before releasing requestRefresh.
            while (!h.barrier.isCleanupPending()) {
                kotlinx.coroutines.yield()
            }
            releaseRequest.complete(Unit)

            assertEquals(ForegroundRefreshTriggerOutcome.SkippedAccountFence, triggerJob.await())
            logoutJob.await()
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)
            assertNull(h.dao.getRefreshState(ownerA))
        } finally {
            h.close()
        }
    }

    // 16. Failed requestRefresh does not enqueue or record cooldown.
    @Test
    fun failedRequestRefresh_doesNotEnqueueOrRecordCooldown() = runTest {
        val h = TestHarness()
        try {
            val failOnce = AtomicInteger(0)
            val flakyRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
                    return if (failOnce.getAndIncrement() == 0) {
                        AppResult.Failure(AppError.Unknown("db error"))
                    } else {
                        h.repository.requestRefresh(expectedOwnerUserId)
                    }
                }
            }
            val trigger = h.newTrigger(repo = flakyRepo)

            val first = trigger.triggerIfNeeded()
            assertTrue(first is ForegroundRefreshTriggerOutcome.FailedRequestRefresh)
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)

            // Retry immediately (within 15s cooldown) must succeed.
            h.monoMs.addAndGet(50L)
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 17. Failed enqueue leaves pending state recoverable and does not record cooldown.
    @Test
    fun failedEnqueue_preservesPendingStateAndAllowsImmediateRecovery() = runTest {
        val h = TestHarness()
        try {
            h.fakeWorkClient.enqueueException = IOException("workmanager unavailable")
            val trigger = h.newTrigger()

            val first = trigger.triggerIfNeeded()
            assertTrue(first is ForegroundRefreshTriggerOutcome.FailedDispatch)
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(0L, h.dao.getRefreshState(ownerA)!!.completedGeneration)
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)

            // Recover immediately (within 15s cooldown) without inflating requestedGeneration.
            h.fakeWorkClient.enqueueException = null
            h.monoMs.addAndGet(50L)
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedPendingRecovery, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 18. CancellationException propagates unswallowed.
    @Test
    fun cancellationException_propagatesFromGetStateRequestAndEnqueue() = runTest {
        val h = TestHarness()
        try {
            val cancelGetRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun getRefreshState(ownerUserId: String): SenderRefreshLedgerState? {
                    throw CancellationException("get cancelled")
                }
            }
            try {
                h.newTrigger(repo = cancelGetRepo).triggerIfNeeded()
                fail("Expected CancellationException from getRefreshState")
            } catch (_: CancellationException) {
                // expected
            }

            val cancelReqRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
                    throw CancellationException("request cancelled")
                }
            }
            try {
                h.newTrigger(repo = cancelReqRepo).triggerIfNeeded()
                fail("Expected CancellationException from requestRefresh")
            } catch (_: CancellationException) {
                // expected
            }

            val cancelScheduler = mockk<SenderAlarmRefreshScheduler> {
                coEvery { enqueuePendingRefresh(any()) } throws CancellationException("enqueue cancelled")
            }
            try {
                h.newTrigger(sched = cancelScheduler).triggerIfNeeded()
                fail("Expected CancellationException from enqueuePendingRefresh")
            } catch (_: CancellationException) {
                // expected
            }
        } finally {
            h.close()
        }
    }

    // 19 & 20. Cold-start unauthenticated trigger does not set cooldown; subsequent auth succeeds immediately.
    @Test
    fun coldStartUnauthenticated_doesNotSetCooldownAndNextAuthenticatedCallSucceedsImmediately() = runTest {
        val h = TestHarness(initialUser = null, lastActiveUserId = null)
        try {
            val trigger = h.newTrigger()
            // Test 19: early MainActivity.onStart before restoreSession completes.
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedUnauthenticated, trigger.triggerIfNeeded())
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)

            // Test 20: auth finishes 10ms later (< 15s cooldown).
            h.monoMs.addAndGet(10L)
            h.currentAuthUser.set(ownerA)
            h.barrier.ensureReadyForAccount(ownerA)

            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 21. Concurrent device re-enrollment and foreground refresh do not deadlock.
    @Test
    fun concurrentDeviceReEnrollmentAndForegroundRefresh_completeWithoutDeadlock() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val deviceIdentityStore = InMemoryDeviceIdentityStore()
            val supabaseProvider = mockk<SupabaseClientProvider> {
                every { isConfigured } returns true
            }
            val deviceApi = mockk<DeviceRegistrationApi> {
                coEvery { reEnrollDevice(any()) } coAnswers {
                    kotlinx.coroutines.delay(25L)
                    AppResult.Success(
                        RegisterDeviceResponseDto(
                            deviceId = deviceIdA,
                            isPrimaryAlarmDevice = true,
                            updatedAt = "2026-12-29T05:00:00Z",
                        ),
                    )
                }
            }
            val fcmTokenProvider = mockk<FcmTokenProvider> {
                coEvery { getToken() } returns "fcm-token-value"
            }
            val permissionChecker = mockk<AlarmPermissionChecker> {
                every { areNotificationsEnabled() } returns true
                every { canScheduleExactAlarms() } returns true
            }
            val envProvider = mockk<DeviceEnvironmentProvider> {
                every { current() } returns DeviceEnvironment("Pixel 9", "1.0.0", "16")
            }
            val deviceRepo = DeviceRepositoryImpl(
                clientProvider = supabaseProvider,
                authRepository = h.authRepository,
                accountTransitionBarrier = h.barrier,
                deviceRegistrationApi = deviceApi,
                deviceIdentityStore = deviceIdentityStore,
                fcmTokenProvider = fcmTokenProvider,
                alarmPermissionChecker = permissionChecker,
                deviceEnvironmentProvider = envProvider,
                clock = h.wallClock,
                applicationScope = h.appScope,
                recipientAlarmForegroundSyncTrigger = mockk(relaxed = true),
            )
            val trigger = h.newTrigger()

            withTimeout(5_000L) {
                val reEnrollJob = async(Dispatchers.IO) {
                    deviceRepo.reEnrollRevokedDevice(
                        revokedDeviceId = deviceIdA,
                        reEnrollmentToken = "grant-token-123",
                    )
                }
                val fgJob = async(Dispatchers.IO) {
                    trigger.triggerIfNeeded()
                }
                val reEnrollResult = reEnrollJob.await()
                val fgResult = fgJob.await()

                assertTrue(reEnrollResult is AppResult.Success)
                assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, fgResult)
            }
            coVerify(exactly = 1) { deviceApi.reEnrollDevice(any()) }
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // 22. Application-scope dispatch survives caller ViewModel cancellation.
    @Test
    fun triggerAsync_survivesImmediateCallerScopeCancellation() = runBlocking {
        val h = TestHarness()
        try {
            val enteredRequest = CompletableDeferred<Unit>()
            val releaseRequest = CompletableDeferred<Unit>()
            val completedEnqueue = CompletableDeferred<Unit>()
            val suspendingRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
                    enteredRequest.complete(Unit)
                    releaseRequest.await()
                    return h.repository.requestRefresh(expectedOwnerUserId)
                }
            }
            h.fakeWorkClient.onEnqueue = { completedEnqueue.complete(Unit) }

            val trigger = h.newTrigger(repo = suspendingRepo)
            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val callerJob = callerScope.launch {
                trigger.triggerAsync()
            }
            enteredRequest.await()
            // Simulate AuthBootstrap/Login/VerifyEmail ViewModel destroyed by popUpTo(0).
            callerJob.cancel()
            callerScope.cancel()
            releaseRequest.complete(Unit)

            withTimeout(5_000L) {
                completedEnqueue.await()
            }
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }

    // F1: Unexpected ordinary exception outside triggerIfNeeded()'s inner guarded blocks
    // must not escape triggerAsync() or crash the applicationScope.
    @Test
    fun triggerAsync_catchesUnexpectedPreLockExceptionWithoutCrashingApplicationScope() = runBlocking {
        val h = TestHarness()
        val uncaught = AtomicReference<Throwable?>(null)
        val handler = CoroutineExceptionHandler { _, throwable -> uncaught.set(throwable) }
        val guardedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        try {
            val authCalls = AtomicInteger(0)
            every { h.authRepository.currentUserIdOrNull() } answers {
                if (authCalls.getAndIncrement() == 0) {
                    throw IllegalStateException("unexpected pre-lock auth failure")
                }
                ownerA
            }
            val trigger = h.newTrigger(scope = guardedScope)

            trigger.triggerAsync()
            withTimeout(5_000L) {
                guardedScope.coroutineContext[Job]!!.children.toList().joinAll()
            }

            assertNull("Unexpected exception must not escape applicationScope", uncaught.get())
            assertEquals(0, h.fakeWorkClient.enqueueCalls.size)
            assertNull(h.dao.getRefreshState(ownerA))

            // Must not record cooldown: immediate next call succeeds cleanly.
            h.monoMs.addAndGet(50L)
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            guardedScope.cancel()
            h.close()
        }
    }

    // F2: Stale Account A completing enqueue and recordDispatch AFTER Account B dispatches
    // must never overwrite Account B's newer transition-generation cooldown record.
    @Test
    fun staleAccountACompletingEnqueueAfterAccountB_doesNotOverwriteAccountBCooldown() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val accountAPausedInEnqueue = CompletableDeferred<Unit>()
            val releaseAccountAEnqueue = CompletableDeferred<Unit>()
            val controlledScheduler = object : SenderAlarmRefreshScheduler {
                override suspend fun enqueuePendingRefresh(ownerUserId: String) {
                    if (ownerUserId == ownerA) {
                        accountAPausedInEnqueue.complete(Unit)
                        releaseAccountAEnqueue.await()
                    }
                    h.scheduler.enqueuePendingRefresh(ownerUserId)
                }
            }
            val trigger = h.newTrigger(sched = controlledScheduler)

            // 1-2. Start Account A and pause inside enqueuePendingRefresh AFTER final fence check.
            val jobA = async(Dispatchers.IO) { trigger.triggerIfNeeded() }
            withTimeout(5_000L) { accountAPausedInEnqueue.await() }

            // 3. Complete transition from Account A -> Account B (advances transitionGeneration).
            h.currentAuthUser.set(ownerB)
            h.barrier.ensureReadyForAccount(ownerB)

            // 4-5. Execute Account B trigger and ensure its newer cooldown record is committed.
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerB)!!.requestedGeneration)
            val bWorkName = WorkManagerSenderAlarmRefreshScheduler.uniqueWorkName(ownerB)
            assertEquals(
                1,
                h.fakeWorkClient.enqueueCalls.count { it.uniqueWorkName == bWorkName },
            )

            // 6-7. Release Account A so it finishes enqueue and attempts stale recordDispatch.
            releaseAccountAEnqueue.complete(Unit)
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, jobA.await())

            // 8. Immediately trigger Account B again within the 15s cooldown window.
            h.monoMs.addAndGet(100L)
            assertEquals(ForegroundRefreshTriggerOutcome.SkippedCooldown, trigger.triggerIfNeeded())
            assertEquals(1L, h.dao.getRefreshState(ownerB)!!.requestedGeneration)
            assertEquals(
                1,
                h.fakeWorkClient.enqueueCalls.count { it.uniqueWorkName == bWorkName },
            )
        } finally {
            h.close()
        }
    }

    // F3: Deterministic stale-read -> FCM ingress -> foreground requestRefresh interleaving
    // preserves both serialized generation updates without lost increments or duplicate enqueue.
    @Test
    fun deterministicStaleReadThenFcmIngress_preservesBothSerializedUpdates() = runBlocking {
        val h = TestHarness(initialUser = ownerA, lastActiveUserId = ownerA)
        try {
            val now = h.wallClock.epochMs.get()
            h.dao.upsertRefreshState(
                SenderRefreshStateEntity(
                    ownerUserId = ownerA,
                    generationEpoch = 0L,
                    requestedGeneration = 2L,
                    completedGeneration = 2L,
                    lastCompletedAtEpochMs = now - 400_000L,
                    updatedAtEpochMs = now - 400_000L,
                ),
            )
            val coordinator = SenderAlarmRefreshCoordinator(
                repository = h.repository,
                fullRefreshFetcher = mockk<SenderAlarmFullRefreshFetcher>(relaxed = true),
                accountTransitionBarrier = h.barrier,
                authRepository = h.authRepository,
            )
            val fcmPort = Stage6FcmDataIngressPort(
                senderAlarmRefreshCoordinator = coordinator,
                senderAlarmRefreshScheduler = h.scheduler,
                recipientFcmCommandIngress = mockk(relaxed = true),
                accountTransitionBarrier = h.barrier,
                authRepository = h.authRepository,
            )

            val staleReadCompleted = CompletableDeferred<Unit>()
            val releaseForeground = CompletableDeferred<Unit>()
            val pausedRepo = object : SenderAlarmRepository by h.repository {
                override suspend fun getRefreshState(ownerUserId: String): SenderRefreshLedgerState? {
                    val state = h.repository.getRefreshState(ownerUserId)
                    if (ownerUserId == ownerA) {
                        staleReadCompleted.complete(Unit)
                        releaseForeground.await()
                    }
                    return state
                }
            }
            val trigger = h.newTrigger(repo = pausedRepo)

            // 1-2. Foreground reads stale ledger (req=2, comp=2) and pauses before requestRefresh.
            val fgJob = async(Dispatchers.IO) { trigger.triggerIfNeeded() }
            withTimeout(5_000L) { staleReadCompleted.await() }

            // 3-4. Real FCM ingress runs and commits exactly one generation update (req=3).
            fcmPort.onValidAlarmPayload(statusUpdated(ownerA))
            assertEquals(3L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)

            // Simulate WorkManager retaining the ENQUEUED work created by FCM.
            h.fakeWorkClient.statesToReturn = listOf(WorkInfo.State.ENQUEUED)

            // 5-6. Release foreground so its requestRefresh executes after FCM's commit.
            releaseForeground.complete(Unit)
            assertEquals(ForegroundRefreshTriggerOutcome.DispatchedStaleRefresh, fgJob.await())

            // 7. Both serialized updates are preserved (2 -> 3 by FCM, 3 -> 4 by foreground),
            // and WorkManager coalesced cleanly with zero duplicate enqueue.
            assertEquals(4L, h.dao.getRefreshState(ownerA)!!.requestedGeneration)
            assertEquals(2L, h.dao.getRefreshState(ownerA)!!.completedGeneration)
            assertEquals(1, h.fakeWorkClient.enqueueCalls.size)
        } finally {
            h.close()
        }
    }
}

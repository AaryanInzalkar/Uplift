package com.uplift.app.core.notifications

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.core.security.StoredRevokedDeviceState
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.entity.FcmDeliveryDedupEntity
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import com.uplift.app.platform.alarm.remote.RemoteAlarmSyncScheduler
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class RecipientFcmCommandIngressTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val alarm1 = "33333333-3333-4333-8333-333333333333"
    private val alarm2 = "44444444-4444-4444-8444-444444444444"
    private val delivery1 = "55555555-5555-4555-8555-555555555555"
    private val delivery2 = "66666666-6666-4666-8666-666666666666"
    private val device1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val device2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val sentAt = "2027-01-01T10:00:00Z"
    private val baseNow = Instant.parse("2027-01-01T10:00:00Z")

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = current
    }

    private class InMemoryBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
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

    private class FakeIdentityStore(
        @Volatile var active: StoredDeviceIdentity? = null,
        @Volatile var revoked: StoredRevokedDeviceState? = null,
    ) : DeviceIdentityStore {
        override fun getIdentity(): StoredDeviceIdentity? = active
        override fun getForUser(ownerUserId: String): StoredDeviceIdentity? =
            active?.takeIf { it.ownerUserId.equals(ownerUserId.trim(), ignoreCase = true) }
        override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
            active = identity
            revoked = null
            return true
        }
        override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean {
            val cur = active ?: return false
            if (!cur.ownerUserId.equals(ownerUserId.trim(), ignoreCase = true)) return false
            active = cur.copy(isPrimaryAlarmDevice = isPrimary)
            return true
        }
        override fun clear(): Boolean {
            active = null
            revoked = null
            return true
        }
        override fun getRevokedStateForUser(ownerUserId: String): StoredRevokedDeviceState? =
            revoked?.takeIf { it.ownerUserId.equals(ownerUserId.trim(), ignoreCase = true) }
        override fun markRevoked(ownerUserId: String, revokedDeviceId: String, revokedAtEpochMs: Long): Boolean {
            active = null
            revoked = StoredRevokedDeviceState(ownerUserId, revokedDeviceId, revokedAtEpochMs)
            return true
        }
    }

    /**
     * Thread-safe in-memory fake modeling real SQLite PK (`dedup_key`) `ON CONFLICT IGNORE`
     * semantics and transactional serialization.
     */
    private class AtomicFakeFcmDedupDao(
        private val onPreCheckRead: (suspend (Int) -> Unit)? = null,
        private val onInsertAttempt: (suspend (FcmDeliveryDedupEntity) -> Unit)? = null,
        @Volatile var failNextInsertWith: Throwable? = null,
        @Volatile var simulateWinnerDisappearedOnConflict: Boolean = false,
    ) : FcmDeliveryDedupDao {
        private val map = LinkedHashMap<String, FcmDeliveryDedupEntity>()
        private val readCount = AtomicInteger(0)
        val insertCalls = AtomicInteger(0)
        val deleteExpiredCalls = AtomicInteger(0)

        override suspend fun insertIgnore(entity: FcmDeliveryDedupEntity): Long {
            insertCalls.incrementAndGet()
            onInsertAttempt?.invoke(entity)
            failNextInsertWith?.let {
                failNextInsertWith = null
                throw it
            }
            return synchronized(map) {
                if (entity.dedupKey in map) {
                    if (simulateWinnerDisappearedOnConflict) {
                        map.remove(entity.dedupKey)
                    }
                    -1L
                } else {
                    map[entity.dedupKey] = entity
                    1L
                }
            }
        }

        override suspend fun getByDedupKey(dedupKey: String): FcmDeliveryDedupEntity? {
            val n = readCount.incrementAndGet()
            val row = synchronized(map) { map[dedupKey] }
            onPreCheckRead?.invoke(n)
            return row
        }

        override suspend fun exists(dedupKey: String): Boolean =
            synchronized(map) { dedupKey in map }

        override suspend fun deleteExpiredByDedupKey(dedupKey: String, nowEpochMs: Long): Int {
            deleteExpiredCalls.incrementAndGet()
            return synchronized(map) {
                val cur = map[dedupKey]
                if (cur != null && cur.expiresAtEpochMs <= nowEpochMs) {
                    map.remove(dedupKey)
                    1
                } else {
                    0
                }
            }
        }

        override suspend fun pruneExpired(nowEpochMs: Long): Int = synchronized(map) {
            val keys = map.values.filter { it.expiresAtEpochMs <= nowEpochMs }.map { it.dedupKey }
            keys.forEach { map.remove(it) }
            keys.size
        }

        override suspend fun countAll(): Int = synchronized(map) { map.size }

        fun snapshot(dedupKey: String): FcmDeliveryDedupEntity? = synchronized(map) { map[dedupKey] }
        fun seed(entity: FcmDeliveryDedupEntity) = synchronized(map) { map[entity.dedupKey] = entity }
    }

    private class SerializedTransactionRunner : AlarmTransactionRunner {
        private val txMutex = Mutex()
        override suspend fun <T> runInTransaction(block: suspend () -> T): T =
            txMutex.withLock { block() }
    }

    private class RecordingSyncScheduler(
        private val onEnqueue: (suspend (String, String) -> Unit)? = null,
    ) : RemoteAlarmSyncScheduler {
        val enqueued = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var failNextWith: Throwable? = null

        override suspend fun enqueueReconcileAndFlushForUser(ownerUserId: String, triggerReason: String) {
            onEnqueue?.invoke(ownerUserId, triggerReason)
            failNextWith?.let {
                failNextWith = null
                throw it
            }
            enqueued += ownerUserId to triggerReason
        }

        override suspend fun enqueueOutboxFlushForUser(ownerUserId: String, delayMs: Long) = Unit
        override suspend fun enqueueConfirmationWindowCheckForUser(
            ownerUserId: String,
            alarmId: String,
            deadlineEpochMs: Long,
            nowEpochMs: Long,
        ) = Unit
        override suspend fun cancelRecipientSyncWorkBestEffort(lastActiveUserId: String?) = Unit
    }

    private fun schedulePayload(
        owner: String = userA,
        alarmId: String = alarm1,
        deliveryId: String = delivery1,
        dedupKey: String = "schedule_request:$alarm1:$device1:v1",
        stateVersion: Long = 1L,
    ) = FcmAlarmPayload.ScheduleRequested(
        alarmId = alarmId,
        deliveryId = deliveryId,
        dedupKey = dedupKey,
        stateVersion = stateVersion,
        recipientUserId = owner,
        sentAtIso = sentAt,
        scheduledAtIso = "2027-01-01T12:00:00Z",
        requestExpiresAtIso = "2027-01-01T11:30:00Z",
    )

    private fun cancelPayload(
        owner: String = userA,
        alarmId: String = alarm1,
        deliveryId: String = delivery1,
        dedupKey: String = "cancel_request:$alarm1:$device1:v2",
        stateVersion: Long = 2L,
    ) = FcmAlarmPayload.CancelRequested(
        alarmId = alarmId,
        deliveryId = deliveryId,
        dedupKey = dedupKey,
        stateVersion = stateVersion,
        recipientUserId = owner,
        sentAtIso = sentAt,
    )

    private fun migrationPayload(
        owner: String = userA,
        alarmId: String = alarm1,
        deliveryId: String = delivery1,
        dedupKey: String = "migration_release:$alarm1:$device1:v3",
        stateVersion: Long = 3L,
    ) = FcmAlarmPayload.MigrationRelease(
        alarmId = alarmId,
        deliveryId = deliveryId,
        dedupKey = dedupKey,
        stateVersion = stateVersion,
        recipientUserId = owner,
        sentAtIso = sentAt,
    )

    private fun createHarness(
        owner: String = userA,
        isPrimary: Boolean = true,
        dedupDao: AtomicFakeFcmDedupDao = AtomicFakeFcmDedupDao(),
        scheduler: RecordingSyncScheduler = RecordingSyncScheduler(),
        clock: MutableClock = MutableClock(baseNow),
        barrierStore: InMemoryBarrierStore = InMemoryBarrierStore(lastActiveUserId = owner),
        identityStore: FakeIdentityStore = FakeIdentityStore(
            active = StoredDeviceIdentity(device1, owner, isPrimary),
        ),
        txRunner: AlarmTransactionRunner = SerializedTransactionRunner(),
        lockManager: RemoteAlarmStateLockManager = RemoteAlarmStateLockManager(),
    ): Harness {
        val currentAuth = arrayOf<String?>(owner)
        val authRepo = mockk<AuthRepository> {
            every { currentUserIdOrNull() } answers { currentAuth[0] }
        }
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val ingress = RecipientFcmCommandIngress(
            fcmDedupDao = dedupDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
            syncScheduler = scheduler,
            clock = clock,
        )
        return Harness(ingress, dedupDao, scheduler, clock, barrierStore, barrier, identityStore, lockManager, currentAuth)
    }

    private class Harness(
        val ingress: RecipientFcmCommandIngress,
        val dedupDao: AtomicFakeFcmDedupDao,
        val scheduler: RecordingSyncScheduler,
        val clock: MutableClock,
        val barrierStore: InMemoryBarrierStore,
        val barrier: AccountTransitionBarrier,
        val identityStore: FakeIdentityStore,
        val lockManager: RemoteAlarmStateLockManager,
        val currentAuth: Array<String?>,
    )

    @Test
    fun allThreeRecipientCommands_enqueueBeforeDedupWithExactReasonsAnd48HourRetention() = runTest {
        val events = mutableListOf<String>()
        val dedupDao = AtomicFakeFcmDedupDao(
            onInsertAttempt = { events += "insert:${it.messageType}" },
        )
        val scheduler = RecordingSyncScheduler(
            onEnqueue = { owner, reason -> events += "enqueue:$owner:$reason" },
        )
        val h = createHarness(dedupDao = dedupDao, scheduler = scheduler)

        val commands = listOf(
            schedulePayload(owner = userA.uppercase()) to RecipientFcmCommandIngress.REASON_FCM_SCHEDULE_REQUESTED,
            cancelPayload(owner = userA.uppercase()) to RecipientFcmCommandIngress.REASON_FCM_CANCEL_REQUESTED,
            migrationPayload(owner = userA.uppercase()) to RecipientFcmCommandIngress.REASON_FCM_MIGRATION_RELEASE,
        )

        for ((payload, expectedReason) in commands) {
            events.clear()
            val outcome = h.ingress.handleCommand(payload)
            assertEquals(RecipientFcmIngressOutcome.Enqueued, outcome)
            assertEquals(
                listOf("enqueue:$userA:$expectedReason", "insert:${payload.type.wireValue}"),
                events,
            )
            val saved = h.dedupDao.snapshot(payload.dedupKey)
            assertNotNull(saved)
            assertEquals(userA, saved!!.ownerUserId)
            assertEquals(payload.alarmId, saved.alarmId)
            assertEquals(payload.deliveryId, saved.deliveryId)
            assertEquals(payload.type.wireValue, saved.messageType)
            assertEquals(payload.stateVersion, saved.stateVersion)
            assertEquals(baseNow.toEpochMilli(), saved.receivedAtEpochMs)
            assertEquals(baseNow.toEpochMilli() + RecipientFcmCommandIngress.DEDUP_RETENTION_MS, saved.expiresAtEpochMs)
        }
        assertEquals(3, h.dedupDao.countAll())
    }

    @Test
    fun securityFences_rejectMismatchCleanupRevokedMissingIdentityAndStatusUpdated() = runTest {
        val h = createHarness()

        // 1. Auth mismatch
        h.currentAuth[0] = userB
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        // 2. Null auth
        h.currentAuth[0] = null
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        h.currentAuth[0] = userA
        // 3. Last-active mismatch & null
        h.barrierStore.lastActiveUserId = userB
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        h.barrierStore.lastActiveUserId = null
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        h.barrierStore.lastActiveUserId = userA
        // 4. Cleanup pending
        h.barrierStore.isCleanupInProgress = true
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        h.barrierStore.isCleanupInProgress = false
        // 5. Invalid recipient UUID
        assertEquals(
            RecipientFcmIngressOutcome.RejectedFence,
            h.ingress.handleCommand(schedulePayload(owner = "not-a-uuid")),
        )
        // 6. Revoked device
        h.identityStore.markRevoked(userA, device1, baseNow.toEpochMilli())
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        // 7. Missing device identity
        h.identityStore.clear()
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(schedulePayload()))
        // 8. Sender StatusUpdated rejected if passed directly
        h.identityStore.saveIdentity(StoredDeviceIdentity(device1, userA, true))
        val status = FcmAlarmPayload.StatusUpdated(alarm1, delivery1, "status:$alarm1:v1", 1L, userA, sentAt)
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, h.ingress.handleCommand(status))

        assertTrue(h.scheduler.enqueued.isEmpty())
        assertEquals(0, h.dedupDao.countAll())
    }

    @Test
    fun demotedNonPrimaryDevice_acceptsMigrationReleaseAndCancelRequested() = runTest {
        val h = createHarness(isPrimary = false)

        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(migrationPayload()))
        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(cancelPayload()))
        assertEquals(
            listOf(
                userA to RecipientFcmCommandIngress.REASON_FCM_MIGRATION_RELEASE,
                userA to RecipientFcmCommandIngress.REASON_FCM_CANCEL_REQUESTED,
            ),
            h.scheduler.enqueued,
        )
        assertEquals(2, h.dedupDao.countAll())
    }

    @Test
    fun activeExactDuplicateIgnored_andFastPathConflictsNeverOverwriteWinnerAndPropagateEnqueueFailure() = runTest {
        val h = createHarness()
        val original = schedulePayload(stateVersion = 2_147_483_648L)
        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(original))
        assertEquals(1, h.scheduler.enqueued.size)
        val winner = h.dedupDao.snapshot(original.dedupKey)!!

        // Exact duplicate within 48h -> DuplicateIgnored, zero extra enqueue or write.
        val insertsBefore = h.dedupDao.insertCalls.get()
        h.clock.current = baseNow.plusSeconds(60 * 60)
        assertEquals(RecipientFcmIngressOutcome.DuplicateIgnored, h.ingress.handleCommand(original))
        assertEquals(1, h.scheduler.enqueued.size)
        assertEquals(insertsBefore, h.dedupDao.insertCalls.get())

        // Fast-path conflict on each of the 4 non-owner payload fields (owner tested via seed below).
        val conflicts = listOf(
            schedulePayload(alarmId = alarm2, dedupKey = original.dedupKey, stateVersion = original.stateVersion),
            cancelPayload(dedupKey = original.dedupKey, stateVersion = original.stateVersion),
            schedulePayload(dedupKey = original.dedupKey, stateVersion = original.stateVersion + 1L),
            schedulePayload(deliveryId = delivery2, dedupKey = original.dedupKey, stateVersion = original.stateVersion),
        )
        for (conflict in conflicts) {
            val prevCount = h.scheduler.enqueued.size
            assertEquals(RecipientFcmIngressOutcome.ConflictReconcileEnqueued, h.ingress.handleCommand(conflict))
            assertEquals(prevCount + 1, h.scheduler.enqueued.size)
            assertEquals(userA to RecipientFcmCommandIngress.REASON_FCM_DEDUP_CONFLICT, h.scheduler.enqueued.last())
            assertEquals("Winner row must NEVER be overwritten", winner, h.dedupDao.snapshot(original.dedupKey))
        }

        // Fast-path conflict on ownerUserId mismatch (seeded row belongs to userB under same dedupKey).
        val ownerConflictKey = "shared_owner_conflict_key"
        val userBWinner = FcmDeliveryDedupEntity(
            dedupKey = ownerConflictKey,
            deliveryId = delivery1,
            ownerUserId = userB,
            alarmId = alarm1,
            messageType = FcmAlarmMessageType.ALARM_SCHEDULE_REQUESTED.wireValue,
            stateVersion = 1L,
            receivedAtEpochMs = baseNow.toEpochMilli(),
            expiresAtEpochMs = baseNow.toEpochMilli() + RecipientFcmCommandIngress.DEDUP_RETENTION_MS,
        )
        h.dedupDao.seed(userBWinner)
        assertEquals(
            RecipientFcmIngressOutcome.ConflictReconcileEnqueued,
            h.ingress.handleCommand(schedulePayload(owner = userA, dedupKey = ownerConflictKey)),
        )
        assertEquals(userBWinner, h.dedupDao.snapshot(ownerConflictKey))

        // Fast-path conflict when conflict enqueue fails -> returns EnqueueFailed, NOT ConflictReconcileEnqueued!
        h.scheduler.failNextWith = IOException("WM busy")
        val countBeforeFail = h.scheduler.enqueued.size
        assertEquals(RecipientFcmIngressOutcome.EnqueueFailed, h.ingress.handleCommand(conflicts.first()))
        assertEquals(countBeforeFail, h.scheduler.enqueued.size)
        assertEquals(winner, h.dedupDao.snapshot(original.dedupKey))

        // Subsequent redelivery retries conflict reconciliation and succeeds.
        assertEquals(RecipientFcmIngressOutcome.ConflictReconcileEnqueued, h.ingress.handleCommand(conflicts.first()))
        assertEquals(countBeforeFail + 1, h.scheduler.enqueued.size)
    }

    @Test
    fun expiredDedupRow_isDeletedAndReplacedAfterEnqueue() = runTest {
        val h = createHarness()
        val payload = schedulePayload()
        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(payload))

        // Advance exactly to expiry boundary (expiresAtEpochMs <= nowMs).
        h.clock.current = baseNow.plusMillis(RecipientFcmCommandIngress.DEDUP_RETENTION_MS)
        val newDelivery = payload.copy(deliveryId = delivery2)
        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(newDelivery))
        assertEquals(2, h.scheduler.enqueued.size)
        val replaced = h.dedupDao.snapshot(payload.dedupKey)!!
        assertEquals(delivery2, replaced.deliveryId)
        assertEquals(h.clock.current.toEpochMilli(), replaced.receivedAtEpochMs)
    }

    @Test
    fun enqueueFailureLeavesNoDedupRow_andPersistenceFailureOrAbsentWinnerReturnEnqueuedPersistenceFailed() = runTest {
        val h = createHarness()
        val payload = schedulePayload()

        // 1. Enqueue failure -> EnqueueFailed, zero dedup rows, retry succeeds.
        h.scheduler.failNextWith = IOException("WorkManager unavailable")
        assertEquals(RecipientFcmIngressOutcome.EnqueueFailed, h.ingress.handleCommand(payload))
        assertNull(h.dedupDao.snapshot(payload.dedupKey))

        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(payload))
        assertNotNull(h.dedupDao.snapshot(payload.dedupKey))

        // 2. Persistence failure after successful enqueue -> EnqueuedPersistenceFailed; retry persists cleanly.
        val payload2 = cancelPayload()
        h.dedupDao.failNextInsertWith = IllegalStateException("SQLite disk busy")
        assertEquals(RecipientFcmIngressOutcome.EnqueuedPersistenceFailed, h.ingress.handleCommand(payload2))
        assertEquals(2, h.scheduler.enqueued.size)
        assertNull(h.dedupDao.snapshot(payload2.dedupKey))

        assertEquals(RecipientFcmIngressOutcome.Enqueued, h.ingress.handleCommand(payload2))
        assertNotNull(h.dedupDao.snapshot(payload2.dedupKey))

        // 3. Winner absent after insertIgnore == -1L -> EnqueuedPersistenceFailed.
        val payload3 = migrationPayload()
        val preCheckNullThenDisappear = object : FcmDeliveryDedupDao {
            override suspend fun insertIgnore(entity: FcmDeliveryDedupEntity): Long = -1L
            override suspend fun getByDedupKey(dedupKey: String): FcmDeliveryDedupEntity? = null
            override suspend fun exists(dedupKey: String): Boolean = false
            override suspend fun deleteExpiredByDedupKey(dedupKey: String, nowEpochMs: Long): Int = 0
            override suspend fun pruneExpired(nowEpochMs: Long): Int = 0
            override suspend fun countAll(): Int = 0
        }
        val hDisappear = createHarness()
        val disappearIngress = RecipientFcmCommandIngress(
            fcmDedupDao = preCheckNullThenDisappear,
            transactionRunner = SerializedTransactionRunner(),
            lockManager = RemoteAlarmStateLockManager(),
            accountTransitionBarrier = hDisappear.barrier,
            authRepository = mockk<AuthRepository> {
                every { currentUserIdOrNull() } returns userA
            },
            deviceIdentityStore = hDisappear.identityStore,
            syncScheduler = hDisappear.scheduler,
            clock = hDisappear.clock,
        )
        assertEquals(RecipientFcmIngressOutcome.EnqueuedPersistenceFailed, disappearIngress.handleCommand(payload3))
        assertEquals(1, hDisappear.scheduler.enqueued.size)
    }

    @Test
    fun midFlightDeviceReplacementLogoutAccountSwitch_blockStaleDedupWrite_andEnqueueIsLockFree() = runTest {
        // 1. Device identity replaced between enqueue and dedup persistence -> RejectedFence, 0 writes.
        lateinit var hReplace: Harness
        val replaceScheduler = RecordingSyncScheduler(
            onEnqueue = { _, _ ->
                hReplace.identityStore.saveIdentity(StoredDeviceIdentity(device2, userA, true))
            },
        )
        hReplace = createHarness(scheduler = replaceScheduler)
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, hReplace.ingress.handleCommand(schedulePayload()))
        assertEquals(0, hReplace.dedupDao.countAll())

        // 2. Device revoked between enqueue and dedup persistence -> RejectedFence, 0 writes.
        lateinit var hRevoke: Harness
        val revokeScheduler = RecordingSyncScheduler(
            onEnqueue = { _, _ ->
                hRevoke.identityStore.markRevoked(userA, device1, baseNow.toEpochMilli())
            },
        )
        hRevoke = createHarness(scheduler = revokeScheduler)
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, hRevoke.ingress.handleCommand(schedulePayload()))
        assertEquals(0, hRevoke.dedupDao.countAll())

        // 3. Account switched A -> B between enqueue and dedup persistence -> RejectedFence, 0 stale rows.
        lateinit var hSwitch: Harness
        val switchScheduler = RecordingSyncScheduler(
            onEnqueue = { _, _ ->
                hSwitch.barrier.ensureReadyForAccount(userB)
                hSwitch.currentAuth[0] = userB
            },
        )
        hSwitch = createHarness(scheduler = switchScheduler)
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, hSwitch.ingress.handleCommand(schedulePayload()))
        assertEquals(0, hSwitch.dedupDao.countAll())

        // 4. Lock discipline: withExclusiveCleanupLock MUST be acquirable inside enqueueReconcileAndFlushForUser.
        var exclusiveLockAcquiredDuringEnqueue = false
        val lockManager = RemoteAlarmStateLockManager()
        val lockCheckScheduler = RecordingSyncScheduler(
            onEnqueue = { _, _ ->
                lockManager.withExclusiveCleanupLock {
                    exclusiveLockAcquiredDuringEnqueue = true
                }
            },
        )
        val hLock = createHarness(scheduler = lockCheckScheduler, lockManager = lockManager)
        assertEquals(RecipientFcmIngressOutcome.Enqueued, hLock.ingress.handleCommand(schedulePayload()))
        assertTrue(exclusiveLockAcquiredDuringEnqueue)

        // 5. Concurrent logout during Step 4 blocks Step 5 write cleanly with zero deadlock.
        val enqueueEntered = CompletableDeferred<Unit>()
        val releaseEnqueue = CompletableDeferred<Unit>()
        val concurrentScheduler = RecordingSyncScheduler(
            onEnqueue = { _, _ ->
                enqueueEntered.complete(Unit)
                releaseEnqueue.await()
            },
        )
        val hLogout = createHarness(scheduler = concurrentScheduler)
        val ingressJob = async { hLogout.ingress.handleCommand(schedulePayload()) }
        enqueueEntered.await()
        val logoutJob = async { hLogout.barrier.beginLogoutAndCleanup {} }
        runCurrent()
        releaseEnqueue.complete(Unit)
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, ingressJob.await())
        assertEquals(com.uplift.app.core.security.BarrierResult.Clean, logoutJob.await())
        assertEquals(0, hLogout.dedupDao.countAll())
    }

    @Test
    fun cancellationExceptionPropagatesFromEnqueueAndPersistence() = runTest {
        val h = createHarness()
        h.scheduler.failNextWith = CancellationException("cancel enqueue")
        try {
            h.ingress.handleCommand(schedulePayload())
            fail("Expected CancellationException from enqueue")
        } catch (_: CancellationException) {
            // Expected
        }
        assertEquals(0, h.dedupDao.countAll())

        h.dedupDao.failNextInsertWith = CancellationException("cancel persist")
        try {
            h.ingress.handleCommand(schedulePayload())
            fail("Expected CancellationException from persistence")
        } catch (_: CancellationException) {
            // Expected
        }
    }

    @Test
    fun c1_concurrentIdenticalDeliveries_bothObserveNullPreCheck_exactlyOneInsertedOneDuplicate() = runTest {
        repeat(50) { iteration ->
            val preCheckCount = AtomicInteger(0)
            val bothObservedNull = CompletableDeferred<Unit>()
            val dedupDao = AtomicFakeFcmDedupDao(
                onPreCheckRead = { n ->
                    if (n <= 2) {
                        if (preCheckCount.incrementAndGet() == 2) {
                            bothObservedNull.complete(Unit)
                        }
                        bothObservedNull.await()
                    }
                },
            )
            val h = createHarness(dedupDao = dedupDao)
            val payload = schedulePayload(dedupKey = "c1_identical:$alarm1:$device1:v${iteration + 1}")

            val outcomes = coroutineScope {
                listOf(
                    async { h.ingress.handleCommand(payload) },
                    async { h.ingress.handleCommand(payload) },
                ).awaitAll()
            }

            assertEquals(1, outcomes.count { it == RecipientFcmIngressOutcome.Enqueued })
            assertEquals(1, outcomes.count { it == RecipientFcmIngressOutcome.DuplicateIgnored })
            assertEquals(1, h.dedupDao.countAll())
            assertEquals(payload.deliveryId, h.dedupDao.snapshot(payload.dedupKey)?.deliveryId)
        }
    }

    @Test
    fun c2_concurrentConflictingDeliveries_bothObserveNullPreCheck_winnerPreservedAndConflictReconcileEnqueued() = runTest {
        repeat(50) { iteration ->
            val preCheckCount = AtomicInteger(0)
            val bothObservedNull = CompletableDeferred<Unit>()
            val dedupDao = AtomicFakeFcmDedupDao(
                onPreCheckRead = { n ->
                    if (n <= 2) {
                        if (preCheckCount.incrementAndGet() == 2) {
                            bothObservedNull.complete(Unit)
                        }
                        bothObservedNull.await()
                    }
                },
            )
            val h = createHarness(dedupDao = dedupDao)
            val sharedKey = "c2_conflict:$alarm1:$device1:v${iteration + 1}"
            val p1 = schedulePayload(dedupKey = sharedKey, deliveryId = delivery1, stateVersion = 1L)
            val p2 = cancelPayload(dedupKey = sharedKey, deliveryId = delivery2, stateVersion = 2L)

            val outcomes = coroutineScope {
                listOf(
                    async { h.ingress.handleCommand(p1) },
                    async { h.ingress.handleCommand(p2) },
                ).awaitAll()
            }

            assertEquals(1, outcomes.count { it == RecipientFcmIngressOutcome.Enqueued })
            assertEquals(1, outcomes.count { it == RecipientFcmIngressOutcome.ConflictReconcileEnqueued })
            assertEquals(1, h.dedupDao.countAll())
            assertEquals(
                1,
                h.scheduler.enqueued.count { it == (userA to RecipientFcmCommandIngress.REASON_FCM_DEDUP_CONFLICT) },
            )
            val winner = h.dedupDao.snapshot(sharedKey)!!
            val matchesP1 = winner.deliveryId == delivery1 && winner.messageType == p1.type.wireValue
            val matchesP2 = winner.deliveryId == delivery2 && winner.messageType == p2.type.wireValue
            assertTrue("Winner must match exactly one intact delivery", matchesP1 xor matchesP2)
        }
    }

    @Test
    fun c2_postTransactionConcurrentConflict_handlesEnqueueFailureAndBrokenFenceExplicitly() = runTest {
        // 1. Conflict reconcile enqueue fails -> returns EnqueueFailed (never ignored!), winner preserved.
        val sharedKey = "c2_post_tx_fail"
        val p1 = schedulePayload(dedupKey = sharedKey, deliveryId = delivery1, stateVersion = 1L)
        val p2 = cancelPayload(dedupKey = sharedKey, deliveryId = delivery2, stateVersion = 2L)
        val preCheckCount = AtomicInteger(0)
        val bothPassedPreCheck = CompletableDeferred<Unit>()
        val winnerCommitted = CompletableDeferred<Unit>()
        val dedupDao = AtomicFakeFcmDedupDao(
            onPreCheckRead = { n ->
                if (n <= 2) {
                    if (preCheckCount.incrementAndGet() == 2) bothPassedPreCheck.complete(Unit)
                    bothPassedPreCheck.await()
                }
            },
        )
        var failConflictEnqueue = true
        val scheduler = RecordingSyncScheduler(
            onEnqueue = { _, reason ->
                if (reason == RecipientFcmCommandIngress.REASON_FCM_CANCEL_REQUESTED) {
                    // Hold p2 strictly OUTSIDE txMutex until p1 commits as winner.
                    winnerCommitted.await()
                }
                if (reason == RecipientFcmCommandIngress.REASON_FCM_DEDUP_CONFLICT && failConflictEnqueue) {
                    failConflictEnqueue = false
                    throw IOException("conflict enqueue failed")
                }
            },
        )
        val h = createHarness(dedupDao = dedupDao, scheduler = scheduler)

        val job1 = async {
            val res = h.ingress.handleCommand(p1)
            winnerCommitted.complete(Unit)
            res
        }
        val job2 = async { h.ingress.handleCommand(p2) }
        val r1 = job1.await()
        val r2 = job2.await()
        assertEquals(RecipientFcmIngressOutcome.Enqueued, r1)
        assertEquals(RecipientFcmIngressOutcome.EnqueueFailed, r2)
        assertEquals(delivery1, h.dedupDao.snapshot(sharedKey)?.deliveryId)

        // Retry of p2 now hits fast-path conflict and succeeds.
        assertEquals(RecipientFcmIngressOutcome.ConflictReconcileEnqueued, h.ingress.handleCommand(p2))
        assertEquals(delivery1, h.dedupDao.snapshot(sharedKey)?.deliveryId)

        // 2. Fence breaks between Step 5 ConcurrentConflict and Step 6 -> returns RejectedFence, zero conflict enqueue.
        val sharedKey2 = "c2_post_tx_fence"
        val q1 = schedulePayload(dedupKey = sharedKey2, deliveryId = delivery1, stateVersion = 1L)
        val q2 = cancelPayload(dedupKey = sharedKey2, deliveryId = delivery2, stateVersion = 2L)
        val preCheckCount2 = AtomicInteger(0)
        val bothPassed2 = CompletableDeferred<Unit>()
        val winner2 = CompletableDeferred<Unit>()
        lateinit var hFence: Harness
        val dao2 = AtomicFakeFcmDedupDao(
            onPreCheckRead = { n ->
                if (n <= 2) {
                    if (preCheckCount2.incrementAndGet() == 2) bothPassed2.complete(Unit)
                    bothPassed2.await()
                } else if (n == 3) {
                    // Break fence immediately after q2 reads winner inside transaction, before Step 6.
                    hFence.identityStore.markRevoked(userA, device1, baseNow.toEpochMilli())
                }
            },
        )
        val scheduler2 = RecordingSyncScheduler(
            onEnqueue = { _, reason ->
                if (reason == RecipientFcmCommandIngress.REASON_FCM_CANCEL_REQUESTED) {
                    // Hold q2 strictly OUTSIDE txMutex until q1 commits as winner.
                    winner2.await()
                }
            },
        )
        hFence = createHarness(dedupDao = dao2, scheduler = scheduler2)
        val j1 = async {
            val res = hFence.ingress.handleCommand(q1)
            winner2.complete(Unit)
            res
        }
        val j2 = async { hFence.ingress.handleCommand(q2) }
        assertEquals(RecipientFcmIngressOutcome.Enqueued, j1.await())
        assertEquals(RecipientFcmIngressOutcome.RejectedFence, j2.await())
        assertFalse(hFence.scheduler.enqueued.any { it.second == RecipientFcmCommandIngress.REASON_FCM_DEDUP_CONFLICT })
        assertEquals(delivery1, dao2.snapshot(sharedKey2)?.deliveryId)
    }
}

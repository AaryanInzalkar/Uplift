package com.uplift.app.platform.alarm.remote

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.core.security.StoredRevokedDeviceState
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.dto.ConfirmScheduledResponseDto
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmReconciliationWorker
import com.uplift.app.platform.alarm.AlarmReconciliationWorkerExecutor
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AlarmTriggerCoordinator
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * R3.1 verification suite covering:
 * - Stateful WorkManager queue transitions (RUNNING / ENQUEUED / BLOCKED / REPLACE / APPEND_OR_REPLACE)
 * - Outbox self-cancellation prevention and delayed->immediate replacement
 * - Per-account unique work identity, tags, input data hygiene, and exponential 30s backoff
 * - Enqueue Operation.await() durability and error/cancellation propagation
 * - N1 regression: deleted CONFIRM_SCHEDULED row + transient follow-up reconcile recovery
 * - Expected-owner fencing, revoked fail-closed behavior, and account-switch races
 * - Bounded logout cleanup cancellation without cross-account interference
 * - AlarmReconciliationWorker CancellationException/Error propagation and bounded retries
 */
class RemoteAlarmWorkersAndSchedulerTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val deviceA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val alarm1 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val baseNow = Instant.parse("2026-12-30T07:00:00Z")

    /**
     * **IMPORTANT:** This is a **custom stateful fake**, NOT real Android `WorkManager` runtime
     * verification (neither `androidx.work:work-testing` nor Robolectric is in the project's test
     * dependencies). It models unique-work chain semantics: REPLACE cancels RUNNING/ENQUEUED/BLOCKED
     * entries; APPEND_OR_REPLACE appends a BLOCKED successor behind active work without cancelling
     * RUNNING work; completing RUNNING work promotes the next BLOCKED successor to ENQUEUED;
     * cancelAllWorkByTag cancels only work carrying that tag.
     */
    private class StatefulRecipientWorkManagerClient(
        private val enqueueGate: CompletableDeferred<Unit>? = null,
        private val onEnqueueEntered: (() -> Unit)? = null,
        private val failNextEnqueueWith: Throwable? = null,
    ) : RecipientWorkManagerClient {
        data class Entry(
            val uniqueWorkName: String,
            val policyUsed: ExistingWorkPolicy,
            val request: OneTimeWorkRequest,
            var state: WorkInfo.State,
        )

        val entries = CopyOnWriteArrayList<Entry>()
        val enqueueInvocations = CopyOnWriteArrayList<Pair<String, ExistingWorkPolicy>>()
        val cancelledTags = CopyOnWriteArrayList<String>()
        @Volatile
        var cancelledWhileRunningCount: Int = 0
        @Volatile
        var nextFailure: Throwable? = failNextEnqueueWith

        override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> =
            synchronized(this) {
                entries.filter { it.uniqueWorkName == uniqueWorkName }.map { it.state }
            }

        override suspend fun enqueueUniqueWork(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            onEnqueueEntered?.invoke()
            enqueueGate?.await()
            nextFailure?.let {
                nextFailure = null
                throw it
            }
            applyEnqueueSynchronized(uniqueWorkName, policy, request)
        }

        @Synchronized
        private fun applyEnqueueSynchronized(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            enqueueInvocations += uniqueWorkName to policy
            val chain = entries.filter { it.uniqueWorkName == uniqueWorkName }
            val hasActive = chain.any {
                it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.ENQUEUED ||
                    it.state == WorkInfo.State.BLOCKED
            }
            when (policy) {
                ExistingWorkPolicy.REPLACE -> {
                    for (e in chain) {
                        if (e.state == WorkInfo.State.RUNNING) {
                            cancelledWhileRunningCount++
                            e.state = WorkInfo.State.CANCELLED
                        } else if (e.state == WorkInfo.State.ENQUEUED || e.state == WorkInfo.State.BLOCKED) {
                            e.state = WorkInfo.State.CANCELLED
                        }
                    }
                    entries += Entry(uniqueWorkName, policy, request, WorkInfo.State.ENQUEUED)
                }
                ExistingWorkPolicy.APPEND_OR_REPLACE -> {
                    val state = if (hasActive) WorkInfo.State.BLOCKED else WorkInfo.State.ENQUEUED
                    entries += Entry(uniqueWorkName, policy, request, state)
                }
                ExistingWorkPolicy.KEEP -> {
                    if (!hasActive) {
                        entries += Entry(uniqueWorkName, policy, request, WorkInfo.State.ENQUEUED)
                    }
                }
                else -> {
                    entries += Entry(uniqueWorkName, policy, request, WorkInfo.State.ENQUEUED)
                }
            }
        }

        override suspend fun cancelAllWorkByTag(tag: String) {
            synchronized(this) {
                cancelledTags += tag
                for (e in entries) {
                    if (tag in e.request.tags &&
                        (e.state == WorkInfo.State.ENQUEUED ||
                            e.state == WorkInfo.State.BLOCKED ||
                            e.state == WorkInfo.State.RUNNING)
                    ) {
                        e.state = WorkInfo.State.CANCELLED
                    }
                }
            }
        }

        @Synchronized
        fun startNext(uniqueWorkName: String): Entry? {
            val next = entries.firstOrNull {
                it.uniqueWorkName == uniqueWorkName && it.state == WorkInfo.State.ENQUEUED
            } ?: return null
            next.state = WorkInfo.State.RUNNING
            return next
        }

        @Synchronized
        fun completeRunning(uniqueWorkName: String) {
            val running = entries.firstOrNull {
                it.uniqueWorkName == uniqueWorkName && it.state == WorkInfo.State.RUNNING
            } ?: return
            running.state = WorkInfo.State.SUCCEEDED
            val nextBlocked = entries.firstOrNull {
                it.uniqueWorkName == uniqueWorkName && it.state == WorkInfo.State.BLOCKED
            }
            if (nextBlocked != null) {
                nextBlocked.state = WorkInfo.State.ENQUEUED
            }
        }

        @Synchronized
        fun activeEntries(uniqueWorkName: String): List<Entry> =
            entries.filter {
                it.uniqueWorkName == uniqueWorkName &&
                    (it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.BLOCKED)
            }
    }

    private class FakeIdentityStore(
        var active: StoredDeviceIdentity? = null,
        var revoked: StoredRevokedDeviceState? = null,
    ) : DeviceIdentityStore {
        override fun getIdentity(): StoredDeviceIdentity? = active
        override fun getForUser(ownerUserId: String): StoredDeviceIdentity? =
            active?.takeIf { it.ownerUserId.equals(ownerUserId.trim(), ignoreCase = true) }
        override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
            active = identity
            revoked = null
            return true
        }
        override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean = true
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

    private class FakeBarrierStore(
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

    @Test
    fun scheduler_usesAccountScopedNamesTagsBackoffAndNonSensitiveInputOnly() = runTest {
        val client = StatefulRecipientWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)

        scheduler.enqueueReconcileAndFlushForUser(userA.uppercase(), "fcm_hint")
        scheduler.enqueueOutboxFlushForUser(userA.uppercase(), delayMs = 0L)
        scheduler.enqueueConfirmationWindowCheckForUser(
            ownerUserId = userA.uppercase(),
            alarmId = alarm1.uppercase(),
            deadlineEpochMs = baseNow.plusSeconds(600).toEpochMilli(),
            nowEpochMs = baseNow.toEpochMilli(),
        )

        val syncEntry = client.activeEntries("uplift_remote_alarm_sync_$userA").single()
        assertEquals(NetworkType.CONNECTED, syncEntry.request.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, syncEntry.request.workSpec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(30L), syncEntry.request.workSpec.backoffDelayDuration)
        assertTrue(WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_SYNC in syncEntry.request.tags)
        assertTrue("account:$userA" in syncEntry.request.tags)
        assertEquals(userA, syncEntry.request.workSpec.input.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_OWNER_USER_ID))
        assertEquals("fcm_hint", syncEntry.request.workSpec.input.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_TRIGGER_REASON))
        assertEquals(setOf("owner_user_id", "trigger_reason"), syncEntry.request.workSpec.input.keyValueMap.keys)

        val outboxEntry = client.activeEntries("uplift_remote_alarm_outbox_$userA").single()
        assertEquals(BackoffPolicy.EXPONENTIAL, outboxEntry.request.workSpec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(30L), outboxEntry.request.workSpec.backoffDelayDuration)
        assertTrue(WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_OUTBOX in outboxEntry.request.tags)
        assertTrue("account:$userA" in outboxEntry.request.tags)
        assertEquals(setOf("owner_user_id"), outboxEntry.request.workSpec.input.keyValueMap.keys)

        val confirmEntry = client.activeEntries("uplift_remote_confirm_window_${userA}_$alarm1").single()
        assertTrue(WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_CONFIRM_WINDOW in confirmEntry.request.tags)
        assertTrue("account:$userA" in confirmEntry.request.tags)
        assertEquals(userA, confirmEntry.request.workSpec.input.getString("owner_user_id"))
        assertEquals(alarm1, confirmEntry.request.workSpec.input.getString("alarm_id"))
        assertEquals(setOf("owner_user_id", "trigger_reason", "alarm_id"), confirmEntry.request.workSpec.input.keyValueMap.keys)

        // Invalid UUID inputs are ignored safely with zero WorkManager calls.
        val countBefore = client.enqueueInvocations.size
        scheduler.enqueueReconcileAndFlushForUser("not-a-uuid", "bad")
        scheduler.enqueueOutboxFlushForUser(" ", 0L)
        scheduler.enqueueConfirmationWindowCheckForUser(userA, "bad-alarm", 10_000L, 1_000L)
        assertEquals(countBefore, client.enqueueInvocations.size)
    }

    @Test
    fun outboxScheduler_stateMachinePreventsSelfCancellation_coalescesSuccessors_andReplacesDelayedWhenIdle() = runTest {
        val client = StatefulRecipientWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)
        val outboxNameA = WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userA)
        val outboxNameB = WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userB)

        // 1. Initial delayed outbox work is ENQUEUED.
        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 60_000L)
        assertEquals(1, client.activeEntries(outboxNameA).size)
        assertEquals(60_000L, client.activeEntries(outboxNameA).single().request.workSpec.initialDelay)

        // 2. Immediate outbox work (delayMs=0) while idle safely REPLACEs the delayed ENQUEUED work.
        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 0L)
        val activeAfterImmediate = client.activeEntries(outboxNameA)
        assertEquals(1, activeAfterImmediate.size)
        assertEquals(0L, activeAfterImmediate.single().request.workSpec.initialDelay)
        assertEquals(0, client.cancelledWhileRunningCount)

        // 3. Worker starts RUNNING and schedules a delayed follow-up from inside its own execution.
        val running = client.startNext(outboxNameA)
        assertNotNull(running)
        assertEquals(WorkInfo.State.RUNNING, running!!.state)

        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 15_000L)
        assertEquals("RUNNING outbox worker must NEVER be cancelled by self-scheduling!", 0, client.cancelledWhileRunningCount)
        assertEquals(WorkInfo.State.RUNNING, running.state)
        val activeWhileRunning = client.activeEntries(outboxNameA)
        assertEquals(2, activeWhileRunning.size)
        assertEquals(WorkInfo.State.RUNNING, activeWhileRunning[0].state)
        assertEquals(WorkInfo.State.BLOCKED, activeWhileRunning[1].state)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, activeWhileRunning[1].policyUsed)

        // 4. Subsequent enqueue calls while RUNNING + BLOCKED successor exist MUST coalesce (no unbounded chain!).
        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 0L)
        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 30_000L)
        assertEquals(0, client.cancelledWhileRunningCount)
        assertEquals(2, client.activeEntries(outboxNameA).size)

        // 5. Completing RUNNING worker promotes the BLOCKED successor to ENQUEUED.
        client.completeRunning(outboxNameA)
        val afterComplete = client.activeEntries(outboxNameA)
        assertEquals(1, afterComplete.size)
        assertEquals(WorkInfo.State.ENQUEUED, afterComplete.single().state)

        // 6. Account separation: User B schedules independently without touching User A.
        scheduler.enqueueOutboxFlushForUser(userB, delayMs = 0L)
        assertEquals(1, client.activeEntries(outboxNameA).size)
        assertEquals(1, client.activeEntries(outboxNameB).size)

        // 7. Cancelling User A cancels ONLY User A's work; User B remains ENQUEUED.
        scheduler.cancelRecipientSyncWorkBestEffort(userA)
        assertTrue(client.activeEntries(outboxNameA).isEmpty())
        assertEquals(1, client.activeEntries(outboxNameB).size)
    }

    @Test
    fun syncScheduler_coalescesConcurrentBurstAndAwaitsOperationDurably() = runTest {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val client = StatefulRecipientWorkManagerClient(
            enqueueGate = gate,
            onEnqueueEntered = { entered.complete(Unit) },
        )
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)
        val syncName = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)

        // Launch 12 concurrent scheduling calls for the same account while the first Operation.await() is in flight.
        val jobs = (1..12).map { i ->
            async {
                scheduler.enqueueReconcileAndFlushForUser(userA, "burst_$i")
            }
        }
        entered.await()
        // Durability check: callers have NOT returned while Operation.await() is still pending.
        assertTrue(jobs.none { it.isCompleted })

        gate.complete(Unit)
        jobs.awaitAll()

        // Coalesced to a single ENQUEUED work item (no unbounded APPEND_OR_REPLACE chain).
        assertEquals(1, client.enqueueInvocations.size)
        assertEquals(1, client.activeEntries(syncName).size)

        // Transient scheduling failure propagates (never silently claims durable enqueue success).
        client.completeRunning(syncName) // no-op since ENQUEUED; start then complete to empty chain
        client.startNext(syncName)
        client.completeRunning(syncName)
        client.nextFailure = IllegalStateException("SQLite busy")
        try {
            scheduler.enqueueReconcileAndFlushForUser(userA, "fail_check")
            fail("Expected transient enqueue failure to propagate")
        } catch (e: IllegalStateException) {
            assertEquals("SQLite busy", e.message)
        }

        // CancellationException propagates unswallowed.
        client.nextFailure = CancellationException("cancelled")
        try {
            scheduler.enqueueReconcileAndFlushForUser(userA, "cancel_check")
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
    }

    @Test
    fun n1Regression_confirmScheduledDeletesOutboxRow_transientFollowUpDelegatesDurablyToSyncWorker() = runTest {
        val workClient = StatefulRecipientWorkManagerClient()
        val syncScheduler = WorkManagerRemoteAlarmSyncScheduler(workClient)
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userA, true))
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userA }

        // Real RemoteAlarmOutboxProcessor backed by in-memory maps so CONFIRM_SCHEDULED row is actually deleted!
        val alarms = linkedMapOf<String, LocalAlarmEntity>()
        val instances = linkedMapOf<String, AlarmInstanceEntity>()
        val outboxMap = linkedMapOf<String, RemoteAlarmOutboxEntity>()
        val edgeJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val builder = RemoteAlarmOutboxBuilder(edgeJson)
        val clock = Clock.fixed(baseNow, ZoneOffset.UTC)

        val alarm = LocalAlarm(
            id = alarm1,
            ownerUserId = userA,
            alarmRequestCode = 7,
            alarmType = AlarmType.REMOTE,
            hour = 7,
            minute = 30,
            scheduledDateIso = "2026-12-30",
            timezoneId = "UTC",
            nextTriggerAtEpochMs = baseNow.plusSeconds(1800).toEpochMilli(),
            enabled = true,
            schedulingPrecision = SchedulingPrecision.EXACT,
            status = AlarmStatus.SCHEDULED,
            syncStatus = AlarmSyncStatus.PENDING_SYNC,
            createdAtEpochMs = baseNow.toEpochMilli(),
            updatedAtEpochMs = baseNow.toEpochMilli(),
            remoteStateVersion = 1L,
            serverStatus = "pending_device",
            scheduledDeviceId = deviceA,
            requiresReconcileBeforeRing = true,
        )
        alarms[alarm1] = LocalAlarmEntity.fromDomain(alarm)
        val confirmRow = builder.confirmScheduled(userA, alarm1, deviceA, 1L, baseNow.toEpochMilli())
        outboxMap[confirmRow.id] = confirmRow

        val outboxDao = mockk<RemoteAlarmOutboxDao>(relaxed = true) {
            coEvery { resetAllInFlightToPending(any(), any()) } returns 0
            coEvery { getDueItems(any(), any(), any()) } answers {
                val uid = firstArg<String>()
                val nowTs = secondArg<Long>()
                outboxMap.values.filter {
                    it.ownerUserId == uid &&
                        it.status == RemoteOutboxStatus.PENDING.name &&
                        it.nextAttemptAtEpochMs <= nowTs
                }
            }
            coEvery { getByDedupKey(any(), any()) } answers {
                val key = secondArg<String>()
                outboxMap.values.firstOrNull { it.dedupKey == key }
            }
            coEvery { updateAttemptState(any(), any(), any(), any(), any(), any()) } answers {
                val id = firstArg<String>()
                outboxMap[id]?.let { existing ->
                    outboxMap[id] = existing.copy(
                        status = secondArg(),
                        attemptCount = thirdArg(),
                        nextAttemptAtEpochMs = arg(3),
                        lastErrorCode = arg(4),
                        updatedAtEpochMs = arg(5),
                    )
                }
            }
            coEvery { deleteById(any()) } answers { outboxMap.remove(firstArg()) }
            coEvery { getNextPendingAttemptEpochMs(any()) } answers {
                outboxMap.values.filter { it.status == RemoteOutboxStatus.PENDING.name }.minOfOrNull { it.nextAttemptAtEpochMs }
            }
        }
        val localDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { getRemoteAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }
            }
            coEvery { upsertAlarm(any()) } answers {
                val e = firstArg<LocalAlarmEntity>()
                alarms[e.id] = e
            }
            coEvery { getInstancesForAlarm(any()) } answers { instances.values.filter { it.alarmId == firstArg() } }
        }
        coEvery { outboxDao.getByAlarmId(any()) } answers {
            val aid = firstArg<String>()
            outboxMap.values.filter { it.alarmId == aid }
        }
        val api = mockk<AlarmDeviceSyncApi> {
            coEvery { confirmScheduled(alarm1, deviceA) } returns AppResult.Success(
                ConfirmScheduledResponseDto(
                    outcome = "scheduled",
                    status = "scheduled",
                    stateVersion = 2L,
                    mustCancelLocal = false,
                ),
            )
        }
        val lockManager = RemoteAlarmStateLockManager()
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        }
        val outboxProcessor = RemoteAlarmOutboxProcessor(
            outboxDao = outboxDao,
            localAlarmDao = localDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = RemoteAlarmSchedulerGate(
                lockManager,
                mockk<AlarmScheduler>(relaxed = true),
                mockk<AlarmPermissionChecker> { every { canScheduleExactAlarms() } returns true },
            ),
            alarmDeviceSyncApi = api,
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = mockk<DeviceRepository>(relaxed = true),
            syncScheduler = syncScheduler,
            outboxBuilder = builder,
            json = edgeJson,
            clock = clock,
        )

        val reconciler = mockk<RemoteAlarmReconciler>()
        // Step 1 inline follow-up fails transiently; Step 2 (empty-outbox restart) also fails transiently
        // and coalesces onto the durable SyncWorker; Step 3 (SyncWorker) succeeds and flips alarm to SYNCED.
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } returnsMany listOf(
            RemoteReconcileOutcome.RetryableFailure,
            RemoteReconcileOutcome.RetryableFailure,
        ) andThenAnswer {
            alarms[alarm1] = alarms[alarm1]!!.copy(
                syncStatus = AlarmSyncStatus.SYNCED.name,
                serverStatus = "scheduled",
                requiresReconcileBeforeRing = false,
            )
            RemoteReconcileOutcome.Success(processedCount = 1, enqueuedOutboxCount = 0)
        }

        val outboxExecutor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = outboxProcessor,
            reconciler = reconciler,
            syncScheduler = syncScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )

        // Step 1: Outbox worker sends CONFIRM_SCHEDULED -> outbox row deleted -> alarm stays PENDING_SYNC ->
        // inline follow-up fails transiently -> durably enqueues account-scoped RemoteAlarmSyncWorker!
        val result1 = outboxExecutor.execute(rawOwnerUserId = userA, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.success(), result1)
        assertTrue("CONFIRM_SCHEDULED row must be deleted after success", outboxMap.isEmpty())
        assertEquals(AlarmSyncStatus.PENDING_SYNC.name, alarms[alarm1]?.syncStatus)
        assertTrue(alarms[alarm1]!!.requiresReconcileBeforeRing)

        val syncWorkName = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)
        val scheduledSync = workClient.activeEntries(syncWorkName)
        assertEquals(1, scheduledSync.size)
        assertEquals(
            WorkManagerRemoteAlarmSyncScheduler.REASON_OUTBOX_FOLLOWUP_RECONCILE,
            scheduledSync.single().request.workSpec.input.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_TRIGGER_REASON),
        )

        // Step 2: A subsequent empty-outbox execution does NOT lose the already-enqueued durable sync work.
        val resultEmpty = outboxExecutor.execute(rawOwnerUserId = userA, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.success(), resultEmpty)
        assertEquals(1, workClient.activeEntries(syncWorkName).size)

        // Step 3: The durably scheduled RemoteAlarmSyncWorker runs and executes the required follow-up reconcile!
        val syncExecutor = RemoteAlarmSyncWorkerExecutor(
            reconciler = reconciler,
            outboxProcessor = outboxProcessor,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )
        val syncResult = syncExecutor.execute(
            rawOwnerUserId = scheduledSync.single().request.workSpec.input.getString("owner_user_id"),
            runAttemptCount = 0,
        )
        assertEquals(ListenableWorker.Result.success(), syncResult)
        assertEquals(AlarmSyncStatus.SYNCED.name, alarms[alarm1]?.syncStatus)
        assertFalse(alarms[alarm1]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 3) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }

        // Step 4: After authoritative reconcile flips alarm to SYNCED, subsequent empty-outbox run is a no-op.
        assertEquals(ListenableWorker.Result.success(), outboxExecutor.execute(rawOwnerUserId = userA, runAttemptCount = 0))
        coVerify(exactly = 3) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }
    }

    @Test
    fun outboxWorkerExecutor_boundsRetryWhenDelegationFails_propagatesCancelAndError_andFailsClosedOnMismatchOrRevoked() = runTest {
        val outboxProcessor = mockk<RemoteAlarmOutboxProcessor>()
        val reconciler = mockk<RemoteAlarmReconciler>()
        val syncScheduler = mockk<RemoteAlarmSyncScheduler>()
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userA, true))
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userA }

        val executor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = outboxProcessor,
            reconciler = reconciler,
            syncScheduler = syncScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )

        // 1. Missing/invalid/mismatched owner rejects BEFORE touching outboxProcessor or reconciler.
        assertEquals(ListenableWorker.Result.success(), executor.execute(null, 0))
        assertEquals(ListenableWorker.Result.success(), executor.execute("invalid-uuid", 0))
        assertEquals(ListenableWorker.Result.success(), executor.execute(userB, 0))
        coVerify(exactly = 0) { outboxProcessor.flushDueItems(any()) }
        coVerify(exactly = 0) { reconciler.reconcileForCurrentUser(any()) }

        // 2. Revoked device fails closed with zero calls.
        identityStore.markRevoked(userA, deviceA, baseNow.toEpochMilli())
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA, 0))
        coVerify(exactly = 0) { outboxProcessor.flushDueItems(any()) }
        identityStore.saveIdentity(StoredDeviceIdentity(deviceA, userA, true))

        // 3. Transient scheduling failure during N1 delegation retries up to MAX_RETRY_ATTEMPTS = 5 then returns failure().
        coEvery { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) } returns OutboxFlushSummary(
            succeeded = 1,
            requiresFollowUpReconcile = true,
        )
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns RemoteReconcileOutcome.RetryableFailure
        coEvery { syncScheduler.enqueueReconcileAndFlushForUser(userA, any()) } throws IllegalStateException("WM busy")

        assertEquals(ListenableWorker.Result.retry(), executor.execute(userA, runAttemptCount = 0))
        assertEquals(
            ListenableWorker.Result.retry(),
            executor.execute(userA, runAttemptCount = RemoteAlarmOutboxWorker.MAX_RETRY_ATTEMPTS - 2),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            executor.execute(userA, runAttemptCount = RemoteAlarmOutboxWorker.MAX_RETRY_ATTEMPTS - 1),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            executor.execute(userA, runAttemptCount = RemoteAlarmOutboxWorker.MAX_RETRY_ATTEMPTS),
        )

        // 4. Double-fault recovery: Attempt 0 deletes row + follow-up reconcile fails + enqueue throws -> Result.retry().
        //    Attempt 1 sees empty outbox (requiresFollowUpReconcile=false) yet runAttemptCount > 0 STILL runs follow-up reconcile!
        val doubleFaultOutbox = mockk<RemoteAlarmOutboxProcessor>()
        val doubleFaultReconciler = mockk<RemoteAlarmReconciler>()
        val doubleFaultClient = StatefulRecipientWorkManagerClient(
            failNextEnqueueWith = IllegalStateException("WM SQLite busy"),
        )
        val doubleFaultScheduler = WorkManagerRemoteAlarmSyncScheduler(doubleFaultClient)
        val doubleFaultExecutor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = doubleFaultOutbox,
            reconciler = doubleFaultReconciler,
            syncScheduler = doubleFaultScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )
        coEvery { doubleFaultOutbox.flushDueItems(expectedOwnerUserId = userA) } returnsMany listOf(
            OutboxFlushSummary(succeeded = 1, requiresFollowUpReconcile = true),
            OutboxFlushSummary(succeeded = 0, requiresFollowUpReconcile = false),
        )
        coEvery { doubleFaultReconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns
            RemoteReconcileOutcome.RetryableFailure

        assertEquals(ListenableWorker.Result.retry(), doubleFaultExecutor.execute(userA, runAttemptCount = 0))
        assertEquals(ListenableWorker.Result.success(), doubleFaultExecutor.execute(userA, runAttemptCount = 1))
        assertEquals(1, doubleFaultClient.activeEntries(WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)).size)

        // 5. CancellationException and fatal Error propagate unswallowed.
        coEvery { syncScheduler.enqueueReconcileAndFlushForUser(userA, any()) } throws CancellationException("cancel")
        try {
            executor.execute(userA, 0)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
        coEvery { syncScheduler.enqueueReconcileAndFlushForUser(userA, any()) } throws OutOfMemoryError("fatal")
        try {
            executor.execute(userA, 0)
            fail("Expected Error to propagate")
        } catch (_: OutOfMemoryError) {
            // Expected
        }
    }

    @Test
    fun syncWorkerExecutor_rejectsWrongOwnerAndMidFlightAccountSwitch_andFailsClosedWhenRevoked() = runTest {
        val reconciler = mockk<RemoteAlarmReconciler>()
        val outboxProcessor = mockk<RemoteAlarmOutboxProcessor>()
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userA, true))
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var currentAuth: String? = userA
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentAuth } }

        val executor = RemoteAlarmSyncWorkerExecutor(
            reconciler = reconciler,
            outboxProcessor = outboxProcessor,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )

        // Stale User B job while User A is active -> rejected with zero repo calls.
        assertEquals(ListenableWorker.Result.success(), executor.execute(userB, 0))
        coVerify(exactly = 0) { reconciler.reconcileForCurrentUser(any()) }

        // Revoked device -> rejected with zero repo calls.
        identityStore.markRevoked(userA, deviceA, baseNow.toEpochMilli())
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA, 0))
        coVerify(exactly = 0) { reconciler.reconcileForCurrentUser(any()) }
        identityStore.saveIdentity(StoredDeviceIdentity(deviceA, userA, true))

        // Account switches A -> B while first reconcile is in flight -> outboxProcessor MUST NOT run for User B!
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } coAnswers {
            currentAuth = userB
            barrierStore.lastActiveUserId = userB
            RemoteReconcileOutcome.Success(1, 1)
        }
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA.uppercase(), 0))
        coVerify(exactly = 0) { outboxProcessor.flushDueItems(any()) }
    }

    @Test
    fun alarmReconciliationWorkerExecutor_rethrowsCancelAndError_andBoundsTransientRetries() = runTest {
        val coordinator = mockk<AlarmTriggerCoordinator>()
        val executor = AlarmReconciliationWorkerExecutor(coordinator)

        coEvery { coordinator.reconcileAllEnabledAlarms(any()) } returns Unit
        assertEquals(ListenableWorker.Result.success(), executor.execute("android.intent.action.BOOT_COMPLETED", 0))

        // Transient Exception retries up to MAX_RETRY_ATTEMPTS = 5 then returns failure().
        coEvery { coordinator.reconcileAllEnabledAlarms(any()) } throws IllegalStateException("db lock")
        assertEquals(ListenableWorker.Result.retry(), executor.execute("boot", 0))
        assertEquals(
            ListenableWorker.Result.retry(),
            executor.execute("boot", AlarmReconciliationWorker.MAX_RETRY_ATTEMPTS - 2),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            executor.execute("boot", AlarmReconciliationWorker.MAX_RETRY_ATTEMPTS - 1),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            executor.execute("boot", AlarmReconciliationWorker.MAX_RETRY_ATTEMPTS),
        )

        // CancellationException MUST be rethrown (never converted to retry).
        coEvery { coordinator.reconcileAllEnabledAlarms(any()) } throws CancellationException("worker cancelled")
        try {
            executor.execute("boot", 0)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }

        // Fatal Error MUST be rethrown (never converted to retry).
        coEvery { coordinator.reconcileAllEnabledAlarms(any()) } throws AssertionError("fatal error")
        try {
            executor.execute("boot", 0)
            fail("Expected Error to propagate")
        } catch (_: AssertionError) {
            // Expected
        }
    }

    @Test
    fun concurrentAccountTransitionDuringRecipientWork_isolatesAccountsCleanly() = runTest {
        val client = StatefulRecipientWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)
        val syncA = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)
        val syncB = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userB)

        scheduler.enqueueReconcileAndFlushForUser(userA, "pre_switch")
        scheduler.enqueueOutboxFlushForUser(userA, 0L)
        scheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, baseNow.plusSeconds(300).toEpochMilli(), baseNow.toEpochMilli())

        // Concurrently cancel User A and enqueue User B work.
        val cancelJob = launch { scheduler.cancelRecipientSyncWorkBestEffort(userA) }
        val enqueueBJob = launch {
            scheduler.enqueueReconcileAndFlushForUser(userB, "post_switch")
            scheduler.enqueueOutboxFlushForUser(userB, 0L)
        }
        cancelJob.join()
        enqueueBJob.join()

        assertTrue(client.activeEntries(syncA).isEmpty())
        assertTrue(client.activeEntries(WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userA)).isEmpty())
        assertTrue(client.activeEntries(WorkManagerRemoteAlarmSyncScheduler.confirmationWindowWorkName(userA, alarm1)).isEmpty())
        assertEquals(1, client.activeEntries(syncB).size)
        assertEquals(1, client.activeEntries(WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userB)).size)
    }

    @Test
    fun p1_1_processDeathOrConstraintStop_restartsWithRunAttemptCountZeroAndEmptyOutbox_recoversDurably() = runTest {
        val workClient = StatefulRecipientWorkManagerClient()
        val syncScheduler = WorkManagerRemoteAlarmSyncScheduler(workClient)
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userA, true))
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var currentAuth: String? = userA
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentAuth } }

        val alarms = linkedMapOf<String, LocalAlarmEntity>()
        val instances = linkedMapOf<String, AlarmInstanceEntity>()
        val outboxMap = linkedMapOf<String, RemoteAlarmOutboxEntity>()
        val edgeJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val builder = RemoteAlarmOutboxBuilder(edgeJson)
        val clock = Clock.fixed(baseNow, ZoneOffset.UTC)

        val alarm = LocalAlarm(
            id = alarm1,
            ownerUserId = userA,
            alarmRequestCode = 7,
            alarmType = AlarmType.REMOTE,
            hour = 7,
            minute = 30,
            scheduledDateIso = "2026-12-30",
            timezoneId = "UTC",
            nextTriggerAtEpochMs = baseNow.plusSeconds(1800).toEpochMilli(),
            enabled = true,
            schedulingPrecision = SchedulingPrecision.EXACT,
            status = AlarmStatus.SCHEDULED,
            syncStatus = AlarmSyncStatus.PENDING_SYNC,
            createdAtEpochMs = baseNow.toEpochMilli(),
            updatedAtEpochMs = baseNow.toEpochMilli(),
            remoteStateVersion = 1L,
            serverStatus = "pending_device",
            scheduledDeviceId = deviceA,
            requiresReconcileBeforeRing = true,
        )
        alarms[alarm1] = LocalAlarmEntity.fromDomain(alarm)
        val confirmRow = builder.confirmScheduled(userA, alarm1, deviceA, 1L, baseNow.toEpochMilli())
        outboxMap[confirmRow.id] = confirmRow

        val outboxDao = mockk<RemoteAlarmOutboxDao>(relaxed = true) {
            coEvery { resetAllInFlightToPending(any(), any()) } returns 0
            coEvery { getDueItems(any(), any(), any()) } answers {
                val uid = firstArg<String>()
                val nowTs = secondArg<Long>()
                outboxMap.values.filter {
                    it.ownerUserId == uid &&
                        it.status == RemoteOutboxStatus.PENDING.name &&
                        it.nextAttemptAtEpochMs <= nowTs
                }
            }
            coEvery { getByDedupKey(any(), any()) } answers {
                val key = secondArg<String>()
                outboxMap.values.firstOrNull { it.dedupKey == key }
            }
            coEvery { getByAlarmId(any()) } answers {
                val aid = firstArg<String>()
                outboxMap.values.filter { it.alarmId == aid }
            }
            coEvery { updateAttemptState(any(), any(), any(), any(), any(), any()) } answers {
                val id = firstArg<String>()
                outboxMap[id]?.let { existing ->
                    outboxMap[id] = existing.copy(
                        status = secondArg(),
                        attemptCount = thirdArg(),
                        nextAttemptAtEpochMs = arg(3),
                        lastErrorCode = arg(4),
                        updatedAtEpochMs = arg(5),
                    )
                }
            }
            coEvery { deleteById(any()) } answers { outboxMap.remove(firstArg()) }
            coEvery { getNextPendingAttemptEpochMs(any()) } answers {
                outboxMap.values.filter { it.status == RemoteOutboxStatus.PENDING.name }.minOfOrNull { it.nextAttemptAtEpochMs }
            }
        }
        val localDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { getRemoteAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }
            }
            coEvery { upsertAlarm(any()) } answers {
                val e = firstArg<LocalAlarmEntity>()
                alarms[e.id] = e
            }
            coEvery { getInstancesForAlarm(any()) } answers { instances.values.filter { it.alarmId == firstArg() } }
        }
        val api = mockk<AlarmDeviceSyncApi> {
            coEvery { confirmScheduled(alarm1, deviceA) } returns AppResult.Success(
                ConfirmScheduledResponseDto(
                    outcome = "scheduled",
                    status = "scheduled",
                    stateVersion = 2L,
                    mustCancelLocal = false,
                ),
            )
        }
        val lockManager = RemoteAlarmStateLockManager()
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        }
        val outboxProcessor = RemoteAlarmOutboxProcessor(
            outboxDao = outboxDao,
            localAlarmDao = localDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = RemoteAlarmSchedulerGate(
                lockManager,
                mockk<AlarmScheduler>(relaxed = true),
                mockk<AlarmPermissionChecker> { every { canScheduleExactAlarms() } returns true },
            ),
            alarmDeviceSyncApi = api,
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = mockk<DeviceRepository>(relaxed = true),
            syncScheduler = syncScheduler,
            outboxBuilder = builder,
            json = edgeJson,
            clock = clock,
        )

        val reconciler = mockk<RemoteAlarmReconciler>()
        val executor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = outboxProcessor,
            reconciler = reconciler,
            syncScheduler = syncScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )

        // 1. CONFIRM_SCHEDULED succeeds & deletes row, then inline reconcile is preempted by CancellationException
        //    (e.g., network constraint drop or process death before enqueueReconcileAndFlushForUser).
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } throws CancellationException("constraint lost")
        try {
            executor.execute(rawOwnerUserId = userA, runAttemptCount = 0)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
        assertTrue(outboxMap.isEmpty())
        assertEquals(AlarmSyncStatus.PENDING_SYNC.name, alarms[alarm1]?.syncStatus)
        assertTrue(alarms[alarm1]!!.requiresReconcileBeforeRing)

        // 2. Repeated interruption/restart STILL with runAttemptCount = 0 and empty outbox:
        //    durable Room state MUST keep triggering follow-up reconcile!
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } throws CancellationException("killed again")
        try {
            executor.execute(rawOwnerUserId = userA, runAttemptCount = 0)
            fail("Expected CancellationException to propagate on second restart")
        } catch (_: CancellationException) {
            // Expected
        }

        // 3. Third restart with runAttemptCount = 0 and empty outbox succeeds and reconciles alarm to SYNCED.
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } coAnswers {
            alarms[alarm1] = alarms[alarm1]!!.copy(
                syncStatus = AlarmSyncStatus.SYNCED.name,
                serverStatus = "scheduled",
                requiresReconcileBeforeRing = false,
            )
            RemoteReconcileOutcome.Success(processedCount = 1, enqueuedOutboxCount = 0)
        }
        assertEquals(ListenableWorker.Result.success(), executor.execute(rawOwnerUserId = userA, runAttemptCount = 0))
        assertEquals(AlarmSyncStatus.SYNCED.name, alarms[alarm1]?.syncStatus)
        assertFalse(alarms[alarm1]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 3) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }

        // 4. Subsequent empty-outbox pass once alarm is SYNCED does NOT trigger redundant reconciliation!
        assertEquals(ListenableWorker.Result.success(), executor.execute(rawOwnerUserId = userA, runAttemptCount = 0))
        coVerify(exactly = 3) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }

        // 5. Legitimately backed-off PENDING CONFIRM_SCHEDULED row does NOT trigger premature follow-up reconcile.
        alarms[alarm1] = alarms[alarm1]!!.copy(
            syncStatus = AlarmSyncStatus.PENDING_SYNC.name,
            requiresReconcileBeforeRing = true,
        )
        val backedOffConfirm = builder.confirmScheduled(userA, alarm1, deviceA, 2L, baseNow.toEpochMilli())
            .copy(nextAttemptAtEpochMs = baseNow.plusSeconds(600).toEpochMilli())
        outboxMap[backedOffConfirm.id] = backedOffConfirm
        assertEquals(ListenableWorker.Result.success(), executor.execute(rawOwnerUserId = userA, runAttemptCount = 0))
        coVerify(exactly = 3) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }
    }

    @Test
    fun p1_1_processInterruptionBeforeInlineReconcile_andAuthPausedOrAccountSwitch_handleSafely() = runTest {
        val workClient = StatefulRecipientWorkManagerClient()
        val syncScheduler = WorkManagerRemoteAlarmSyncScheduler(workClient)
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userA, true))
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var currentAuth: String? = userA
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentAuth } }

        val outboxProcessor = mockk<RemoteAlarmOutboxProcessor>()
        val reconciler = mockk<RemoteAlarmReconciler>()
        val executor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = outboxProcessor,
            reconciler = reconciler,
            syncScheduler = syncScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )

        // 1. Paused auth on empty-outbox retry (runAttemptCount > 0) does NOT run follow-up reconcile.
        coEvery { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) } returns
            OutboxFlushSummary(pausedAuth = true, requiresFollowUpReconcile = false)
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA, runAttemptCount = 1))
        coVerify(exactly = 0) { reconciler.reconcileForCurrentUser(any()) }

        // 2. Account switch right after flushDueItems (before inline reconcile) skips follow-up reconcile.
        coEvery { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) } coAnswers {
            currentAuth = userB
            barrierStore.lastActiveUserId = userB
            OutboxFlushSummary(succeeded = 1, requiresFollowUpReconcile = true)
        }
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA, runAttemptCount = 0))
        coVerify(exactly = 0) { reconciler.reconcileForCurrentUser(any()) }

        // 3. Revocation mid-reconcile before delegation does NOT enqueue sync work.
        currentAuth = userA
        barrierStore.lastActiveUserId = userA
        coEvery { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) } returns
            OutboxFlushSummary(succeeded = 1, requiresFollowUpReconcile = true)
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } coAnswers {
            identityStore.markRevoked(userA, deviceA, baseNow.toEpochMilli())
            RemoteReconcileOutcome.RetryableFailure
        }
        assertEquals(ListenableWorker.Result.success(), executor.execute(userA, runAttemptCount = 0))
        assertTrue(workClient.enqueueInvocations.isEmpty())
    }

    @Test
    fun p2_1_cancelRecipientSyncWork_failsClosedOnBlankOrMalformedOwner_andScopesNullOnly() = runTest {
        val client = StatefulRecipientWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)
        val syncB = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userB)
        val outboxB = WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userB)
        val confirmB = WorkManagerRemoteAlarmSyncScheduler.confirmationWindowWorkName(userB, alarm1)

        scheduler.enqueueReconcileAndFlushForUser(userB, "keep_b")
        scheduler.enqueueOutboxFlushForUser(userB, 0L)
        scheduler.enqueueConfirmationWindowCheckForUser(userB, alarm1, baseNow.plusSeconds(300).toEpochMilli(), baseNow.toEpochMilli())

        // Blank and malformed non-null IDs MUST NOT cancel User B's work or any global tag.
        for (badOwner in listOf("", "   ", "user-a", "not-a-uuid", "11111111-1111-4111-8111-11111111111Z")) {
            scheduler.cancelRecipientSyncWorkBestEffort(badOwner)
        }
        assertTrue(client.cancelledTags.isEmpty())
        assertEquals(1, client.activeEntries(syncB).size)
        assertEquals(1, client.activeEntries(outboxB).size)
        assertEquals(1, client.activeEntries(confirmB).size)

        // Valid User A cancellation leaves User B untouched.
        scheduler.enqueueReconcileAndFlushForUser(userA, "cancel_a")
        scheduler.cancelRecipientSyncWorkBestEffort(userA.uppercase())
        assertEquals(listOf("account:$userA"), client.cancelledTags)
        assertTrue(client.activeEntries(WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)).isEmpty())
        assertEquals(1, client.activeEntries(syncB).size)
        assertEquals(1, client.activeEntries(outboxB).size)
        assertEquals(1, client.activeEntries(confirmB).size)

        // Explicit null clears recipient component tags for full unattributed dirty-device recovery.
        client.cancelledTags.clear()
        scheduler.cancelRecipientSyncWorkBestEffort(null)
        assertEquals(
            listOf(
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_SYNC,
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_OUTBOX,
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_CONFIRM_WINDOW,
            ),
            client.cancelledTags,
        )
        assertTrue(client.activeEntries(syncB).isEmpty())
        assertTrue(client.activeEntries(outboxB).isEmpty())
        assertTrue(client.activeEntries(confirmB).isEmpty())
    }

    @Test
    fun p2_2_historicalTerminalStates_confirmationWindowTransitions_andToctouRecovery() = runTest {
        val client = StatefulRecipientWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(client)
        val syncA = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)
        val outboxA = WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userA)
        val confirmA = WorkManagerRemoteAlarmSyncScheduler.confirmationWindowWorkName(userA, alarm1)
        val confirmB = WorkManagerRemoteAlarmSyncScheduler.confirmationWindowWorkName(userB, alarm1)

        // 1. Historical FAILED / CANCELLED / SUCCEEDED entries allow fresh enqueue/recovery.
        scheduler.enqueueReconcileAndFlushForUser(userA, "seed_sync")
        client.entries.first { it.uniqueWorkName == syncA }.state = WorkInfo.State.FAILED
        scheduler.enqueueReconcileAndFlushForUser(userA, "recover_from_failed")
        assertEquals(1, client.activeEntries(syncA).size)
        client.entries.filter { it.uniqueWorkName == syncA }.forEach { it.state = WorkInfo.State.CANCELLED }
        scheduler.enqueueReconcileAndFlushForUser(userA, "recover_from_cancelled")
        assertEquals(1, client.activeEntries(syncA).size)

        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 30_000L)
        client.entries.first { it.uniqueWorkName == outboxA }.state = WorkInfo.State.FAILED
        scheduler.enqueueOutboxFlushForUser(userA, delayMs = 15_000L)
        assertEquals(1, client.activeEntries(outboxA).size)
        assertEquals(WorkInfo.State.ENQUEUED, client.activeEntries(outboxA).single().state)

        // 2. Confirmation-window scheduling: RUNNING -> APPEND_OR_REPLACE (no self-cancel); BLOCKED -> coalesced.
        val nowMs = baseNow.toEpochMilli()
        scheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, nowMs + 60_000L, nowMs)
        val runningConfirm = client.startNext(confirmA)
        assertNotNull(runningConfirm)
        scheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, nowMs + 120_000L, nowMs)
        assertEquals(0, client.cancelledWhileRunningCount)
        assertEquals(WorkInfo.State.RUNNING, runningConfirm!!.state)
        assertEquals(2, client.activeEntries(confirmA).size)
        assertEquals(WorkInfo.State.BLOCKED, client.activeEntries(confirmA)[1].state)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, client.activeEntries(confirmA)[1].policyUsed)

        // Duplicate while RUNNING + BLOCKED coalesces cleanly (no unbounded chain).
        scheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, nowMs + 180_000L, nowMs)
        assertEquals(2, client.activeEntries(confirmA).size)

        // Historical CANCELLED confirmation-window work recovers cleanly.
        client.entries.filter { it.uniqueWorkName == confirmA }.forEach { it.state = WorkInfo.State.CANCELLED }
        scheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, nowMs + 90_000L, nowMs)
        assertEquals(1, client.activeEntries(confirmA).size)
        assertEquals(WorkInfo.State.ENQUEUED, client.activeEntries(confirmA).single().state)

        // Per-account confirmation-window isolation for the SAME alarmId.
        scheduler.enqueueConfirmationWindowCheckForUser(userB, alarm1, nowMs + 90_000L, nowMs)
        assertEquals(1, client.activeEntries(confirmA).size)
        assertEquals(1, client.activeEntries(confirmB).size)
        scheduler.cancelRecipientSyncWorkBestEffort(userA)
        assertTrue(client.activeEntries(confirmA).isEmpty())
        assertEquals(1, client.activeEntries(confirmB).size)

        // 3. ENQUEUED -> RUNNING TOCTOU regression: simulate an external caller observing ENQUEUED,
        //    WorkManager starting the worker right before REPLACE executes (cancelling the running worker
        //    after CONFIRM_SCHEDULED deleted its row), and the replacement worker recovering at runAttemptCount=0
        //    from durable PENDING_SYNC Room state with zero data loss.
        val toctouClient = StatefulRecipientWorkManagerClient()
        val toctouScheduler = WorkManagerRemoteAlarmSyncScheduler(toctouClient)
        toctouScheduler.enqueueOutboxFlushForUser(userB, delayMs = 60_000L)
        val outboxB = WorkManagerRemoteAlarmSyncScheduler.outboxWorkName(userB)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), toctouClient.getUniqueWorkStates(outboxB))
        // Simulate OS transitioning ENQUEUED -> RUNNING between state query and REPLACE:
        val justStarted = toctouClient.startNext(outboxB)!!
        assertEquals(WorkInfo.State.RUNNING, justStarted.state)
        toctouScheduler.enqueueOutboxFlushForUser(userB, delayMs = 0L)
        // Because justStarted was observed as RUNNING by the in-process client here, verify safe append;
        // also explicitly test forced REPLACE race cancellation recovery below:
        val raceReq = androidx.work.OneTimeWorkRequestBuilder<RemoteAlarmOutboxWorker>()
            .addTag(WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_OUTBOX)
            .addTag(WorkManagerSenderAlarmRefreshScheduler.accountTag(userB))
            .build()
        toctouClient.enqueueUniqueWork(outboxB, ExistingWorkPolicy.REPLACE, raceReq)
        assertEquals(WorkInfo.State.CANCELLED, justStarted.state)
        assertEquals(WorkInfo.State.ENQUEUED, toctouClient.activeEntries(outboxB).single().state)

        // Replacement worker wakes with empty outbox and runAttemptCount = 0; durable PENDING_SYNC alarm recovers!
        val alarms = linkedMapOf(
            alarm1 to LocalAlarmEntity.fromDomain(
                LocalAlarm(
                    id = alarm1,
                    ownerUserId = userB,
                    alarmRequestCode = 9,
                    alarmType = AlarmType.REMOTE,
                    hour = 8,
                    minute = 0,
                    scheduledDateIso = "2026-12-30",
                    timezoneId = "UTC",
                    nextTriggerAtEpochMs = nowMs + 3_600_000L,
                    enabled = true,
                    schedulingPrecision = SchedulingPrecision.EXACT,
                    status = AlarmStatus.SCHEDULED,
                    syncStatus = AlarmSyncStatus.PENDING_SYNC,
                    createdAtEpochMs = nowMs,
                    updatedAtEpochMs = nowMs,
                    remoteStateVersion = 2L,
                    serverStatus = "pending_device",
                    scheduledDeviceId = deviceA,
                    requiresReconcileBeforeRing = true,
                ),
            ),
        )
        val outboxDao = mockk<RemoteAlarmOutboxDao>(relaxed = true) {
            coEvery { resetAllInFlightToPending(any(), any()) } returns 0
            coEvery { getDueItems(any(), any(), any()) } returns emptyList()
            coEvery { getByAlarmId(any()) } returns emptyList()
            coEvery { getNextPendingAttemptEpochMs(any()) } returns null
        }
        val localDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getRemoteAlarmsForUser(userB) } answers { alarms.values.toList() }
        }
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(deviceA, userB, true))
        val barrier = AccountTransitionBarrier(
            FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userB),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userB }
        val lockManager = RemoteAlarmStateLockManager()
        val processor = RemoteAlarmOutboxProcessor(
            outboxDao = outboxDao,
            localAlarmDao = localDao,
            transactionRunner = object : AlarmTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
            lockManager = lockManager,
            schedulerGate = RemoteAlarmSchedulerGate(
                lockManager,
                mockk<AlarmScheduler>(relaxed = true),
                mockk<AlarmPermissionChecker> { every { canScheduleExactAlarms() } returns true },
            ),
            alarmDeviceSyncApi = mockk<AlarmDeviceSyncApi>(relaxed = true),
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = mockk<DeviceRepository>(relaxed = true),
            syncScheduler = toctouScheduler,
            outboxBuilder = RemoteAlarmOutboxBuilder(Json { ignoreUnknownKeys = true; encodeDefaults = true }),
            json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
            clock = Clock.fixed(baseNow, ZoneOffset.UTC),
        )
        val reconciler = mockk<RemoteAlarmReconciler>()
        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userB) } returns
            RemoteReconcileOutcome.Success(1, 0)
        val replacementExecutor = RemoteAlarmOutboxWorkerExecutor(
            outboxProcessor = processor,
            reconciler = reconciler,
            syncScheduler = toctouScheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
        )
        assertEquals(ListenableWorker.Result.success(), replacementExecutor.execute(userB, runAttemptCount = 0))
        coVerify(exactly = 1) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userB) }
    }
}

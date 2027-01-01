package com.uplift.app.platform.alarm.remote

import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.notifications.FcmAlarmPayload
import com.uplift.app.core.notifications.RecipientFcmCommandIngress
import com.uplift.app.core.notifications.RecipientFcmIngressOutcome
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.core.security.StoredRevokedDeviceState
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.FcmDeliveryDedupEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.dto.KnownAlarmResolutionDto
import com.uplift.app.data.remote.dto.ReconcilePendingResponseDto
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmRingingPresenter
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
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
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
class RecipientAlarmForegroundSyncTriggerTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val device1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val device2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val alarm1 = "33333333-3333-4333-8333-333333333333"
    private val delivery1 = "55555555-5555-4555-8555-555555555555"
    private val baseNow = Instant.parse("2027-01-01T12:00:00Z")
    private val fixedClock = Clock.fixed(baseNow, ZoneOffset.UTC)
    private val edgeJson = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }

    private class MemoryBarrierStore(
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

    private class StatefulWorkManagerClient : RecipientWorkManagerClient {
        data class EnqueueCall(
            val uniqueWorkName: String,
            val policy: ExistingWorkPolicy,
            val request: OneTimeWorkRequest,
        )

        val states = linkedMapOf<String, MutableList<WorkInfo.State>>()
        val enqueued = CopyOnWriteArrayList<EnqueueCall>()
        val cancelledTags = CopyOnWriteArrayList<String>()
        @Volatile var failNextEnqueueWith: Throwable? = null

        override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> =
            synchronized(states) { states[uniqueWorkName]?.toList().orEmpty() }

        override suspend fun enqueueUniqueWork(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            failNextEnqueueWith?.let {
                failNextEnqueueWith = null
                throw it
            }
            enqueued += EnqueueCall(uniqueWorkName, policy, request)
            synchronized(states) {
                val list = states.getOrPut(uniqueWorkName) { mutableListOf() }
                when (policy) {
                    ExistingWorkPolicy.REPLACE -> {
                        list.clear()
                        list.add(WorkInfo.State.ENQUEUED)
                    }
                    ExistingWorkPolicy.APPEND_OR_REPLACE -> {
                        if (list.any { it == WorkInfo.State.FAILED || it == WorkInfo.State.CANCELLED }) {
                            list.clear()
                        }
                        list.add(WorkInfo.State.ENQUEUED)
                    }
                    else -> list.add(WorkInfo.State.ENQUEUED)
                }
            }
        }

        override suspend fun cancelAllWorkByTag(tag: String) {
            cancelledTags += tag
            synchronized(states) {
                enqueued.filter { tag in it.request.tags }.forEach { call ->
                    states[call.uniqueWorkName]?.replaceAll { WorkInfo.State.CANCELLED }
                }
            }
        }
    }

    private class RecordingScheduler(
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

    private class TriggerHarness(
        scope: TestScope,
        @Volatile var currentUser: String? = "11111111-1111-4111-8111-111111111111",
        cleanupPending: Boolean = false,
        initialDevice: StoredDeviceIdentity? = StoredDeviceIdentity(
            deviceId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            ownerUserId = "11111111-1111-4111-8111-111111111111",
            isPrimaryAlarmDevice = true,
        ),
        val scheduler: RemoteAlarmSyncScheduler = RecordingScheduler(),
        val monoClockMs: AtomicLong = AtomicLong(1_000_000L),
        minTriggerIntervalMs: Long = DefaultRecipientAlarmForegroundSyncTrigger.DEFAULT_MIN_TRIGGER_INTERVAL_MS,
        extraCleanupRunners: Map<AccountCleanupStage, suspend () -> Unit> = emptyMap(),
    ) {
        val barrierStore = MemoryBarrierStore(isCleanupInProgress = cleanupPending, lastActiveUserId = currentUser)
        val identityStore = FakeIdentityStore(active = initialDevice)
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                extraCleanupRunners[stage] ?: {
                    if (stage == AccountCleanupStage.CLEAR_USER_DATASTORE) {
                        identityStore.clear()
                    }
                }
            },
        )
        val authRepo: AuthRepository = mockk {
            every { currentUserIdOrNull() } answers { currentUser }
        }
        val trigger = DefaultRecipientAlarmForegroundSyncTrigger(
            syncScheduler = scheduler,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
            applicationScope = scope.backgroundScope,
            monotonicTimeMs = { monoClockMs.get() },
            minTriggerIntervalMs = minTriggerIntervalMs,
        )
    }

    // --- Eligibility & Fencing ---

    @Test
    fun eligibilityAndFences_failClosed_andAllowNonPrimaryActiveDevice() = runTest {
        // 1. Unauthenticated (null / invalid UUID).
        val hNull = TriggerHarness(this, currentUser = null)
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedUnauthenticated,
            hNull.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        val hBad = TriggerHarness(this, currentUser = "not-a-uuid")
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedUnauthenticated,
            hBad.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )

        // 2. Cleanup pending.
        val hCleanup = TriggerHarness(this, currentUser = userA, cleanupPending = true)
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedAccountFence,
            hCleanup.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )

        // 3. Active-user mismatch.
        val hMismatch = TriggerHarness(this, currentUser = userA)
        hMismatch.barrierStore.lastActiveUserId = userB
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedAccountFence,
            hMismatch.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )

        // 4. Revoked device.
        val hRevoked = TriggerHarness(this, currentUser = userA)
        hRevoked.identityStore.markRevoked(userA, device1, baseNow.toEpochMilli())
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedDeviceRevoked,
            hRevoked.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )

        // 5. Missing device identity.
        val hNoId = TriggerHarness(this, currentUser = userA, initialDevice = null)
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedNoDeviceIdentity,
            hNoId.trigger.triggerIfNeeded(RecipientForegroundSyncReason.AUTH_READY),
        )

        // 6. Active NON-PRIMARY (demoted) device IS allowed so it reconciles cancellations / releases.
        val recDemoted = RecordingScheduler()
        val hDemoted = TriggerHarness(
            this,
            currentUser = userA,
            initialDevice = StoredDeviceIdentity(device1, userA, isPrimaryAlarmDevice = false),
            scheduler = recDemoted,
        )
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            hDemoted.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(listOf(userA to "fcm_foreground_app_start"), recDemoted.enqueued.toList())
    }

    @Test
    fun midFlightAccountSwitchLogoutAndDeviceReplacement_abortBeforeEnqueue() = runTest {
        // Verify generation change mid-flight blocks enqueue (check simulated via auth swap + logout).
        val rec = RecordingScheduler()
        lateinit var h: TriggerHarness
        val barrierStore = MemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val identityStore = FakeIdentityStore(active = StoredDeviceIdentity(device1, userA, isPrimaryAlarmDevice = true))
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var swapOnSecondRead = true
        val readCount = AtomicInteger(0)
        val authRepo = mockk<AuthRepository> {
            every { currentUserIdOrNull() } answers {
                // Read 1: triggerIfNeeded owner lookup; Read 2: initialCheck (captures device1);
                // Read 3: lockedCheck (device replaced to device2 mid-flight -> must reject).
                if (swapOnSecondRead && readCount.incrementAndGet() == 3) {
                    identityStore.active = StoredDeviceIdentity(device2, userA, isPrimaryAlarmDevice = true)
                }
                userA
            }
        }
        val trigger = DefaultRecipientAlarmForegroundSyncTrigger(
            syncScheduler = rec,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
            deviceIdentityStore = identityStore,
            applicationScope = backgroundScope,
            monotonicTimeMs = { 10_000L },
        )
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedAccountFence,
            trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertTrue(rec.enqueued.isEmpty())

        // Concurrent logout transition during trigger evaluation fails closed cleanly.
        swapOnSecondRead = false
        val logoutRec = RecordingScheduler()
        h = TriggerHarness(this, currentUser = userA, scheduler = logoutRec)
        val logoutJob = async { h.barrier.beginLogoutAndCleanup {} }
        runCurrent()
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedAccountFence,
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(BarrierResult.Clean, logoutJob.await())
        assertTrue(logoutRec.enqueued.isEmpty())
    }

    // --- Monotonic Cooldown & Concurrency ---

    @Test
    fun cooldown_usesMonotonicClock_isScopedByOwnerGenDevice_andNeverRecordsOnFailureOrCancel() = runTest {
        val rec = RecordingScheduler()
        val h = TriggerHarness(this, currentUser = userA, scheduler = rec)

        // 1. First trigger dispatches.
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(1, rec.enqueued.size)

        // 2. Repeated trigger inside 15s is suppressed.
        h.monoClockMs.addAndGet(14_999L)
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedCooldown,
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.AUTH_READY),
        )
        assertEquals(1, rec.enqueued.size)

        // 3. At exactly 15s cooldown expires and dispatches.
        h.monoClockMs.addAndGet(1L)
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.AUTH_READY),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.AUTH_READY),
        )
        assertEquals(2, rec.enqueued.size)

        // 4. Device replacement inside cooldown bypasses cooldown immediately.
        h.identityStore.saveIdentity(StoredDeviceIdentity(device2, userA, isPrimaryAlarmDevice = true))
        h.monoClockMs.addAndGet(1_000L)
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.DEVICE_READY),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.DEVICE_READY),
        )
        assertEquals(3, rec.enqueued.size)

        // 5. Account switch (owner + transitionGeneration change) bypasses cooldown immediately.
        h.currentUser = userB
        h.barrier.ensureReadyForAccount(userB)
        h.identityStore.saveIdentity(StoredDeviceIdentity(device1, userB, isPrimaryAlarmDevice = true))
        h.monoClockMs.addAndGet(500L)
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(4, rec.enqueued.size)

        // 6. Failed enqueue does NOT record cooldown -> immediate retry dispatches.
        h.monoClockMs.addAndGet(20_000L)
        rec.failNextWith = IOException("wm unavailable")
        assertTrue(
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND) is RecipientForegroundSyncOutcome.FailedDispatch,
        )
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(5, rec.enqueued.size)

        // 7. CancellationException propagates and does NOT record cooldown.
        h.monoClockMs.addAndGet(20_000L)
        rec.failNextWith = CancellationException("cancelled")
        try {
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(6, rec.enqueued.size)

        // 8. Same owner, same device, new transitionGeneration bypasses cooldown immediately.
        h.currentUser = userA
        h.barrier.ensureReadyForAccount(userA)
        h.identityStore.saveIdentity(StoredDeviceIdentity(device1, userA, isPrimaryAlarmDevice = true))
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(7, rec.enqueued.size)
    }

    @Test
    fun concurrentForegroundTriggers_serializeAndDispatchOnlyOnce_andTriggerAsyncIsolatesExceptions() = runTest {
        val gateEntered = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val enqueueCount = AtomicInteger(0)
        val rec = RecordingScheduler(
            onEnqueue = { _, _ ->
                if (enqueueCount.incrementAndGet() == 1) {
                    gateEntered.complete(Unit)
                    releaseGate.await()
                }
            },
        )
        val h = TriggerHarness(this, currentUser = userA, scheduler = rec)

        val outcomes = coroutineScope {
            val j1 = async { h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND) }
            gateEntered.await()
            val j2 = async { h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.AUTH_READY) }
            val j3 = async { h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.DEVICE_READY) }
            runCurrent()
            releaseGate.complete(Unit)
            listOf(j1, j2, j3).awaitAll()
        }

        assertEquals(1, outcomes.count { it is RecipientForegroundSyncOutcome.Dispatched })
        assertEquals(2, outcomes.count { it == RecipientForegroundSyncOutcome.SkippedCooldown })
        assertEquals(1, enqueueCount.get())

        // triggerAsync swallows ordinary exceptions without crashing applicationScope.
        h.monoClockMs.addAndGet(20_000L)
        rec.failNextWith = IllegalStateException("unexpected failure")
        h.trigger.triggerAsync(RecipientForegroundSyncReason.APP_FOREGROUND)
        advanceUntilIdle()
    }

    // --- WorkManager Stateful Coalescing & Replacement ---

    @Test
    fun workManagerScheduler_coalescesEnqueuedBlocked_appendsRunning_andReplacesFailedOrCancelled() = runTest {
        val wm = StatefulWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(wm)
        val h = TriggerHarness(this, currentUser = userA, scheduler = scheduler)
        val workName = WorkManagerRemoteAlarmSyncScheduler.syncWorkName(userA)

        // 1. Initial foreground enqueues work with account tag and static non-sensitive input.
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(1, wm.enqueued.size)
        val req = wm.enqueued.single().request
        assertTrue(WorkManagerSenderAlarmRefreshScheduler.accountTag(userA) in req.tags)
        assertEquals(userA, req.workSpec.input.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_OWNER_USER_ID))
        assertEquals("fcm_foreground_app_start", req.workSpec.input.getString(WorkManagerRemoteAlarmSyncScheduler.INPUT_TRIGGER_REASON))

        // 2. ENQUEUED coalesces (no second enqueueUniqueWork).
        h.monoClockMs.addAndGet(20_000L)
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(1, wm.enqueued.size)

        // 3. BLOCKED coalesces.
        wm.states[workName] = mutableListOf(WorkInfo.State.BLOCKED)
        h.monoClockMs.addAndGet(20_000L)
        h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND)
        assertEquals(1, wm.enqueued.size)

        // 4. RUNNING appends follow-up via APPEND_OR_REPLACE.
        wm.states[workName] = mutableListOf(WorkInfo.State.RUNNING)
        h.monoClockMs.addAndGet(20_000L)
        h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND)
        assertEquals(2, wm.enqueued.size)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, wm.enqueued.last().policy)

        // 5. Exhausted retries (FAILED) replaced cleanly on next foreground.
        wm.states[workName] = mutableListOf(WorkInfo.State.FAILED)
        h.monoClockMs.addAndGet(20_000L)
        h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND)
        assertEquals(3, wm.enqueued.size)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, wm.enqueued.last().policy)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), wm.states[workName])

        // 6. CANCELLED work replaced cleanly on next foreground.
        wm.states[workName] = mutableListOf(WorkInfo.State.CANCELLED)
        h.monoClockMs.addAndGet(20_000L)
        h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND)
        assertEquals(4, wm.enqueued.size)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), wm.states[workName])

        // 7. Account cleanup cancels recipient work by account tag.
        scheduler.cancelRecipientSyncWorkBestEffort(userA)
        assertTrue(WorkManagerSenderAlarmRefreshScheduler.accountTag(userA) in wm.cancelledTags)
        assertEquals(listOf(WorkInfo.State.CANCELLED), wm.states[workName])
    }

    // --- End-to-End Recovery Scenarios ---

    @Test
    fun recovery_missedFcmCancel_andDemotedMigrationRelease_convergeThroughAuthoritativeReconciler() = runTest {
        val wm = StatefulWorkManagerClient()
        val scheduler = WorkManagerRemoteAlarmSyncScheduler(wm)
        val lockManager = RemoteAlarmStateLockManager()
        val txRunner = object : AlarmTransactionRunner {
            private val txMutex = Mutex()
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = txMutex.withLock { block() }
        }
        val alarms = linkedMapOf(
            alarm1 to LocalAlarmEntity.fromDomain(
                LocalAlarm(
                    id = alarm1,
                    ownerUserId = userA,
                    alarmRequestCode = 7,
                    alarmType = AlarmType.REMOTE,
                    label = "Wake Up",
                    hour = 7,
                    minute = 0,
                    scheduledDateIso = "2027-01-02",
                    timezoneId = "UTC",
                    nextTriggerAtEpochMs = baseNow.plusSeconds(3600).toEpochMilli(),
                    enabled = true,
                    schedulingPrecision = SchedulingPrecision.EXACT,
                    status = AlarmStatus.SCHEDULED,
                    syncStatus = AlarmSyncStatus.SYNCED,
                    createdAtEpochMs = baseNow.toEpochMilli(),
                    updatedAtEpochMs = baseNow.toEpochMilli(),
                    remoteStateVersion = 2L,
                    serverStatus = "scheduled",
                    scheduledDeviceId = device1,
                    requiresReconcileBeforeRing = false,
                ),
            ),
        )
        val outbox = linkedMapOf<String, RemoteAlarmOutboxEntity>()
        val dedup = linkedMapOf<String, FcmDeliveryDedupEntity>()

        val h = TriggerHarness(
            this,
            currentUser = userA,
            initialDevice = StoredDeviceIdentity(device1, userA, isPrimaryAlarmDevice = false),
            scheduler = scheduler,
        )

        // Step 1: FCM ALARM_CANCEL_REQUESTED arrives but WorkManager enqueue fails -> no dedup row written, alarm stays armed.
        val fcmDedupDao = object : FcmDeliveryDedupDao {
            override suspend fun insertIgnore(entity: FcmDeliveryDedupEntity): Long =
                if (entity.dedupKey in dedup) -1L else { dedup[entity.dedupKey] = entity; 1L }
            override suspend fun getByDedupKey(dedupKey: String): FcmDeliveryDedupEntity? = dedup[dedupKey]
            override suspend fun exists(dedupKey: String): Boolean = dedupKey in dedup
            override suspend fun deleteExpiredByDedupKey(dedupKey: String, nowEpochMs: Long): Int = 0
            override suspend fun pruneExpired(nowEpochMs: Long): Int = 0
            override suspend fun countAll(): Int = dedup.size
        }
        val ingress = RecipientFcmCommandIngress(
            fcmDedupDao = fcmDedupDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            accountTransitionBarrier = h.barrier,
            authRepository = h.authRepo,
            deviceIdentityStore = h.identityStore,
            syncScheduler = scheduler,
            clock = fixedClock,
        )
        wm.failNextEnqueueWith = IOException("wm enqueue failed on final retry")
        val fcmOutcome = ingress.handleCommand(
            FcmAlarmPayload.CancelRequested(
                alarmId = alarm1,
                deliveryId = delivery1,
                dedupKey = "cancel:$alarm1:v3",
                stateVersion = 3L,
                recipientUserId = userA,
                sentAtIso = baseNow.toString(),
            ),
        )
        assertEquals(RecipientFcmIngressOutcome.EnqueueFailed, fcmOutcome)
        assertEquals(0, dedup.size)

        // Step 2: Foreground trigger dispatches (even on demoted non-primary device).
        // Enqueue acceptance alone must NOT mutate local alarm state yet.
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.APP_FOREGROUND),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertEquals(AlarmStatus.SCHEDULED.name, alarms[alarm1]?.status)
        assertEquals(true, alarms[alarm1]?.enabled)

        // Step 3: Execute authoritative RemoteAlarmSyncWorkerExecutor -> disarms alarm & enqueues CONFIRM_CANCELLED.
        val localAlarmDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getReconcilableRemoteAlarmIdsForUser(userA) } returns listOf(alarm1)
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { upsertAlarm(any()) } answers {
                val e = firstArg<LocalAlarmEntity>()
                alarms[e.id] = e
            }
            coEvery { getInstancesForAlarm(any()) } returns emptyList()
            coEvery { getLatestInstance(any()) } returns null
        }
        val outboxDao = mockk<RemoteAlarmOutboxDao>(relaxed = true) {
            coEvery { insertIgnore(any()) } answers {
                val e = firstArg<RemoteAlarmOutboxEntity>()
                if (outbox.values.any { it.dedupKey == e.dedupKey }) -1L else { outbox[e.id] = e; 1L }
            }
        }
        val alarmScheduler = mockk<AlarmScheduler>(relaxed = true)
        val permissionChecker = mockk<AlarmPermissionChecker> { every { canScheduleExactAlarms() } returns true }
        val schedulerGate = RemoteAlarmSchedulerGate(lockManager, alarmScheduler, permissionChecker)
        val api = mockk<AlarmDeviceSyncApi> {
            coEvery { reconcilePending(device1, listOf(alarm1)) } returns AppResult.Success(
                ReconcilePendingResponseDto(
                    complete = true,
                    serverNow = baseNow.toString(),
                    deviceId = device1,
                    isPrimaryAlarmDevice = false,
                    activeAlarms = emptyList(),
                    knownAlarmResolutions = listOf(
                        KnownAlarmResolutionDto(
                            alarmId = alarm1,
                            resolution = "terminal",
                            stateVersion = 3L,
                            status = "cancelled",
                            cancelReason = "sender_cancelled",
                            assignedToThisDevice = false,
                        ),
                    ),
                ),
            )
        }
        val reconciler = RemoteAlarmReconciler(
            localAlarmDao = localAlarmDao,
            outboxDao = outboxDao,
            fcmDedupDao = fcmDedupDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = schedulerGate,
            lifecycleDelegate = mockk(relaxed = true),
            alarmDeviceSyncApi = api,
            authRepository = h.authRepo,
            accountTransitionBarrier = h.barrier,
            deviceIdentityStore = h.identityStore,
            deviceRepository = mockk<DeviceRepository>(relaxed = true),
            permissionChecker = permissionChecker,
            presenter = mockk<AlarmRingingPresenter>(relaxed = true),
            syncScheduler = scheduler,
            outboxBuilder = RemoteAlarmOutboxBuilder(edgeJson),
            clock = fixedClock,
            appConfig = AppConfig(),
        )
        val outboxProcessor = mockk<RemoteAlarmOutboxProcessor> {
            coEvery { flushDueItems(userA) } returns OutboxFlushSummary(requiresFollowUpReconcile = false)
        }
        val workerResult = RemoteAlarmSyncWorkerExecutor(
            reconciler = reconciler,
            outboxProcessor = outboxProcessor,
            accountTransitionBarrier = h.barrier,
            authRepository = h.authRepo,
            deviceIdentityStore = h.identityStore,
        ).execute(rawOwnerUserId = userA, runAttemptCount = 0)

        assertEquals(ListenableWorker.Result.success(), workerResult)
        assertEquals(AlarmStatus.CANCELLED.name, alarms[alarm1]?.status)
        assertEquals(false, alarms[alarm1]?.enabled)
        assertEquals(3L, alarms[alarm1]?.remoteStateVersion)
        verify(atLeast = 1) { alarmScheduler.cancelAllForAlarm(7) }
        coVerify(exactly = 1) { api.reconcilePending(device1, listOf(alarm1)) }
    }

    @Test
    fun recovery_deviceReEnrollmentAfterRevocation_allowsImmediateDeviceReadyDispatch() = runTest {
        val rec = RecordingScheduler()
        val h = TriggerHarness(this, currentUser = userA, scheduler = rec)

        // Revoked device is blocked fail-closed.
        h.identityStore.markRevoked(userA, device1, baseNow.toEpochMilli())
        assertEquals(
            RecipientForegroundSyncOutcome.SkippedDeviceRevoked,
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.APP_FOREGROUND),
        )
        assertTrue(rec.enqueued.isEmpty())

        // After re-enrollment persists active identity, DEVICE_READY dispatches immediately.
        h.identityStore.saveIdentity(StoredDeviceIdentity(device1, userA, isPrimaryAlarmDevice = true))
        assertEquals(
            RecipientForegroundSyncOutcome.Dispatched(RecipientForegroundSyncReason.DEVICE_READY),
            h.trigger.triggerIfNeeded(RecipientForegroundSyncReason.DEVICE_READY),
        )
        assertEquals(listOf(userA to "fcm_foreground_device_ready"), rec.enqueued.toList())
    }
}

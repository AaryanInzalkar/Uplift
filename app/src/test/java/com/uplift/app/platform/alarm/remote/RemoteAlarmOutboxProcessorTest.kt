package com.uplift.app.platform.alarm.remote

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
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.api.AlarmDeviceSyncApiImpl
import com.uplift.app.data.remote.api.EdgeFunctionHttpResponse
import com.uplift.app.data.remote.api.EdgeFunctionTransport
import com.uplift.app.data.remote.dto.ConfirmCancelledResponseDto
import com.uplift.app.data.remote.dto.ConfirmMigrationReleaseResponseDto
import com.uplift.app.data.remote.dto.ConfirmScheduledResponseDto
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.ReportLifecycleResponseDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.InstanceServerSyncState
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalSerializationApi::class)
class RemoteAlarmOutboxProcessorTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val deviceId = "44444444-4444-4444-8444-444444444444"
    private val alarmId = "55555555-5555-4555-8555-555555555555"
    private val baseNow = Instant.parse("2026-12-26T07:00:00Z")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    private val builder = RemoteAlarmOutboxBuilder(json)

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = current
    }

    private inner class Harness(var now: Instant = baseNow) {
        val clock = MutableClock(now)
        val alarms = linkedMapOf<String, LocalAlarmEntity>()
        val instances = linkedMapOf<String, AlarmInstanceEntity>()
        val outbox = linkedMapOf<String, RemoteAlarmOutboxEntity>()
        var currentUser: String? = userA
        var inTransaction = false
        val lockManager = RemoteAlarmStateLockManager()
        val barrierStore = object : BarrierStateStore {
            override var isCleanupInProgress: Boolean = false
            override var lastActiveUserId: String? = userA
            override var failedStageName: String? = null
            override fun commitState(cleanupInProgress: Boolean, lastActiveUserId: String?, failedStageName: String?): Boolean {
                isCleanupInProgress = cleanupInProgress
                this.lastActiveUserId = lastActiveUserId
                this.failedStageName = failedStageName
                return true
            }
        }
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val identityStore = object : DeviceIdentityStore {
            var id: StoredDeviceIdentity? = StoredDeviceIdentity(
                deviceId = deviceId,
                ownerUserId = userA,
                isPrimaryAlarmDevice = true,
                lastSyncedNotificationsEnabled = true,
                lastSyncedExactAlarmAvailable = true,
                lastSyncedAppVersion = "0.1.0",
                lastSyncedOsVersion = "16",
                lastRegisteredAtEpochMs = baseNow.toEpochMilli(),
            )
            var revoked: StoredRevokedDeviceState? = null
            override fun getIdentity() = id
            override fun getForUser(ownerUserId: String) = id?.takeIf { it.ownerUserId == ownerUserId }
            override fun saveIdentity(identity: StoredDeviceIdentity): Boolean { id = identity; revoked = null; return true }
            override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean {
                id = id?.copy(isPrimaryAlarmDevice = isPrimary); return true
            }
            override fun clear(): Boolean { id = null; revoked = null; return true }
            override fun getRevokedStateForUser(ownerUserId: String): StoredRevokedDeviceState? =
                revoked?.takeIf { it.ownerUserId == ownerUserId }
            override fun markRevoked(ownerUserId: String, revokedDeviceId: String, revokedAtEpochMs: Long): Boolean {
                id = null
                revoked = StoredRevokedDeviceState(ownerUserId, revokedDeviceId, revokedAtEpochMs)
                return true
            }
        }
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T {
                inTransaction = true
                return try { block() } finally { inTransaction = false }
            }
        }
        val localDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { getRemoteAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }
            }
            coEvery { getInstancesForAlarm(any()) } answers {
                val aid = firstArg<String>()
                instances.values.filter { it.alarmId == aid }
            }
            coEvery { getLatestPrimaryInstance(any()) } answers {
                val aid = firstArg<String>()
                instances.values.firstOrNull { it.alarmId == aid && it.instanceKind == AlarmInstanceKind.PRIMARY.name }
            }
            coEvery { upsertAlarm(any()) } answers {
                val e = firstArg<LocalAlarmEntity>()
                alarms[e.id] = e
            }
            coEvery { upsertInstance(any()) } answers {
                val e = firstArg<AlarmInstanceEntity>()
                instances[e.id] = e
            }
        }
        val outboxDao = mockk<RemoteAlarmOutboxDao>(relaxed = true) {
            coEvery { resetAllInFlightToPending(any(), any()) } answers {
                val uid = firstArg<String>()
                var count = 0
                outbox.replaceAll { _, e ->
                    if (e.ownerUserId == uid && e.status == RemoteOutboxStatus.IN_FLIGHT.name) {
                        count++
                        e.copy(status = RemoteOutboxStatus.PENDING.name)
                    } else e
                }
                count
            }
            coEvery { getDueItems(any(), any(), any()) } answers {
                val uid = firstArg<String>()
                val ts = secondArg<Long>()
                outbox.values.filter {
                    it.ownerUserId == uid && it.status == RemoteOutboxStatus.PENDING.name && it.nextAttemptAtEpochMs <= ts
                }
            }
            coEvery { getByDedupKey(any(), any()) } answers {
                val uid = firstArg<String>()
                val dk = secondArg<String>()
                outbox.values.firstOrNull { it.ownerUserId == uid && it.dedupKey == dk }
            }
            coEvery { getByAlarmId(any()) } answers {
                val aid = firstArg<String>()
                outbox.values.filter { it.alarmId == aid }
            }
            coEvery { deleteTerminalFailedByAlarmIdAndActions(any(), any()) } answers {
                val aid = firstArg<String>()
                val actions = secondArg<List<String>>().toSet()
                val toDelete = outbox.values.filter {
                    it.alarmId == aid &&
                        it.status == RemoteOutboxStatus.TERMINAL_FAILED.name &&
                        it.actionType in actions
                }.map { it.id }
                toDelete.forEach { outbox.remove(it) }
                toDelete.size
            }
            coEvery { updateAttemptState(any(), any(), any(), any(), any(), any()) } answers {
                val id = firstArg<String>()
                val cur = outbox[id] ?: return@answers
                outbox[id] = cur.copy(
                    status = secondArg(),
                    attemptCount = thirdArg(),
                    nextAttemptAtEpochMs = arg(3),
                    lastErrorCode = arg(4),
                    updatedAtEpochMs = arg(5),
                )
            }
            coEvery { insertIgnore(any()) } answers {
                val e = firstArg<RemoteAlarmOutboxEntity>()
                if (outbox.values.any { it.ownerUserId == e.ownerUserId && it.dedupKey == e.dedupKey }) -1L
                else { outbox[e.id] = e; 1L }
            }
            coEvery { deleteById(any()) } answers { outbox.remove(firstArg()) }
            coEvery { getNextPendingAttemptEpochMs(any()) } answers {
                val uid = firstArg<String>()
                outbox.values.filter { it.ownerUserId == uid && it.status == RemoteOutboxStatus.PENDING.name }
                    .minOfOrNull { it.nextAttemptAtEpochMs }
            }
        }
        val api = mockk<AlarmDeviceSyncApi>()
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val perms = mockk<AlarmPermissionChecker>(relaxed = true) { every { canScheduleExactAlarms() } returns true }
        val gate = RemoteAlarmSchedulerGate(lockManager, scheduler, perms)
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentUser } }
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val syncScheduler = mockk<RemoteAlarmSyncScheduler>(relaxed = true)
        val processor = RemoteAlarmOutboxProcessor(
            outboxDao = outboxDao,
            localAlarmDao = localDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = gate,
            alarmDeviceSyncApi = api,
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = deviceRepo,
            syncScheduler = syncScheduler,
            outboxBuilder = builder,
            json = json,
            clock = clock,
        )

        fun seedAlarm(
            status: AlarmStatus = AlarmStatus.SCHEDULED,
            syncStatus: AlarmSyncStatus = AlarmSyncStatus.PENDING_SYNC,
            serverStatus: String = "pending_device",
            requiresReconcile: Boolean = true,
            instanceState: AlarmInstanceState? = null,
        ) {
            alarms[alarmId] = LocalAlarmEntity.fromDomain(
                LocalAlarm(
                    id = alarmId,
                    ownerUserId = userA,
                    alarmRequestCode = 7,
                    alarmType = AlarmType.REMOTE,
                    hour = 7,
                    minute = 0,
                    scheduledDateIso = "2026-12-26",
                    timezoneId = "UTC",
                    enabled = true,
                    schedulingPrecision = SchedulingPrecision.EXACT,
                    status = status,
                    syncStatus = syncStatus,
                    createdAtEpochMs = baseNow.toEpochMilli() - 60_000L,
                    updatedAtEpochMs = baseNow.toEpochMilli() - 60_000L,
                    remoteStateVersion = 1L,
                    serverStatus = serverStatus,
                    scheduledDeviceId = deviceId,
                    requiresReconcileBeforeRing = requiresReconcile,
                ),
            )
            if (instanceState != null) {
                instances["inst-1"] = AlarmInstanceEntity(
                    id = "inst-1",
                    alarmId = alarmId,
                    ownerUserId = userA,
                    instanceKind = AlarmInstanceKind.PRIMARY.name,
                    scheduledForEpochMs = baseNow.toEpochMilli(),
                    state = instanceState.name,
                    deliveryMode = null,
                    resolutionReason = null,
                    snoozeCount = 0,
                    snoozeUntilEpochMs = null,
                    followUpAtEpochMs = null,
                    triggeredAtEpochMs = baseNow.toEpochMilli(),
                    autoSilenceAtEpochMs = baseNow.toEpochMilli() + 900_000L,
                    stoppedAtEpochMs = null,
                    confirmedAtEpochMs = baseNow.toEpochMilli(),
                    confirmationDeadlineEpochMs = null,
                    createdAtEpochMs = baseNow.toEpochMilli(),
                    triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
                    serverSyncState = InstanceServerSyncState.PENDING_SYNC.name,
                )
            }
        }
    }

    @Test
    fun confirmScheduledSuccess_keepsPendingSyncAndRequestsFollowUpReconcile_outsideLockAndTx() = runTest {
        val h = Harness()
        h.seedAlarm()
        val item = builder.confirmScheduled(userA, alarmId, deviceId, 1L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.confirmScheduled(alarmId, deviceId) } coAnswers {
            assertFalse(h.inTransaction)
            h.lockManager.withAlarmLock(alarmId) {}
            AppResult.Success(ConfirmScheduledResponseDto("scheduled", "scheduled", 2L, mustCancelLocal = false))
        }

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.succeeded)
        assertTrue(summary.requiresFollowUpReconcile)
        assertTrue(h.outbox.isEmpty())
        assertEquals(AlarmSyncStatus.PENDING_SYNC.name, h.alarms[alarmId]?.syncStatus)
        assertTrue(h.alarms[alarmId]!!.requiresReconcileBeforeRing)
    }

    @Test
    fun confirmScheduledCancelRequested_disarmsAndEnqueuesConfirmCancelled() = runTest {
        val h = Harness()
        h.seedAlarm()
        val item = builder.confirmScheduled(userA, alarmId, deviceId, 1L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.confirmScheduled(alarmId, deviceId) } returns
            AppResult.Success(ConfirmScheduledResponseDto("cancel_requested", "cancel_requested", 3L, mustCancelLocal = true, reason = "cancelled_by_sender"))

        h.processor.flushDueItems()
        assertEquals("cancel_requested", h.alarms[alarmId]?.serverStatus)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_CANCELLED.name })
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(7) }
    }

    @Test
    fun frozenLifecyclePayload_sentVerbatimAfterClockAdvanceAndTransientRetry() = runTest {
        val h = Harness()
        h.seedAlarm(status = AlarmStatus.COMPLETED, serverStatus = "triggered", instanceState = AlarmInstanceState.CONFIRMED)
        val confirmItem = builder.confirmWakeup(
            ownerUserId = userA,
            alarmId = alarmId,
            deviceId = deviceId,
            primaryTriggeredAtEpochMs = baseNow.toEpochMilli(),
            confirmedAtEpochMs = baseNow.plusSeconds(120).toEpochMilli(),
            nowEpochMs = baseNow.plusSeconds(120).toEpochMilli(),
        )
        h.outbox[confirmItem.id] = confirmItem
        h.clock.current = baseNow.plusSeconds(120)

        val capturedRequests = mutableListOf<ReportLifecycleRequestDto>()
        var attempts = 0
        coEvery { h.api.reportLifecycle(capture(capturedRequests)) } coAnswers {
            attempts++
            if (attempts == 1) AppResult.Failure(AppError.NetworkUnavailable)
            else AppResult.Success(ReportLifecycleResponseDto(alarmId, "completed", 4L, confirmedAt = baseNow.plusSeconds(120).toString(), replayed = true))
        }

        val first = h.processor.flushDueItems()
        assertEquals(1, first.failedTransient)
        assertEquals(RemoteOutboxStatus.PENDING.name, h.outbox[confirmItem.id]?.status)
        assertEquals(1, h.outbox[confirmItem.id]?.attemptCount)

        // Advance clock by 10 minutes: retry MUST send the exact frozen confirmedAt timestamp!
        h.clock.current = baseNow.plusSeconds(600)
        val second = h.processor.flushDueItems()
        assertEquals(1, second.succeeded)
        assertTrue(h.outbox.isEmpty())
        assertEquals(capturedRequests[0], capturedRequests[1])
        assertEquals(baseNow.plusSeconds(120).toString(), capturedRequests[1].confirmedAt)
        assertEquals(InstanceServerSyncState.SYNCED.name, h.instances["inst-1"]?.serverSyncState)
    }

    @Test
    fun confirmationRejected_marksTerminalFailedAndPreservesLocalConfirmed() = runTest {
        val h = Harness()
        h.seedAlarm(status = AlarmStatus.COMPLETED, serverStatus = "expired", instanceState = AlarmInstanceState.CONFIRMED)
        val item = builder.confirmWakeup(userA, alarmId, deviceId, baseNow.toEpochMilli(), baseNow.plusSeconds(60).toEpochMilli(), baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.reportLifecycle(any()) } returns AppResult.Failure(AppError.ConfirmationRejected)

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.failedPermanent)
        assertEquals(RemoteOutboxStatus.TERMINAL_FAILED.name, h.outbox[item.id]?.status)
        assertEquals(AlarmInstanceState.CONFIRMED.name, h.instances["inst-1"]?.state)
        assertEquals(InstanceServerSyncState.REJECTED_WINDOW_CLOSED.name, h.instances["inst-1"]?.serverSyncState)
    }

    @Test
    fun inFlightOrphanReclaimedAndConfirmCancelledSealsCancelled() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val orphan = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
            .copy(status = RemoteOutboxStatus.IN_FLIGHT.name)
        h.outbox[orphan.id] = orphan
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Success(ConfirmCancelledResponseDto(alarmId, "cancelled", 4L, replayed = true))

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.succeeded)
        assertEquals(AlarmStatus.CANCELLED.name, h.alarms[alarmId]?.status)
        assertEquals(AlarmSyncStatus.SYNCED.name, h.alarms[alarmId]?.syncStatus)
        assertFalse(h.alarms[alarmId]!!.requiresReconcileBeforeRing)
    }

    @Test
    fun accountSwitchDuringHttp_discardsResponseWithoutPrematureDeleteOrMutation() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val item = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } coAnswers {
            h.currentUser = userB
            h.barrierStore.lastActiveUserId = userB
            AppResult.Success(ConfirmCancelledResponseDto(alarmId, "cancelled", 4L))
        }

        val summary = h.processor.flushDueItems()
        assertTrue(summary.pausedAuth)
        assertEquals("cancel_requested", h.alarms[alarmId]?.serverStatus)
        assertTrue(h.outbox.containsKey(item.id))
    }

    @Test
    fun deviceRevokedDuringOutbox_disarmsAlarmsAndStopsWithoutRetryStorm() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val item = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Failure(AppError.DeviceRevokedOrInvalid)

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.failedPermanent)
        assertTrue(summary.pausedAuth)
        assertEquals(RemoteOutboxStatus.TERMINAL_FAILED.name, h.outbox[item.id]?.status)
        assertFalse(h.alarms[alarmId]!!.enabled)
        assertEquals(null, h.alarms[alarmId]!!.nextTriggerAtEpochMs)
        assertTrue(h.alarms[alarmId]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 1) { h.deviceRepo.handleDeviceRevokedOrInvalid(userA, deviceId) }
        coVerify(exactly = 0) { h.deviceRepo.ensureDeviceRegistered(any()) }
        coVerify(exactly = 0) { h.syncScheduler.enqueueReconcileAndFlushForUser(any(), any()) }
    }

    @Test
    fun sessionBindingRequiredDuringOutbox_bindsOnce_retriesOrRequeuesPendingWithoutPermanentFailure() = runTest {
        // Case 1: binding succeeds -> retries item once and completes cleanly.
        val hOk = Harness()
        hOk.seedAlarm(serverStatus = "cancel_requested")
        val itemOk = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        hOk.outbox[itemOk.id] = itemOk
        val boundIdentity = StoredDeviceIdentity(deviceId, userA, true)
        coEvery { hOk.api.confirmCancelled(alarmId, deviceId) } returnsMany listOf(
            AppResult.Failure(AppError.DeviceSessionBindingRequired),
            AppResult.Success(ConfirmCancelledResponseDto(alarmId, "cancelled", 4L)),
        )
        coEvery { hOk.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns AppResult.Success(boundIdentity)

        val okSummary = hOk.processor.flushDueItems()
        assertEquals(1, okSummary.succeeded)
        assertEquals(0, okSummary.failedPermanent)
        assertFalse(okSummary.pausedAuth)
        coVerify(exactly = 1) { hOk.deviceRepo.attemptSingleSessionBinding(userA, deviceId) }
        coVerify(exactly = 2) { hOk.api.confirmCancelled(alarmId, deviceId) }

        // Case 2: binding fails or retry still needs binding -> requeued PENDING (NOT TERMINAL_FAILED) and pauses.
        val hPause = Harness()
        hPause.seedAlarm(serverStatus = "cancel_requested")
        val itemPause = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        hPause.outbox[itemPause.id] = itemPause
        coEvery { hPause.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hPause.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns
            AppResult.Success(boundIdentity)

        val pauseSummary = hPause.processor.flushDueItems()
        assertEquals(0, pauseSummary.failedPermanent)
        assertTrue(pauseSummary.pausedAuth)
        assertEquals(RemoteOutboxStatus.PENDING.name, hPause.outbox[itemPause.id]?.status)
        assertEquals("DEVICE_SESSION_BINDING_REQUIRED", hPause.outbox[itemPause.id]?.lastErrorCode)
        assertEquals(0, hPause.outbox[itemPause.id]?.attemptCount)
        coVerify(exactly = 1) { hPause.deviceRepo.attemptSingleSessionBinding(userA, deviceId) }
        coVerify(exactly = 2) { hPause.api.confirmCancelled(alarmId, deviceId) }

        // Case 3: binding fails with DeviceRevokedOrInvalid AND marks store revoked -> STILL marks TERMINAL_FAILED and disarms.
        val hRevoked = Harness()
        hRevoked.seedAlarm(serverStatus = "cancel_requested")
        val itemRevoked = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        hRevoked.outbox[itemRevoked.id] = itemRevoked
        coEvery { hRevoked.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hRevoked.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } coAnswers {
            hRevoked.identityStore.markRevoked(userA, deviceId, baseNow.toEpochMilli())
            AppResult.Failure(AppError.DeviceRevokedOrInvalid)
        }

        val revokedSummary = hRevoked.processor.flushDueItems()
        assertEquals(1, revokedSummary.failedPermanent)
        assertTrue(revokedSummary.pausedAuth)
        assertEquals(RemoteOutboxStatus.TERMINAL_FAILED.name, hRevoked.outbox[itemRevoked.id]?.status)
        assertFalse(hRevoked.alarms[alarmId]!!.enabled)
        assertEquals(null, hRevoked.alarms[alarmId]!!.nextTriggerAtEpochMs)
        assertTrue(hRevoked.alarms[alarmId]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 1) { hRevoked.deviceRepo.handleDeviceRevokedOrInvalid(userA, deviceId) }
        coVerify(exactly = 0) { hRevoked.deviceRepo.ensureDeviceRegistered(any()) }
        coVerify(exactly = 0) { hRevoked.syncScheduler.enqueueReconcileAndFlushForUser(any(), any()) }

        // Case 4: transient binding failure restores IN_FLIGHT -> PENDING with backoff and schedules delayed retry.
        val hTransient = Harness()
        hTransient.seedAlarm(serverStatus = "cancel_requested")
        val itemTransient = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        hTransient.outbox[itemTransient.id] = itemTransient
        coEvery { hTransient.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hTransient.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns
            AppResult.Failure(AppError.NetworkUnavailable)

        val transientSummary = hTransient.processor.flushDueItems()
        assertEquals(1, transientSummary.failedTransient)
        assertEquals(0, transientSummary.failedPermanent)
        assertFalse(transientSummary.pausedAuth)
        assertEquals(RemoteOutboxStatus.PENDING.name, hTransient.outbox[itemTransient.id]?.status)
        assertEquals("SESSION_BINDING_TRANSIENT", hTransient.outbox[itemTransient.id]?.lastErrorCode)
        assertEquals(1, hTransient.outbox[itemTransient.id]?.attemptCount)
        assertTrue(hTransient.outbox[itemTransient.id]!!.nextAttemptAtEpochMs > baseNow.toEpochMilli())
        coVerify(exactly = 1) { hTransient.syncScheduler.enqueueOutboxFlushForUser(userA, any()) }

        // Case 5: deviceId changes during binding -> does NOT resend stale payload, restores PENDING, requests follow-up reconcile.
        val hChanged = Harness()
        hChanged.seedAlarm(serverStatus = "cancel_requested")
        val itemChanged = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        hChanged.outbox[itemChanged.id] = itemChanged
        val newDeviceId = "99999999-9999-4999-8999-999999999999"
        coEvery { hChanged.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hChanged.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } coAnswers {
            val newIdentity = StoredDeviceIdentity(newDeviceId, userA, true)
            hChanged.identityStore.saveIdentity(newIdentity)
            AppResult.Success(newIdentity)
        }

        val changedSummary = hChanged.processor.flushDueItems()
        assertTrue(changedSummary.pausedAuth)
        assertTrue(changedSummary.requiresFollowUpReconcile)
        assertEquals(0, changedSummary.failedPermanent)
        assertEquals(RemoteOutboxStatus.PENDING.name, hChanged.outbox[itemChanged.id]?.status)
        coVerify(exactly = 1) { hChanged.api.confirmCancelled(alarmId, deviceId) }
    }

    @Test
    fun flushDueItems_rejectsExpectedOwnerMismatch_andSchedulesDelayedFlushOutsideLocks() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val item = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        val otherUser = "22222222-2222-4222-8222-222222222222"

        val mismatched = h.processor.flushDueItems(expectedOwnerUserId = otherUser)
        assertTrue(mismatched.pausedAuth)
        assertEquals(0, mismatched.succeeded)
        coVerify(exactly = 0) { h.api.confirmCancelled(any(), any()) }

        // Prove delayed enqueueOutboxFlushForUser runs strictly outside alarm & exclusive cleanup locks.
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns AppResult.Failure(AppError.NetworkUnavailable)
        var acquiredExclusiveLockDuringSchedule = false
        coEvery { h.syncScheduler.enqueueOutboxFlushForUser(userA, any()) } coAnswers {
            h.lockManager.withExclusiveCleanupLock {
                acquiredExclusiveLockDuringSchedule = true
            }
        }
        val transient = h.processor.flushDueItems(expectedOwnerUserId = userA.uppercase())
        assertEquals(1, transient.failedTransient)
        assertTrue(acquiredExclusiveLockDuringSchedule)
    }

    @Test
    fun flushDueItems_detectsDurablePendingConfirmationReconcileOnlyWhenConfirmRowDeleted() = runTest {
        val h = Harness()
        // Enabled SCHEDULED + PENDING_SYNC + requiresReconcileBeforeRing=true with NO CONFIRM_SCHEDULED row -> must reconcile!
        h.seedAlarm(
            status = AlarmStatus.SCHEDULED,
            syncStatus = AlarmSyncStatus.PENDING_SYNC,
            serverStatus = "pending_device",
            requiresReconcile = true,
        )
        val strandedSummary = h.processor.flushDueItems(expectedOwnerUserId = userA)
        assertTrue(strandedSummary.requiresFollowUpReconcile)

        // With a legitimately backed-off PENDING CONFIRM_SCHEDULED row -> must NOT trigger premature follow-up reconcile.
        val pendingConfirm = builder.confirmScheduled(userA, alarmId, deviceId, 1L, baseNow.toEpochMilli())
            .copy(nextAttemptAtEpochMs = baseNow.plusSeconds(300).toEpochMilli())
        h.outbox[pendingConfirm.id] = pendingConfirm
        val awaitingConfirmSummary = h.processor.flushDueItems(expectedOwnerUserId = userA)
        assertFalse(awaitingConfirmSummary.requiresFollowUpReconcile)

        // After authoritative reconcile marks alarm SYNCED + requiresReconcileBeforeRing=false -> no follow-up reconcile.
        h.outbox.clear()
        h.alarms[alarmId] = h.alarms[alarmId]!!.copy(
            syncStatus = AlarmSyncStatus.SYNCED.name,
            serverStatus = "scheduled",
            requiresReconcileBeforeRing = false,
        )
        val syncedSummary = h.processor.flushDueItems(expectedOwnerUserId = userA)
        assertFalse(syncedSummary.requiresFollowUpReconcile)
    }

    @Test
    fun overlappingFlushDueItems_cannotResetActiveInFlightOrDuplicateDispatch() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val item = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
        h.outbox[item.id] = item

        val httpEntered = CompletableDeferred<Unit>()
        val releaseHttp = CompletableDeferred<Unit>()
        var dispatchCount = 0
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } coAnswers {
            dispatchCount++
            httpEntered.complete(Unit)
            releaseHttp.await()
            AppResult.Success(ConfirmCancelledResponseDto(alarmId, "cancelled", 4L))
        }

        val firstJob = async { h.processor.flushDueItems() }
        httpEntered.await()
        assertEquals(RemoteOutboxStatus.IN_FLIGHT.name, h.outbox[item.id]?.status)

        val secondJob = async { h.processor.flushDueItems() }
        testScheduler.runCurrent()
        // Second worker must be serialized behind flushMutex and MUST NOT reset IN_FLIGHT.
        assertEquals(RemoteOutboxStatus.IN_FLIGHT.name, h.outbox[item.id]?.status)
        assertEquals(1, dispatchCount)

        releaseHttp.complete(Unit)
        val first = firstJob.await()
        val second = secondJob.await()
        assertEquals(1, dispatchCount)
        assertEquals(1, first.succeeded)
        assertEquals(0, second.succeeded)
        assertTrue(h.outbox.isEmpty())
    }

    @Test
    fun handshakeActions_doNotExpirePast24h_andTerminalFailedDoesNotBlockRetry() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val oldItem = builder.confirmCancelled(
            userA, alarmId, deviceId, 3L,
            nowEpochMs = baseNow.minusSeconds(26L * 3600L).toEpochMilli(),
        )
        h.outbox[oldItem.id] = oldItem
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns AppResult.Failure(AppError.NetworkUnavailable)

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.failedTransient)
        assertEquals(0, summary.failedPermanent)
        assertEquals(RemoteOutboxStatus.PENDING.name, h.outbox[oldItem.id]?.status)

        // Contrast: lifecycle item past 24h DOES enter TERMINAL_FAILED.
        val oldLifecycle = builder.reportTriggered(
            userA, alarmId, deviceId,
            triggeredAtEpochMs = baseNow.minusSeconds(26L * 3600L).toEpochMilli(),
            nowEpochMs = baseNow.minusSeconds(26L * 3600L).toEpochMilli(),
        )
        h.outbox.clear()
        h.outbox[oldLifecycle.id] = oldLifecycle
        coEvery { h.api.reportLifecycle(any()) } returns AppResult.Failure(AppError.NetworkUnavailable)
        val lifeSummary = h.processor.flushDueItems()
        assertEquals(1, lifeSummary.failedPermanent)
        assertEquals(RemoteOutboxStatus.TERMINAL_FAILED.name, h.outbox[oldLifecycle.id]?.status)
    }

    @Test
    fun reportTriggeredSuccess_keepsPrimaryPendingSyncWhileConfirmWakeupQueued_thenConfirmCompletes() = runTest {
        val h = Harness()
        h.seedAlarm(status = AlarmStatus.COMPLETED, serverStatus = "scheduled", instanceState = AlarmInstanceState.CONFIRMED)
        val triggeredItem = builder.reportTriggered(userA, alarmId, deviceId, baseNow.toEpochMilli(), baseNow.toEpochMilli())
        val confirmItem = builder.confirmWakeup(userA, alarmId, deviceId, baseNow.toEpochMilli(), baseNow.plusSeconds(60).toEpochMilli(), baseNow.plusSeconds(60).toEpochMilli())
        h.outbox[triggeredItem.id] = triggeredItem
        h.outbox[confirmItem.id] = confirmItem
        h.clock.current = baseNow.plusSeconds(60)

        var call = 0
        coEvery { h.api.reportLifecycle(any()) } coAnswers {
            call++
            if (call == 1) {
                AppResult.Success(ReportLifecycleResponseDto(alarmId, "triggered", 3L, triggeredAt = baseNow.toString()))
            } else {
                AppResult.Failure(AppError.NetworkUnavailable)
            }
        }

        val first = h.processor.flushDueItems()
        assertEquals(1, first.succeeded)
        assertEquals(1, first.failedTransient)
        // Primary instance MUST stay PENDING_SYNC until CONFIRM_WAKEUP succeeds!
        assertEquals(InstanceServerSyncState.PENDING_SYNC.name, h.instances["inst-1"]?.serverSyncState)
        assertEquals(AlarmStatus.COMPLETED.name, h.alarms[alarmId]?.status)

        // Now CONFIRM_WAKEUP succeeds -> primary flips to SYNCED and status remains COMPLETED.
        coEvery { h.api.reportLifecycle(any()) } returns
            AppResult.Success(ReportLifecycleResponseDto(alarmId, "completed", 4L, confirmedAt = baseNow.plusSeconds(60).toString()))
        h.clock.current = baseNow.plusSeconds(120)
        val second = h.processor.flushDueItems()
        assertEquals(1, second.succeeded)
        assertEquals(InstanceServerSyncState.SYNCED.name, h.instances["inst-1"]?.serverSyncState)
        assertEquals(AlarmStatus.COMPLETED.name, h.alarms[alarmId]?.status)
    }

    @Test
    fun confirmMigrationRelease_returningCancelRequested_enqueuesConfirmCancelledAndRequestsReconcile() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "scheduled")
        val item = builder.confirmMigrationRelease(userA, alarmId, deviceId, 2L, baseNow.toEpochMilli())
        h.outbox[item.id] = item
        coEvery { h.api.confirmMigrationRelease(alarmId, deviceId) } returns
            AppResult.Success(ConfirmMigrationReleaseResponseDto(alarmId, "cancel_requested", 3L, migrationState = "none"))

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.succeeded)
        assertTrue(summary.requiresFollowUpReconcile)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_CANCELLED.name })
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(7) }
    }

    @Test
    fun realAccountTransitionBarrier_serializesInFlightReclaimWithCleanup() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val orphan = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
            .copy(status = RemoteOutboxStatus.IN_FLIGHT.name)
        h.outbox[orphan.id] = orphan

        val revokeEntered = CompletableDeferred<Unit>()
        val releaseRevoke = CompletableDeferred<Unit>()
        val logoutJob = async {
            h.barrier.beginLogoutAndCleanup {
                revokeEntered.complete(Unit)
                releaseRevoke.await()
            }
        }
        revokeEntered.await()

        val summary = h.processor.flushDueItems()
        assertTrue(summary.pausedAuth)
        assertEquals(RemoteOutboxStatus.IN_FLIGHT.name, h.outbox[orphan.id]?.status)
        coVerify(exactly = 0) { h.outboxDao.resetAllInFlightToPending(any(), any()) }

        releaseRevoke.complete(Unit)
        logoutJob.await()
    }

    @Test
    fun realAlarmDeviceSyncApiImpl_roundTripsAllOutboxBuilderPayloads() = runTest {
        val sentBodies = mutableListOf<String>()
        val transport = object : EdgeFunctionTransport {
            override suspend fun postJson(functionName: String, jsonBody: String): AppResult<EdgeFunctionHttpResponse> {
                assertEquals("alarm-device-sync", functionName)
                sentBodies.add(jsonBody)
                val response = when {
                    jsonBody.contains("confirm_scheduled") -> """{"outcome":"scheduled","status":"scheduled","state_version":2,"must_cancel_local":false}"""
                    jsonBody.contains("report_scheduling_failed") -> """{"status":"scheduling_failed","state_version":2,"failure_reason":"exact_alarm_denied"}"""
                    jsonBody.contains("confirm_cancelled") -> """{"alarm_id":"$alarmId","status":"cancelled","state_version":3}"""
                    jsonBody.contains("confirm_migration_release") -> """{"alarm_id":"$alarmId","status":"pending_device","state_version":3,"migration_state":"awaiting_new_schedule"}"""
                    jsonBody.contains("report_missed") -> """{"alarm_id":"$alarmId","status":"expired","expiry_outcome":"missed_reported_by_device","state_version":3}"""
                    else -> """{"alarm_id":"$alarmId","status":"completed","state_version":4}"""
                }
                return AppResult.Success(EdgeFunctionHttpResponse(200, response))
            }

            override suspend fun postDeviceRevokeDuringCleanup(jsonBody: String): AppResult<EdgeFunctionHttpResponse> =
                error("Not used")
        }

        val realApi = AlarmDeviceSyncApiImpl(transport, json)
        val h = Harness()
        val apiProcessor = RemoteAlarmOutboxProcessor(
            outboxDao = h.outboxDao,
            localAlarmDao = h.localDao,
            transactionRunner = h.txRunner,
            lockManager = h.lockManager,
            schedulerGate = h.gate,
            alarmDeviceSyncApi = realApi,
            authRepository = h.authRepo,
            accountTransitionBarrier = h.barrier,
            deviceIdentityStore = h.identityStore,
            deviceRepository = h.deviceRepo,
            syncScheduler = h.syncScheduler,
            outboxBuilder = builder,
            json = json,
            clock = h.clock,
        )

        h.seedAlarm(status = AlarmStatus.SCHEDULED, serverStatus = "pending_device")
        val nowMs = baseNow.toEpochMilli()
        val allItems = listOf(
            builder.confirmScheduled(userA, alarmId, deviceId, 1L, nowMs),
            builder.reportSchedulingFailed(userA, alarmId, deviceId, 1L, SchedulingFailureReasonWire.EXACT_ALARM_DENIED, nowMs),
            builder.confirmCancelled(userA, alarmId, deviceId, 2L, nowMs),
            builder.confirmMigrationRelease(userA, alarmId, deviceId, 2L, nowMs),
            builder.reportTriggered(userA, alarmId, deviceId, nowMs, nowMs),
            builder.confirmWakeup(userA, alarmId, deviceId, nowMs, nowMs + 60_000L, nowMs),
            builder.reportUnconfirmed(userA, alarmId, deviceId, nowMs, UnconfirmedReasonWire.WINDOW_EXPIRED_LOCAL, nowMs),
            builder.reportMissed(userA, alarmId, deviceId, baseNow.toString(), nowMs),
        )
        allItems.forEach { h.outbox[it.id] = it }

        val summary = apiProcessor.flushDueItems()
        assertEquals(8, summary.succeeded)
        assertEquals(0, summary.failedPermanent)
        assertEquals(0, summary.failedTransient)
        assertEquals(8, sentBodies.size)
        assertTrue(sentBodies.any { it.contains(""""event_type":"triggered"""") && it.contains(""""triggered_at":"${baseNow}"""") })
        assertTrue(sentBodies.any { it.contains(""""event_type":"confirm_wakeup"""") && it.contains(""""confirmed_at":""") })
        assertTrue(sentBodies.any { it.contains(""""event_type":"unconfirmed"""") && it.contains(""""unconfirmed_reason":"window_expired_local"""") })
        assertTrue(sentBodies.any { it.contains(""""action":"report_missed"""") && it.contains(""""reported_at":"${baseNow}"""") })
    }

    @Test
    fun flushDueItems_resetAllInFlightToPending_waitsOnCleanupGateWhileExclusiveCleanupLockIsHeld() = runTest {
        val h = Harness()
        h.seedAlarm(serverStatus = "cancel_requested")
        val orphan = builder.confirmCancelled(userA, alarmId, deviceId, 3L, baseNow.toEpochMilli())
            .copy(status = RemoteOutboxStatus.IN_FLIGHT.name)
        h.outbox[orphan.id] = orphan
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns
            AppResult.Success(ConfirmCancelledResponseDto(alarmId, "cancelled", 4L))

        val gateAcquired = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val exclusiveJob = launch {
            h.lockManager.withExclusiveCleanupLock {
                gateAcquired.complete(Unit)
                releaseGate.await()
            }
        }
        gateAcquired.await()

        // Keep isCleanupInProgress = false so flushDueItems passes isFenceIntact() and blocks on cleanupGate.
        val flushJob = async { h.processor.flushDueItems() }
        testScheduler.runCurrent()

        coVerify(exactly = 0) { h.outboxDao.resetAllInFlightToPending(any(), any()) }
        assertEquals(RemoteOutboxStatus.IN_FLIGHT.name, h.outbox[orphan.id]?.status)

        releaseGate.complete(Unit)
        exclusiveJob.join()
        val summary = flushJob.await()
        assertEquals(1, summary.succeeded)
        coVerify(exactly = 1) { h.outboxDao.resetAllInFlightToPending(userA, baseNow.toEpochMilli()) }
    }

    @Test
    fun outboxProcessor_preservesLargeLongStateVersionsAboveIntMaxWithoutClamping() = runTest {
        val h = Harness()
        val v1 = 2_147_483_648L // Int.MAX_VALUE + 1
        val v2 = 2_147_483_649L
        h.seedAlarm(serverStatus = "pending_device")
        h.alarms[alarmId] = h.alarms[alarmId]!!.copy(remoteStateVersion = v1)
        val confirmItem = builder.confirmScheduled(userA, alarmId, deviceId, v1, baseNow.toEpochMilli())
        h.outbox[confirmItem.id] = confirmItem
        coEvery { h.api.confirmScheduled(alarmId, deviceId) } returns AppResult.Success(
            ConfirmScheduledResponseDto("scheduled", "scheduled", v2, mustCancelLocal = false),
        )

        val summary = h.processor.flushDueItems()
        assertEquals(1, summary.succeeded)
        assertEquals(v2, h.alarms[alarmId]?.remoteStateVersion)

        // Confirm cancellation with a still-larger safe Long version preserves exact value.
        val vMax = 9_007_199_254_740_991L
        val cancelItem = builder.confirmCancelled(userA, alarmId, deviceId, v2, baseNow.toEpochMilli())
        h.outbox[cancelItem.id] = cancelItem
        coEvery { h.api.confirmCancelled(alarmId, deviceId) } returns AppResult.Success(
            ConfirmCancelledResponseDto(alarmId, "cancelled", vMax, replayed = true),
        )
        val cancelSummary = h.processor.flushDueItems()
        assertEquals(1, cancelSummary.succeeded)
        assertEquals(vMax, h.alarms[alarmId]?.remoteStateVersion)
    }
}

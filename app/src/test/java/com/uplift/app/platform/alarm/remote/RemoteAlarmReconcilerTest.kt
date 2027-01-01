package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.core.security.StoredRevokedDeviceState
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.data.remote.dto.KnownAlarmResolutionDto
import com.uplift.app.data.remote.dto.ReconcileActiveAlarmDto
import com.uplift.app.data.remote.dto.ReconcilePendingResponseDto
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppError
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
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalSerializationApi::class)
class RemoteAlarmReconcilerTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val senderId = "33333333-3333-4333-8333-333333333333"
    private val deviceId = "44444444-4444-4444-8444-444444444444"
    private val alarmId = "55555555-5555-4555-8555-555555555555"
    private val serverNow = Instant.parse("2026-12-26T06:00:00Z")
    private val futureAt = Instant.parse("2026-12-26T07:00:00Z")
    private val expiresAt = Instant.parse("2026-12-26T06:30:00Z")
    private val clock = Clock.fixed(serverNow, ZoneOffset.UTC)
    private val config = AppConfig()
    private val edgeJson = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }

    private class FakeHarness(
        val ownerUserId: String,
        val deviceId: String,
        val now: Instant,
        val clock: Clock,
        val config: AppConfig,
        val json: Json,
        var isPrimary: Boolean = true,
        var exactGranted: Boolean = true,
    ) {
        val alarms = linkedMapOf<String, LocalAlarmEntity>()
        val instances = linkedMapOf<String, AlarmInstanceEntity>()
        val outbox = linkedMapOf<String, RemoteAlarmOutboxEntity>()
        var currentUser: String? = ownerUserId
        var inTransaction = false
        var nextReqCode = 1

        val lockManager = RemoteAlarmStateLockManager()
        val barrierStore = object : BarrierStateStore {
            override var isCleanupInProgress: Boolean = false
            override var lastActiveUserId: String? = ownerUserId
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
            var stored: StoredDeviceIdentity? = StoredDeviceIdentity(
                deviceId = deviceId,
                ownerUserId = ownerUserId,
                isPrimaryAlarmDevice = isPrimary,
                lastSyncedNotificationsEnabled = true,
                lastSyncedExactAlarmAvailable = exactGranted,
                lastSyncedAppVersion = "0.1.0",
                lastSyncedOsVersion = "16",
                lastRegisteredAtEpochMs = now.toEpochMilli(),
            )
            var revoked: StoredRevokedDeviceState? = null
            override fun getIdentity(): StoredDeviceIdentity? = stored
            override fun getForUser(ownerUserId: String): StoredDeviceIdentity? =
                stored?.takeIf { it.ownerUserId == ownerUserId }
            override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
                stored = identity
                revoked = null
                return true
            }
            override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean): Boolean {
                stored = stored?.copy(isPrimaryAlarmDevice = isPrimary)
                return true
            }
            override fun clear(): Boolean {
                stored = null
                revoked = null
                return true
            }
            override fun getRevokedStateForUser(ownerUserId: String): StoredRevokedDeviceState? =
                revoked?.takeIf { it.ownerUserId == ownerUserId }
            override fun markRevoked(ownerUserId: String, revokedDeviceId: String, revokedAtEpochMs: Long): Boolean {
                stored = null
                revoked = StoredRevokedDeviceState(ownerUserId, revokedDeviceId, revokedAtEpochMs)
                return true
            }
        }
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T {
                inTransaction = true
                return try {
                    block()
                } finally {
                    inTransaction = false
                }
            }
        }
        val localDao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { getInstance(any()) } answers { instances[firstArg()] }
            coEvery { getRemoteAlarmIdsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }.map { it.id }
            }
            coEvery { getReconcilableRemoteAlarmIdsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }.map { it.id }
            }
            coEvery { getRemoteAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }
            }
            coEvery { getInstancesForAlarm(any()) } answers {
                val aid = firstArg<String>()
                instances.values.filter { it.alarmId == aid }.sortedByDescending { it.createdAtEpochMs }
            }
            coEvery { getLatestPrimaryInstance(any()) } answers {
                val aid = firstArg<String>()
                instances.values.filter { it.alarmId == aid && it.instanceKind == AlarmInstanceKind.PRIMARY.name }
                    .maxByOrNull { it.createdAtEpochMs }
            }
            coEvery { nextRequestCode() } answers { nextReqCode++ }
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
            coEvery { insertIgnore(any()) } answers {
                val e = firstArg<RemoteAlarmOutboxEntity>()
                val exists = outbox.values.any { it.ownerUserId == e.ownerUserId && it.dedupKey == e.dedupKey }
                if (exists) -1L else {
                    outbox[e.id] = e
                    1L
                }
            }
            coEvery { getByAlarmId(any()) } answers {
                val aid = firstArg<String>()
                outbox.values.filter { it.alarmId == aid }
            }
            coEvery { deleteByAlarmIdAndActions(any(), any()) } answers {
                val aid = firstArg<String>()
                val actions = secondArg<List<String>>().toSet()
                val toDelete = outbox.values.filter { it.alarmId == aid && it.actionType in actions }.map { it.id }
                toDelete.forEach { outbox.remove(it) }
                toDelete.size
            }
            coEvery { deleteTerminalFailedByAlarmIdAndActions(any(), any()) } answers {
                val aid = firstArg<String>()
                val actions = secondArg<List<String>>().toSet()
                val toDelete = outbox.values.filter {
                    it.alarmId == aid &&
                        it.status == com.uplift.app.data.local.db.entity.RemoteOutboxStatus.TERMINAL_FAILED.name &&
                        it.actionType in actions
                }.map { it.id }
                toDelete.forEach { outbox.remove(it) }
                toDelete.size
            }
        }
        val fcmDedupDao = mockk<FcmDeliveryDedupDao>(relaxed = true)
        val scheduler = mockk<AlarmScheduler>(relaxed = true) {
            every { scheduleAlarmTrigger(any(), any(), any(), any(), any(), any()) } answers {
                if (exactGranted) SchedulingPrecision.EXACT else SchedulingPrecision.UNSCHEDULED
            }
        }
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true) {
            every { canScheduleExactAlarms() } answers { exactGranted }
            every { canPostAudibleFallbackNotification() } returns false
        }
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true) {
            every { tryStartRemoteForegroundService(any()) } returns true
        }
        val schedulerGate = RemoteAlarmSchedulerGate(lockManager, scheduler, permissions)
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val syncScheduler = mockk<RemoteAlarmSyncScheduler>(relaxed = true)
        val outboxBuilder = RemoteAlarmOutboxBuilder(json)
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentUser } }
        val api = mockk<AlarmDeviceSyncApi>()
        val lifecycleDelegate = RemoteAlarmLifecycleDelegate(
            localAlarmDao = localDao,
            outboxDao = outboxDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = schedulerGate,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = deviceRepo,
            syncScheduler = syncScheduler,
            outboxBuilder = outboxBuilder,
            clock = clock,
            appConfig = config,
        )
        val reconciler = RemoteAlarmReconciler(
            localAlarmDao = localDao,
            outboxDao = outboxDao,
            fcmDedupDao = fcmDedupDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = schedulerGate,
            lifecycleDelegate = lifecycleDelegate,
            alarmDeviceSyncApi = api,
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceIdentityStore = identityStore,
            deviceRepository = deviceRepo,
            permissionChecker = permissions,
            presenter = presenter,
            syncScheduler = syncScheduler,
            outboxBuilder = outboxBuilder,
            clock = clock,
            appConfig = config,
        )
    }

    private fun seedRemoteAlarm(
        h: FakeHarness,
        id: String = alarmId,
        serverStatus: String = "scheduled",
        syncStatus: AlarmSyncStatus = AlarmSyncStatus.SYNCED,
        version: Long = 2L,
        primaryTriggeredAt: Long? = null,
        evidence: AlarmTriggerEvidence? = null,
        instanceState: AlarmInstanceState = AlarmInstanceState.RINGING,
        resolutionReason: AlarmResolutionReason? = null,
        scheduledAt: Instant = futureAt,
        requiresReconcile: Boolean = false,
        status: AlarmStatus = AlarmStatus.SCHEDULED,
    ) {
        h.alarms[id] = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = id,
                ownerUserId = userA,
                alarmRequestCode = 10,
                alarmType = AlarmType.REMOTE,
                hour = 7,
                minute = 0,
                scheduledDateIso = "2026-12-26",
                timezoneId = "UTC",
                nextTriggerAtEpochMs = scheduledAt.toEpochMilli(),
                enabled = true,
                schedulingPrecision = SchedulingPrecision.EXACT,
                status = status,
                syncStatus = syncStatus,
                createdAtEpochMs = serverNow.toEpochMilli() - 60_000L,
                updatedAtEpochMs = serverNow.toEpochMilli() - 60_000L,
                requestedByUserId = senderId,
                remoteStateVersion = version,
                serverStatus = serverStatus,
                scheduledDeviceId = deviceId,
                serverScheduledAtEpochMs = scheduledAt.toEpochMilli(),
                primaryTriggeredAtEpochMs = primaryTriggeredAt,
                requiresReconcileBeforeRing = requiresReconcile,
            ),
        )
        if (evidence != null) {
            h.instances["inst-$id"] = AlarmInstanceEntity(
                id = "inst-$id",
                alarmId = id,
                ownerUserId = userA,
                instanceKind = AlarmInstanceKind.PRIMARY.name,
                scheduledForEpochMs = scheduledAt.toEpochMilli(),
                state = instanceState.name,
                deliveryMode = null,
                resolutionReason = resolutionReason?.name,
                snoozeCount = 0,
                snoozeUntilEpochMs = null,
                followUpAtEpochMs = null,
                triggeredAtEpochMs = primaryTriggeredAt,
                autoSilenceAtEpochMs = serverNow.toEpochMilli() + 600_000L,
                stoppedAtEpochMs = if (instanceState == AlarmInstanceState.UNCONFIRMED) serverNow.toEpochMilli() else null,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = primaryTriggeredAt?.plus(900_000L),
                createdAtEpochMs = serverNow.toEpochMilli(),
                triggerEvidence = evidence.name,
            )
        }
    }

    private fun activeDto(
        status: String,
        version: Long = 1L,
        migrationState: String = "none",
        assigned: Boolean = true,
        scheduledAt: Instant = futureAt,
        requestExpiresAt: Instant? = expiresAt,
    ) = ReconcileActiveAlarmDto(
        alarmId = alarmId,
        stateVersion = version,
        status = status,
        cancelReason = if (status == "cancel_requested") "cancelled_by_sender" else null,
        migrationState = migrationState,
        assignedToThisDevice = assigned,
        scheduledAt = scheduledAt.toString(),
        requestExpiresAt = requestExpiresAt?.toString(),
        timezoneId = "UTC",
        requestedByUserId = senderId,
        confirmationMethod = "maths",
        followUpEnabled = false,
    )

    @Test
    fun pendingDevice_exactGranted_armsProvisionallyKeepsPendingSyncAndEnqueuesConfirmScheduled() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = true)
        coEvery { h.api.reconcilePending(deviceId, any()) } coAnswers {
            // Prove HTTP executes strictly outside alarm locks and Room transactions.
            assertFalse(h.inTransaction)
            h.lockManager.withAlarmLock(alarmId) {}
            AppResult.Success(
                ReconcilePendingResponseDto(
                    complete = true,
                    serverNow = serverNow.toString(),
                    deviceId = deviceId,
                    isPrimaryAlarmDevice = true,
                    activeAlarms = listOf(activeDto("pending_device", version = 1L)),
                    knownAlarmResolutions = emptyList(),
                ),
            )
        }

        val outcome = h.reconciler.reconcileForCurrentUser()
        assertTrue(outcome is RemoteReconcileOutcome.Success)
        val saved = h.alarms[alarmId]!!
        assertEquals(AlarmSyncStatus.PENDING_SYNC.name, saved.syncStatus)
        assertTrue(saved.requiresReconcileBeforeRing)
        assertEquals(SchedulingPrecision.EXACT.name, saved.schedulingPrecision)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_SCHEDULED.name })
        verify(exactly = 1) { h.scheduler.scheduleAlarmTrigger(alarmId, any(), AlarmInstanceKind.PRIMARY, futureAt.toEpochMilli(), false, 0) }
    }

    @Test
    fun pendingDevice_exactDenied_reportsSchedulingFailedWithZeroApproximateFallback() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = false)
        coEvery { h.api.reconcilePending(deviceId, any()) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                complete = true,
                serverNow = serverNow.toString(),
                deviceId = deviceId,
                isPrimaryAlarmDevice = true,
                activeAlarms = listOf(activeDto("pending_device", version = 1L)),
                knownAlarmResolutions = emptyList(),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        val saved = h.alarms[alarmId]!!
        assertEquals(AlarmStatus.SCHEDULING_FAILED.name, saved.status)
        assertEquals(SchedulingPrecision.UNSCHEDULED.name, saved.schedulingPrecision)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name })
        verify(exactly = 0) { h.scheduler.scheduleAlarmTrigger(any(), any(), any(), any(), true, any()) }
    }

    @Test
    fun alreadyScheduled_exactDenied_disarmsAndDoesNotReportSchedulingFailed() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = false)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = 2, requiresReconcile = true)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                complete = true,
                serverNow = serverNow.toString(),
                deviceId = deviceId,
                isPrimaryAlarmDevice = true,
                activeAlarms = listOf(activeDto("scheduled", version = 2L)),
                knownAlarmResolutions = listOf(
                    KnownAlarmResolutionDto(alarmId, "active", 2L, "scheduled", migrationState = "none", assignedToThisDevice = true),
                ),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        val saved = h.alarms[alarmId]!!
        assertEquals("scheduled", saved.serverStatus)
        assertEquals(SchedulingPrecision.UNSCHEDULED.name, saved.schedulingPrecision)
        assertTrue(saved.requiresReconcileBeforeRing)
        assertTrue(h.outbox.values.none { it.actionType == RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name })
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(10) }
    }

    @Test
    fun cancelRequested_respectsFourStateEvidenceMatrix() = runTest {
        // NONE -> disarm, stay cancel_requested, enqueue CONFIRM_CANCELLED
        val hNone = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hNone, serverStatus = "scheduled", version = 2, evidence = AlarmTriggerEvidence.NONE)
        coEvery { hNone.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("cancel_requested", version = 3L)), emptyList()),
        )
        hNone.reconciler.reconcileForCurrentUser()
        assertEquals("cancel_requested", hNone.alarms[alarmId]?.serverStatus)
        assertFalse(hNone.alarms[alarmId]?.status == AlarmStatus.CANCELLED.name)
        assertTrue(hNone.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_CANCELLED.name })

        // ALERT_STARTING -> disarm, preserve ALERT_STARTING, withhold BOTH confirm_cancelled and report_triggered
        val hStart = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hStart, serverStatus = "scheduled", version = 2, evidence = AlarmTriggerEvidence.ALERT_STARTING)
        coEvery { hStart.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("cancel_requested", version = 3L)), emptyList()),
        )
        hStart.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmTriggerEvidence.ALERT_STARTING.name, hStart.instances["inst-$alarmId"]?.triggerEvidence)
        assertTrue(hStart.outbox.isEmpty())
        verify(atLeast = 1) { hStart.scheduler.cancelAllForAlarm(10) }
        verify(exactly = 1) { hStart.presenter.stopForegroundService() }

        // ALERT_DISPATCHED -> preserve triggered, NEVER enqueue confirm_cancelled
        val hDisp = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(
            hDisp,
            serverStatus = "scheduled",
            version = 2,
            primaryTriggeredAt = serverNow.toEpochMilli(),
            evidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
        )
        coEvery { hDisp.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("cancel_requested", version = 3L)), emptyList()),
        )
        hDisp.reconciler.reconcileForCurrentUser()
        assertTrue(hDisp.outbox.values.none { it.actionType == RemoteOutboxActionType.CONFIRM_CANCELLED.name })
        verify(exactly = 0) { hDisp.scheduler.cancelAllForAlarm(any()) }
    }

    @Test
    fun notFound_reassigned_staleVersion_andTerminalExpiredHandledAccurately() = runTest {
        // not_found disarms cleanly
        val hNotFound = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hNotFound, version = 2)
        coEvery { hNotFound.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "not_found", 0L, null, assignedToThisDevice = false)),
            ),
        )
        hNotFound.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.CANCELLED.name, hNotFound.alarms[alarmId]?.status)
        verify(atLeast = 1) { hNotFound.scheduler.cancelAllForAlarm(10) }

        // reassigned_to_other_device disarms cleanly
        val hReassigned = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hReassigned, version = 2)
        coEvery { hReassigned.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, false, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "reassigned_to_other_device", 3L, "pending_device", migrationState = "awaiting_new_schedule", assignedToThisDevice = false)),
            ),
        )
        hReassigned.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.CANCELLED.name, hReassigned.alarms[alarmId]?.status)
        assertFalse(hReassigned.identityStore.getForUser(userA)!!.isPrimaryAlarmDevice)

        // stale state_version ignored
        val hStale = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hStale, serverStatus = "scheduled", version = 5)
        coEvery { hStale.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "cancelled", assignedToThisDevice = false)),
            ),
        )
        hStale.reconciler.reconcileForCurrentUser()
        assertEquals("scheduled", hStale.alarms[alarmId]?.serverStatus)
        assertEquals(5L, hStale.alarms[alarmId]?.remoteStateVersion)

        // expired(unconfirmed_past_scheduled_time) with NONE evidence post-grace enqueues REPORT_MISSED
        val pastScheduled = serverNow.minusSeconds(20 * 60)
        val hExpired = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hExpired, serverStatus = "scheduled", version = 2, scheduledAt = pastScheduled, evidence = AlarmTriggerEvidence.NONE)
        coEvery { hExpired.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "expired", expiryOutcome = "unconfirmed_past_scheduled_time", assignedToThisDevice = true)),
            ),
        )
        hExpired.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.MISSED.name, hExpired.alarms[alarmId]?.status)
        assertTrue(hExpired.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_MISSED.name })
    }

    @Test
    fun accountSwitchMidHttp_discardsResponseWithoutMutatingRoomOrScheduler() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, version = 2)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } coAnswers {
            h.currentUser = userB
            h.barrierStore.lastActiveUserId = userB
            AppResult.Success(
                ReconcilePendingResponseDto(
                    true, serverNow.toString(), deviceId, true, emptyList(),
                    listOf(KnownAlarmResolutionDto(alarmId, "terminal", 4L, "cancelled", assignedToThisDevice = false)),
                ),
            )
        }

        val outcome = h.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.SkippedUnauthenticated, outcome)
        assertEquals("scheduled", h.alarms[alarmId]?.serverStatus)
        assertEquals(2L, h.alarms[alarmId]?.remoteStateVersion)
        verify(exactly = 0) { h.scheduler.cancelAllForAlarm(any()) }
    }

    @Test
    fun deviceRevokedError_disarmsUnfiredAlarmsWithoutTaintedReRegistration() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, version = 2, primaryTriggeredAt = null)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns
            AppResult.Failure(AppError.DeviceRevokedOrInvalid)

        val outcome = h.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.DeviceRevoked, outcome)
        assertFalse(h.alarms[alarmId]!!.enabled)
        assertEquals(null, h.alarms[alarmId]!!.nextTriggerAtEpochMs)
        assertTrue(h.alarms[alarmId]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 1) { h.deviceRepo.handleDeviceRevokedOrInvalid(userA, deviceId) }
        coVerify(exactly = 0) { h.deviceRepo.ensureDeviceRegistered(any()) }
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(10) }
    }

    @Test
    fun sessionBindingRequired_bindsAtMostOnce_retriesOnSuccess_andPreventsLoop() = runTest {
        // Case 1: binding succeeds -> retries reconcile once and succeeds.
        val hOk = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hOk, version = 2, primaryTriggeredAt = null)
        val boundIdentity = StoredDeviceIdentity(deviceId, userA, true)
        coEvery { hOk.api.reconcilePending(deviceId, listOf(alarmId)) } returnsMany listOf(
            AppResult.Failure(AppError.DeviceSessionBindingRequired),
            AppResult.Success(
                ReconcilePendingResponseDto(
                    true, serverNow.toString(), deviceId, true,
                    emptyList(),
                    listOf(KnownAlarmResolutionDto(alarmId, "active", 2L, "scheduled", assignedToThisDevice = true)),
                ),
            ),
        )
        coEvery { hOk.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns AppResult.Success(boundIdentity)

        val okOutcome = hOk.reconciler.reconcileForCurrentUser()
        assertTrue(okOutcome is RemoteReconcileOutcome.Success)
        coVerify(exactly = 1) { hOk.deviceRepo.attemptSingleSessionBinding(userA, deviceId) }
        coVerify(exactly = 2) { hOk.api.reconcilePending(deviceId, listOf(alarmId)) }

        // Case 2: retry still returns DEVICE_SESSION_BINDING_REQUIRED -> SessionBindingBlocked (never endless retry).
        val hLoop = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hLoop, version = 2, primaryTriggeredAt = null)
        coEvery { hLoop.api.reconcilePending(deviceId, listOf(alarmId)) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hLoop.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns AppResult.Success(boundIdentity)

        val loopOutcome = hLoop.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.SessionBindingBlocked, loopOutcome)
        coVerify(exactly = 1) { hLoop.deviceRepo.attemptSingleSessionBinding(userA, deviceId) }
        coVerify(exactly = 2) { hLoop.api.reconcilePending(deviceId, listOf(alarmId)) }
        verify(exactly = 0) { hLoop.scheduler.cancelAllForAlarm(any()) }

        // Case 3: binding fails transiently -> RetryableFailure; subsequent call recovers.
        val hTransient = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hTransient, version = 2, primaryTriggeredAt = null)
        coEvery { hTransient.api.reconcilePending(deviceId, listOf(alarmId)) } returnsMany listOf(
            AppResult.Failure(AppError.DeviceSessionBindingRequired),
            AppResult.Failure(AppError.DeviceSessionBindingRequired),
            AppResult.Success(
                ReconcilePendingResponseDto(
                    true, serverNow.toString(), deviceId, true,
                    emptyList(),
                    listOf(KnownAlarmResolutionDto(alarmId, "active", 2L, "scheduled", assignedToThisDevice = true)),
                ),
            ),
        )
        coEvery { hTransient.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returnsMany listOf(
            AppResult.Failure(AppError.NetworkUnavailable),
            AppResult.Success(boundIdentity),
        )
        assertEquals(RemoteReconcileOutcome.RetryableFailure, hTransient.reconciler.reconcileForCurrentUser())
        assertTrue(hTransient.reconciler.reconcileForCurrentUser() is RemoteReconcileOutcome.Success)

        // Case 4: non-transient binding failures (FreshAuthRequired, Unauthorized, persistent binding) -> SessionBindingBlocked.
        for (err in listOf(AppError.DeviceSessionBindingRequired, AppError.FreshAuthRequired, AppError.Unauthorized)) {
            val hBlocked = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
            seedRemoteAlarm(hBlocked, version = 2, primaryTriggeredAt = null)
            coEvery { hBlocked.api.reconcilePending(deviceId, listOf(alarmId)) } returns
                AppResult.Failure(AppError.DeviceSessionBindingRequired)
            coEvery { hBlocked.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } returns
                AppResult.Failure(err)

            assertEquals(
                "Expected SessionBindingBlocked for $err",
                RemoteReconcileOutcome.SessionBindingBlocked,
                hBlocked.reconciler.reconcileForCurrentUser(),
            )
        }

        // Case 5: binding fails with DeviceRevokedOrInvalid AND marks store revoked -> STILL disarms and reports DeviceRevoked.
        val hRevoked = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hRevoked, version = 2, primaryTriggeredAt = null)
        coEvery { hRevoked.api.reconcilePending(deviceId, listOf(alarmId)) } returns
            AppResult.Failure(AppError.DeviceSessionBindingRequired)
        coEvery { hRevoked.deviceRepo.attemptSingleSessionBinding(userA, deviceId) } coAnswers {
            hRevoked.identityStore.markRevoked(userA, deviceId, serverNow.toEpochMilli())
            AppResult.Failure(AppError.DeviceRevokedOrInvalid)
        }

        val revokedOutcome = hRevoked.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.DeviceRevoked, revokedOutcome)
        assertFalse(hRevoked.alarms[alarmId]!!.enabled)
        assertEquals(null, hRevoked.alarms[alarmId]!!.nextTriggerAtEpochMs)
        assertTrue(hRevoked.alarms[alarmId]!!.requiresReconcileBeforeRing)
        verify(atLeast = 1) { hRevoked.scheduler.cancelAllForAlarm(10) }
        coVerify(exactly = 1) { hRevoked.deviceRepo.handleDeviceRevokedOrInvalid(userA, deviceId) }
        coVerify(exactly = 0) { hRevoked.deviceRepo.ensureDeviceRegistered(any()) }
    }

    @Test
    fun scheduledWithinGraceWindow_commitsSyncedAndTriggersPhase1Immediately() = runTest {
        val justDue = serverNow.minusSeconds(60)
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = true)
        seedRemoteAlarm(h, serverStatus = "scheduled", syncStatus = AlarmSyncStatus.PENDING_SYNC, version = 2, scheduledAt = justDue, requiresReconcile = true)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true,
                listOf(activeDto("scheduled", version = 2L, scheduledAt = justDue)),
                emptyList(),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        val inst = h.instances.values.singleOrNull()
        assertNotNull(inst)
        assertEquals(AlarmInstanceState.RINGING.name, inst?.state)
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, inst?.triggerEvidence)
        verify(exactly = 1) { h.presenter.tryStartRemoteForegroundService(any()) }
    }

    @Test
    fun migrationAwaitingOldCancel_disarmsAndEnqueuesConfirmMigrationRelease() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = 2, evidence = AlarmTriggerEvidence.NONE)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, false,
                listOf(activeDto("scheduled", version = 3L, migrationState = "awaiting_old_cancel", assigned = true)),
                emptyList(),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_MIGRATION_RELEASE.name })
        assertEquals("awaiting_old_cancel", h.alarms[alarmId]?.migrationState)
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(10) }
    }

    @Test
    fun reconcileFirstExpiredWindowCheck_enqueuesWindowExpiredLocalOnlyWhenServerTriggeredAndNoConfirmQueued() = runTest {
        val triggeredAtMs = serverNow.minusSeconds(16 * 60).toEpochMilli()
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(
            h,
            serverStatus = "triggered",
            version = 3,
            primaryTriggeredAt = triggeredAtMs,
            evidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
            instanceState = AlarmInstanceState.UNCONFIRMED,
            resolutionReason = AlarmResolutionReason.USER_STOPPED,
            status = AlarmStatus.UNCONFIRMED,
        )
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true)),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })
        assertTrue(h.outbox.values.any { it.payloadJson.contains("window_expired_local") })
    }

    @Test
    fun cancelRequested_cancelsNonDispatchedRingingInstance_preservingEvidence() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = 2, evidence = AlarmTriggerEvidence.ALERT_STARTING, instanceState = AlarmInstanceState.RINGING)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("cancel_requested", version = 3L)), emptyList()),
        )

        h.reconciler.reconcileForCurrentUser()
        val inst = h.instances["inst-$alarmId"]!!
        assertEquals(AlarmInstanceState.CANCELLED.name, inst.state)
        assertEquals(AlarmResolutionReason.CANCELLED.name, inst.resolutionReason)
        assertEquals(AlarmTriggerEvidence.ALERT_STARTING.name, inst.triggerEvidence)
        assertNull(inst.autoSilenceAtEpochMs)
        assertNull(inst.confirmationDeadlineEpochMs)
        assertTrue(h.outbox.isEmpty())
    }

    @Test
    fun scheduledWithinGraceWindow_doesNotRetriggerForTriggerAcceptedOrAlertStarting() = runTest {
        val justDue = serverNow.minusSeconds(60)
        for (ev in listOf(AlarmTriggerEvidence.TRIGGER_ACCEPTED, AlarmTriggerEvidence.ALERT_STARTING)) {
            val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = true)
            seedRemoteAlarm(h, serverStatus = "scheduled", version = 2, scheduledAt = justDue, evidence = ev, instanceState = AlarmInstanceState.RINGING)
            coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
                ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("scheduled", version = 3L, scheduledAt = justDue)), emptyList()),
            )
            h.reconciler.reconcileForCurrentUser()
            assertEquals("Duplicate instance created for $ev", 1, h.instances.size)
            assertEquals(3L, h.alarms[alarmId]?.remoteStateVersion)
            verify(exactly = 0) { h.presenter.tryStartRemoteForegroundService(any()) }
        }
    }

    @Test
    fun pendingConfirmWakeup_survivesTerminalUnconfirmed_withoutRejectedWindowClosed() = runTest {
        val triggeredAtMs = serverNow.minusSeconds(25 * 60).toEpochMilli()
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(
            h,
            serverStatus = "triggered",
            version = 3,
            primaryTriggeredAt = triggeredAtMs,
            evidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
            instanceState = AlarmInstanceState.CONFIRMED,
            status = AlarmStatus.COMPLETED,
        )
        h.instances["inst-$alarmId"] = h.instances["inst-$alarmId"]!!.copy(
            serverSyncState = com.uplift.app.domain.model.InstanceServerSyncState.PENDING_SYNC.name,
        )
        val confirmItem = h.outboxBuilder.confirmWakeup(userA, alarmId, deviceId, triggeredAtMs, triggeredAtMs + 60_000L, triggeredAtMs + 60_000L)
        h.outbox[confirmItem.id] = confirmItem
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 4L, "unconfirmed", assignedToThisDevice = true)),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.COMPLETED.name, h.alarms[alarmId]?.status)
        assertEquals(com.uplift.app.domain.model.InstanceServerSyncState.PENDING_SYNC.name, h.instances["inst-$alarmId"]?.serverSyncState)
        assertTrue(h.outbox.containsKey(confirmItem.id))
    }

    @Test
    fun offlineAlertDispatched_withExpiredUnconfirmed_preservesLocalUnconfirmed() = runTest {
        val pastScheduled = serverNow.minusSeconds(20 * 60)
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(
            h,
            serverStatus = "scheduled",
            version = 2,
            scheduledAt = pastScheduled,
            primaryTriggeredAt = pastScheduled.toEpochMilli(),
            evidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
            instanceState = AlarmInstanceState.UNCONFIRMED,
            resolutionReason = AlarmResolutionReason.USER_STOPPED,
            status = AlarmStatus.UNCONFIRMED,
        )
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true, emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "expired", expiryOutcome = "unconfirmed_past_scheduled_time", assignedToThisDevice = true)),
            ),
        )

        h.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.UNCONFIRMED.name, h.alarms[alarmId]?.status)
        assertTrue(h.outbox.values.none { it.actionType == RemoteOutboxActionType.REPORT_MISSED.name })
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })
    }

    @Test
    fun scheduledExactMissing_postsRevokedNotification() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, exactGranted = false)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = 2, requiresReconcile = true)
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, listOf(activeDto("scheduled", version = 2L)), emptyList()),
        )
        h.reconciler.reconcileForCurrentUser()
        verify(exactly = 1) { h.presenter.postExactPermissionRevokedNotification(1) }
    }

    @Test
    fun confirmationWindowMatrix_handlesExactDeadlineEarlySkewSupersededAndProtectedStates() = runTest {
        val triggeredAtMs = serverNow.minusSeconds(15 * 60).toEpochMilli()
        val deadlineMs = triggeredAtMs + 15 * 60_000L

        // 1. Exact deadline (now == deadline) enqueues REPORT_UNCONFIRMED.
        val hExact = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hExact, serverStatus = "triggered", version = 3, primaryTriggeredAt = triggeredAtMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = AlarmInstanceState.UNCONFIRMED, resolutionReason = AlarmResolutionReason.USER_STOPPED, status = AlarmStatus.UNCONFIRMED)
        coEvery { hExact.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
        )
        hExact.reconciler.reconcileForCurrentUser()
        assertTrue(hExact.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })

        // 2. SUPERSEDED past deadline enqueues REPORT_UNCONFIRMED.
        val hSup = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hSup, serverStatus = "triggered", version = 3, primaryTriggeredAt = triggeredAtMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = AlarmInstanceState.UNCONFIRMED, resolutionReason = AlarmResolutionReason.SUPERSEDED, status = AlarmStatus.UNCONFIRMED)
        coEvery { hSup.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
        )
        hSup.reconciler.reconcileForCurrentUser()
        assertTrue(hSup.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })

        // 3. Early firing (local & server before deadline) reschedules with positive delay.
        val earlyTriggeredMs = serverNow.minusSeconds(10 * 60).toEpochMilli()
        val earlyDeadlineMs = earlyTriggeredMs + 15 * 60_000L
        val hEarly = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hEarly, serverStatus = "triggered", version = 3, primaryTriggeredAt = earlyTriggeredMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = AlarmInstanceState.UNCONFIRMED, resolutionReason = AlarmResolutionReason.USER_STOPPED, status = AlarmStatus.UNCONFIRMED)
        coEvery { hEarly.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
        )
        hEarly.reconciler.reconcileForCurrentUser()
        assertTrue(hEarly.outbox.isEmpty())
        coVerify(exactly = 1) { hEarly.syncScheduler.enqueueConfirmationWindowCheckForUser(userA, alarmId, earlyDeadlineMs, serverNow.toEpochMilli()) }

        // 4. Server clock ahead of local clock past deadline -> uses max(local, server) and enqueues.
        val hSkew = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hSkew, serverStatus = "triggered", version = 3, primaryTriggeredAt = earlyTriggeredMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = AlarmInstanceState.UNCONFIRMED, resolutionReason = AlarmResolutionReason.USER_STOPPED, status = AlarmStatus.UNCONFIRMED)
        coEvery { hSkew.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.plusSeconds(6 * 60).toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
        )
        hSkew.reconciler.reconcileForCurrentUser()
        assertTrue(hSkew.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })

        // 5. RINGING, SNOOZED, CONFIRMED, and pending CONFIRM_WAKEUP never enqueue REPORT_UNCONFIRMED.
        for (state in listOf(AlarmInstanceState.RINGING, AlarmInstanceState.SNOOZED, AlarmInstanceState.CONFIRMED)) {
            val hProt = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
            seedRemoteAlarm(hProt, serverStatus = "triggered", version = 3, primaryTriggeredAt = triggeredAtMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = state, resolutionReason = null, status = AlarmStatus.UNCONFIRMED)
            coEvery { hProt.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
                ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
            )
            hProt.reconciler.reconcileForCurrentUser()
            assertTrue("Should not report unconfirmed for $state", hProt.outbox.isEmpty())
        }
        val hPending = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(hPending, serverStatus = "triggered", version = 3, primaryTriggeredAt = triggeredAtMs, evidence = AlarmTriggerEvidence.ALERT_DISPATCHED, instanceState = AlarmInstanceState.UNCONFIRMED, resolutionReason = AlarmResolutionReason.USER_STOPPED, status = AlarmStatus.UNCONFIRMED)
        val pendingConfirm = hPending.outboxBuilder.confirmWakeup(userA, alarmId, deviceId, triggeredAtMs, triggeredAtMs + 60_000L, triggeredAtMs + 60_000L)
        hPending.outbox[pendingConfirm.id] = pendingConfirm
        coEvery { hPending.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, true, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true))),
        )
        hPending.reconciler.reconcileForCurrentUser()
        assertTrue(hPending.outbox.values.none { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name })
        assertTrue(deadlineMs > triggeredAtMs)
    }

    @Test
    fun realAccountTransitionBarrier_blocksPrimaryStatusUpdateAndPruneDuringLogout() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson, isPrimary = true)
        seedRemoteAlarm(h, version = 2)
        val revokeEntered = CompletableDeferred<Unit>()
        val releaseRevoke = CompletableDeferred<Unit>()
        val testScope = this
        var logoutJob: kotlinx.coroutines.Job? = null
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } coAnswers {
            // Trigger real logout cleanup while HTTP is in flight.
            logoutJob = testScope.async {
                h.barrier.beginLogoutAndCleanup {
                    revokeEntered.complete(Unit)
                    releaseRevoke.await()
                }
            }
            revokeEntered.await()
            AppResult.Success(ReconcilePendingResponseDto(true, serverNow.toString(), deviceId, false, emptyList(), listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "cancelled", assignedToThisDevice = false))))
        }

        val outcome = h.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.SkippedUnauthenticated, outcome)
        assertTrue(h.identityStore.getForUser(userA)!!.isPrimaryAlarmDevice)
        coVerify(exactly = 0) { h.fcmDedupDao.pruneExpired(any()) }
        releaseRevoke.complete(Unit)
        logoutJob?.join()
    }

    @Test
    fun syncAndOutboxWorkers_orchestrateAtMostOneFollowUpReconcile_andRetryOnFailure() = runTest {
        val reconciler = mockk<RemoteAlarmReconciler>()
        val outboxProcessor = mockk<RemoteAlarmOutboxProcessor>()
        val syncScheduler = mockk<RemoteAlarmSyncScheduler>(relaxed = true)
        val identityStore = mockk<DeviceIdentityStore>(relaxed = true) {
            every { getRevokedStateForUser(any()) } returns null
        }
        val barrierStore = object : BarrierStateStore {
            override var isCleanupInProgress: Boolean = false
            override var lastActiveUserId: String? = userA
            override var failedStageName: String? = null
            override fun commitState(cleanupInProgress: Boolean, lastActiveUserId: String?, failedStageName: String?) = true
        }
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val auth = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userA }
        val ctx = mockk<android.content.Context>(relaxed = true)
        val ownerInput = androidx.work.workDataOf(WorkManagerRemoteAlarmSyncScheduler.INPUT_OWNER_USER_ID to userA)
        val params = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns ownerInput
        }

        coEvery { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns RemoteReconcileOutcome.Success(1, 1)
        coEvery { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) } returns OutboxFlushSummary(succeeded = 1, requiresFollowUpReconcile = true)
        val syncWorker = RemoteAlarmSyncWorker(ctx, params, reconciler, outboxProcessor, barrier, auth, identityStore)
        assertEquals(ListenableWorker.Result.success(), syncWorker.doWork())
        coVerify(exactly = 2) { reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA) }
        coVerify(exactly = 1) { outboxProcessor.flushDueItems(expectedOwnerUserId = userA) }

        // Retryable reconcile failure short-circuits before outbox flush.
        val reconciler2 = mockk<RemoteAlarmReconciler>()
        val outbox2 = mockk<RemoteAlarmOutboxProcessor>()
        coEvery { reconciler2.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns RemoteReconcileOutcome.RetryableFailure
        val syncRetry = RemoteAlarmSyncWorker(ctx, params, reconciler2, outbox2, barrier, auth, identityStore)
        assertEquals(ListenableWorker.Result.retry(), syncRetry.doWork())
        coVerify(exactly = 0) { outbox2.flushDueItems(any()) }

        // Retryable failure at MAX_RETRY_ATTEMPTS returns failure() instead of looping forever.
        val exhaustedParams = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns ownerInput
            every { runAttemptCount } returns RemoteAlarmSyncWorker.MAX_RETRY_ATTEMPTS - 1
        }
        val syncExhausted = RemoteAlarmSyncWorker(ctx, exhaustedParams, reconciler2, outbox2, barrier, auth, identityStore)
        assertEquals(ListenableWorker.Result.failure(), syncExhausted.doWork())

        // SessionBindingBlocked and DeviceRevoked stop immediately with Result.success() (no retry storm, no outbox flush).
        for (blocked in listOf(
            RemoteReconcileOutcome.SessionBindingBlocked,
            RemoteReconcileOutcome.DeviceRevoked,
            RemoteReconcileOutcome.SkippedUnauthenticated,
        )) {
            val rBlocked = mockk<RemoteAlarmReconciler>()
            val oBlocked = mockk<RemoteAlarmOutboxProcessor>()
            coEvery { rBlocked.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns blocked
            val wBlocked = RemoteAlarmSyncWorker(ctx, params, rBlocked, oBlocked, barrier, auth, identityStore)
            assertEquals(ListenableWorker.Result.success(), wBlocked.doWork())
            coVerify(exactly = 0) { oBlocked.flushDueItems(any()) }
        }

        // Outbox worker runs flush + 1 follow-up reconcile.
        val reconciler3 = mockk<RemoteAlarmReconciler>()
        val outbox3 = mockk<RemoteAlarmOutboxProcessor>()
        coEvery { outbox3.flushDueItems(expectedOwnerUserId = userA) } returns OutboxFlushSummary(succeeded = 1, requiresFollowUpReconcile = true)
        coEvery { reconciler3.reconcileForCurrentUser(expectedOwnerUserId = userA) } returns RemoteReconcileOutcome.Success(1, 0)
        val outboxWorker = RemoteAlarmOutboxWorker(ctx, params, outbox3, reconciler3, syncScheduler, barrier, auth, identityStore)
        assertEquals(ListenableWorker.Result.success(), outboxWorker.doWork())
        coVerify(exactly = 1) { reconciler3.reconcileForCurrentUser(expectedOwnerUserId = userA) }

        // Cleanup pending skips cleanly.
        barrierStore.isCleanupInProgress = true
        assertEquals(ListenableWorker.Result.success(), outboxWorker.doWork())
    }

    @Test
    fun reconcile_rejectsExpectedOwnerMismatch_andSchedulesConfirmationWindowOutsideAlarmLock() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        val otherUser = "22222222-2222-4222-8222-222222222222"
        assertEquals(
            RemoteReconcileOutcome.SkippedUnauthenticated,
            h.reconciler.reconcileForCurrentUser(expectedOwnerUserId = otherUser),
        )
        coVerify(exactly = 0) { h.api.reconcilePending(any(), any()) }

        // Confirmation window scheduling runs strictly AFTER releasing alarm lock.
        val earlyTriggeredMs = serverNow.minusSeconds(10 * 60).toEpochMilli()
        val earlyDeadlineMs = earlyTriggeredMs + 15 * 60_000L
        seedRemoteAlarm(
            h,
            serverStatus = "triggered",
            version = 3,
            primaryTriggeredAt = earlyTriggeredMs,
            evidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
            instanceState = AlarmInstanceState.UNCONFIRMED,
            resolutionReason = AlarmResolutionReason.USER_STOPPED,
            status = AlarmStatus.UNCONFIRMED,
        )
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true,
                serverNow.toString(),
                deviceId,
                true,
                emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", 3L, "triggered", assignedToThisDevice = true)),
            ),
        )
        var acquiredExclusiveDuringConfirmSchedule = false
        coEvery {
            h.syncScheduler.enqueueConfirmationWindowCheckForUser(userA, alarmId, earlyDeadlineMs, serverNow.toEpochMilli())
        } coAnswers {
            h.lockManager.withExclusiveCleanupLock {
                acquiredExclusiveDuringConfirmSchedule = true
            }
        }
        val outcome = h.reconciler.reconcileForCurrentUser(expectedOwnerUserId = userA.uppercase())
        assertTrue(outcome is RemoteReconcileOutcome.Success)
        assertTrue(acquiredExclusiveDuringConfirmSchedule)
    }

    @Test
    fun reconcile_cancelRequested_replacesTerminalFailedConfirmCancelledRowWithFreshPending() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = 2)
        val staleFailed = h.outboxBuilder.confirmCancelled(
            ownerUserId = userA,
            alarmId = alarmId,
            deviceId = deviceId,
            stateVersion = 3L,
            nowEpochMs = serverNow.minusSeconds(60).toEpochMilli(),
        ).copy(
            id = "ob-failed-v3",
            status = RemoteOutboxStatus.TERMINAL_FAILED.name,
            lastErrorCode = "TRANSIENT_EXHAUSTED",
        )
        h.outbox[staleFailed.id] = staleFailed

        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                complete = true,
                serverNow = serverNow.toString(),
                deviceId = deviceId,
                isPrimaryAlarmDevice = true,
                activeAlarms = listOf(activeDto("cancel_requested", version = 3L)),
                knownAlarmResolutions = emptyList(),
            ),
        )

        val outcome = h.reconciler.reconcileForCurrentUser()
        assertEquals(RemoteReconcileOutcome.Success(processedCount = 1, enqueuedOutboxCount = 1), outcome)
        assertNull(h.outbox["ob-failed-v3"])
        val retried = h.outbox.values.single()
        assertEquals(RemoteOutboxActionType.CONFIRM_CANCELLED.name, retried.actionType)
        assertEquals(RemoteOutboxStatus.PENDING.name, retried.status)
        assertEquals(staleFailed.dedupKey, retried.dedupKey)
        assertTrue(retried.id != staleFailed.id)
    }

    @Test
    fun reconcile_pruneExpired_waitsOnCleanupGateWhileExclusiveCleanupLockIsHeld() = runTest {
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        coEvery { h.api.reconcilePending(deviceId, emptyList()) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                complete = true,
                serverNow = serverNow.toString(),
                deviceId = deviceId,
                isPrimaryAlarmDevice = true,
                activeAlarms = emptyList(),
                knownAlarmResolutions = emptyList(),
            ),
        )

        val gateAcquired = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val exclusiveJob = launch {
            h.lockManager.withExclusiveCleanupLock {
                gateAcquired.complete(Unit)
                releaseGate.await()
            }
        }
        gateAcquired.await()

        // Keep isCleanupInProgress = false so reconcile passes isFenceIntact() and actually blocks on cleanupGate.
        val reconcileJob = async { h.reconciler.reconcileForCurrentUser() }
        testScheduler.runCurrent()

        coVerify(exactly = 0) { h.fcmDedupDao.pruneExpired(any()) }

        releaseGate.complete(Unit)
        exclusiveJob.join()
        val outcome = reconcileJob.await()
        assertEquals(RemoteReconcileOutcome.Success(processedCount = 0, enqueuedOutboxCount = 0), outcome)
        coVerify(exactly = 1) { h.fcmDedupDao.pruneExpired(serverNow.toEpochMilli()) }
    }

    @Test
    fun reconcile_preservesMonotonicOrderingAboveIntMaxValueWithoutClamping() = runTest {
        val v1 = 2_147_483_648L // Int.MAX_VALUE + 1
        val v2 = 2_147_483_649L
        val vMax = RemoteApiValidators.MAX_SAFE_STATE_VERSION
        val h = FakeHarness(userA, deviceId, serverNow, clock, config, edgeJson)
        seedRemoteAlarm(h, serverStatus = "scheduled", version = v1)

        // Newer version v2 (> v1, both > Int.MAX_VALUE) MUST apply (not collapse to Int.MAX_VALUE).
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true,
                listOf(activeDto("cancel_requested", version = v2)),
                emptyList(),
            ),
        )
        h.reconciler.reconcileForCurrentUser()
        assertEquals("cancel_requested", h.alarms[alarmId]?.serverStatus)
        assertEquals(v2, h.alarms[alarmId]?.remoteStateVersion)

        // Stale version v1 (< v2, both > Int.MAX_VALUE) MUST be ignored as stale.
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true,
                emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", v1, "cancelled", assignedToThisDevice = false)),
            ),
        )
        h.reconciler.reconcileForCurrentUser()
        assertEquals("cancel_requested", h.alarms[alarmId]?.serverStatus)
        assertEquals(v2, h.alarms[alarmId]?.remoteStateVersion)

        // Maximum backend-safe integer (2^53 - 1) MUST apply losslessly.
        coEvery { h.api.reconcilePending(deviceId, listOf(alarmId)) } returns AppResult.Success(
            ReconcilePendingResponseDto(
                true, serverNow.toString(), deviceId, true,
                emptyList(),
                listOf(KnownAlarmResolutionDto(alarmId, "terminal", vMax, "cancelled", assignedToThisDevice = false)),
            ),
        )
        h.reconciler.reconcileForCurrentUser()
        assertEquals(AlarmStatus.CANCELLED.name, h.alarms[alarmId]?.status)
        assertEquals(vMax, h.alarms[alarmId]?.remoteStateVersion)
    }
}

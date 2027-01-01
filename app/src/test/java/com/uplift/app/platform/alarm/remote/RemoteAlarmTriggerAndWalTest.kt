package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.domain.model.AlarmDeliveryMode
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmRingingPresenter
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AlarmTriggerCoordinator
import com.uplift.app.platform.alarm.AlertStartOutcome
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
class RemoteAlarmTriggerAndWalTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val deviceId = "44444444-4444-4444-8444-444444444444"
    private val alarm1 = "55555555-5555-4555-8555-555555555555"
    private val alarm2 = "66666666-6666-4666-8666-666666666666"
    private val baseNow = Instant.parse("2026-12-26T07:00:00Z")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    private val config = AppConfig()

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = current
    }

    private inner class Harness(
        var exactGranted: Boolean = true,
        var fallbackAllowed: Boolean = true,
        var fgsStarts: Boolean = true,
        var fallbackPosts: Boolean = true,
    ) {
        val clock = MutableClock(baseNow)
        val alarms = linkedMapOf<String, LocalAlarmEntity>()
        val instances = linkedMapOf<String, AlarmInstanceEntity>()
        val outbox = linkedMapOf<String, RemoteAlarmOutboxEntity>()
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
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val identityStore = object : DeviceIdentityStore {
            var id: StoredDeviceIdentity? = StoredDeviceIdentity(
                deviceId = deviceId,
                ownerUserId = userA,
                isPrimaryAlarmDevice = true,
                lastSyncedNotificationsEnabled = true,
                lastSyncedExactAlarmAvailable = exactGranted,
                lastSyncedAppVersion = "0.1.0",
                lastSyncedOsVersion = "16",
                lastRegisteredAtEpochMs = baseNow.toEpochMilli(),
            )
            var revoked: com.uplift.app.core.security.StoredRevokedDeviceState? = null
            override fun getIdentity() = id
            override fun getForUser(ownerUserId: String) =
                id?.takeIf { it.ownerUserId.equals(ownerUserId, ignoreCase = true) }
            override fun saveIdentity(identity: StoredDeviceIdentity): Boolean {
                id = identity
                revoked = null
                return true
            }
            override fun updatePrimaryStatus(ownerUserId: String, deviceId: String, isPrimary: Boolean) = true
            override fun clear(): Boolean {
                id = null
                revoked = null
                return true
            }
            override fun getRevokedStateForUser(ownerUserId: String) =
                revoked?.takeIf { it.ownerUserId.equals(ownerUserId, ignoreCase = true) }
            override fun markRevoked(ownerUserId: String, revokedDeviceId: String, revokedAtEpochMs: Long): Boolean {
                id = null
                revoked = com.uplift.app.core.security.StoredRevokedDeviceState(ownerUserId, revokedDeviceId, revokedAtEpochMs)
                return true
            }
        }
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        }
        val dao = mockk<LocalAlarmDao>(relaxed = true) {
            coEvery { getAlarm(any()) } answers { alarms[firstArg()] }
            coEvery { getInstance(any()) } answers { instances[firstArg()] }
            coEvery { getAllRingingInstances() } answers {
                instances.values.filter { it.state == AlarmInstanceState.RINGING.name }
            }
            coEvery { getEnabledAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.enabled }
            }
            coEvery { getRemoteAlarmsForUser(any()) } answers {
                val uid = firstArg<String>()
                alarms.values.filter { it.ownerUserId == uid && it.alarmType == AlarmType.REMOTE.name }
            }
            coEvery { getInstancesForAlarm(any()) } answers {
                val aid = firstArg<String>()
                instances.values.filter { it.alarmId == aid }.sortedByDescending { it.createdAtEpochMs }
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
            coEvery { insertIgnore(any()) } answers {
                val e = firstArg<RemoteAlarmOutboxEntity>()
                if (outbox.values.any { it.ownerUserId == e.ownerUserId && it.dedupKey == e.dedupKey }) -1L
                else { outbox[e.id] = e; 1L }
            }
            coEvery { deleteByAlarmIdAndActions(any(), any()) } answers {
                val aid = firstArg<String>()
                val actions = secondArg<List<String>>().toSet()
                val ids = outbox.values.filter { it.alarmId == aid && it.actionType in actions }.map { it.id }
                ids.forEach { outbox.remove(it) }
                ids.size
            }
        }
        val scheduler = mockk<AlarmScheduler>(relaxed = true) {
            every { scheduleAlarmTrigger(any(), any(), any(), any(), any(), any()) } answers {
                val allowFallback = arg<Boolean>(4)
                when {
                    exactGranted -> SchedulingPrecision.EXACT
                    allowFallback -> SchedulingPrecision.INEXACT_FALLBACK
                    else -> SchedulingPrecision.UNSCHEDULED
                }
            }
        }
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true) {
            every { canScheduleExactAlarms() } answers { exactGranted }
            every { canPostAudibleFallbackNotification() } answers { fallbackAllowed }
        }
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true) {
            every { tryStartRemoteForegroundService(any()) } answers { fgsStarts }
            every { tryStartForegroundService(any()) } answers { fgsStarts }
            every { postAudibleFallbackNotification(any()) } answers { fallbackPosts }
        }
        val gate = RemoteAlarmSchedulerGate(lockManager, scheduler, permissions)
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val syncScheduler = mockk<RemoteAlarmSyncScheduler>(relaxed = true)
        val outboxBuilder = RemoteAlarmOutboxBuilder(json)
        val delegate = RemoteAlarmLifecycleDelegate(
            localAlarmDao = dao,
            outboxDao = outboxDao,
            transactionRunner = txRunner,
            lockManager = lockManager,
            schedulerGate = gate,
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
        val coordinator = AlarmTriggerCoordinator(
            dao = dao,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = barrier,
            clock = clock,
            appConfig = config,
            remoteLifecycleDelegate = delegate,
        )

        fun seedRemote(
            id: String = alarm1,
            reqCode: Int = 5,
            syncStatus: AlarmSyncStatus = AlarmSyncStatus.SYNCED,
            serverStatus: String = "scheduled",
            requiresReconcile: Boolean = false,
            followUpEnabled: Boolean = true,
            primaryTriggeredAt: Long? = null,
        ) {
            alarms[id] = LocalAlarmEntity.fromDomain(
                LocalAlarm(
                    id = id,
                    ownerUserId = userA,
                    alarmRequestCode = reqCode,
                    alarmType = AlarmType.REMOTE,
                    hour = 7,
                    minute = 0,
                    scheduledDateIso = "2026-12-26",
                    timezoneId = "UTC",
                    nextTriggerAtEpochMs = baseNow.toEpochMilli(),
                    enabled = true,
                    followUpEnabled = followUpEnabled,
                    followUpDelayMinutes = 10,
                    schedulingPrecision = SchedulingPrecision.EXACT,
                    status = AlarmStatus.SCHEDULED,
                    syncStatus = syncStatus,
                    createdAtEpochMs = baseNow.toEpochMilli() - 60_000L,
                    updatedAtEpochMs = baseNow.toEpochMilli() - 60_000L,
                    remoteStateVersion = 2L,
                    serverStatus = serverStatus,
                    scheduledDeviceId = deviceId,
                    serverScheduledAtEpochMs = baseNow.toEpochMilli(),
                    primaryTriggeredAtEpochMs = primaryTriggeredAt,
                    requiresReconcileBeforeRing = requiresReconcile,
                ),
            )
        }
    }

    @Test
    fun pendingSyncRemoteAlarm_failsClosedAndNeverRings() = runTest {
        val h = Harness()
        h.seedRemote(syncStatus = AlarmSyncStatus.PENDING_SYNC, requiresReconcile = true)

        val mode = h.coordinator.handleAlarmTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        assertNull(mode)
        assertTrue(h.instances.isEmpty())
        assertTrue(h.outbox.isEmpty())
        verify(exactly = 1) { h.scheduler.cancelAllForAlarm(5) }
        coVerify(exactly = 1) { h.syncScheduler.enqueueReconcileAndFlushForUser(userA, "remote_trigger_denied") }
        verify(exactly = 0) { h.presenter.tryStartRemoteForegroundService(any()) }
    }

    @Test
    fun phase1AndPhase2Wal_audioSuccessPromotesAlertDispatchedAndEnqueuesFrozenReportTriggered() = runTest {
        val h = Harness()
        h.seedRemote()

        val mode = h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        assertEquals(AlarmDeliveryMode.FOREGROUND_SERVICE, mode)
        val inst = h.instances.values.single()
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, inst.triggerEvidence)
        assertTrue(h.outbox.isEmpty())

        var sawAlertStartingBeforeAudio = false
        val activation = h.delegate.activateRemoteRingingInService(alarm1, inst.id) {
            sawAlertStartingBeforeAudio = h.instances[inst.id]?.triggerEvidence == AlarmTriggerEvidence.ALERT_STARTING.name
            AlertStartOutcome(audioStarted = true, vibrationStarted = false)
        }
        assertTrue(activation is RemoteServiceActivationResult.ContinueRinging)
        assertTrue(sawAlertStartingBeforeAudio)
        assertEquals(AlarmTriggerEvidence.ALERT_DISPATCHED.name, h.instances[inst.id]?.triggerEvidence)
        assertEquals(baseNow.toEpochMilli(), h.alarms[alarm1]?.primaryTriggeredAtEpochMs)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_TRIGGERED.name })
    }

    @Test
    fun vibrationOnlySuccess_promotesAlertDispatched() = runTest {
        val h = Harness()
        h.seedRemote()
        h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val inst = h.instances.values.single()

        val activation = h.delegate.activateRemoteRingingInService(alarm1, inst.id) {
            AlertStartOutcome(audioStarted = false, vibrationStarted = true)
        }
        assertTrue(activation is RemoteServiceActivationResult.ContinueRinging)
        assertEquals(AlarmTriggerEvidence.ALERT_DISPATCHED.name, h.instances[inst.id]?.triggerEvidence)
    }

    @Test
    fun audioAndVibrationBothFail_triesAudibleFallback_andPreservesAlertStartingOnFailure() = runTest {
        // Fallback succeeds -> SwitchToFallbackNotification + ALERT_DISPATCHED
        val hOk = Harness(fallbackAllowed = true, fallbackPosts = true)
        hOk.seedRemote()
        hOk.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val instOk = hOk.instances.values.single()
        val resOk = hOk.delegate.activateRemoteRingingInService(alarm1, instOk.id) {
            AlertStartOutcome(audioStarted = false, vibrationStarted = false)
        }
        assertEquals(RemoteServiceActivationResult.SwitchToFallbackNotification, resOk)
        assertEquals(AlarmTriggerEvidence.ALERT_DISPATCHED.name, hOk.instances[instOk.id]?.triggerEvidence)

        // Fallback fails -> keep ALERT_STARTING, NO REPORT_TRIGGERED
        val hFail = Harness(fallbackAllowed = true, fallbackPosts = false)
        hFail.seedRemote()
        hFail.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val instFail = hFail.instances.values.single()
        val resFail = hFail.delegate.activateRemoteRingingInService(alarm1, instFail.id) {
            AlertStartOutcome(audioStarted = false, vibrationStarted = false)
        }
        assertEquals(RemoteServiceActivationResult.AbortSilence, resFail)
        assertEquals(AlarmTriggerEvidence.ALERT_STARTING.name, hFail.instances[instFail.id]?.triggerEvidence)
        assertTrue(hFail.outbox.isEmpty())
    }

    @Test
    fun fgsBlockedAndFallbackPrecheckFails_keepsTriggerAcceptedAndSetsBlockedNoPermission() = runTest {
        val h = Harness(fgsStarts = false, fallbackAllowed = false)
        h.seedRemote()

        val mode = h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        assertEquals(AlarmDeliveryMode.BLOCKED_NO_PERMISSION, mode)
        val inst = h.instances.values.single()
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, inst.triggerEvidence)
        assertTrue(h.outbox.isEmpty())
    }

    @Test
    fun cancelArrivingBeforePhase2_preventsAudioPlayback() = runTest {
        val h = Harness()
        h.seedRemote()
        h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val inst = h.instances.values.single()
        h.alarms[alarm1] = h.alarms[alarm1]!!.copy(serverStatus = "cancel_requested")

        var audioInvoked = false
        val res = h.delegate.activateRemoteRingingInService(alarm1, inst.id) {
            audioInvoked = true
            AlertStartOutcome(true, true)
        }
        assertEquals(RemoteServiceActivationResult.AbortSilence, res)
        assertFalse(audioInvoked)
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, h.instances[inst.id]?.triggerEvidence)
    }

    @Test
    fun remoteStopAndSupersede_anchorDeadlineToPrimaryTriggeredAt_andUseExactOnlyFollowUp() = runTest {
        val h = Harness(exactGranted = false)
        h.seedRemote(id = alarm1, reqCode = 5, followUpEnabled = true, primaryTriggeredAt = baseNow.toEpochMilli())
        h.seedRemote(id = alarm2, reqCode = 6, followUpEnabled = false)
        h.instances["inst-1"] = AlarmInstanceEntity(
            id = "inst-1", alarmId = alarm1, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(),
            autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(),
            triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )

        // Stop 5 minutes after primary trigger -> deadline MUST be primaryTriggeredAt + 15m (NOT stopTime + 15m).
        h.clock.current = baseNow.plusSeconds(5 * 60)
        val stopped = h.delegate.handleRemoteUserStop(alarm1, "inst-1")
        assertEquals(baseNow.plusSeconds(15 * 60).toEpochMilli(), stopped?.confirmationDeadlineEpochMs)
        // Exact permission denied -> follow-up MUST NOT fall back to approximate!
        verify(exactly = 0) { h.scheduler.scheduleAlarmTrigger(any(), any(), AlarmInstanceKind.FOLLOW_UP, any(), true, any()) }
        coVerify(exactly = 1) { h.syncScheduler.enqueueConfirmationWindowCheckForUser(userA, alarm1, baseNow.plusSeconds(15 * 60).toEpochMilli(), h.clock.instant().toEpochMilli()) }

        // Cross-alarm superseding runs cleanly without nested locks.
        h.instances["inst-1"] = h.instances["inst-1"]!!.copy(state = AlarmInstanceState.RINGING.name, confirmationDeadlineEpochMs = null)
        h.exactGranted = true
        h.coordinator.handleAlarmTriggered(alarm2, AlarmInstanceKind.PRIMARY)
        assertEquals(AlarmResolutionReason.SUPERSEDED.name, h.instances["inst-1"]?.resolutionReason)
        assertEquals(baseNow.plusSeconds(15 * 60).toEpochMilli(), h.instances["inst-1"]?.confirmationDeadlineEpochMs)
        verify(exactly = 1) { h.scheduler.scheduleAlarmTrigger(alarm1, 5, AlarmInstanceKind.FOLLOW_UP, any(), false, 0) }
    }

    @Test
    fun rebootAndExactPermissionRevocation_deferRemoteWithoutCallingReportSchedulingFailedForScheduled() = runTest {
        val h = Harness(exactGranted = false)
        h.seedRemote(id = alarm1, reqCode = 5, serverStatus = "scheduled", syncStatus = AlarmSyncStatus.SYNCED)
        // Personal alarm must keep Stage 5 offline rescheduling untouched (use system default zone).
        val personalTrigger = baseNow.plusSeconds(3600).atZone(java.time.ZoneId.systemDefault())
        h.alarms["personal-1"] = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = "personal-1", ownerUserId = userA, alarmRequestCode = 9, alarmType = AlarmType.PERSONAL,
                hour = personalTrigger.hour, minute = personalTrigger.minute,
                scheduledDateIso = personalTrigger.toLocalDate().toString(), timezoneId = personalTrigger.zone.id,
                nextTriggerAtEpochMs = personalTrigger.toInstant().toEpochMilli(), enabled = true,
                schedulingPrecision = SchedulingPrecision.INEXACT_FALLBACK, status = AlarmStatus.SCHEDULED,
                createdAtEpochMs = baseNow.toEpochMilli(), updatedAtEpochMs = baseNow.toEpochMilli(),
            ),
        )

        h.coordinator.reconcileAllEnabledAlarms(RemoteAlarmLifecycleDelegate.ACTION_EXACT_ALARM_STATE_CHANGED)
        assertTrue(h.alarms[alarm1]!!.requiresReconcileBeforeRing)
        assertEquals("scheduled", h.alarms[alarm1]?.serverStatus)
        assertTrue(h.outbox.values.none { it.actionType == RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name })
        verify(atLeast = 1) { h.scheduler.cancelAllForAlarm(5) }
        coVerify(exactly = 1) { h.deviceRepo.ensureDeviceRegistered(DeviceRegistrationReason.CAPABILITY_CHANGED) }
        verify(exactly = 1) { h.scheduler.scheduleAlarmTrigger("personal-1", 9, AlarmInstanceKind.PRIMARY, any(), true, 0) }

        // Reboot disarms all remote alarms and requires online reconcile.
        h.alarms[alarm1] = h.alarms[alarm1]!!.copy(requiresReconcileBeforeRing = false)
        h.coordinator.reconcileAllEnabledAlarms("android.intent.action.BOOT_COMPLETED")
        assertTrue(h.alarms[alarm1]!!.requiresReconcileBeforeRing)
        coVerify(atLeast = 1) { h.syncScheduler.enqueueReconcileAndFlushForUser(userA, "android.intent.action.BOOT_COMPLETED") }
    }

    @Test
    fun remoteConfirmWakeup_andAutoSilence_enqueueFrozenOutboxAtomically() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, primaryTriggeredAt = baseNow.toEpochMilli())
        h.instances["inst-1"] = AlarmInstanceEntity(
            id = "inst-1", alarmId = alarm1, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(),
            autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(),
            triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )

        val confirmRes = h.delegate.handleRemoteConfirmWakeUp(alarm1, "inst-1")
        assertTrue(confirmRes is com.uplift.app.domain.alarm.AlarmStateMachine.TransitionResult.Updated)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.CONFIRM_WAKEUP.name })

        // Auto-silence on separate alarm closes window & enqueues REPORT_UNCONFIRMED(auto_silenced).
        h.seedRemote(id = alarm2, reqCode = 6, primaryTriggeredAt = baseNow.toEpochMilli())
        h.instances["inst-2"] = AlarmInstanceEntity(
            id = "inst-2", alarmId = alarm2, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(),
            autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(),
            triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )
        h.clock.current = baseNow.plusSeconds(900)
        val silenced = h.delegate.handleRemoteRingTimeout(alarm2, "inst-2")
        assertNull(silenced?.confirmationDeadlineEpochMs)
        assertTrue(h.outbox.values.any { it.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name && it.payloadJson.contains("auto_silenced") })
    }

    @Test
    fun phase1CancelledThenTimeout_cannotResurrectAlarmOrScheduleFollowUp() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, followUpEnabled = true)
        h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val inst = h.instances.values.single()
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, inst.triggerEvidence)

        // Simulate cancellation sealed by server while instance was still RINGING/TRIGGER_ACCEPTED.
        h.alarms[alarm1] = h.alarms[alarm1]!!.copy(
            status = AlarmStatus.CANCELLED.name,
            serverStatus = "cancelled",
            enabled = false,
        )
        h.clock.current = baseNow.plusSeconds(16 * 60)
        val result = h.delegate.handleRemoteRingTimeout(alarm1, inst.id)

        assertEquals(AlarmInstanceState.CANCELLED, result?.state)
        assertEquals(AlarmResolutionReason.CANCELLED, result?.resolutionReason)
        assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, h.instances[inst.id]?.triggerEvidence)
        assertNull(h.instances[inst.id]?.confirmationDeadlineEpochMs)
        assertNull(h.instances[inst.id]?.autoSilenceAtEpochMs)
        assertEquals(AlarmStatus.CANCELLED.name, h.alarms[alarm1]?.status)
        assertTrue(h.outbox.isEmpty())
        verify(exactly = 0) { h.presenter.postAutoSilencedNotification(any()) }
        verify(exactly = 0) { h.scheduler.scheduleAlarmTrigger(alarm1, 5, AlarmInstanceKind.FOLLOW_UP, any(), any(), any()) }
    }

    @Test
    fun phase2Activation_rejectsAllTerminalServerAndLocalStatuses_preservingEvidence() = runTest {
        val serverStatuses = listOf("cancel_requested", "cancelled", "expired", "completed", "rejected", "scheduling_failed")
        for (ss in serverStatuses) {
            val h = Harness()
            h.seedRemote(id = alarm1, reqCode = 5)
            h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
            val inst = h.instances.values.single()
            h.alarms[alarm1] = h.alarms[alarm1]!!.copy(serverStatus = ss)
            var audioCalled = false
            val res = h.delegate.activateRemoteRingingInService(alarm1, inst.id) {
                audioCalled = true
                AlertStartOutcome(true, true)
            }
            assertEquals("Expected AbortSilence for serverStatus=$ss", RemoteServiceActivationResult.AbortSilence, res)
            assertFalse("Audio must not start for serverStatus=$ss", audioCalled)
            assertEquals(AlarmInstanceState.CANCELLED.name, h.instances[inst.id]?.state)
            assertEquals(AlarmResolutionReason.CANCELLED.name, h.instances[inst.id]?.resolutionReason)
            assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, h.instances[inst.id]?.triggerEvidence)
        }

        val localStatuses = listOf(AlarmStatus.CANCELLED, AlarmStatus.MISSED, AlarmStatus.COMPLETED, AlarmStatus.SCHEDULING_FAILED)
        for (ls in localStatuses) {
            val h = Harness()
            h.seedRemote(id = alarm1, reqCode = 5)
            h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
            val inst = h.instances.values.single()
            h.alarms[alarm1] = h.alarms[alarm1]!!.copy(status = ls.name)
            var audioCalled = false
            val res = h.delegate.activateRemoteRingingInService(alarm1, inst.id) {
                audioCalled = true
                AlertStartOutcome(true, true)
            }
            assertEquals("Expected AbortSilence for localStatus=$ls", RemoteServiceActivationResult.AbortSilence, res)
            assertFalse("Audio must not start for localStatus=$ls", audioCalled)
            assertEquals(AlarmInstanceState.CANCELLED.name, h.instances[inst.id]?.state)
            assertEquals(AlarmTriggerEvidence.TRIGGER_ACCEPTED.name, h.instances[inst.id]?.triggerEvidence)
        }
    }

    @Test
    fun ineligiblePendingSyncIncomingAlarm_cannotSupersedeActiveRingingRemoteAlarm() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, primaryTriggeredAt = baseNow.toEpochMilli())
        h.seedRemote(id = alarm2, reqCode = 6, syncStatus = AlarmSyncStatus.PENDING_SYNC, requiresReconcile = true)
        h.instances["inst-active"] = AlarmInstanceEntity(
            id = "inst-active", alarmId = alarm1, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name, scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name, deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(), autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(), triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )

        val mode = h.coordinator.handleAlarmTriggered(alarm2, AlarmInstanceKind.PRIMARY)
        assertNull(mode)
        assertEquals(AlarmInstanceState.RINGING.name, h.instances["inst-active"]?.state)
        assertNull(h.instances["inst-active"]?.resolutionReason)
        verify(exactly = 1) { h.scheduler.cancelAllForAlarm(6) }
        verify(exactly = 0) { h.scheduler.cancelRingTimeout(5) }
    }

    @Test
    fun promoteRemoteFallback_respectsLockAndCleanupFence_andPreservesPersonalPath() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, primaryTriggeredAt = baseNow.toEpochMilli())
        h.instances["inst-fb"] = AlarmInstanceEntity(
            id = "inst-fb", alarmId = alarm1, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name, scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name, deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(), autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(), triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )

        // Cleanup pending blocks remote promotion.
        h.barrierStore.isCleanupInProgress = true
        assertFalse(h.coordinator.promoteFallbackToForegroundAudio("inst-fb"))
        assertEquals(AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name, h.instances["inst-fb"]?.deliveryMode)

        // Allowed when clean.
        h.barrierStore.isCleanupInProgress = false
        assertTrue(h.coordinator.promoteFallbackToForegroundAudio("inst-fb"))
        assertEquals(AlarmDeliveryMode.FOREGROUND_SERVICE.name, h.instances["inst-fb"]?.deliveryMode)

        // Personal fallback promotion still works untouched.
        h.alarms["personal-1"] = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = "personal-1", ownerUserId = userA, alarmRequestCode = 9, alarmType = AlarmType.PERSONAL,
                hour = 7, minute = 0, scheduledDateIso = "2026-12-26", timezoneId = "UTC",
                nextTriggerAtEpochMs = baseNow.toEpochMilli(), enabled = true,
                schedulingPrecision = SchedulingPrecision.EXACT, status = AlarmStatus.SCHEDULED,
                createdAtEpochMs = baseNow.toEpochMilli(), updatedAtEpochMs = baseNow.toEpochMilli(),
            ),
        )
        h.instances["inst-p"] = h.instances["inst-fb"]!!.copy(
            id = "inst-p", alarmId = "personal-1", deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name,
        )
        assertTrue(h.coordinator.promoteFallbackToForegroundAudio("inst-p"))
        assertEquals(AlarmDeliveryMode.FOREGROUND_SERVICE.name, h.instances["inst-p"]?.deliveryMode)
    }

    @Test
    fun realAccountTransitionBarrierCleanup_rejectsStopSnoozeTimeoutAndConfirmWithoutMutatingData() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, primaryTriggeredAt = baseNow.toEpochMilli())
        h.instances["inst-1"] = AlarmInstanceEntity(
            id = "inst-1", alarmId = alarm1, ownerUserId = userA,
            instanceKind = AlarmInstanceKind.PRIMARY.name, scheduledForEpochMs = baseNow.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name, deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null, snoozeCount = 0, snoozeUntilEpochMs = null, followUpAtEpochMs = null,
            triggeredAtEpochMs = baseNow.toEpochMilli(), autoSilenceAtEpochMs = baseNow.plusSeconds(900).toEpochMilli(),
            stoppedAtEpochMs = null, confirmedAtEpochMs = null, confirmationDeadlineEpochMs = null,
            createdAtEpochMs = baseNow.toEpochMilli(), triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED.name,
        )

        val revokeEntered = CompletableDeferred<Unit>()
        val releaseRevoke = CompletableDeferred<Unit>()
        val logoutJob = async {
            h.barrier.beginLogoutAndCleanup {
                revokeEntered.complete(Unit)
                releaseRevoke.await()
            }
        }
        revokeEntered.await()

        assertNull(h.delegate.handleRemoteUserStop(alarm1, "inst-1"))
        assertNull(h.delegate.handleRemoteSnooze(alarm1, "inst-1"))
        assertNull(h.delegate.handleRemoteRingTimeout(alarm1, "inst-1"))
        val confirm = h.delegate.handleRemoteConfirmWakeUp(alarm1, "inst-1")
        assertTrue(confirm is com.uplift.app.domain.alarm.AlarmStateMachine.TransitionResult.Rejected)

        // Zero mutations or scheduled follow-ups/snoozes/outbox rows during cleanup.
        assertEquals(AlarmInstanceState.RINGING.name, h.instances["inst-1"]?.state)
        assertTrue(h.outbox.isEmpty())
        verify(exactly = 0) { h.scheduler.scheduleAlarmTrigger(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { h.syncScheduler.enqueueOutboxFlushForUser(any(), any()) }

        releaseRevoke.complete(Unit)
        logoutJob.await()
    }

    @Test
    fun ringTimeout_afterDispatchedAndServerExpiredUnconfirmed_completesAutoSilenceWithoutFollowUpOrCancel() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, followUpEnabled = true)

        // Phase 1 + Phase 2: alarm physically rings and commits ALERT_DISPATCHED (RINGING).
        h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val acceptedInst = h.instances.values.single()
        val activation = h.delegate.activateRemoteRingingInService(alarm1, acceptedInst.id) {
            AlertStartOutcome(audioStarted = true, vibrationStarted = true)
        }
        assertTrue(activation is RemoteServiceActivationResult.ContinueRinging)
        val dispatchedInst = h.instances[acceptedInst.id]!!
        assertEquals(AlarmTriggerEvidence.ALERT_DISPATCHED.name, dispatchedInst.triggerEvidence)
        assertEquals(AlarmInstanceState.RINGING.name, dispatchedInst.state)
        h.outbox.clear()

        // Reconciliation transitions alarm to server "expired" / local UNCONFIRMED while ringing.
        h.alarms[alarm1] = h.alarms[alarm1]!!.copy(
            status = AlarmStatus.UNCONFIRMED.name,
            serverStatus = "expired",
            enabled = false,
            nextTriggerAtEpochMs = null,
        )

        // Ring timeout fires after auto-silence deadline.
        val timeoutMs = (dispatchedInst.autoSilenceAtEpochMs ?: (baseNow.toEpochMilli() + 60_000L)) + 1_000L
        h.clock.current = Instant.ofEpochMilli(timeoutMs)
        val result = h.delegate.handleRemoteRingTimeout(alarm1, dispatchedInst.id)

        assertNotNull(result)
        assertEquals(AlarmInstanceState.UNCONFIRMED, result?.state)
        assertEquals(AlarmResolutionReason.AUTO_SILENCED, result?.resolutionReason)
        assertEquals(timeoutMs, result?.stoppedAtEpochMs)
        assertNull(result?.confirmationDeadlineEpochMs)
        assertNull(result?.followUpAtEpochMs)
        assertTrue(h.dao.getAllRingingInstances().isEmpty())
        assertEquals(AlarmStatus.UNCONFIRMED.name, h.alarms[alarm1]?.status)
        assertTrue(h.alarms[alarm1]?.status != AlarmStatus.CANCELLED.name)
        assertEquals(1, h.outbox.size)
        val outboxRow = h.outbox.values.single()
        assertEquals(RemoteOutboxActionType.REPORT_UNCONFIRMED.name, outboxRow.actionType)
        assertTrue(outboxRow.payloadJson.contains(""""unconfirmed_reason":"auto_silenced""""))
        assertTrue(outboxRow.payloadJson.contains(""""was_auto_silenced":true"""))
        verify(exactly = 0) { h.scheduler.scheduleAlarmTrigger(alarm1, 5, AlarmInstanceKind.FOLLOW_UP, any(), any(), any()) }
        verify(exactly = 1) { h.presenter.postAutoSilencedNotification(any()) }
        verify(exactly = 1) { h.presenter.stopForegroundService() }
        verify(exactly = 1) { h.presenter.cancelRingingAndFallbackNotifications() }
        // 1 from Phase 2 REPORT_TRIGGERED + 1 from timeout REPORT_UNCONFIRMED(auto_silenced).
        coVerify(exactly = 2) { h.syncScheduler.enqueueOutboxFlushForUser(userA, 0L) }
    }

    @Test
    fun ringTimeout_nonDispatchedExpiredAndDispatchedCancelRequested_remainProtected() = runTest {
        // Case 1: non-dispatched (TRIGGER_ACCEPTED) + serverStatus = "expired" cancels without AUTO_SILENCED/outbox.
        val h1 = Harness()
        h1.seedRemote(id = alarm1, reqCode = 5, followUpEnabled = true)
        h1.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY)
        val nonDispatched = h1.instances.values.single()
        h1.alarms[alarm1] = h1.alarms[alarm1]!!.copy(
            status = AlarmStatus.UNCONFIRMED.name,
            serverStatus = "expired",
            enabled = false,
        )
        h1.clock.current = baseNow.plusSeconds(16 * 60)
        val expiredResult = h1.delegate.handleRemoteRingTimeout(alarm1, nonDispatched.id)
        assertEquals(AlarmInstanceState.CANCELLED, expiredResult?.state)
        assertEquals(AlarmResolutionReason.CANCELLED, expiredResult?.resolutionReason)
        assertTrue(h1.outbox.isEmpty())
        verify(exactly = 0) { h1.presenter.postAutoSilencedNotification(any()) }
        verify(exactly = 0) { h1.scheduler.scheduleAlarmTrigger(alarm1, 5, AlarmInstanceKind.FOLLOW_UP, any(), any(), any()) }

        // Case 2: dispatched (ALERT_DISPATCHED) + serverStatus = "cancel_requested" remains protected.
        val h2 = Harness()
        h2.seedRemote(id = alarm2, reqCode = 6, followUpEnabled = true)
        h2.delegate.handleRemoteTriggered(alarm2, AlarmInstanceKind.PRIMARY)
        val inst2 = h2.instances.values.single()
        val act2 = h2.delegate.activateRemoteRingingInService(alarm2, inst2.id) {
            AlertStartOutcome(audioStarted = true, vibrationStarted = true)
        }
        assertTrue(act2 is RemoteServiceActivationResult.ContinueRinging)
        h2.outbox.clear()
        h2.alarms[alarm2] = h2.alarms[alarm2]!!.copy(
            serverStatus = "cancel_requested",
            enabled = false,
        )
        h2.clock.current = baseNow.plusSeconds(16 * 60)
        val cancelReqResult = h2.delegate.handleRemoteRingTimeout(alarm2, inst2.id)
        assertEquals(AlarmInstanceState.RINGING, cancelReqResult?.state)
        assertNull(cancelReqResult?.resolutionReason)
        assertTrue(h2.outbox.isEmpty())
        verify(exactly = 0) { h2.presenter.postAutoSilencedNotification(any()) }
        verify(exactly = 0) { h2.scheduler.scheduleAlarmTrigger(alarm2, 6, AlarmInstanceKind.FOLLOW_UP, any(), any(), any()) }
    }

    @Test
    fun bootAndPackageReplaceWithEmptyLocalCache_enqueuesReconcileForActiveDevice_andSkipsWhenRevoked() = runTest {
        // 1. BOOT_COMPLETED with empty local remote alarm cache + active non-revoked device -> enqueues reconcile.
        val hBoot = Harness()
        assertTrue(hBoot.alarms.isEmpty())
        hBoot.delegate.handleRemoteSystemReconciliationOffline(userA, android.content.Intent.ACTION_BOOT_COMPLETED)
        coVerify(exactly = 1) {
            hBoot.syncScheduler.enqueueReconcileAndFlushForUser(userA, android.content.Intent.ACTION_BOOT_COMPLETED)
        }

        // 2. MY_PACKAGE_REPLACED with empty local remote alarm cache + active non-revoked device -> enqueues reconcile.
        val hReplace = Harness()
        assertTrue(hReplace.alarms.isEmpty())
        hReplace.delegate.handleRemoteSystemReconciliationOffline(userA, android.content.Intent.ACTION_MY_PACKAGE_REPLACED)
        coVerify(exactly = 1) {
            hReplace.syncScheduler.enqueueReconcileAndFlushForUser(userA, android.content.Intent.ACTION_MY_PACKAGE_REPLACED)
        }

        // 3. Revoked device NEVER enqueues recipient sync on boot or when cached alarms exist.
        val hRevokedEmpty = Harness()
        hRevokedEmpty.identityStore.markRevoked(userA, deviceId, baseNow.toEpochMilli())
        hRevokedEmpty.delegate.handleRemoteSystemReconciliationOffline(userA, android.content.Intent.ACTION_BOOT_COMPLETED)
        coVerify(exactly = 0) { hRevokedEmpty.syncScheduler.enqueueReconcileAndFlushForUser(any(), any()) }

        val hRevokedWithAlarm = Harness()
        hRevokedWithAlarm.seedRemote(id = alarm1, reqCode = 5)
        hRevokedWithAlarm.identityStore.markRevoked(userA, deviceId, baseNow.toEpochMilli())
        hRevokedWithAlarm.delegate.handleRemoteSystemReconciliationOffline(userA, android.content.Intent.ACTION_BOOT_COMPLETED)
        assertTrue(hRevokedWithAlarm.alarms[alarm1]!!.requiresReconcileBeforeRing)
        coVerify(exactly = 0) { hRevokedWithAlarm.syncScheduler.enqueueReconcileAndFlushForUser(any(), any()) }
        coVerify(exactly = 0) { hRevokedWithAlarm.syncScheduler.enqueueOutboxFlushForUser(any(), any()) }
    }

    @Test
    fun lifecycleDelegate_neverAwaitsWorkManagerWhileHoldingAlarmLock() = runTest {
        val h = Harness()
        h.seedRemote(id = alarm1, reqCode = 5, syncStatus = AlarmSyncStatus.PENDING_SYNC, requiresReconcile = true)

        var exclusiveLockAcquiredDuringReconcileEnqueue = false
        coEvery { h.syncScheduler.enqueueReconcileAndFlushForUser(userA, "remote_trigger_denied") } coAnswers {
            // Acquiring withExclusiveCleanupLock succeeds ONLY if no withAlarmLock (cleanupGate shared) is held!
            h.lockManager.withExclusiveCleanupLock {
                exclusiveLockAcquiredDuringReconcileEnqueue = true
            }
        }
        assertNull(h.delegate.handleRemoteTriggered(alarm1, AlarmInstanceKind.PRIMARY))
        assertTrue(exclusiveLockAcquiredDuringReconcileEnqueue)

        // Also verify Phase 2 ALERT_DISPATCHED outbox enqueue runs strictly outside withAlarmLock.
        val h2 = Harness()
        h2.seedRemote(id = alarm2, reqCode = 6)
        h2.delegate.handleRemoteTriggered(alarm2, AlarmInstanceKind.PRIMARY)
        val inst = h2.instances.values.single()
        var exclusiveLockAcquiredDuringOutboxEnqueue = false
        coEvery { h2.syncScheduler.enqueueOutboxFlushForUser(userA, 0L) } coAnswers {
            h2.lockManager.withExclusiveCleanupLock {
                exclusiveLockAcquiredDuringOutboxEnqueue = true
            }
        }
        val act = h2.delegate.activateRemoteRingingInService(alarm2, inst.id) {
            AlertStartOutcome(audioStarted = true, vibrationStarted = false)
        }
        assertTrue(act is RemoteServiceActivationResult.ContinueRinging)
        assertTrue(exclusiveLockAcquiredDuringOutboxEnqueue)
    }

    @Test
    fun uiOnStartReconciliation_exactGranted_preservesSyncedRemoteAlarmAndReconcilesPersonal() = runTest {
        val h = Harness(exactGranted = true)
        h.seedRemote(id = alarm1, reqCode = 5, serverStatus = "scheduled", syncStatus = AlarmSyncStatus.SYNCED, requiresReconcile = false)
        val personalTrigger = baseNow.plusSeconds(3600).atZone(java.time.ZoneId.systemDefault())
        h.alarms["personal-1"] = LocalAlarmEntity.fromDomain(
            LocalAlarm(
                id = "personal-1", ownerUserId = userA, alarmRequestCode = 9, alarmType = AlarmType.PERSONAL,
                hour = personalTrigger.hour, minute = personalTrigger.minute,
                scheduledDateIso = personalTrigger.toLocalDate().toString(), timezoneId = personalTrigger.zone.id,
                nextTriggerAtEpochMs = personalTrigger.toInstant().toEpochMilli(), enabled = true,
                schedulingPrecision = SchedulingPrecision.EXACT, status = AlarmStatus.SCHEDULED,
                createdAtEpochMs = baseNow.toEpochMilli(), updatedAtEpochMs = baseNow.toEpochMilli(),
            ),
        )

        h.coordinator.reconcileAllEnabledAlarms(triggerAction = null)

        // Confirmed SYNCED remote alarm stays armed offline.
        assertEquals(false, h.alarms[alarm1]?.requiresReconcileBeforeRing)
        assertEquals("scheduled", h.alarms[alarm1]?.serverStatus)
        verify(exactly = 0) { h.scheduler.cancelAllForAlarm(5) }
        coVerify(exactly = 0) { h.syncScheduler.enqueueReconcileAndFlushForUser(any(), any()) }
        // Stage 5 personal alarm reconciliation remains untouched.
        verify(exactly = 1) { h.scheduler.scheduleAlarmTrigger("personal-1", 9, AlarmInstanceKind.PRIMARY, any(), false, 0) }
    }

    @Test
    fun uiOnStartReconciliation_exactRevoked_andSystemBroadcasts_stillDisarmRemoteAlarms() = runTest {
        // 1. UI ON_START with exact-alarm permission revoked -> disarms remote alarm & reports capability change.
        val hRevokedPerm = Harness(exactGranted = false)
        hRevokedPerm.seedRemote(id = alarm1, reqCode = 5, serverStatus = "scheduled", syncStatus = AlarmSyncStatus.SYNCED, requiresReconcile = false)
        hRevokedPerm.coordinator.reconcileAllEnabledAlarms(triggerAction = null)
        assertEquals(true, hRevokedPerm.alarms[alarm1]?.requiresReconcileBeforeRing)
        verify(atLeast = 1) { hRevokedPerm.scheduler.cancelAllForAlarm(5) }
        coVerify(exactly = 1) { hRevokedPerm.deviceRepo.ensureDeviceRegistered(DeviceRegistrationReason.CAPABILITY_CHANGED) }

        // 2. Actual system broadcast (TIME_SET) with exact permission granted -> still disarms & enqueues reconcile.
        val hTimeSet = Harness(exactGranted = true)
        hTimeSet.seedRemote(id = alarm2, reqCode = 6, serverStatus = "scheduled", syncStatus = AlarmSyncStatus.SYNCED, requiresReconcile = false)
        hTimeSet.coordinator.reconcileAllEnabledAlarms(triggerAction = android.content.Intent.ACTION_TIME_CHANGED)
        assertEquals(true, hTimeSet.alarms[alarm2]?.requiresReconcileBeforeRing)
        verify(atLeast = 1) { hTimeSet.scheduler.cancelAllForAlarm(6) }
        coVerify(exactly = 1) {
            hTimeSet.syncScheduler.enqueueReconcileAndFlushForUser(userA, android.content.Intent.ACTION_TIME_CHANGED)
        }

        // 3. PENDING_SYNC remote alarm remains unringable across UI ON_START.
        val hPending = Harness(exactGranted = true)
        hPending.seedRemote(id = alarm1, reqCode = 5, serverStatus = "pending_device", syncStatus = AlarmSyncStatus.PENDING_SYNC, requiresReconcile = true)
        hPending.coordinator.reconcileAllEnabledAlarms(triggerAction = null)
        assertEquals(true, hPending.alarms[alarm1]?.requiresReconcileBeforeRing)
        assertEquals(false, hPending.delegate.canTriggerRemoteAlarmPreCheck(alarm1, AlarmInstanceKind.PRIMARY))
    }
}

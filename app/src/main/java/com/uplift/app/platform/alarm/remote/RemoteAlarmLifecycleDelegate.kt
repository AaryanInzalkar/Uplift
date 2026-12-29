package com.uplift.app.platform.alarm.remote

import android.content.Intent
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import com.uplift.app.domain.alarm.AlarmStateMachine
import com.uplift.app.domain.model.AlarmDeliveryMode
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.InstanceServerSyncState
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.ActiveRingingState
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmRingingPresenter
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AlertStartOutcome
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager.AlarmLockToken
import com.uplift.app.platform.alarm.RemoteRingEligibility
import java.time.Clock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Outcome returned to `AlarmRingingService` after Phase 2 remote WAL verification.
 */
sealed interface RemoteServiceActivationResult {
    data class ContinueRinging(val state: ActiveRingingState) : RemoteServiceActivationResult
    data object SwitchToFallbackNotification : RemoteServiceActivationResult
    data object AbortSilence : RemoteServiceActivationResult
}

/**
 * Handles all `AlarmType.REMOTE` trigger, Phase 1/2 WAL alert dispatch, stop, snooze,
 * auto-silence, wake-up confirmation, cross-alarm superseding, and offline system
 * reconciliation paths under strict coroutine-owned per-alarm locks.
 *
 * Stage 5 `AlarmType.PERSONAL` alarms NEVER route through this delegate.
 */
@Singleton
class RemoteAlarmLifecycleDelegate @Inject constructor(
    private val localAlarmDao: LocalAlarmDao,
    private val outboxDao: RemoteAlarmOutboxDao,
    private val transactionRunner: AlarmTransactionRunner,
    private val lockManager: RemoteAlarmStateLockManager,
    private val schedulerGate: RemoteAlarmSchedulerGate,
    private val scheduler: AlarmScheduler,
    private val presenter: AlarmRingingPresenter,
    private val permissionChecker: AlarmPermissionChecker,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val deviceRepository: DeviceRepository,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val outboxBuilder: RemoteAlarmOutboxBuilder,
    private val clock: Clock,
    private val appConfig: AppConfig,
) {

    /**
     * Supersedes a concurrently ringing remote alarm inside its OWN independent alarm lock.
     * MUST be called BEFORE acquiring the incoming alarm's lock (never nest two alarm locks).
     */
    suspend fun supersedeRingingRemoteAlarm(
        otherAlarmId: String,
        otherInstanceId: String,
    ) {
        if (accountTransitionBarrier.isCleanupPending()) return
        lockManager.withAlarmLock(otherAlarmId) { token ->
            if (accountTransitionBarrier.isCleanupPending()) return@withAlarmLock
            val otherAlarm = localAlarmDao.getAlarm(otherAlarmId)?.toDomain() ?: return@withAlarmLock
            if (otherAlarm.alarmType != AlarmType.REMOTE) return@withAlarmLock
            if (!isOwnerActive(otherAlarm.ownerUserId)) return@withAlarmLock
            val otherInstance = localAlarmDao.getInstance(otherInstanceId)?.toDomain() ?: return@withAlarmLock
            if (otherInstance.state != AlarmInstanceState.RINGING) return@withAlarmLock

            val nowMs = clock.instant().toEpochMilli()
            val windowMs = appConfig.wakeUpConfirmationWindowMinutes * 60_000L
            val anchorMs = otherAlarm.primaryTriggeredAtEpochMs ?: otherInstance.triggeredAtEpochMs ?: nowMs
            val deadlineMs = anchorMs + windowMs
            val windowExpired = nowMs >= deadlineMs
            val deviceId = deviceIdentityStore.getForUser(otherAlarm.ownerUserId)?.deviceId

            val followUpAtMs = if (
                otherAlarm.followUpEnabled &&
                otherInstance.triggerEvidence == AlarmTriggerEvidence.ALERT_DISPATCHED
            ) {
                val delayMin = otherAlarm.followUpDelayMinutes ?: appConfig.defaultFollowUpDelayMinutes
                nowMs + delayMin * 60_000L
            } else {
                null
            }

            val updatedInstance = otherInstance.copy(
                state = AlarmInstanceState.UNCONFIRMED,
                resolutionReason = AlarmResolutionReason.SUPERSEDED,
                stoppedAtEpochMs = nowMs,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = if (windowExpired) null else deadlineMs,
                followUpAtEpochMs = followUpAtMs,
            )

            var enqueuedOutbox = false
            transactionRunner.runInTransaction {
                localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(updatedInstance))
                if (windowExpired && deviceId != null && otherAlarm.primaryTriggeredAtEpochMs != null) {
                    val outbox = outboxBuilder.reportUnconfirmed(
                        ownerUserId = otherAlarm.ownerUserId,
                        alarmId = otherAlarm.id,
                        deviceId = deviceId,
                        primaryTriggeredAtEpochMs = otherAlarm.primaryTriggeredAtEpochMs,
                        reason = UnconfirmedReasonWire.WINDOW_EXPIRED_LOCAL,
                        nowEpochMs = nowMs,
                    )
                    enqueuedOutbox = outboxDao.insertIgnore(outbox) != -1L
                }
            }

            lockManager.assertActiveToken(token, otherAlarm.id)
            scheduler.cancelRingTimeout(otherAlarm.alarmRequestCode)
            if (followUpAtMs != null) {
                // Remote follow-up is strictly exact-only (no approximate fallback).
                schedulerGate.scheduleRemoteFollowUpLocked(token, otherAlarm, followUpAtMs)
            }
            if (enqueuedOutbox) {
                syncScheduler.enqueueOutboxFlush()
            } else if (!windowExpired) {
                syncScheduler.enqueueConfirmationWindowCheck(otherAlarm.id, deadlineMs, nowMs)
            }
        }
    }

    /**
     * Read-only pre-check executed BEFORE superseding any currently ringing alarm so an
     * ineligible incoming REMOTE alarm (e.g. `PENDING_SYNC`, `requiresReconcileBeforeRing`)
     * cannot silence an active wake-up alarm. Authoritative eligibility is still re-checked
     * inside `withAlarmLock(alarmId)`.
     */
    suspend fun canTriggerRemoteAlarmPreCheck(
        alarmId: String,
        kind: AlarmInstanceKind,
    ): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return false
        if (alarm.alarmType != AlarmType.REMOTE) return false
        if (!isOwnerActive(alarm.ownerUserId)) return false
        val identity = deviceIdentityStore.getForUser(alarm.ownerUserId) ?: return false
        val isPrimaryForAlarm = identity.isPrimaryAlarmDevice &&
            (alarm.scheduledDeviceId == null || alarm.scheduledDeviceId.equals(identity.deviceId, ignoreCase = true))
        return if (kind == AlarmInstanceKind.PRIMARY) {
            schedulerGate.evaluateRemoteRingEligibility(
                alarm = alarm,
                isCurrentPrimaryDevice = isPrimaryForAlarm,
            ) is RemoteRingEligibility.Eligible
        } else {
            isPrimaryForAlarm &&
                alarm.primaryTriggeredAtEpochMs != null &&
                !alarm.requiresReconcileBeforeRing &&
                alarm.serverStatus !in setOf(SERVER_CANCEL_REQUESTED, "cancelled", "rejected") &&
                alarm.status !in setOf(AlarmStatus.COMPLETED, AlarmStatus.CANCELLED)
        }
    }

    suspend fun handleRemoteTriggered(
        alarmId: String,
        kind: AlarmInstanceKind,
        priorSnoozeCount: Int = 0,
    ): AlarmDeliveryMode? {
        if (accountTransitionBarrier.isCleanupPending()) return null
        return lockManager.withAlarmLock(alarmId) { token ->
            handleRemoteTriggerLocked(
                token = token,
                alarmId = alarmId,
                kind = kind,
                priorSnoozeCount = priorSnoozeCount,
            )
        }
    }

    /**
     * Called while already holding [token] for [alarmId] (including grace-window recovery
     * directly from [RemoteAlarmReconciler]).
     */
    suspend fun handleRemoteTriggerLocked(
        token: AlarmLockToken,
        alarmId: String,
        kind: AlarmInstanceKind,
        priorSnoozeCount: Int = 0,
    ): AlarmDeliveryMode? {
        lockManager.assertActiveToken(token, alarmId)
        if (accountTransitionBarrier.isCleanupPending()) return null

        val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return null
        if (alarm.alarmType != AlarmType.REMOTE) return null
        if (!isOwnerActive(alarm.ownerUserId)) return null

        val identity = deviceIdentityStore.getForUser(alarm.ownerUserId)
        val isPrimaryForAlarm = identity != null &&
            identity.isPrimaryAlarmDevice &&
            (alarm.scheduledDeviceId == null || alarm.scheduledDeviceId.equals(identity.deviceId, ignoreCase = true))

        if (kind == AlarmInstanceKind.PRIMARY) {
            val eligibility = schedulerGate.evaluateRemoteRingEligibility(
                alarm = alarm,
                isCurrentPrimaryDevice = isPrimaryForAlarm,
            )
            if (eligibility !is RemoteRingEligibility.Eligible) {
                schedulerGate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
                syncScheduler.enqueueReconcileAndFlush("remote_trigger_denied")
                return null
            }
        } else {
            // SNOOZE / FOLLOW_UP belong to an already-triggered remote wake cycle.
            if (
                !isPrimaryForAlarm ||
                alarm.primaryTriggeredAtEpochMs == null ||
                alarm.requiresReconcileBeforeRing ||
                alarm.serverStatus == SERVER_CANCEL_REQUESTED ||
                alarm.status == AlarmStatus.COMPLETED ||
                alarm.status == AlarmStatus.CANCELLED
            ) {
                schedulerGate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
                syncScheduler.enqueueReconcileAndFlush("remote_followup_or_snooze_denied")
                return null
            }
        }

        val nowMs = clock.instant().toEpochMilli()
        val autoSilenceAtMs = nowMs + appConfig.maxAlarmRingDurationMinutes * 60_000L
        val instanceId = UUID.randomUUID().toString()
        val snoozeAllowed = alarm.snoozeEnabled &&
            priorSnoozeCount < alarm.maxSnoozeCount &&
            permissionChecker.canScheduleExactAlarms()

        val phase1Instance = AlarmOccurrenceInstance(
            id = instanceId,
            alarmId = alarm.id,
            ownerUserId = alarm.ownerUserId,
            instanceKind = kind,
            scheduledForEpochMs = alarm.serverScheduledAtEpochMs ?: nowMs,
            state = AlarmInstanceState.RINGING,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE,
            snoozeCount = priorSnoozeCount,
            triggeredAtEpochMs = null, // Populated ONLY at ALERT_DISPATCHED.
            autoSilenceAtEpochMs = autoSilenceAtMs,
            createdAtEpochMs = nowMs,
            triggerEvidence = AlarmTriggerEvidence.TRIGGER_ACCEPTED,
            serverSyncState = InstanceServerSyncState.PENDING_SYNC,
        )

        // Phase 1 atomic commit: TRIGGER_ACCEPTED (never ALERT_DISPATCHED, never REPORT_TRIGGERED).
        transactionRunner.runInTransaction {
            if (kind == AlarmInstanceKind.PRIMARY) {
                localAlarmDao.upsertAlarm(
                    LocalAlarmEntity.fromDomain(
                        alarm.copy(
                            enabled = false,
                            nextTriggerAtEpochMs = null,
                            status = AlarmStatus.UNCONFIRMED,
                            updatedAtEpochMs = nowMs,
                        ),
                    ),
                )
            }
            localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(phase1Instance))
        }

        schedulerGate.scheduleRemoteRingTimeoutLocked(
            token = token,
            alarm = alarm,
            instanceId = instanceId,
            autoSilenceAtEpochMs = autoSilenceAtMs,
        )

        val state = ActiveRingingState(
            alarmId = alarm.id,
            instanceId = instanceId,
            alarmRequestCode = alarm.alarmRequestCode,
            label = alarm.label,
            hour = alarm.hour,
            minute = alarm.minute,
            snoozeAllowed = snoozeAllowed,
            snoozeDurationMinutes = alarm.snoozeDurationMinutes,
            vibrateEnabled = alarm.vibrateEnabled,
            autoSilenceAtEpochMs = autoSilenceAtMs,
        )

        // Silent foreground service launch does NOT prove alert dispatch; Phase 2 runs in AlarmRingingService.
        if (presenter.tryStartRemoteForegroundService(state)) {
            return AlarmDeliveryMode.FOREGROUND_SERVICE
        }

        // Foreground service blocked: attempt audible fallback notification with strict precheck.
        return attemptAudibleFallbackLocked(
            token = token,
            alarm = alarm,
            instance = phase1Instance,
            state = state,
            deviceId = identity?.deviceId,
        )
    }

    /**
     * Phase 2 WAL executed by `AlarmRingingService` after immediate silent `startForeground`.
     * Acquires `withAlarmLock(alarmId)` and commits `ALERT_STARTING` BEFORE attempting output.
     * Promotes to `ALERT_DISPATCHED` ONLY when observable audio OR vibration OR audible fallback
     * notification succeeds.
     */
    suspend fun activateRemoteRingingInService(
        alarmId: String,
        instanceId: String,
        startAudioAndVibration: () -> AlertStartOutcome,
    ): RemoteServiceActivationResult {
        if (accountTransitionBarrier.isCleanupPending()) {
            return RemoteServiceActivationResult.AbortSilence
        }
        return lockManager.withAlarmLock(alarmId) { token ->
            if (accountTransitionBarrier.isCleanupPending()) {
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain()
                ?: return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            if (alarm.alarmType != AlarmType.REMOTE || !isOwnerActive(alarm.ownerUserId)) {
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain()
                ?: return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            if (instance.state != AlarmInstanceState.RINGING) {
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }

            val nowMs = clock.instant().toEpochMilli()
            val autoSilenceAt = instance.autoSilenceAtEpochMs
                ?: (nowMs + appConfig.maxAlarmRingDurationMinutes * 60_000L)
            if (nowMs >= autoSilenceAt) {
                handleRemoteRingTimeoutLocked(token, alarm, instance, nowMs)
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }

            if (
                alarm.serverStatus in TERMINAL_ACTIVATION_SERVER_STATUSES ||
                alarm.status in TERMINAL_ACTIVATION_LOCAL_STATUSES
            ) {
                // Terminal/cancelled state arrived before Phase 2 output started: stay silent
                // and cancel any non-dispatched RINGING instance while preserving triggerEvidence.
                if (instance.triggerEvidence != AlarmTriggerEvidence.ALERT_DISPATCHED) {
                    localAlarmDao.upsertInstance(
                        AlarmInstanceEntity.fromDomain(
                            cancelNonDispatchedRingingInstance(instance, nowMs),
                        ),
                    )
                }
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }

            val activeState = ActiveRingingState(
                alarmId = alarm.id,
                instanceId = instance.id,
                alarmRequestCode = alarm.alarmRequestCode,
                label = alarm.label,
                hour = alarm.hour,
                minute = alarm.minute,
                snoozeAllowed = instance.canSnooze(alarm) && permissionChecker.canScheduleExactAlarms(),
                snoozeDurationMinutes = alarm.snoozeDurationMinutes,
                vibrateEnabled = alarm.vibrateEnabled,
                autoSilenceAtEpochMs = autoSilenceAt,
            )

            // Already dispatched earlier (e.g. START_STICKY restart): resume playback without mutating primaryTriggeredAt.
            if (instance.triggerEvidence == AlarmTriggerEvidence.ALERT_DISPATCHED) {
                startAudioAndVibration()
                return@withAlarmLock RemoteServiceActivationResult.ContinueRinging(activeState)
            }

            // Ambiguous ALERT_STARTING after crash: do NOT restart if reconciliation is required.
            if (instance.triggerEvidence == AlarmTriggerEvidence.ALERT_STARTING && alarm.requiresReconcileBeforeRing) {
                return@withAlarmLock RemoteServiceActivationResult.AbortSilence
            }

            // Step 1: Durably persist ALERT_STARTING BEFORE calling audio/vibration APIs.
            if (instance.triggerEvidence == AlarmTriggerEvidence.TRIGGER_ACCEPTED ||
                instance.triggerEvidence == AlarmTriggerEvidence.NONE
            ) {
                localAlarmDao.upsertInstance(
                    AlarmInstanceEntity.fromDomain(
                        instance.copy(triggerEvidence = AlarmTriggerEvidence.ALERT_STARTING),
                    ),
                )
            }

            // Step 2: Attempt actual OS audio/vibration output.
            val outcome = startAudioAndVibration()
            val dispatchMs = clock.instant().toEpochMilli()
            val identity = deviceIdentityStore.getForUser(alarm.ownerUserId)

            if (outcome.anyOutputStarted) {
                commitAlertDispatchedAtomically(
                    alarm = alarm,
                    instance = instance,
                    deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE,
                    dispatchEpochMs = dispatchMs,
                    deviceId = identity?.deviceId,
                )
                return@withAlarmLock RemoteServiceActivationResult.ContinueRinging(activeState)
            }

            // Step 3: Both audio and vibration failed -> try strict audible fallback notification.
            val fallbackMode = attemptAudibleFallbackLocked(
                token = token,
                alarm = alarm,
                instance = instance.copy(triggerEvidence = AlarmTriggerEvidence.ALERT_STARTING),
                state = activeState,
                deviceId = identity?.deviceId,
                alreadyStarting = true,
            )
            if (fallbackMode == AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION) {
                RemoteServiceActivationResult.SwitchToFallbackNotification
            } else {
                // Keep ALERT_STARTING (never downgrade, never fabricate REPORT_TRIGGERED).
                RemoteServiceActivationResult.AbortSilence
            }
        }
    }

    /**
     * Lock-verified, fence-guarded fallback-to-foreground audio promotion for `AlarmType.REMOTE`.
     */
    suspend fun promoteRemoteFallbackToForegroundAudio(
        alarmId: String,
        instanceId: String,
    ): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        return lockManager.withAlarmLock(alarmId) { token ->
            if (accountTransitionBarrier.isCleanupPending()) return@withAlarmLock false
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock false
            if (alarm.alarmType != AlarmType.REMOTE || !isOwnerActive(alarm.ownerUserId)) {
                return@withAlarmLock false
            }
            if (
                alarm.serverStatus in TERMINAL_ACTIVATION_SERVER_STATUSES ||
                alarm.status in TERMINAL_ACTIVATION_LOCAL_STATUSES
            ) {
                return@withAlarmLock false
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain() ?: return@withAlarmLock false
            if (instance.state != AlarmInstanceState.RINGING) return@withAlarmLock false

            val nowMs = clock.instant().toEpochMilli()
            val autoSilenceAt = instance.autoSilenceAtEpochMs
                ?: (nowMs + appConfig.maxAlarmRingDurationMinutes * 60_000L)
            if (nowMs >= autoSilenceAt) {
                handleRemoteRingTimeoutLocked(token, alarm, instance, nowMs)
                return@withAlarmLock false
            }

            val state = ActiveRingingState(
                alarmId = alarm.id,
                instanceId = instance.id,
                alarmRequestCode = alarm.alarmRequestCode,
                label = alarm.label,
                hour = alarm.hour,
                minute = alarm.minute,
                snoozeAllowed = instance.canSnooze(alarm) && permissionChecker.canScheduleExactAlarms(),
                snoozeDurationMinutes = alarm.snoozeDurationMinutes,
                vibrateEnabled = alarm.vibrateEnabled,
                autoSilenceAtEpochMs = autoSilenceAt,
            )
            val started = presenter.tryStartRemoteForegroundService(state)
            if (started) {
                presenter.cancelRingingAndFallbackNotifications()
                lockManager.assertActiveToken(token, alarm.id)
                localAlarmDao.upsertInstance(
                    AlarmInstanceEntity.fromDomain(
                        instance.copy(deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE),
                    ),
                )
            }
            started
        }
    }

    suspend fun handleRemoteUserStop(
        alarmId: String,
        instanceId: String,
    ): AlarmOccurrenceInstance? {
        if (accountTransitionBarrier.isCleanupPending()) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return null
        }
        return lockManager.withAlarmLock(alarmId) { token ->
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock null
            if (accountTransitionBarrier.isCleanupPending() || !isOwnerActive(alarm.ownerUserId)) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
                return@withAlarmLock null
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain() ?: return@withAlarmLock null
            if (instance.state != AlarmInstanceState.RINGING) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
                return@withAlarmLock instance
            }

            val nowMs = clock.instant().toEpochMilli()
            val windowMs = appConfig.wakeUpConfirmationWindowMinutes * 60_000L
            val anchorMs = alarm.primaryTriggeredAtEpochMs ?: instance.triggeredAtEpochMs ?: nowMs
            val deadlineMs = anchorMs + windowMs
            val windowExpired = nowMs >= deadlineMs
            val deviceId = deviceIdentityStore.getForUser(alarm.ownerUserId)?.deviceId

            val followUpAtMs = if (
                alarm.followUpEnabled &&
                instance.triggerEvidence == AlarmTriggerEvidence.ALERT_DISPATCHED
            ) {
                val delayMin = alarm.followUpDelayMinutes ?: appConfig.defaultFollowUpDelayMinutes
                nowMs + delayMin * 60_000L
            } else {
                null
            }

            val updatedInstance = instance.copy(
                state = AlarmInstanceState.UNCONFIRMED,
                resolutionReason = AlarmResolutionReason.USER_STOPPED,
                stoppedAtEpochMs = nowMs,
                confirmedAtEpochMs = null,
                confirmationDeadlineEpochMs = if (windowExpired) null else deadlineMs,
                followUpAtEpochMs = followUpAtMs,
            )

            var enqueuedExpired = false
            transactionRunner.runInTransaction {
                localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(updatedInstance))
                localAlarmDao.upsertAlarm(
                    LocalAlarmEntity.fromDomain(
                        alarm.copy(status = AlarmStatus.UNCONFIRMED, updatedAtEpochMs = nowMs),
                    ),
                )
                if (windowExpired && deviceId != null && alarm.primaryTriggeredAtEpochMs != null) {
                    val outbox = outboxBuilder.reportUnconfirmed(
                        ownerUserId = alarm.ownerUserId,
                        alarmId = alarm.id,
                        deviceId = deviceId,
                        primaryTriggeredAtEpochMs = alarm.primaryTriggeredAtEpochMs,
                        reason = UnconfirmedReasonWire.WINDOW_EXPIRED_LOCAL,
                        nowEpochMs = nowMs,
                    )
                    enqueuedExpired = outboxDao.insertIgnore(outbox) != -1L
                }
            }

            lockManager.assertActiveToken(token, alarm.id)
            scheduler.cancelRingTimeout(alarm.alarmRequestCode)
            scheduler.cancelSnooze(alarm.alarmRequestCode)
            if (followUpAtMs != null) {
                schedulerGate.scheduleRemoteFollowUpLocked(token, alarm, followUpAtMs)
            }
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()

            if (enqueuedExpired) {
                syncScheduler.enqueueOutboxFlush()
            } else if (!windowExpired) {
                syncScheduler.enqueueConfirmationWindowCheck(alarm.id, deadlineMs, nowMs)
            }
            updatedInstance
        }
    }

    suspend fun handleRemoteSnooze(
        alarmId: String,
        instanceId: String,
    ): AlarmOccurrenceInstance? {
        if (accountTransitionBarrier.isCleanupPending()) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return null
        }
        return lockManager.withAlarmLock(alarmId) { token ->
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock null
            if (accountTransitionBarrier.isCleanupPending() || !isOwnerActive(alarm.ownerUserId)) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
                return@withAlarmLock null
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain() ?: return@withAlarmLock null
            val nowMs = clock.instant().toEpochMilli()
            val result = AlarmStateMachine.snooze(instance, alarm, nowMs)
            if (result !is AlarmStateMachine.TransitionResult.Updated) return@withAlarmLock null
            val snoozeAtMs = result.snoozeTriggerAtEpochMs ?: return@withAlarmLock null

            // Remote snooze is strictly exact-only; never fall back to approximate.
            val precision = schedulerGate.scheduleRemoteSnoozeLocked(
                token = token,
                alarm = alarm,
                triggerAtEpochMs = snoozeAtMs,
                snoozeCount = result.instance.snoozeCount,
            )
            if (precision == SchedulingPrecision.UNSCHEDULED) {
                return@withAlarmLock null
            }

            // Do NOT overwrite local_alarms.primaryTriggeredAtEpochMs on snooze.
            localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(result.instance))
            if (result.shouldCancelTimeout) {
                scheduler.cancelRingTimeout(alarm.alarmRequestCode)
            }
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            result.instance
        }
    }

    suspend fun handleRemoteRingTimeout(
        alarmId: String,
        instanceId: String,
    ): AlarmOccurrenceInstance? {
        if (accountTransitionBarrier.isCleanupPending()) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return null
        }
        return lockManager.withAlarmLock(alarmId) { token ->
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock null
            if (accountTransitionBarrier.isCleanupPending() || !isOwnerActive(alarm.ownerUserId)) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
                return@withAlarmLock null
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain() ?: return@withAlarmLock null
            val nowMs = clock.instant().toEpochMilli()
            handleRemoteRingTimeoutLocked(token, alarm, instance, nowMs)
        }
    }

    suspend fun handleRemoteConfirmWakeUp(
        alarmId: String,
        instanceId: String,
    ): AlarmStateMachine.TransitionResult {
        if (accountTransitionBarrier.isCleanupPending()) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return AlarmStateMachine.TransitionResult.Rejected("Account transition in progress.")
        }
        return lockManager.withAlarmLock(alarmId) { token ->
            val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain()
                ?: return@withAlarmLock AlarmStateMachine.TransitionResult.Rejected("Alarm record not found.")
            if (accountTransitionBarrier.isCleanupPending() || !isOwnerActive(alarm.ownerUserId)) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
                return@withAlarmLock AlarmStateMachine.TransitionResult.Rejected("Account transition in progress.")
            }
            val instance = localAlarmDao.getInstance(instanceId)?.toDomain()
                ?: return@withAlarmLock AlarmStateMachine.TransitionResult.Rejected("Alarm record not found.")

            if (instance.resolutionReason == AlarmResolutionReason.AUTO_SILENCED) {
                return@withAlarmLock AlarmStateMachine.TransitionResult.Rejected(
                    "This alarm stopped automatically and can no longer be confirmed.",
                )
            }

            val nowMs = clock.instant().toEpochMilli()
            val primaryTriggeredAt = alarm.primaryTriggeredAtEpochMs ?: instance.triggeredAtEpochMs
            if (primaryTriggeredAt != null) {
                val maxDeadline = primaryTriggeredAt + appConfig.wakeUpConfirmationWindowMinutes * 60_000L
                if (instance.state == AlarmInstanceState.RINGING && nowMs > maxDeadline) {
                    return@withAlarmLock AlarmStateMachine.TransitionResult.Rejected(
                        "The confirmation window for this alarm has closed.",
                    )
                }
            }

            val result = AlarmStateMachine.confirmWakeUp(instance, nowMs)
            if (result is AlarmStateMachine.TransitionResult.Updated) {
                val alreadyConfirmed = instance.state == AlarmInstanceState.CONFIRMED
                val deviceId = deviceIdentityStore.getForUser(alarm.ownerUserId)?.deviceId
                val updatedInstance = result.instance.copy(
                    serverSyncState = if (alreadyConfirmed) {
                        instance.serverSyncState
                    } else {
                        InstanceServerSyncState.PENDING_SYNC
                    },
                )
                var enqueuedConfirm = false
                transactionRunner.runInTransaction {
                    localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(updatedInstance))
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            alarm.copy(status = AlarmStatus.COMPLETED, updatedAtEpochMs = nowMs),
                        ),
                    )
                    if (!alreadyConfirmed && deviceId != null && primaryTriggeredAt != null) {
                        val outbox = outboxBuilder.confirmWakeup(
                            ownerUserId = alarm.ownerUserId,
                            alarmId = alarm.id,
                            deviceId = deviceId,
                            primaryTriggeredAtEpochMs = primaryTriggeredAt,
                            confirmedAtEpochMs = nowMs,
                            nowEpochMs = nowMs,
                        )
                        enqueuedConfirm = outboxDao.insertIgnore(outbox) != -1L
                    }
                }
                lockManager.assertActiveToken(token, alarm.id)
                if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
                if (result.shouldCancelSnooze) scheduler.cancelSnooze(alarm.alarmRequestCode)
                if (result.shouldCancelFollowUp) scheduler.cancelFollowUp(alarm.alarmRequestCode)
                if (result.shouldStopRinging) {
                    presenter.stopForegroundService()
                    presenter.cancelRingingAndFallbackNotifications()
                }
                if (enqueuedConfirm) {
                    syncScheduler.enqueueOutboxFlush()
                }
                return@withAlarmLock result.copy(instance = updatedInstance)
            }
            result
        }
    }

    /**
     * Phase 1 offline handler for boot, package replace, clock/timezone changes, and exact-alarm
     * permission changes. Never rearms or rings cached REMOTE alarms offline.
     */
    suspend fun handleRemoteSystemReconciliationOffline(
        ownerUserId: String,
        triggerAction: String?,
    ) {
        if (accountTransitionBarrier.isCleanupPending()) return
        val remoteAlarms = localAlarmDao.getRemoteAlarmsForUser(ownerUserId).map { it.toDomain() }
        if (remoteAlarms.isEmpty() && triggerAction != ACTION_EXACT_ALARM_STATE_CHANGED) return

        val nowMs = clock.instant().toEpochMilli()
        val isPermissionChange = triggerAction == ACTION_EXACT_ALARM_STATE_CHANGED
        val exactGranted = permissionChecker.canScheduleExactAlarms()
        val deviceId = deviceIdentityStore.getForUser(ownerUserId)?.deviceId
        var revokedCount = 0
        var enqueuedOutbox = false

        for (alarm in remoteAlarms) {
            if (isTerminalLocalStatus(alarm.status)) continue
            lockManager.withAlarmLock(alarm.id) { token ->
                val fresh = localAlarmDao.getAlarm(alarm.id)?.toDomain() ?: return@withAlarmLock
                if (isTerminalLocalStatus(fresh.status) || !isOwnerActive(fresh.ownerUserId)) {
                    return@withAlarmLock
                }

                // Always disarm all 4 slots so no stale remote alarm can ring without verification.
                schedulerGate.cancelAllRemoteSlotsLocked(token, fresh.id, fresh.alarmRequestCode)

                if (isPermissionChange && !exactGranted) {
                    revokedCount++
                    when {
                        // Confirmed unscheduled pending request: valid to report exact_alarm_denied.
                        fresh.serverStatus == SERVER_PENDING_DEVICE &&
                            fresh.syncStatus == AlarmSyncStatus.SYNCED -> {
                            transactionRunner.runInTransaction {
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        fresh.copy(
                                            enabled = false,
                                            schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                            status = AlarmStatus.SCHEDULING_FAILED,
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = nowMs,
                                        ),
                                    ),
                                )
                                outboxDao.deleteByAlarmIdAndActions(
                                    fresh.id,
                                    listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                                )
                                if (deviceId != null) {
                                    val failed = outboxBuilder.reportSchedulingFailed(
                                        ownerUserId = fresh.ownerUserId,
                                        alarmId = fresh.id,
                                        deviceId = deviceId,
                                        stateVersion = fresh.remoteStateVersion.toLong().coerceAtLeast(1L),
                                        reason = SchedulingFailureReasonWire.EXACT_ALARM_DENIED,
                                        nowEpochMs = nowMs,
                                    )
                                    if (outboxDao.insertIgnore(failed) != -1L) {
                                        enqueuedOutbox = true
                                    }
                                }
                            }
                        }
                        // Authoritatively scheduled on server: NEVER call report_scheduling_failed!
                        fresh.serverStatus == SERVER_SCHEDULED -> {
                            localAlarmDao.upsertAlarm(
                                LocalAlarmEntity.fromDomain(
                                    fresh.copy(
                                        schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                        requiresReconcileBeforeRing = true,
                                        updatedAtEpochMs = nowMs,
                                    ),
                                ),
                            )
                        }
                        // PENDING_SYNC / unknown server state: drop unsent confirm_scheduled and reconcile first.
                        else -> {
                            transactionRunner.runInTransaction {
                                outboxDao.deleteByAlarmIdAndActions(
                                    fresh.id,
                                    listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                                )
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        fresh.copy(
                                            schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = nowMs,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    // Reboot / package replace / TIME_SET / TIMEZONE_CHANGED / permission re-granted:
                    // Keep disarmed and require authoritative online reconciliation before ringing.
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            fresh.copy(
                                requiresReconcileBeforeRing = true,
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
            }
        }

        if (isPermissionChange) {
            if (revokedCount > 0) {
                presenter.postExactPermissionRevokedNotification(revokedCount)
            }
            deviceRepository.ensureDeviceRegistered(DeviceRegistrationReason.CAPABILITY_CHANGED)
        }
        if (enqueuedOutbox) {
            syncScheduler.enqueueOutboxFlush()
        }
        syncScheduler.enqueueReconcileAndFlush(triggerAction ?: "system_reconcile")
    }

    private suspend fun handleRemoteRingTimeoutLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        instance: AlarmOccurrenceInstance,
        nowMs: Long,
    ): AlarmOccurrenceInstance? {
        // Never resurrect cancelled/terminal alarms or schedule follow-up without ALERT_DISPATCHED.
        // Exception (N1): when an alarm has already physically rung (ALERT_DISPATCHED) and
        // reconciliation later transitioned it to server "expired" / local UNCONFIRMED, timeout
        // must still finish cleanly so the instance exits RINGING and REPORT_UNCONFIRMED(auto_silenced)
        // is enqueued for bounded offline reporting.
        val isDispatchedExpiredUnconfirmed =
            alarm.serverStatus == "expired" &&
                instance.triggerEvidence == AlarmTriggerEvidence.ALERT_DISPATCHED &&
                alarm.status == AlarmStatus.UNCONFIRMED
        val isBlockedByExpired =
            alarm.serverStatus == "expired" && !isDispatchedExpiredUnconfirmed
        if (
            alarm.status in TERMINAL_ACTIVATION_LOCAL_STATUSES ||
            alarm.serverStatus in TERMINAL_TIMEOUT_SERVER_STATUSES ||
            isBlockedByExpired ||
            instance.triggerEvidence != AlarmTriggerEvidence.ALERT_DISPATCHED
        ) {
            val resolved = if (
                instance.state == AlarmInstanceState.RINGING &&
                instance.triggerEvidence != AlarmTriggerEvidence.ALERT_DISPATCHED
            ) {
                cancelNonDispatchedRingingInstance(instance, nowMs).also {
                    localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(it))
                }
            } else {
                instance
            }
            lockManager.assertActiveToken(token, alarm.id)
            scheduler.cancelRingTimeout(alarm.alarmRequestCode)
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return resolved
        }

        val result = AlarmStateMachine.autoSilence(instance, alarm, nowMs, appConfig)
        if (result !is AlarmStateMachine.TransitionResult.Updated) return instance
        val isServerExpired = alarm.serverStatus == "expired"
        val finalInstance = if (isServerExpired) {
            result.instance.copy(followUpAtEpochMs = null)
        } else {
            result.instance
        }
        val followUpAtMs = if (isServerExpired) null else result.followUpTriggerAtEpochMs
        val deviceId = deviceIdentityStore.getForUser(alarm.ownerUserId)?.deviceId
        var enqueued = false

        transactionRunner.runInTransaction {
            localAlarmDao.upsertInstance(AlarmInstanceEntity.fromDomain(finalInstance))
            localAlarmDao.upsertAlarm(
                LocalAlarmEntity.fromDomain(
                    alarm.copy(status = AlarmStatus.UNCONFIRMED, updatedAtEpochMs = nowMs),
                ),
            )
            if (deviceId != null && alarm.primaryTriggeredAtEpochMs != null) {
                val outbox = outboxBuilder.reportUnconfirmed(
                    ownerUserId = alarm.ownerUserId,
                    alarmId = alarm.id,
                    deviceId = deviceId,
                    primaryTriggeredAtEpochMs = alarm.primaryTriggeredAtEpochMs,
                    reason = UnconfirmedReasonWire.AUTO_SILENCED,
                    nowEpochMs = nowMs,
                )
                enqueued = outboxDao.insertIgnore(outbox) != -1L
            }
        }

        lockManager.assertActiveToken(token, alarm.id)
        if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
        if (result.shouldCancelSnooze) scheduler.cancelSnooze(alarm.alarmRequestCode)
        followUpAtMs?.let { followUpMs ->
            schedulerGate.scheduleRemoteFollowUpLocked(token, alarm, followUpMs)
        }
        presenter.stopForegroundService()
        presenter.cancelRingingAndFallbackNotifications()
        presenter.postAutoSilencedNotification(alarm)
        if (enqueued) {
            syncScheduler.enqueueOutboxFlush()
        }
        return finalInstance
    }

    private suspend fun attemptAudibleFallbackLocked(
        token: AlarmLockToken,
        alarm: LocalAlarm,
        instance: AlarmOccurrenceInstance,
        state: ActiveRingingState,
        deviceId: String?,
        alreadyStarting: Boolean = false,
    ): AlarmDeliveryMode {
        lockManager.assertActiveToken(token, alarm.id)
        if (!permissionChecker.canPostAudibleFallbackNotification()) {
            // No audible output was attempted: keep TRIGGER_ACCEPTED unless already ALERT_STARTING.
            val evidence = if (alreadyStarting) {
                AlarmTriggerEvidence.ALERT_STARTING
            } else {
                instance.triggerEvidence
            }
            localAlarmDao.upsertInstance(
                AlarmInstanceEntity.fromDomain(
                    instance.copy(
                        deliveryMode = AlarmDeliveryMode.BLOCKED_NO_PERMISSION,
                        triggerEvidence = evidence,
                    ),
                ),
            )
            return AlarmDeliveryMode.BLOCKED_NO_PERMISSION
        }

        // Persist ALERT_STARTING BEFORE calling notificationManager.notify(...).
        if (!alreadyStarting) {
            localAlarmDao.upsertInstance(
                AlarmInstanceEntity.fromDomain(
                    instance.copy(
                        deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION,
                        triggerEvidence = AlarmTriggerEvidence.ALERT_STARTING,
                    ),
                ),
            )
        }

        val posted = presenter.postAudibleFallbackNotification(state)
        if (!posted) {
            // Failed notify: keep ALERT_STARTING (ambiguous), never fabricate ALERT_DISPATCHED.
            return AlarmDeliveryMode.BLOCKED_NO_PERMISSION
        }

        val dispatchMs = clock.instant().toEpochMilli()
        commitAlertDispatchedAtomically(
            alarm = alarm,
            instance = instance,
            deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION,
            dispatchEpochMs = dispatchMs,
            deviceId = deviceId,
        )
        return AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION
    }

    private suspend fun commitAlertDispatchedAtomically(
        alarm: LocalAlarm,
        instance: AlarmOccurrenceInstance,
        deliveryMode: AlarmDeliveryMode,
        dispatchEpochMs: Long,
        deviceId: String?,
    ) {
        val canonicalPrimaryTriggeredAt = alarm.primaryTriggeredAtEpochMs ?: dispatchEpochMs
        var enqueuedTriggered = false

        transactionRunner.runInTransaction {
            localAlarmDao.upsertInstance(
                AlarmInstanceEntity.fromDomain(
                    instance.copy(
                        deliveryMode = deliveryMode,
                        triggerEvidence = AlarmTriggerEvidence.ALERT_DISPATCHED,
                        triggeredAtEpochMs = dispatchEpochMs,
                        serverSyncState = InstanceServerSyncState.PENDING_SYNC,
                    ),
                ),
            )
            if (alarm.primaryTriggeredAtEpochMs == null) {
                localAlarmDao.upsertAlarm(
                    LocalAlarmEntity.fromDomain(
                        alarm.copy(
                            primaryTriggeredAtEpochMs = canonicalPrimaryTriggeredAt,
                            updatedAtEpochMs = dispatchEpochMs,
                        ),
                    ),
                )
            }
            if (instance.instanceKind == AlarmInstanceKind.PRIMARY && deviceId != null) {
                val outbox = outboxBuilder.reportTriggered(
                    ownerUserId = alarm.ownerUserId,
                    alarmId = alarm.id,
                    deviceId = deviceId,
                    triggeredAtEpochMs = canonicalPrimaryTriggeredAt,
                    nowEpochMs = dispatchEpochMs,
                )
                enqueuedTriggered = outboxDao.insertIgnore(outbox) != -1L
            }
        }

        if (enqueuedTriggered) {
            syncScheduler.enqueueOutboxFlush()
        }
    }

    suspend fun isRemoteAlarm(alarmId: String): Boolean =
        localAlarmDao.getAlarm(alarmId)?.alarmType == AlarmType.REMOTE.name

    private fun isOwnerActive(ownerUserId: String): Boolean {
        val activeUserId = accountTransitionBarrier.lastActiveUserId() ?: return false
        return activeUserId == ownerUserId
    }

    private fun cancelNonDispatchedRingingInstance(
        instance: AlarmOccurrenceInstance,
        nowMs: Long,
    ): AlarmOccurrenceInstance = instance.copy(
        state = AlarmInstanceState.CANCELLED,
        resolutionReason = AlarmResolutionReason.CANCELLED,
        stoppedAtEpochMs = instance.stoppedAtEpochMs ?: nowMs,
        confirmationDeadlineEpochMs = null,
        autoSilenceAtEpochMs = null,
    )

    private fun isTerminalLocalStatus(status: AlarmStatus): Boolean =
        status == AlarmStatus.CANCELLED ||
            status == AlarmStatus.COMPLETED ||
            status == AlarmStatus.MISSED

    companion object {
        const val SERVER_PENDING_DEVICE = "pending_device"
        const val SERVER_SCHEDULED = "scheduled"
        const val SERVER_CANCEL_REQUESTED = "cancel_requested"
        const val ACTION_EXACT_ALARM_STATE_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        val TERMINAL_ACTIVATION_SERVER_STATUSES: Set<String> = setOf(
            "cancel_requested",
            "cancelled",
            "expired",
            "completed",
            "rejected",
            "scheduling_failed",
        )
        val TERMINAL_TIMEOUT_SERVER_STATUSES: Set<String> = setOf(
            SERVER_CANCEL_REQUESTED,
            "cancelled",
            "completed",
            "rejected",
            "scheduling_failed",
        )
        val TERMINAL_ACTIVATION_LOCAL_STATUSES: Set<AlarmStatus> = setOf(
            AlarmStatus.CANCELLED,
            AlarmStatus.MISSED,
            AlarmStatus.COMPLETED,
            AlarmStatus.SCHEDULING_FAILED,
        )
    }
}

package com.uplift.app.platform.alarm

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.core.content.ContextCompat
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.domain.alarm.AlarmStateMachine
import com.uplift.app.domain.alarm.AlarmTriggerCalculator
import com.uplift.app.domain.model.AlarmDeliveryMode
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.platform.alarm.remote.RemoteAlarmLifecycleDelegate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction for starting/stopping alarm foreground presentation and posting
 * the audible `FLAG_INSISTENT` fallback notification so coordinator logic is 100% unit-testable.
 */
interface AlarmRingingPresenter {
    /**
     * Attempts to start the foreground ringing service.
     * Returns `true` if started cleanly, `false` if blocked (e.g., `ForegroundServiceStartNotAllowedException`
     * or `SecurityException`).
     */
    fun tryStartForegroundService(state: ActiveRingingState): Boolean

    fun tryStartRemoteForegroundService(state: ActiveRingingState): Boolean =
        tryStartForegroundService(state)

    fun stopForegroundService()

    fun postAudibleFallbackNotification(state: ActiveRingingState): Boolean

    fun cancelRingingAndFallbackNotifications()

    fun postAutoSilencedNotification(alarm: LocalAlarm)

    fun postMissedNotification(alarm: LocalAlarm)

    fun postExactPermissionRevokedNotification(count: Int)
}

@Singleton
class AndroidAlarmRingingPresenter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notificationHelper: AlarmNotificationHelper,
    private val stateHolder: AlarmRingingStateHolder,
) : AlarmRingingPresenter {

    override fun tryStartForegroundService(state: ActiveRingingState): Boolean =
        startServiceInternal(state, isRemoteAlarm = false)

    override fun tryStartRemoteForegroundService(state: ActiveRingingState): Boolean =
        startServiceInternal(state, isRemoteAlarm = true)

    private fun startServiceInternal(state: ActiveRingingState, isRemoteAlarm: Boolean): Boolean {
        return try {
            val intent = AlarmRingingService.buildStartIntent(
                context = context,
                state = state,
                isRemoteAlarm = isRemoteAlarm,
            )
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (t: Throwable) {
            val isFgsBlocked = t is SecurityException ||
                t is IllegalStateException ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException)
            if (isFgsBlocked) false else false
        }
    }

    override fun stopForegroundService() {
        stateHolder.setActive(null)
        AlarmRingingService.stop(context)
    }

    override fun postAudibleFallbackNotification(state: ActiveRingingState): Boolean =
        notificationHelper.postFallbackAudibleNotificationWithResult(
            alarmId = state.alarmId,
            instanceId = state.instanceId,
            alarmRequestCode = state.alarmRequestCode,
            label = state.label,
            hour = state.hour,
            minute = state.minute,
            snoozeAllowed = state.snoozeAllowed,
            snoozeDurationMinutes = state.snoozeDurationMinutes,
        )

    override fun cancelRingingAndFallbackNotifications() {
        notificationHelper.cancelRingingAndFallbackNotifications()
    }

    override fun postAutoSilencedNotification(alarm: LocalAlarm) {
        val label = alarm.label?.takeIf { it.isNotBlank() } ?: "Alarm"
        notificationHelper.postStatusNotification(
            notificationId = AlarmNotificationHelper.STATUS_AUTO_SILENCED_BASE_ID + (alarm.alarmRequestCode % 500),
            title = "Alarm stopped automatically",
            message = "$label rang for 15 minutes and stopped. " +
                if (alarm.followUpEnabled) "Your follow-up alarm is scheduled." else "Open Uplift to review.",
            alarmId = alarm.id,
        )
    }

    override fun postMissedNotification(alarm: LocalAlarm) {
        val label = alarm.label?.takeIf { it.isNotBlank() } ?: "Alarm"
        notificationHelper.postStatusNotification(
            notificationId = AlarmNotificationHelper.STATUS_MISSED_BASE_ID + (alarm.alarmRequestCode % 500),
            title = "Missed alarm",
            message = "$label was missed while the device was off, locked, or its clock changed.",
            alarmId = alarm.id,
        )
    }

    override fun postExactPermissionRevokedNotification(count: Int) {
        notificationHelper.postStatusNotification(
            notificationId = AlarmNotificationHelper.STATUS_EXACT_REVOKED_ID,
            title = "Exact alarm access is off",
            message = "$count alarm(s) switched to approximate timing or need attention. Open Alarm Settings to restore exact timing.",
        )
    }
}

/**
 * Coordinates all alarm trigger, stop, snooze, persisted auto-silence timeout,
 * fallback promotion, and reconciliation transitions using authoritative Room state.
 */
@Singleton
class AlarmTriggerCoordinator @Inject constructor(
    private val dao: LocalAlarmDao,
    private val scheduler: AlarmScheduler,
    private val presenter: AlarmRingingPresenter,
    private val permissionChecker: AlarmPermissionChecker,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val clock: Clock,
    private val appConfig: AppConfig,
    private val remoteLifecycleDelegate: RemoteAlarmLifecycleDelegate?,
) {
    internal constructor(
        dao: LocalAlarmDao,
        scheduler: AlarmScheduler,
        presenter: AlarmRingingPresenter,
        permissionChecker: AlarmPermissionChecker,
        accountTransitionBarrier: AccountTransitionBarrier,
        clock: Clock,
        appConfig: AppConfig,
    ) : this(
        dao = dao,
        scheduler = scheduler,
        presenter = presenter,
        permissionChecker = permissionChecker,
        accountTransitionBarrier = accountTransitionBarrier,
        clock = clock,
        appConfig = appConfig,
        remoteLifecycleDelegate = null,
    )

    suspend fun handleAlarmTriggered(
        alarmId: String,
        kind: AlarmInstanceKind,
        priorSnoozeCount: Int = 0,
    ): AlarmDeliveryMode? {
        if (accountTransitionBarrier.isCleanupPending()) {
            return null
        }
        val alarmEntity = dao.getAlarm(alarmId) ?: return null
        val alarm = alarmEntity.toDomain()
        val activeUserId = accountTransitionBarrier.lastActiveUserId()
        if (activeUserId != null && alarm.ownerUserId != activeUserId) {
            return null
        }

        // For incoming REMOTE alarms, verify eligibility BEFORE superseding any currently
        // ringing alarm so an ineligible PENDING_SYNC alarm cannot silence an active wake-up alarm.
        if (alarm.alarmType == AlarmType.REMOTE) {
            val preCheckEligible = remoteLifecycleDelegate?.canTriggerRemoteAlarmPreCheck(alarmId, kind) == true
            if (!preCheckEligible) {
                return remoteLifecycleDelegate?.handleRemoteTriggered(
                    alarmId = alarmId,
                    kind = kind,
                    priorSnoozeCount = priorSnoozeCount,
                )
            }
        }

        // Supersede any concurrently ringing alarm BEFORE acquiring the incoming alarm's lock
        // so two alarm locks are NEVER nested.
        val nowInstant = clock.instant()
        val nowMs = nowInstant.toEpochMilli()
        val currentlyRinging = dao.getAllRingingInstances()
        for (otherEntity in currentlyRinging) {
            val otherInstance = otherEntity.toDomain()
            val otherAlarm = dao.getAlarm(otherInstance.alarmId)?.toDomain() ?: continue
            if (otherAlarm.alarmType == AlarmType.REMOTE) {
                if (otherAlarm.id != alarm.id) {
                    remoteLifecycleDelegate?.supersedeRingingRemoteAlarm(otherAlarm.id, otherInstance.id)
                }
                continue
            }
            val superseded = AlarmStateMachine.supersedeByNewAlarm(
                instance = otherInstance,
                alarm = otherAlarm,
                nowEpochMs = nowMs,
                config = appConfig,
            )
            if (superseded is AlarmStateMachine.TransitionResult.Updated) {
                dao.upsertInstance(AlarmInstanceEntity.fromDomain(superseded.instance))
                if (superseded.shouldCancelTimeout) {
                    scheduler.cancelRingTimeout(otherAlarm.alarmRequestCode)
                }
                superseded.followUpTriggerAtEpochMs?.let { followUpMs ->
                    scheduler.scheduleAlarmTrigger(
                        alarmId = otherAlarm.id,
                        alarmRequestCode = otherAlarm.alarmRequestCode,
                        kind = AlarmInstanceKind.FOLLOW_UP,
                        triggerAtEpochMs = followUpMs,
                        allowApproximateFallback = true,
                    )
                }
            }
        }

        // Route REMOTE alarms strictly through the locked Phase 1/Phase 2 WAL delegate.
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.handleRemoteTriggered(
                alarmId = alarmId,
                kind = kind,
                priorSnoozeCount = priorSnoozeCount,
            )
        }

        if (kind == AlarmInstanceKind.PRIMARY && !alarm.enabled) {
            return null
        }

        // Step 1 (PERSONAL): If recurring PRIMARY alarm, immediately arm the next occurrence so it survives
        // stop, snooze, auto-silence, or process death.
        if (kind == AlarmInstanceKind.PRIMARY) {
            if (alarm.isRecurring) {
                val zoneId = ZoneId.systemDefault()
                val nextMs = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
                    hour = alarm.hour,
                    minute = alarm.minute,
                    scheduledDateIso = null,
                    repeatDaysMask = alarm.repeatDaysMask,
                    zoneId = zoneId,
                    now = nowInstant,
                )
                if (nextMs != null) {
                    val precision = scheduler.scheduleAlarmTrigger(
                        alarmId = alarm.id,
                        alarmRequestCode = alarm.alarmRequestCode,
                        kind = AlarmInstanceKind.PRIMARY,
                        triggerAtEpochMs = nextMs,
                        allowApproximateFallback = alarm.schedulingPrecision == SchedulingPrecision.INEXACT_FALLBACK,
                    )
                    dao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            alarm.copy(
                                timezoneId = zoneId.id,
                                nextTriggerAtEpochMs = nextMs,
                                schedulingPrecision = precision,
                                status = if (precision == SchedulingPrecision.UNSCHEDULED) {
                                    AlarmStatus.SCHEDULING_FAILED
                                } else {
                                    AlarmStatus.SCHEDULED
                                },
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
            } else {
                // One-shot primary alarm has fired; clear nextTriggerAt so UI moves it to Past/Active.
                dao.upsertAlarm(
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
        }

        // Step 2 (PERSONAL): Persist new RINGING occurrence with an explicit persisted auto-silence deadline.
        val autoSilenceAtMs = nowMs + appConfig.maxAlarmRingDurationMinutes * 60_000L
        val instanceId = UUID.randomUUID().toString()
        val snoozeAllowed = alarm.snoozeEnabled && priorSnoozeCount < alarm.maxSnoozeCount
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

        val baseInstance = AlarmOccurrenceInstance(
            id = instanceId,
            alarmId = alarm.id,
            ownerUserId = alarm.ownerUserId,
            instanceKind = kind,
            scheduledForEpochMs = nowMs,
            state = AlarmInstanceState.RINGING,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE,
            snoozeCount = priorSnoozeCount,
            triggeredAtEpochMs = nowMs,
            autoSilenceAtEpochMs = autoSilenceAtMs,
            createdAtEpochMs = nowMs,
        )
        dao.upsertInstance(AlarmInstanceEntity.fromDomain(baseInstance))

        // Step 4: Schedule persisted OS auto-silence timeout (slot 3).
        scheduler.scheduleRingTimeout(
            alarmId = alarm.id,
            instanceId = instanceId,
            alarmRequestCode = alarm.alarmRequestCode,
            autoSilenceAtEpochMs = autoSilenceAtMs,
        )

        // Step 5: Attempt typed foreground service; fall back to audible FLAG_INSISTENT notification if blocked.
        val fgsStarted = presenter.tryStartForegroundService(state)
        val deliveryMode = if (fgsStarted) {
            AlarmDeliveryMode.FOREGROUND_SERVICE
        } else {
            val canNotify = permissionChecker.areNotificationsEnabled() &&
                permissionChecker.isChannelEnabled(AlarmNotificationHelper.CHANNEL_FALLBACK_AUDIBLE)
            if (canNotify) {
                presenter.postAudibleFallbackNotification(state)
                AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION
            } else {
                AlarmDeliveryMode.BLOCKED_NO_PERMISSION
            }
        }
        if (deliveryMode != AlarmDeliveryMode.FOREGROUND_SERVICE) {
            dao.upsertInstance(
                AlarmInstanceEntity.fromDomain(baseInstance.copy(deliveryMode = deliveryMode)),
            )
        }
        return deliveryMode
    }

    /**
     * Called when `AlarmRingingActivity` opens a `FALLBACK_AUDIBLE_NOTIFICATION` alarm.
     * Because Android stops `Notification.FLAG_INSISTENT` audio once the notification window
     * is opened, promote immediately to foreground service audio and cancel the fallback
     * notification to avoid double playback.
     */
    suspend fun promoteFallbackToForegroundAudio(instanceId: String): Boolean {
        val entity = dao.getInstance(instanceId) ?: return false
        val instance = entity.toDomain()
        if (instance.state != AlarmInstanceState.RINGING) return false
        val alarm = dao.getAlarm(instance.alarmId)?.toDomain() ?: return false
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.promoteRemoteFallbackToForegroundAudio(
                alarmId = alarm.id,
                instanceId = instance.id,
            ) ?: false
        }
        val autoSilenceAt = instance.autoSilenceAtEpochMs
            ?: (clock.instant().toEpochMilli() + appConfig.maxAlarmRingDurationMinutes * 60_000L)
        if (clock.instant().toEpochMilli() >= autoSilenceAt) {
            handleRingTimeout(alarm.id, instance.id)
            return false
        }
        val state = ActiveRingingState(
            alarmId = alarm.id,
            instanceId = instance.id,
            alarmRequestCode = alarm.alarmRequestCode,
            label = alarm.label,
            hour = alarm.hour,
            minute = alarm.minute,
            snoozeAllowed = instance.canSnooze(alarm),
            snoozeDurationMinutes = alarm.snoozeDurationMinutes,
            vibrateEnabled = alarm.vibrateEnabled,
            autoSilenceAtEpochMs = autoSilenceAt,
        )
        val started = presenter.tryStartForegroundService(state)
        if (started) {
            presenter.cancelRingingAndFallbackNotifications()
            dao.upsertInstance(
                AlarmInstanceEntity.fromDomain(
                    instance.copy(deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE),
                ),
            )
        }
        return started
    }

    suspend fun handleUserStop(alarmId: String, instanceId: String): AlarmOccurrenceInstance? {
        val alarm = dao.getAlarm(alarmId)?.toDomain() ?: return null
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.handleRemoteUserStop(alarmId, instanceId)
        }
        val instance = dao.getInstance(instanceId)?.toDomain() ?: return null
        val nowMs = clock.instant().toEpochMilli()
        val result = AlarmStateMachine.dismissByUser(instance, alarm, nowMs, appConfig)
        if (result !is AlarmStateMachine.TransitionResult.Updated) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
            return instance
        }
        dao.upsertInstance(AlarmInstanceEntity.fromDomain(result.instance))
        if (!alarm.isRecurring) {
            dao.upsertAlarm(
                LocalAlarmEntity.fromDomain(alarm.copy(status = AlarmStatus.UNCONFIRMED, updatedAtEpochMs = nowMs)),
            )
        }
        if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
        if (result.shouldCancelSnooze) scheduler.cancelSnooze(alarm.alarmRequestCode)
        result.followUpTriggerAtEpochMs?.let { followUpMs ->
            scheduler.scheduleAlarmTrigger(
                alarmId = alarm.id,
                alarmRequestCode = alarm.alarmRequestCode,
                kind = AlarmInstanceKind.FOLLOW_UP,
                triggerAtEpochMs = followUpMs,
                allowApproximateFallback = true,
            )
        }
        presenter.stopForegroundService()
        presenter.cancelRingingAndFallbackNotifications()
        return result.instance
    }

    suspend fun handleSnooze(alarmId: String, instanceId: String): AlarmOccurrenceInstance? {
        val alarm = dao.getAlarm(alarmId)?.toDomain() ?: return null
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.handleRemoteSnooze(alarmId, instanceId)
        }
        val instance = dao.getInstance(instanceId)?.toDomain() ?: return null
        val nowMs = clock.instant().toEpochMilli()
        val result = AlarmStateMachine.snooze(instance, alarm, nowMs)
        if (result !is AlarmStateMachine.TransitionResult.Updated) return null

        dao.upsertInstance(AlarmInstanceEntity.fromDomain(result.instance))
        if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
        result.snoozeTriggerAtEpochMs?.let { snoozeMs ->
            scheduler.scheduleAlarmTrigger(
                alarmId = alarm.id,
                alarmRequestCode = alarm.alarmRequestCode,
                kind = AlarmInstanceKind.SNOOZE,
                triggerAtEpochMs = snoozeMs,
                allowApproximateFallback = true,
                snoozeCount = result.instance.snoozeCount,
            )
        }
        presenter.stopForegroundService()
        presenter.cancelRingingAndFallbackNotifications()
        return result.instance
    }

    suspend fun handleRingTimeout(alarmId: String, instanceId: String): AlarmOccurrenceInstance? {
        val alarm = dao.getAlarm(alarmId)?.toDomain() ?: return null
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.handleRemoteRingTimeout(alarmId, instanceId)
        }
        val instance = dao.getInstance(instanceId)?.toDomain() ?: return null
        val nowMs = clock.instant().toEpochMilli()
        val result = AlarmStateMachine.autoSilence(instance, alarm, nowMs, appConfig)
        if (result !is AlarmStateMachine.TransitionResult.Updated) return instance

        dao.upsertInstance(AlarmInstanceEntity.fromDomain(result.instance))
        if (!alarm.isRecurring) {
            dao.upsertAlarm(
                LocalAlarmEntity.fromDomain(alarm.copy(status = AlarmStatus.UNCONFIRMED, updatedAtEpochMs = nowMs)),
            )
        }
        if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
        if (result.shouldCancelSnooze) scheduler.cancelSnooze(alarm.alarmRequestCode)
        result.followUpTriggerAtEpochMs?.let { followUpMs ->
            scheduler.scheduleAlarmTrigger(
                alarmId = alarm.id,
                alarmRequestCode = alarm.alarmRequestCode,
                kind = AlarmInstanceKind.FOLLOW_UP,
                triggerAtEpochMs = followUpMs,
                allowApproximateFallback = true,
            )
        }
        presenter.stopForegroundService()
        presenter.cancelRingingAndFallbackNotifications()
        presenter.postAutoSilencedNotification(alarm)
        return result.instance
    }

    suspend fun handleConfirmWakeUp(instanceId: String): AlarmStateMachine.TransitionResult {
        val instance = dao.getInstance(instanceId)?.toDomain()
            ?: return AlarmStateMachine.TransitionResult.Rejected("Alarm record not found.")
        val alarm = dao.getAlarm(instance.alarmId)?.toDomain()
            ?: return AlarmStateMachine.TransitionResult.Rejected("Alarm record not found.")
        if (alarm.alarmType == AlarmType.REMOTE) {
            return remoteLifecycleDelegate?.handleRemoteConfirmWakeUp(alarm.id, instanceId)
                ?: AlarmStateMachine.TransitionResult.Rejected("Remote alarm handler unavailable.")
        }
        val nowMs = clock.instant().toEpochMilli()
        val result = AlarmStateMachine.confirmWakeUp(instance, nowMs)
        if (result is AlarmStateMachine.TransitionResult.Updated) {
            dao.upsertInstance(AlarmInstanceEntity.fromDomain(result.instance))
            if (!alarm.isRecurring) {
                dao.upsertAlarm(
                    LocalAlarmEntity.fromDomain(alarm.copy(status = AlarmStatus.COMPLETED, updatedAtEpochMs = nowMs)),
                )
            }
            if (result.shouldCancelTimeout) scheduler.cancelRingTimeout(alarm.alarmRequestCode)
            if (result.shouldCancelSnooze) scheduler.cancelSnooze(alarm.alarmRequestCode)
            if (result.shouldCancelFollowUp) scheduler.cancelFollowUp(alarm.alarmRequestCode)
            if (result.shouldStopRinging) {
                presenter.stopForegroundService()
                presenter.cancelRingingAndFallbackNotifications()
            }
        }
        return result
    }

    suspend fun recoverRingingStateIfStillActive(): ActiveRingingState? {
        if (accountTransitionBarrier.isCleanupPending()) return null
        val activeUserId = accountTransitionBarrier.lastActiveUserId()
        val nowMs = clock.instant().toEpochMilli()
        val ringing = dao.getAllRingingInstances().firstOrNull()?.toDomain() ?: return null
        val alarm = dao.getAlarm(ringing.alarmId)?.toDomain() ?: return null
        if (alarm.alarmType == AlarmType.REMOTE) {
            if (activeUserId == null || alarm.ownerUserId != activeUserId) return null
            if (
                alarm.status in RemoteAlarmLifecycleDelegate.TERMINAL_ACTIVATION_LOCAL_STATUSES ||
                alarm.serverStatus in RemoteAlarmLifecycleDelegate.TERMINAL_ACTIVATION_SERVER_STATUSES
            ) {
                return null
            }
        }
        val autoSilenceAt = ringing.autoSilenceAtEpochMs ?: (nowMs + 60_000L)
        if (nowMs >= autoSilenceAt) {
            handleRingTimeout(alarm.id, ringing.id)
            return null
        }
        return ActiveRingingState(
            alarmId = alarm.id,
            instanceId = ringing.id,
            alarmRequestCode = alarm.alarmRequestCode,
            label = alarm.label,
            hour = alarm.hour,
            minute = alarm.minute,
            snoozeAllowed = ringing.canSnooze(alarm),
            snoozeDurationMinutes = alarm.snoozeDurationMinutes,
            vibrateEnabled = alarm.vibrateEnabled,
            autoSilenceAtEpochMs = autoSilenceAt,
        )
    }

    suspend fun reconcileAllEnabledAlarms(triggerAction: String? = null) {
        if (accountTransitionBarrier.isCleanupPending()) return
        val nowInstant = clock.instant()
        val nowMs = nowInstant.toEpochMilli()
        val zoneId = ZoneId.systemDefault()

        // Sweep any stuck RINGING instances whose persisted auto-silence deadline has passed.
        for (ringingEntity in dao.getAllRingingInstances()) {
            val ringing = ringingEntity.toDomain()
            val deadline = ringing.autoSilenceAtEpochMs ?: continue
            if (nowMs >= deadline) {
                handleRingTimeout(ringing.alarmId, ringing.id)
            }
        }

        val activeUserId = accountTransitionBarrier.lastActiveUserId() ?: return
        // STRICT Stage 5 separation: only PERSONAL alarms use local offline rescheduling.
        val alarms = dao.getEnabledAlarmsForUser(activeUserId)
            .map { it.toDomain() }
            .filter { it.alarmType == AlarmType.PERSONAL }
        val exactGranted = permissionChecker.canScheduleExactAlarms()
        var downgradedFromExact = 0

        for (alarm in alarms) {
            when (
                val decision = AlarmTriggerCalculator.evaluateReconciliation(
                    alarm = alarm,
                    now = nowInstant,
                    currentZoneId = zoneId,
                    graceWindowMinutes = appConfig.clockJumpGraceWindowMinutes.toLong(),
                )
            ) {
                AlarmTriggerCalculator.ReconciliationDecision.SkipDisabled -> Unit
                AlarmTriggerCalculator.ReconciliationDecision.DueWithinGraceWindow -> {
                    handleAlarmTriggered(alarm.id, AlarmInstanceKind.PRIMARY)
                }
                AlarmTriggerCalculator.ReconciliationDecision.MarkMissed -> {
                    scheduler.cancelPrimary(alarm.alarmRequestCode)
                    dao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            alarm.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                status = AlarmStatus.MISSED,
                                schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                    presenter.postMissedNotification(alarm)
                }
                is AlarmTriggerCalculator.ReconciliationDecision.Reschedule -> {
                    val wasExact = alarm.schedulingPrecision == SchedulingPrecision.EXACT
                    val allowFallback = alarm.schedulingPrecision == SchedulingPrecision.INEXACT_FALLBACK ||
                        (wasExact && !exactGranted)
                    if (wasExact && !exactGranted) downgradedFromExact++

                    val precision = scheduler.scheduleAlarmTrigger(
                        alarmId = alarm.id,
                        alarmRequestCode = alarm.alarmRequestCode,
                        kind = AlarmInstanceKind.PRIMARY,
                        triggerAtEpochMs = decision.triggerAtEpochMs,
                        allowApproximateFallback = allowFallback,
                    )
                    dao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            alarm.copy(
                                timezoneId = decision.timezoneId,
                                nextTriggerAtEpochMs = decision.triggerAtEpochMs,
                                schedulingPrecision = precision,
                                status = if (precision == SchedulingPrecision.UNSCHEDULED) {
                                    AlarmStatus.SCHEDULING_FAILED
                                } else {
                                    AlarmStatus.SCHEDULED
                                },
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
            }
        }

        if (downgradedFromExact > 0) {
            presenter.postExactPermissionRevokedNotification(downgradedFromExact)
        }

        // REMOTE alarms: NEVER rearm or ring offline; defer to authoritative server reconcile.
        // Only invoke destructive offline disarm for actual system broadcasts (triggerAction != null)
        // or when exact-alarm permission has been revoked (!exactGranted). Ordinary UI ON_START
        // calls (triggerAction == null && exactGranted) must not disarm confirmed SYNCED alarms offline.
        if (triggerAction != null) {
            remoteLifecycleDelegate?.handleRemoteSystemReconciliationOffline(
                ownerUserId = activeUserId,
                triggerAction = triggerAction,
            )
        } else if (!exactGranted) {
            remoteLifecycleDelegate?.handleRemoteSystemReconciliationOffline(
                ownerUserId = activeUserId,
                triggerAction = RemoteAlarmLifecycleDelegate.ACTION_EXACT_ALARM_STATE_CHANGED,
            )
        }
    }
}

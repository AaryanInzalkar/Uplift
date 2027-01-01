package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.config.AlarmRequestExpiryPolicy
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.data.remote.dto.KnownAlarmResolutionDto
import com.uplift.app.data.remote.dto.ReconcileActiveAlarmDto
import com.uplift.app.data.remote.dto.ReconcilePendingResponseDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.model.InstanceServerSyncState
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmRingingPresenter
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

sealed interface RemoteReconcileOutcome {
    data class Success(val processedCount: Int, val enqueuedOutboxCount: Int) : RemoteReconcileOutcome
    data object SkippedUnauthenticated : RemoteReconcileOutcome
    data object SessionBindingBlocked : RemoteReconcileOutcome
    data object RetryableFailure : RemoteReconcileOutcome
    data object DeviceRevoked : RemoteReconcileOutcome
}

/**
 * Authoritative remote-alarm reconciliation engine calling `alarm-device-sync`
 * `action = "reconcile_pending"`.
 *
 * Guarantees:
 * - Network calls execute strictly OUTSIDE alarm locks and Room transactions.
 * - Failed/incomplete queries never mutate or cancel local state.
 * - Per-alarm application holds `withAlarmLock(alarmId)` + `AlarmTransactionRunner` and
 *   enforces monotonic `remoteStateVersion`, strict 4-state `trigger_evidence` handling,
 *   exact-only remote scheduling, and account/cleanup/generation/device fences.
 */
@Singleton
class RemoteAlarmReconciler @Inject constructor(
    private val localAlarmDao: LocalAlarmDao,
    private val outboxDao: RemoteAlarmOutboxDao,
    private val fcmDedupDao: FcmDeliveryDedupDao,
    private val transactionRunner: AlarmTransactionRunner,
    private val lockManager: RemoteAlarmStateLockManager,
    private val schedulerGate: RemoteAlarmSchedulerGate,
    private val lifecycleDelegate: RemoteAlarmLifecycleDelegate,
    private val alarmDeviceSyncApi: AlarmDeviceSyncApi,
    private val authRepository: AuthRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val deviceRepository: DeviceRepository,
    private val permissionChecker: AlarmPermissionChecker,
    private val presenter: AlarmRingingPresenter,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val outboxBuilder: RemoteAlarmOutboxBuilder,
    private val clock: Clock,
    private val appConfig: AppConfig,
) {

    suspend fun reconcileForCurrentUser(
        expectedOwnerUserId: String? = null,
    ): RemoteReconcileOutcome {
        if (accountTransitionBarrier.isCleanupPending()) {
            return RemoteReconcileOutcome.SkippedUnauthenticated
        }
        val normalizedExpectedOwner = expectedOwnerUserId?.let { raw ->
            val trimmed = raw.trim()
            if (!RemoteApiValidators.isValidUuid(trimmed)) {
                return RemoteReconcileOutcome.SkippedUnauthenticated
            }
            trimmed
        }
        val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return RemoteReconcileOutcome.SkippedUnauthenticated
        if (normalizedExpectedOwner != null && !userId.equals(normalizedExpectedOwner, ignoreCase = true)) {
            return RemoteReconcileOutcome.SkippedUnauthenticated
        }
        if (accountTransitionBarrier.lastActiveUserId()?.trim()?.equals(userId, ignoreCase = true) != true) {
            return RemoteReconcileOutcome.SkippedUnauthenticated
        }
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()
        if (deviceIdentityStore.getRevokedStateForUser(userId) != null) {
            return RemoteReconcileOutcome.DeviceRevoked
        }
        val deviceIdentity = deviceIdentityStore.getForUser(userId)
            ?: return RemoteReconcileOutcome.SkippedUnauthenticated
        var activeDeviceId = deviceIdentity.deviceId
        var sessionBindingAttempted = false

        val knownIds = localAlarmDao.getReconcilableRemoteAlarmIdsForUser(userId)
        val chunks = if (knownIds.isEmpty()) {
            listOf(emptyList())
        } else {
            knownIds.chunked(RemoteApiValidators.MAX_KNOWN_LOCAL_ALARM_IDS)
        }

        var totalProcessed = 0
        var enqueuedOutboxCount = 0
        var activeRingingAlarmId: String? = null
        var exactRevokedDisarmedCount = 0
        val pendingConfirmWindowChecks = mutableListOf<ConfirmationWindowSchedule>()
        val exactGranted = permissionChecker.canScheduleExactAlarms()

        for (chunk in chunks) {
            if (!isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
                return RemoteReconcileOutcome.SkippedUnauthenticated
            }

            // HTTP strictly outside any alarm lock or Room transaction.
            var apiResult = alarmDeviceSyncApi.reconcilePending(activeDeviceId, chunk)
            if (apiResult is AppResult.Failure && apiResult.error == AppError.DeviceSessionBindingRequired) {
                if (sessionBindingAttempted) {
                    return RemoteReconcileOutcome.SessionBindingBlocked
                }
                sessionBindingAttempted = true
                when (val bindResult = deviceRepository.attemptSingleSessionBinding(userId, activeDeviceId)) {
                    is AppResult.Success -> {
                        val boundDeviceId = bindResult.data.deviceId
                        if (!isFenceIntact(userId, expectedGeneration, boundDeviceId)) {
                            return RemoteReconcileOutcome.SkippedUnauthenticated
                        }
                        activeDeviceId = boundDeviceId
                        apiResult = alarmDeviceSyncApi.reconcilePending(activeDeviceId, chunk)
                        if (apiResult is AppResult.Failure && apiResult.error == AppError.DeviceSessionBindingRequired) {
                            return RemoteReconcileOutcome.SessionBindingBlocked
                        }
                    }
                    is AppResult.Failure -> {
                        if (bindResult.error == AppError.DeviceRevokedOrInvalid) {
                            handleDeviceRevoked(userId, expectedGeneration, activeDeviceId, knownIds)
                            return RemoteReconcileOutcome.DeviceRevoked
                        }
                        if (!isAccountSessionIntact(userId, expectedGeneration)) {
                            return RemoteReconcileOutcome.SkippedUnauthenticated
                        }
                        return if (isTransientError(bindResult.error)) {
                            RemoteReconcileOutcome.RetryableFailure
                        } else {
                            RemoteReconcileOutcome.SessionBindingBlocked
                        }
                    }
                }
            }
            val dto = when (apiResult) {
                is AppResult.Success -> apiResult.data
                is AppResult.Failure -> {
                    when (apiResult.error) {
                        AppError.DeviceRevokedOrInvalid -> {
                            handleDeviceRevoked(userId, expectedGeneration, activeDeviceId, knownIds)
                            return RemoteReconcileOutcome.DeviceRevoked
                        }
                        AppError.DeviceSessionBindingRequired ->
                            return RemoteReconcileOutcome.SessionBindingBlocked
                        AppError.FreshAuthRequired,
                        AppError.Unauthorized,
                        AppError.SessionExpired,
                        AppError.NotConfigured,
                        -> return RemoteReconcileOutcome.SkippedUnauthenticated
                        else ->
                            // Never treat failed/timed-out query as cancellation or absence.
                            return RemoteReconcileOutcome.RetryableFailure
                    }
                }
            }

            if (!isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
                return RemoteReconcileOutcome.SkippedUnauthenticated
            }

            val primaryUpdated = accountTransitionBarrier.withCleanAccountFence(userId, expectedGeneration) {
                if (authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true) {
                    return@withCleanAccountFence null
                }
                deviceIdentityStore.updatePrimaryStatus(userId, activeDeviceId, dto.isPrimaryAlarmDevice)
            }
            if (primaryUpdated == null) {
                return RemoteReconcileOutcome.SkippedUnauthenticated
            }
            val serverNow = runCatching { Instant.parse(dto.serverNow) }.getOrNull()
                ?: return RemoteReconcileOutcome.RetryableFailure
            val serverNowMs = serverNow.toEpochMilli()

            val activeById = dto.activeAlarms.associateBy { it.alarmId.trim().lowercase() }
            for (active in dto.activeAlarms) {
                if (!isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
                    return RemoteReconcileOutcome.SkippedUnauthenticated
                }
                val result = applyActiveAlarm(
                    ownerUserId = userId,
                    deviceId = activeDeviceId,
                    expectedGeneration = expectedGeneration,
                    dto = active,
                    isPrimaryDevice = dto.isPrimaryAlarmDevice,
                    serverNow = serverNow,
                    serverNowMs = serverNowMs,
                    exactGranted = exactGranted,
                )
                totalProcessed++
                enqueuedOutboxCount += result.enqueuedOutbox
                if (result.disarmedExactMissing) exactRevokedDisarmedCount++
                if (result.stoppedActiveOutput) {
                    activeRingingAlarmId = active.alarmId
                }
            }

            for (resolution in dto.knownAlarmResolutions) {
                if (!isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
                    return RemoteReconcileOutcome.SkippedUnauthenticated
                }
                val alarmKey = resolution.alarmId.trim().lowercase()
                // Active alarms already processed above; skip duplicate work for active resolution.
                if (resolution.resolution == "active" && alarmKey in activeById) {
                    continue
                }
                val result = applyResolution(
                    ownerUserId = userId,
                    deviceId = activeDeviceId,
                    expectedGeneration = expectedGeneration,
                    dto = resolution,
                    serverNowIso = dto.serverNow,
                    serverNowMs = serverNowMs,
                )
                totalProcessed++
                enqueuedOutboxCount += result.enqueuedOutbox
                result.confirmationWindowCheck?.let { pendingConfirmWindowChecks.add(it) }
                if (result.stoppedActiveOutput) {
                    activeRingingAlarmId = resolution.alarmId
                }
            }
        }

        if (activeRingingAlarmId != null) {
            presenter.stopForegroundService()
            presenter.cancelRingingAndFallbackNotifications()
        }

        if (exactRevokedDisarmedCount > 0 && isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
            presenter.postExactPermissionRevokedNotification(exactRevokedDisarmedCount)
        }

        if (isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
            lockManager.withAlarmLock("fcm_dedup_prune:$userId") {
                if (isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
                    fcmDedupDao.pruneExpired(clock.instant().toEpochMilli())
                }
            }
        }
        if (pendingConfirmWindowChecks.isNotEmpty() && isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
            for (check in pendingConfirmWindowChecks) {
                if (!isFenceIntact(userId, expectedGeneration, activeDeviceId)) break
                syncScheduler.enqueueConfirmationWindowCheckForUser(
                    ownerUserId = userId,
                    alarmId = check.alarmId,
                    deadlineEpochMs = check.deadlineEpochMs,
                    nowEpochMs = check.nowEpochMs,
                )
            }
        }
        if (enqueuedOutboxCount > 0 && isFenceIntact(userId, expectedGeneration, activeDeviceId)) {
            syncScheduler.enqueueOutboxFlushForUser(ownerUserId = userId)
        }
        return RemoteReconcileOutcome.Success(
            processedCount = totalProcessed,
            enqueuedOutboxCount = enqueuedOutboxCount,
        )
    }

    private suspend fun applyActiveAlarm(
        ownerUserId: String,
        deviceId: String,
        expectedGeneration: Long,
        dto: ReconcileActiveAlarmDto,
        isPrimaryDevice: Boolean,
        serverNow: Instant,
        serverNowMs: Long,
        exactGranted: Boolean,
    ): ApplyAlarmResult = lockManager.withAlarmLock(dto.alarmId.trim().lowercase()) { token ->
        if (!isFenceIntact(ownerUserId, expectedGeneration, deviceId)) {
            return@withAlarmLock ApplyAlarmResult()
        }
        val alarmId = dto.alarmId.trim().lowercase()
        val local = localAlarmDao.getAlarm(alarmId)?.toDomain()
        val incomingVersion = dto.stateVersion
        if (!RemoteApiValidators.isValidStateVersion(incomingVersion)) {
            return@withAlarmLock ApplyAlarmResult()
        }

        // Monotonic stateVersion guard (allow initial hydration when local == null or version == 0L).
        if (local != null && local.remoteStateVersion > 0L && incomingVersion < local.remoteStateVersion) {
            return@withAlarmLock ApplyAlarmResult()
        }

        val scheduledAt = runCatching { Instant.parse(dto.scheduledAt) }.getOrNull()
            ?: return@withAlarmLock ApplyAlarmResult()
        val scheduledAtMs = scheduledAt.toEpochMilli()
        val expiresAt = dto.requestExpiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val evidence = highestEvidence(alarmId)
        val nowMs = clock.instant().toEpochMilli()

        when (dto.status) {
            "pending_device" -> {
                if (!dto.assignedToThisDevice || !isPrimaryDevice) {
                    if (local != null && evidence != AlarmTriggerEvidence.ALERT_DISPATCHED) {
                        schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                local.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    serverStatus = dto.status,
                                    migrationState = dto.migrationState,
                                    remoteStateVersion = incomingVersion,
                                    requiresReconcileBeforeRing = true,
                                    lastReconciledAtEpochMs = serverNowMs,
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    return@withAlarmLock ApplyAlarmResult()
                }

                val schedulable = expiresAt != null && AlarmRequestExpiryPolicy.canDeviceStillSchedule(
                    now = serverNow,
                    scheduledAt = scheduledAt,
                    requestExpiresAt = expiresAt,
                    config = appConfig,
                )
                val baseAlarm = buildOrUpdateAlarm(
                    existing = local,
                    ownerUserId = ownerUserId,
                    dto = dto,
                    scheduledAt = scheduledAt,
                    expiresAtEpochMs = expiresAt?.toEpochMilli(),
                    nowMs = nowMs,
                    serverNowMs = serverNowMs,
                )

                if (!schedulable) {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                    transactionRunner.runInTransaction {
                        outboxDao.deleteByAlarmIdAndActions(
                            alarmId,
                            listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                        )
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                baseAlarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                    status = AlarmStatus.SCHEDULED,
                                    syncStatus = AlarmSyncStatus.PENDING_SYNC,
                                    requiresReconcileBeforeRing = true,
                                ),
                            ),
                        )
                    }
                    return@withAlarmLock ApplyAlarmResult()
                }

                if (!exactGranted) {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                    var enqueued = 0
                    transactionRunner.runInTransaction {
                        outboxDao.deleteByAlarmIdAndActions(
                            alarmId,
                            listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                        )
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                baseAlarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                    status = AlarmStatus.SCHEDULING_FAILED,
                                    syncStatus = AlarmSyncStatus.PENDING_SYNC,
                                    requiresReconcileBeforeRing = true,
                                ),
                            ),
                        )
                        outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                            alarmId,
                            listOf(RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name),
                        )
                        val outbox = outboxBuilder.reportSchedulingFailed(
                            ownerUserId = ownerUserId,
                            alarmId = alarmId,
                            deviceId = deviceId,
                            stateVersion = dto.stateVersion,
                            reason = SchedulingFailureReasonWire.EXACT_ALARM_DENIED,
                            nowEpochMs = nowMs,
                        )
                        if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                    }
                    return@withAlarmLock ApplyAlarmResult(enqueuedOutbox = enqueued)
                }

                // Provisionally arm exact slot while keeping PENDING_SYNC + requiresReconcileBeforeRing = true.
                val precision = schedulerGate.scheduleRemotePrimaryLocked(token, baseAlarm, scheduledAtMs)
                if (precision != SchedulingPrecision.EXACT) {
                    var enqueued = 0
                    transactionRunner.runInTransaction {
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                baseAlarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                    status = AlarmStatus.SCHEDULING_FAILED,
                                    syncStatus = AlarmSyncStatus.PENDING_SYNC,
                                    requiresReconcileBeforeRing = true,
                                ),
                            ),
                        )
                        outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                            alarmId,
                            listOf(RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name),
                        )
                        val outbox = outboxBuilder.reportSchedulingFailed(
                            ownerUserId = ownerUserId,
                            alarmId = alarmId,
                            deviceId = deviceId,
                            stateVersion = dto.stateVersion,
                            reason = SchedulingFailureReasonWire.EXACT_ALARM_DENIED,
                            nowEpochMs = nowMs,
                        )
                        if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                    }
                    return@withAlarmLock ApplyAlarmResult(enqueuedOutbox = enqueued)
                }

                var enqueued = 0
                transactionRunner.runInTransaction {
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            baseAlarm.copy(
                                enabled = true,
                                nextTriggerAtEpochMs = scheduledAtMs,
                                schedulingPrecision = SchedulingPrecision.EXACT,
                                status = AlarmStatus.SCHEDULED,
                                syncStatus = AlarmSyncStatus.PENDING_SYNC,
                                scheduledDeviceId = deviceId,
                                requiresReconcileBeforeRing = true,
                            ),
                        ),
                    )
                    outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                        alarmId,
                        listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                    )
                    val outbox = outboxBuilder.confirmScheduled(
                        ownerUserId = ownerUserId,
                        alarmId = alarmId,
                        deviceId = deviceId,
                        stateVersion = dto.stateVersion,
                        nowEpochMs = nowMs,
                    )
                    if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                }
                ApplyAlarmResult(enqueuedOutbox = enqueued)
            }

            "scheduled" -> {
                val baseAlarm = buildOrUpdateAlarm(
                    existing = local,
                    ownerUserId = ownerUserId,
                    dto = dto,
                    scheduledAt = scheduledAt,
                    expiresAtEpochMs = expiresAt?.toEpochMilli(),
                    nowMs = nowMs,
                    serverNowMs = serverNowMs,
                )

                // Old-device two-phase migration release.
                if (dto.migrationState == "awaiting_old_cancel" && dto.assignedToThisDevice) {
                    return@withAlarmLock when (evidence) {
                        AlarmTriggerEvidence.ALERT_DISPATCHED -> ApplyAlarmResult() // Keep triggered evidence!
                        AlarmTriggerEvidence.ALERT_STARTING -> {
                            schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                            val ringing = hasRingingInstance(alarmId)
                            transactionRunner.runInTransaction {
                                cancelNonDispatchedRingingInstances(alarmId, nowMs)
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        baseAlarm.copy(
                                            enabled = false,
                                            nextTriggerAtEpochMs = null,
                                            requiresReconcileBeforeRing = true,
                                        ),
                                    ),
                                )
                            }
                            ApplyAlarmResult(stoppedActiveOutput = ringing)
                        }
                        AlarmTriggerEvidence.NONE,
                        AlarmTriggerEvidence.TRIGGER_ACCEPTED,
                        -> {
                            schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                            val ringing = hasRingingInstance(alarmId)
                            var enqueued = 0
                            transactionRunner.runInTransaction {
                                cancelNonDispatchedRingingInstances(alarmId, nowMs)
                                outboxDao.deleteByAlarmIdAndActions(
                                    alarmId,
                                    listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                                )
                                outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                                    alarmId,
                                    listOf(RemoteOutboxActionType.CONFIRM_MIGRATION_RELEASE.name),
                                )
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        baseAlarm.copy(
                                            enabled = false,
                                            nextTriggerAtEpochMs = null,
                                            migrationState = "awaiting_old_cancel",
                                            requiresReconcileBeforeRing = true,
                                        ),
                                    ),
                                )
                                val outbox = outboxBuilder.confirmMigrationRelease(
                                    ownerUserId = ownerUserId,
                                    alarmId = alarmId,
                                    deviceId = deviceId,
                                    stateVersion = dto.stateVersion,
                                    nowEpochMs = nowMs,
                                )
                                if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                            }
                            ApplyAlarmResult(
                                enqueuedOutbox = enqueued,
                                stoppedActiveOutput = ringing,
                            )
                        }
                    }
                }

                // Already triggered or trigger acceptance/start in progress: update metadata ONLY; do NOT rearm or retrigger.
                if (
                    local?.primaryTriggeredAtEpochMs != null ||
                    evidence != AlarmTriggerEvidence.NONE ||
                    hasRingingInstance(alarmId)
                ) {
                    if (local != null) {
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                local.copy(
                                    remoteStateVersion = incomingVersion,
                                    serverStatus = dto.status,
                                    migrationState = dto.migrationState,
                                    lastReconciledAtEpochMs = serverNowMs,
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    return@withAlarmLock ApplyAlarmResult()
                }

                if (!dto.assignedToThisDevice || !isPrimaryDevice) {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            baseAlarm.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                requiresReconcileBeforeRing = true,
                            ),
                        ),
                    )
                    return@withAlarmLock ApplyAlarmResult()
                }

                // Exact-alarm permission missing on an already-scheduled alarm:
                // NEVER call report_scheduling_failed! Disarm, notify, and wait for restore or post-grace expiry.
                if (!exactGranted) {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            baseAlarm.copy(
                                enabled = true,
                                schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                                serverStatus = "scheduled",
                                syncStatus = AlarmSyncStatus.SYNCED,
                                scheduledDeviceId = deviceId,
                                requiresReconcileBeforeRing = true,
                            ),
                        ),
                    )
                    return@withAlarmLock ApplyAlarmResult(disarmedExactMissing = true)
                }

                if (scheduledAtMs > serverNowMs) {
                    val precision = schedulerGate.scheduleRemotePrimaryLocked(token, baseAlarm, scheduledAtMs)
                    val armed = baseAlarm.copy(
                        enabled = precision == SchedulingPrecision.EXACT,
                        nextTriggerAtEpochMs = if (precision == SchedulingPrecision.EXACT) scheduledAtMs else null,
                        schedulingPrecision = precision,
                        status = if (precision == SchedulingPrecision.EXACT) {
                            AlarmStatus.SCHEDULED
                        } else {
                            AlarmStatus.SCHEDULING_FAILED
                        },
                        syncStatus = AlarmSyncStatus.SYNCED,
                        serverStatus = "scheduled",
                        scheduledDeviceId = deviceId,
                        requiresReconcileBeforeRing = precision != SchedulingPrecision.EXACT,
                    )
                    localAlarmDao.upsertAlarm(LocalAlarmEntity.fromDomain(armed))
                    ApplyAlarmResult()
                } else if (serverNowMs <= scheduledAtMs + GRACE_WINDOW_MS) {
                    // Authoritatively scheduled within 15-minute grace window: commit SYNCED and trigger Phase 1 now.
                    val synced = baseAlarm.copy(
                        enabled = true,
                        nextTriggerAtEpochMs = scheduledAtMs,
                        schedulingPrecision = SchedulingPrecision.EXACT,
                        status = AlarmStatus.SCHEDULED,
                        syncStatus = AlarmSyncStatus.SYNCED,
                        serverStatus = "scheduled",
                        scheduledDeviceId = deviceId,
                        requiresReconcileBeforeRing = false,
                    )
                    localAlarmDao.upsertAlarm(LocalAlarmEntity.fromDomain(synced))
                    val triggerResult = lifecycleDelegate.handleRemoteTriggerLockedDeferred(
                        token = token,
                        alarmId = alarmId,
                        kind = AlarmInstanceKind.PRIMARY,
                        priorSnoozeCount = 0,
                    )
                    ApplyAlarmResult(enqueuedOutbox = if (triggerResult.enqueuedOutbox) 1 else 0)
                } else {
                    // Past grace window without local dispatch; wait for server expiry refinement.
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, baseAlarm.alarmRequestCode)
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            baseAlarm.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                requiresReconcileBeforeRing = true,
                            ),
                        ),
                    )
                    ApplyAlarmResult()
                }
            }

            "cancel_requested" -> {
                if (local == null) {
                    // No local entry exists: still acknowledge cancel_requested so server seals cancelled/expired.
                    val inserted = transactionRunner.runInTransaction {
                        outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                            alarmId,
                            listOf(RemoteOutboxActionType.CONFIRM_CANCELLED.name),
                        )
                        val outbox = outboxBuilder.confirmCancelled(
                            ownerUserId = ownerUserId,
                            alarmId = alarmId,
                            deviceId = deviceId,
                            stateVersion = dto.stateVersion,
                            nowEpochMs = nowMs,
                        )
                        if (outboxDao.insertIgnore(outbox) != -1L) 1 else 0
                    }
                    return@withAlarmLock ApplyAlarmResult(enqueuedOutbox = inserted)
                }

                when (evidence) {
                    AlarmTriggerEvidence.ALERT_DISPATCHED -> {
                        // Preserve triggered lifecycle event; NEVER confirm cancellation!
                        ApplyAlarmResult()
                    }
                    AlarmTriggerEvidence.ALERT_STARTING -> {
                        // Ambiguous mid-start state: disarm output, preserve ALERT_STARTING,
                        // withhold BOTH confirm_cancelled AND report_triggered.
                        schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                        val ringing = hasRingingInstance(alarmId)
                        transactionRunner.runInTransaction {
                            cancelNonDispatchedRingingInstances(alarmId, nowMs)
                            outboxDao.deleteByAlarmIdAndActions(
                                alarmId,
                                listOf(RemoteOutboxActionType.CONFIRM_SCHEDULED.name),
                            )
                            localAlarmDao.upsertAlarm(
                                LocalAlarmEntity.fromDomain(
                                    local.copy(
                                        enabled = false,
                                        nextTriggerAtEpochMs = null,
                                        serverStatus = "cancel_requested",
                                        cancelReason = dto.cancelReason,
                                        remoteStateVersion = incomingVersion,
                                        requiresReconcileBeforeRing = true,
                                        lastReconciledAtEpochMs = serverNowMs,
                                        updatedAtEpochMs = nowMs,
                                    ),
                                ),
                            )
                        }
                        ApplyAlarmResult(stoppedActiveOutput = ringing)
                    }
                    AlarmTriggerEvidence.NONE,
                    AlarmTriggerEvidence.TRIGGER_ACCEPTED,
                    -> {
                        schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                        val ringing = hasRingingInstance(alarmId)
                        var enqueued = 0
                        transactionRunner.runInTransaction {
                            cancelNonDispatchedRingingInstances(alarmId, nowMs)
                            outboxDao.deleteByAlarmIdAndActions(
                                alarmId,
                                listOf(
                                    RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
                                    RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name,
                                ),
                            )
                            outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                                alarmId,
                                listOf(RemoteOutboxActionType.CONFIRM_CANCELLED.name),
                            )
                            // Keep serverStatus = "cancel_requested" (NOT CANCELLED until confirmed!).
                            localAlarmDao.upsertAlarm(
                                LocalAlarmEntity.fromDomain(
                                    local.copy(
                                        enabled = false,
                                        nextTriggerAtEpochMs = null,
                                        serverStatus = "cancel_requested",
                                        cancelReason = dto.cancelReason,
                                        remoteStateVersion = incomingVersion,
                                        requiresReconcileBeforeRing = true,
                                        lastReconciledAtEpochMs = serverNowMs,
                                        updatedAtEpochMs = nowMs,
                                    ),
                                ),
                            )
                            val outbox = outboxBuilder.confirmCancelled(
                                ownerUserId = ownerUserId,
                                alarmId = alarmId,
                                deviceId = deviceId,
                                stateVersion = dto.stateVersion,
                                nowEpochMs = nowMs,
                            )
                            if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                        }
                        ApplyAlarmResult(enqueuedOutbox = enqueued, stoppedActiveOutput = ringing)
                    }
                }
            }

            else -> ApplyAlarmResult()
        }
    }

    private suspend fun applyResolution(
        ownerUserId: String,
        deviceId: String,
        expectedGeneration: Long,
        dto: KnownAlarmResolutionDto,
        serverNowIso: String,
        serverNowMs: Long,
    ): ApplyAlarmResult = lockManager.withAlarmLock(dto.alarmId.trim().lowercase()) { token ->
        if (!isFenceIntact(ownerUserId, expectedGeneration, deviceId)) {
            return@withAlarmLock ApplyAlarmResult()
        }
        val alarmId = dto.alarmId.trim().lowercase()
        val local = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock ApplyAlarmResult()
        val incomingVersion = dto.stateVersion
        if (dto.resolution != "not_found") {
            if (!RemoteApiValidators.isValidStateVersion(incomingVersion)) {
                return@withAlarmLock ApplyAlarmResult()
            }
            if (local.remoteStateVersion > 0L && incomingVersion < local.remoteStateVersion) {
                return@withAlarmLock ApplyAlarmResult()
            }
        }

        val evidence = highestEvidence(alarmId)
        val nowMs = clock.instant().toEpochMilli()

        when (dto.resolution) {
            "not_found", "reassigned_to_other_device" -> {
                if (evidence == AlarmTriggerEvidence.ALERT_DISPATCHED) {
                    // Preserve local triggered history; drop unauthorized scheduling/cancel rows.
                    outboxDao.deleteByAlarmIdAndActions(
                        alarmId,
                        listOf(
                            RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
                            RemoteOutboxActionType.CONFIRM_CANCELLED.name,
                        ),
                    )
                    return@withAlarmLock ApplyAlarmResult()
                }
                schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                val ringing = hasRingingInstance(alarmId)
                transactionRunner.runInTransaction {
                    cancelNonDispatchedRingingInstances(alarmId, nowMs)
                    outboxDao.deleteByAlarmIdAndActions(
                        alarmId,
                        listOf(
                            RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
                            RemoteOutboxActionType.CONFIRM_CANCELLED.name,
                            RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name,
                        ),
                    )
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            local.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                status = AlarmStatus.CANCELLED,
                                serverStatus = dto.status ?: local.serverStatus,
                                syncStatus = AlarmSyncStatus.SYNCED,
                                requiresReconcileBeforeRing = true,
                                remoteStateVersion = if (incomingVersion > 0L) incomingVersion else local.remoteStateVersion,
                                lastReconciledAtEpochMs = serverNowMs,
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
                ApplyAlarmResult(stoppedActiveOutput = ringing)
            }

            "terminal" -> {
                val status = dto.status ?: return@withAlarmLock ApplyAlarmResult()
                // Special case 1: expired(unconfirmed_past_scheduled_time) -> refine or flush 24h offline lifecycle.
                if (status == "expired" && dto.expiryOutcome == "unconfirmed_past_scheduled_time") {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                    val scheduledAtMs = local.serverScheduledAtEpochMs ?: local.nextTriggerAtEpochMs
                    var enqueued = 0
                    var windowOutcome = WindowCheckOutcome()
                    transactionRunner.runInTransaction {
                        cancelNonDispatchedRingingInstances(alarmId, nowMs)
                        outboxDao.deleteByAlarmIdAndActions(
                            alarmId,
                            listOf(
                                RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
                                RemoteOutboxActionType.CONFIRM_CANCELLED.name,
                            ),
                        )
                        val keepLocalConfirmed = hasConfirmedInstance(alarmId)
                        val preservedStatus = when {
                            keepLocalConfirmed -> AlarmStatus.COMPLETED
                            evidence == AlarmTriggerEvidence.ALERT_DISPATCHED -> AlarmStatus.UNCONFIRMED
                            else -> AlarmStatus.MISSED
                        }
                        val updatedAlarm = local.copy(
                            enabled = false,
                            nextTriggerAtEpochMs = null,
                            status = preservedStatus,
                            serverStatus = status,
                            syncStatus = AlarmSyncStatus.SYNCED,
                            requiresReconcileBeforeRing = false,
                            remoteStateVersion = incomingVersion,
                            lastReconciledAtEpochMs = serverNowMs,
                            updatedAtEpochMs = nowMs,
                        )
                        localAlarmDao.upsertAlarm(LocalAlarmEntity.fromDomain(updatedAlarm))
                        if (
                            evidence in setOf(AlarmTriggerEvidence.NONE, AlarmTriggerEvidence.TRIGGER_ACCEPTED) &&
                            dto.assignedToThisDevice &&
                            dto.cancelReason == null &&
                            scheduledAtMs != null &&
                            serverNowMs > scheduledAtMs + GRACE_WINDOW_MS &&
                            serverNowMs <= scheduledAtMs + TWENTY_FOUR_HOURS_MS
                        ) {
                            val outbox = outboxBuilder.reportMissed(
                                ownerUserId = ownerUserId,
                                alarmId = alarmId,
                                deviceId = deviceId,
                                reportedAtIso = serverNowIso,
                                nowEpochMs = nowMs,
                            )
                            if (outboxDao.insertIgnore(outbox) != -1L) enqueued = 1
                        }
                        if (evidence == AlarmTriggerEvidence.ALERT_DISPATCHED) {
                            windowOutcome = maybeEnqueueExpiredConfirmationWindowLocked(
                                alarm = updatedAlarm,
                                ownerUserId = ownerUserId,
                                deviceId = deviceId,
                                nowMs = nowMs,
                                serverNowMs = serverNowMs,
                            )
                            enqueued += windowOutcome.enqueuedOutbox
                        }
                    }
                    val confirmCheck = windowOutcome.rescheduleDeadlineMs?.let { deadline ->
                        ConfirmationWindowSchedule(
                            alarmId = alarmId,
                            deadlineEpochMs = deadline,
                            nowEpochMs = windowOutcome.rescheduleNowMs ?: nowMs,
                        )
                    }
                    return@withAlarmLock ApplyAlarmResult(
                        enqueuedOutbox = enqueued,
                        confirmationWindowCheck = confirmCheck,
                    )
                }

                // Special case 2: server still `triggered` -> reconcile-first delayed confirmation-window check.
                if (status == "triggered") {
                    val updatedAlarm = local.copy(
                        serverStatus = status,
                        remoteStateVersion = incomingVersion,
                        lastReconciledAtEpochMs = serverNowMs,
                        updatedAtEpochMs = nowMs,
                    )
                    var windowOutcome = WindowCheckOutcome()
                    transactionRunner.runInTransaction {
                        localAlarmDao.upsertAlarm(LocalAlarmEntity.fromDomain(updatedAlarm))
                        windowOutcome = maybeEnqueueExpiredConfirmationWindowLocked(
                            alarm = updatedAlarm,
                            ownerUserId = ownerUserId,
                            deviceId = deviceId,
                            nowMs = nowMs,
                            serverNowMs = serverNowMs,
                        )
                    }
                    val confirmCheck = windowOutcome.rescheduleDeadlineMs?.let { deadline ->
                        ConfirmationWindowSchedule(
                            alarmId = alarmId,
                            deadlineEpochMs = deadline,
                            nowEpochMs = windowOutcome.rescheduleNowMs ?: nowMs,
                        )
                    }
                    return@withAlarmLock ApplyAlarmResult(
                        enqueuedOutbox = windowOutcome.enqueuedOutbox,
                        confirmationWindowCheck = confirmCheck,
                    )
                }

                // All other terminal server statuses.
                schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, local.alarmRequestCode)
                val ringing = hasRingingInstance(alarmId)
                val keepConfirmed = hasConfirmedInstance(alarmId)
                val mappedStatus = when {
                    keepConfirmed -> AlarmStatus.COMPLETED
                    status == "completed" -> AlarmStatus.COMPLETED
                    status == "cancelled" -> AlarmStatus.CANCELLED
                    status == "unconfirmed" -> AlarmStatus.UNCONFIRMED
                    status == "scheduling_failed" -> AlarmStatus.SCHEDULING_FAILED
                    status == "expired" -> AlarmStatus.MISSED
                    status == "rejected" -> AlarmStatus.CANCELLED
                    else -> local.status
                }
                transactionRunner.runInTransaction {
                    cancelNonDispatchedRingingInstances(alarmId, nowMs)
                    outboxDao.deleteByAlarmIdAndActions(
                        alarmId,
                        listOf(
                            RemoteOutboxActionType.CONFIRM_SCHEDULED.name,
                            RemoteOutboxActionType.CONFIRM_CANCELLED.name,
                            RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name,
                        ),
                    )
                    if (keepConfirmed && status != "completed") {
                        val hasQueuedConfirm = hasPendingOrInFlightConfirmWakeup(alarmId)
                        if (!(hasQueuedConfirm && status in setOf("unconfirmed", "expired"))) {
                            val primary = localAlarmDao.getLatestPrimaryInstance(alarmId)?.toDomain()
                            if (primary != null && primary.serverSyncState != InstanceServerSyncState.SYNCED) {
                                localAlarmDao.upsertInstance(
                                    AlarmInstanceEntity.fromDomain(
                                        primary.copy(serverSyncState = InstanceServerSyncState.REJECTED_WINDOW_CLOSED),
                                    ),
                                )
                            }
                        }
                    }
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            local.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                status = mappedStatus,
                                serverStatus = status,
                                cancelReason = dto.cancelReason ?: local.cancelReason,
                                syncStatus = AlarmSyncStatus.SYNCED,
                                requiresReconcileBeforeRing = false,
                                remoteStateVersion = incomingVersion,
                                lastReconciledAtEpochMs = serverNowMs,
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
                ApplyAlarmResult(stoppedActiveOutput = ringing)
            }

            else -> ApplyAlarmResult()
        }
    }

    /**
     * Reconcile-first confirmation-window expiry check (called inside `transactionRunner.runInTransaction`):
     * Only enqueues `REPORT_UNCONFIRMED(window_expired_local)` when:
     * - Alarm is NOT completed.
     * - No instance is `CONFIRMED`.
     * - No `CONFIRM_WAKEUP` outbox item is `PENDING`/`IN_FLIGHT`.
     * - Latest instance is NOT `RINGING` or `SNOOZED`.
     * - Latest instance is `UNCONFIRMED` with `USER_STOPPED` or `SUPERSEDED`.
     * - `maxOf(nowMs, serverNowMs) >= primaryTriggeredAtEpochMs + 15m`; otherwise signals a
     *   strictly positive reschedule delay so early firings never drop silently.
     */
    private suspend fun maybeEnqueueExpiredConfirmationWindowLocked(
        alarm: LocalAlarm,
        ownerUserId: String,
        deviceId: String,
        nowMs: Long,
        serverNowMs: Long,
    ): WindowCheckOutcome {
        if (alarm.status == AlarmStatus.COMPLETED) return WindowCheckOutcome()
        val primaryTriggeredAt = alarm.primaryTriggeredAtEpochMs ?: return WindowCheckOutcome()
        val deadlineMs = primaryTriggeredAt + appConfig.wakeUpConfirmationWindowMinutes * 60_000L

        val instances = localAlarmDao.getInstancesForAlarm(alarm.id).map { it.toDomain() }
        if (instances.any { it.state == AlarmInstanceState.CONFIRMED }) return WindowCheckOutcome()
        val latest = instances.firstOrNull() ?: return WindowCheckOutcome()
        if (latest.state == AlarmInstanceState.RINGING || latest.state == AlarmInstanceState.SNOOZED) {
            return WindowCheckOutcome()
        }
        if (latest.state != AlarmInstanceState.UNCONFIRMED ||
            latest.resolutionReason !in setOf(AlarmResolutionReason.USER_STOPPED, AlarmResolutionReason.SUPERSEDED)
        ) {
            return WindowCheckOutcome()
        }

        if (hasPendingOrInFlightConfirmWakeup(alarm.id)) return WindowCheckOutcome()

        val effectiveNow = maxOf(nowMs, serverNowMs)
        if (effectiveNow < deadlineMs) {
            return WindowCheckOutcome(
                rescheduleDeadlineMs = deadlineMs,
                rescheduleNowMs = effectiveNow,
            )
        }

        val outbox = outboxBuilder.reportUnconfirmed(
            ownerUserId = ownerUserId,
            alarmId = alarm.id,
            deviceId = deviceId,
            primaryTriggeredAtEpochMs = primaryTriggeredAt,
            reason = UnconfirmedReasonWire.WINDOW_EXPIRED_LOCAL,
            nowEpochMs = nowMs,
        )
        return WindowCheckOutcome(
            enqueuedOutbox = if (outboxDao.insertIgnore(outbox) != -1L) 1 else 0,
        )
    }

    private suspend fun cancelNonDispatchedRingingInstances(
        alarmId: String,
        nowMs: Long,
    ) {
        val instances = localAlarmDao.getInstancesForAlarm(alarmId).map { it.toDomain() }
        for (inst in instances) {
            if (inst.state == AlarmInstanceState.RINGING &&
                inst.triggerEvidence != AlarmTriggerEvidence.ALERT_DISPATCHED
            ) {
                localAlarmDao.upsertInstance(
                    AlarmInstanceEntity.fromDomain(
                        inst.copy(
                            state = AlarmInstanceState.CANCELLED,
                            resolutionReason = AlarmResolutionReason.CANCELLED,
                            stoppedAtEpochMs = inst.stoppedAtEpochMs ?: nowMs,
                            confirmationDeadlineEpochMs = null,
                            autoSilenceAtEpochMs = null,
                        ),
                    ),
                )
            }
        }
    }

    private suspend fun hasPendingOrInFlightConfirmWakeup(alarmId: String): Boolean =
        outboxDao.getByAlarmId(alarmId).any {
            it.actionType == RemoteOutboxActionType.CONFIRM_WAKEUP.name &&
                (it.status == RemoteOutboxStatus.PENDING.name || it.status == RemoteOutboxStatus.IN_FLIGHT.name)
        }

    private suspend fun buildOrUpdateAlarm(
        existing: LocalAlarm?,
        ownerUserId: String,
        dto: ReconcileActiveAlarmDto,
        scheduledAt: Instant,
        expiresAtEpochMs: Long?,
        nowMs: Long,
        serverNowMs: Long,
    ): LocalAlarm {
        val zoneId = runCatching { ZoneId.of(dto.timezoneId) }.getOrDefault(ZoneId.systemDefault())
        val zoned = scheduledAt.atZone(zoneId)
        val confirmMethod = when (dto.confirmationMethod) {
            "one_tap" -> ConfirmationMethod.ONE_TAP
            else -> ConfirmationMethod.MATHS
        }
        val requestCode = existing?.alarmRequestCode ?: localAlarmDao.nextRequestCode()
        return LocalAlarm(
            id = dto.alarmId.trim().lowercase(),
            ownerUserId = ownerUserId,
            alarmRequestCode = requestCode,
            alarmType = AlarmType.REMOTE,
            circleId = dto.circleId,
            senderDisplayName = dto.senderDisplayName,
            label = dto.label,
            hour = zoned.hour,
            minute = zoned.minute,
            scheduledDateIso = zoned.toLocalDate().toString(),
            repeatDaysMask = 0,
            timezoneId = zoneId.id,
            nextTriggerAtEpochMs = existing?.nextTriggerAtEpochMs,
            enabled = existing?.enabled ?: false,
            confirmationMethod = confirmMethod,
            snoozeEnabled = true,
            snoozeDurationMinutes = appConfig.defaultSnoozeDurationMinutes,
            maxSnoozeCount = appConfig.defaultMaxSnoozeCount,
            followUpEnabled = dto.followUpEnabled,
            followUpDelayMinutes = dto.followUpDelayMinutes,
            vibrateEnabled = true,
            schedulingPrecision = existing?.schedulingPrecision ?: SchedulingPrecision.UNSCHEDULED,
            status = existing?.status ?: AlarmStatus.SCHEDULED,
            syncStatus = existing?.syncStatus ?: AlarmSyncStatus.PENDING_SYNC,
            createdAtEpochMs = existing?.createdAtEpochMs ?: nowMs,
            updatedAtEpochMs = nowMs,
            requestedByUserId = dto.requestedByUserId,
            remoteStateVersion = dto.stateVersion,
            serverStatus = dto.status,
            migrationState = dto.migrationState,
            scheduledDeviceId = existing?.scheduledDeviceId,
            requestExpiresAtEpochMs = expiresAtEpochMs,
            serverScheduledAtEpochMs = scheduledAt.toEpochMilli(),
            primaryTriggeredAtEpochMs = existing?.primaryTriggeredAtEpochMs,
            requiresReconcileBeforeRing = existing?.requiresReconcileBeforeRing ?: true,
            lastReconciledAtEpochMs = serverNowMs,
            cancelReason = dto.cancelReason,
        )
    }

    private suspend fun handleDeviceRevoked(
        userId: String,
        expectedGeneration: Long,
        deviceId: String,
        knownAlarmIds: List<String>,
    ) {
        val nowMs = clock.instant().toEpochMilli()
        for (alarmId in knownAlarmIds) {
            lockManager.withAlarmLock(alarmId) { token ->
                if (!isRevokedCleanupFenceIntact(userId, expectedGeneration, deviceId)) return@withAlarmLock
                val alarm = localAlarmDao.getAlarm(alarmId)?.toDomain() ?: return@withAlarmLock
                if (alarm.primaryTriggeredAtEpochMs == null) {
                    schedulerGate.cancelAllRemoteSlotsLocked(token, alarmId, alarm.alarmRequestCode)
                    localAlarmDao.upsertAlarm(
                        LocalAlarmEntity.fromDomain(
                            alarm.copy(
                                enabled = false,
                                nextTriggerAtEpochMs = null,
                                requiresReconcileBeforeRing = true,
                                updatedAtEpochMs = nowMs,
                            ),
                        ),
                    )
                }
            }
        }
        if (!isRevokedCleanupFenceIntact(userId, expectedGeneration, deviceId)) return
        // Preserve revoked device identity and fail closed; NEVER re-register with a tainted session.
        deviceRepository.handleDeviceRevokedOrInvalid(userId, deviceId)
    }

    private suspend fun highestEvidence(alarmId: String): AlarmTriggerEvidence =
        localAlarmDao.getInstancesForAlarm(alarmId)
            .map { it.toDomain().triggerEvidence }
            .maxByOrNull { it.ordinal }
            ?: AlarmTriggerEvidence.NONE

    private suspend fun hasRingingInstance(alarmId: String): Boolean =
        localAlarmDao.getInstancesForAlarm(alarmId).any {
            it.state == AlarmInstanceState.RINGING.name
        }

    private suspend fun hasConfirmedInstance(alarmId: String): Boolean =
        localAlarmDao.getInstancesForAlarm(alarmId).any {
            it.state == AlarmInstanceState.CONFIRMED.name
        }

    private fun isFenceIntact(
        userId: String,
        expectedGeneration: Long,
        expectedDeviceId: String,
    ): Boolean {
        if (!isAccountSessionIntact(userId, expectedGeneration)) return false
        return deviceIdentityStore.getForUser(userId)?.deviceId
            ?.equals(expectedDeviceId, ignoreCase = true) == true
    }

    private fun isRevokedCleanupFenceIntact(
        userId: String,
        expectedGeneration: Long,
        expectedDeviceId: String,
    ): Boolean {
        if (!isAccountSessionIntact(userId, expectedGeneration)) return false
        val activeId = deviceIdentityStore.getForUser(userId)?.deviceId
        if (activeId != null) return activeId.equals(expectedDeviceId, ignoreCase = true)
        val revokedId = deviceIdentityStore.getRevokedStateForUser(userId)?.revokedDeviceId
        return revokedId != null && revokedId.equals(expectedDeviceId, ignoreCase = true)
    }

    private fun isAccountSessionIntact(
        userId: String,
        expectedGeneration: Long,
    ): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        if (accountTransitionBarrier.currentTransitionGeneration() != expectedGeneration) return false
        if (authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true) return false
        return accountTransitionBarrier.lastActiveUserId()?.trim()?.equals(userId, ignoreCase = true) == true
    }

    private fun isTransientError(error: AppError): Boolean =
        error == AppError.NetworkUnavailable ||
            error == AppError.Timeout ||
            error == AppError.RateLimited ||
            error is AppError.Unknown

    private data class ConfirmationWindowSchedule(
        val alarmId: String,
        val deadlineEpochMs: Long,
        val nowEpochMs: Long,
    )

    private data class ApplyAlarmResult(
        val enqueuedOutbox: Int = 0,
        val stoppedActiveOutput: Boolean = false,
        val disarmedExactMissing: Boolean = false,
        val confirmationWindowCheck: ConfirmationWindowSchedule? = null,
    )

    private data class WindowCheckOutcome(
        val enqueuedOutbox: Int = 0,
        val rescheduleDeadlineMs: Long? = null,
        val rescheduleNowMs: Long? = null,
    )

    companion object {
        private const val GRACE_WINDOW_MS = 15L * 60_000L
        private const val TWENTY_FOUR_HOURS_MS = 24L * 60L * 60_000L
    }
}

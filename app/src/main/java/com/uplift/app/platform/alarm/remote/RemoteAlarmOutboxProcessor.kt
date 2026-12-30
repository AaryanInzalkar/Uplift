package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.db.entity.RemoteAlarmOutboxEntity
import com.uplift.app.data.local.db.entity.RemoteOutboxActionType
import com.uplift.app.data.local.db.entity.RemoteOutboxStatus
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.data.remote.dto.ConfirmCancelledRequestDto
import com.uplift.app.data.remote.dto.ConfirmMigrationReleaseRequestDto
import com.uplift.app.data.remote.dto.ConfirmScheduledRequestDto
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.ReportMissedRequestDto
import com.uplift.app.data.remote.dto.ReportSchedulingFailedRequestDto
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmSyncStatus
import com.uplift.app.domain.model.AlarmTriggerEvidence
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.InstanceServerSyncState
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.RemoteAlarmSchedulerGate
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.Clock
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

data class OutboxFlushSummary(
    val succeeded: Int = 0,
    val failedTransient: Int = 0,
    val failedPermanent: Int = 0,
    val pausedAuth: Boolean = false,
    val requiresFollowUpReconcile: Boolean = false,
)

/**
 * Durable outbox execution engine for remote-alarm acknowledgements and lifecycle events.
 *
 * Guarantees:
 * - Orphaned `IN_FLIGHT` rows are reclaimed to `PENDING` on startup.
 * - Stored `payload_json` is sent verbatim across retries (frozen timestamps).
 * - HTTP calls ALWAYS execute outside `withAlarmLock` and outside `AlarmTransactionRunner`.
 * - Every post-HTTP apply re-validates account, cleanup barrier, transition generation,
 *   and device identity before mutating Room or AlarmManager.
 * - `confirm_scheduled` success (`outcome == "scheduled"`) NEVER flips local state to `SYNCED`;
 *   it preserves `PENDING_SYNC` + `requiresReconcileBeforeRing = true` and requests a fresh reconcile.
 */
@Singleton
class RemoteAlarmOutboxProcessor @Inject constructor(
    private val outboxDao: RemoteAlarmOutboxDao,
    private val localAlarmDao: LocalAlarmDao,
    private val transactionRunner: AlarmTransactionRunner,
    private val lockManager: RemoteAlarmStateLockManager,
    private val schedulerGate: RemoteAlarmSchedulerGate,
    private val alarmDeviceSyncApi: AlarmDeviceSyncApi,
    private val authRepository: AuthRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val deviceRepository: DeviceRepository,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val outboxBuilder: RemoteAlarmOutboxBuilder,
    @Named("edgeApiJson") private val json: Json,
    private val clock: Clock,
) {

    private val flushMutex = Mutex()

    suspend fun flushDueItems(
        expectedOwnerUserId: String? = null,
    ): OutboxFlushSummary {
        var delayedSchedule: Triple<String, Long, Pair<Long, String>>? = null
        val summary = flushMutex.withLock {
            if (accountTransitionBarrier.isCleanupPending()) return@withLock OutboxFlushSummary(pausedAuth = true)
            val normalizedExpectedOwner = expectedOwnerUserId?.let { raw ->
                val trimmed = raw.trim()
                if (!RemoteApiValidators.isValidUuid(trimmed)) {
                    return@withLock OutboxFlushSummary(pausedAuth = true)
                }
                trimmed
            }
            val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withLock OutboxFlushSummary(pausedAuth = true)
            if (normalizedExpectedOwner != null && !userId.equals(normalizedExpectedOwner, ignoreCase = true)) {
                return@withLock OutboxFlushSummary(pausedAuth = true)
            }
            if (accountTransitionBarrier.lastActiveUserId()?.trim()?.equals(userId, ignoreCase = true) != true) {
                return@withLock OutboxFlushSummary(pausedAuth = true)
            }
            val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()
            if (deviceIdentityStore.getRevokedStateForUser(userId) != null) {
                return@withLock OutboxFlushSummary(pausedAuth = true)
            }
            val deviceIdentity = deviceIdentityStore.getForUser(userId)
                ?: return@withLock OutboxFlushSummary(pausedAuth = true)

            val nowMs = clock.instant().toEpochMilli()
            // Reclaim any orphaned IN_FLIGHT rows under both flushMutex (prevents active worker
            // clobbering) and cleanupGate shared lock (prevents racing CLEAR_ROOM_DB).
            val reclaimAllowed = lockManager.withAlarmLock("outbox_reclaim:$userId") {
                if (!isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                    return@withAlarmLock false
                }
                outboxDao.resetAllInFlightToPending(userId, nowMs)
                true
            }
            if (!reclaimAllowed) return@withLock OutboxFlushSummary(pausedAuth = true)

            val dueItems = outboxDao.getDueItems(userId, nowMs, limit = MAX_BATCH_SIZE)
                .sortedWith(
                    compareBy<RemoteAlarmOutboxEntity>(
                        { actionPriority(it.actionType) },
                        { it.createdAtEpochMs },
                    ),
                )

            var succeeded = 0
            var failedTransient = 0
            var failedPermanent = 0
            var pausedAuth = false
            var requiresFollowUpReconcile = false
            var sessionBindingAttempted = false

            for (item in dueItems) {
                if (!isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                    pausedAuth = true
                    break
                }

                // Step A: Claim IN_FLIGHT under per-alarm lock + Room transaction.
                val claimed = lockManager.withAlarmLock(item.alarmId) {
                    transactionRunner.runInTransaction {
                        if (!isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                            return@runInTransaction false
                        }
                        val fresh = outboxDao.getByDedupKey(userId, item.dedupKey) ?: return@runInTransaction false
                        if (fresh.status != RemoteOutboxStatus.PENDING.name) return@runInTransaction false
                        outboxDao.updateAttemptState(
                            id = fresh.id,
                            status = RemoteOutboxStatus.IN_FLIGHT.name,
                            attemptCount = fresh.attemptCount,
                            nextAttemptAtEpochMs = fresh.nextAttemptAtEpochMs,
                            lastErrorCode = fresh.lastErrorCode,
                            updatedAtEpochMs = clock.instant().toEpochMilli(),
                        )
                        true
                    }
                }
                if (!claimed) continue

                // Step B: Execute network call strictly OUTSIDE alarm lock and Room transaction.
                var dispatchResult = dispatchItem(item)
                var afterMs = clock.instant().toEpochMilli()

                // Handle session-binding-required with at most one controlled binding attempt per pass.
                if (dispatchResult is DispatchOutcome.SessionBindingRequired) {
                    var transientBindingFailure = false
                    if (!sessionBindingAttempted && isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                        sessionBindingAttempted = true
                        when (val bindResult = deviceRepository.attemptSingleSessionBinding(userId, deviceIdentity.deviceId)) {
                            is AppResult.Success -> {
                                if (isAccountSessionIntact(userId, expectedGeneration) &&
                                    bindResult.data.deviceId.equals(deviceIdentity.deviceId, ignoreCase = true) &&
                                    deviceIdentityStore.getForUser(userId)?.deviceId
                                        ?.equals(deviceIdentity.deviceId, ignoreCase = true) == true
                                ) {
                                    dispatchResult = dispatchItem(item)
                                    afterMs = clock.instant().toEpochMilli()
                                } else {
                                    requiresFollowUpReconcile = true
                                }
                            }
                            is AppResult.Failure -> {
                                when {
                                    bindResult.error == AppError.DeviceRevokedOrInvalid -> {
                                        dispatchResult = DispatchOutcome.DeviceRevoked
                                    }
                                    isTransientBindingError(bindResult.error) -> {
                                        transientBindingFailure = true
                                    }
                                }
                            }
                        }
                    }
                    if (dispatchResult is DispatchOutcome.SessionBindingRequired) {
                        if (transientBindingFailure) {
                            val nextAttempt = item.attemptCount + 1
                            val delayMs = computeBackoffMs(nextAttempt)
                            lockManager.withAlarmLock(item.alarmId) {
                                if (!isAccountSessionIntact(userId, expectedGeneration)) {
                                    return@withAlarmLock
                                }
                                outboxDao.updateAttemptState(
                                    id = item.id,
                                    status = RemoteOutboxStatus.PENDING.name,
                                    attemptCount = nextAttempt,
                                    nextAttemptAtEpochMs = afterMs + delayMs,
                                    lastErrorCode = "SESSION_BINDING_TRANSIENT",
                                    updatedAtEpochMs = afterMs,
                                )
                            }
                            failedTransient++
                            break
                        } else {
                            lockManager.withAlarmLock(item.alarmId) {
                                if (!isAccountSessionIntact(userId, expectedGeneration)) {
                                    return@withAlarmLock
                                }
                                outboxDao.updateAttemptState(
                                    id = item.id,
                                    status = RemoteOutboxStatus.PENDING.name,
                                    attemptCount = item.attemptCount,
                                    nextAttemptAtEpochMs = afterMs,
                                    lastErrorCode = "DEVICE_SESSION_BINDING_REQUIRED",
                                    updatedAtEpochMs = afterMs,
                                )
                            }
                            pausedAuth = true
                            break
                        }
                    }
                }

                // Handle device-revoked outside alarm lock to preserve lock ordering.
                if (dispatchResult is DispatchOutcome.DeviceRevoked) {
                    lockManager.withAlarmLock(item.alarmId) { token ->
                        if (!isRevokedCleanupFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                            return@withAlarmLock
                        }
                        transactionRunner.runInTransaction {
                            outboxDao.updateAttemptState(
                                id = item.id,
                                status = RemoteOutboxStatus.TERMINAL_FAILED.name,
                                attemptCount = item.attemptCount + 1,
                                nextAttemptAtEpochMs = afterMs,
                                lastErrorCode = "DEVICE_REVOKED_OR_INVALID",
                                updatedAtEpochMs = afterMs,
                            )
                            localAlarmDao.getAlarm(item.alarmId)?.toDomain()?.let { alarm ->
                                if (alarm.primaryTriggeredAtEpochMs == null) {
                                    localAlarmDao.upsertAlarm(
                                        LocalAlarmEntity.fromDomain(
                                            alarm.copy(
                                                enabled = false,
                                                nextTriggerAtEpochMs = null,
                                                requiresReconcileBeforeRing = true,
                                                updatedAtEpochMs = afterMs,
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                        localAlarmDao.getAlarm(item.alarmId)?.toDomain()?.let { alarm ->
                            if (alarm.primaryTriggeredAtEpochMs == null) {
                                schedulerGate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
                            }
                        }
                    }
                    // Disarm all other non-triggered remote alarms for this revoked device/account.
                    val otherAlarmIds = localAlarmDao.getReconcilableRemoteAlarmIdsForUser(userId)
                        .filter { it != item.alarmId }
                    for (otherAlarmId in otherAlarmIds) {
                        lockManager.withAlarmLock(otherAlarmId) { token ->
                            if (!isRevokedCleanupFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                                return@withAlarmLock
                            }
                            val alarm = localAlarmDao.getAlarm(otherAlarmId)?.toDomain() ?: return@withAlarmLock
                            if (alarm.primaryTriggeredAtEpochMs == null) {
                                schedulerGate.cancelAllRemoteSlotsLocked(token, alarm.id, alarm.alarmRequestCode)
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        alarm.copy(
                                            enabled = false,
                                            nextTriggerAtEpochMs = null,
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = afterMs,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    if (isRevokedCleanupFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                        // Preserve revoked device identity and fail closed; NEVER re-register or enqueue recovery storm.
                        deviceRepository.handleDeviceRevokedOrInvalid(userId, deviceIdentity.deviceId)
                    }
                    failedPermanent++
                    pausedAuth = true
                    break
                }

                // Step C: Apply outcome under per-alarm lock + Room transaction after re-checking fences.
                val outcomeEffect = lockManager.withAlarmLock(item.alarmId) { token ->
                    if (!isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                        return@withAlarmLock ApplyEffect.FENCE_BROKEN
                    }
                    when (dispatchResult) {
                        is DispatchOutcome.Succeeded -> {
                            applySuccessLocked(token, item, dispatchResult, userId, deviceIdentity.deviceId, afterMs)
                        }
                        is DispatchOutcome.AuthPaused -> {
                            outboxDao.updateAttemptState(
                                id = item.id,
                                status = RemoteOutboxStatus.PENDING.name,
                                attemptCount = item.attemptCount,
                                nextAttemptAtEpochMs = afterMs,
                                lastErrorCode = dispatchResult.code,
                                updatedAtEpochMs = afterMs,
                            )
                            ApplyEffect.PAUSED_AUTH
                        }
                        is DispatchOutcome.GraceWindowDeferred -> {
                            val scheduledAtMs = localAlarmDao.getAlarm(item.alarmId)?.serverScheduledAtEpochMs ?: afterMs
                            val retryAt = maxOf(afterMs + 60_000L, scheduledAtMs + FIFTEEN_MINUTES_MS + 15_000L)
                            outboxDao.updateAttemptState(
                                id = item.id,
                                status = RemoteOutboxStatus.PENDING.name,
                                attemptCount = item.attemptCount + 1,
                                nextAttemptAtEpochMs = retryAt,
                                lastErrorCode = "GRACE_WINDOW_ACTIVE",
                                updatedAtEpochMs = afterMs,
                            )
                            ApplyEffect.TRANSIENT_FAILURE
                        }
                        is DispatchOutcome.WindowClosed -> {
                            transactionRunner.runInTransaction {
                                outboxDao.updateAttemptState(
                                    id = item.id,
                                    status = RemoteOutboxStatus.TERMINAL_FAILED.name,
                                    attemptCount = item.attemptCount + 1,
                                    nextAttemptAtEpochMs = afterMs,
                                    lastErrorCode = dispatchResult.code,
                                    updatedAtEpochMs = afterMs,
                                )
                                markPrimaryInstanceSyncState(item.alarmId, InstanceServerSyncState.REJECTED_WINDOW_CLOSED)
                            }
                            ApplyEffect.PERMANENT_WITH_RECONCILE
                        }
                        is DispatchOutcome.PermanentFailure -> {
                            outboxDao.updateAttemptState(
                                id = item.id,
                                status = RemoteOutboxStatus.TERMINAL_FAILED.name,
                                attemptCount = item.attemptCount + 1,
                                nextAttemptAtEpochMs = afterMs,
                                lastErrorCode = dispatchResult.code,
                                updatedAtEpochMs = afterMs,
                            )
                            ApplyEffect.PERMANENT_WITH_RECONCILE
                        }
                        is DispatchOutcome.TransientFailure -> {
                            val hasLifecycleHorizon = item.actionType in LIFECYCLE_HORIZON_ACTIONS
                            if (hasLifecycleHorizon && afterMs - item.createdAtEpochMs > MAX_RETRY_HORIZON_MS) {
                                transactionRunner.runInTransaction {
                                    outboxDao.updateAttemptState(
                                        id = item.id,
                                        status = RemoteOutboxStatus.TERMINAL_FAILED.name,
                                        attemptCount = item.attemptCount + 1,
                                        nextAttemptAtEpochMs = afterMs,
                                        lastErrorCode = "OFFLINE_WINDOW_EXPIRED",
                                        updatedAtEpochMs = afterMs,
                                    )
                                    if (item.actionType == RemoteOutboxActionType.CONFIRM_WAKEUP.name ||
                                        item.actionType == RemoteOutboxActionType.REPORT_TRIGGERED.name ||
                                        item.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name
                                    ) {
                                        markPrimaryInstanceSyncState(
                                            item.alarmId,
                                            InstanceServerSyncState.REJECTED_WINDOW_CLOSED,
                                        )
                                    }
                                }
                                ApplyEffect.PERMANENT_WITH_RECONCILE
                            } else {
                                val nextAttempt = item.attemptCount + 1
                                val delayMs = computeBackoffMs(nextAttempt)
                                outboxDao.updateAttemptState(
                                    id = item.id,
                                    status = RemoteOutboxStatus.PENDING.name,
                                    attemptCount = nextAttempt,
                                    nextAttemptAtEpochMs = afterMs + delayMs,
                                    lastErrorCode = dispatchResult.code,
                                    updatedAtEpochMs = afterMs,
                                )
                                ApplyEffect.TRANSIENT_FAILURE
                            }
                        }
                        DispatchOutcome.DeviceRevoked,
                        DispatchOutcome.SessionBindingRequired,
                        -> ApplyEffect.PAUSED_AUTH
                    }
                }

                when (outcomeEffect) {
                    ApplyEffect.SUCCEEDED -> succeeded++
                    ApplyEffect.SUCCEEDED_WITH_RECONCILE -> {
                        succeeded++
                        requiresFollowUpReconcile = true
                    }
                    ApplyEffect.TRANSIENT_FAILURE -> failedTransient++
                    ApplyEffect.PERMANENT_WITH_RECONCILE -> {
                        failedPermanent++
                        requiresFollowUpReconcile = true
                    }
                    ApplyEffect.PAUSED_AUTH -> {
                        pausedAuth = true
                        break
                    }
                    ApplyEffect.FENCE_BROKEN -> {
                        pausedAuth = true
                        break
                    }
                }
            }

            // P1-1 durable N1 signal: if an earlier attempt deleted a CONFIRM_SCHEDULED outbox row
            // and was then interrupted (process death, CancellationException, or WorkManager
            // constraint preemption resetting runAttemptCount to 0), detect the stranded
            // enabled PENDING_SYNC remote alarm directly from durable Room state so follow-up
            // reconciliation can never be silently lost.
            if (!pausedAuth &&
                !requiresFollowUpReconcile &&
                isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId) &&
                hasDurablePendingConfirmationReconcile(userId)
            ) {
                requiresFollowUpReconcile = true
            }

            // Capture delayed retry info under flushMutex; execute WorkManager Operation.await() AFTER releasing flushMutex.
            if (!pausedAuth && isFenceIntact(userId, expectedGeneration, deviceIdentity.deviceId)) {
                val nextPendingAt = outboxDao.getNextPendingAttemptEpochMs(userId)
                if (nextPendingAt != null) {
                    val delayMs = (nextPendingAt - clock.instant().toEpochMilli()).coerceAtLeast(1_000L)
                    delayedSchedule = Triple(userId, delayMs, expectedGeneration to deviceIdentity.deviceId)
                }
            }

            OutboxFlushSummary(
                succeeded = succeeded,
                failedTransient = failedTransient,
                failedPermanent = failedPermanent,
                pausedAuth = pausedAuth,
                requiresFollowUpReconcile = requiresFollowUpReconcile,
            )
        }

        delayedSchedule?.let { (owner, delayMs, fence) ->
            val (expectedGen, expectedDeviceId) = fence
            if (isFenceIntact(owner, expectedGen, expectedDeviceId)) {
                syncScheduler.enqueueOutboxFlushForUser(ownerUserId = owner, delayMs = delayMs)
            }
        }
        return summary
    }

    private suspend fun applySuccessLocked(
        token: RemoteAlarmStateLockManager.AlarmLockToken,
        item: RemoteAlarmOutboxEntity,
        result: DispatchOutcome.Succeeded,
        ownerUserId: String,
        deviceId: String,
        nowMs: Long,
    ): ApplyEffect {
        var needsReconcile = false
        var needsDisarm = false
        var disarmRequestCode = 0

        transactionRunner.runInTransaction {
            val alarm = localAlarmDao.getAlarm(item.alarmId)?.toDomain()
            when (result) {
                is DispatchOutcome.Succeeded.ConfirmScheduled -> {
                    val dto = result.dto
                    when (dto.outcome) {
                        "scheduled" -> {
                            // CRITICAL: NEVER flip to SYNCED or clear requiresReconcileBeforeRing here!
                            // Require a fresh authoritative reconcile_pending response before ringing.
                            if (alarm != null) {
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        alarm.copy(
                                            remoteStateVersion = maxOf(
                                                alarm.remoteStateVersion,
                                                dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                            ),
                                            syncStatus = AlarmSyncStatus.PENDING_SYNC,
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = nowMs,
                                        ),
                                    ),
                                )
                            }
                            outboxDao.deleteById(item.id)
                            needsReconcile = true
                        }
                        "cancel_requested" -> {
                            val evidence = highestEvidence(item.alarmId)
                            if (alarm != null && evidence != AlarmTriggerEvidence.ALERT_DISPATCHED) {
                                needsDisarm = true
                                disarmRequestCode = alarm.alarmRequestCode
                                cancelNonDispatchedRingingInstances(item.alarmId, nowMs)
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        alarm.copy(
                                            enabled = false,
                                            nextTriggerAtEpochMs = null,
                                            serverStatus = "cancel_requested",
                                            cancelReason = dto.reason,
                                            remoteStateVersion = maxOf(
                                                alarm.remoteStateVersion,
                                                dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                            ),
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = nowMs,
                                        ),
                                    ),
                                )
                                if (evidence == AlarmTriggerEvidence.NONE ||
                                    evidence == AlarmTriggerEvidence.TRIGGER_ACCEPTED
                                ) {
                                    outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                                        item.alarmId,
                                        listOf(RemoteOutboxActionType.CONFIRM_CANCELLED.name),
                                    )
                                    outboxDao.insertIgnore(
                                        outboxBuilder.confirmCancelled(
                                            ownerUserId = ownerUserId,
                                            alarmId = item.alarmId,
                                            deviceId = deviceId,
                                            stateVersion = dto.stateVersion,
                                            nowEpochMs = nowMs,
                                        ),
                                    )
                                }
                            }
                            outboxDao.deleteById(item.id)
                            needsReconcile = true
                        }
                        else -> { // terminal / reassigned
                            if (alarm != null && highestEvidence(item.alarmId) != AlarmTriggerEvidence.ALERT_DISPATCHED) {
                                needsDisarm = true
                                disarmRequestCode = alarm.alarmRequestCode
                                cancelNonDispatchedRingingInstances(item.alarmId, nowMs)
                                localAlarmDao.upsertAlarm(
                                    LocalAlarmEntity.fromDomain(
                                        alarm.copy(
                                            enabled = false,
                                            nextTriggerAtEpochMs = null,
                                            serverStatus = dto.status,
                                            remoteStateVersion = maxOf(
                                                alarm.remoteStateVersion,
                                                dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                            ),
                                            requiresReconcileBeforeRing = true,
                                            updatedAtEpochMs = nowMs,
                                        ),
                                    ),
                                )
                            }
                            outboxDao.deleteById(item.id)
                            needsReconcile = true
                        }
                    }
                }
                is DispatchOutcome.Succeeded.ConfirmCancelled -> {
                    val dto = result.dto
                    if (alarm != null) {
                        needsDisarm = true
                        disarmRequestCode = alarm.alarmRequestCode
                        cancelNonDispatchedRingingInstances(item.alarmId, nowMs)
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                alarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    status = if (dto.status == "expired") AlarmStatus.MISSED else AlarmStatus.CANCELLED,
                                    serverStatus = dto.status,
                                    syncStatus = AlarmSyncStatus.SYNCED,
                                    requiresReconcileBeforeRing = false,
                                    remoteStateVersion = maxOf(
                                        alarm.remoteStateVersion,
                                        dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    ),
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    outboxDao.deleteById(item.id)
                }
                is DispatchOutcome.Succeeded.ConfirmMigrationRelease -> {
                    val dto = result.dto
                    if (alarm != null) {
                        needsDisarm = true
                        disarmRequestCode = alarm.alarmRequestCode
                        if (dto.status == "cancel_requested") {
                            val evidence = highestEvidence(item.alarmId)
                            if (evidence != AlarmTriggerEvidence.ALERT_DISPATCHED) {
                                cancelNonDispatchedRingingInstances(item.alarmId, nowMs)
                            }
                            if (evidence == AlarmTriggerEvidence.NONE ||
                                evidence == AlarmTriggerEvidence.TRIGGER_ACCEPTED
                            ) {
                                outboxDao.deleteTerminalFailedByAlarmIdAndActions(
                                    item.alarmId,
                                    listOf(RemoteOutboxActionType.CONFIRM_CANCELLED.name),
                                )
                                outboxDao.insertIgnore(
                                    outboxBuilder.confirmCancelled(
                                        ownerUserId = ownerUserId,
                                        alarmId = item.alarmId,
                                        deviceId = deviceId,
                                        stateVersion = dto.stateVersion,
                                        nowEpochMs = nowMs,
                                    ),
                                )
                            }
                            needsReconcile = true
                        }
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                alarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    serverStatus = dto.status,
                                    migrationState = dto.migrationState ?: alarm.migrationState,
                                    remoteStateVersion = maxOf(
                                        alarm.remoteStateVersion,
                                        dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    ),
                                    requiresReconcileBeforeRing = true,
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    outboxDao.deleteById(item.id)
                }
                is DispatchOutcome.Succeeded.ReportSchedulingFailed -> {
                    val dto = result.dto
                    if (alarm != null) {
                        needsDisarm = true
                        disarmRequestCode = alarm.alarmRequestCode
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                alarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    status = AlarmStatus.SCHEDULING_FAILED,
                                    serverStatus = dto.status,
                                    syncStatus = AlarmSyncStatus.SYNCED,
                                    requiresReconcileBeforeRing = true,
                                    remoteStateVersion = maxOf(
                                        alarm.remoteStateVersion,
                                        dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    ),
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    outboxDao.deleteById(item.id)
                }
                is DispatchOutcome.Succeeded.ReportLifecycle -> {
                    val dto = result.dto
                    outboxDao.deleteById(item.id)
                    if (alarm != null) {
                        val alignedStatus = when (dto.status) {
                            "completed" -> AlarmStatus.COMPLETED
                            "unconfirmed", "triggered" -> {
                                if (alarm.status == AlarmStatus.COMPLETED) AlarmStatus.COMPLETED
                                else AlarmStatus.UNCONFIRMED
                            }
                            else -> alarm.status
                        }
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                alarm.copy(
                                    status = alignedStatus,
                                    serverStatus = dto.status,
                                    remoteStateVersion = maxOf(
                                        alarm.remoteStateVersion,
                                        dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    ),
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    val canMarkPrimarySynced = if (item.actionType == RemoteOutboxActionType.REPORT_TRIGGERED.name) {
                        outboxDao.getByAlarmId(item.alarmId).none { pending ->
                            (pending.actionType == RemoteOutboxActionType.CONFIRM_WAKEUP.name ||
                                pending.actionType == RemoteOutboxActionType.REPORT_UNCONFIRMED.name) &&
                                (pending.status == RemoteOutboxStatus.PENDING.name ||
                                    pending.status == RemoteOutboxStatus.IN_FLIGHT.name)
                        }
                    } else {
                        true
                    }
                    if (canMarkPrimarySynced) {
                        markPrimaryInstanceSyncState(item.alarmId, InstanceServerSyncState.SYNCED)
                    }
                }
                is DispatchOutcome.Succeeded.ReportMissed -> {
                    val dto = result.dto
                    if (alarm != null) {
                        needsDisarm = true
                        disarmRequestCode = alarm.alarmRequestCode
                        localAlarmDao.upsertAlarm(
                            LocalAlarmEntity.fromDomain(
                                alarm.copy(
                                    enabled = false,
                                    nextTriggerAtEpochMs = null,
                                    status = AlarmStatus.MISSED,
                                    serverStatus = dto.status,
                                    syncStatus = AlarmSyncStatus.SYNCED,
                                    requiresReconcileBeforeRing = false,
                                    remoteStateVersion = maxOf(
                                        alarm.remoteStateVersion,
                                        dto.stateVersion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    ),
                                    updatedAtEpochMs = nowMs,
                                ),
                            ),
                        )
                    }
                    outboxDao.deleteById(item.id)
                }
            }
        }

        if (needsDisarm) {
            schedulerGate.cancelAllRemoteSlotsLocked(token, item.alarmId, disarmRequestCode)
        }
        return if (needsReconcile) ApplyEffect.SUCCEEDED_WITH_RECONCILE else ApplyEffect.SUCCEEDED
    }

    private suspend fun dispatchItem(item: RemoteAlarmOutboxEntity): DispatchOutcome {
        val actionType = runCatching { RemoteOutboxActionType.valueOf(item.actionType) }.getOrNull()
            ?: return DispatchOutcome.PermanentFailure("INVALID_OUTBOX_ACTION")

        return try {
            when (actionType) {
                RemoteOutboxActionType.CONFIRM_SCHEDULED -> {
                    val req = json.decodeFromString<ConfirmScheduledRequestDto>(item.payloadJson)
                    mapApiResult(alarmDeviceSyncApi.confirmScheduled(req.alarmId, req.deviceId)) {
                        DispatchOutcome.Succeeded.ConfirmScheduled(it)
                    }
                }
                RemoteOutboxActionType.REPORT_SCHEDULING_FAILED -> {
                    val req = json.decodeFromString<ReportSchedulingFailedRequestDto>(item.payloadJson)
                    mapApiResult(
                        alarmDeviceSyncApi.reportSchedulingFailed(req.alarmId, req.deviceId, req.failureReason),
                    ) { DispatchOutcome.Succeeded.ReportSchedulingFailed(it) }
                }
                RemoteOutboxActionType.CONFIRM_CANCELLED -> {
                    val req = json.decodeFromString<ConfirmCancelledRequestDto>(item.payloadJson)
                    mapApiResult(alarmDeviceSyncApi.confirmCancelled(req.alarmId, req.deviceId)) {
                        DispatchOutcome.Succeeded.ConfirmCancelled(it)
                    }
                }
                RemoteOutboxActionType.CONFIRM_MIGRATION_RELEASE -> {
                    val req = json.decodeFromString<ConfirmMigrationReleaseRequestDto>(item.payloadJson)
                    mapApiResult(alarmDeviceSyncApi.confirmMigrationRelease(req.alarmId, req.deviceId)) {
                        DispatchOutcome.Succeeded.ConfirmMigrationRelease(it)
                    }
                }
                RemoteOutboxActionType.REPORT_TRIGGERED,
                RemoteOutboxActionType.CONFIRM_WAKEUP,
                RemoteOutboxActionType.REPORT_UNCONFIRMED,
                -> {
                    val req = json.decodeFromString<ReportLifecycleRequestDto>(item.payloadJson)
                    mapApiResult(alarmDeviceSyncApi.reportLifecycle(req)) {
                        DispatchOutcome.Succeeded.ReportLifecycle(it)
                    }
                }
                RemoteOutboxActionType.REPORT_MISSED -> {
                    val req = json.decodeFromString<ReportMissedRequestDto>(item.payloadJson)
                    mapApiResult(alarmDeviceSyncApi.reportMissed(req.alarmId, req.deviceId, req.reportedAt)) {
                        DispatchOutcome.Succeeded.ReportMissed(it)
                    }
                }
            }
        } catch (_: kotlinx.serialization.SerializationException) {
            DispatchOutcome.PermanentFailure("CORRUPT_OUTBOX_PAYLOAD")
        }
    }

    private inline fun <T> mapApiResult(
        result: AppResult<T>,
        onSuccess: (T) -> DispatchOutcome.Succeeded,
    ): DispatchOutcome = when (result) {
        is AppResult.Success -> onSuccess(result.data)
        is AppResult.Failure -> classifyError(result.error)
    }

    private fun classifyError(error: AppError): DispatchOutcome = when (error) {
        AppError.NetworkUnavailable -> DispatchOutcome.TransientFailure("NETWORK_UNAVAILABLE")
        AppError.Timeout -> DispatchOutcome.TransientFailure("TIMEOUT")
        AppError.RateLimited -> DispatchOutcome.TransientFailure("RATE_LIMITED")
        is AppError.Unknown -> DispatchOutcome.TransientFailure("SERVER_ERROR")
        AppError.Unauthorized -> DispatchOutcome.AuthPaused("UNAUTHORIZED")
        AppError.SessionExpired -> DispatchOutcome.AuthPaused("SESSION_EXPIRED")
        AppError.NotConfigured -> DispatchOutcome.AuthPaused("NOT_CONFIGURED")
        AppError.DeviceRevokedOrInvalid -> DispatchOutcome.DeviceRevoked
        AppError.DeviceSessionBindingRequired -> DispatchOutcome.SessionBindingRequired
        AppError.GraceWindowActive -> DispatchOutcome.GraceWindowDeferred
        AppError.ConfirmationRejected -> DispatchOutcome.WindowClosed("CONFIRMATION_REJECTED")
        AppError.AlarmExpiredFinal -> DispatchOutcome.WindowClosed("ALARM_EXPIRED_FINAL")
        AppError.AlarmNotFound -> DispatchOutcome.PermanentFailure("ALARM_NOT_FOUND")
        AppError.DeviceNotAuthorizedForAlarm -> DispatchOutcome.PermanentFailure("DEVICE_NOT_AUTHORIZED_FOR_ALARM")
        AppError.InvalidStateTransition -> DispatchOutcome.PermanentFailure("INVALID_STATE_TRANSITION")
        AppError.AlarmNotScheduled -> DispatchOutcome.PermanentFailure("ALARM_NOT_SCHEDULED")
        AppError.ExactAlarmPermissionRequired -> DispatchOutcome.PermanentFailure("EXACT_ALARM_REQUIRED")
        AppError.CancelLocked -> DispatchOutcome.PermanentFailure("CANCEL_LOCKED")
        is AppError.Validation -> DispatchOutcome.PermanentFailure("VALIDATION_ERROR")
        else -> DispatchOutcome.PermanentFailure(error::class.simpleName ?: "PERMANENT_ERROR")
    }

    private suspend fun highestEvidence(alarmId: String): AlarmTriggerEvidence {
        val instances = localAlarmDao.getInstancesForAlarm(alarmId)
        return instances
            .map { it.toDomain().triggerEvidence }
            .maxByOrNull { it.ordinal }
            ?: AlarmTriggerEvidence.NONE
    }

    private suspend fun markPrimaryInstanceSyncState(
        alarmId: String,
        syncState: InstanceServerSyncState,
    ) {
        val primary = localAlarmDao.getLatestPrimaryInstance(alarmId)?.toDomain() ?: return
        localAlarmDao.upsertInstance(
            AlarmInstanceEntity.fromDomain(primary.copy(serverSyncState = syncState)),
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

    private suspend fun hasDurablePendingConfirmationReconcile(ownerUserId: String): Boolean {
        val remoteAlarms = localAlarmDao.getRemoteAlarmsForUser(ownerUserId)
        for (entity in remoteAlarms) {
            if (entity.enabled &&
                entity.status == AlarmStatus.SCHEDULED.name &&
                entity.syncStatus == AlarmSyncStatus.PENDING_SYNC.name &&
                entity.requiresReconcileBeforeRing
            ) {
                val hasPendingConfirm = outboxDao.getByAlarmId(entity.id).any { row ->
                    row.actionType == RemoteOutboxActionType.CONFIRM_SCHEDULED.name &&
                        (row.status == RemoteOutboxStatus.PENDING.name ||
                            row.status == RemoteOutboxStatus.IN_FLIGHT.name)
                }
                if (!hasPendingConfirm) {
                    return true
                }
            }
        }
        return false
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

    private fun isTransientBindingError(error: AppError): Boolean =
        error == AppError.NetworkUnavailable ||
            error == AppError.Timeout ||
            error == AppError.RateLimited ||
            error is AppError.Unknown

    private fun actionPriority(actionType: String): Int = when (actionType) {
        RemoteOutboxActionType.CONFIRM_MIGRATION_RELEASE.name -> 1
        RemoteOutboxActionType.CONFIRM_CANCELLED.name -> 2
        RemoteOutboxActionType.CONFIRM_SCHEDULED.name -> 3
        RemoteOutboxActionType.REPORT_SCHEDULING_FAILED.name -> 4
        RemoteOutboxActionType.REPORT_TRIGGERED.name -> 5
        RemoteOutboxActionType.CONFIRM_WAKEUP.name -> 6
        RemoteOutboxActionType.REPORT_UNCONFIRMED.name -> 7
        RemoteOutboxActionType.REPORT_MISSED.name -> 8
        else -> 9
    }

    private fun computeBackoffMs(attemptCount: Int): Long {
        val index = (attemptCount - 1).coerceIn(0, BACKOFF_DELAYS_MS.lastIndex)
        return BACKOFF_DELAYS_MS[index]
    }

    private sealed interface DispatchOutcome {
        sealed interface Succeeded : DispatchOutcome {
            data class ConfirmScheduled(val dto: com.uplift.app.data.remote.dto.ConfirmScheduledResponseDto) : Succeeded
            data class ConfirmCancelled(val dto: com.uplift.app.data.remote.dto.ConfirmCancelledResponseDto) : Succeeded
            data class ConfirmMigrationRelease(val dto: com.uplift.app.data.remote.dto.ConfirmMigrationReleaseResponseDto) : Succeeded
            data class ReportSchedulingFailed(val dto: com.uplift.app.data.remote.dto.ReportSchedulingFailedResponseDto) : Succeeded
            data class ReportLifecycle(val dto: com.uplift.app.data.remote.dto.ReportLifecycleResponseDto) : Succeeded
            data class ReportMissed(val dto: com.uplift.app.data.remote.dto.ReportMissedResponseDto) : Succeeded
        }

        data class TransientFailure(val code: String) : DispatchOutcome
        data class PermanentFailure(val code: String) : DispatchOutcome
        data class WindowClosed(val code: String) : DispatchOutcome
        data class AuthPaused(val code: String) : DispatchOutcome
        data object GraceWindowDeferred : DispatchOutcome
        data object SessionBindingRequired : DispatchOutcome
        data object DeviceRevoked : DispatchOutcome
    }

    private enum class ApplyEffect {
        SUCCEEDED,
        SUCCEEDED_WITH_RECONCILE,
        TRANSIENT_FAILURE,
        PERMANENT_WITH_RECONCILE,
        PAUSED_AUTH,
        FENCE_BROKEN,
    }

    companion object {
        private const val MAX_BATCH_SIZE = 50
        private const val FIFTEEN_MINUTES_MS = 15L * 60_000L
        private const val MAX_RETRY_HORIZON_MS = 24L * 60L * 60_000L
        private val LIFECYCLE_HORIZON_ACTIONS: Set<String> = setOf(
            RemoteOutboxActionType.REPORT_TRIGGERED.name,
            RemoteOutboxActionType.CONFIRM_WAKEUP.name,
            RemoteOutboxActionType.REPORT_UNCONFIRMED.name,
            RemoteOutboxActionType.REPORT_MISSED.name,
        )
        private val BACKOFF_DELAYS_MS = longArrayOf(
            15_000L,
            30_000L,
            60_000L,
            120_000L,
            300_000L,
            900_000L,
            1_800_000L,
        )
    }
}

package com.uplift.app.core.notifications

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.entity.FcmDeliveryDedupEntity
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import com.uplift.app.platform.alarm.remote.RemoteAlarmSyncScheduler
import kotlinx.coroutines.CancellationException
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Typed internal outcome returned by [RecipientFcmCommandIngress.handleCommand].
 * Carries zero sensitive identifiers or payload fields.
 */
internal sealed interface RecipientFcmIngressOutcome {
    data object Enqueued : RecipientFcmIngressOutcome
    data object DuplicateIgnored : RecipientFcmIngressOutcome
    data object ConflictReconcileEnqueued : RecipientFcmIngressOutcome
    data object RejectedFence : RecipientFcmIngressOutcome
    data object EnqueueFailed : RecipientFcmIngressOutcome
    data object EnqueuedPersistenceFailed : RecipientFcmIngressOutcome
}

/**
 * Durable recipient-side FCM command ingress and atomic deduplication coordinator for:
 * - `ALARM_SCHEDULE_REQUESTED`
 * - `ALARM_CANCEL_REQUESTED`
 * - `ALARM_MIGRATION_RELEASE`
 *
 * Security, durability & lock-ordering invariants:
 * - FCM is strictly an untrusted, at-least-once wake-up hint: this component NEVER mutates
 *   `local_alarms` or `AlarmManager` directly and NEVER trusts client-side expiry checks.
 * - Fails closed across pending cleanup, auth/barrier owner mismatch, revoked device state,
 *   missing device identity, transition-generation change, and device identity replacement.
 * - Intentionally does NOT require `isPrimaryAlarmDevice == true` so demoted devices still
 *   receive `ALARM_MIGRATION_RELEASE` and `ALARM_CANCEL_REQUESTED` to disarm local alarms.
 * - Enqueue-before-dedup: `RemoteAlarmSyncScheduler.enqueueReconcileAndFlushForUser`
 *   (awaiting WorkManager `Operation.await()`) executes strictly BEFORE persisting
 *   `fcm_delivery_dedup` and strictly OUTSIDE `cleanupPersistenceLock`, `cleanupGate`,
 *   alarm locks, and Room transactions.
 * - Atomic insert-or-compare inside `withCleanAccountFenceSuspend -> withSharedCleanupLock ->
 *   Room transaction`: never overwrites an existing conflicting winner row, and triggers a
 *   post-transaction coalesced conflict reconcile without ignoring enqueue failure.
 * - Zero logging of raw payloads, tokens, JWTs, alarm IDs, delivery IDs, dedup keys, or
 *   exception messages.
 * - Best-effort push note: if WorkManager enqueue fails on the backend's final exhausted
 *   retry (`max_attempts`), recovery relies on system/lifecycle reconciliation or foreground
 *   reconciliation (R3.3).
 */
@Singleton
class RecipientFcmCommandIngress @Inject constructor(
    private val fcmDedupDao: FcmDeliveryDedupDao,
    private val transactionRunner: AlarmTransactionRunner,
    private val lockManager: RemoteAlarmStateLockManager,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val syncScheduler: RemoteAlarmSyncScheduler,
    private val clock: Clock,
) {
    private data class FenceContext(
        val owner: String,
        val expectedGeneration: Long,
        val expectedDeviceId: String,
    )

    private enum class PersistOutcome {
        Inserted,
        ConcurrentExactDuplicate,
        ConcurrentConflict,
        WinnerAbsentAfterEnqueue,
        FenceBroken,
    }

    internal suspend fun handleCommand(payload: FcmAlarmPayload): RecipientFcmIngressOutcome {
        val triggerReason = triggerReasonFor(payload) ?: return RecipientFcmIngressOutcome.RejectedFence
        val ctx = validateInitialFence(payload) ?: return RecipientFcmIngressOutcome.RejectedFence
        val preNowMs = clock.millis()

        // Step 2: Fast read-only dedup pre-check outside all locks.
        val preExisting = try {
            fcmDedupDao.getByDedupKey(payload.dedupKey)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        if (preExisting != null && preExisting.expiresAtEpochMs > preNowMs) {
            if (preExisting.matchesPayload(ctx.owner, payload)) {
                return RecipientFcmIngressOutcome.DuplicateIgnored
            }
            if (!isFenceIntact(ctx)) {
                return RecipientFcmIngressOutcome.RejectedFence
            }
            return if (enqueueSafe(ctx.owner, REASON_FCM_DEDUP_CONFLICT)) {
                RecipientFcmIngressOutcome.ConflictReconcileEnqueued
            } else {
                RecipientFcmIngressOutcome.EnqueueFailed
            }
        }

        // Step 3: Re-check fence strictly outside all locks/transactions before enqueue.
        if (!isFenceIntact(ctx)) {
            return RecipientFcmIngressOutcome.RejectedFence
        }

        // Step 4: Enqueue BEFORE durable dedup persistence (Operation.await()).
        if (!enqueueSafe(ctx.owner, triggerReason)) {
            return RecipientFcmIngressOutcome.EnqueueFailed
        }

        // Step 5: Atomic fenced insert-or-compare inside Room transaction.
        // Global lock order: cleanupPersistenceLock -> cleanupGate(shared) -> Room transaction.
        val persistOutcome = try {
            accountTransitionBarrier.withCleanAccountFenceSuspend(
                expectedUserId = ctx.owner,
                expectedGeneration = ctx.expectedGeneration,
            ) {
                lockManager.withSharedCleanupLock {
                    transactionRunner.runInTransaction {
                        if (!isDeviceAndAuthIntact(ctx)) {
                            return@runInTransaction PersistOutcome.FenceBroken
                        }
                        val txNowMs = clock.millis()
                        fcmDedupDao.deleteExpiredByDedupKey(payload.dedupKey, txNowMs)
                        val insertedRowId = fcmDedupDao.insertIgnore(
                            FcmDeliveryDedupEntity(
                                dedupKey = payload.dedupKey,
                                deliveryId = payload.deliveryId,
                                ownerUserId = ctx.owner,
                                alarmId = payload.alarmId,
                                messageType = payload.type.wireValue,
                                stateVersion = payload.stateVersion,
                                receivedAtEpochMs = txNowMs,
                                expiresAtEpochMs = txNowMs + DEDUP_RETENTION_MS,
                            ),
                        )
                        if (insertedRowId != -1L) {
                            return@runInTransaction PersistOutcome.Inserted
                        }
                        val winner = fcmDedupDao.getByDedupKey(payload.dedupKey)
                        when {
                            winner == null -> PersistOutcome.WinnerAbsentAfterEnqueue
                            winner.matchesPayload(ctx.owner, payload) -> PersistOutcome.ConcurrentExactDuplicate
                            else -> PersistOutcome.ConcurrentConflict
                        }
                    }
                }
            } ?: PersistOutcome.FenceBroken
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return RecipientFcmIngressOutcome.EnqueuedPersistenceFailed
        }

        // Step 6: Post-transaction resolution strictly outside all locks.
        return when (persistOutcome) {
            PersistOutcome.Inserted -> RecipientFcmIngressOutcome.Enqueued
            PersistOutcome.ConcurrentExactDuplicate -> RecipientFcmIngressOutcome.DuplicateIgnored
            PersistOutcome.WinnerAbsentAfterEnqueue -> RecipientFcmIngressOutcome.EnqueuedPersistenceFailed
            PersistOutcome.FenceBroken -> RecipientFcmIngressOutcome.RejectedFence
            PersistOutcome.ConcurrentConflict -> {
                if (!isFenceIntact(ctx)) {
                    RecipientFcmIngressOutcome.RejectedFence
                } else if (enqueueSafe(ctx.owner, REASON_FCM_DEDUP_CONFLICT)) {
                    RecipientFcmIngressOutcome.ConflictReconcileEnqueued
                } else {
                    RecipientFcmIngressOutcome.EnqueueFailed
                }
            }
        }
    }

    private fun validateInitialFence(payload: FcmAlarmPayload): FenceContext? {
        if (!RemoteApiValidators.isValidUuid(payload.recipientUserId)) return null
        val owner = payload.recipientUserId.trim().lowercase()
        if (accountTransitionBarrier.isCleanupPending()) return null
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return null
        if (!authUser.equals(owner, ignoreCase = true)) return null
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return null
        if (!activeUser.equals(owner, ignoreCase = true)) return null
        if (deviceIdentityStore.getRevokedStateForUser(owner) != null) return null
        // Intentionally allow non-primary active devices so demoted devices receive
        // ALARM_MIGRATION_RELEASE and ALARM_CANCEL_REQUESTED to disarm scheduled alarms.
        val identity = deviceIdentityStore.getForUser(owner) ?: return null
        return FenceContext(
            owner = owner,
            expectedGeneration = accountTransitionBarrier.currentTransitionGeneration(),
            expectedDeviceId = identity.deviceId,
        )
    }

    private fun isFenceIntact(ctx: FenceContext): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        if (accountTransitionBarrier.currentTransitionGeneration() != ctx.expectedGeneration) return false
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return false
        if (!activeUser.equals(ctx.owner, ignoreCase = true)) return false
        return isDeviceAndAuthIntact(ctx)
    }

    private fun isDeviceAndAuthIntact(ctx: FenceContext): Boolean {
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return false
        if (!authUser.equals(ctx.owner, ignoreCase = true)) return false
        if (deviceIdentityStore.getRevokedStateForUser(ctx.owner) != null) return false
        val currentDeviceId = deviceIdentityStore.getForUser(ctx.owner)?.deviceId ?: return false
        return currentDeviceId.equals(ctx.expectedDeviceId, ignoreCase = true)
    }

    private suspend fun enqueueSafe(
        ownerUserId: String,
        triggerReason: String,
    ): Boolean = try {
        syncScheduler.enqueueReconcileAndFlushForUser(
            ownerUserId = ownerUserId,
            triggerReason = triggerReason,
        )
        true
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        false
    }

    private fun FcmDeliveryDedupEntity.matchesPayload(
        normalizedOwner: String,
        payload: FcmAlarmPayload,
    ): Boolean =
        ownerUserId.equals(normalizedOwner, ignoreCase = true) &&
            alarmId.equals(payload.alarmId, ignoreCase = true) &&
            messageType == payload.type.wireValue &&
            stateVersion == payload.stateVersion &&
            deliveryId.equals(payload.deliveryId, ignoreCase = true)

    private fun triggerReasonFor(payload: FcmAlarmPayload): String? = when (payload) {
        is FcmAlarmPayload.ScheduleRequested -> REASON_FCM_SCHEDULE_REQUESTED
        is FcmAlarmPayload.CancelRequested -> REASON_FCM_CANCEL_REQUESTED
        is FcmAlarmPayload.MigrationRelease -> REASON_FCM_MIGRATION_RELEASE
        is FcmAlarmPayload.StatusUpdated -> null
    }

    companion object {
        const val DEDUP_RETENTION_MS: Long = 48L * 60L * 60L * 1_000L
        const val REASON_FCM_SCHEDULE_REQUESTED = "fcm_schedule_requested"
        const val REASON_FCM_CANCEL_REQUESTED = "fcm_cancel_requested"
        const val REASON_FCM_MIGRATION_RELEASE = "fcm_migration_release"
        const val REASON_FCM_DEDUP_CONFLICT = "fcm_dedup_conflict_reconcile"
    }
}

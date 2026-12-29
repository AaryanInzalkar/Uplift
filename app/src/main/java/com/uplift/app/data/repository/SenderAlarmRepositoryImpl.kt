package com.uplift.app.data.repository

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import com.uplift.app.data.remote.api.CanonicalParseResult
import com.uplift.app.data.remote.api.CanonicalSenderAlarmRow
import com.uplift.app.data.remote.api.CompleteSenderAlarmSnapshot
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.data.remote.api.RevisionMergeDecision
import com.uplift.app.data.remote.api.SenderAlarmRevisionContract
import com.uplift.app.data.remote.dto.SenderRemoteAlarmPageItemDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshGeneration
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.model.SentRemoteAlarm
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.SenderAlarmRepository
import com.uplift.app.domain.repository.SenderSnapshotCommitResult
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room-backed durable repository for sender-owned remote alarms and refresh generations.
 *
 * Security & locking contract:
 * - Every write acquires `cleanupPersistenceLock -> cleanupGate(shared) -> Room transaction`.
 * - Never performs network I/O under any lock or transaction.
 * - Never calls account-transition methods recursively inside the fence.
 * - Chunks stale-row deletions to <= [DELETE_CHUNK_SIZE] IDs and skips empty lists.
 */
@Singleton
class SenderAlarmRepositoryImpl @Inject constructor(
    private val dao: SenderRemoteAlarmDao,
    private val transactionRunner: AlarmTransactionRunner,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val lockManager: RemoteAlarmStateLockManager,
    private val authRepository: AuthRepository,
    private val clock: Clock,
) : SenderAlarmRepository {

    override fun observeSentAlarms(ownerUserId: String): Flow<List<SentRemoteAlarm>> =
        dao.observeSentAlarms(ownerUserId.trim().lowercase()).map { list ->
            list.map { it.toDomain() }
        }

    override fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshLedgerState?> =
        dao.observeRefreshState(ownerUserId.trim().lowercase()).map { it?.toDomain() }

    override suspend fun getRefreshState(ownerUserId: String): SenderRefreshLedgerState? =
        dao.getRefreshState(ownerUserId.trim().lowercase())?.toDomain()

    override suspend fun getSentAlarms(ownerUserId: String): List<SentRemoteAlarm> =
        dao.getSentAlarmsForUser(ownerUserId.trim().lowercase()).map { it.toDomain() }

    override suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
        if (!RemoteApiValidators.isValidUuid(expectedOwnerUserId)) {
            return AppResult.Failure(AppError.Validation("A valid sender user ID is required."))
        }
        val owner = expectedOwnerUserId.trim().lowercase()
        if (accountTransitionBarrier.isCleanupPending() || !isAuthenticatedAs(owner)) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val expectedTransitionGen = accountTransitionBarrier.currentTransitionGeneration()

        return try {
            val outcome = accountTransitionBarrier.withCleanAccountFenceSuspend(
                expectedUserId = owner,
                expectedGeneration = expectedTransitionGen,
                requireExactActiveUser = true,
            ) {
                if (!isAuthenticatedAs(owner)) {
                    return@withCleanAccountFenceSuspend AppResult.Failure(AppError.Unauthorized)
                }
                lockManager.withSharedCleanupLock {
                    transactionRunner.runInTransaction {
                        val nowMs = clock.instant().toEpochMilli()
                        val existing = dao.getRefreshState(owner)
                        val next = when {
                            existing == null -> SenderRefreshStateEntity(
                                ownerUserId = owner,
                                generationEpoch = 0L,
                                requestedGeneration = 1L,
                                completedGeneration = 0L,
                                updatedAtEpochMs = nowMs,
                            )
                            existing.requestedGeneration < Long.MAX_VALUE -> existing.copy(
                                requestedGeneration = existing.requestedGeneration + 1L,
                                updatedAtEpochMs = nowMs,
                            )
                            existing.generationEpoch < Long.MAX_VALUE -> existing.copy(
                                generationEpoch = existing.generationEpoch + 1L,
                                requestedGeneration = 1L,
                                completedGeneration = 0L,
                                updatedAtEpochMs = nowMs,
                            )
                            else -> return@runInTransaction AppResult.Failure(
                                AppError.Unknown("Sender refresh generation epoch exhausted."),
                            )
                        }
                        dao.upsertRefreshState(next)
                        AppResult.Success(next.toDomain())
                    }
                }
            }
            outcome ?: AppResult.Failure(AppError.Unauthorized)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AppResult.Failure(AppError.Unknown(e.message ?: "Failed to record sender refresh request."))
        }
    }

    override suspend fun persistCompleteSnapshotAndAcknowledge(
        expectedOwnerUserId: String,
        expectedTransitionGeneration: Long,
        capturedTarget: SenderRefreshGeneration,
        snapshot: CompleteSenderAlarmSnapshot,
    ): SenderSnapshotCommitResult {
        if (!RemoteApiValidators.isValidUuid(expectedOwnerUserId)) {
            return SenderSnapshotCommitResult.RejectedByAccountFence
        }
        val owner = expectedOwnerUserId.trim().lowercase()
        if (!snapshot.senderUserId.trim().equals(owner, ignoreCase = true)) {
            return SenderSnapshotCommitResult.RejectedByAccountFence
        }
        if (capturedTarget.epoch < 0L || capturedTarget.generation < 1L) {
            return SenderSnapshotCommitResult.ContradictoryState("Invalid captured refresh generation.")
        }

        return try {
            val fenced = accountTransitionBarrier.withCleanAccountFenceSuspend(
                expectedUserId = owner,
                expectedGeneration = expectedTransitionGeneration,
                requireExactActiveUser = true,
            ) {
                if (!isAuthenticatedAs(owner)) {
                    return@withCleanAccountFenceSuspend SenderSnapshotCommitResult.RejectedByAccountFence
                }
                lockManager.withSharedCleanupLock {
                    transactionRunner.runInTransaction {
                        val currentState = dao.getRefreshState(owner)
                            ?: throw IllegalStateException("Missing sender_refresh_state row for active refresh.")

                        // L4: reject any unrequested future generation without mutating cache or metadata.
                        if (currentState.generationEpoch == capturedTarget.epoch &&
                            capturedTarget.generation > currentState.requestedGeneration
                        ) {
                            return@runInTransaction SenderSnapshotCommitResult.ContradictoryState(
                                "Captured generation ${capturedTarget.generation} exceeds requested_generation ${currentState.requestedGeneration}.",
                            )
                        }

                        // Old-epoch or already-superseded completion must never mutate cache or metadata.
                        if (currentState.generationEpoch != capturedTarget.epoch ||
                            currentState.completedGeneration >= capturedTarget.generation
                        ) {
                            return@runInTransaction SenderSnapshotCommitResult.Committed(
                                state = currentState.toDomain(),
                                upsertedCount = 0,
                                prunedCount = 0,
                                generationAcknowledged = false,
                            )
                        }

                        val nowMs = clock.instant().toEpochMilli()
                        val existingById = dao.getSentAlarmsForUser(owner)
                            .associateBy { it.alarmId.trim().lowercase() }
                        val incomingIds = HashSet<String>(snapshot.alarms.size)
                        val toUpsert = ArrayList<CachedSentRemoteAlarmEntity>(snapshot.alarms.size)

                        for (item in snapshot.alarms) {
                            val (entity, incomingCanonical) = mapAndValidateItem(owner, item, nowMs)
                            if (!incomingIds.add(entity.alarmId)) {
                                throw SnapshotContradictionException("Duplicate alarm_id inside complete snapshot: ${entity.alarmId}")
                            }
                            val existing = existingById[entity.alarmId]
                            if (existing == null || shouldReplaceExisting(existing, incomingCanonical)) {
                                toUpsert += entity
                            }
                        }

                        if (toUpsert.isNotEmpty()) {
                            dao.upsertSentAlarms(toUpsert)
                        }

                        // L3: chunk stale deletions <= 500 IDs and never pass an empty list to IN (...).
                        val staleIds = existingById.keys.filter { it !in incomingIds }
                        var prunedCount = 0
                        if (staleIds.isNotEmpty()) {
                            for (chunk in staleIds.chunked(DELETE_CHUNK_SIZE)) {
                                prunedCount += dao.deleteSentAlarmsByIds(owner, chunk)
                            }
                        }

                        // L1: epoch-guarded monotonic completion ack (metadata moves only when completed_generation advances).
                        val updatedRows = dao.acknowledgeCompletedGeneration(
                            ownerUserId = owner,
                            expectedEpoch = capturedTarget.epoch,
                            completedGeneration = capturedTarget.generation,
                            baseXmin = snapshot.baseXmin,
                            p1EndXmax = snapshot.p1EndXmax,
                            windowUpperXid = snapshot.windowUpperXid,
                            completedAtEpochMs = nowMs,
                        )
                        val postState = dao.getRefreshState(owner)
                            ?: throw IllegalStateException("sender_refresh_state vanished during commit.")

                        SenderSnapshotCommitResult.Committed(
                            state = postState.toDomain(),
                            upsertedCount = toUpsert.size,
                            prunedCount = prunedCount,
                            generationAcknowledged = updatedRows > 0,
                        )
                    }
                }
            }
            fenced ?: SenderSnapshotCommitResult.RejectedByAccountFence
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: SnapshotContradictionException) {
            SenderSnapshotCommitResult.ContradictoryState(ex.message ?: "Contradictory sender alarm state.")
        } catch (ex: Exception) {
            SenderSnapshotCommitResult.PersistenceError(ex)
        }
    }

    private fun isAuthenticatedAs(normalizedOwner: String): Boolean =
        authRepository.currentUserIdOrNull()?.trim()?.equals(normalizedOwner, ignoreCase = true) == true

    private fun mapAndValidateItem(
        owner: String,
        item: SenderRemoteAlarmPageItemDto,
        nowMs: Long,
    ): Pair<CachedSentRemoteAlarmEntity, CanonicalSenderAlarmRow> {
        val canonical = when (val parsed = SenderAlarmRevisionContract.fromDto(item, owner)) {
            is CanonicalParseResult.Invalid -> throw SnapshotContradictionException(parsed.reason)
            is CanonicalParseResult.Ok -> parsed.row
        }

        val entity = CachedSentRemoteAlarmEntity(
            ownerUserId = canonical.ownerUserId,
            alarmId = canonical.alarmId,
            recipientUserId = canonical.recipientUserId,
            circleId = canonical.circleId,
            scheduledAtIso = item.scheduledAt.trim(),
            scheduledAtEpochMs = canonical.scheduledAt.toEpochMilli(),
            timezoneId = canonical.timezoneId,
            label = canonical.label,
            confirmationMethod = canonical.confirmationMethod,
            status = canonical.status,
            stateVersion = canonical.stateVersion,
            requestExpiresAtIso = item.requestExpiresAt?.trim(),
            deviceScheduledAtIso = item.deviceScheduledAt?.trim(),
            followUpEnabled = canonical.followUpEnabled,
            followUpDelayMinutes = canonical.followUpDelayMinutes,
            triggeredAtIso = item.triggeredAt?.trim(),
            stoppedAtIso = item.stoppedAt?.trim(),
            confirmedAtIso = item.confirmedAt?.trim(),
            cancellationRequestedAtIso = item.cancellationRequestedAt?.trim(),
            cancelledAtIso = item.cancelledAt?.trim(),
            createdAtIso = item.createdAt.trim(),
            createdAtEpochMs = canonical.createdAt.toEpochMilli(),
            updatedAtIso = item.updatedAt.trim(),
            lastChangeXid = canonical.lastChangeXid.toString(),
            syncedAtEpochMs = nowMs,
        )
        return entity to canonical
    }

    /**
     * Reconciles an incoming row against an existing cached row using the shared
     * [SenderAlarmRevisionContract] (strict monotonic `stateVersion` order; equal
     * `stateVersion` requires exact canonical equality across all 22 sender-safe fields).
     * Fails closed if cached data contains corrupt timestamps, UUIDs, status, or XID.
     */
    private fun shouldReplaceExisting(
        existing: CachedSentRemoteAlarmEntity,
        incomingCanonical: CanonicalSenderAlarmRow,
    ): Boolean {
        val existingCanonical = when (val parsed = SenderAlarmRevisionContract.fromCachedEntity(existing)) {
            is CanonicalParseResult.Invalid -> throw SnapshotContradictionException(parsed.reason)
            is CanonicalParseResult.Ok -> parsed.row
        }

        return when (val decision = SenderAlarmRevisionContract.decide(existingCanonical, incomingCanonical)) {
            RevisionMergeDecision.ReplaceWithIncoming -> true
            RevisionMergeDecision.KeepExisting -> false
            is RevisionMergeDecision.Contradiction -> throw SnapshotContradictionException(decision.reason)
        }
    }
    private fun SenderRefreshStateEntity.toDomain(): SenderRefreshLedgerState =
        SenderRefreshLedgerState(
            ownerUserId = ownerUserId,
            generationEpoch = generationEpoch,
            requestedGeneration = requestedGeneration,
            completedGeneration = completedGeneration,
            lastBaseXmin = lastBaseXmin,
            lastP1EndXmax = lastP1EndXmax,
            lastWindowUpperXid = lastWindowUpperXid,
            lastCompletedAtEpochMs = lastCompletedAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
        )

    private fun CachedSentRemoteAlarmEntity.toDomain(): SentRemoteAlarm =
        SentRemoteAlarm(
            ownerUserId = ownerUserId,
            alarmId = alarmId,
            recipientUserId = recipientUserId,
            circleId = circleId,
            scheduledAtIso = scheduledAtIso,
            scheduledAtEpochMs = scheduledAtEpochMs,
            timezoneId = timezoneId,
            label = label,
            confirmationMethod = confirmationMethod,
            status = status,
            stateVersion = stateVersion,
            requestExpiresAtIso = requestExpiresAtIso,
            deviceScheduledAtIso = deviceScheduledAtIso,
            followUpEnabled = followUpEnabled,
            followUpDelayMinutes = followUpDelayMinutes,
            triggeredAtIso = triggeredAtIso,
            stoppedAtIso = stoppedAtIso,
            confirmedAtIso = confirmedAtIso,
            cancellationRequestedAtIso = cancellationRequestedAtIso,
            cancelledAtIso = cancelledAtIso,
            createdAtIso = createdAtIso,
            createdAtEpochMs = createdAtEpochMs,
            updatedAtIso = updatedAtIso,
            lastChangeXid = lastChangeXid,
            syncedAtEpochMs = syncedAtEpochMs,
        )

    private class SnapshotContradictionException(message: String) : RuntimeException(message)

    companion object {
        const val DELETE_CHUNK_SIZE = 500
    }
}

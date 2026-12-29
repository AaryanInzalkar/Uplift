package com.uplift.app.domain.repository

import com.uplift.app.data.remote.api.CompleteSenderAlarmSnapshot
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshGeneration
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.model.SentRemoteAlarm
import kotlinx.coroutines.flow.Flow

/**
 * Result of an atomic, account-fenced sender snapshot persistence and generation ack.
 */
sealed interface SenderSnapshotCommitResult {
    data class Committed(
        val state: SenderRefreshLedgerState,
        val upsertedCount: Int,
        val prunedCount: Int,
        val generationAcknowledged: Boolean,
    ) : SenderSnapshotCommitResult

    data object RejectedByAccountFence : SenderSnapshotCommitResult
    data class ContradictoryState(val reason: String) : SenderSnapshotCommitResult
    data class PersistenceError(val cause: Throwable) : SenderSnapshotCommitResult
}

/**
 * Durable repository for sender-side remote-alarm refresh state and cached sent alarms.
 * Strictly isolated from recipient/personal `local_alarms`.
 */
interface SenderAlarmRepository {
    fun observeSentAlarms(ownerUserId: String): Flow<List<SentRemoteAlarm>>
    fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshLedgerState?>
    suspend fun getRefreshState(ownerUserId: String): SenderRefreshLedgerState?
    suspend fun getSentAlarms(ownerUserId: String): List<SentRemoteAlarm>

    /**
     * Durably advances `(generation_epoch, requested_generation)` inside an account-fenced
     * Room transaction. Fails closed on owner mismatch, cleanup pending, or epoch exhaustion.
     */
    suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState>

    /**
     * Atomically reconciles a complete fetched snapshot into `cached_sent_remote_alarms`,
     * prunes stale rows in SQLite-safe chunks, and acknowledges [capturedTarget] with
     * monotonic epoch-guarded metadata inside:
     * `cleanupPersistenceLock -> cleanupGate(shared) -> Room transaction`.
     */
    suspend fun persistCompleteSnapshotAndAcknowledge(
        expectedOwnerUserId: String,
        expectedTransitionGeneration: Long,
        capturedTarget: SenderRefreshGeneration,
        snapshot: CompleteSenderAlarmSnapshot,
    ): SenderSnapshotCommitResult
}

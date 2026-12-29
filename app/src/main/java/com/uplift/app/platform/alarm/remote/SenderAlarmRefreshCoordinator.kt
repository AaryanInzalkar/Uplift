package com.uplift.app.platform.alarm.remote

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.data.remote.api.SenderAlarmFullRefreshFetcher
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.SenderAlarmRepository
import com.uplift.app.domain.repository.SenderSnapshotCommitResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SenderRefreshOutcome {
    data class UpToDate(
        val passesCompleted: Int,
        val latestState: SenderRefreshLedgerState?,
    ) : SenderRefreshOutcome

    data class Completed(
        val passesCompleted: Int,
        val latestState: SenderRefreshLedgerState,
        val syncedAlarmCount: Int,
    ) : SenderRefreshOutcome

    data class MorePendingAfterPassCap(
        val passesCompleted: Int,
        val latestState: SenderRefreshLedgerState,
    ) : SenderRefreshOutcome

    data object SkippedAccountFence : SenderRefreshOutcome
    data class FailedUnauthenticated(val error: AppError) : SenderRefreshOutcome
    data class RetryableFailure(val error: AppError, val remainingPending: Boolean = true) : SenderRefreshOutcome
    data class PermanentFailure(val error: AppError, val remainingPending: Boolean = true) : SenderRefreshOutcome
}

/**
 * Durable sender-side remote-alarm refresh coordinator.
 *
 * Architecture invariants:
 * - Exclusively uses [SenderAlarmFullRefreshFetcher] for complete two-phase pagination;
 *   never calls `RemoteAlarmApi.listSenderAlarmsPage()` directly.
 * - Executes all network calls strictly outside `cleanupPersistenceLock`, `cleanupGate`,
 *   and Room transactions.
 * - Process-local per-account [Mutex] is an optimization against duplicate concurrent runs,
 *   NOT the correctness or security boundary; durable Room generation state and
 *   [AccountTransitionBarrier] enforce correctness and isolation.
 * - Never clears pending refresh intent on transient failure, incomplete snapshot, or pass cap.
 */
@Singleton
class SenderAlarmRefreshCoordinator @Inject constructor(
    private val repository: SenderAlarmRepository,
    private val fullRefreshFetcher: SenderAlarmFullRefreshFetcher,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) {
    private val perAccountLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun requestRefresh(expectedOwnerUserId: String): AppResult<SenderRefreshLedgerState> {
        if (!RemoteApiValidators.isValidUuid(expectedOwnerUserId)) {
            return AppResult.Failure(AppError.Validation("A valid sender user ID is required."))
        }
        return repository.requestRefresh(expectedOwnerUserId.trim().lowercase())
    }

    suspend fun refreshIfPending(
        expectedOwnerUserId: String,
        maxDrainPasses: Int = DEFAULT_MAX_DRAIN_PASSES,
    ): SenderRefreshOutcome {
        require(maxDrainPasses >= 1) { "maxDrainPasses must be >= 1" }
        if (!RemoteApiValidators.isValidUuid(expectedOwnerUserId)) {
            return SenderRefreshOutcome.SkippedAccountFence
        }
        val owner = expectedOwnerUserId.trim().lowercase()
        val mutex = perAccountLocks.computeIfAbsent(owner) { Mutex() }

        return mutex.withLock {
            var passes = 0
            while (true) {
                val transitionGen = checkPreFetchFence(owner)
                    ?: return@withLock SenderRefreshOutcome.SkippedAccountFence

                val currentState = repository.getRefreshState(owner)
                if (currentState == null || !currentState.isPending) {
                    return@withLock SenderRefreshOutcome.UpToDate(passes, currentState)
                }

                val capturedTarget = currentState.requestedPair

                // Network fetch strictly outside cleanupPersistenceLock, cleanupGate, and Room.
                val fetchResult = fullRefreshFetcher.fetchCompleteAuthoritativeSnapshot(
                    expectedSenderUserId = owner,
                )
                val snapshot = when (fetchResult) {
                    is AppResult.Success -> fetchResult.data
                    is AppResult.Failure -> return@withLock classifyFetchFailure(fetchResult.error)
                }

                // Re-verify session/cleanup/generation before invoking the atomic fenced commit.
                if (checkPreFetchFence(owner) != transitionGen) {
                    return@withLock SenderRefreshOutcome.SkippedAccountFence
                }

                when (
                    val commit = repository.persistCompleteSnapshotAndAcknowledge(
                        expectedOwnerUserId = owner,
                        expectedTransitionGeneration = transitionGen,
                        capturedTarget = capturedTarget,
                        snapshot = snapshot,
                    )
                ) {
                    is SenderSnapshotCommitResult.Committed -> {
                        passes++
                        if (!commit.state.isPending) {
                            return@withLock SenderRefreshOutcome.Completed(
                                passesCompleted = passes,
                                latestState = commit.state,
                                syncedAlarmCount = snapshot.alarms.size,
                            )
                        }
                        if (passes >= maxDrainPasses) {
                            return@withLock SenderRefreshOutcome.MorePendingAfterPassCap(
                                passesCompleted = passes,
                                latestState = commit.state,
                            )
                        }
                    }
                    SenderSnapshotCommitResult.RejectedByAccountFence -> {
                        return@withLock SenderRefreshOutcome.SkippedAccountFence
                    }
                    is SenderSnapshotCommitResult.ContradictoryState -> {
                        return@withLock SenderRefreshOutcome.PermanentFailure(
                            error = AppError.Unknown(commit.reason),
                            remainingPending = true,
                        )
                    }
                    is SenderSnapshotCommitResult.PersistenceError -> {
                        return@withLock SenderRefreshOutcome.RetryableFailure(
                            error = AppError.Unknown(
                                commit.cause.message ?: "Failed to persist sender alarm snapshot.",
                            ),
                            remainingPending = true,
                        )
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    private fun checkPreFetchFence(normalizedOwner: String): Long? {
        if (accountTransitionBarrier.isCleanupPending()) return null
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return null
        if (!authUser.equals(normalizedOwner, ignoreCase = true)) return null
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return null
        if (!activeUser.equals(normalizedOwner, ignoreCase = true)) return null
        return accountTransitionBarrier.currentTransitionGeneration()
    }

    private fun classifyFetchFailure(error: AppError): SenderRefreshOutcome = when (error) {
        AppError.Unauthorized,
        AppError.SessionExpired,
        AppError.NotConfigured,
        -> SenderRefreshOutcome.FailedUnauthenticated(error)

        AppError.NetworkUnavailable,
        AppError.Timeout,
        AppError.RateLimited,
        is AppError.Unknown,
        -> SenderRefreshOutcome.RetryableFailure(error, remainingPending = true)

        else -> SenderRefreshOutcome.PermanentFailure(error, remainingPending = true)
    }

    companion object {
        const val DEFAULT_MAX_DRAIN_PASSES = 3
    }
}

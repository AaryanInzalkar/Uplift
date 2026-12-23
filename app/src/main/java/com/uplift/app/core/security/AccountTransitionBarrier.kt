package com.uplift.app.core.security

import kotlinx.coroutines.withTimeoutOrNull

/**
 * Individual local storage cleanup stages executed under [AccountTransitionBarrier].
 * Cleanup across multiple stores is NOT falsely claimed to be ACID-atomic; instead,
 * the barrier persists a dirty marker synchronously before starting and refuses to
 * expose authenticated state until every stage succeeds.
 */
enum class AccountCleanupStage {
    CLEAR_ENCRYPTED_AUTH,
    CLEAR_COIL_CACHES,
    CANCEL_LOCAL_ALARMS,
    CLEAR_ROOM_DB,
    CLEAR_USER_DATASTORE,
    CLEAR_LOCAL_FILES,
}

/**
 * Abstraction for the synchronous barrier flag store so unit tests can verify
 * process death recovery and fail-closed persistence deterministically.
 */
interface BarrierStateStore {
    var isCleanupInProgress: Boolean
    var lastActiveUserId: String?
    var failedStageName: String?

    /** Persists all fields synchronously (e.g. `SharedPreferences.Editor.commit()`). */
    fun commitState(
        cleanupInProgress: Boolean,
        lastActiveUserId: String?,
        failedStageName: String?,
    ): Boolean
}

/**
 * Result of a barrier transition check or logout cleanup pass.
 */
sealed interface BarrierResult {
    data object Clean : BarrierResult
    data class Blocked(
        val failedStage: AccountCleanupStage,
        val cause: Throwable,
    ) : BarrierResult
}

/**
 * Fail-closed account-transition barrier protecting shared devices against
 * cross-account data exposure after partial cleanup or process death.
 */
class AccountTransitionBarrier(
    private val stateStore: BarrierStateStore,
    private val stageRunners: Map<AccountCleanupStage, suspend () -> Unit>,
    private val remoteRevokeTimeoutMs: Long = 4_000L,
) {
    init {
        require(AccountCleanupStage.entries.all { it in stageRunners }) {
            "All AccountCleanupStage runners must be supplied."
        }
    }

    /** Checked by EncryptedSessionManager before emitting any restored session. */
    fun isCleanupPending(): Boolean = stateStore.isCleanupInProgress

    fun lastActiveUserId(): String? = stateStore.lastActiveUserId

    fun failedStage(): AccountCleanupStage? =
        stateStore.failedStageName?.let { name ->
            runCatching { AccountCleanupStage.valueOf(name) }.getOrNull()
        }

    /**
     * Runs on app startup (S-001) BEFORE restoring any session.
     * If a previous logout or account switch died mid-cleanup, retries all stages and
     * keeps access blocked until every stage succeeds.
     */
    suspend fun recoverIfDirtyOnStartup(): BarrierResult {
        if (!stateStore.isCleanupInProgress) {
            return BarrierResult.Clean
        }
        return runCleanupStages(newActiveUserId = null)
    }

    /**
     * Runs during logout:
     * 1. Synchronously commits `cleanup_in_progress = true` BEFORE touching any store.
     * 2. Attempts best-effort server revocation within [remoteRevokeTimeoutMs]; any
     *    network/server error is swallowed so offline users can always log out locally.
     * 3. Executes all 5 local cleanup stages sequentially. Only clears the dirty flag
     *    after EVERY stage succeeds.
     */
    suspend fun beginLogoutAndCleanup(
        bestEffortRemoteRevoke: suspend () -> Unit,
    ): BarrierResult {
        val persisted = stateStore.commitState(
            cleanupInProgress = true,
            lastActiveUserId = stateStore.lastActiveUserId,
            failedStageName = stateStore.failedStageName,
        )
        if (!persisted) {
            return BarrierResult.Blocked(
                failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                cause = IllegalStateException("Unable to persist logout barrier flag synchronously."),
            )
        }

        // Best-effort remote revoke: network failure MUST NOT prevent local logout/cleanup.
        withTimeoutOrNull(remoteRevokeTimeoutMs) {
            runCatching { bestEffortRemoteRevoke() }
        }

        return runCleanupStages(newActiveUserId = null)
    }

    /**
     * Enforces account isolation whenever a session becomes active for [incomingUserId].
     * - If `isCleanupInProgress == true` (interrupted logout/cleanup), fails closed and runs
     *   ALL 5 stages including `CLEAR_ENCRYPTED_AUTH`, clearing `lastActiveUserId`.
     * - If `isCleanupInProgress == false` and a different user previously owned local storage,
     *   synchronously marks dirty and wipes the 4 non-session user-data stages so the newly
     *   authenticated session for [incomingUserId] is preserved while zero previous-account
     *   cached data survives.
     */
    suspend fun ensureReadyForAccount(incomingUserId: String): BarrierResult {
        val previousUser = stateStore.lastActiveUserId

        if (stateStore.isCleanupInProgress) {
            return runCleanupStages(
                stages = AccountCleanupStage.entries,
                newActiveUserId = null,
            )
        }

        if (previousUser == null || previousUser == incomingUserId) {
            if (previousUser != incomingUserId) {
                val committed = stateStore.commitState(
                    cleanupInProgress = false,
                    lastActiveUserId = incomingUserId,
                    failedStageName = null,
                )
                if (!committed) {
                    return BarrierResult.Blocked(
                        failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                        cause = IllegalStateException("Unable to commit active account marker."),
                    )
                }
            }
            return BarrierResult.Clean
        }

        // Clean account switch: mark dirty synchronously BEFORE wiping previous account's caches.
        val persisted = stateStore.commitState(
            cleanupInProgress = true,
            lastActiveUserId = previousUser,
            failedStageName = stateStore.failedStageName,
        )
        if (!persisted) {
            return BarrierResult.Blocked(
                failedStage = AccountCleanupStage.CLEAR_COIL_CACHES,
                cause = IllegalStateException("Unable to persist account-switch barrier flag."),
            )
        }

        return runCleanupStages(
            stages = AccountCleanupStage.entries.filter { it != AccountCleanupStage.CLEAR_ENCRYPTED_AUTH },
            newActiveUserId = incomingUserId,
        )
    }

    private suspend fun runCleanupStages(
        stages: List<AccountCleanupStage> = AccountCleanupStage.entries,
        newActiveUserId: String?,
    ): BarrierResult {
        for (stage in stages) {
            val runner = stageRunners.getValue(stage)
            try {
                runner()
            } catch (t: Throwable) {
                stateStore.commitState(
                    cleanupInProgress = true,
                    lastActiveUserId = stateStore.lastActiveUserId,
                    failedStageName = stage.name,
                )
                return BarrierResult.Blocked(failedStage = stage, cause = t)
            }
        }

        val cleared = stateStore.commitState(
            cleanupInProgress = false,
            lastActiveUserId = newActiveUserId,
            failedStageName = null,
        )
        return if (cleared) {
            BarrierResult.Clean
        } else {
            BarrierResult.Blocked(
                failedStage = stages.last(),
                cause = IllegalStateException("Cleanup succeeded but clearing barrier flag failed."),
            )
        }
    }
}

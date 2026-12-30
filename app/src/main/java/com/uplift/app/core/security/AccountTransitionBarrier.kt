package com.uplift.app.core.security

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    private val cleanupPersistenceLock = Mutex()
    private val transitionGeneration = AtomicLong(0L)
    private val pendingLogoutTransitions = AtomicInteger(0)

    init {
        require(AccountCleanupStage.entries.all { it in stageRunners }) {
            "All AccountCleanupStage runners must be supplied."
        }
    }

    /** Checked by EncryptedSessionManager before emitting any restored session. */
    fun isCleanupPending(): Boolean = stateStore.isCleanupInProgress

    fun lastActiveUserId(): String? = stateStore.lastActiveUserId

    /** Monotonically incremented whenever logout, account switch, or cleanup begins. */
    fun currentTransitionGeneration(): Long = transitionGeneration.get()

    /**
     * Runs a synchronous persistence operation ONLY when no cleanup is active, the barrier's
     * transition generation is unchanged, and the active owner still matches [expectedUserId].
     *
     * Serialized with [runCleanupStages] via [cleanupPersistenceLock] so an in-flight registration
     * can never persist stale account data after cleanup completes or erase a newer account.
     *
     * Returns `null` without invoking [block] if any invariant fails.
     */
    suspend fun <T> withCleanAccountFence(
        expectedUserId: String,
        expectedGeneration: Long,
        block: () -> T,
    ): T? {
        val normalized = expectedUserId.trim()
        if (normalized.isEmpty()) return null
        return cleanupPersistenceLock.withLock {
            if (pendingLogoutTransitions.get() > 0) return@withLock null
            if (stateStore.isCleanupInProgress) return@withLock null
            if (transitionGeneration.get() != expectedGeneration) return@withLock null
            val lastActive = stateStore.lastActiveUserId?.trim()
            if (lastActive != null && !lastActive.equals(normalized, ignoreCase = true)) return@withLock null
            block()
        }
    }

    /**
     * Suspending counterpart to [withCleanAccountFence] for atomic Room persistence.
     *
     * Global lock order invariant:
     * `cleanupPersistenceLock` -> `RemoteAlarmStateLockManager.cleanupGate` (shared) -> Room.
     * NEVER perform network I/O inside [block].
     *
     * When [requireExactActiveUser] is `true` (default), `lastActiveUserId` MUST be non-null
     * and match [expectedUserId] case-insensitively. Returns `null` without invoking [block]
     * if cleanup is pending, a logout transition is in flight, [expectedGeneration] is stale,
     * or the active account does not match.
     */
    suspend fun <T> withCleanAccountFenceSuspend(
        expectedUserId: String,
        expectedGeneration: Long,
        requireExactActiveUser: Boolean = true,
        block: suspend () -> T,
    ): T? {
        val normalized = expectedUserId.trim()
        if (normalized.isEmpty()) return null
        return cleanupPersistenceLock.withLock {
            if (pendingLogoutTransitions.get() > 0) return@withLock null
            if (stateStore.isCleanupInProgress) return@withLock null
            if (transitionGeneration.get() != expectedGeneration) return@withLock null
            val lastActive = stateStore.lastActiveUserId?.trim()
            val ownerValid = if (requireExactActiveUser) {
                lastActive != null && lastActive.equals(normalized, ignoreCase = true)
            } else {
                lastActive == null || lastActive.equals(normalized, ignoreCase = true)
            }
            if (!ownerValid) return@withLock null
            block()
        }
    }

    fun failedStage(): AccountCleanupStage? =
        stateStore.failedStageName?.let { name ->
            runCatching { AccountCleanupStage.valueOf(name) }.getOrNull()
        }

    /**
     * Runs on app startup (S-001) BEFORE restoring any session.
     * If a previous logout or account switch died mid-cleanup, retries all stages and
     * keeps access blocked until every stage succeeds.
     */
    suspend fun recoverIfDirtyOnStartup(): BarrierResult = cleanupPersistenceLock.withLock {
        if (pendingLogoutTransitions.get() > 0) {
            return@withLock BarrierResult.Blocked(
                failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                cause = IllegalStateException("Another account transition is still pending."),
            )
        }
        if (!stateStore.isCleanupInProgress) {
            return@withLock BarrierResult.Clean
        }
        runCleanupStagesLocked(newActiveUserId = null)
    }

    /**
     * Runs during logout:
     * 1. Under [cleanupPersistenceLock], synchronously commits `cleanup_in_progress = true`
     *    BEFORE touching any store, increments [transitionGeneration], and registers the
     *    in-flight logout transition.
     * 2. Outside [cleanupPersistenceLock], attempts best-effort server revocation within
     *    [remoteRevokeTimeoutMs]; any network/server error is swallowed so offline users can
     *    always log out locally.
     * 3. Under [cleanupPersistenceLock], unregisters this transition. If another logout
     *    transition is still pending, keeps the barrier dirty and returns Blocked. Otherwise
     *    executes all local cleanup stages sequentially and clears the dirty flag only after
     *    EVERY stage succeeds.
     */
    suspend fun beginLogoutAndCleanup(
        bestEffortRemoteRevoke: suspend () -> Unit,
    ): BarrierResult {
        var logoutRegistered = false
        try {
            val dirtyError = cleanupPersistenceLock.withLock {
                val persisted = stateStore.commitState(
                    cleanupInProgress = true,
                    lastActiveUserId = stateStore.lastActiveUserId,
                    failedStageName = stateStore.failedStageName,
                )
                if (!persisted) {
                    return@withLock BarrierResult.Blocked(
                        failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                        cause = IllegalStateException("Unable to persist logout barrier flag synchronously."),
                    )
                }
                transitionGeneration.incrementAndGet()
                pendingLogoutTransitions.incrementAndGet()
                logoutRegistered = true
                null
            }
            if (dirtyError != null) {
                return dirtyError
            }

            // Best-effort remote revoke: network failure MUST NOT prevent local logout/cleanup.
            // Kept outside cleanupPersistenceLock so network I/O never stalls other state checks.
            withTimeoutOrNull(remoteRevokeTimeoutMs) {
                runCatching { bestEffortRemoteRevoke() }
            }

            return cleanupPersistenceLock.withLock {
                val remainingAfterSelf = pendingLogoutTransitions.decrementAndGet()
                logoutRegistered = false
                if (remainingAfterSelf > 0) {
                    stateStore.commitState(
                        cleanupInProgress = true,
                        lastActiveUserId = stateStore.lastActiveUserId,
                        failedStageName = stateStore.failedStageName,
                    )
                    return@withLock BarrierResult.Blocked(
                        failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                        cause = IllegalStateException("Another account transition is still pending."),
                    )
                }
                runCleanupStagesLocked(
                    stages = AccountCleanupStage.entries,
                    newActiveUserId = null,
                )
            }
        } finally {
            if (logoutRegistered) {
                pendingLogoutTransitions.decrementAndGet()
            }
        }
    }

    /**
     * Enforces account isolation whenever a session becomes active for [incomingUserId].
     * - Synchronized on [cleanupPersistenceLock] so concurrent transitions cannot overwrite
     *   each other's dirty flag or `lastActiveUserId`.
     * - If another logout transition is still pending (e.g. awaiting best-effort remote revoke),
     *   fails closed immediately without touching `isCleanupInProgress` or `lastActiveUserId`.
     * - If `isCleanupInProgress == true` (interrupted logout/cleanup), fails closed and runs
     *   ALL stages including `CLEAR_ENCRYPTED_AUTH`, clearing `lastActiveUserId`.
     * - If `isCleanupInProgress == false` and a different user previously owned local storage,
     *   synchronously marks dirty and wipes the non-session user-data stages so the newly
     *   authenticated session for [incomingUserId] is preserved while zero previous-account
     *   cached data survives.
     */
    suspend fun ensureReadyForAccount(incomingUserId: String): BarrierResult =
        cleanupPersistenceLock.withLock {
            if (pendingLogoutTransitions.get() > 0) {
                return@withLock BarrierResult.Blocked(
                    failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                    cause = IllegalStateException("Another account transition is still pending."),
                )
            }

            val previousUser = stateStore.lastActiveUserId

            if (stateStore.isCleanupInProgress) {
                return@withLock runCleanupStagesLocked(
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
                        return@withLock BarrierResult.Blocked(
                            failedStage = AccountCleanupStage.CLEAR_ENCRYPTED_AUTH,
                            cause = IllegalStateException("Unable to commit active account marker."),
                        )
                    }
                }
                return@withLock BarrierResult.Clean
            }

            // Clean account switch: mark dirty synchronously BEFORE wiping previous account's caches.
            val persisted = stateStore.commitState(
                cleanupInProgress = true,
                lastActiveUserId = previousUser,
                failedStageName = stateStore.failedStageName,
            )
            if (!persisted) {
                return@withLock BarrierResult.Blocked(
                    failedStage = AccountCleanupStage.CLEAR_COIL_CACHES,
                    cause = IllegalStateException("Unable to persist account-switch barrier flag."),
                )
            }
            transitionGeneration.incrementAndGet()

            runCleanupStagesLocked(
                stages = AccountCleanupStage.entries.filter { it != AccountCleanupStage.CLEAR_ENCRYPTED_AUTH },
                newActiveUserId = incomingUserId,
            )
        }

    /** Caller MUST already hold [cleanupPersistenceLock]. */
    private suspend fun runCleanupStagesLocked(
        stages: List<AccountCleanupStage> = AccountCleanupStage.entries,
        newActiveUserId: String?,
    ): BarrierResult {
        transitionGeneration.incrementAndGet()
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

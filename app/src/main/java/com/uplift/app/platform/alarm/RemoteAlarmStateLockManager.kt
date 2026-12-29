package com.uplift.app.platform.alarm

import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * Serializes all remote-alarm state transitions, scheduler mutations, reconciliation passes,
 * and recovery actions per `alarmId`, while coordinating exclusively against account cleanup
 * via [CoroutineReadWriteGate].
 *
 * Ownership enforcement uses a pure phase-based [CopyableThreadContextElement] with
 * zero `ThreadLocal` state:
 * - [ElementPhase.INSTALLING]: private initial phase promoted once to [ElementPhase.ACTIVE]
 *   during `withContext(...)` entry.
 * - [ElementPhase.ACTIVE]: valid only in the lock-owning coroutine across `suspend` points
 *   and dispatcher switches (`withContext(Dispatchers.IO)` etc.).
 * - [ElementPhase.REVOKED_CHILD]: stripped automatically on child coroutine creation
 *   (`launch`, `async`, `produce`) and on attempts to forward an existing `ACTIVE` element
 *   (e.g., `launch(currentCoroutineContext())`).
 *
 * Lock ordering invariant:
 * 1. Acquire [cleanupGate] (shared for [withAlarmLock], exclusive for [withExclusiveCleanupLock]).
 * 2. Acquire per-alarm [Mutex] (only under shared gate).
 * Cleanup hooks and `CLEAR_ROOM_DB` acquire the exclusive gate and must never call [withAlarmLock].
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
@Singleton
class RemoteAlarmStateLockManager @Inject constructor() {

    sealed interface AlarmLockToken {
        val alarmId: String
    }

    private class LiveToken(
        override val alarmId: String,
        val leaseId: Long,
        private val active: AtomicBoolean = AtomicBoolean(true),
    ) : AlarmLockToken {
        fun isActive(): Boolean = active.get()
        fun invalidate() {
            active.set(false)
        }
    }

    private enum class ElementPhase {
        INSTALLING,
        ACTIVE,
        REVOKED_CHILD,
    }

    private object OwnershipKey : CoroutineContext.Key<AlarmLockOwnershipElement>

    private inner class AlarmLockOwnershipElement(
        val ownedLease: LiveToken?,
        val phase: ElementPhase,
    ) : CopyableThreadContextElement<Unit> {

        override val key: CoroutineContext.Key<*> get() = OwnershipKey

        // Initial `withContext(INSTALLING)` calls copyForChild(), promoting INSTALLING -> ACTIVE
        // once for the owning critical section. Any child coroutine created from ACTIVE calls
        // copyForChild() again and is demoted to REVOKED_CHILD(null).
        override fun copyForChild(): CopyableThreadContextElement<Unit> = when (phase) {
            ElementPhase.INSTALLING -> AlarmLockOwnershipElement(
                ownedLease = ownedLease,
                phase = ElementPhase.ACTIVE,
            )
            ElementPhase.ACTIVE,
            ElementPhase.REVOKED_CHILD,
            -> AlarmLockOwnershipElement(
                ownedLease = null,
                phase = ElementPhase.REVOKED_CHILD,
            )
        }

        // When both originalContext and addedContext contain OwnershipKey:
        // - Only a freshly minted INSTALLING element (private to withAlarmLock) promotes to ACTIVE.
        // - Forwarding an existing ACTIVE element (e.g., `launch(currentCoroutineContext())`) is
        //   stripped to REVOKED_CHILD(null).
        override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext {
            val incoming = overwritingElement as? AlarmLockOwnershipElement
            return if (incoming != null && incoming.phase == ElementPhase.INSTALLING) {
                AlarmLockOwnershipElement(
                    ownedLease = incoming.ownedLease,
                    phase = ElementPhase.ACTIVE,
                )
            } else {
                AlarmLockOwnershipElement(
                    ownedLease = null,
                    phase = ElementPhase.REVOKED_CHILD,
                )
            }
        }

        // Pure CoroutineContext-based check; no ThreadLocal shortcut.
        override fun updateThreadContext(context: CoroutineContext) = Unit
        override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) = Unit
    }

    private val cleanupGate = CoroutineReadWriteGate()
    private val alarmMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeTokens = ConcurrentHashMap<String, LiveToken>()
    private val leaseCounter = AtomicLong(0L)

    suspend fun <T> withAlarmLock(
        alarmId: String,
        block: suspend (AlarmLockToken) -> T,
    ): T {
        require(alarmId.isNotBlank()) { "alarmId must not be blank" }
        return cleanupGate.withSharedLock {
            val mutex = alarmMutexes.computeIfAbsent(alarmId) { Mutex() }
            mutex.withLock {
                val token = LiveToken(
                    alarmId = alarmId,
                    leaseId = leaseCounter.incrementAndGet(),
                )
                activeTokens[alarmId] = token
                try {
                    withContext(
                        AlarmLockOwnershipElement(
                            ownedLease = token,
                            phase = ElementPhase.INSTALLING,
                        ),
                    ) {
                        block(token)
                    }
                } finally {
                    token.invalidate()
                    activeTokens.remove(alarmId, token)
                }
            }
        }
    }

    /**
     * Acquires the shared reader side of [cleanupGate] without taking any per-alarm mutex.
     * Used by non-alarm-specific Room persistence (e.g., sender remote-alarm cache commits)
     * that must be mutually exclusive with [withExclusiveCleanupLock] during `CLEAR_ROOM_DB`.
     *
     * Global lock order invariant:
     * `AccountTransitionBarrier.cleanupPersistenceLock` -> [withSharedCleanupLock] -> Room.
     * NEVER perform network I/O inside [block].
     */
    suspend fun <T> withSharedCleanupLock(block: suspend () -> T): T =
        cleanupGate.withSharedLock(block)

    suspend fun <T> withExclusiveCleanupLock(block: suspend () -> T): T =
        cleanupGate.withExclusiveLock(block)

    /**
     * Suspend-only verification executed before guarded Room mutations and before every
     * [RemoteAlarmSchedulerGate] or locked trigger/recovery operation.
     */
    suspend fun assertActiveToken(token: AlarmLockToken, expectedAlarmId: String) {
        val live = token as? LiveToken
            ?: throw IllegalStateException(
                "Forged AlarmLockToken rejected for alarmId=$expectedAlarmId",
            )
        val elem = currentCoroutineContext()[OwnershipKey]
        if (
            live.alarmId != expectedAlarmId ||
            !live.isActive() ||
            activeTokens[expectedAlarmId] !== live ||
            elem == null ||
            elem.phase != ElementPhase.ACTIVE ||
            elem.ownedLease !== live
        ) {
            throw IllegalStateException(
                "Unauthorized, transferred, expired, or mismatched AlarmLockToken for alarmId=$expectedAlarmId",
            )
        }
    }
}

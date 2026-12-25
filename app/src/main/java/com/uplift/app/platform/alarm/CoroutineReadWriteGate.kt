package com.uplift.app.platform.alarm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Writer-preferring coroutine read-write gate coordinating shared per-alarm operations
 * against exclusive account-cleanup operations without blocking threads or using `ThreadLocal`.
 *
 * Cancellation and release transitions run under [NonCancellable] so waiter counts
 * and active flags never leak.
 */
class CoroutineReadWriteGate {
    private val stateMutex = Mutex()
    private var activeReaders = 0
    private var exclusiveActive = false
    private var exclusiveWaiters = 0
    private val readerWaiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val writerWaiters = ArrayDeque<CompletableDeferred<Unit>>()

    suspend fun <T> withSharedLock(block: suspend () -> T): T {
        acquireShared()
        try {
            return block()
        } finally {
            withContext(NonCancellable) { releaseShared() }
        }
    }

    suspend fun <T> withExclusiveLock(block: suspend () -> T): T {
        acquireExclusive()
        try {
            return block()
        } finally {
            withContext(NonCancellable) { releaseExclusive() }
        }
    }

    private suspend fun acquireShared() {
        while (true) {
            var waiter: CompletableDeferred<Unit>? = null
            stateMutex.withLock {
                if (!exclusiveActive && exclusiveWaiters == 0) {
                    activeReaders++
                    return
                }
                waiter = CompletableDeferred()
                readerWaiters.addLast(waiter!!)
            }
            try {
                waiter!!.await()
            } catch (c: CancellationException) {
                withContext(NonCancellable) {
                    stateMutex.withLock { readerWaiters.remove(waiter) }
                }
                throw c
            }
        }
    }

    private suspend fun releaseShared() {
        stateMutex.withLock {
            activeReaders--
            wakeNextLocked()
        }
    }

    private suspend fun acquireExclusive() {
        var countedAsWaiter = false
        try {
            while (true) {
                var waiter: CompletableDeferred<Unit>? = null
                stateMutex.withLock {
                    if (!countedAsWaiter) {
                        exclusiveWaiters++
                        countedAsWaiter = true
                    }
                    if (!exclusiveActive && activeReaders == 0) {
                        exclusiveWaiters--
                        countedAsWaiter = false
                        exclusiveActive = true
                        return
                    }
                    waiter = CompletableDeferred()
                    writerWaiters.addLast(waiter!!)
                }
                try {
                    waiter!!.await()
                } catch (c: CancellationException) {
                    withContext(NonCancellable) {
                        stateMutex.withLock {
                            writerWaiters.remove(waiter)
                            if (countedAsWaiter) {
                                exclusiveWaiters--
                                countedAsWaiter = false
                            }
                            wakeNextLocked()
                        }
                    }
                    throw c
                }
            }
        } catch (t: Throwable) {
            if (countedAsWaiter) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        if (countedAsWaiter) {
                            exclusiveWaiters--
                            countedAsWaiter = false
                        }
                        wakeNextLocked()
                    }
                }
            }
            throw t
        }
    }

    private suspend fun releaseExclusive() {
        stateMutex.withLock {
            exclusiveActive = false
            wakeNextLocked()
        }
    }

    /**
     * Hands off the gate when no exclusive writer is active:
     * - If no readers are active and another exclusive writer is queued, wake the next writer.
     * - Otherwise, if no exclusive writers are waiting, wake all queued readers.
     *
     * Must be called while holding [stateMutex].
     */
    private fun wakeNextLocked() {
        if (exclusiveActive) return
        if (activeReaders == 0 && writerWaiters.isNotEmpty()) {
            writerWaiters.removeFirst().complete(Unit)
        } else if (exclusiveWaiters == 0) {
            while (readerWaiters.isNotEmpty()) {
                readerWaiters.removeFirst().complete(Unit)
            }
        }
    }
}

@file:OptIn(
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.uplift.app.platform.alarm

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.core.security.BarrierStateStore

import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager.AlarmLockToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

class RemoteAlarmStateLockManagerTest {

    private fun forgedToken(alarmId: String): AlarmLockToken = Proxy.newProxyInstance(
        AlarmLockToken::class.java.classLoader,
        arrayOf(AlarmLockToken::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAlarmId" -> alarmId
            "toString" -> "ForgedToken($alarmId)"
            "hashCode" -> alarmId.hashCode()
            "equals" -> false
            else -> null
        }
    } as AlarmLockToken

    private object OtherCopyKey : CoroutineContext.Key<OtherCopyableElement>
    private class OtherCopyableElement(val tag: String) : CopyableThreadContextElement<String?> {
        override val key: CoroutineContext.Key<*> get() = OtherCopyKey
        override fun copyForChild(): CopyableThreadContextElement<String?> = OtherCopyableElement(tag)
        override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext =
            overwritingElement
        override fun updateThreadContext(context: CoroutineContext): String? = null
        override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {}
    }

    private suspend fun assertThrowsIllegalState(label: String, block: suspend () -> Unit) {
        val threw = try {
            block()
            false
        } catch (_: IllegalStateException) {
            true
        }
        assertTrue("$label: expected IllegalStateException", threw)
    }

    @Test
    fun r0_initialOwnershipInstallation_succeedsFromRootAndRevokedChild() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        lockManager.withAlarmLock("r0") { token ->
            lockManager.assertActiveToken(token, "r0")
        }
        lockManager.withAlarmLock("r0-parent") { _ ->
            val childJob = launch(Dispatchers.Default) {
                lockManager.withAlarmLock("r0-child") { childToken ->
                    lockManager.assertActiveToken(childToken, "r0-child")
                }
            }
            childJob.join()
        }
    }

    @Test
    fun o1_childCoroutinesRejectedWhileOwnerHoldsLock() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        lockManager.withAlarmLock("o1") { token ->
            val c1 = launch(Dispatchers.Default) {
                assertThrowsIllegalState("launch(Default)") { lockManager.assertActiveToken(token, "o1") }
            }
            val c2 = async(Dispatchers.IO) {
                assertThrowsIllegalState("async(IO)") { lockManager.assertActiveToken(token, "o1") }
            }
            val c3 = launch(Dispatchers.Unconfined) {
                assertThrowsIllegalState("launch(Unconfined)") { lockManager.assertActiveToken(token, "o1") }
            }
            val stolenCtx = currentCoroutineContext()
            val c4 = launch(stolenCtx) {
                assertThrowsIllegalState("launch(currentCoroutineContext)") {
                    lockManager.assertActiveToken(token, "o1")
                }
            }
            c1.join()
            c2.await()
            c3.join()
            c4.join()
            // Owner remains authorized after children fail.
            lockManager.assertActiveToken(token, "o1")
        }
    }

    @Test
    fun o2_unrelatedCoroutineAndRawThreadRejectedWhileOwnerHoldsLock() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        val tokenCh = Channel<AlarmLockToken>(1)
        val releaseOwner = CompletableDeferred<Unit>()
        val ownerJob = launch(Dispatchers.Default) {
            lockManager.withAlarmLock("o2") { token ->
                tokenCh.send(token)
                releaseOwner.await()
            }
        }
        val leakedToken = tokenCh.receive()

        val unrelatedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        unrelatedScope.launch {
            assertThrowsIllegalState("unrelated coroutine") {
                lockManager.assertActiveToken(leakedToken, "o2")
            }
        }.join()
        unrelatedScope.cancel()

        var rawThreadRejected = false
        val rawThread = Thread {
            rawThreadRejected = runBlocking {
                try {
                    lockManager.assertActiveToken(leakedToken, "o2")
                    false
                } catch (_: IllegalStateException) {
                    true
                }
            }
        }
        rawThread.start()
        rawThread.join()
        assertTrue("raw thread must be rejected", rawThreadRejected)

        releaseOwner.complete(Unit)
        ownerJob.join()
    }

    @Test
    fun o3_ownerRemainsAuthorizedAcrossSuspendAndDispatcherSwitches() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        lockManager.withAlarmLock("o3") { token ->
            val startThread = Thread.currentThread().name
            delay(10)
            yield()
            lockManager.assertActiveToken(token, "o3")
            var ioThread = ""
            withContext(Dispatchers.IO) {
                ioThread = Thread.currentThread().name
                delay(5)
                lockManager.assertActiveToken(token, "o3")
            }
            assertTrue("expected thread switch to IO", ioThread != startThread)
            withContext(Dispatchers.Default + OtherCopyableElement("mdc")) {
                lockManager.assertActiveToken(token, "o3")
            }
            withContext(Dispatchers.Unconfined) {
                lockManager.assertActiveToken(token, "o3")
            }
        }
    }

    @Test
    fun o4_nestedLockAwareInternalCallsSucceedWithoutDeadlock() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        suspend fun innerSchedulerGate(token: AlarmLockToken, id: String) {
            lockManager.assertActiveToken(token, id)
            withContext(Dispatchers.IO) { lockManager.assertActiveToken(token, id) }
        }
        suspend fun handleAlarmTriggeredLocked(token: AlarmLockToken, id: String) {
            lockManager.assertActiveToken(token, id)
            innerSchedulerGate(token, id)
        }
        withTimeout(2_000L) {
            lockManager.withAlarmLock("o4") { token -> handleAlarmTriggeredLocked(token, "o4") }
        }
    }

    @Test
    fun a1_forgedTokenRejectedBySealedBoundaryAndJvmProxy() = runBlocking {
        // Verify compile-time + JVM-runtime sealed boundary prevents external subtypes and proxies.
        val tokenClass = AlarmLockToken::class.java
        assertTrue("AlarmLockToken must be JVM-sealed", tokenClass.isSealed)
        val permitted = tokenClass.permittedSubclasses?.map { it.simpleName }
        assertEquals(listOf("LiveToken"), permitted)

        val proxyBlocked = runCatching { forgedToken("a1") }.exceptionOrNull() is IllegalArgumentException
        assertTrue("JVM Proxy must reject sealed AlarmLockToken forgery", proxyBlocked)
    }

    @Test
    fun a2_o5_escapedTokenRejectedAfterRelease() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        var escaped: AlarmLockToken? = null
        lockManager.withAlarmLock("a2") { token -> escaped = token }
        assertThrowsIllegalState("escaped idle") { lockManager.assertActiveToken(escaped!!, "a2") }
        lockManager.withAlarmLock("a2") { freshToken ->
            lockManager.assertActiveToken(freshToken, "a2")
            assertThrowsIllegalState("escaped under fresh lease") {
                lockManager.assertActiveToken(escaped!!, "a2")
            }
        }
    }

    @Test
    fun a3_tokenReusedForDifferentAlarmRejected() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        lockManager.withAlarmLock("a3-one") { tokenA ->
            assertThrowsIllegalState("wrong alarmId") { lockManager.assertActiveToken(tokenA, "a3-two") }
        }
    }

    @Test
    fun a4_tokenInvalidatedOnExceptionAndCancellation() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()

        var excToken: AlarmLockToken? = null
        val caught = try {
            lockManager.withAlarmLock("a4-exc") { token ->
                excToken = token
                throw RuntimeException("boom")
            }
            false
        } catch (_: RuntimeException) {
            true
        }
        assertTrue(caught)
        assertThrowsIllegalState("after exception") { lockManager.assertActiveToken(excToken!!, "a4-exc") }
        lockManager.withAlarmLock("a4-exc") { lockManager.assertActiveToken(it, "a4-exc") }

        var cancelToken: AlarmLockToken? = null
        val entered = CompletableDeferred<Unit>()
        val cancelJob = launch(Dispatchers.Default) {
            lockManager.withAlarmLock("a4-cancel") { token ->
                cancelToken = token
                entered.complete(Unit)
                delay(10_000L)
            }
        }
        entered.await()
        cancelJob.cancelAndJoin()
        assertThrowsIllegalState("after cancellation") {
            lockManager.assertActiveToken(cancelToken!!, "a4-cancel")
        }
        lockManager.withAlarmLock("a4-cancel") { lockManager.assertActiveToken(it, "a4-cancel") }
    }

    @Test
    fun a5_concurrentCleanupVsAlarmOperations_deadlockFreeZeroOverlaps() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        val activeAlarmOps = AtomicInteger(0)
        val activeCleanups = AtomicInteger(0)
        val overlapViolations = AtomicInteger(0)
        withTimeout(5_000L) {
            val jobs = mutableListOf<Job>()
            repeat(10) { idx ->
                jobs += launch(Dispatchers.Default) {
                    repeat(15) {
                        val id = "alarm-${idx % 5}"
                        lockManager.withAlarmLock(id) { token ->
                            activeAlarmOps.incrementAndGet()
                            if (activeCleanups.get() > 0) overlapViolations.incrementAndGet()
                            lockManager.assertActiveToken(token, id)
                            delay(2)
                            if (activeCleanups.get() > 0) overlapViolations.incrementAndGet()
                            activeAlarmOps.decrementAndGet()
                        }
                    }
                }
            }
            repeat(4) {
                jobs += launch(Dispatchers.Default) {
                    delay(5)
                    lockManager.withExclusiveCleanupLock {
                        activeCleanups.incrementAndGet()
                        if (activeAlarmOps.get() > 0) overlapViolations.incrementAndGet()
                        delay(5)
                        if (activeAlarmOps.get() > 0) overlapViolations.incrementAndGet()
                        activeCleanups.decrementAndGet()
                    }
                }
            }
            jobs.joinAll()
        }
        assertEquals(0, overlapViolations.get())
    }

    @Test
    fun a6_cancelledWokenWriter_handsOffToSecondQueuedWriterAndSubsequentReaders() = runBlocking {
        // Deterministic single-threaded gate test:
        // R1 holds shared lock -> W1 & W2 queue as writers -> R2 queues behind writers ->
        // R1 releases (popping & completing W1) -> W1 is cancelled BEFORE resuming ->
        // W2 MUST still acquire exclusive lock and complete, followed by R2.
        val gate = CoroutineReadWriteGate()
        val events = mutableListOf<String>()
        val r1Entered = CompletableDeferred<Unit>()
        val releaseR1 = CompletableDeferred<Unit>()

        withTimeout(2_000L) {
            lateinit var w1: Job
            val r1 = launch {
                gate.withSharedLock {
                    events += "r1_enter"
                    r1Entered.complete(Unit)
                    releaseR1.await()
                    events += "r1_exit"
                }
                // Deterministic on runBlocking's single-threaded EventLoop:
                // releaseShared() just popped & completed W1's waiter deferred and queued W1
                // onto the event loop, BEFORE W1 has had a turn to resume from waiter.await().
                w1.cancel()
            }
            r1Entered.await()

            w1 = launch {
                gate.withExclusiveLock {
                    events += "w1_unexpected"
                }
            }
            yield() // Ensure W1 queues first in writerWaiters.

            val w2 = launch {
                gate.withExclusiveLock {
                    events += "w2_enter"
                    yield()
                    events += "w2_exit"
                }
            }
            yield() // Ensure W2 queues second in writerWaiters.

            val r2 = launch {
                gate.withSharedLock {
                    events += "r2_enter"
                }
            }
            yield() // Ensure R2 queues behind W1 & W2 in readerWaiters.

            releaseR1.complete(Unit)
            r1.join()
            w1.join()
            w2.join()
            r2.join()
        }

        assertEquals(
            listOf("r1_enter", "r1_exit", "w2_enter", "w2_exit", "r2_enter"),
            events,
        )

        // Also exercise the same cancelled-first-writer scenario through RemoteAlarmStateLockManager.
        val lockManager = RemoteAlarmStateLockManager()
        val lmEvents = mutableListOf<String>()
        val lmR1Entered = CompletableDeferred<Unit>()
        val lmReleaseR1 = CompletableDeferred<Unit>()

        withTimeout(2_000L) {
            lateinit var lmW1: Job
            val lmR1 = launch {
                lockManager.withAlarmLock("a6") { token ->
                    lockManager.assertActiveToken(token, "a6")
                    lmEvents += "r1"
                    lmR1Entered.complete(Unit)
                    lmReleaseR1.await()
                }
                // Same deterministic post-release, pre-W1-resume cancellation on the event loop.
                lmW1.cancel()
            }
            lmR1Entered.await()

            lmW1 = launch {
                lockManager.withExclusiveCleanupLock {
                    lmEvents += "w1_unexpected"
                }
            }
            yield()
            val lmW2 = launch {
                lockManager.withExclusiveCleanupLock {
                    lmEvents += "w2"
                }
            }
            yield()
            val lmR2 = launch {
                lockManager.withAlarmLock("a6") { token ->
                    lockManager.assertActiveToken(token, "a6")
                    lmEvents += "r2"
                }
            }
            yield()

            lmReleaseR1.complete(Unit)
            lmR1.join()
            lmW1.join()
            lmW2.join()
            lmR2.join()
        }

        assertEquals(listOf("r1", "w2", "r2"), lmEvents)
    }

    @Test
    fun a7_withSharedCleanupLock_allowsReadersExcludesCleanupAndPreservesGlobalLockOrder() = runBlocking {
        val lockManager = RemoteAlarmStateLockManager()
        val activeShared = AtomicInteger(0)
        val activeExclusive = AtomicInteger(0)
        val overlapViolations = AtomicInteger(0)
        val bothSharedActive = CompletableDeferred<Unit>()
        val releaseShared = CompletableDeferred<Unit>()

        // Prove withSharedCleanupLock runs concurrently with withAlarmLock (both readers).
        withTimeout(5_000L) {
            val r1 = launch(Dispatchers.Default) {
                lockManager.withSharedCleanupLock {
                    if (activeShared.incrementAndGet() >= 2) bothSharedActive.complete(Unit)
                    releaseShared.await()
                    activeShared.decrementAndGet()
                }
            }
            val r2 = launch(Dispatchers.Default) {
                lockManager.withAlarmLock("a7") { token ->
                    lockManager.assertActiveToken(token, "a7")
                    if (activeShared.incrementAndGet() >= 2) bothSharedActive.complete(Unit)
                    bothSharedActive.await()
                    releaseShared.complete(Unit)
                    activeShared.decrementAndGet()
                }
            }
            r1.join()
            r2.join()
        }

        // Combined global lock-order stress test:
        //   AccountTransitionBarrier.withCleanAccountFenceSuspend -> lockManager.withSharedCleanupLock
        //   racing concurrent AccountTransitionBarrier.ensureReadyForAccount / CLEAR_ROOM_DB
        //   -> lockManager.withExclusiveCleanupLock
        val store = object : BarrierStateStore {
            @Volatile override var isCleanupInProgress: Boolean = false
            @Volatile override var lastActiveUserId: String? = "user-a"
            @Volatile override var failedStageName: String? = null
            override fun commitState(
                cleanupInProgress: Boolean,
                lastActiveUserId: String?,
                failedStageName: String?,
            ): Boolean {
                isCleanupInProgress = cleanupInProgress
                this.lastActiveUserId = lastActiveUserId
                this.failedStageName = failedStageName
                return true
            }
        }
        val writesAfterCleanup = AtomicInteger(0)
        val cleanupCompleted = java.util.concurrent.atomic.AtomicBoolean(false)
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        lockManager.withExclusiveCleanupLock {
                            activeExclusive.incrementAndGet()
                            if (activeShared.get() > 0) overlapViolations.incrementAndGet()
                            delay(5)
                            cleanupCompleted.set(true)
                            if (activeShared.get() > 0) overlapViolations.incrementAndGet()
                            activeExclusive.decrementAndGet()
                        }
                    }
                }
            },
        )
        val initialGen = barrier.currentTransitionGeneration()

        withTimeout(5_000L) {
            val jobs = mutableListOf<Job>()
            repeat(8) {
                jobs += launch(Dispatchers.Default) {
                    repeat(10) {
                        barrier.withCleanAccountFenceSuspend("user-a", initialGen) {
                            lockManager.withSharedCleanupLock {
                                activeShared.incrementAndGet()
                                if (activeExclusive.get() > 0) overlapViolations.incrementAndGet()
                                if (cleanupCompleted.get()) writesAfterCleanup.incrementAndGet()
                                delay(2)
                                if (activeExclusive.get() > 0) overlapViolations.incrementAndGet()
                                activeShared.decrementAndGet()
                            }
                        }
                    }
                }
            }
            val switchJob = launch(Dispatchers.Default) {
                delay(4)
                val res = barrier.ensureReadyForAccount("user-b")
                assertEquals(BarrierResult.Clean, res)
            }
            jobs.joinAll()
            switchJob.join()
        }

        assertEquals(0, overlapViolations.get())
        assertEquals(0, writesAfterCleanup.get())
        assertEquals("user-b", store.lastActiveUserId)
    }
}

package com.uplift.app.core.security

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AccountTransitionBarrierTest {

    private class InMemoryBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
        var commitCount: Int = 0,
        var failCommits: Boolean = false,
    ) : BarrierStateStore {
        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            commitCount++
            if (failCommits) return false
            this.isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    @Test
    fun logout_succeedsEvenWhenRemoteRevokeThrowsOrFails() = runTest {
        val store = InMemoryBarrierStore(lastActiveUserId = "user-a")
        val executed = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { executed += stage }
            },
        )

        val result = barrier.beginLogoutAndCleanup {
            throw IOException("Network unreachable")
        }

        assertEquals(BarrierResult.Clean, result)
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
        assertNull(store.failedStageName)
        assertEquals(AccountCleanupStage.entries, executed)
    }

    @Test
    fun logout_failsClosedAtEveryIndividualCleanupStage() = runTest {
        for (failingStage in AccountCleanupStage.entries) {
            val store = InMemoryBarrierStore(lastActiveUserId = "user-a")
            val executed = mutableListOf<AccountCleanupStage>()
            val barrier = AccountTransitionBarrier(
                stateStore = store,
                stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                    {
                        executed += stage
                        if (stage == failingStage) {
                            throw IllegalStateException("Simulated failure at $stage")
                        }
                    }
                },
            )

            val result = barrier.beginLogoutAndCleanup {}

            assertTrue("Expected Blocked for $failingStage", result is BarrierResult.Blocked)
            assertEquals(failingStage, (result as BarrierResult.Blocked).failedStage)
            assertTrue("Dirty flag must remain true for $failingStage", store.isCleanupInProgress)
            assertEquals(failingStage.name, store.failedStageName)
            assertEquals("user-a", store.lastActiveUserId)
            assertEquals(failingStage, executed.last())
        }
    }

    @Test
    fun simulatedProcessDeathMidCleanup_recoversFailClosedOnNextStartup() = runTest {
        // Simulate persistence across process death by reusing the same committed store state
        // with a brand-new AccountTransitionBarrier instance.
        val persistedStore = InMemoryBarrierStore(lastActiveUserId = "user-a")
        val firstBarrier = AccountTransitionBarrier(
            stateStore = persistedStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        throw RuntimeException("Process killed mid-Room wipe")
                    }
                }
            },
        )

        val firstResult = firstBarrier.beginLogoutAndCleanup {}
        assertTrue(firstResult is BarrierResult.Blocked)
        assertTrue(persistedStore.isCleanupInProgress)

        // New process starts up with same persisted store — still dirty, fails closed if retry fails.
        val secondBarrierStillFailing = AccountTransitionBarrier(
            stateStore = persistedStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_USER_DATASTORE) {
                        throw RuntimeException("Disk busy")
                    }
                }
            },
        )
        assertTrue(secondBarrierStillFailing.isCleanupPending())
        val retryBlocked = secondBarrierStillFailing.recoverIfDirtyOnStartup()
        assertTrue(retryBlocked is BarrierResult.Blocked)
        assertTrue(persistedStore.isCleanupInProgress)

        // Third startup succeeds across all 5 stages — barrier finally unlocks.
        val recoveredStages = mutableListOf<AccountCleanupStage>()
        val thirdBarrier = AccountTransitionBarrier(
            stateStore = persistedStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { recoveredStages += stage }
            },
        )
        val recovered = thirdBarrier.recoverIfDirtyOnStartup()
        assertEquals(BarrierResult.Clean, recovered)
        assertFalse(persistedStore.isCleanupInProgress)
        assertNull(persistedStore.lastActiveUserId)
        assertEquals(AccountCleanupStage.entries, recoveredStages)
    }

    @Test
    fun accountSwitch_wipesPreviousAccountAndBlocksNextAccountOnFailure() = runTest {
        val store = InMemoryBarrierStore(lastActiveUserId = "user-a")
        var shouldFail = true
        val cleaned = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    cleaned += stage
                    if (shouldFail && stage == AccountCleanupStage.CLEAR_LOCAL_FILES) {
                        throw IOException("Cannot delete cached avatar")
                    }
                }
            },
        )

        val blocked = barrier.ensureReadyForAccount("user-b")
        assertTrue(blocked is BarrierResult.Blocked)
        assertTrue(store.isCleanupInProgress)
        assertEquals("user-a", store.lastActiveUserId)

        // Retry after underlying issue clears: dirty flag causes FULL 5-stage wipe (fail-closed)
        // and clears lastActiveUserId so the user must re-authenticate cleanly.
        shouldFail = false
        cleaned.clear()
        val recovered = barrier.ensureReadyForAccount("user-b")
        assertEquals(BarrierResult.Clean, recovered)
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
        assertEquals(AccountCleanupStage.entries, cleaned)
    }

    @Test
    fun cleanAccountSwitch_preservesNewEncryptedSessionWhileWipingPreviousUserData() = runTest {
        val store = InMemoryBarrierStore(
            isCleanupInProgress = false,
            lastActiveUserId = "user-a",
        )
        val cleaned = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { cleaned += stage }
            },
        )

        val result = barrier.ensureReadyForAccount("user-b")
        assertEquals(BarrierResult.Clean, result)
        assertFalse(store.isCleanupInProgress)
        assertEquals("user-b", store.lastActiveUserId)
        assertEquals(
            AccountCleanupStage.entries.filter { it != AccountCleanupStage.CLEAR_ENCRYPTED_AUTH },
            cleaned,
        )
    }

    @Test
    fun logout_blocksImmediatelyIfBarrierFlagCannotBeCommittedSynchronously() = runTest {
        val store = InMemoryBarrierStore(lastActiveUserId = "user-a", failCommits = true)
        var remoteCalled = false
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )

        val result = barrier.beginLogoutAndCleanup { remoteCalled = true }
        assertTrue(result is BarrierResult.Blocked)
        assertFalse(remoteCalled)
    }

    @Test
    fun concurrentEnsureReadyForAccountDuringLogoutRevoke_withPreviousUserNull_cannotOverwriteDirtyFlagOrCompleteEarly() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = null)
        val revokeStarted = CompletableDeferred<Unit>()
        val allowRevokeFinish = CompletableDeferred<Unit>()
        val executed = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { executed += stage }
            },
        )

        val logoutJob = async {
            barrier.beginLogoutAndCleanup {
                revokeStarted.complete(Unit)
                allowRevokeFinish.await()
            }
        }
        revokeStarted.await()
        assertTrue(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)

        val ensureResult = barrier.ensureReadyForAccount("user-a")
        assertTrue("ensureReadyForAccount must block while logout revoke is pending", ensureResult is BarrierResult.Blocked)
        assertTrue("Dirty flag must remain true while logout is pending", store.isCleanupInProgress)
        assertNull("lastActiveUserId must not be overwritten while logout is pending", store.lastActiveUserId)
        assertTrue("Cleanup stages must not run prematurely during pending logout revoke", executed.isEmpty())

        allowRevokeFinish.complete(Unit)
        assertEquals(BarrierResult.Clean, logoutJob.await())
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
        assertEquals(AccountCleanupStage.entries, executed)
    }

    @Test
    fun concurrentLogoutAndAccountSwitch_serializesUnderLockAndNeverMarksCleanupCompleteWhileTransitionPending() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val switchEntered = CompletableDeferred<Unit>()
        val allowSwitchFinish = CompletableDeferred<Unit>()
        var revokeStarted = false
        val executed = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    executed += stage
                    if (stage == AccountCleanupStage.CLEAR_USER_DATASTORE && !allowSwitchFinish.isCompleted) {
                        switchEntered.complete(Unit)
                        allowSwitchFinish.await()
                    }
                }
            },
        )

        val switchJob = async { barrier.ensureReadyForAccount("user-b") }
        switchEntered.await()

        val logoutJob = async {
            barrier.beginLogoutAndCleanup {
                revokeStarted = true
            }
        }
        runCurrent()
        assertFalse(
            "beginLogoutAndCleanup Phase 1 must wait for cleanupPersistenceLock before remote revoke",
            revokeStarted,
        )
        assertFalse(logoutJob.isCompleted)

        allowSwitchFinish.complete(Unit)
        assertEquals(BarrierResult.Clean, switchJob.await())
        assertEquals(BarrierResult.Clean, logoutJob.await())
        assertTrue(revokeStarted)
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
    }

    @Test
    fun overlappingLogoutTransitions_doNotMarkCleanupCompleteUntilFinalTransitionFinishes() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val revoke1Started = CompletableDeferred<Unit>()
        val revoke2Started = CompletableDeferred<Unit>()
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        val executed = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { executed += stage }
            },
        )

        val logout1 = async {
            barrier.beginLogoutAndCleanup {
                revoke1Started.complete(Unit)
                gate1.await()
            }
        }
        revoke1Started.await()

        val logout2 = async {
            barrier.beginLogoutAndCleanup {
                revoke2Started.complete(Unit)
                gate2.await()
            }
        }
        revoke2Started.await()
        assertTrue(store.isCleanupInProgress)

        gate1.complete(Unit)
        val result1 = logout1.await()
        assertTrue("First logout must block while second logout is pending", result1 is BarrierResult.Blocked)
        assertTrue("Dirty flag must stay true until final logout finishes", store.isCleanupInProgress)
        assertTrue("Cleanup stages must not run while second logout is pending", executed.isEmpty())

        gate2.complete(Unit)
        assertEquals(BarrierResult.Clean, logout2.await())
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
        assertEquals(AccountCleanupStage.entries, executed)
    }

    @Test
    fun cancelledLogoutDuringRemoteRevoke_keepsBarrierDirtyAndAllowsStartupRecovery() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val revokeStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val executed = mutableListOf<AccountCleanupStage>()
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                { executed += stage }
            },
        )

        val logoutJob = launch {
            barrier.beginLogoutAndCleanup {
                revokeStarted.complete(Unit)
                neverCompletes.await()
            }
        }
        revokeStarted.await()
        assertTrue(store.isCleanupInProgress)

        logoutJob.cancel()
        runCurrent()
        assertTrue("Cancelled logout must leave barrier dirty", store.isCleanupInProgress)
        assertTrue(executed.isEmpty())

        // Startup recovery must succeed (pendingLogoutTransitions must not leak on cancellation).
        assertEquals(BarrierResult.Clean, barrier.recoverIfDirtyOnStartup())
        assertFalse(store.isCleanupInProgress)
        assertNull(store.lastActiveUserId)
        assertEquals(AccountCleanupStage.entries, executed)
    }
}

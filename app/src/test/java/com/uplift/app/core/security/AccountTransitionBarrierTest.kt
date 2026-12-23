package com.uplift.app.core.security

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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
}

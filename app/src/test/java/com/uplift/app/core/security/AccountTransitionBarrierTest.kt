package com.uplift.app.core.security

import com.uplift.app.platform.alarm.remote.RecipientWorkManagerClient
import com.uplift.app.platform.alarm.remote.SenderRefreshWorkManagerClient
import com.uplift.app.platform.alarm.remote.WorkManagerRemoteAlarmSyncScheduler
import com.uplift.app.platform.alarm.remote.WorkManagerSenderAlarmRefreshScheduler
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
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

    @Test
    fun withCleanAccountFenceSuspend_enforcesOwnerGenerationDirtyAndPendingLogout() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val gen = barrier.currentTransitionGeneration()

        // Exact & case-insensitive match succeed and support suspending blocks.
        var suspendedRan = false
        val ok = barrier.withCleanAccountFenceSuspend("USER-A", gen) {
            kotlinx.coroutines.yield()
            suspendedRan = true
            "committed"
        }
        assertEquals("committed", ok)
        assertTrue(suspendedRan)

        // Blank owner rejected.
        assertNull(barrier.withCleanAccountFenceSuspend("  ", gen) { "nope" })

        // Mismatched owner rejected.
        assertNull(barrier.withCleanAccountFenceSuspend("user-b", gen) { "nope" })

        // Stale transition generation rejected.
        assertNull(barrier.withCleanAccountFenceSuspend("user-a", gen + 1) { "nope" })

        // Null lastActiveUserId rejected by default (requireExactActiveUser = true),
        // allowed only when explicitly opted out.
        store.lastActiveUserId = null
        assertNull(barrier.withCleanAccountFenceSuspend("user-a", gen) { "nope" })
        assertEquals(
            "allowed",
            barrier.withCleanAccountFenceSuspend("user-a", gen, requireExactActiveUser = false) { "allowed" },
        )

        // Dirty cleanup flag rejected.
        store.lastActiveUserId = "user-a"
        store.isCleanupInProgress = true
        assertNull(barrier.withCleanAccountFenceSuspend("user-a", gen) { "nope" })

        // Pending logout transition rejected even before cleanup stages execute.
        store.isCleanupInProgress = false
        val revokeStarted = CompletableDeferred<Unit>()
        val releaseRevoke = CompletableDeferred<Unit>()
        val logoutJob = async {
            barrier.beginLogoutAndCleanup {
                revokeStarted.complete(Unit)
                releaseRevoke.await()
            }
        }
        revokeStarted.await()
        assertNull(
            barrier.withCleanAccountFenceSuspend("user-a", barrier.currentTransitionGeneration()) { "nope" },
        )
        releaseRevoke.complete(Unit)
        assertEquals(BarrierResult.Clean, logoutJob.await())
    }

    @Test
    fun withCleanAccountFenceSuspend_serializesAgainstConcurrentLogoutAndSwitch() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val fenceEntered = CompletableDeferred<Unit>()
        val allowFenceFinish = CompletableDeferred<Unit>()
        var cleanupRan = false
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) cleanupRan = true
                }
            },
        )
        val gen = barrier.currentTransitionGeneration()

        val writeJob = async {
            barrier.withCleanAccountFenceSuspend("user-a", gen) {
                fenceEntered.complete(Unit)
                allowFenceFinish.await()
                "written"
            }
        }
        fenceEntered.await()

        val switchJob = async { barrier.ensureReadyForAccount("user-b") }
        runCurrent()
        assertFalse("Account switch must wait for active fenced commit", cleanupRan)
        assertFalse(switchJob.isCompleted)

        allowFenceFinish.complete(Unit)
        assertEquals("written", writeJob.await())
        assertEquals(BarrierResult.Clean, switchJob.await())
        assertTrue(cleanupRan)
        assertEquals("user-b", store.lastActiveUserId)

        // Old generation write after switch must fail closed without invoking block.
        var staleBlockInvoked = false
        assertNull(
            barrier.withCleanAccountFenceSuspend("user-a", gen) {
                staleBlockInvoked = true
                "stale"
            },
        )
        assertFalse(staleBlockInvoked)
    }

    @Test
    fun withCleanAccountFenceSuspend_releasesLockOnExceptionAndCancellation() = runTest {
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = "user-a")
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val gen = barrier.currentTransitionGeneration()

        // Runtime exception inside suspending block releases cleanupPersistenceLock.
        val threw = try {
            barrier.withCleanAccountFenceSuspend("user-a", gen) {
                kotlinx.coroutines.yield()
                throw IllegalStateException("Simulated Room write failure")
            }
            false
        } catch (_: IllegalStateException) {
            true
        }
        assertTrue(threw)
        assertEquals("recovered", barrier.withCleanAccountFenceSuspend("user-a", gen) { "recovered" })

        // Cancellation inside suspending block also releases cleanupPersistenceLock.
        val entered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val job = launch {
            barrier.withCleanAccountFenceSuspend("user-a", gen) {
                entered.complete(Unit)
                never.await()
            }
        }
        entered.await()
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)

        assertEquals("after_cancel", barrier.withCleanAccountFenceSuspend("user-a", gen) { "after_cancel" })
        assertEquals(BarrierResult.Clean, barrier.ensureReadyForAccount("user-b"))
    }

    @Test
    fun workCleanupHook_runsBeforeRoomClearAcrossLogoutSwitchAndNullUserRecoveryAndNeverBlocksOnFailure() = runTest {
        class RecordingWorkClient(
            private val failCancel: Boolean = false,
            private val stallForever: Boolean = false,
        ) : SenderRefreshWorkManagerClient {
            val cancelledTags = mutableListOf<String>()
            override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> = emptyList()
            override suspend fun enqueueUniqueWork(
                uniqueWorkName: String,
                policy: ExistingWorkPolicy,
                request: OneTimeWorkRequest,
            ) = Unit
            override suspend fun cancelAllWorkByTag(tag: String) {
                cancelledTags += tag
                if (stallForever) CompletableDeferred<Unit>().await()
                if (failCancel) throw IllegalStateException("WorkManager unavailable")
            }
        }

        // 1. Logout: hook executes in CANCEL_LOCAL_ALARMS strictly before CLEAR_ROOM_DB.
        val logoutStore = InMemoryBarrierStore(lastActiveUserId = "user-a")
        val logoutClient = RecordingWorkClient(failCancel = true)
        val logoutHook = WorkManagerSenderAlarmRefreshScheduler(logoutClient)
        val logoutEvents = mutableListOf<String>()
        val logoutBarrier = AccountTransitionBarrier(
            stateStore = logoutStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    logoutEvents += stage.name
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        logoutEvents += "CANCEL_WORK"
                        logoutHook.cancelSenderRefreshWorkBestEffort(logoutStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, logoutBarrier.beginLogoutAndCleanup {})
        assertEquals(listOf("sender_alarm_refresh", "account:user-a"), logoutClient.cancelledTags)
        assertTrue(logoutEvents.indexOf("CANCEL_WORK") < logoutEvents.indexOf(AccountCleanupStage.CLEAR_ROOM_DB.name))

        // 2. Clean account switch: cancels previous user's work before Room wipe even when WorkManager stalls.
        val switchStore = InMemoryBarrierStore(lastActiveUserId = "user-a")
        val switchClient = RecordingWorkClient(stallForever = true)
        val switchHook = WorkManagerSenderAlarmRefreshScheduler(switchClient, cleanupTimeoutMs = 50L)
        val switchEvents = mutableListOf<String>()
        val switchBarrier = AccountTransitionBarrier(
            stateStore = switchStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    switchEvents += stage.name
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        switchEvents += "CANCEL_WORK"
                        switchHook.cancelSenderRefreshWorkBestEffort(switchStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, switchBarrier.ensureReadyForAccount("user-b"))
        assertTrue(switchClient.cancelledTags.isNotEmpty())
        assertTrue(switchEvents.indexOf("CANCEL_WORK") < switchEvents.indexOf(AccountCleanupStage.CLEAR_ROOM_DB.name))
        assertEquals("user-b", switchStore.lastActiveUserId)

        // 3. Dirty startup recovery with null lastActiveUserId still cancels static sender_alarm_refresh tag.
        val recoveryStore = InMemoryBarrierStore(isCleanupInProgress = true, lastActiveUserId = null)
        val recoveryClient = RecordingWorkClient()
        val recoveryHook = WorkManagerSenderAlarmRefreshScheduler(recoveryClient)
        val recoveryBarrier = AccountTransitionBarrier(
            stateStore = recoveryStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        recoveryHook.cancelSenderRefreshWorkBestEffort(recoveryStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, recoveryBarrier.recoverIfDirtyOnStartup())
        assertEquals(listOf("sender_alarm_refresh"), recoveryClient.cancelledTags)
    }

    @Test
    fun withCleanAccountFence_matchesMixedCaseUuidConsistentlyWithSuspendFence() = runTest {
        val lower = "11111111-1111-4111-8111-111111111111"
        val upper = lower.uppercase()
        val other = "22222222-2222-4222-8222-222222222222"
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = lower)
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val gen = barrier.currentTransitionGeneration()

        assertEquals("ok-sync", barrier.withCleanAccountFence(upper, gen) { "ok-sync" })
        assertEquals("ok-suspend", barrier.withCleanAccountFenceSuspend(upper, gen) { "ok-suspend" })
        assertNull(barrier.withCleanAccountFence(other, gen) { "nope" })
        assertNull(barrier.withCleanAccountFenceSuspend(other, gen) { "nope" })
    }

    @Test
    fun recipientWorkCleanup_cancelsOnlyOutgoingAccountBeforeRoomWipe_andHandlesFailureAndTimeout() = runTest {
        val userA = "11111111-1111-4111-8111-111111111111"
        val userB = "22222222-2222-4222-8222-222222222222"

        class RecordingRecipientClient(
            private val failCancel: Boolean = false,
            private val stallForever: Boolean = false,
        ) : RecipientWorkManagerClient {
            val cancelledTags = mutableListOf<String>()
            override suspend fun getUniqueWorkStates(uniqueWorkName: String) = emptyList<WorkInfo.State>()
            override suspend fun enqueueUniqueWork(
                uniqueWorkName: String,
                policy: ExistingWorkPolicy,
                request: OneTimeWorkRequest,
            ) = Unit
            override suspend fun cancelAllWorkByTag(tag: String) {
                cancelledTags += tag
                if (stallForever) CompletableDeferred<Unit>().await()
                if (failCancel) throw IllegalStateException("WorkManager unavailable")
            }
        }

        // 1. Account switch A -> B cancels ONLY account:userA before CLEAR_ROOM_DB (never userB), even on failure.
        val switchStore = InMemoryBarrierStore(lastActiveUserId = userA)
        val switchClient = RecordingRecipientClient(failCancel = true)
        val switchScheduler = WorkManagerRemoteAlarmSyncScheduler(switchClient)
        val events = mutableListOf<String>()
        val switchBarrier = AccountTransitionBarrier(
            stateStore = switchStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    events += stage.name
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        events += "CANCEL_RECIPIENT_WORK"
                        switchScheduler.cancelRecipientSyncWorkBestEffort(switchStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, switchBarrier.ensureReadyForAccount(userB))
        assertEquals(listOf("account:$userA"), switchClient.cancelledTags)
        assertTrue(events.indexOf("CANCEL_RECIPIENT_WORK") < events.indexOf(AccountCleanupStage.CLEAR_ROOM_DB.name))

        // 2. Stalling WorkManager cancellation hits bounded timeout without blocking logout cleanup.
        val timeoutStore = InMemoryBarrierStore(lastActiveUserId = userA)
        val timeoutClient = RecordingRecipientClient(stallForever = true)
        val timeoutScheduler = WorkManagerRemoteAlarmSyncScheduler(timeoutClient, cleanupTimeoutMs = 50L)
        val timeoutBarrier = AccountTransitionBarrier(
            stateStore = timeoutStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        timeoutScheduler.cancelRecipientSyncWorkBestEffort(timeoutStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, timeoutBarrier.beginLogoutAndCleanup {})
        assertEquals(listOf("account:$userA"), timeoutClient.cancelledTags)

        // 3. Dirty startup recovery with null lastActiveUserId falls back to recipient component tags.
        val nullStore = InMemoryBarrierStore(isCleanupInProgress = true, lastActiveUserId = null)
        val nullClient = RecordingRecipientClient()
        val nullScheduler = WorkManagerRemoteAlarmSyncScheduler(nullClient)
        val nullBarrier = AccountTransitionBarrier(
            stateStore = nullStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CANCEL_LOCAL_ALARMS) {
                        nullScheduler.cancelRecipientSyncWorkBestEffort(nullStore.lastActiveUserId)
                    }
                }
            },
        )
        assertEquals(BarrierResult.Clean, nullBarrier.recoverIfDirtyOnStartup())
        assertEquals(
            listOf(
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_SYNC,
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_ALARM_OUTBOX,
                WorkManagerRemoteAlarmSyncScheduler.TAG_REMOTE_CONFIRM_WINDOW,
            ),
            nullClient.cancelledTags,
        )

        // 4. Blank and malformed non-null lastActiveUserId fail closed with ZERO global tag cancellations.
        for (badOwner in listOf("", "   ", "user-a", "not-a-uuid")) {
            val badStore = InMemoryBarrierStore(isCleanupInProgress = true, lastActiveUserId = badOwner)
            val badClient = RecordingRecipientClient()
            val badScheduler = WorkManagerRemoteAlarmSyncScheduler(badClient)
            badScheduler.cancelRecipientSyncWorkBestEffort(badStore.lastActiveUserId)
            assertTrue("Expected zero cancellations for bad owner '$badOwner'", badClient.cancelledTags.isEmpty())
        }
    }
}

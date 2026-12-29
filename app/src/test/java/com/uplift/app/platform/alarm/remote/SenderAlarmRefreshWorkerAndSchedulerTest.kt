package com.uplift.app.platform.alarm.remote

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.repository.AuthRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SenderAlarmRefreshWorkerAndSchedulerTest {

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"

    private class FakeWorkManagerClient(
        var statesToReturn: List<WorkInfo.State> = emptyList(),
        var queryException: Throwable? = null,
        var cancelExceptionByTag: Map<String, Throwable> = emptyMap(),
        var cancelStallDeferred: CompletableDeferred<Unit>? = null,
    ) : SenderRefreshWorkManagerClient {
        data class EnqueueCall(
            val uniqueWorkName: String,
            val policy: ExistingWorkPolicy,
            val request: OneTimeWorkRequest,
        )

        val queriedNames = mutableListOf<String>()
        val enqueueCalls = mutableListOf<EnqueueCall>()
        val cancelledTags = mutableListOf<String>()

        override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> {
            queriedNames += uniqueWorkName
            queryException?.let { throw it }
            return statesToReturn
        }

        override suspend fun enqueueUniqueWork(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            enqueueCalls += EnqueueCall(uniqueWorkName, policy, request)
        }

        override suspend fun cancelAllWorkByTag(tag: String) {
            cancelledTags += tag
            cancelStallDeferred?.await()
            cancelExceptionByTag[tag]?.let { throw it }
        }
    }

    private fun ledger(owner: String = userA) = SenderRefreshLedgerState(
        ownerUserId = owner,
        generationEpoch = 0L,
        requestedGeneration = 2L,
        completedGeneration = 1L,
        lastBaseXmin = "10",
        lastP1EndXmax = "12",
        lastWindowUpperXid = "13",
        lastCompletedAtEpochMs = 1_000L,
        updatedAtEpochMs = 2_000L,
    )

    private fun mockExecutor(
        coordinator: SenderAlarmRefreshCoordinator = mockk(relaxed = true),
        cleanupPending: Boolean = false,
        authUserId: String? = userA,
        activeUserId: String? = userA,
    ): Pair<SenderAlarmRefreshWorkerExecutor, SenderAlarmRefreshCoordinator> {
        val barrier = mockk<AccountTransitionBarrier> {
            every { isCleanupPending() } returns cleanupPending
            every { lastActiveUserId() } returns activeUserId
        }
        val auth = mockk<AuthRepository> {
            every { currentUserIdOrNull() } returns authUserId
        }
        return SenderAlarmRefreshWorkerExecutor(coordinator, barrier, auth) to coordinator
    }

    // --- Worker Executor outcome mapping & fence validation ---

    @Test
    fun workerExecutor_mapsAllCoordinatorOutcomesCorrectly() = runTest {
        val cases = listOf(
            SenderRefreshOutcome.UpToDate(0, null) to ListenableWorker.Result.success(),
            SenderRefreshOutcome.Completed(1, ledger(), 3) to ListenableWorker.Result.success(),
            SenderRefreshOutcome.SkippedAccountFence to ListenableWorker.Result.success(),
            SenderRefreshOutcome.FailedUnauthenticated(AppError.SessionExpired) to ListenableWorker.Result.success(),
            SenderRefreshOutcome.PermanentFailure(AppError.Unknown("contradiction")) to ListenableWorker.Result.success(),
            // Correction 1: MorePendingAfterPassCap maps directly to Result.retry() (no continuation enqueue).
            SenderRefreshOutcome.MorePendingAfterPassCap(3, ledger()) to ListenableWorker.Result.retry(),
            SenderRefreshOutcome.RetryableFailure(AppError.NetworkUnavailable) to ListenableWorker.Result.retry(),
        )

        for ((outcome, expected) in cases) {
            val (executor, coordinator) = mockExecutor()
            coEvery { coordinator.refreshIfPending(userA) } returns outcome
            val actual = executor.execute(userA.uppercase())
            assertEquals("Outcome $outcome must map to $expected", expected, actual)
            coVerify(exactly = 1) { coordinator.refreshIfPending(userA) }
        }
    }

    @Test
    fun workerExecutor_failsClosedWithoutCallingCoordinatorOnInvalidOwnerOrFence() = runTest {
        val invalidCases = listOf(
            Triple(null, userA, userA),
            Triple("   ", userA, userA),
            Triple("not-a-uuid", userA, userA),
            Triple(userA, null, userA),
            Triple(userA, userB, userA),
            Triple(userA, userA, null),
            Triple(userA, userA, userB),
        )

        for ((inputOwner, authUser, activeUser) in invalidCases) {
            val (executor, coordinator) = mockExecutor(
                authUserId = authUser,
                activeUserId = activeUser,
            )
            assertEquals(ListenableWorker.Result.success(), executor.execute(inputOwner))
            coVerify(exactly = 0) { coordinator.refreshIfPending(any()) }
        }

        val (dirtyExecutor, dirtyCoordinator) = mockExecutor(cleanupPending = true)
        assertEquals(ListenableWorker.Result.success(), dirtyExecutor.execute(userA))
        coVerify(exactly = 0) { dirtyCoordinator.refreshIfPending(any()) }
    }

    @Test
    fun workerExecutor_propagatesCancellationException() = runTest {
        val (executor, coordinator) = mockExecutor()
        coEvery { coordinator.refreshIfPending(userA) } throws CancellationException("cancelled by cleanup")

        val threw = try {
            executor.execute(userA)
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(threw)
    }

    // --- Scheduler coalescing, request contract, and cleanup hook ---

    @Test
    fun scheduler_ignoresInvalidOwnerUuid() = runTest {
        val fakeClient = FakeWorkManagerClient()
        val scheduler = WorkManagerSenderAlarmRefreshScheduler(fakeClient)

        scheduler.enqueuePendingRefresh("")
        scheduler.enqueuePendingRefresh("not-a-uuid")

        assertTrue(fakeClient.queriedNames.isEmpty())
        assertTrue(fakeClient.enqueueCalls.isEmpty())
    }

    @Test
    fun scheduler_enqueuesWithAppendOrReplaceConnectedConstraintsBackoffInputDataAndTags() = runTest {
        val fakeClient = FakeWorkManagerClient(statesToReturn = emptyList())
        val scheduler = WorkManagerSenderAlarmRefreshScheduler(fakeClient)

        scheduler.enqueuePendingRefresh("  ${userA.uppercase()}  ")

        assertEquals(1, fakeClient.enqueueCalls.size)
        val call = fakeClient.enqueueCalls.single()
        assertEquals("uplift_sender_alarm_refresh_$userA", call.uniqueWorkName)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, call.policy)

        val spec = call.request.workSpec
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(30_000L, spec.backoffDelayDuration)
        assertEquals(userA, spec.input.getString(WorkManagerSenderAlarmRefreshScheduler.INPUT_OWNER_USER_ID))
        assertTrue(WorkManagerSenderAlarmRefreshScheduler.TAG_SENDER_ALARM_REFRESH in call.request.tags)
        assertTrue("account:$userA" in call.request.tags)
    }

    @Test
    fun scheduler_bestEffortCoalescesOnlyEnqueuedOrBlockedAndEnqueuesOtherwise() = runTest {
        for (skipState in listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)) {
            val fakeClient = FakeWorkManagerClient(statesToReturn = listOf(skipState))
            val scheduler = WorkManagerSenderAlarmRefreshScheduler(fakeClient)
            scheduler.enqueuePendingRefresh(userA)
            assertTrue("Expected skip when state=$skipState", fakeClient.enqueueCalls.isEmpty())
        }

        val enqueueStates = listOf(
            emptyList(),
            listOf(WorkInfo.State.RUNNING),
            listOf(WorkInfo.State.SUCCEEDED),
            listOf(WorkInfo.State.FAILED),
            listOf(WorkInfo.State.CANCELLED),
        )
        for (states in enqueueStates) {
            val fakeClient = FakeWorkManagerClient(statesToReturn = states)
            val scheduler = WorkManagerSenderAlarmRefreshScheduler(fakeClient)
            scheduler.enqueuePendingRefresh(userA)
            assertEquals("Expected enqueue for states=$states", 1, fakeClient.enqueueCalls.size)
            assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, fakeClient.enqueueCalls.single().policy)
        }

        // Non-cancellation state-lookup failure falls back safely to APPEND_OR_REPLACE.
        val errorClient = FakeWorkManagerClient(queryException = IOException("WorkManager DB busy"))
        WorkManagerSenderAlarmRefreshScheduler(errorClient).enqueuePendingRefresh(userA)
        assertEquals(1, errorClient.enqueueCalls.size)

        // CancellationException must propagate out of state lookup.
        val cancelClient = FakeWorkManagerClient(queryException = CancellationException("cancelled"))
        val threw = try {
            WorkManagerSenderAlarmRefreshScheduler(cancelClient).enqueuePendingRefresh(userA)
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(threw)
    }

    @Test
    fun cleanupHook_cancelsStaticAndOwnerTagsAndNeverThrowsOrHangs() = runTest {
        // Non-null owner cancels both static sender_alarm_refresh and account:<owner>.
        val clientWithOwner = FakeWorkManagerClient()
        WorkManagerSenderAlarmRefreshScheduler(clientWithOwner)
            .cancelSenderRefreshWorkBestEffort(userA.uppercase())
        assertEquals(
            listOf(
                WorkManagerSenderAlarmRefreshScheduler.TAG_SENDER_ALARM_REFRESH,
                "account:$userA",
            ),
            clientWithOwner.cancelledTags,
        )

        // Null owner still cancels static sender_alarm_refresh.
        val clientNullOwner = FakeWorkManagerClient()
        WorkManagerSenderAlarmRefreshScheduler(clientNullOwner)
            .cancelSenderRefreshWorkBestEffort(null)
        assertEquals(
            listOf(WorkManagerSenderAlarmRefreshScheduler.TAG_SENDER_ALARM_REFRESH),
            clientNullOwner.cancelledTags,
        )

        // Failure on first tag is swallowed and does not prevent cancelling remaining tag.
        val failingClient = FakeWorkManagerClient(
            cancelExceptionByTag = mapOf(
                WorkManagerSenderAlarmRefreshScheduler.TAG_SENDER_ALARM_REFRESH to IllegalStateException("wm error"),
            ),
        )
        WorkManagerSenderAlarmRefreshScheduler(failingClient)
            .cancelSenderRefreshWorkBestEffort(userA)
        assertEquals(
            listOf(
                WorkManagerSenderAlarmRefreshScheduler.TAG_SENDER_ALARM_REFRESH,
                "account:$userA",
            ),
            failingClient.cancelledTags,
        )

        // Hung cancellation respects cleanupTimeoutMs and returns cleanly.
        val stallingClient = FakeWorkManagerClient(cancelStallDeferred = CompletableDeferred())
        WorkManagerSenderAlarmRefreshScheduler(stallingClient, cleanupTimeoutMs = 50L)
            .cancelSenderRefreshWorkBestEffort(userA)
        assertTrue(stallingClient.cancelledTags.isNotEmpty())
    }
}

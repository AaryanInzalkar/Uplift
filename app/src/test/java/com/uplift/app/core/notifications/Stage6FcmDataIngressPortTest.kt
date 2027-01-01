package com.uplift.app.core.notifications

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.local.db.AlarmTransactionRunner
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.local.db.entity.SenderRefreshStateEntity
import com.uplift.app.data.remote.api.SenderAlarmFullRefreshFetcher
import com.uplift.app.data.repository.SenderAlarmRepositoryImpl
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SenderRefreshLedgerState
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import com.uplift.app.platform.alarm.remote.SenderAlarmRefreshCoordinator
import com.uplift.app.platform.alarm.remote.SenderAlarmRefreshScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class Stage6FcmDataIngressPortTest {

    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"
    private val alarmId = "33333333-3333-4333-8333-333333333333"
    private val deliveryId = "44444444-4444-4444-8444-444444444444"
    private val sentAt = "2026-12-28T10:00:00Z"

    private class InMemoryBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
    ) : BarrierStateStore {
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

    private class InMemorySenderRemoteAlarmDao : SenderRemoteAlarmDao {
        val refreshStates = MutableStateFlow<Map<String, SenderRefreshStateEntity>>(emptyMap())
        val sentAlarms = MutableStateFlow<Map<Pair<String, String>, CachedSentRemoteAlarmEntity>>(emptyMap())

        override suspend fun getRefreshState(ownerUserId: String): SenderRefreshStateEntity? =
            refreshStates.value[ownerUserId]

        override fun observeRefreshState(ownerUserId: String): Flow<SenderRefreshStateEntity?> =
            refreshStates.map { it[ownerUserId] }

        override suspend fun insertRefreshStateIgnore(entity: SenderRefreshStateEntity): Long {
            if (entity.ownerUserId in refreshStates.value) return -1L
            refreshStates.value = refreshStates.value + (entity.ownerUserId to entity)
            return 1L
        }

        override suspend fun upsertRefreshState(entity: SenderRefreshStateEntity) {
            refreshStates.value = refreshStates.value + (entity.ownerUserId to entity)
        }

        override suspend fun acknowledgeCompletedGeneration(
            ownerUserId: String,
            expectedEpoch: Long,
            completedGeneration: Long,
            baseXmin: String,
            p1EndXmax: String,
            windowUpperXid: String,
            completedAtEpochMs: Long,
        ): Int = 0

        override suspend fun countAllRefreshStates(): Int = refreshStates.value.size

        override fun observeSentAlarms(ownerUserId: String): Flow<List<CachedSentRemoteAlarmEntity>> =
            sentAlarms.map { map -> map.values.filter { it.ownerUserId == ownerUserId } }

        override suspend fun getSentAlarmsForUser(ownerUserId: String): List<CachedSentRemoteAlarmEntity> =
            sentAlarms.value.values.filter { it.ownerUserId == ownerUserId }

        override suspend fun getSentAlarm(ownerUserId: String, alarmId: String): CachedSentRemoteAlarmEntity? =
            sentAlarms.value[ownerUserId to alarmId]

        override suspend fun getSentAlarmIdsForUser(ownerUserId: String): List<String> =
            getSentAlarmsForUser(ownerUserId).map { it.alarmId }

        override suspend fun upsertSentAlarms(entities: List<CachedSentRemoteAlarmEntity>) {
            val next = sentAlarms.value.toMutableMap()
            entities.forEach { next[it.ownerUserId to it.alarmId] = it }
            sentAlarms.value = next
        }

        override suspend fun deleteSentAlarmsByIds(ownerUserId: String, alarmIds: List<String>): Int = 0
        override suspend fun deleteAllSentAlarmsForUser(ownerUserId: String): Int = 0
        override suspend fun countAllSentAlarms(): Int = sentAlarms.value.size
    }

    private fun statusUpdated(recipientUserId: String = ownerA) = FcmAlarmPayload.StatusUpdated(
        alarmId = alarmId,
        deliveryId = deliveryId,
        dedupKey = "status_updated:$alarmId:v2",
        stateVersion = 2L,
        recipientUserId = recipientUserId,
        sentAtIso = sentAt,
    )

    private fun realBarrier(
        lastActiveUserId: String? = ownerA,
        cleanupInProgress: Boolean = false,
    ): AccountTransitionBarrier = AccountTransitionBarrier(
        stateStore = InMemoryBarrierStore(
            isCleanupInProgress = cleanupInProgress,
            lastActiveUserId = lastActiveUserId,
        ),
        stageRunners = AccountCleanupStage.entries.associateWith { {} },
    )

    private fun authReturning(userId: String?): AuthRepository = mockk {
        every { currentUserIdOrNull() } returns userId
    }

    private fun sampleLedger(owner: String = ownerA) = SenderRefreshLedgerState(
        ownerUserId = owner,
        generationEpoch = 0L,
        requestedGeneration = 1L,
        completedGeneration = 0L,
        lastBaseXmin = null,
        lastP1EndXmax = null,
        lastWindowUpperXid = null,
        lastCompletedAtEpochMs = null,
        updatedAtEpochMs = 1_000L,
    )

    private fun statusUpdatedWireMap(owner: String = ownerA.uppercase()): Map<String, String> = mapOf(
        "type" to "ALARM_STATUS_UPDATED",
        "alarm_id" to alarmId,
        "delivery_id" to deliveryId,
        "dedup_key" to "status_updated:$alarmId:v2",
        "state_version" to "2",
        "recipient_user_id" to owner,
        "sent_at" to sentAt,
    )

    // --- 1 & 11 & 12: Valid ALARM_STATUS_UPDATED via full FCM service handler, strict ordering, zero network ---

    @Test
    fun validStatusUpdated_throughServiceCallbackHandler_commitsGenerationBeforeEnqueueWithZeroNetwork() = runTest {
        val dao = InMemorySenderRemoteAlarmDao()
        val barrier = realBarrier(lastActiveUserId = ownerA)
        val auth = authReturning(ownerA)
        val fetcher = mockk<SenderAlarmFullRefreshFetcher>(relaxed = true)
        val lockManager = RemoteAlarmStateLockManager()
        val txRunner = object : AlarmTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        }
        val repository = SenderAlarmRepositoryImpl(
            dao = dao,
            transactionRunner = txRunner,
            accountTransitionBarrier = barrier,
            lockManager = lockManager,
            authRepository = auth,
            clock = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC),
        )
        val coordinator = SenderAlarmRefreshCoordinator(
            repository = repository,
            fullRefreshFetcher = fetcher,
            accountTransitionBarrier = barrier,
            authRepository = auth,
        )

        val events = mutableListOf<String>()
        val scheduler = object : SenderAlarmRefreshScheduler {
            override suspend fun enqueuePendingRefresh(ownerUserId: String) {
                // Assert Room generation ALREADY committed before scheduler runs.
                val committed = dao.getRefreshState(ownerUserId)
                assertNotNull("Room generation must commit before enqueue", committed)
                assertEquals(1L, committed?.requestedGeneration)
                assertEquals(0L, committed?.completedGeneration)
                events += "enqueue:$ownerUserId"
            }
        }
        val port = Stage6FcmDataIngressPort(
            senderAlarmRefreshCoordinator = coordinator,
            senderAlarmRefreshScheduler = scheduler,
            recipientFcmCommandIngress = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            authRepository = auth,
        )
        val handler = FcmServiceCallbackHandler(
            dataIngressPort = port,
            tokenRotationPort = NoOpFcmTokenRotationPort(),
            callbackExecutor = BoundedLocalFcmCallbackExecutor(),
        )

        val outcome = handler.handleIncomingData(statusUpdatedWireMap(ownerA.uppercase()))
        assertEquals(
            FcmMessageHandlingOutcome.Dispatched(FcmCallbackHandoffResult.Completed),
            outcome,
        )
        assertEquals(listOf("enqueue:$ownerA"), events)
        assertEquals(1L, dao.getRefreshState(ownerA)?.requestedGeneration)
        // Zero network / snapshot-fetch calls from FCM ingress.
        coVerify(exactly = 0) { fetcher.fetchCompleteAuthoritativeSnapshot(any(), any(), any()) }
    }

    // --- 2, 3, 4, 5, 6: Strict account/barrier/UUID fail-closed checks ---

    @Test
    fun statusUpdated_failsClosedOnAuthMismatchLastActiveMismatchNullLastActiveDirtyBarrierAndInvalidUuid() = runTest {
        data class RejectCase(
            val label: String,
            val payloadOwner: String,
            val authUser: String?,
            val lastActiveUser: String?,
            val cleanupPending: Boolean,
        )

        val cases = listOf(
            RejectCase("auth mismatch", ownerA, ownerB, ownerA, false),
            RejectCase("null auth user", ownerA, null, ownerA, false),
            RejectCase("lastActive mismatch", ownerA, ownerA, ownerB, false),
            RejectCase("null lastActive", ownerA, ownerA, null, false),
            RejectCase("cleanup pending", ownerA, ownerA, ownerA, true),
            RejectCase("blank uuid", "   ", ownerA, ownerA, false),
            RejectCase("malformed uuid", "not-a-uuid", ownerA, ownerA, false),
        )

        for (case in cases) {
            val coordinator = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
            val scheduler = mockk<SenderAlarmRefreshScheduler>(relaxed = true)
            val port = Stage6FcmDataIngressPort(
                senderAlarmRefreshCoordinator = coordinator,
                senderAlarmRefreshScheduler = scheduler,
                recipientFcmCommandIngress = mockk(relaxed = true),
                accountTransitionBarrier = realBarrier(
                    lastActiveUserId = case.lastActiveUser,
                    cleanupInProgress = case.cleanupPending,
                ),
                authRepository = authReturning(case.authUser),
            )

            port.onValidAlarmPayload(statusUpdated(recipientUserId = case.payloadOwner))

            coVerify(exactly = 0) { coordinator.requestRefresh(any()) }
            coVerify(exactly = 0) { coordinator.refreshIfPending(any(), any()) }
            coVerify(exactly = 0) { scheduler.enqueuePendingRefresh(any()) }
        }
    }

    // --- 7: Refresh request failure does not enqueue or crash ---

    @Test
    fun statusUpdated_whenRequestRefreshFailsOrThrows_doesNotEnqueueOrCrash() = runTest {
        // AppResult.Failure path
        val coordinatorFail = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
        val schedulerFail = mockk<SenderAlarmRefreshScheduler>(relaxed = true)
        coEvery { coordinatorFail.requestRefresh(ownerA) } returns AppResult.Failure(AppError.Unauthorized)
        val portFail = Stage6FcmDataIngressPort(
            coordinatorFail,
            schedulerFail,
            mockk(relaxed = true),
            realBarrier(ownerA),
            authReturning(ownerA),
        )
        portFail.onValidAlarmPayload(statusUpdated(ownerA))
        coVerify(exactly = 1) { coordinatorFail.requestRefresh(ownerA) }
        coVerify(exactly = 0) { schedulerFail.enqueuePendingRefresh(any()) }

        // Thrown non-cancellation Exception path
        val coordinatorThrow = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
        val schedulerThrow = mockk<SenderAlarmRefreshScheduler>(relaxed = true)
        coEvery { coordinatorThrow.requestRefresh(ownerA) } throws IllegalStateException("db error")
        val portThrow = Stage6FcmDataIngressPort(
            coordinatorThrow,
            schedulerThrow,
            mockk(relaxed = true),
            realBarrier(ownerA),
            authReturning(ownerA),
        )
        portThrow.onValidAlarmPayload(statusUpdated(ownerA))
        coVerify(exactly = 1) { coordinatorThrow.requestRefresh(ownerA) }
        coVerify(exactly = 0) { schedulerThrow.enqueuePendingRefresh(any()) }
    }

    // --- 8: Scheduler enqueue failure preserves durable Room pending generation without crashing ---

    @Test
    fun statusUpdated_whenEnqueueThrowsAfterRoomCommit_preservesPendingGenerationWithoutCrash() = runTest {
        val dao = InMemorySenderRemoteAlarmDao()
        val barrier = realBarrier(ownerA)
        val auth = authReturning(ownerA)
        val fetcher = mockk<SenderAlarmFullRefreshFetcher>(relaxed = true)
        val repository = SenderAlarmRepositoryImpl(
            dao = dao,
            transactionRunner = object : AlarmTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
            accountTransitionBarrier = barrier,
            lockManager = RemoteAlarmStateLockManager(),
            authRepository = auth,
            clock = Clock.fixed(Instant.ofEpochMilli(2_000L), ZoneOffset.UTC),
        )
        val coordinator = SenderAlarmRefreshCoordinator(
            repository = repository,
            fullRefreshFetcher = fetcher,
            accountTransitionBarrier = barrier,
            authRepository = auth,
        )
        val failingScheduler = mockk<SenderAlarmRefreshScheduler>()
        coEvery { failingScheduler.enqueuePendingRefresh(ownerA) } throws IOException("WorkManager unavailable")

        val port = Stage6FcmDataIngressPort(coordinator, failingScheduler, mockk(relaxed = true), barrier, auth)
        port.onValidAlarmPayload(statusUpdated(ownerA))

        val persisted = dao.getRefreshState(ownerA)
        assertNotNull(persisted)
        assertEquals(1L, persisted?.requestedGeneration)
        assertEquals(0L, persisted?.completedGeneration)
        assertNull(persisted?.lastCompletedAtEpochMs)
        coVerify(exactly = 1) { failingScheduler.enqueuePendingRefresh(ownerA) }
        coVerify(exactly = 0) { fetcher.fetchCompleteAuthoritativeSnapshot(any(), any(), any()) }
    }

    // --- 9: CancellationException propagates unswallowed ---

    @Test
    fun statusUpdated_propagatesCancellationExceptionFromRequestRefreshAndScheduler() = runTest {
        val coordinatorCancel = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
        val scheduler1 = mockk<SenderAlarmRefreshScheduler>(relaxed = true)
        coEvery { coordinatorCancel.requestRefresh(ownerA) } throws CancellationException("timeout")
        val port1 = Stage6FcmDataIngressPort(coordinatorCancel, scheduler1, mockk(relaxed = true), realBarrier(ownerA), authReturning(ownerA))
        val threw1 = try {
            port1.onValidAlarmPayload(statusUpdated(ownerA))
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(threw1)
        coVerify(exactly = 0) { scheduler1.enqueuePendingRefresh(any()) }

        val coordinatorOk = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
        val schedulerCancel = mockk<SenderAlarmRefreshScheduler>()
        coEvery { coordinatorOk.requestRefresh(ownerA) } returns AppResult.Success(sampleLedger(ownerA))
        coEvery { schedulerCancel.enqueuePendingRefresh(ownerA) } throws CancellationException("cancelled")
        val port2 = Stage6FcmDataIngressPort(coordinatorOk, schedulerCancel, mockk(relaxed = true), realBarrier(ownerA), authReturning(ownerA))
        val threw2 = try {
            port2.onValidAlarmPayload(statusUpdated(ownerA))
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(threw2)
    }

    // --- 10: Recipient commands route through FcmServiceCallbackHandler -> RecipientFcmCommandIngress ---

    @Test
    fun recipientCommands_routeThroughServiceCallbackHandlerToRecipientIngressWithoutTouchingSender() = runTest {
        val coordinator = mockk<SenderAlarmRefreshCoordinator>(relaxed = true)
        val scheduler = mockk<SenderAlarmRefreshScheduler>(relaxed = true)
        val recipientIngress = mockk<RecipientFcmCommandIngress>()
        coEvery { recipientIngress.handleCommand(any()) } returns RecipientFcmIngressOutcome.Enqueued

        val port = Stage6FcmDataIngressPort(
            senderAlarmRefreshCoordinator = coordinator,
            senderAlarmRefreshScheduler = scheduler,
            recipientFcmCommandIngress = recipientIngress,
            accountTransitionBarrier = realBarrier(ownerA),
            authRepository = authReturning(ownerA),
        )
        val handler = FcmServiceCallbackHandler(
            dataIngressPort = port,
            tokenRotationPort = NoOpFcmTokenRotationPort(),
            callbackExecutor = BoundedLocalFcmCallbackExecutor(),
        )

        val wireMessages = listOf(
            mapOf(
                "type" to "ALARM_SCHEDULE_REQUESTED",
                "alarm_id" to alarmId,
                "delivery_id" to deliveryId,
                "dedup_key" to "sched:$alarmId:v1",
                "state_version" to "1",
                "recipient_user_id" to ownerA,
                "sent_at" to sentAt,
                "scheduled_at" to "2026-12-29T07:00:00Z",
                "request_expires_at" to "2026-12-29T06:55:00Z",
            ),
            mapOf(
                "type" to "ALARM_CANCEL_REQUESTED",
                "alarm_id" to alarmId,
                "delivery_id" to deliveryId,
                "dedup_key" to "cancel:$alarmId:v2",
                "state_version" to "2",
                "recipient_user_id" to ownerA,
                "sent_at" to sentAt,
            ),
            mapOf(
                "type" to "ALARM_MIGRATION_RELEASE",
                "alarm_id" to alarmId,
                "delivery_id" to deliveryId,
                "dedup_key" to "mig:$alarmId:v3",
                "state_version" to "3",
                "recipient_user_id" to ownerA,
                "sent_at" to sentAt,
            ),
        )

        for (wire in wireMessages) {
            assertEquals(
                FcmMessageHandlingOutcome.Dispatched(FcmCallbackHandoffResult.Completed),
                handler.handleIncomingData(wire),
            )
        }

        coVerify(exactly = 1) { recipientIngress.handleCommand(match { it is FcmAlarmPayload.ScheduleRequested }) }
        coVerify(exactly = 1) { recipientIngress.handleCommand(match { it is FcmAlarmPayload.CancelRequested }) }
        coVerify(exactly = 1) { recipientIngress.handleCommand(match { it is FcmAlarmPayload.MigrationRelease }) }
        coVerify(exactly = 0) { coordinator.requestRefresh(any()) }
        coVerify(exactly = 0) { coordinator.refreshIfPending(any(), any()) }
        coVerify(exactly = 0) { scheduler.enqueuePendingRefresh(any()) }
    }

    // --- 11 (direct ordering check) & re-check cleanup pending before enqueue ---

    @Test
    fun statusUpdated_strictlyOrdersRequestBeforeEnqueueAndSkipsEnqueueIfCleanupStartsMidway() = runTest {
        val callOrder = mutableListOf<String>()
        val store = InMemoryBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA)
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val coordinator = mockk<SenderAlarmRefreshCoordinator>()
        val scheduler = mockk<SenderAlarmRefreshScheduler>()

        coEvery { coordinator.requestRefresh(ownerA) } coAnswers {
            callOrder += "requestRefresh"
            AppResult.Success(sampleLedger(ownerA))
        }
        coEvery { scheduler.enqueuePendingRefresh(ownerA) } coAnswers {
            callOrder += "enqueuePendingRefresh"
        }

        val port = Stage6FcmDataIngressPort(coordinator, scheduler, mockk(relaxed = true), barrier, authReturning(ownerA))
        port.onValidAlarmPayload(statusUpdated(ownerA))
        assertEquals(listOf("requestRefresh", "enqueuePendingRefresh"), callOrder)

        // Cleanup starting between requestRefresh and enqueue suppresses enqueue.
        callOrder.clear()
        coEvery { coordinator.requestRefresh(ownerA) } coAnswers {
            callOrder += "requestRefresh"
            store.isCleanupInProgress = true
            AppResult.Success(sampleLedger(ownerA))
        }
        port.onValidAlarmPayload(statusUpdated(ownerA))
        assertEquals(listOf("requestRefresh"), callOrder)
        assertFalse(callOrder.contains("enqueuePendingRefresh"))
    }
}

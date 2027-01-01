package com.uplift.app.core.notifications

import android.content.SharedPreferences
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.SharedPrefsDeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.remote.api.DeviceRegistrationApiImpl
import com.uplift.app.data.remote.api.EdgeFunctionHttpResponse
import com.uplift.app.data.remote.api.FakeEdgeFunctionTransport
import com.uplift.app.data.repository.DeviceRepositoryImpl
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.remote.WorkManagerSenderAlarmRefreshScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class Stage6FcmTokenRotationPortTest {

    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"
    private val deviceA = "33333333-3333-4333-8333-333333333333"
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-29T12:00:00Z"), ZoneOffset.UTC)

    private class InMemorySharedPreferences : SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                updates.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                return true
            }
            override fun apply() {
                commit()
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakeBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
    ) : BarrierStateStore {
        override fun commitState(cleanupInProgress: Boolean, lastActiveUserId: String?, failedStageName: String?): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    private class FakeWorkManagerClient(
        var states: List<WorkInfo.State> = emptyList(),
    ) : TokenRotationWorkManagerClient {
        data class EnqueueCall(val name: String, val policy: ExistingWorkPolicy, val request: OneTimeWorkRequest)
        val enqueues = mutableListOf<EnqueueCall>()
        val cancelledTags = mutableListOf<String>()

        override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> = states
        override suspend fun enqueueUniqueWork(uniqueWorkName: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest) {
            enqueues += EnqueueCall(uniqueWorkName, policy, request)
        }
        override suspend fun cancelAllWorkByTag(tag: String) {
            cancelledTags += tag
        }
    }

    @Test
    fun onNewFcmToken_marksPendingRotationAndEnqueuesWithoutPersistingRawToken() = runTest {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns ownerA }
        val workClient = FakeWorkManagerClient()
        val scheduler = WorkManagerDeviceTokenRotationScheduler(workClient)
        val port = Stage6FcmTokenRotationPort(barrier, authRepo, store, scheduler, fixedClock)

        val secretToken = "fcm_secret_raw_token_never_persist_999"
        port.onNewFcmToken(secretToken)

        assertTrue(store.hasPendingPushRotationForUser(ownerA))
        assertFalse(prefs.values.values.joinToString("|").contains(secretToken))

        assertEquals(1, workClient.enqueues.size)
        val call = workClient.enqueues.single()
        assertEquals(WorkManagerDeviceTokenRotationScheduler.uniqueWorkName(ownerA), call.name)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, call.policy)
        assertEquals(NetworkType.CONNECTED, call.request.workSpec.constraints.requiredNetworkType)
        assertEquals(ownerA, call.request.workSpec.input.getString(WorkManagerDeviceTokenRotationScheduler.INPUT_OWNER_USER_ID))
        assertFalse(
            "WorkManager input data must never contain raw FCM token",
            call.request.workSpec.input.keyValueMap.values.any { it.toString().contains(secretToken) },
        )
        assertTrue(call.request.tags.contains(WorkManagerDeviceTokenRotationScheduler.TAG_DEVICE_TOKEN_ROTATION))
        assertTrue(call.request.tags.contains(WorkManagerSenderAlarmRefreshScheduler.accountTag(ownerA)))
    }

    @Test
    fun onNewFcmToken_failsClosedWhenCleanupPending_mismatchedOwner_blankToken_orRevoked() = runTest {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = true, lastActiveUserId = ownerA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var currentUser: String? = ownerA
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentUser } }
        val workClient = FakeWorkManagerClient()
        val scheduler = WorkManagerDeviceTokenRotationScheduler(workClient)
        val port = Stage6FcmTokenRotationPort(barrier, authRepo, store, scheduler, fixedClock)

        // Cleanup pending
        port.onNewFcmToken("tok-1")
        assertFalse(store.hasPendingPushRotationForUser(ownerA))
        assertTrue(workClient.enqueues.isEmpty())

        // Blank token
        barrierStore.isCleanupInProgress = false
        port.onNewFcmToken("   ")
        assertFalse(store.hasPendingPushRotationForUser(ownerA))
        assertTrue(workClient.enqueues.isEmpty())

        // Mismatched owner
        currentUser = ownerB
        port.onNewFcmToken("tok-2")
        assertFalse(store.hasPendingPushRotationForUser(ownerA))
        assertFalse(store.hasPendingPushRotationForUser(ownerB))
        assertTrue(workClient.enqueues.isEmpty())

        // Revoked device
        currentUser = ownerA
        store.markRevoked(ownerA, deviceA, 1_000L)
        port.onNewFcmToken("tok-3")
        assertFalse(store.hasPendingPushRotationForUser(ownerA))
        assertTrue(workClient.enqueues.isEmpty())
    }

    @Test
    fun scheduler_coalescesPendingWork_andCancelsBothTagsOnCleanup() = runTest {
        val workClient = FakeWorkManagerClient(states = listOf(WorkInfo.State.ENQUEUED))
        val scheduler = WorkManagerDeviceTokenRotationScheduler(workClient)

        scheduler.enqueuePendingRotation(ownerA)
        assertTrue(workClient.enqueues.isEmpty())

        workClient.states = listOf(WorkInfo.State.BLOCKED)
        scheduler.enqueuePendingRotation(ownerA)
        assertTrue(workClient.enqueues.isEmpty())

        workClient.states = listOf(WorkInfo.State.RUNNING)
        scheduler.enqueuePendingRotation(ownerA)
        assertEquals(1, workClient.enqueues.size)

        scheduler.cancelTokenRotationWorkBestEffort(ownerA)
        assertEquals(
            listOf(
                WorkManagerDeviceTokenRotationScheduler.TAG_DEVICE_TOKEN_ROTATION,
                WorkManagerSenderAlarmRefreshScheduler.accountTag(ownerA),
            ),
            workClient.cancelledTags,
        )
    }

    @Test
    fun workerExecutor_skipsNonPendingAndCrossAccount() = runTest {
        val store = SharedPrefsDeviceIdentityStore(InMemorySharedPreferences())
        val barrier = AccountTransitionBarrier(
            FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns ownerA }
        val deviceRepo = mockk<DeviceRepository>()
        val executor = DeviceTokenRotationWorkerExecutor(deviceRepo, store, barrier, authRepo)

        // Not pending -> idempotent no-op
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))
        // Cross-account -> fail closed with zero repository calls
        store.markPendingPushRotation(ownerA, 1_000L)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerB, 0))
        coVerify(exactly = 0) { deviceRepo.syncPendingTokenRotation(any()) }
    }

    @Test
    fun workerExecutor_boundsTransientRetries_andStopsOnNonTransientOrRevokedErrors() = runTest {
        val store = SharedPrefsDeviceIdentityStore(InMemorySharedPreferences())
        store.markPendingPushRotation(ownerA, 1_000L)
        val barrier = AccountTransitionBarrier(
            FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns ownerA }
        val deviceRepo = mockk<DeviceRepository>()
        val executor = DeviceTokenRotationWorkerExecutor(deviceRepo, store, barrier, authRepo)

        coEvery { deviceRepo.syncPendingTokenRotation(ownerA) } returns AppResult.Failure(AppError.NetworkUnavailable)
        assertEquals(ListenableWorker.Result.retry(), executor.execute(ownerA, 0))
        assertEquals(
            ListenableWorker.Result.failure(),
            executor.execute(ownerA, WorkManagerDeviceTokenRotationScheduler.MAX_RETRY_ATTEMPTS - 1),
        )

        coEvery { deviceRepo.syncPendingTokenRotation(ownerA) } returns AppResult.Failure(AppError.DeviceRevokedOrInvalid)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))
        coEvery { deviceRepo.syncPendingTokenRotation(ownerA) } returns AppResult.Failure(AppError.DeviceSessionBindingRequired)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))

        val identity = StoredDeviceIdentity(deviceA, ownerA, true)
        coEvery { deviceRepo.syncPendingTokenRotation(ownerA) } returns AppResult.Success(identity)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))

        // Persisted revoked state prevents repository invocation altogether.
        store.markRevoked(ownerA, deviceA, 2_000L)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))
        coVerify(exactly = 5) { deviceRepo.syncPendingTokenRotation(ownerA) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun workerExecutor_accountSwitchBeforeRepositoryCall_neverRotatesOrClearsUserB() = runTest {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        store.markPendingPushRotation(ownerB, 2_000L)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA)
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        var currentUser: String? = ownerA
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentUser } }
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(
                EdgeFunctionHttpResponse(
                    200,
                    """{"device_id":"$deviceA","is_primary_alarm_device":true,"updated_at":"2026-12-29T12:00:00Z"}""",
                ),
            )
        }
        val edgeJson = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
        val realRepo = DeviceRepositoryImpl(
            clientProvider = mockk { every { isConfigured } returns true },
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceRegistrationApi = DeviceRegistrationApiImpl(transport, edgeJson),
            deviceIdentityStore = store,
            fcmTokenProvider = object : FcmTokenProvider {
                override suspend fun getToken() = "tok_b"
                override suspend fun rotateToken() = "tok_b"
            },
            alarmPermissionChecker = mockk<AlarmPermissionChecker> {
                every { areNotificationsEnabled() } returns true
                every { canScheduleExactAlarms() } returns true
            },
            deviceEnvironmentProvider = object : DeviceEnvironmentProvider {
                override fun current() = DeviceEnvironment("Pixel 9", "1.0.0", "16")
            },
            clock = fixedClock,
            applicationScope = backgroundScope,
            recipientAlarmForegroundSyncTrigger = mockk(relaxed = true),
        )

        // Simulate A -> B switch right between worker pre-check and repository execution.
        store.markPendingPushRotation(ownerA, 1_000L)
        val result = DeviceTokenRotationWorkerExecutor(
            deviceRepository = object : DeviceRepository by realRepo {
                override suspend fun syncPendingTokenRotation(expectedOwnerUserId: String): AppResult<StoredDeviceIdentity> {
                    currentUser = ownerB
                    barrierStore.lastActiveUserId = ownerB
                    store.markPendingPushRotation(ownerB, 2_000L)
                    return realRepo.syncPendingTokenRotation(expectedOwnerUserId)
                }
            },
            deviceIdentityStore = store,
            accountTransitionBarrier = barrier,
            authRepository = authRepo,
        ).execute(ownerA, 0)

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("No register or rotate_token call may fire for User B", transport.calls.isEmpty())
        assertTrue("User B pending rotation flag must remain intact", store.hasPendingPushRotationForUser(ownerB))
    }

    @Test
    fun mixedCaseUuid_schedulesAndFailsClosedOnRevokedState() = runTest {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = ownerA.uppercase())
        val barrier = AccountTransitionBarrier(barrierStore, AccountCleanupStage.entries.associateWith { {} })
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns ownerA.uppercase() }
        val workClient = FakeWorkManagerClient()
        val scheduler = WorkManagerDeviceTokenRotationScheduler(workClient)
        val port = Stage6FcmTokenRotationPort(barrier, authRepo, store, scheduler, fixedClock)

        port.onNewFcmToken("tok_mixed_case")
        assertTrue(store.hasPendingPushRotationForUser(ownerA))
        assertEquals(1, workClient.enqueues.size)

        // Revoked state stored in uppercase blocks lowercase worker execution.
        store.markRevoked(ownerA.uppercase(), deviceA.uppercase(), 3_000L)
        val deviceRepo = mockk<DeviceRepository>()
        val executor = DeviceTokenRotationWorkerExecutor(deviceRepo, store, barrier, authRepo)
        assertEquals(ListenableWorker.Result.success(), executor.execute(ownerA, 0))
        coVerify(exactly = 0) { deviceRepo.syncPendingTokenRotation(any()) }
    }
}

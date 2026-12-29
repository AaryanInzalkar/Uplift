package com.uplift.app.data.repository

import android.content.SharedPreferences
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.DeviceEnvironment
import com.uplift.app.core.notifications.DeviceEnvironmentProvider
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.SharedPrefsDeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.remote.api.DeviceRegistrationApiImpl
import com.uplift.app.data.remote.api.EdgeFunctionHttpResponse
import com.uplift.app.data.remote.api.FakeEdgeFunctionTransport
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
class DeviceRepositoryImplTest {

    private val edgeJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val userA = "11111111-1111-4111-8111-111111111111"
    private val userB = "22222222-2222-4222-8222-222222222222"
    private val device1 = "33333333-3333-4333-8333-333333333333"
    private val device2 = "44444444-4444-4444-8444-444444444444"
    private val ts = "2026-12-26T07:00:00Z"
    private val fixedClock = Clock.fixed(Instant.parse(ts), ZoneOffset.UTC)

    private class InMemorySharedPreferences : SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        var failCommit: Boolean = false

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (failCommit) return false
                if (clearAll) values.clear()
                for ((k, v) in updates) {
                    if (v == null) values.remove(k) else values[k] = v
                }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private class FakeBarrierStore(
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

    private inner class TestHarness(
        val scope: TestScope,
        var currentUser: String? = "11111111-1111-4111-8111-111111111111",
        var notifEnabled: Boolean = true,
        var exactEnabled: Boolean = true,
        var env: DeviceEnvironment = DeviceEnvironment("Pixel 9", "0.1.0", "16"),
        var fcmToken: String = "mock_fcm_token_1",
        cleanupPending: Boolean = false,
        handler: suspend (String, String) -> AppResult<EdgeFunctionHttpResponse> = { _, _ ->
            AppResult.Success(
                EdgeFunctionHttpResponse(
                    200,
                    """{"device_id":"33333333-3333-4333-8333-333333333333","is_primary_alarm_device":true,"updated_at":"2026-12-26T07:00:00Z"}""",
                ),
            )
        },
    ) {
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = cleanupPending, lastActiveUserId = currentUser)
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val transport = FakeEdgeFunctionTransport { call -> handler(call.functionName, call.jsonBody) }
        val api = DeviceRegistrationApiImpl(transport, edgeJson)
        val clientProvider = mockk<SupabaseClientProvider> { every { isConfigured } returns true }
        val authRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } answers { currentUser } }
        val tokenProvider = object : FcmTokenProvider {
            override suspend fun getToken(): String = fcmToken
            override suspend fun rotateToken(): String = fcmToken
        }
        val permissionChecker = mockk<AlarmPermissionChecker> {
            every { areNotificationsEnabled() } answers { notifEnabled }
            every { canScheduleExactAlarms() } answers { exactEnabled }
        }
        val envProvider = object : DeviceEnvironmentProvider {
            override fun current(): DeviceEnvironment = env
        }
        val repo = DeviceRepositoryImpl(
            clientProvider = clientProvider,
            authRepository = authRepo,
            accountTransitionBarrier = barrier,
            deviceRegistrationApi = api,
            deviceIdentityStore = store,
            fcmTokenProvider = tokenProvider,
            alarmPermissionChecker = permissionChecker,
            deviceEnvironmentProvider = envProvider,
            clock = fixedClock,
            applicationScope = scope.backgroundScope,
        )
    }

    @Test
    fun coldStartRegistersOnce_onStartSkipsUnchanged_andReregistersOnCapabilityOrVersionChange() = runTest {
        val h = TestHarness(scope = this, currentUser = userA)

        // First COLD_START registers and persists all 8 fields (zero FCM token stored).
        val r1 = h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertTrue(r1 is AppResult.Success)
        assertEquals(1, h.transport.calls.size)
        val stored = h.store.getForUser(userA)
        assertNotNull(stored)
        assertEquals(device1, stored?.deviceId)
        assertEquals(true, stored?.isPrimaryAlarmDevice)
        assertEquals(true, stored?.lastSyncedNotificationsEnabled)
        assertEquals(true, stored?.lastSyncedExactAlarmAvailable)
        assertEquals("0.1.0", stored?.lastSyncedAppVersion)
        assertEquals("16", stored?.lastSyncedOsVersion)
        assertEquals(Instant.parse(ts).toEpochMilli(), stored?.lastRegisteredAtEpochMs)
        assertFalse(h.prefs.values.values.any { it.toString().contains("mock_fcm_token") })

        // Repeated COLD_START and ON_START skip network.
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) is AppResult.Success)
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) is AppResult.Success)
        assertEquals(1, h.transport.calls.size)

        // Capability change triggers ON_START re-registration.
        h.exactEnabled = false
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) is AppResult.Success)
        assertEquals(2, h.transport.calls.size)
        assertEquals(false, h.store.getForUser(userA)?.lastSyncedExactAlarmAvailable)

        // App version change triggers ON_START re-registration.
        h.env = DeviceEnvironment("Pixel 9", "0.2.0", "16")
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) is AppResult.Success)
        assertEquals(3, h.transport.calls.size)
        assertEquals("0.2.0", h.store.getForUser(userA)?.lastSyncedAppVersion)

        // Notification change triggers ON_START re-registration.
        h.notifEnabled = false
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) is AppResult.Success)
        assertEquals(4, h.transport.calls.size)
        assertEquals(false, h.store.getForUser(userA)?.lastSyncedNotificationsEnabled)

        // OS version change triggers ON_START re-registration.
        h.env = DeviceEnvironment("Pixel 9", "0.2.0", "17")
        assertTrue(h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) is AppResult.Success)
        assertEquals(5, h.transport.calls.size)
        assertEquals("17", h.store.getForUser(userA)?.lastSyncedOsVersion)
    }

    @Test
    fun tokenRotation_alwaysRegistersAndPersistsNonPrimaryServerResponseHonestly() = runTest {
        val callCount = AtomicInteger(0)
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                val n = callCount.incrementAndGet()
                val body = if (n == 1) {
                    """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}"""
                } else {
                    """{"device_id":"$device2","is_primary_alarm_device":false,"updated_at":"$ts"}"""
                }
                AppResult.Success(EdgeFunctionHttpResponse(200, body))
            },
        )

        val initial = h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertTrue(initial is AppResult.Success && initial.data.isPrimaryAlarmDevice)

        val rotated = h.repo.onFcmTokenRotated("mock_fcm_token_2")
        assertTrue(rotated is AppResult.Success)
        assertEquals(2, h.transport.calls.size)
        assertEquals("mock_fcm_token_2", h.transport.lastCall().bodyAsJsonObject()["fcm_token"]?.jsonPrimitive?.content)
        val saved = h.store.getForUser(userA)
        assertEquals(device2, saved?.deviceId)
        assertEquals(false, saved?.isPrimaryAlarmDevice)
    }

    @Test
    fun concurrentRegistrations_areSerializedAndExecuteOnlyOnce() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                gate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val d1 = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        val d2 = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) }
        runCurrent()
        gate.complete(Unit)
        val r1 = d1.await()
        val r2 = d2.await()
        assertTrue(r1 is AppResult.Success && r2 is AppResult.Success)
        assertEquals(1, h.transport.calls.size)
    }

    @Test
    fun accountSwitchOrLogoutDuringInFlightRegistration_discardsStaleResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, jsonBody ->
                if (jsonBody.contains("\"register\"")) {
                    gate.await()
                    AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                        ),
                    )
                } else {
                    AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":0}"""))
                }
            },
        )

        val inFlight = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()
        // Logout + account switch mid-flight
        h.repo.revokeCurrentDeviceBestEffort()
        h.currentUser = userB
        h.barrierStore.lastActiveUserId = userB
        gate.complete(Unit)

        val result = inFlight.await()
        assertEquals(AppResult.Failure(AppError.Unauthorized), result)
        assertNull(h.store.getForUser(userA))
        assertNull(h.store.getIdentity())
    }

    @Test
    fun cleanupPending_blocksRegistrationAndWrites() = runTest {
        val h = TestHarness(scope = this, currentUser = userA, cleanupPending = true)
        val res = h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertEquals(AppResult.Failure(AppError.Unauthorized), res)
        assertTrue(h.transport.calls.isEmpty())
        assertNull(h.store.getIdentity())
    }

    @Test
    fun handleDeviceRevokedOrInvalid_clearsOnlyMatchingOwnerAndDeviceId() = runTest {
        val h = TestHarness(scope = this, currentUser = userA)
        h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertEquals(device1, h.store.getForUser(userA)?.deviceId)

        // Wrong owner ignored
        h.repo.handleDeviceRevokedOrInvalid(userB, device1)
        assertEquals(device1, h.store.getForUser(userA)?.deviceId)

        // Stale rejected deviceId ignored
        h.repo.handleDeviceRevokedOrInvalid(userA, device2)
        assertEquals(device1, h.store.getForUser(userA)?.deviceId)

        // Matching owner + deviceId clears cleanly and next ON_START re-registers
        h.repo.handleDeviceRevokedOrInvalid(userA, device1)
        assertNull(h.store.getForUser(userA))
        h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START)
        assertEquals(2, h.transport.calls.size)
        assertEquals(device1, h.store.getForUser(userA)?.deviceId)
    }

    @Test
    fun failedRegistrationAndFailedCommit_neverMarkDeviceRegistered() = runTest {
        val failNetwork = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ -> AppResult.Failure(AppError.NetworkUnavailable) },
        )
        assertEquals(
            AppResult.Failure(AppError.NetworkUnavailable),
            failNetwork.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START),
        )
        assertNull(failNetwork.store.getForUser(userA))

        val failCommit = TestHarness(scope = this, currentUser = userA)
        failCommit.prefs.failCommit = true
        val commitRes = failCommit.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertTrue(commitRes is AppResult.Failure)
        assertNull(failCommit.store.getForUser(userA))

        // Recovering commit succeeds on next attempt
        failCommit.prefs.failCommit = false
        val retryRes = failCommit.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertTrue(retryRes is AppResult.Success)
        assertEquals(device1, failCommit.store.getForUser(userA)?.deviceId)
    }

    @Test
    fun revokeCurrentDeviceBestEffort_sendsDeviceIdAndToken_swallowsErrors_andAllowsSubsequentSession() = runTest {
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, jsonBody ->
                if (jsonBody.contains("\"revoke\"")) {
                    AppResult.Failure(AppError.NetworkUnavailable)
                } else {
                    AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                        ),
                    )
                }
            },
        )

        h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        h.repo.revokeCurrentDeviceBestEffort()

        val revokeCall = h.transport.lastCall()
        assertTrue(revokeCall.viaDeviceRevokeCleanupPath)
        val obj = revokeCall.bodyAsJsonObject()
        assertEquals("revoke", obj["action"]?.jsonPrimitive?.content)
        assertEquals(device1, obj["device_id"]?.jsonPrimitive?.content)
        assertEquals("mock_fcm_token_1", obj["fcm_token"]?.jsonPrimitive?.content)

        // Subsequent session for user B registers cleanly without epoch corruption.
        h.store.clear()
        h.currentUser = userB
        h.barrierStore.lastActiveUserId = userB
        val nextReg = h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)
        assertTrue(nextReg is AppResult.Success)
        assertEquals(userB, h.store.getForUser(userB)?.ownerUserId)
    }

    @Test
    fun preNetworkFence_blocksIncomingAccountRegistrationBeforeCleanupCompletes() = runTest {
        val h = TestHarness(scope = this, currentUser = userA)
        // Simulate B authenticated in Supabase while A is still marked as lastActiveUserId (pre-cleanup).
        h.currentUser = userB
        h.barrierStore.lastActiveUserId = userA
        h.barrierStore.isCleanupInProgress = false

        val result = h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START)
        assertEquals(AppResult.Failure(AppError.Unauthorized), result)
        assertTrue("No network call may fire before account switch cleanup completes", h.transport.calls.isEmpty())
        assertNull(h.store.getIdentity())
    }

    @Test
    fun cleanupDuringInFlightRegistration_cannotPersistStaleIdentityAndPreservesNewerAccount() = runTest {
        val httpGate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, jsonBody ->
                if (jsonBody.contains("\"register\"")) {
                    httpGate.await()
                    AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                        ),
                    )
                } else {
                    AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":0}"""))
                }
            },
        )

        val userAInFlight = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()

        // Run full logout cleanup while A's register HTTP is in flight, then establish B's identity.
        h.barrier.beginLogoutAndCleanup { h.repo.revokeCurrentDeviceBestEffort() }
        h.currentUser = userB
        h.barrierStore.lastActiveUserId = userB
        val userBIdentity = StoredDeviceIdentity(
            deviceId = device2,
            ownerUserId = userB,
            isPrimaryAlarmDevice = true,
            lastSyncedNotificationsEnabled = true,
            lastSyncedExactAlarmAvailable = true,
            lastSyncedAppVersion = "0.1.0",
            lastSyncedOsVersion = "16",
            lastRegisteredAtEpochMs = Instant.parse(ts).toEpochMilli(),
        )
        assertTrue(h.store.saveIdentity(userBIdentity))

        // Release A's stale HTTP response: must be rejected atomically and must NOT erase B!
        httpGate.complete(Unit)
        assertEquals(AppResult.Failure(AppError.Unauthorized), userAInFlight.await())
        assertNull(h.store.getForUser(userA))
        assertEquals(userBIdentity, h.store.getForUser(userB))
    }

    @Test
    fun atomicCleanupFence_blocksPersistenceWhileCleanupStageHoldsBarrierLock() = runTest {
        val httpGate = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val allowCleanupFinish = CompletableDeferred<Unit>()
        val prefs = InMemorySharedPreferences()
        val store = SharedPrefsDeviceIdentityStore(prefs)
        val barrierStore = FakeBarrierStore(isCleanupInProgress = false, lastActiveUserId = userA)
        val barrier = AccountTransitionBarrier(
            stateStore = barrierStore,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                if (stage == AccountCleanupStage.CLEAR_USER_DATASTORE) {
                    {
                        cleanupEntered.complete(Unit)
                        allowCleanupFinish.await()
                        store.clear()
                    }
                } else {
                    {}
                }
            },
        )
        var currentUser: String? = userA
        val transport = FakeEdgeFunctionTransport { call ->
            if (call.jsonBody.contains("\"register\"")) {
                httpGate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            } else {
                AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":0}"""))
            }
        }
        val repo = DeviceRepositoryImpl(
            clientProvider = mockk { every { isConfigured } returns true },
            authRepository = mockk { every { currentUserIdOrNull() } answers { currentUser } },
            accountTransitionBarrier = barrier,
            deviceRegistrationApi = DeviceRegistrationApiImpl(transport, edgeJson),
            deviceIdentityStore = store,
            fcmTokenProvider = object : FcmTokenProvider {
                override suspend fun getToken() = "tok_a"
                override suspend fun rotateToken() = "tok_a"
            },
            alarmPermissionChecker = mockk {
                every { areNotificationsEnabled() } returns true
                every { canScheduleExactAlarms() } returns true
            },
            deviceEnvironmentProvider = object : DeviceEnvironmentProvider {
                override fun current() = DeviceEnvironment("Pixel 9", "0.1.0", "16")
            },
            clock = fixedClock,
            applicationScope = backgroundScope,
        )

        val regA = async { repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()

        // Start account switch A -> B and pause inside CLEAR_USER_DATASTORE holding cleanupPersistenceLock.
        currentUser = userB
        val switchJob = async { barrier.ensureReadyForAccount(userB) }
        runCurrent()
        cleanupEntered.await()

        // A's HTTP response arrives while cleanup holds cleanupPersistenceLock.
        httpGate.complete(Unit)
        runCurrent()
        assertFalse("Registration must wait for cleanupPersistenceLock", regA.isCompleted)

        // Finish cleanup and verify A cannot persist stale data.
        allowCleanupFinish.complete(Unit)
        switchJob.await()
        assertEquals(AppResult.Failure(AppError.Unauthorized), regA.await())
        assertNull(store.getForUser(userA))
        assertNull(store.getIdentity())
    }

    @Test
    fun callerCancellation_allowsApplicationScopedRegistrationToCompleteAndPersist() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                gate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val callerJob = launch { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()
        assertEquals(1, h.transport.calls.size)

        // Cancel caller coroutine while request is in flight.
        callerJob.cancel()
        runCurrent()

        // Application-scoped work still finishes and persists identity.
        gate.complete(Unit)
        runCurrent()
        assertEquals(device1, h.store.getForUser(userA)?.deviceId)
    }

    @Test
    fun concurrentTokenRotationDuringColdStart_serializesAndFinalizesRotatedToken() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val count = AtomicInteger(0)
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                val n = count.incrementAndGet()
                if (n == 1) {
                    firstGate.await()
                    AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                        ),
                    )
                } else {
                    AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"device_id":"$device2","is_primary_alarm_device":false,"updated_at":"$ts"}""",
                        ),
                    )
                }
            },
        )

        val coldStart = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()
        val rotation = async { h.repo.onFcmTokenRotated("mock_fcm_token_2") }
        runCurrent()
        assertEquals("Rotation must wait for COLD_START mutex", 1, h.transport.calls.size)

        firstGate.complete(Unit)
        val r1 = coldStart.await()
        val r2 = rotation.await()
        assertTrue(r1 is AppResult.Success && r2 is AppResult.Success)
        assertEquals(2, h.transport.calls.size)
        assertEquals("mock_fcm_token_2", h.transport.lastCall().bodyAsJsonObject()["fcm_token"]?.jsonPrimitive?.content)
        assertEquals(device2, h.store.getForUser(userA)?.deviceId)
        assertEquals(false, h.store.getForUser(userA)?.isPrimaryAlarmDevice)
    }

    @Test
    fun concurrentOnStartCallbacks_areSerializedAndExecuteOnlyOnce() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                gate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val s1 = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) }
        val s2 = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.ON_START) }
        runCurrent()
        gate.complete(Unit)
        assertTrue(s1.await() is AppResult.Success)
        assertTrue(s2.await() is AppResult.Success)
        assertEquals(1, h.transport.calls.size)
    }

    @Test
    fun isolatedMidFlightCleanupFlip_withoutRevokeCall_discardsStaleResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                gate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val inFlight = async { h.repo.ensureDeviceRegistered(DeviceRegistrationReason.COLD_START) }
        runCurrent()
        h.barrierStore.isCleanupInProgress = true
        gate.complete(Unit)

        assertEquals(AppResult.Failure(AppError.Unauthorized), inFlight.await())
        assertNull(h.store.getIdentity())
    }

    @Test
    fun requestReEnrollmentAuth_succeedsAndValidatesInputs() = runTest {
        val grant = "a".repeat(64)
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { fn, body ->
                assertEquals("register-device", fn)
                assertTrue(body.contains("\"request_re_enrollment_auth\""))
                assertTrue(body.contains(device1))
                assertTrue(body.contains("\"target_fcm_token\":\"new-token-123\""))
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","re_enrollment_token":"$grant","expires_at":"$ts"}""",
                    ),
                )
            },
        )

        val bad = h.repo.requestDeviceReEnrollmentAuth("not-a-uuid", "new-token-123")
        assertTrue(bad is AppResult.Failure && bad.error is AppError.Validation)

        val ok = h.repo.requestDeviceReEnrollmentAuth(device1, "new-token-123")
        assertTrue(ok is AppResult.Success)
        val data = (ok as AppResult.Success).data
        assertEquals(device1, data.deviceId)
        assertEquals(grant, data.reEnrollmentToken)
        assertEquals(ts, data.expiresAt)
        assertEquals(1, h.transport.calls.size)
    }

    @Test
    fun reEnrollRevokedDevice_persistsIdentityWithoutTokenAndHandlesErrors() = runTest {
        val grant = "b".repeat(64)
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, body ->
                assertTrue(body.contains("\"re_enroll\""))
                assertTrue(body.contains("\"re_enrollment_token\":\"$grant\""))
                assertTrue(body.contains("\"fcm_token\":\"rotated-fcm-xyz\""))
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val badGrant = h.repo.reEnrollRevokedDevice(device1, "short-grant", "rotated-fcm-xyz")
        assertEquals(AppResult.Failure(AppError.ReEnrollmentAuthInvalid), badGrant)
        assertEquals(0, h.transport.calls.size)

        val ok = h.repo.reEnrollRevokedDevice(device1, grant, "rotated-fcm-xyz")
        assertTrue(ok is AppResult.Success)
        val stored = h.store.getForUser(userA)
        assertNotNull(stored)
        assertEquals(device1, stored?.deviceId)
        assertEquals(true, stored?.isPrimaryAlarmDevice)
        // Ensure raw FCM token and grant token are NEVER persisted in DeviceIdentityStore.
        val rawPrefs = h.prefs.values.values.joinToString("|")
        assertFalse(rawPrefs.contains("rotated-fcm-xyz"))
        assertFalse(rawPrefs.contains(grant))
    }

    @Test
    fun reEnrollRevokedDevice_midFlightCleanup_discardsStaleResponse() = runTest {
        val grant = "c".repeat(64)
        val gate = CompletableDeferred<Unit>()
        val h = TestHarness(
            scope = this,
            currentUser = userA,
            handler = { _, _ ->
                gate.await()
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$device1","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            },
        )

        val inFlight = async { h.repo.reEnrollRevokedDevice(device1, grant, "tok-clean") }
        runCurrent()
        h.barrierStore.isCleanupInProgress = true
        gate.complete(Unit)

        assertEquals(AppResult.Failure(AppError.Unauthorized), inFlight.await())
        assertNull(h.store.getIdentity())
    }
}

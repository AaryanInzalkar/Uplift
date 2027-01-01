package com.uplift.app.features.auth

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthBootstrapViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class MemoryStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
        private val onCommit: ((Boolean, String?) -> Unit)? = null,
    ) : BarrierStateStore {
        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            onCommit?.invoke(cleanupInProgress, lastActiveUserId)
            return true
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun dirtyBarrierFailure_blocksAppStartupFailClosed() = runTest {
        val store = MemoryStore(isCleanupInProgress = true, lastActiveUserId = "u1")
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith {
                { throw IllegalStateException("disk error") }
            },
        )
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = AuthBootstrapViewModel(
            authRepository = mockk(relaxed = true),
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertEquals(BootstrapState.BlockedByCleanup, vm.state.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun noSession_routesToWelcome() = runTest {
        val barrier = AccountTransitionBarrier(
            stateStore = MemoryStore(),
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Success(null)

        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertEquals(BootstrapState.GoToWelcome, vm.state.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun tempUsernameProfile_routesToProfileSetup() = runTest {
        val barrier = AccountTransitionBarrier(
            stateStore = MemoryStore(),
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Success("u1")
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile(
                id = "u1",
                username = "user_0123456789abcdef",
                displayName = "New User",
            ),
        )

        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = profileRepo,
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertEquals(BootstrapState.GoToProfileSetup, vm.state.value)
        verify(exactly = 1) { trigger.triggerAsync() }
        verify(exactly = 1) { recipientTrigger.triggerAsync(RecipientForegroundSyncReason.AUTH_READY) }
    }

    @Test
    fun unconfiguredBackend_surfacesClearErrorWithoutCrashing() = runTest {
        val barrier = AccountTransitionBarrier(
            stateStore = MemoryStore(),
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        every { authRepo.isConfigured } returns false

        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertTrue(vm.state.value is BootstrapState.Error)
        assertEquals(
            AppError.NotConfigured.toUserMessage(),
            (vm.state.value as BootstrapState.Error).message,
        )
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun completedProfile_routesToHome() = runTest {
        val barrier = AccountTransitionBarrier(
            stateStore = MemoryStore(),
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Success("u1")
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile(
                id = "u1",
                username = "alice",
                displayName = "Alice",
                onboardingCompletedAt = "2026-12-22T00:00:00Z",
            ),
        )

        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = AuthBootstrapViewModel(authRepo, profileRepo, deviceRepo, barrier, trigger, recipientTrigger)
        advanceUntilIdle()
        assertEquals(BootstrapState.GoToHome, vm.state.value)
        verify(exactly = 1) { trigger.triggerAsync() }
        verify(exactly = 1) { recipientTrigger.triggerAsync(RecipientForegroundSyncReason.AUTH_READY) }
    }

    @Test
    fun accountSwitchCleanupBlocked_doesNotTriggerSenderRefresh() = runTest {
        val store = MemoryStore(isCleanupInProgress = false, lastActiveUserId = "prev-user")
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { stage ->
                if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                    { throw IllegalStateException("room wipe failed") }
                } else {
                    {}
                }
            },
        )
        val authRepo = mockk<AuthRepository>()
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Success("u1")
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertEquals(BootstrapState.BlockedByCleanup, vm.state.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun restoreSessionFailure_doesNotTriggerSenderRefresh() = runTest {
        val barrier = AccountTransitionBarrier(
            stateStore = MemoryStore(),
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Failure(AppError.NetworkUnavailable)
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertTrue(vm.state.value is BootstrapState.Error)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun senderRefresh_triggersOnlyAfterEnsureReadyForAccountCommits() = runTest {
        val events = mutableListOf<String>()
        val store = MemoryStore(
            onCommit = { cleanupInProgress, lastActive ->
                if (!cleanupInProgress && lastActive == "u1") {
                    events += "barrier_ready"
                }
            },
        )
        val barrier = AccountTransitionBarrier(
            stateStore = store,
            stageRunners = AccountCleanupStage.entries.associateWith { {} },
        )
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.isConfigured } returns true
        coEvery { authRepo.restoreSession() } returns AppResult.Success("u1")
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile(
                id = "u1",
                username = "alice",
                displayName = "Alice",
                onboardingCompletedAt = "2026-12-22T00:00:00Z",
            ),
        )
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger> {
            every { triggerAsync() } answers { events += "trigger_async" }
        }
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger> {
            every { triggerAsync(RecipientForegroundSyncReason.AUTH_READY) } answers { events += "recipient_auth_ready" }
        }

        val vm = AuthBootstrapViewModel(
            authRepository = authRepo,
            profileRepository = profileRepo,
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )

        advanceUntilIdle()
        assertEquals(BootstrapState.GoToHome, vm.state.value)
        assertEquals(listOf("barrier_ready", "trigger_async", "recipient_auth_ready"), events)
    }
}

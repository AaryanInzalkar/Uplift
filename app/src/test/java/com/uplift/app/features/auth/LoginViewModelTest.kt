package com.uplift.app.features.auth

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {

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
    fun invalidEmailAndEmptyPassword_showFieldErrorsWithoutSubmitting() = runTest {
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = LoginViewModel(
            authRepository = mockk(relaxed = true),
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                MemoryStore(),
                AccountCleanupStage.entries.associateWith { {} },
            ),
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )
        vm.onEmailChanged("invalid")
        vm.submit()

        assertNotNull(vm.uiState.value.emailError)
        assertNotNull(vm.uiState.value.passwordError)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun unverifiedEmailError_enablesResendAndPreservesInput() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.signInWithEmail("alice@example.com", "password123") } returns
            AppResult.Failure(AppError.EmailNotVerified)

        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)
        val vm = LoginViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                MemoryStore(),
                AccountCleanupStage.entries.associateWith { {} },
            ),
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("password123")
        vm.submit()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.showResendVerification)
        assertEquals("alice@example.com", vm.uiState.value.email)
        assertEquals("password123", vm.uiState.value.password)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun successfulLogin_triggersSenderRefreshOnlyAfterBarrierReady() = runTest {
        val events = mutableListOf<String>()
        val store = MemoryStore(
            onCommit = { cleanupInProgress, lastActive ->
                if (!cleanupInProgress && lastActive == "u1") {
                    events += "barrier_ready"
                }
            },
        )
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        coEvery { authRepo.signInWithEmail("alice@example.com", "password123") } returns
            AppResult.Success("u1")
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

        val vm = LoginViewModel(
            authRepository = authRepo,
            profileRepository = profileRepo,
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                store,
                AccountCleanupStage.entries.associateWith { {} },
            ),
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("password123")
        vm.submit()
        advanceUntilIdle()

        assertEquals(LoginDestination.Home, vm.destination.value)
        assertEquals(listOf("barrier_ready", "trigger_async", "recipient_auth_ready"), events)
    }

    @Test
    fun blockedBarrierAfterLogin_doesNotTriggerSenderRefresh() = runTest {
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
        coEvery { authRepo.signInWithEmail("alice@example.com", "password123") } returns
            AppResult.Success("u1")
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = LoginViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("password123")
        vm.submit()
        advanceUntilIdle()

        assertEquals("Unable to clear previous account data. Please try again.", vm.uiState.value.generalError)
        assertEquals(null, vm.destination.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun invalidCredentials_doesNotTriggerSenderRefresh() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.signInWithEmail("alice@example.com", "wrong-pass") } returns
            AppResult.Failure(AppError.InvalidCredentials)
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = LoginViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                MemoryStore(),
                AccountCleanupStage.entries.associateWith { {} },
            ),
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
        )
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("wrong-pass")
        vm.submit()
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.generalError)
        assertEquals(null, vm.destination.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }
}

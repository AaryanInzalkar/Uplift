package com.uplift.app.features.auth

import androidx.lifecycle.SavedStateHandle
import androidx.navigation.toRoute
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.navigation.VerifyEmailRoute
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VerifyEmailViewModelTest {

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
        mockkStatic("androidx.navigation.SavedStateHandleKt")
    }

    @After
    fun tearDown() {
        unmockkStatic("androidx.navigation.SavedStateHandleKt")
        Dispatchers.resetMain()
    }

    private fun buildViewModel(
        authRepository: AuthRepository,
        profileRepository: ProfileRepository = mockk(relaxed = true),
        barrier: AccountTransitionBarrier = AccountTransitionBarrier(
            MemoryStore(),
            AccountCleanupStage.entries.associateWith { {} },
        ),
        trigger: SenderAlarmForegroundRefreshTrigger = mockk(relaxed = true),
        recipientTrigger: RecipientAlarmForegroundSyncTrigger = mockk(relaxed = true),
    ): VerifyEmailViewModel {
        val savedStateHandle = SavedStateHandle()
        every { savedStateHandle.toRoute<VerifyEmailRoute>() } returns VerifyEmailRoute("alice@example.com")
        return VerifyEmailViewModel(
            savedStateHandle = savedStateHandle,
            authRepository = authRepository,
            profileRepository = profileRepository,
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = barrier,
            senderAlarmForegroundRefreshTrigger = trigger,
            recipientAlarmForegroundSyncTrigger = recipientTrigger,
            appConfig = AppConfig(),
        )
    }

    @Test
    fun verifiedSession_triggersSenderRefreshOnlyAfterBarrierReady() = runTest {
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
        coEvery { authRepo.refreshSession() } returns AppResult.Success("u1")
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

        val vm = buildViewModel(
            authRepository = authRepo,
            profileRepository = profileRepo,
            barrier = AccountTransitionBarrier(
                store,
                AccountCleanupStage.entries.associateWith { {} },
            ),
            trigger = trigger,
            recipientTrigger = recipientTrigger,
        )
        vm.checkVerified()
        advanceUntilIdle()

        assertEquals(LoginDestination.Home, vm.verifiedDestination.value)
        assertEquals(listOf("barrier_ready", "trigger_async", "recipient_auth_ready"), events)
    }

    @Test
    fun unverifiedEmail_doesNotTriggerSenderRefresh() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.refreshSession() } returns AppResult.Success(null)
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = buildViewModel(authRepository = authRepo, trigger = trigger, recipientTrigger = recipientTrigger)
        vm.checkVerified()
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.infoMessage)
        assertNull(vm.verifiedDestination.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun blockedBarrierAfterVerification_doesNotTriggerSenderRefresh() = runTest {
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
        coEvery { authRepo.refreshSession() } returns AppResult.Success("u1")
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = buildViewModel(
            authRepository = authRepo,
            barrier = barrier,
            trigger = trigger,
            recipientTrigger = recipientTrigger,
        )
        vm.checkVerified()
        advanceUntilIdle()

        assertEquals("Unable to clear previous account data. Please try again.", vm.uiState.value.errorMessage)
        assertNull(vm.verifiedDestination.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }

    @Test
    fun failedRefreshWithNoCurrentUser_doesNotTriggerSenderRefresh() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.refreshSession() } returns AppResult.Failure(AppError.NetworkUnavailable)
        every { authRepo.currentUserIdOrNull() } returns null
        val trigger = mockk<SenderAlarmForegroundRefreshTrigger>(relaxed = true)
        val recipientTrigger = mockk<RecipientAlarmForegroundSyncTrigger>(relaxed = true)

        val vm = buildViewModel(authRepository = authRepo, trigger = trigger, recipientTrigger = recipientTrigger)
        vm.checkVerified()
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.infoMessage)
        assertNull(vm.verifiedDestination.value)
        verify(exactly = 0) { trigger.triggerAsync() }
        verify(exactly = 0) { recipientTrigger.triggerAsync(any()) }
    }
}

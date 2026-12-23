package com.uplift.app.features.profile

import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class MemoryStore(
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

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun confirmSignOut_completesEvenWhenRemoteRevokeFailsOffline() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        val deviceRepo = mockk<DeviceRepository>()
        every { authRepo.currentUserIdOrNull() } returns "u1"
        every { authRepo.currentUserEmailOrNull() } returns "alice@example.com"
        coEvery { profileRepo.getCachedProfile("u1") } returns null
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile("u1", "alice", "Alice"),
        )
        coEvery { deviceRepo.revokeCurrentDeviceBestEffort() } throws IOException("offline")
        coEvery { authRepo.signOutBestEffort() } throws IOException("offline")

        val barrier = AccountTransitionBarrier(
            MemoryStore(lastActiveUserId = "u1"),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val vm = ProfileViewModel(authRepo, profileRepo, deviceRepo, barrier, AppConfig())
        advanceUntilIdle()

        vm.confirmSignOut()
        advanceUntilIdle()

        assertTrue(vm.signedOut.value)
    }

    @Test
    fun confirmSignOut_blocksNavigationWhenLocalCleanupFails() = runTest {
        val authRepo = mockk<AuthRepository>(relaxed = true)
        val profileRepo = mockk<ProfileRepository>(relaxed = true)
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        every { authRepo.currentUserIdOrNull() } returns "u1"
        coEvery { profileRepo.getCachedProfile("u1") } returns null
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile("u1", "alice", "Alice"),
        )

        val barrier = AccountTransitionBarrier(
            MemoryStore(lastActiveUserId = "u1"),
            AccountCleanupStage.entries.associateWith { stage ->
                {
                    if (stage == AccountCleanupStage.CLEAR_ROOM_DB) {
                        throw RuntimeException("Room busy")
                    }
                }
            },
        )
        val vm = ProfileViewModel(authRepo, profileRepo, deviceRepo, barrier, AppConfig())
        advanceUntilIdle()

        vm.confirmSignOut()
        advanceUntilIdle()

        assertFalse(vm.signedOut.value)
        assertNotNull(vm.uiState.value.signOutError)
        assertTrue(barrier.isCleanupPending())
    }

    @Test
    fun changePassword_validatesMatchAndUpdates() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.currentUserIdOrNull() } returns "u1"
        every { authRepo.currentUserEmailOrNull() } returns "alice@example.com"
        coEvery { profileRepo.getCachedProfile("u1") } returns null
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile("u1", "alice", "Alice"),
        )
        coEvery { authRepo.updatePassword("NewPass123") } returns AppResult.Success(Unit)

        val barrier = AccountTransitionBarrier(
            MemoryStore(lastActiveUserId = "u1"),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val vm = ProfileViewModel(authRepo, profileRepo, mockk(relaxed = true), barrier, AppConfig())
        advanceUntilIdle()

        vm.onOpenChangePassword()
        vm.onNewPasswordChanged("NewPass123")
        vm.onConfirmPasswordChanged("Mismatch")
        vm.submitChangePassword()
        assertNotNull(vm.uiState.value.confirmPasswordError)

        vm.onConfirmPasswordChanged("NewPass123")
        vm.submitChangePassword()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.showChangePasswordSheet)
        assertEquals("Password updated.", vm.uiState.value.passwordUpdatedMessage)
    }
}

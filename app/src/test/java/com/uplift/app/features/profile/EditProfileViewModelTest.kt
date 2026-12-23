package com.uplift.app.features.profile

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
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

@OptIn(ExperimentalCoroutinesApi::class)
class EditProfileViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun dirtyFormGuard_promptsBeforeDiscardingChanges() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.currentUserIdOrNull() } returns "u1"
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile("u1", "alice", "Alice", "Initial bio"),
        )

        val vm = EditProfileViewModel(authRepo, profileRepo, AppConfig())
        advanceUntilIdle()

        var popped = false
        vm.requestNavigateBack { popped = true }
        assertTrue(popped)

        popped = false
        vm.onDisplayNameChanged("Alice Updated")
        assertTrue(vm.uiState.value.isDirty)
        vm.requestNavigateBack { popped = true }
        assertFalse(popped)
        assertTrue(vm.uiState.value.showDiscardDialog)
    }

    @Test
    fun saveFailure_preservesEditsAndSurfacesError() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.currentUserIdOrNull() } returns "u1"
        coEvery { profileRepo.fetchProfile("u1") } returns AppResult.Success(
            UserProfile("u1", "alice", "Alice", "Initial"),
        )
        coEvery { profileRepo.updateProfile("u1", "New Name", "alice", "New Bio", false) } returns
            AppResult.Failure(AppError.NetworkUnavailable)

        val vm = EditProfileViewModel(authRepo, profileRepo, AppConfig())
        advanceUntilIdle()

        vm.onDisplayNameChanged("New Name")
        vm.onBioChanged("New Bio")
        vm.save()
        advanceUntilIdle()

        assertFalse(vm.saved.value)
        assertEquals("New Name", vm.uiState.value.displayName)
        assertEquals("New Bio", vm.uiState.value.bio)
        assertNotNull(vm.uiState.value.generalError)
    }
}

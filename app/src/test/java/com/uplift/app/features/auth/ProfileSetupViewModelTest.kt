package com.uplift.app.features.auth

import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSetupViewModelTest {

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
    fun avatarUploadFailure_stillCompletesProfileSetupWithWarning() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val uri = mockk<Uri>(relaxed = true)

        every { authRepo.currentUserIdOrNull() } returns "u1"
        coEvery { profileRepo.checkUsernameAvailability(any()) } returns
            AppResult.Success(com.uplift.app.domain.repository.UsernameAvailability(true, "alice_01"))
        coEvery { profileRepo.updateProfile("u1", "Alice", "alice_01", "Bio", false) } returns
            AppResult.Success(UserProfile("u1", "alice_01", "Alice", "Bio"))
        coEvery { profileRepo.syncInitialUserSettings("u1", any(), any()) } returns
            AppResult.Success(Unit)
        coEvery { profileRepo.uploadAvatar("u1", uri) } returns
            AppResult.Failure(AppError.InvalidImageFormat)

        val vm = ProfileSetupViewModel(authRepo, profileRepo, deviceRepo, AppConfig())
        vm.onDisplayNameChanged("Alice")
        vm.onUsernameChanged("alice_01")
        vm.onBioChanged("Bio")
        vm.onAvatarSelected(uri)
        vm.submit()
        advanceUntilIdle()

        assertTrue(vm.completed.value)
        assertNotNull(vm.uiState.value.photoWarning)
    }

    @Test
    fun takenUsernameError_preservesFormInputAndSetsFieldError() = runTest {
        val authRepo = mockk<AuthRepository>()
        val profileRepo = mockk<ProfileRepository>()
        every { authRepo.currentUserIdOrNull() } returns "u1"
        coEvery { profileRepo.checkUsernameAvailability(any()) } returns
            AppResult.Success(com.uplift.app.domain.repository.UsernameAvailability(true, "taken_name"))
        coEvery { profileRepo.updateProfile("u1", "Alice", "taken_name", "", false) } returns
            AppResult.Failure(AppError.UsernameTaken)

        val vm = ProfileSetupViewModel(authRepo, profileRepo, mockk(relaxed = true), AppConfig())
        vm.onDisplayNameChanged("Alice")
        vm.onUsernameChanged("taken_name")
        vm.submit()
        advanceUntilIdle()

        assertEquals(false, vm.completed.value)
        assertEquals("Alice", vm.uiState.value.displayName)
        assertEquals("taken_name", vm.uiState.value.username)
        assertNotNull(vm.uiState.value.usernameError)
    }
}

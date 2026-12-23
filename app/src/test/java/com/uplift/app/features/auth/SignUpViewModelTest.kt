package com.uplift.app.features.auth

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SignUpOutcome
import com.uplift.app.domain.repository.AuthRepository
import io.mockk.coEvery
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
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SignUpViewModelTest {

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
    fun missingTermsAndMismatchingPassword_blockSubmit() = runTest {
        val vm = SignUpViewModel(mockk(relaxed = true), AppConfig())
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("StrongPass1")
        vm.onConfirmPasswordChanged("Different1")
        vm.submit()

        assertNotNull(vm.uiState.value.confirmPasswordError)
        assertNotNull(vm.uiState.value.termsError)
    }

    @Test
    fun validSignUp_withVerificationRequired_routesToVerifyEmail() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.signUpWithEmail("alice@example.com", "StrongPass1") } returns
            AppResult.Success(SignUpOutcome.EmailVerificationRequired)

        val vm = SignUpViewModel(authRepo, AppConfig())
        vm.onEmailChanged("  alice@example.com ")
        vm.onPasswordChanged("StrongPass1")
        vm.onConfirmPasswordChanged("StrongPass1")
        vm.onTermsChanged(true)
        vm.submit()
        advanceUntilIdle()

        assertEquals(
            SignUpDestination.VerifyEmail("alice@example.com"),
            vm.destination.value,
        )
    }
}

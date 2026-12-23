package com.uplift.app.features.auth

import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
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
    fun invalidEmailAndEmptyPassword_showFieldErrorsWithoutSubmitting() = runTest {
        val vm = LoginViewModel(
            authRepository = mockk(relaxed = true),
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                MemoryStore(),
                AccountCleanupStage.entries.associateWith { {} },
            ),
        )
        vm.onEmailChanged("invalid")
        vm.submit()

        assertNotNull(vm.uiState.value.emailError)
        assertNotNull(vm.uiState.value.passwordError)
    }

    @Test
    fun unverifiedEmailError_enablesResendAndPreservesInput() = runTest {
        val authRepo = mockk<AuthRepository>()
        coEvery { authRepo.signInWithEmail("alice@example.com", "password123") } returns
            AppResult.Failure(AppError.EmailNotVerified)

        val vm = LoginViewModel(
            authRepository = authRepo,
            profileRepository = mockk(relaxed = true),
            deviceRepository = mockk(relaxed = true),
            accountTransitionBarrier = AccountTransitionBarrier(
                MemoryStore(),
                AccountCleanupStage.entries.associateWith { {} },
            ),
        )
        vm.onEmailChanged("alice@example.com")
        vm.onPasswordChanged("password123")
        vm.submit()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.showResendVerification)
        assertEquals("alice@example.com", vm.uiState.value.email)
        assertEquals("password123", vm.uiState.value.password)
    }
}

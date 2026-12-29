package com.uplift.app.features.auth

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SignUpOutcome
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AuthFlowUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeBarrierStore : BarrierStateStore {
        override var isCleanupInProgress: Boolean = false
        override var lastActiveUserId: String? = null
        override var failedStageName: String? = null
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

    private class FakeAuthRepo : AuthRepository {
        override val isConfigured: Boolean = true
        override fun currentUserIdOrNull(): String? = null
        override fun currentUserEmailOrNull(): String? = null
        override suspend fun restoreSession() = AppResult.Success(null)
        override suspend fun signInWithEmail(email: String, password: String) = AppResult.Success("u1")
        override suspend fun signUpWithEmail(email: String, password: String) =
            AppResult.Success(SignUpOutcome.EmailVerificationRequired)
        override suspend fun resendVerificationEmail(email: String) = AppResult.Success(Unit)
        override suspend fun sendPasswordResetEmail(email: String) = AppResult.Success(Unit)
        override suspend fun updatePassword(newPassword: String) = AppResult.Success(Unit)
        override suspend fun refreshSession() = AppResult.Success(null)
        override suspend fun signOutBestEffort() = Unit
    }

    @Test
    fun welcomeScreen_displaysTaglineAndRoutesWithoutBottomNav() {
        var createClicked = false
        var loginClicked = false

        composeRule.setContent {
            UpliftTheme {
                WelcomeScreen(
                    onCreateAccountClick = { createClicked = true },
                    onLogInClick = { loginClicked = true },
                )
            }
        }

        composeRule.onNodeWithText("Grow together. Get things done.").assertIsDisplayed()
        composeRule.onNodeWithText("Home").assertDoesNotExist()
        composeRule.onNodeWithText("Circles").assertDoesNotExist()

        composeRule.onNodeWithText("Create account").performClick()
        assertTrue(createClicked)
        composeRule.onNodeWithText("Log in").performClick()
        assertTrue(loginClicked)
    }

    @Test
    fun loginScreen_validatesEmptySubmitAndTogglesPasswordVisibility() {
        val barrier = AccountTransitionBarrier(
            FakeBarrierStore(),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val viewModel = LoginViewModel(
            authRepository = FakeAuthRepo(),
            profileRepository = object : ProfileRepository {
                override suspend fun getCachedProfile(userId: String) = null
                override suspend fun fetchProfile(userId: String) =
                    throw AssertionError("Should not fetch on invalid form")
                override suspend fun checkUsernameAvailability(username: String) =
                    throw AssertionError("Unused")
                override suspend fun updateProfile(
                    userId: String,
                    displayName: String,
                    username: String,
                    bio: String?,
                    markOnboardingComplete: Boolean,
                ) = throw AssertionError("Unused")
                override suspend fun markOnboardingCompleted(userId: String) = throw AssertionError("Unused")
                override suspend fun syncInitialUserSettings(userId: String, timezoneId: String, locale: String) =
                    AppResult.Success(Unit)
                override suspend fun uploadAvatar(userId: String, imageUri: android.net.Uri) =
                    throw AssertionError("Unused")
                override suspend fun removeAvatar(userId: String) = throw AssertionError("Unused")
                override suspend fun getSignedAvatarUrl(avatarPath: String) = null
            },
            deviceRepository = object : DeviceRepository {
                override suspend fun registerCurrentDevice() = AppResult.Success("d1")
                override suspend fun ensureDeviceRegistered(reason: DeviceRegistrationReason) =
                    AppResult.Success(StoredDeviceIdentity("d1", "u1", true))
                override suspend fun onFcmTokenRotated(newToken: String) =
                    AppResult.Success(StoredDeviceIdentity("d1", "u1", true))
                override suspend fun requestDeviceReEnrollmentAuth(
                    revokedDeviceId: String,
                    overrideFcmToken: String?,
                ) = AppResult.Success(
                    com.uplift.app.domain.repository.DeviceReEnrollmentAuth("d1", "a".repeat(64), "2026-12-27T00:05:00Z"),
                )
                override suspend fun reEnrollRevokedDevice(
                    revokedDeviceId: String,
                    reEnrollmentToken: String,
                    overrideFcmToken: String?,
                ) = AppResult.Success(StoredDeviceIdentity("d1", "u1", true))
                override suspend fun handleDeviceRevokedOrInvalid(ownerUserId: String, rejectedDeviceId: String) = Unit
                override fun currentDeviceIdentityForUser(ownerUserId: String): StoredDeviceIdentity? = null
                override suspend fun revokeCurrentDeviceBestEffort() = Unit
            },
            accountTransitionBarrier = barrier,
        )

        composeRule.setContent {
            UpliftTheme {
                LoginScreen(
                    onBack = {},
                    onForgotPasswordClick = {},
                    onCreateAccountClick = {},
                    onAuthenticated = {},
                    viewModel = viewModel,
                )
            }
        }

        composeRule.onNodeWithText("Log in").performClick()
        composeRule.onNodeWithText("Email is required.").assertIsDisplayed()
        composeRule.onNodeWithText("Password is required.").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Show password").performClick()
        composeRule.onNodeWithContentDescription("Hide password").assertIsDisplayed()
    }

    @Test
    fun signUpScreen_showsPasswordPolicyUpfrontAndRequiresTerms() {
        val viewModel = SignUpViewModel(FakeAuthRepo(), AppConfig())
        composeRule.setContent {
            UpliftTheme {
                SignUpScreen(
                    onBack = {},
                    onLogInClick = {},
                    onSignedUp = {},
                    viewModel = viewModel,
                )
            }
        }

        composeRule.onNodeWithText("Use at least 8 characters.").assertIsDisplayed()
        composeRule.onNodeWithText("Create account").performClick()
        composeRule.onNodeWithText("Please accept the Terms and Privacy Policy to continue.").assertIsDisplayed()
    }
}

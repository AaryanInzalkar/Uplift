package com.uplift.app.features.profile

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
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import org.junit.Rule
import org.junit.Test

class ProfileScreensUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeBarrierStore : BarrierStateStore {
        override var isCleanupInProgress: Boolean = false
        override var lastActiveUserId: String? = "u1"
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
        override val isConfigured = true
        override fun currentUserIdOrNull() = "u1"
        override fun currentUserEmailOrNull() = "alice@example.com"
        override suspend fun restoreSession() = AppResult.Success("u1")
        override suspend fun signInWithEmail(email: String, password: String) = AppResult.Success("u1")
        override suspend fun signUpWithEmail(email: String, password: String) =
            AppResult.Success(SignUpOutcome.SessionActive)
        override suspend fun resendVerificationEmail(email: String) = AppResult.Success(Unit)
        override suspend fun sendPasswordResetEmail(email: String) = AppResult.Success(Unit)
        override suspend fun updatePassword(newPassword: String) = AppResult.Success(Unit)
        override suspend fun refreshSession() = AppResult.Success("u1")
        override suspend fun signOutBestEffort() = Unit
    }

    private class FakeProfileRepo : ProfileRepository {
        val sample = UserProfile(
            id = "u1",
            username = "alice_01",
            displayName = "Alice Tester",
            bio = "Early riser",
            onboardingCompletedAt = "2026-12-22T00:00:00Z",
        )
        override suspend fun getCachedProfile(userId: String) = sample
        override suspend fun fetchProfile(userId: String) = AppResult.Success(sample)
        override suspend fun checkUsernameAvailability(username: String) =
            throw AssertionError("Unused")
        override suspend fun updateProfile(
            userId: String,
            displayName: String,
            username: String,
            bio: String?,
            markOnboardingComplete: Boolean,
        ) = AppResult.Success(sample)
        override suspend fun markOnboardingCompleted(userId: String) = AppResult.Success(sample)
        override suspend fun syncInitialUserSettings(userId: String, timezoneId: String, locale: String) =
            AppResult.Success(Unit)
        override suspend fun uploadAvatar(userId: String, imageUri: android.net.Uri) =
            AppResult.Success(sample)
        override suspend fun removeAvatar(userId: String) = AppResult.Success(sample)
        override suspend fun getSignedAvatarUrl(avatarPath: String) = null
    }

    @Test
    fun profileScreen_showsRealProfileAndSignOutConfirmationDialog() {
        val barrier = AccountTransitionBarrier(
            FakeBarrierStore(),
            AccountCleanupStage.entries.associateWith { {} },
        )
        val viewModel = ProfileViewModel(
            authRepository = FakeAuthRepo(),
            profileRepository = FakeProfileRepo(),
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
            appConfig = AppConfig(),
        )

        composeRule.setContent {
            UpliftTheme {
                ProfileScreen(viewModel = viewModel)
            }
        }

        composeRule.onNodeWithText("Alice Tester").assertIsDisplayed()
        composeRule.onNodeWithText("@alice_01").assertIsDisplayed()
        composeRule.onNodeWithText("Sign out").performClick()
        composeRule.onNodeWithText("Sign out of Uplift?").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithText("Sign out of Uplift?").assertDoesNotExist()
    }

    @Test
    fun editProfileScreen_dirtyBackPromptsDiscardDialog() {
        val viewModel = EditProfileViewModel(
            authRepository = FakeAuthRepo(),
            profileRepository = FakeProfileRepo(),
            appConfig = AppConfig(),
        )

        composeRule.setContent {
            UpliftTheme {
                EditProfileScreen(onBack = {}, onSaved = {}, viewModel = viewModel)
            }
        }

        composeRule.waitUntil(3_000L) { !viewModel.uiState.value.isLoading }
        viewModel.onDisplayNameChanged("Alice Modified")
        composeRule.onNodeWithContentDescription("Navigate back").performClick()
        composeRule.onNodeWithText("Discard changes?").assertIsDisplayed()
        composeRule.onNodeWithText("Keep editing").performClick()
        composeRule.onNodeWithText("Discard changes?").assertDoesNotExist()
    }
}

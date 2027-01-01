package com.uplift.app.features.auth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.validation.AuthValidators
import com.uplift.app.navigation.VerifyEmailRoute
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class VerifyEmailUiState(
    val email: String = "",
    val maskedEmail: String = "",
    val isChecking: Boolean = false,
    val isResending: Boolean = false,
    val resendCooldownSeconds: Int = 0,
    val infoMessage: String? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class VerifyEmailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val deviceRepository: DeviceRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val senderAlarmForegroundRefreshTrigger: SenderAlarmForegroundRefreshTrigger,
    private val recipientAlarmForegroundSyncTrigger: RecipientAlarmForegroundSyncTrigger,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val route = savedStateHandle.toRoute<VerifyEmailRoute>()

    private val _uiState = MutableStateFlow(
        VerifyEmailUiState(
            email = route.email,
            maskedEmail = AuthValidators.maskEmail(route.email),
        ),
    )
    val uiState: StateFlow<VerifyEmailUiState> = _uiState.asStateFlow()

    private val _verifiedDestination = MutableStateFlow<LoginDestination?>(null)
    val verifiedDestination: StateFlow<LoginDestination?> = _verifiedDestination.asStateFlow()

    fun checkVerified() {
        val current = _uiState.value
        if (current.isChecking) return
        viewModelScope.launch {
            _uiState.update { it.copy(isChecking = true, errorMessage = null, infoMessage = null) }
            val userId = when (val refresh = authRepository.refreshSession()) {
                is AppResult.Success -> refresh.data
                is AppResult.Failure -> authRepository.currentUserIdOrNull()
            }

            if (userId == null) {
                _uiState.update {
                    it.copy(
                        isChecking = false,
                        infoMessage = "We haven't confirmed verification yet. Open the link in your email and try again.",
                    )
                }
                return@launch
            }

            if (accountTransitionBarrier.ensureReadyForAccount(userId) is BarrierResult.Blocked) {
                _uiState.update {
                    it.copy(
                        isChecking = false,
                        errorMessage = "Unable to clear previous account data. Please try again.",
                    )
                }
                return@launch
            }

            launch { deviceRepository.registerCurrentDevice() }
            senderAlarmForegroundRefreshTrigger.triggerAsync()
            recipientAlarmForegroundSyncTrigger.triggerAsync(RecipientForegroundSyncReason.AUTH_READY)

            val next = when (val profileResult = profileRepository.fetchProfile(userId)) {
                is AppResult.Success -> when {
                    profileResult.data.hasTemporaryUsername -> LoginDestination.ProfileSetup
                    !profileResult.data.isOnboardingComplete -> LoginDestination.Onboarding
                    else -> LoginDestination.Home
                }
                is AppResult.Failure -> LoginDestination.ProfileSetup
            }
            _uiState.update { it.copy(isChecking = false) }
            _verifiedDestination.value = next
        }
    }

    fun resendEmail() {
        val current = _uiState.value
        if (current.isResending || current.resendCooldownSeconds > 0) return
        viewModelScope.launch {
            _uiState.update { it.copy(isResending = true, errorMessage = null, infoMessage = null) }
            when (val result = authRepository.resendVerificationEmail(current.email)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isResending = false,
                            infoMessage = "Verification email sent.",
                            resendCooldownSeconds = appConfig.verificationResendCooldownSeconds,
                        )
                    }
                    startCooldown()
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isResending = false, errorMessage = result.error.toUserMessage())
                }
            }
        }
    }

    private fun startCooldown() {
        viewModelScope.launch {
            while (_uiState.value.resendCooldownSeconds > 0) {
                delay(1_000L)
                _uiState.update {
                    it.copy(resendCooldownSeconds = (it.resendCooldownSeconds - 1).coerceAtLeast(0))
                }
            }
        }
    }

    fun consumeDestination() {
        _verifiedDestination.value = null
    }
}

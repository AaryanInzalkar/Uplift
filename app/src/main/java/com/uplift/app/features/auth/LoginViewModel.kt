package com.uplift.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.validation.AuthValidators
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LoginUiState(
    val email: String = "",
    val password: String = "",
    val emailError: String? = null,
    val passwordError: String? = null,
    val generalError: String? = null,
    val showResendVerification: Boolean = false,
    val verificationResentMessage: String? = null,
    val isLoading: Boolean = false,
    val isResendingVerification: Boolean = false,
)

sealed interface LoginDestination {
    data object ProfileSetup : LoginDestination
    data object Onboarding : LoginDestination
    data object Home : LoginDestination
}

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val deviceRepository: DeviceRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val senderAlarmForegroundRefreshTrigger: SenderAlarmForegroundRefreshTrigger,
    private val recipientAlarmForegroundSyncTrigger: RecipientAlarmForegroundSyncTrigger,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private val _destination = MutableStateFlow<LoginDestination?>(null)
    val destination: StateFlow<LoginDestination?> = _destination.asStateFlow()

    fun onEmailChanged(value: String) {
        _uiState.update {
            it.copy(
                email = value,
                emailError = null,
                generalError = null,
                showResendVerification = false,
                verificationResentMessage = null,
            )
        }
    }

    fun onPasswordChanged(value: String) {
        _uiState.update {
            it.copy(
                password = value,
                passwordError = null,
                generalError = null,
            )
        }
    }

    fun submit() {
        val current = _uiState.value
        if (current.isLoading) return

        val emailError = AuthValidators.validateEmail(current.email)
        val passwordError = AuthValidators.validateLoginPassword(current.password)
        if (emailError != null || passwordError != null) {
            _uiState.update {
                it.copy(emailError = emailError, passwordError = passwordError)
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    generalError = null,
                    showResendVerification = false,
                    verificationResentMessage = null,
                )
            }

            when (val result = authRepository.signInWithEmail(current.email, current.password)) {
                is AppResult.Success -> {
                    val userId = result.data
                    // Fail-closed account switch check before reading any cached data.
                    val barrier = accountTransitionBarrier.ensureReadyForAccount(userId)
                    if (barrier is BarrierResult.Blocked) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                generalError = "Unable to clear previous account data. Please try again.",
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
                    _uiState.update { it.copy(isLoading = false) }
                    _destination.value = next
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            generalError = result.error.toUserMessage(),
                            showResendVerification = result.error is AppError.EmailNotVerified,
                        )
                    }
                }
            }
        }
    }

    fun resendVerification() {
        val current = _uiState.value
        if (current.isResendingVerification) return
        viewModelScope.launch {
            _uiState.update { it.copy(isResendingVerification = true, verificationResentMessage = null) }
            when (val result = authRepository.resendVerificationEmail(current.email)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(
                        isResendingVerification = false,
                        verificationResentMessage = "Verification email sent.",
                    )
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(
                        isResendingVerification = false,
                        generalError = result.error.toUserMessage(),
                    )
                }
            }
        }
    }

    fun consumeDestination() {
        _destination.value = null
    }
}

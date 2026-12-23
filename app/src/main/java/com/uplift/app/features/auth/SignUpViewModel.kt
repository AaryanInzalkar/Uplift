package com.uplift.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SignUpOutcome
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.validation.AuthValidators
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SignUpUiState(
    val email: String = "",
    val password: String = "",
    val confirmPassword: String = "",
    val acceptedTerms: Boolean = false,
    val emailError: String? = null,
    val passwordError: String? = null,
    val confirmPasswordError: String? = null,
    val termsError: String? = null,
    val generalError: String? = null,
    val isLoading: Boolean = false,
)

sealed interface SignUpDestination {
    data class VerifyEmail(val email: String) : SignUpDestination
    data object ProfileSetup : SignUpDestination
}

@HiltViewModel
class SignUpViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SignUpUiState())
    val uiState: StateFlow<SignUpUiState> = _uiState.asStateFlow()

    private val _destination = MutableStateFlow<SignUpDestination?>(null)
    val destination: StateFlow<SignUpDestination?> = _destination.asStateFlow()

    fun onEmailChanged(value: String) {
        _uiState.update { it.copy(email = value, emailError = null, generalError = null) }
    }

    fun onPasswordChanged(value: String) {
        _uiState.update { it.copy(password = value, passwordError = null, generalError = null) }
    }

    fun onConfirmPasswordChanged(value: String) {
        _uiState.update {
            it.copy(confirmPassword = value, confirmPasswordError = null, generalError = null)
        }
    }

    fun onTermsChanged(checked: Boolean) {
        _uiState.update { it.copy(acceptedTerms = checked, termsError = null) }
    }

    fun submit() {
        val current = _uiState.value
        if (current.isLoading) return

        val emailError = AuthValidators.validateEmail(current.email)
        val passwordError = AuthValidators.validateNewPassword(current.password, appConfig)
        val confirmError = AuthValidators.validateConfirmPassword(current.password, current.confirmPassword)
        val termsError = if (!current.acceptedTerms) {
            "Please accept the Terms and Privacy Policy to continue."
        } else {
            null
        }

        if (emailError != null || passwordError != null || confirmError != null || termsError != null) {
            _uiState.update {
                it.copy(
                    emailError = emailError,
                    passwordError = passwordError,
                    confirmPasswordError = confirmError,
                    termsError = termsError,
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, generalError = null) }
            val normalizedEmail = AuthValidators.normalizeEmail(current.email)
            when (val result = authRepository.signUpWithEmail(normalizedEmail, current.password)) {
                is AppResult.Success -> {
                    _uiState.update { it.copy(isLoading = false) }
                    _destination.value = when (result.data) {
                        SignUpOutcome.EmailVerificationRequired ->
                            SignUpDestination.VerifyEmail(normalizedEmail)
                        SignUpOutcome.SessionActive ->
                            SignUpDestination.ProfileSetup
                    }
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            generalError = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun consumeDestination() {
        _destination.value = null
    }
}

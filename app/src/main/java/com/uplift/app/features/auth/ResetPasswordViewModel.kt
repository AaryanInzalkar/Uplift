package com.uplift.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.validation.AuthValidators
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ResetPasswordUiState(
    val newPassword: String = "",
    val confirmPassword: String = "",
    val passwordError: String? = null,
    val confirmError: String? = null,
    val generalError: String? = null,
    val isLoading: Boolean = false,
    val completed: Boolean = false,
)

@HiltViewModel
class ResetPasswordViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ResetPasswordUiState())
    val uiState: StateFlow<ResetPasswordUiState> = _uiState.asStateFlow()

    fun onNewPasswordChanged(value: String) {
        _uiState.update { it.copy(newPassword = value, passwordError = null, generalError = null) }
    }

    fun onConfirmPasswordChanged(value: String) {
        _uiState.update { it.copy(confirmPassword = value, confirmError = null, generalError = null) }
    }

    fun submit() {
        val current = _uiState.value
        if (current.isLoading) return

        val pwError = AuthValidators.validateNewPassword(current.newPassword, appConfig)
        val confirmError = AuthValidators.validateConfirmPassword(current.newPassword, current.confirmPassword)
        if (pwError != null || confirmError != null) {
            _uiState.update { it.copy(passwordError = pwError, confirmError = confirmError) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, generalError = null) }
            when (val result = authRepository.updatePassword(current.newPassword)) {
                is AppResult.Success -> _uiState.update { it.copy(isLoading = false, completed = true) }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isLoading = false, generalError = result.error.toUserMessage())
                }
            }
        }
    }
}

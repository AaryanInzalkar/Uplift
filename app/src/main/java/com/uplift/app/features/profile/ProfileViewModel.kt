package com.uplift.app.features.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.UserProfile
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.validation.AuthValidators
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ProfileUiState(
    val profile: UserProfile? = null,
    val email: String? = null,
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val isSigningOut: Boolean = false,
    val signOutError: String? = null,
    val showSignOutDialog: Boolean = false,
    val showChangePasswordSheet: Boolean = false,
    val newPassword: String = "",
    val confirmPassword: String = "",
    val passwordError: String? = null,
    val confirmPasswordError: String? = null,
    val passwordGeneralError: String? = null,
    val isUpdatingPassword: Boolean = false,
    val passwordUpdatedMessage: String? = null,
)

@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val deviceRepository: DeviceRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileUiState())
    val uiState: StateFlow<ProfileUiState> = _uiState.asStateFlow()

    private val _signedOut = MutableStateFlow(false)
    val signedOut: StateFlow<Boolean> = _signedOut.asStateFlow()

    init {
        loadProfile()
    }

    fun loadProfile() {
        val userId = authRepository.currentUserIdOrNull() ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = it.profile == null,
                    errorMessage = null,
                    email = authRepository.currentUserEmailOrNull(),
                )
            }
            val cached = profileRepository.getCachedProfile(userId)
            if (cached != null && _uiState.value.profile == null) {
                _uiState.update { it.copy(profile = cached) }
            }
            when (val result = profileRepository.fetchProfile(userId)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(profile = result.data, isLoading = false, errorMessage = null)
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = if (it.profile == null) result.error.toUserMessage() else null,
                    )
                }
            }
        }
    }

    fun onSignOutRequested() {
        _uiState.update { it.copy(showSignOutDialog = true, signOutError = null) }
    }

    fun onSignOutDismissed() {
        _uiState.update { it.copy(showSignOutDialog = false) }
    }

    fun confirmSignOut() {
        if (_uiState.value.isSigningOut) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(showSignOutDialog = false, isSigningOut = true, signOutError = null)
            }
            val result = accountTransitionBarrier.beginLogoutAndCleanup {
                deviceRepository.revokeCurrentDeviceBestEffort()
                authRepository.signOutBestEffort()
            }
            when (result) {
                BarrierResult.Clean -> {
                    _uiState.update { it.copy(isSigningOut = false) }
                    _signedOut.value = true
                }
                is BarrierResult.Blocked -> {
                    _uiState.update {
                        it.copy(
                            isSigningOut = false,
                            signOutError = "Could not finish clearing local account data. Tap Retry to complete sign-out.",
                        )
                    }
                }
            }
        }
    }

    fun onOpenChangePassword() {
        _uiState.update {
            it.copy(
                showChangePasswordSheet = true,
                newPassword = "",
                confirmPassword = "",
                passwordError = null,
                confirmPasswordError = null,
                passwordGeneralError = null,
                passwordUpdatedMessage = null,
            )
        }
    }

    fun onDismissChangePassword() {
        _uiState.update { it.copy(showChangePasswordSheet = false) }
    }

    fun onNewPasswordChanged(value: String) {
        _uiState.update { it.copy(newPassword = value, passwordError = null, passwordGeneralError = null) }
    }

    fun onConfirmPasswordChanged(value: String) {
        _uiState.update {
            it.copy(confirmPassword = value, confirmPasswordError = null, passwordGeneralError = null)
        }
    }

    fun submitChangePassword() {
        val current = _uiState.value
        if (current.isUpdatingPassword) return

        val pwError = AuthValidators.validateNewPassword(current.newPassword, appConfig)
        val confirmError = AuthValidators.validateConfirmPassword(current.newPassword, current.confirmPassword)
        if (pwError != null || confirmError != null) {
            _uiState.update { it.copy(passwordError = pwError, confirmPasswordError = confirmError) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingPassword = true, passwordGeneralError = null) }
            when (val result = authRepository.updatePassword(current.newPassword)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(
                        isUpdatingPassword = false,
                        showChangePasswordSheet = false,
                        newPassword = "",
                        confirmPassword = "",
                        passwordUpdatedMessage = "Password updated.",
                    )
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(
                        isUpdatingPassword = false,
                        passwordGeneralError = result.error.toUserMessage(),
                    )
                }
            }
        }
    }

    fun consumePasswordUpdatedMessage() {
        _uiState.update { it.copy(passwordUpdatedMessage = null) }
    }

    fun consumeSignedOut() {
        _signedOut.value = false
    }
}

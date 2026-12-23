package com.uplift.app.features.auth

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.validation.ProfileValidators
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject

enum class UsernameCheckStatus {
    Idle,
    Checking,
    Available,
    Taken,
}

data class ProfileSetupUiState(
    val displayName: String = "",
    val username: String = "",
    val bio: String = "",
    val selectedAvatarUri: Uri? = null,
    val displayNameError: String? = null,
    val usernameError: String? = null,
    val bioError: String? = null,
    val usernameStatus: UsernameCheckStatus = UsernameCheckStatus.Idle,
    val generalError: String? = null,
    val photoWarning: String? = null,
    val isSaving: Boolean = false,
)

@HiltViewModel
class ProfileSetupViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val deviceRepository: DeviceRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileSetupUiState())
    val uiState: StateFlow<ProfileSetupUiState> = _uiState.asStateFlow()

    private val _completed = MutableStateFlow(false)
    val completed: StateFlow<Boolean> = _completed.asStateFlow()

    private var usernameCheckJob: Job? = null

    fun onDisplayNameChanged(value: String) {
        _uiState.update { it.copy(displayName = value, displayNameError = null, generalError = null) }
    }

    fun onUsernameChanged(value: String) {
        _uiState.update {
            it.copy(
                username = value,
                usernameError = null,
                usernameStatus = UsernameCheckStatus.Idle,
                generalError = null,
            )
        }
        usernameCheckJob?.cancel()
        val validationError = ProfileValidators.validateUsername(value, appConfig)
        if (validationError != null) return

        usernameCheckJob = viewModelScope.launch {
            delay(400L)
            _uiState.update { it.copy(usernameStatus = UsernameCheckStatus.Checking) }
            when (val result = profileRepository.checkUsernameAvailability(value)) {
                is AppResult.Success -> {
                    if (_uiState.value.username.trim().equals(value.trim(), ignoreCase = true)) {
                        _uiState.update {
                            it.copy(
                                usernameStatus = if (result.data.available) {
                                    UsernameCheckStatus.Available
                                } else {
                                    UsernameCheckStatus.Taken
                                },
                                usernameError = if (result.data.available) {
                                    null
                                } else {
                                    "That username is already taken."
                                },
                            )
                        }
                    }
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(usernameStatus = UsernameCheckStatus.Idle)
                }
            }
        }
    }

    fun onBioChanged(value: String) {
        _uiState.update { it.copy(bio = value, bioError = null, generalError = null) }
    }

    fun onAvatarSelected(uri: Uri?) {
        _uiState.update { it.copy(selectedAvatarUri = uri, photoWarning = null) }
    }

    fun submit() {
        val current = _uiState.value
        if (current.isSaving) return
        usernameCheckJob?.cancel()

        val displayNameError = ProfileValidators.validateDisplayName(current.displayName, appConfig)
        val usernameError = ProfileValidators.validateUsername(current.username, appConfig)
            ?: if (current.usernameStatus == UsernameCheckStatus.Taken) "That username is already taken." else null
        val bioError = ProfileValidators.validateBio(current.bio, appConfig)

        if (displayNameError != null || usernameError != null || bioError != null) {
            _uiState.update {
                it.copy(
                    displayNameError = displayNameError,
                    usernameError = usernameError,
                    bioError = bioError,
                )
            }
            return
        }

        val userId = authRepository.currentUserIdOrNull()
        if (userId == null) {
            _uiState.update { it.copy(generalError = AppError.SessionExpired.toUserMessage()) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, generalError = null, photoWarning = null) }

            val profileResult = profileRepository.updateProfile(
                userId = userId,
                displayName = current.displayName,
                username = current.username,
                bio = current.bio,
                markOnboardingComplete = false,
            )

            if (profileResult is AppResult.Failure) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        usernameError = if (profileResult.error is AppError.UsernameTaken) {
                            profileResult.error.toUserMessage()
                        } else {
                            it.usernameError
                        },
                        generalError = if (profileResult.error !is AppError.UsernameTaken) {
                            profileResult.error.toUserMessage()
                        } else {
                            null
                        },
                    )
                }
                return@launch
            }

            // Best-effort initial timezone/locale sync & mock/FCM device registration.
            profileRepository.syncInitialUserSettings(
                userId = userId,
                timezoneId = ZoneId.systemDefault().id,
                locale = Locale.getDefault().toLanguageTag(),
            )
            launch { deviceRepository.registerCurrentDevice() }

            // Optional avatar upload — failure must NOT block continuing (`docs/APP_FLOW.md` S-007).
            val avatarUri = current.selectedAvatarUri
            if (avatarUri != null) {
                val uploadResult = profileRepository.uploadAvatar(userId, avatarUri)
                if (uploadResult is AppResult.Failure) {
                    _uiState.update {
                        it.copy(
                            photoWarning = "Couldn't upload your photo right now. You can add it later.",
                        )
                    }
                }
            }

            _uiState.update { it.copy(isSaving = false) }
            _completed.value = true
        }
    }

    fun consumeCompleted() {
        _completed.value = false
    }
}

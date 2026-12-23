package com.uplift.app.features.profile

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.validation.ProfileValidators
import com.uplift.app.features.auth.UsernameCheckStatus
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class EditProfileUiState(
    val initialDisplayName: String = "",
    val initialUsername: String = "",
    val initialBio: String = "",
    val displayName: String = "",
    val username: String = "",
    val bio: String = "",
    val avatarSignedUrl: String? = null,
    val hasAvatar: Boolean = false,
    val displayNameError: String? = null,
    val usernameError: String? = null,
    val bioError: String? = null,
    val usernameStatus: UsernameCheckStatus = UsernameCheckStatus.Idle,
    val generalError: String? = null,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val isUpdatingPhoto: Boolean = false,
    val showDiscardDialog: Boolean = false,
) {
    val isDirty: Boolean
        get() = displayName != initialDisplayName ||
            username != initialUsername ||
            bio != initialBio
}

@HiltViewModel
class EditProfileViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState: StateFlow<EditProfileUiState> = _uiState.asStateFlow()

    private val _saved = MutableStateFlow(false)
    val saved: StateFlow<Boolean> = _saved.asStateFlow()

    private var usernameCheckJob: Job? = null

    init {
        load()
    }

    private fun load() {
        val userId = authRepository.currentUserIdOrNull() ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, generalError = null) }
            val result = profileRepository.fetchProfile(userId)
            when (result) {
                is AppResult.Success -> {
                    val p = result.data
                    _uiState.update {
                        it.copy(
                            initialDisplayName = p.displayName,
                            initialUsername = p.username,
                            initialBio = p.bio.orEmpty(),
                            displayName = p.displayName,
                            username = p.username,
                            bio = p.bio.orEmpty(),
                            avatarSignedUrl = p.avatarSignedUrl,
                            hasAvatar = !p.avatarPath.isNullOrBlank(),
                            isLoading = false,
                        )
                    }
                }
                is AppResult.Failure -> {
                    val cached = profileRepository.getCachedProfile(userId)
                    if (cached != null) {
                        _uiState.update {
                            it.copy(
                                initialDisplayName = cached.displayName,
                                initialUsername = cached.username,
                                initialBio = cached.bio.orEmpty(),
                                displayName = cached.displayName,
                                username = cached.username,
                                bio = cached.bio.orEmpty(),
                                hasAvatar = !cached.avatarPath.isNullOrBlank(),
                                isLoading = false,
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(isLoading = false, generalError = result.error.toUserMessage())
                        }
                    }
                }
            }
        }
    }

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
        if (ProfileValidators.normalizeUsername(value) ==
            ProfileValidators.normalizeUsername(_uiState.value.initialUsername)
        ) {
            return
        }
        if (ProfileValidators.validateUsername(value, appConfig) != null) return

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

    fun onPhotoPicked(uri: Uri) {
        val userId = authRepository.currentUserIdOrNull() ?: return
        if (_uiState.value.isUpdatingPhoto) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingPhoto = true, generalError = null) }
            when (val result = profileRepository.uploadAvatar(userId, uri)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(
                        isUpdatingPhoto = false,
                        avatarSignedUrl = result.data.avatarSignedUrl,
                        hasAvatar = !result.data.avatarPath.isNullOrBlank(),
                    )
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isUpdatingPhoto = false, generalError = result.error.toUserMessage())
                }
            }
        }
    }

    fun onRemovePhoto() {
        val userId = authRepository.currentUserIdOrNull() ?: return
        if (_uiState.value.isUpdatingPhoto) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingPhoto = true, generalError = null) }
            when (val result = profileRepository.removeAvatar(userId)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(isUpdatingPhoto = false, avatarSignedUrl = null, hasAvatar = false)
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isUpdatingPhoto = false, generalError = result.error.toUserMessage())
                }
            }
        }
    }

    fun save() {
        val current = _uiState.value
        if (current.isSaving) return
        usernameCheckJob?.cancel()

        val nameErr = ProfileValidators.validateDisplayName(current.displayName, appConfig)
        val userErr = ProfileValidators.validateUsername(current.username, appConfig)
            ?: if (current.usernameStatus == UsernameCheckStatus.Taken) "That username is already taken." else null
        val bioErr = ProfileValidators.validateBio(current.bio, appConfig)

        if (nameErr != null || userErr != null || bioErr != null) {
            _uiState.update {
                it.copy(displayNameError = nameErr, usernameError = userErr, bioError = bioErr)
            }
            return
        }

        val userId = authRepository.currentUserIdOrNull()
        if (userId == null) {
            _uiState.update { it.copy(generalError = AppError.SessionExpired.toUserMessage()) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, generalError = null) }
            when (
                val result = profileRepository.updateProfile(
                    userId = userId,
                    displayName = current.displayName,
                    username = current.username,
                    bio = current.bio,
                    markOnboardingComplete = false,
                )
            ) {
                is AppResult.Success -> {
                    val p = result.data
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            initialDisplayName = p.displayName,
                            initialUsername = p.username,
                            initialBio = p.bio.orEmpty(),
                        )
                    }
                    _saved.value = true
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(
                        isSaving = false,
                        usernameError = if (result.error is AppError.UsernameTaken) {
                            result.error.toUserMessage()
                        } else {
                            it.usernameError
                        },
                        generalError = if (result.error !is AppError.UsernameTaken) {
                            result.error.toUserMessage()
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }

    fun requestNavigateBack(onDiscardConfirmed: () -> Unit) {
        if (_uiState.value.isDirty) {
            _uiState.update { it.copy(showDiscardDialog = true) }
        } else {
            onDiscardConfirmed()
        }
    }

    fun dismissDiscardDialog() {
        _uiState.update { it.copy(showDiscardDialog = false) }
    }

    fun consumeSaved() {
        _saved.value = false
    }
}

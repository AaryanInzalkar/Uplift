package com.uplift.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.ProfileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SetupChecklistUiState(
    val isFinishing: Boolean = false,
    val finished: Boolean = false,
    val errorMessage: String? = null,
)

@HiltViewModel
class SetupChecklistViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SetupChecklistUiState())
    val uiState: StateFlow<SetupChecklistUiState> = _uiState.asStateFlow()

    fun finishOnboarding() {
        if (_uiState.value.isFinishing) return
        val userId = authRepository.currentUserIdOrNull()
        if (userId == null) {
            _uiState.update { it.copy(finished = true) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isFinishing = true, errorMessage = null) }
            when (val result = profileRepository.markOnboardingCompleted(userId)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(isFinishing = false, finished = true)
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isFinishing = false, errorMessage = result.error.toUserMessage())
                }
            }
        }
    }

    fun consumeFinished() {
        _uiState.update { it.copy(finished = false) }
    }
}

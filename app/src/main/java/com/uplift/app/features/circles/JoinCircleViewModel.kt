package com.uplift.app.features.circles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.security.EncryptedPendingInviteStore
import com.uplift.app.core.security.PendingInviteLoadResult
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.CircleInvitePreview
import com.uplift.app.domain.model.JoinCircleOutcome
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.domain.validation.CircleValidators
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class JoinCircleUiState(
    val inputText: String = "",
    val inputError: String? = null,
    val resolvedToken: String? = null,
    val preview: CircleInvitePreview? = null,
    val isChecking: Boolean = false,
    val isJoining: Boolean = false,
    val generalError: String? = null,
    val joinedOutcome: JoinCircleOutcome? = null,
    val expiredDeepLinkNotice: Boolean = false,
    val declined: Boolean = false,
)

@HiltViewModel
class JoinCircleViewModel @Inject constructor(
    private val circleRepository: CircleRepository,
    private val authRepository: AuthRepository,
    private val pendingInviteStore: EncryptedPendingInviteStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(JoinCircleUiState())
    val uiState: StateFlow<JoinCircleUiState> = _uiState.asStateFlow()

    init {
        loadPendingDeepLinkIfPresent()
    }

    private fun loadPendingDeepLinkIfPresent() {
        val userId = authRepository.currentUserIdOrNull() ?: return
        viewModelScope.launch {
            when (val result = pendingInviteStore.peekForUser(userId)) {
                is PendingInviteLoadResult.Valid -> {
                    _uiState.update {
                        it.copy(
                            inputText = result.token,
                            resolvedToken = result.token,
                        )
                    }
                    checkInvite()
                }
                PendingInviteLoadResult.Expired -> {
                    _uiState.update {
                        it.copy(expiredDeepLinkNotice = true)
                    }
                }
                PendingInviteLoadResult.None -> Unit
            }
        }
    }

    fun onInputChanged(value: String) {
        _uiState.update {
            it.copy(
                inputText = value,
                inputError = null,
                generalError = null,
                preview = null,
                resolvedToken = null,
                expiredDeepLinkNotice = false,
            )
        }
    }

    fun checkInvite() {
        val current = _uiState.value
        if (current.isChecking || current.isJoining) return

        val token = CircleValidators.extractInviteToken(current.inputText)
        if (token == null) {
            _uiState.update {
                it.copy(inputError = "Enter a valid Circle invite code or link.")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isChecking = true,
                    inputError = null,
                    generalError = null,
                    preview = null,
                    resolvedToken = token,
                )
            }
            circleRepository.previewInvite(token)
                .onSuccess { preview ->
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            preview = preview,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            generalError = error.toUserMessage(),
                        )
                    }
                }
        }
    }

    fun acceptInvite() {
        val current = _uiState.value
        val token = current.resolvedToken ?: return
        if (current.isJoining || current.preview == null) return

        viewModelScope.launch {
            _uiState.update { it.copy(isJoining = true, generalError = null) }
            when (val result = circleRepository.acceptInvite(token)) {
                is AppResult.Success -> {
                    pendingInviteStore.clear()
                    _uiState.update {
                        it.copy(
                            isJoining = false,
                            joinedOutcome = result.data,
                        )
                    }
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isJoining = false,
                            generalError = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun declineInvite() {
        viewModelScope.launch {
            pendingInviteStore.clear()
            _uiState.update {
                it.copy(
                    preview = null,
                    resolvedToken = null,
                    declined = true,
                )
            }
        }
    }

    fun clearPendingOnCancel() {
        viewModelScope.launch {
            pendingInviteStore.clear()
        }
    }
}

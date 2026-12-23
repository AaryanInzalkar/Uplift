package com.uplift.app.features.circles

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.network.CircleRealtimeManager
import com.uplift.app.domain.model.CircleInvite
import com.uplift.app.domain.model.CreatedCircleInvite
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.InviteMembersRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class InviteMembersUiState(
    val circleId: String = "",
    val expiryPresetDays: List<Int> = listOf(1, 7, 30),
    val maxUsesPresets: List<Int> = listOf(1, 5, 10, 25),
    val selectedExpiryDays: Int = 7,
    val selectedMaxUses: Int = 10,
    val invites: List<CircleInvite> = emptyList(),
    val latestCreated: CreatedCircleInvite? = null,
    val isLoading: Boolean = true,
    val isCreating: Boolean = false,
    val isRevokingId: String? = null,
    val errorMessage: String? = null,
    val noticeMessage: String? = null,
)

@HiltViewModel
class InviteMembersViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val circleRepository: CircleRepository,
    private val realtimeManager: CircleRealtimeManager,
    appConfig: AppConfig,
) : ViewModel() {

    private val circleId: String = savedStateHandle.toRoute<InviteMembersRoute>().circleId

    private val _uiState = MutableStateFlow(
        InviteMembersUiState(
            circleId = circleId,
            expiryPresetDays = appConfig.inviteExpiryPresetDays,
            maxUsesPresets = appConfig.inviteMaxUsesPresets,
            selectedExpiryDays = appConfig.defaultInviteExpiryDays,
            selectedMaxUses = appConfig.defaultInviteMaxUses,
        ),
    )
    val uiState: StateFlow<InviteMembersUiState> = _uiState.asStateFlow()

    private var realtimeJob: Job? = null

    init {
        refreshInvites()
    }

    fun startRealtime() {
        if (realtimeJob?.isActive == true) return
        realtimeJob = viewModelScope.launch {
            realtimeManager.observeCircleInvalidations(circleId, includeInvites = true).collect {
                refreshInvites()
            }
        }
    }

    fun stopRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
    }

    fun refreshInvites() {
        viewModelScope.launch {
            circleRepository.fetchCircleInvites(circleId)
                .onSuccess { invites ->
                    _uiState.update {
                        it.copy(
                            invites = invites.filter { inv -> inv.status == "active" },
                            isLoading = false,
                            errorMessage = null,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isLoading = false, errorMessage = error.toUserMessage())
                    }
                }
        }
    }

    fun selectExpiryDays(days: Int) {
        _uiState.update { it.copy(selectedExpiryDays = days) }
    }

    fun selectMaxUses(uses: Int) {
        _uiState.update { it.copy(selectedMaxUses = uses) }
    }

    fun createInvite(revokeExisting: Boolean = false) {
        val current = _uiState.value
        if (current.isCreating) return
        viewModelScope.launch {
            _uiState.update { it.copy(isCreating = true, errorMessage = null) }
            circleRepository.createInvite(
                circleId = circleId,
                expiryDays = current.selectedExpiryDays,
                maxUses = current.selectedMaxUses,
                revokeExisting = revokeExisting,
            ).onSuccess { created ->
                _uiState.update {
                    it.copy(
                        isCreating = false,
                        latestCreated = created,
                        noticeMessage = "Invite link ready.",
                    )
                }
                refreshInvites()
            }.onFailure { error ->
                _uiState.update {
                    it.copy(isCreating = false, errorMessage = error.toUserMessage())
                }
            }
        }
    }

    fun revokeInvite(inviteId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isRevokingId = inviteId, errorMessage = null) }
            circleRepository.revokeInvite(circleId, inviteId)
                .onSuccess {
                    _uiState.update { state ->
                        state.copy(
                            isRevokingId = null,
                            latestCreated = state.latestCreated?.takeUnless { it.invite.id == inviteId },
                            noticeMessage = "Invite revoked.",
                        )
                    }
                    refreshInvites()
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isRevokingId = null, errorMessage = error.toUserMessage())
                    }
                }
        }
    }

    fun consumeNotice() {
        _uiState.update { it.copy(noticeMessage = null) }
    }

    override fun onCleared() {
        stopRealtime()
        super.onCleared()
    }
}

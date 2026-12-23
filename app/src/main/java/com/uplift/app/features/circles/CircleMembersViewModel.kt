package com.uplift.app.features.circles

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.core.network.CircleRealtimeManager
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.CircleMembersRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CircleMembersUiState(
    val circleId: String = "",
    val currentUserId: String? = null,
    val circle: Circle? = null,
    val members: List<CircleMember> = emptyList(),
    val isLoading: Boolean = true,
    val isUnavailable: Boolean = false,
    val isActing: Boolean = false,
    val selectedMember: CircleMember? = null,
    val removeConfirmMember: CircleMember? = null,
    val transferConfirmMember: CircleMember? = null,
    val showLeaveConfirm: Boolean = false,
    val leftCircle: Boolean = false,
    val noticeMessage: String? = null,
) {
    val myRole: CircleRole
        get() = members.firstOrNull { it.userId == currentUserId }?.role
            ?: circle?.myRole
            ?: CircleRole.MEMBER
}

@HiltViewModel
class CircleMembersViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val circleRepository: CircleRepository,
    private val authRepository: AuthRepository,
    private val realtimeManager: CircleRealtimeManager,
) : ViewModel() {

    private val circleId: String = savedStateHandle.toRoute<CircleMembersRoute>().circleId

    private val _uiState = MutableStateFlow(
        CircleMembersUiState(
            circleId = circleId,
            currentUserId = authRepository.currentUserIdOrNull(),
        ),
    )
    val uiState: StateFlow<CircleMembersUiState> = _uiState.asStateFlow()

    private var realtimeJob: Job? = null

    init {
        viewModelScope.launch {
            circleRepository.observeCircle(circleId).collect { circle ->
                _uiState.update { it.copy(circle = circle) }
            }
        }
        viewModelScope.launch {
            circleRepository.observeCircleMembers(circleId).collect { members ->
                _uiState.update { it.copy(members = members, isLoading = false) }
            }
        }
        refresh()
    }

    fun startRealtime() {
        if (realtimeJob?.isActive == true) return
        realtimeJob = viewModelScope.launch {
            realtimeManager.observeCircleInvalidations(circleId).collect { refresh() }
        }
    }

    fun stopRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
    }

    fun refresh() {
        viewModelScope.launch {
            circleRepository.refreshCircleDetail(circleId)
                .onSuccess {
                    _uiState.update { it.copy(isLoading = false, isUnavailable = false) }
                }
                .onFailure { error ->
                    if (error is AppError.CircleUnavailable) {
                        _uiState.update { it.copy(isLoading = false, isUnavailable = true) }
                    } else {
                        _uiState.update {
                            it.copy(isLoading = false, noticeMessage = error.toUserMessage())
                        }
                    }
                }
        }
    }

    fun openMemberActions(member: CircleMember) {
        _uiState.update { it.copy(selectedMember = member) }
    }

    fun dismissMemberActions() {
        _uiState.update { it.copy(selectedMember = null) }
    }

    fun updateRole(member: CircleMember, newRole: CircleRole) {
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, selectedMember = null) }
            circleRepository.updateMemberRole(circleId, member.userId, newRole)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            noticeMessage = "${member.displayName} is now ${newRole.displayLabel()}.",
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isActing = false, noticeMessage = error.toUserMessage())
                    }
                }
        }
    }

    fun requestTransferOwnership(member: CircleMember) {
        _uiState.update { it.copy(selectedMember = null, transferConfirmMember = member) }
    }

    fun dismissTransferConfirm() {
        _uiState.update { it.copy(transferConfirmMember = null) }
    }

    fun confirmTransferOwnership() {
        val target = _uiState.value.transferConfirmMember ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, transferConfirmMember = null) }
            circleRepository.transferOwnership(circleId, target.userId)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            noticeMessage = "Ownership transferred to ${target.displayName}.",
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isActing = false, noticeMessage = error.toUserMessage())
                    }
                }
        }
    }

    fun requestRemoveMember(member: CircleMember) {
        _uiState.update { it.copy(selectedMember = null, removeConfirmMember = member) }
    }

    fun dismissRemoveConfirm() {
        _uiState.update { it.copy(removeConfirmMember = null) }
    }

    fun confirmRemoveMember() {
        val target = _uiState.value.removeConfirmMember ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, removeConfirmMember = null) }
            circleRepository.removeMember(circleId, target.userId)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            noticeMessage = "${target.displayName} was removed.",
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isActing = false, noticeMessage = error.toUserMessage())
                    }
                }
        }
    }

    fun requestLeave() {
        _uiState.update { it.copy(showLeaveConfirm = true) }
    }

    fun dismissLeave() {
        _uiState.update { it.copy(showLeaveConfirm = false) }
    }

    fun confirmLeave() {
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, showLeaveConfirm = false) }
            circleRepository.leaveCircle(circleId)
                .onSuccess {
                    _uiState.update { it.copy(isActing = false, leftCircle = true) }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isActing = false, noticeMessage = error.toUserMessage())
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

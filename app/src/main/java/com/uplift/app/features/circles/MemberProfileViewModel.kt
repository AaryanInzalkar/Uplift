package com.uplift.app.features.circles

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.domain.model.CircleActivity
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.model.MemberRelationshipState
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.domain.repository.UserSafetyRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.MemberProfileRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class MemberProfileUiState(
    val circleId: String = "",
    val targetUserId: String = "",
    val currentUserId: String? = null,
    val member: CircleMember? = null,
    val myRole: CircleRole = CircleRole.MEMBER,
    val sharedActivities: List<CircleActivity> = emptyList(),
    val relationship: MemberRelationshipState = MemberRelationshipState(),
    val isLoading: Boolean = true,
    val isActing: Boolean = false,
    val showMuteConfirm: Boolean = false,
    val showBlockConfirm: Boolean = false,
    val showRemoveConfirm: Boolean = false,
    val removed: Boolean = false,
    val noticeMessage: String? = null,
) {
    val isSelf: Boolean get() = currentUserId != null && currentUserId == targetUserId
}

@HiltViewModel
class MemberProfileViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val circleRepository: CircleRepository,
    private val userSafetyRepository: UserSafetyRepository,
    private val authRepository: AuthRepository,
) : ViewModel() {

    private val route = savedStateHandle.toRoute<MemberProfileRoute>()
    private val circleId: String = route.circleId
    private val targetUserId: String = route.userId
    private val currentUserId: String? = authRepository.currentUserIdOrNull()

    private val _uiState = MutableStateFlow(
        MemberProfileUiState(
            circleId = circleId,
            targetUserId = targetUserId,
            currentUserId = currentUserId,
        ),
    )
    val uiState: StateFlow<MemberProfileUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            circleRepository.observeCircleMembers(circleId).collect { members ->
                val me = members.firstOrNull { it.userId == currentUserId }
                val target = members.firstOrNull { it.userId == targetUserId }
                _uiState.update {
                    it.copy(
                        member = target,
                        myRole = me?.role ?: CircleRole.MEMBER,
                        isLoading = false,
                    )
                }
            }
        }
        viewModelScope.launch {
            circleRepository.observeCircleActivities(circleId).collect { all ->
                val scoped = all.filter {
                    it.actorUserId == targetUserId || it.targetUserId == targetUserId
                }.take(10)
                _uiState.update { it.copy(sharedActivities = scoped) }
            }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            circleRepository.refreshCircleDetail(circleId)
            val me = currentUserId ?: return@launch
            if (me != targetUserId) {
                userSafetyRepository.getRelationshipState(me, targetUserId)
                    .onSuccess { rel ->
                        _uiState.update { it.copy(relationship = rel) }
                    }
            }
        }
    }

    fun requestToggleMute() {
        _uiState.update { it.copy(showMuteConfirm = true) }
    }

    fun dismissMuteConfirm() {
        _uiState.update { it.copy(showMuteConfirm = false) }
    }

    fun confirmToggleMute() {
        val me = currentUserId ?: return
        val newMuted = !_uiState.value.relationship.isMuted
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, showMuteConfirm = false) }
            userSafetyRepository.setMuted(me, targetUserId, newMuted)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            relationship = it.relationship.copy(isMuted = newMuted),
                            noticeMessage = if (newMuted) "Member muted." else "Member unmuted.",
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

    fun requestToggleBlock() {
        _uiState.update { it.copy(showBlockConfirm = true) }
    }

    fun dismissBlockConfirm() {
        _uiState.update { it.copy(showBlockConfirm = false) }
    }

    fun confirmToggleBlock() {
        val me = currentUserId ?: return
        val newBlocked = !_uiState.value.relationship.isBlocked
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, showBlockConfirm = false) }
            userSafetyRepository.setBlocked(me, targetUserId, newBlocked)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            relationship = it.relationship.copy(isBlocked = newBlocked),
                            noticeMessage = if (newBlocked) "User blocked." else "User unblocked.",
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

    fun requestRemoveMember() {
        _uiState.update { it.copy(showRemoveConfirm = true) }
    }

    fun dismissRemoveConfirm() {
        _uiState.update { it.copy(showRemoveConfirm = false) }
    }

    fun confirmRemoveMember() {
        viewModelScope.launch {
            _uiState.update { it.copy(isActing = true, showRemoveConfirm = false) }
            circleRepository.removeMember(circleId, targetUserId)
                .onSuccess {
                    _uiState.update { it.copy(isActing = false, removed = true) }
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
}

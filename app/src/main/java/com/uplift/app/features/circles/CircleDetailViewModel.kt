package com.uplift.app.features.circles

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.core.network.CircleRealtimeManager
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleActivity
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.CircleDetailRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CircleDetailUiState(
    val circleId: String = "",
    val circle: Circle? = null,
    val members: List<CircleMember> = emptyList(),
    val activities: List<CircleActivity> = emptyList(),
    val isLoading: Boolean = true,
    val isUnavailable: Boolean = false,
    val errorMessage: String? = null,
    val hasMoreActivities: Boolean = false,
    val isLoadingMoreActivities: Boolean = false,
) {
    val membersById: Map<String, CircleMember>
        get() = members.associateBy { it.userId }
}

@HiltViewModel
class CircleDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val circleRepository: CircleRepository,
    private val realtimeManager: CircleRealtimeManager,
) : ViewModel() {

    private val circleId: String = savedStateHandle.toRoute<CircleDetailRoute>().circleId

    private val _uiState = MutableStateFlow(CircleDetailUiState(circleId = circleId))
    val uiState: StateFlow<CircleDetailUiState> = _uiState.asStateFlow()

    private var realtimeJob: Job? = null

    init {
        viewModelScope.launch {
            circleRepository.observeCircle(circleId).collect { circle ->
                _uiState.update { it.copy(circle = circle, isLoading = if (circle != null) false else it.isLoading) }
            }
        }
        viewModelScope.launch {
            circleRepository.observeCircleMembers(circleId).collect { members ->
                _uiState.update { it.copy(members = members) }
            }
        }
        viewModelScope.launch {
            circleRepository.observeCircleActivities(circleId).collect { activities ->
                _uiState.update {
                    it.copy(
                        activities = activities,
                        hasMoreActivities = activities.size >= 20,
                    )
                }
            }
        }
        refresh()
    }

    fun startRealtime() {
        if (realtimeJob?.isActive == true) return
        realtimeJob = viewModelScope.launch {
            realtimeManager.observeCircleInvalidations(circleId, includeInvites = false).collect {
                refresh()
            }
        }
    }

    fun stopRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
    }

    fun onForegroundResume() {
        refresh()
        startRealtime()
    }

    fun refresh() {
        viewModelScope.launch {
            circleRepository.refreshCircleDetail(circleId)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isUnavailable = false,
                            errorMessage = null,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update { state ->
                        if (error is AppError.CircleUnavailable) {
                            state.copy(
                                isLoading = false,
                                isUnavailable = true,
                                circle = null,
                                members = emptyList(),
                                activities = emptyList(),
                                errorMessage = null,
                            )
                        } else {
                            state.copy(
                                isLoading = false,
                                errorMessage = error.toUserMessage(),
                            )
                        }
                    }
                }
        }
    }

    fun loadMoreActivities() {
        val current = _uiState.value
        val oldest = current.activities.lastOrNull() ?: return
        if (current.isLoadingMoreActivities || !current.hasMoreActivities) return

        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMoreActivities = true) }
            circleRepository.loadMoreActivities(
                circleId = circleId,
                beforeCreatedAt = oldest.createdAt,
                beforeId = oldest.id,
            ).onSuccess { hasMore ->
                _uiState.update {
                    it.copy(isLoadingMoreActivities = false, hasMoreActivities = hasMore)
                }
            }.onFailure {
                _uiState.update { it.copy(isLoadingMoreActivities = false) }
            }
        }
    }

    override fun onCleared() {
        stopRealtime()
        super.onCleared()
    }
}

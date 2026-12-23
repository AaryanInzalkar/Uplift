package com.uplift.app.features.circles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.network.CircleRealtimeManager
import com.uplift.app.core.network.NetworkMonitor
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CirclesUiState(
    val circles: List<Circle> = emptyList(),
    val searchQuery: String = "",
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val isOffline: Boolean = false,
    val errorMessage: String? = null,
    val leaveTarget: Circle? = null,
    val isLeaving: Boolean = false,
    val noticeMessage: String? = null,
) {
    val filteredCircles: List<Circle>
        get() {
            val q = searchQuery.trim()
            if (q.isEmpty()) return circles
            return circles.filter {
                it.name.contains(q, ignoreCase = true) ||
                    it.description.orEmpty().contains(q, ignoreCase = true)
            }
        }
}

@HiltViewModel
class CirclesViewModel @Inject constructor(
    private val circleRepository: CircleRepository,
    private val authRepository: AuthRepository,
    private val realtimeManager: CircleRealtimeManager,
    private val networkMonitor: NetworkMonitor,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CirclesUiState())
    val uiState: StateFlow<CirclesUiState> = _uiState.asStateFlow()

    private var realtimeJob: Job? = null

    init {
        viewModelScope.launch {
            circleRepository.observeCircles().collect { circles ->
                _uiState.update { state ->
                    state.copy(
                        circles = circles,
                        isLoading = false,
                    )
                }
            }
        }
        viewModelScope.launch {
            networkMonitor.onlineFlow.collect { online ->
                _uiState.update { it.copy(isOffline = !online) }
            }
        }
        refresh()
    }

    fun startRealtime() {
        val userId = authRepository.currentUserIdOrNull() ?: return
        if (realtimeJob?.isActive == true) return
        realtimeJob = viewModelScope.launch {
            realtimeManager.observeCirclesListInvalidations(userId).collect {
                // Untrusted hint -> authoritative backend reconciliation (Requirement B).
                refresh(isUserTriggered = false)
            }
        }
    }

    fun stopRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
    }

    fun onForegroundResume() {
        refresh(isUserTriggered = false)
        startRealtime()
    }

    fun refresh(isUserTriggered: Boolean = true) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRefreshing = isUserTriggered,
                    errorMessage = if (isUserTriggered) null else it.errorMessage,
                )
            }
            circleRepository.refreshCircles()
                .onSuccess {
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            isRefreshing = false,
                            errorMessage = null,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            isRefreshing = false,
                            errorMessage = error.toUserMessage(),
                        )
                    }
                }
        }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun requestLeaveCircle(circle: Circle) {
        _uiState.update { it.copy(leaveTarget = circle) }
    }

    fun dismissLeaveDialog() {
        _uiState.update { it.copy(leaveTarget = null) }
    }

    fun confirmLeaveCircle() {
        val target = _uiState.value.leaveTarget ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLeaving = true) }
            circleRepository.leaveCircle(target.id)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            isLeaving = false,
                            leaveTarget = null,
                            noticeMessage = "You left ${target.name}.",
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            isLeaving = false,
                            leaveTarget = null,
                            noticeMessage = error.toUserMessage(),
                        )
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

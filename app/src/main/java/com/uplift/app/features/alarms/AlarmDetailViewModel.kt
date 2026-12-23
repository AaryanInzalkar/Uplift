package com.uplift.app.features.alarms

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.AlarmDetailRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AlarmDetailUiState(
    val alarm: LocalAlarm? = null,
    val instances: List<AlarmOccurrenceInstance> = emptyList(),
    val showDeleteConfirm: Boolean = false,
    val showExactDialog: Boolean = false,
    val deleted: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class AlarmDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: LocalAlarmRepository,
) : ViewModel() {

    private val route = savedStateHandle.toRoute<AlarmDetailRoute>()
    private val _transient = MutableStateFlow(AlarmDetailUiState())

    val uiState: StateFlow<AlarmDetailUiState> = combine(
        repository.observeAlarm(route.alarmId),
        repository.observeInstances(route.alarmId),
        _transient,
    ) { alarm, instances, trans ->
        AlarmDetailUiState(
            alarm = alarm,
            instances = instances,
            showDeleteConfirm = trans.showDeleteConfirm,
            showExactDialog = trans.showExactDialog,
            deleted = trans.deleted,
            message = trans.message,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AlarmDetailUiState(),
    )

    fun onToggleEnabled(enabled: Boolean, allowApproximate: Boolean = false) {
        viewModelScope.launch {
            when (val res = repository.setAlarmEnabled(route.alarmId, enabled, allowApproximate)) {
                is AppResult.Success -> _transient.update { it.copy(showExactDialog = false) }
                is AppResult.Failure -> {
                    if (res.error == AppError.ExactAlarmPermissionRequired) {
                        _transient.update { it.copy(showExactDialog = true) }
                    } else {
                        _transient.update { it.copy(message = res.error.toUserMessage()) }
                    }
                }
            }
        }
    }

    fun dismissExactDialog() {
        _transient.update { it.copy(showExactDialog = false) }
    }

    fun requestDelete() {
        _transient.update { it.copy(showDeleteConfirm = true) }
    }

    fun dismissDelete() {
        _transient.update { it.copy(showDeleteConfirm = false) }
    }

    fun confirmDelete() {
        _transient.update { it.copy(showDeleteConfirm = false) }
        viewModelScope.launch {
            when (val res = repository.deleteAlarm(route.alarmId)) {
                is AppResult.Success -> _transient.update { it.copy(deleted = true) }
                is AppResult.Failure -> _transient.update { it.copy(message = res.error.toUserMessage()) }
            }
        }
    }

    fun consumeMessage() {
        _transient.update { it.copy(message = null) }
    }
}

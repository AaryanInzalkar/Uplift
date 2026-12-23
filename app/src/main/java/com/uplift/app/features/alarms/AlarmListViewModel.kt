package com.uplift.app.features.alarms

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AlarmListUiState(
    val upcomingAlarms: List<LocalAlarm> = emptyList(),
    val pastAlarms: List<LocalAlarm> = emptyList(),
    val capability: AlarmCapabilityStatus? = null,
    val exactAlarmDialogAlarmId: String? = null,
    val message: String? = null,
) {
    val showExactRevokedBanner: Boolean
        get() = capability?.canScheduleExactAlarms == false &&
            upcomingAlarms.any {
                it.schedulingPrecision == SchedulingPrecision.EXACT ||
                    it.schedulingPrecision == SchedulingPrecision.INEXACT_FALLBACK
            }
}

@HiltViewModel
class AlarmListViewModel @Inject constructor(
    private val repository: LocalAlarmRepository,
    private val authRepository: AuthRepository,
) : ViewModel() {

    private val _transient = MutableStateFlow(AlarmListUiState())
    val capability = MutableStateFlow<AlarmCapabilityStatus?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<AlarmListUiState> = combine(
        authRepository.currentUserIdOrNull()?.let { repository.observeAlarms(it) } ?: emptyFlow(),
        capability,
        _transient,
    ) { alarms, cap, trans ->
        AlarmListUiState(
            upcomingAlarms = alarms.filter { it.enabled },
            pastAlarms = alarms.filter { !it.enabled },
            capability = cap,
            exactAlarmDialogAlarmId = trans.exactAlarmDialogAlarmId,
            message = trans.message,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AlarmListUiState(),
    )

    fun refreshCapabilitiesAndReconcile() {
        capability.value = repository.currentCapabilityStatus()
        viewModelScope.launch {
            repository.reconcileAlarms()
            capability.value = repository.currentCapabilityStatus()
        }
    }

    fun onToggleAlarm(alarm: LocalAlarm, enabled: Boolean) {
        viewModelScope.launch {
            when (val res = repository.setAlarmEnabled(alarm.id, enabled, allowApproximateFallback = false)) {
                is AppResult.Success -> Unit
                is AppResult.Failure -> {
                    if (res.error == AppError.ExactAlarmPermissionRequired) {
                        _transient.update { it.copy(exactAlarmDialogAlarmId = alarm.id) }
                    } else {
                        _transient.update { it.copy(message = res.error.toUserMessage()) }
                    }
                }
            }
        }
    }

    fun onConfirmEnableApproximate() {
        val id = _transient.value.exactAlarmDialogAlarmId ?: return
        _transient.update { it.copy(exactAlarmDialogAlarmId = null) }
        viewModelScope.launch {
            when (val res = repository.setAlarmEnabled(id, enabled = true, allowApproximateFallback = true)) {
                is AppResult.Success -> {
                    _transient.update { it.copy(message = "Saved with approximate timing.") }
                }
                is AppResult.Failure -> {
                    _transient.update { it.copy(message = res.error.toUserMessage()) }
                }
            }
        }
    }

    fun dismissExactAlarmDialog() {
        _transient.update { it.copy(exactAlarmDialogAlarmId = null) }
    }

    fun consumeMessage() {
        _transient.update { it.copy(message = null) }
    }
}

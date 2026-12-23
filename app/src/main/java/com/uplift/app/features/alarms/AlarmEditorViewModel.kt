package com.uplift.app.features.alarms

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneId
import javax.inject.Inject

data class AlarmEditorUiState(
    val editingAlarmId: String? = null,
    val hour: Int = 7,
    val minute: Int = 0,
    val label: String = "",
    val repeatDaysMask: Int = AlarmRepeatMask.NONE,
    val confirmationMethod: ConfirmationMethod = ConfirmationMethod.MATHS,
    val snoozeEnabled: Boolean = true,
    val snoozeDurationMinutes: Int = 10,
    val followUpEnabled: Boolean = false,
    val followUpDelayMinutes: Int = 10,
    val vibrateEnabled: Boolean = true,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val isDirty: Boolean = false,
    val errorMessage: String? = null,
    val showExactAlarmDialog: Boolean = false,
    val showNotificationRationale: Boolean = false,
    val showDeleteConfirm: Boolean = false,
    val showDiscardConfirm: Boolean = false,
    val savedResultAlarmId: String? = null,
    val savedWithApproximateTiming: Boolean = false,
    val deleted: Boolean = false,
    val snoozePresets: List<Int> = listOf(5, 10, 15),
    val followUpPresets: List<Int> = listOf(5, 10, 15, 30),
    val maxLabelLength: Int = 80,
)

@HiltViewModel
class AlarmEditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: LocalAlarmRepository,
    private val clock: Clock,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val editingId: String? = savedStateHandle.get<String>("alarmId")

    private val _uiState = MutableStateFlow(
        AlarmEditorUiState(
            editingAlarmId = editingId,
            snoozePresets = appConfig.snoozeDurationPresetMinutes,
            followUpPresets = appConfig.followUpDelayPresetMinutes,
            maxLabelLength = appConfig.maxAlarmLabelLength,
        ),
    )
    val uiState: StateFlow<AlarmEditorUiState> = _uiState.asStateFlow()

    init {
        loadInitial()
    }

    private fun loadInitial() {
        viewModelScope.launch {
            val id = editingId
            if (id != null) {
                val alarm = repository.getAlarm(id)
                if (alarm != null) {
                    _uiState.update {
                        it.copy(
                            hour = alarm.hour,
                            minute = alarm.minute,
                            label = alarm.label.orEmpty(),
                            repeatDaysMask = alarm.repeatDaysMask,
                            confirmationMethod = alarm.confirmationMethod,
                            snoozeEnabled = alarm.snoozeEnabled,
                            snoozeDurationMinutes = alarm.snoozeDurationMinutes,
                            followUpEnabled = alarm.followUpEnabled,
                            followUpDelayMinutes = alarm.followUpDelayMinutes ?: appConfig.defaultFollowUpDelayMinutes,
                            vibrateEnabled = alarm.vibrateEnabled,
                            isLoading = false,
                            isDirty = false,
                        )
                    }
                    return@launch
                }
            }
            val prefs = repository.observePreferences().first()
            val defaultTime = clock.instant().atZone(ZoneId.systemDefault()).plusMinutes(30)
            _uiState.update {
                it.copy(
                    hour = defaultTime.hour,
                    minute = defaultTime.minute,
                    confirmationMethod = prefs.defaultConfirmationMethod,
                    snoozeEnabled = prefs.defaultSnoozeEnabled,
                    snoozeDurationMinutes = prefs.defaultSnoozeDurationMinutes,
                    followUpEnabled = prefs.defaultFollowUpEnabled,
                    followUpDelayMinutes = prefs.defaultFollowUpDelayMinutes,
                    vibrateEnabled = prefs.defaultVibrateEnabled,
                    isLoading = false,
                    isDirty = false,
                )
            }
        }
    }

    fun onTimeChanged(hour: Int, minute: Int) {
        _uiState.update { it.copy(hour = hour, minute = minute, isDirty = true, errorMessage = null) }
    }

    fun onLabelChanged(value: String) {
        _uiState.update {
            it.copy(label = value.take(appConfig.maxAlarmLabelLength), isDirty = true, errorMessage = null)
        }
    }

    fun onToggleRepeatDay(day: DayOfWeek) {
        _uiState.update {
            val bit = AlarmRepeatMask.bitFor(day)
            it.copy(repeatDaysMask = it.repeatDaysMask xor bit, isDirty = true)
        }
    }

    fun onConfirmationMethodChanged(method: ConfirmationMethod) {
        _uiState.update { it.copy(confirmationMethod = method, isDirty = true) }
    }

    fun onSnoozeEnabledChanged(enabled: Boolean) {
        _uiState.update { it.copy(snoozeEnabled = enabled, isDirty = true) }
    }

    fun onSnoozeDurationChanged(minutes: Int) {
        _uiState.update { it.copy(snoozeDurationMinutes = minutes, isDirty = true) }
    }

    fun onFollowUpEnabledChanged(enabled: Boolean) {
        _uiState.update { it.copy(followUpEnabled = enabled, isDirty = true) }
    }

    fun onFollowUpDelayChanged(minutes: Int) {
        _uiState.update { it.copy(followUpDelayMinutes = minutes, isDirty = true) }
    }

    fun onVibrateEnabledChanged(enabled: Boolean) {
        _uiState.update { it.copy(vibrateEnabled = enabled, isDirty = true) }
    }

    fun onSaveClicked(allowApproximateFallback: Boolean = false) {
        val state = _uiState.value
        if (state.isSaving) return

        val caps = repository.currentCapabilityStatus()
        if (!allowApproximateFallback && !caps.canScheduleExactAlarms) {
            _uiState.update { it.copy(showExactAlarmDialog = true) }
            return
        }

        _uiState.update { it.copy(isSaving = true, errorMessage = null, showExactAlarmDialog = false) }
        viewModelScope.launch {
            val draft = SaveLocalAlarmDraft(
                id = state.editingAlarmId,
                hour = state.hour,
                minute = state.minute,
                scheduledDateIso = null,
                repeatDaysMask = state.repeatDaysMask,
                label = state.label,
                confirmationMethod = state.confirmationMethod,
                snoozeEnabled = state.snoozeEnabled,
                snoozeDurationMinutes = state.snoozeDurationMinutes,
                maxSnoozeCount = appConfig.defaultMaxSnoozeCount,
                followUpEnabled = state.followUpEnabled,
                followUpDelayMinutes = if (state.followUpEnabled) state.followUpDelayMinutes else null,
                vibrateEnabled = state.vibrateEnabled,
                allowApproximateFallback = allowApproximateFallback,
            )
            when (val res = repository.saveAlarm(draft)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            isDirty = false,
                            savedResultAlarmId = res.data.id,
                            savedWithApproximateTiming = res.data.schedulingPrecision == SchedulingPrecision.INEXACT_FALLBACK,
                        )
                    }
                }
                is AppResult.Failure -> {
                    if (res.error == AppError.ExactAlarmPermissionRequired) {
                        _uiState.update { it.copy(isSaving = false, showExactAlarmDialog = true) }
                    } else {
                        _uiState.update {
                            it.copy(isSaving = false, errorMessage = res.error.toUserMessage())
                        }
                    }
                }
            }
        }
    }

    fun dismissExactAlarmDialog() {
        _uiState.update { it.copy(showExactAlarmDialog = false) }
    }

    fun requestDelete() {
        _uiState.update { it.copy(showDeleteConfirm = true) }
    }

    fun dismissDelete() {
        _uiState.update { it.copy(showDeleteConfirm = false) }
    }

    fun confirmDelete() {
        val id = _uiState.value.editingAlarmId ?: return
        _uiState.update { it.copy(showDeleteConfirm = false, isSaving = true) }
        viewModelScope.launch {
            when (val res = repository.deleteAlarm(id)) {
                is AppResult.Success -> _uiState.update { it.copy(isSaving = false, deleted = true) }
                is AppResult.Failure -> _uiState.update {
                    it.copy(isSaving = false, errorMessage = res.error.toUserMessage())
                }
            }
        }
    }

    fun requestBack(onSafeBack: () -> Unit) {
        if (_uiState.value.isDirty) {
            _uiState.update { it.copy(showDiscardConfirm = true) }
        } else {
            onSafeBack()
        }
    }

    fun dismissDiscard() {
        _uiState.update { it.copy(showDiscardConfirm = false) }
    }
}

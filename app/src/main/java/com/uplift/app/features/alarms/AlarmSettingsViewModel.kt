package com.uplift.app.features.alarms

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmPreferences
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.repository.LocalAlarmRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AlarmSettingsUiState(
    val capability: AlarmCapabilityStatus? = null,
    val preferences: AlarmPreferences = AlarmPreferences(),
    val snoozePresets: List<Int> = listOf(5, 10, 15),
    val followUpPresets: List<Int> = listOf(5, 10, 15, 30),
)

@HiltViewModel
class AlarmSettingsViewModel @Inject constructor(
    private val repository: LocalAlarmRepository,
    appConfig: AppConfig,
) : ViewModel() {

    private val _capability = MutableStateFlow<AlarmCapabilityStatus?>(null)

    val uiState: StateFlow<AlarmSettingsUiState> = combine(
        _capability,
        repository.observePreferences(),
    ) { cap, prefs ->
        AlarmSettingsUiState(
            capability = cap,
            preferences = prefs,
            snoozePresets = appConfig.snoozeDurationPresetMinutes,
            followUpPresets = appConfig.followUpDelayPresetMinutes,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AlarmSettingsUiState(
            snoozePresets = appConfig.snoozeDurationPresetMinutes,
            followUpPresets = appConfig.followUpDelayPresetMinutes,
        ),
    )

    fun refreshCapabilities() {
        _capability.value = repository.currentCapabilityStatus()
        viewModelScope.launch {
            repository.reconcileAlarms()
            _capability.value = repository.currentCapabilityStatus()
        }
    }

    fun updateConfirmationMethod(method: ConfirmationMethod) {
        savePrefs { it.copy(defaultConfirmationMethod = method) }
    }

    fun updateSnoozeEnabled(enabled: Boolean) {
        savePrefs { it.copy(defaultSnoozeEnabled = enabled) }
    }

    fun updateSnoozeDuration(minutes: Int) {
        savePrefs { it.copy(defaultSnoozeDurationMinutes = minutes) }
    }

    fun updateFollowUpEnabled(enabled: Boolean) {
        savePrefs { it.copy(defaultFollowUpEnabled = enabled) }
    }

    fun updateFollowUpDelay(minutes: Int) {
        savePrefs { it.copy(defaultFollowUpDelayMinutes = minutes) }
    }

    fun updateVibrateEnabled(enabled: Boolean) {
        savePrefs { it.copy(defaultVibrateEnabled = enabled) }
    }

    private fun savePrefs(transform: (AlarmPreferences) -> AlarmPreferences) {
        val updated = transform(uiState.value.preferences)
        viewModelScope.launch {
            repository.updatePreferences(updated)
        }
    }
}

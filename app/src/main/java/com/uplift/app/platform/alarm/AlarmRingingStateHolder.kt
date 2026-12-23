package com.uplift.app.platform.alarm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class ActiveRingingState(
    val alarmId: String,
    val instanceId: String,
    val alarmRequestCode: Int,
    val label: String?,
    val hour: Int,
    val minute: Int,
    val snoozeAllowed: Boolean,
    val snoozeDurationMinutes: Int,
    val vibrateEnabled: Boolean,
    val autoSilenceAtEpochMs: Long,
    val isVolumeDucked: Boolean = false,
)

@Singleton
class AlarmRingingStateHolder @Inject constructor() {
    private val _active = MutableStateFlow<ActiveRingingState?>(null)
    val active: StateFlow<ActiveRingingState?> = _active.asStateFlow()

    fun setActive(state: ActiveRingingState?) {
        _active.value = state
    }

    fun setDucked(ducked: Boolean) {
        _active.value = _active.value?.copy(isVolumeDucked = ducked)
    }

    fun clearIfMatches(instanceId: String) {
        if (_active.value?.instanceId == instanceId) {
            _active.value = null
        }
    }
}

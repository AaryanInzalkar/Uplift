package com.uplift.app.features.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.domain.repository.ProfileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

data class HomeUiState(
    val displayName: String? = null,
    val nextAlarm: LocalAlarm? = null,
    val openConfirmationInstance: AlarmOccurrenceInstance? = null,
    val capability: AlarmCapabilityStatus? = null,
    val todayDateText: String = LocalDate.now().toString(),
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val alarmRepository: LocalAlarmRepository,
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val clock: Clock,
) : ViewModel() {

    private val _displayName = MutableStateFlow<String?>(null)
    private val _capability = MutableStateFlow<AlarmCapabilityStatus?>(null)
    private val userId = authRepository.currentUserIdOrNull()

    val uiState: StateFlow<HomeUiState> = combine(
        userId?.let { alarmRepository.observeNextUpcomingAlarm(it) } ?: emptyFlow(),
        userId?.let { alarmRepository.observeOpenConfirmationInstance(it) } ?: emptyFlow(),
        _displayName,
        _capability,
    ) { nextAlarm, openConfirm, name, cap ->
        HomeUiState(
            displayName = name,
            nextAlarm = nextAlarm,
            openConfirmationInstance = openConfirm,
            capability = cap,
            todayDateText = clock.instant().atZone(ZoneId.systemDefault()).toLocalDate().toString(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HomeUiState(),
    )

    fun refreshOnStart() {
        _capability.value = alarmRepository.currentCapabilityStatus()
        viewModelScope.launch {
            alarmRepository.reconcileAlarms()
            _capability.value = alarmRepository.currentCapabilityStatus()
            val uid = authRepository.currentUserIdOrNull() ?: return@launch
            val cached = profileRepository.getCachedProfile(uid)
            _displayName.value = cached?.displayName
        }
    }
}

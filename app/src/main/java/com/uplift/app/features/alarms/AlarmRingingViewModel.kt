package com.uplift.app.features.alarms

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.alarm.WakeUpMathChallengeGenerator
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.MathChallenge
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.platform.alarm.AlarmTriggerCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Clock
import javax.inject.Inject

enum class AlarmRingingPhase {
    LOADING,
    RINGING,
    CHALLENGE,
    UNCONFIRMED,
    SNOOZED,
    CONFIRMED,
    MISSING,
}

data class AlarmRingingUiState(
    val phase: AlarmRingingPhase = AlarmRingingPhase.LOADING,
    val alarm: LocalAlarm? = null,
    val instance: AlarmOccurrenceInstance? = null,
    val challenge: MathChallenge? = null,
    val answerInput: String = "",
    val challengeError: String? = null,
    val remainingWindowSeconds: Long? = null,
    val isActing: Boolean = false,
    val actionError: String? = null,
    val followUpCancelledOnConfirm: Boolean = false,
    val isVolumeDucked: Boolean = false,
)

@HiltViewModel
class AlarmRingingViewModel @Inject constructor(
    private val repository: LocalAlarmRepository,
    private val coordinator: AlarmTriggerCoordinator,
    private val clock: Clock,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AlarmRingingUiState())
    val uiState: StateFlow<AlarmRingingUiState> = _uiState.asStateFlow()

    val duckVolumeRatio: Float
        get() = appConfig.mathsChallengeVolumeDuckRatio

    private var loadedInstanceId: String? = null
    private var instanceObserverJob: Job? = null

    init {
        viewModelScope.launch {
            while (isActive) {
                delay(1_000L)
                updateRemainingWindow()
            }
        }
    }

    fun load(
        alarmId: String?,
        instanceId: String?,
        openChallengeImmediately: Boolean = false,
    ) {
        if (instanceId != null && instanceId == loadedInstanceId && _uiState.value.phase != AlarmRingingPhase.LOADING) {
            return
        }
        viewModelScope.launch {
            val instance = instanceId?.let { repository.getInstance(it) }
            val resolvedAlarmId = alarmId ?: instance?.alarmId
            val alarm = resolvedAlarmId?.let { repository.getAlarm(it) }

            if (alarm == null && instance == null) {
                _uiState.update { it.copy(phase = AlarmRingingPhase.MISSING) }
                return@launch
            }
            loadedInstanceId = instance?.id
            if (resolvedAlarmId != null && instance != null) {
                instanceObserverJob?.cancel()
                instanceObserverJob = viewModelScope.launch {
                    repository.observeInstances(resolvedAlarmId).collect { list ->
                        val updated = list.firstOrNull { it.id == instance.id } ?: return@collect
                        onInstanceUpdatedExternally(updated)
                    }
                }
            }

            if (instance?.state == AlarmInstanceState.RINGING) {
                // Promote FLAG_INSISTENT fallback audio into foreground playback now that the UI opened.
                coordinator.promoteFallbackToForegroundAudio(instance.id)
            }

            val phase = when (instance?.state) {
                AlarmInstanceState.RINGING ->
                    if (openChallengeImmediately && alarm?.confirmationMethod == ConfirmationMethod.MATHS) {
                        AlarmRingingPhase.CHALLENGE
                    } else {
                        AlarmRingingPhase.RINGING
                    }
                AlarmInstanceState.UNCONFIRMED ->
                    if (openChallengeImmediately &&
                        instance.canConfirmAt(clock.instant().toEpochMilli()) &&
                        alarm?.confirmationMethod == ConfirmationMethod.MATHS
                    ) {
                        AlarmRingingPhase.CHALLENGE
                    } else {
                        AlarmRingingPhase.UNCONFIRMED
                    }
                AlarmInstanceState.SNOOZED -> AlarmRingingPhase.SNOOZED
                AlarmInstanceState.CONFIRMED -> AlarmRingingPhase.CONFIRMED
                else -> AlarmRingingPhase.MISSING
            }

            val challenge = if (phase == AlarmRingingPhase.CHALLENGE) {
                WakeUpMathChallengeGenerator.generate()
            } else {
                null
            }

            _uiState.update {
                it.copy(
                    phase = phase,
                    alarm = alarm,
                    instance = instance,
                    challenge = challenge,
                    isVolumeDucked = phase == AlarmRingingPhase.CHALLENGE &&
                        instance?.state == AlarmInstanceState.RINGING,
                )
            }
            updateRemainingWindow()
        }
    }

    fun onConfirmWakeUpClicked() {
        val state = _uiState.value
        val alarm = state.alarm ?: return
        val instance = state.instance ?: return

        if (alarm.confirmationMethod == ConfirmationMethod.MATHS) {
            _uiState.update {
                it.copy(
                    phase = AlarmRingingPhase.CHALLENGE,
                    challenge = WakeUpMathChallengeGenerator.generate(),
                    answerInput = "",
                    challengeError = null,
                    isVolumeDucked = instance.state == AlarmInstanceState.RINGING,
                )
            }
        } else {
            confirmNow()
        }
    }

    fun onBackFromChallenge() {
        val instance = _uiState.value.instance ?: return
        val targetPhase = if (instance.state == AlarmInstanceState.RINGING) {
            AlarmRingingPhase.RINGING
        } else {
            AlarmRingingPhase.UNCONFIRMED
        }
        _uiState.update {
            it.copy(
                phase = targetPhase,
                challengeError = null,
                answerInput = "",
                isVolumeDucked = false,
            )
        }
    }

    fun onAnswerInputChanged(value: String) {
        val filtered = value.filter { it.isDigit() || it == '-' }.take(6)
        _uiState.update { it.copy(answerInput = filtered, challengeError = null) }
    }

    fun onNewChallengeQuestion() {
        _uiState.update {
            it.copy(
                challenge = WakeUpMathChallengeGenerator.generate(),
                answerInput = "",
                challengeError = null,
            )
        }
    }

    fun onSubmitChallengeAnswer() {
        val state = _uiState.value
        val challenge = state.challenge ?: return
        if (state.answerInput.isBlank()) {
            _uiState.update { it.copy(challengeError = "Enter an answer to continue.") }
            return
        }
        if (!challenge.verifyAnswer(state.answerInput)) {
            _uiState.update {
                it.copy(
                    challengeError = "Not quite. Try again.",
                    answerInput = "",
                )
            }
            return
        }
        confirmNow()
    }

    private fun confirmNow() {
        val instance = _uiState.value.instance ?: return
        val hadFollowUp = instance.followUpAtEpochMs != null
        _uiState.update { it.copy(isActing = true, actionError = null) }
        viewModelScope.launch {
            when (val res = repository.confirmWakeUp(instance.id)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            phase = AlarmRingingPhase.CONFIRMED,
                            instance = res.data,
                            followUpCancelledOnConfirm = hadFollowUp,
                            isVolumeDucked = false,
                        )
                    }
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            actionError = res.error.toUserMessage(),
                            phase = if (instance.state == AlarmInstanceState.UNCONFIRMED) {
                                AlarmRingingPhase.UNCONFIRMED
                            } else {
                                it.phase
                            },
                            isVolumeDucked = false,
                        )
                    }
                    updateRemainingWindow()
                }
            }
        }
    }

    fun onStopAlarm() {
        val instance = _uiState.value.instance ?: return
        _uiState.update { it.copy(isActing = true, actionError = null, isVolumeDucked = false) }
        viewModelScope.launch {
            when (val res = repository.dismissRingingAlarm(instance.id)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            instance = res.data,
                            phase = AlarmRingingPhase.UNCONFIRMED,
                            challengeError = null,
                        )
                    }
                    updateRemainingWindow()
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            actionError = res.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun onSnoozeAlarm() {
        val instance = _uiState.value.instance ?: return
        _uiState.update { it.copy(isActing = true, actionError = null, isVolumeDucked = false) }
        viewModelScope.launch {
            when (val res = repository.snoozeRingingAlarm(instance.id)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            instance = res.data,
                            phase = AlarmRingingPhase.SNOOZED,
                        )
                    }
                }
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActing = false,
                            actionError = res.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun onInstanceUpdatedExternally(updated: AlarmOccurrenceInstance) {
        if (updated.id != _uiState.value.instance?.id) return
        val phase = when (updated.state) {
            AlarmInstanceState.RINGING -> _uiState.value.phase
            AlarmInstanceState.UNCONFIRMED -> AlarmRingingPhase.UNCONFIRMED
            AlarmInstanceState.SNOOZED -> AlarmRingingPhase.SNOOZED
            AlarmInstanceState.CONFIRMED -> AlarmRingingPhase.CONFIRMED
            else -> AlarmRingingPhase.UNCONFIRMED
        }
        _uiState.update {
            it.copy(
                instance = updated,
                phase = phase,
                isVolumeDucked = if (updated.state != AlarmInstanceState.RINGING) false else it.isVolumeDucked,
            )
        }
        updateRemainingWindow()
    }

    private fun updateRemainingWindow() {
        val inst = _uiState.value.instance ?: return
        val deadline = inst.confirmationDeadlineEpochMs
        if (inst.state == AlarmInstanceState.UNCONFIRMED &&
            inst.resolutionReason != AlarmResolutionReason.AUTO_SILENCED &&
            deadline != null
        ) {
            val remainingSec = ((deadline - clock.instant().toEpochMilli()) / 1_000L).coerceAtLeast(0L)
            _uiState.update { it.copy(remainingWindowSeconds = remainingSec) }
        } else {
            _uiState.update { it.copy(remainingWindowSeconds = null) }
        }
    }
}

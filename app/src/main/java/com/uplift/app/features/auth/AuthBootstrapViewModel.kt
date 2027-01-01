package com.uplift.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierResult
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface BootstrapState {
    data object Loading : BootstrapState
    data object GoToWelcome : BootstrapState
    data object GoToProfileSetup : BootstrapState
    data object GoToOnboarding : BootstrapState
    data object GoToHome : BootstrapState
    data object BlockedByCleanup : BootstrapState
    data class Error(val message: String) : BootstrapState
}

@HiltViewModel
class AuthBootstrapViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val profileRepository: ProfileRepository,
    private val deviceRepository: DeviceRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val senderAlarmForegroundRefreshTrigger: SenderAlarmForegroundRefreshTrigger,
    private val recipientAlarmForegroundSyncTrigger: RecipientAlarmForegroundSyncTrigger,
) : ViewModel() {

    private val _state = MutableStateFlow<BootstrapState>(BootstrapState.Loading)
    val state: StateFlow<BootstrapState> = _state.asStateFlow()

    init {
        bootstrap()
    }

    fun bootstrap() {
        viewModelScope.launch {
            _state.value = BootstrapState.Loading

            // 1. Fail-closed check BEFORE reading any session or cached data.
            if (accountTransitionBarrier.recoverIfDirtyOnStartup() is BarrierResult.Blocked) {
                _state.value = BootstrapState.BlockedByCleanup
                return@launch
            }

            // 2. Guard against unconfigured fresh clones / CI.
            if (!authRepository.isConfigured) {
                _state.value = BootstrapState.Error(AppError.NotConfigured.toUserMessage())
                return@launch
            }

            // 3. Restore encrypted session.
            val userId = when (val sessionResult = authRepository.restoreSession()) {
                is AppResult.Success -> sessionResult.data
                is AppResult.Failure -> {
                    _state.value = BootstrapState.Error(sessionResult.error.toUserMessage())
                    return@launch
                }
            }

            if (userId == null) {
                _state.value = BootstrapState.GoToWelcome
                return@launch
            }

            // 4. Enforce account-transition barrier for this user before loading cached/remote data.
            if (accountTransitionBarrier.ensureReadyForAccount(userId) is BarrierResult.Blocked) {
                _state.value = BootstrapState.BlockedByCleanup
                return@launch
            }

            // 5. Register mock/FCM device best-effort and trigger sender refresh without blocking app entry.
            launch { deviceRepository.registerCurrentDevice() }
            senderAlarmForegroundRefreshTrigger.triggerAsync()
            recipientAlarmForegroundSyncTrigger.triggerAsync(RecipientForegroundSyncReason.AUTH_READY)

            // 6. Load profile to determine onboarding completion route.
            when (val profileResult = profileRepository.fetchProfile(userId)) {
                is AppResult.Success -> {
                    val profile = profileResult.data
                    _state.value = when {
                        profile.hasTemporaryUsername -> BootstrapState.GoToProfileSetup
                        !profile.isOnboardingComplete -> BootstrapState.GoToOnboarding
                        else -> BootstrapState.GoToHome
                    }
                }
                is AppResult.Failure -> {
                    if (profileResult.error is AppError.SessionExpired ||
                        profileResult.error is AppError.Unauthorized
                    ) {
                        accountTransitionBarrier.beginLogoutAndCleanup {
                            deviceRepository.revokeCurrentDeviceBestEffort()
                            authRepository.signOutBestEffort()
                        }
                        _state.value = BootstrapState.GoToWelcome
                    } else {
                        // Fall back to cached profile for the SAME user when offline.
                        val cached = profileRepository.getCachedProfile(userId)
                        if (cached != null && !cached.hasTemporaryUsername && cached.isOnboardingComplete) {
                            _state.value = BootstrapState.GoToHome
                        } else {
                            _state.value = BootstrapState.Error(profileResult.error.toUserMessage())
                        }
                    }
                }
            }
        }
    }
}

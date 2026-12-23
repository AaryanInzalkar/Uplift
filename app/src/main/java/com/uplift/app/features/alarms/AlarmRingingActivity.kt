package com.uplift.app.features.alarms

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.MainActivity
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.platform.alarm.AlarmActions
import com.uplift.app.platform.alarm.AlarmAudioController
import com.uplift.app.platform.alarm.AlarmRingingService
import com.uplift.app.platform.alarm.AlarmRingingStateHolder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Dedicated lock-screen-capable ringing & wake-up confirmation Activity (S-027, S-028, S-029).
 *
 * - Keeps bottom navigation hidden and focuses solely on waking/stopping safely.
 * - Never requires keyguard unlock just to tap **Stop alarm**.
 * - Ducks ringing volume to ~35% during the S-028 maths challenge and restores 100% on abandon.
 * - Promotes `FLAG_INSISTENT` fallback notifications to foreground audio on launch because
 *   Android stops repeating notification audio as soon as the notification window is opened.
 */
@AndroidEntryPoint
class AlarmRingingActivity : ComponentActivity() {

    private val viewModel: AlarmRingingViewModel by viewModels()

    @Inject lateinit var stateHolder: AlarmRingingStateHolder
    @Inject lateinit var audioController: AlarmAudioController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureLockScreenFlags()

        val alarmId = intent?.getStringExtra(AlarmActions.EXTRA_ALARM_ID)
        val instanceId = intent?.getStringExtra(AlarmActions.EXTRA_INSTANCE_ID)
        val openChallenge = intent?.getBooleanExtra(EXTRA_OPEN_CHALLENGE, false) == true
        viewModel.load(alarmId, instanceId, openChallenge)

        setContent {
            UpliftTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val activeServiceState by stateHolder.active.collectAsStateWithLifecycle()

                LaunchedEffect(state.isVolumeDucked, state.instance?.state, activeServiceState) {
                    val isRinging = state.instance?.state == AlarmInstanceState.RINGING
                    if (isRinging && activeServiceState != null) {
                        val ratio = if (state.isVolumeDucked) viewModel.duckVolumeRatio else 1.0f
                        AlarmRingingService.setVolumeRatio(this@AlarmRingingActivity, ratio)
                    } else if (isRinging && activeServiceState == null && state.alarm != null) {
                        // Backup in-activity playback if FGS remained blocked even after opening activity.
                        if (!audioController.isPlaying()) {
                            audioController.start(
                                vibrateEnabled = state.alarm!!.vibrateEnabled,
                                initialVolumeRatio = if (state.isVolumeDucked) viewModel.duckVolumeRatio else 1.0f,
                            )
                        } else {
                            audioController.setVolumeRatio(
                                if (state.isVolumeDucked) viewModel.duckVolumeRatio else 1.0f,
                            )
                        }
                    } else if (!isRinging && activeServiceState == null) {
                        audioController.stop()
                    }
                }

                BackHandler(enabled = state.phase == AlarmRingingPhase.CHALLENGE) {
                    viewModel.onBackFromChallenge()
                }

                AlarmRingingContent(
                    state = state,
                    onConfirmWakeUp = viewModel::onConfirmWakeUpClicked,
                    onStopAlarm = {
                        audioController.stop()
                        viewModel.onStopAlarm()
                    },
                    onSnoozeAlarm = {
                        audioController.stop()
                        viewModel.onSnoozeAlarm()
                    },
                    onAnswerChanged = viewModel::onAnswerInputChanged,
                    onSubmitAnswer = viewModel::onSubmitChallengeAnswer,
                    onNewQuestion = viewModel::onNewChallengeQuestion,
                    onBackFromChallenge = viewModel::onBackFromChallenge,
                    onViewAlarm = {
                        val id = state.alarm?.id
                        startActivity(
                            Intent(this@AlarmRingingActivity, MainActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                if (id != null) putExtra(AlarmActions.EXTRA_OPEN_ALARM_ID, id)
                            },
                        )
                        finish()
                    },
                    onFinish = {
                        audioController.stop()
                        finish()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.load(
            alarmId = intent.getStringExtra(AlarmActions.EXTRA_ALARM_ID),
            instanceId = intent.getStringExtra(AlarmActions.EXTRA_INSTANCE_ID),
            openChallengeImmediately = intent.getBooleanExtra(EXTRA_OPEN_CHALLENGE, false),
        )
    }

    override fun onDestroy() {
        // Ensure backup in-activity playback never leaks if activity finishes.
        if (stateHolder.active.value == null) {
            audioController.stop()
        }
        super.onDestroy()
    }

    private fun configureLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    companion object {
        const val EXTRA_OPEN_CHALLENGE = "extra_open_challenge"
    }
}

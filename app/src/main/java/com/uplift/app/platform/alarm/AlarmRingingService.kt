package com.uplift.app.platform.alarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import com.uplift.app.core.config.AppConfig
import com.uplift.app.platform.alarm.remote.RemoteAlarmLifecycleDelegate
import com.uplift.app.platform.alarm.remote.RemoteServiceActivationResult
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Typed `mediaPlayback` foreground service owning alarm audio, vibration, WakeLock,
 * and immediate `startForeground(...)` compliance on Android 14–16.
 *
 * The authoritative auto-silence timeout is persisted in Room (`auto_silence_at_epoch_ms`)
 * and separately scheduled via `AlarmManager` (`ACTION_RING_TIMEOUT`). This service's
 * internal coroutine delay is only a secondary backup calculated from the remaining
 * persisted deadline (never resetting to a fresh 15-minute window on `START_STICKY` restart).
 */
@AndroidEntryPoint
class AlarmRingingService : Service() {

    @Inject lateinit var notificationHelper: AlarmNotificationHelper
    @Inject lateinit var audioController: AlarmAudioController
    @Inject lateinit var stateHolder: AlarmRingingStateHolder
    @Inject lateinit var coordinator: AlarmTriggerCoordinator
    @Inject lateinit var remoteLifecycleDelegate: RemoteAlarmLifecycleDelegate
    @Inject lateinit var appConfig: AppConfig

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timeoutJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        if (action == ACTION_STOP_SERVICE) {
            stopAlarmPlaybackAndSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_SET_VOLUME_RATIO) {
            val ratio = intent.getFloatExtra(AlarmActions.EXTRA_VOLUME_RATIO, 1.0f)
            audioController.setVolumeRatio(ratio)
            stateHolder.setDucked(ratio < 0.99f)
            return START_STICKY
        }

        val alarmId = intent?.getStringExtra(AlarmActions.EXTRA_ALARM_ID)
        val instanceId = intent?.getStringExtra(AlarmActions.EXTRA_INSTANCE_ID)
        val requestCode = intent?.getIntExtra(AlarmActions.EXTRA_ALARM_REQUEST_CODE, 0) ?: 0
        val label = intent?.getStringExtra(AlarmActions.EXTRA_ALARM_LABEL)
        val hour = intent?.getIntExtra(AlarmActions.EXTRA_ALARM_HOUR, 0) ?: 0
        val minute = intent?.getIntExtra(AlarmActions.EXTRA_ALARM_MINUTE, 0) ?: 0
        val snoozeAllowed = intent?.getBooleanExtra(AlarmActions.EXTRA_SNOOZE_ALLOWED, false) ?: false
        val snoozeDuration = intent?.getIntExtra(
            AlarmActions.EXTRA_SNOOZE_DURATION_MINUTES,
            appConfig.defaultSnoozeDurationMinutes,
        ) ?: appConfig.defaultSnoozeDurationMinutes
        val vibrateEnabled = intent?.getBooleanExtra(AlarmActions.EXTRA_VIBRATE_ENABLED, true) ?: true
        val autoSilenceAtMs = intent?.getLongExtra(AlarmActions.EXTRA_AUTO_SILENCE_AT_EPOCH_MS, 0L) ?: 0L
        val initialRatio = intent?.getFloatExtra(AlarmActions.EXTRA_VOLUME_RATIO, 1.0f) ?: 1.0f
        val isRemoteAlarm = intent?.getBooleanExtra(AlarmActions.EXTRA_IS_REMOTE_ALARM, false) ?: false

        // Call startForeground IMMEDIATELY before any Room I/O to avoid ForegroundServiceDidNotStartInTimeException.
        val notification = notificationHelper.buildRingingServiceNotification(
            alarmId = alarmId.orEmpty(),
            instanceId = instanceId.orEmpty(),
            alarmRequestCode = requestCode,
            label = label,
            hour = hour,
            minute = minute,
            snoozeAllowed = snoozeAllowed,
            snoozeDurationMinutes = snoozeDuration,
        )
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            AlarmNotificationHelper.RINGING_NOTIFICATION_ID,
            notification,
            fgsType,
        )

        if (alarmId == null || instanceId == null) {
            // START_STICKY restart with null intent: recover from persisted Room state without resetting timer.
            serviceScope.launch(Dispatchers.IO) {
                val active = coordinator.recoverRingingStateIfStillActive()
                if (active == null) {
                    launch(Dispatchers.Main.immediate) { stopAlarmPlaybackAndSelf() }
                } else if (remoteLifecycleDelegate.isRemoteAlarm(active.alarmId)) {
                    activateRemoteAndHandleResult(
                        alarmId = active.alarmId,
                        instanceId = active.instanceId,
                        vibrateEnabled = active.vibrateEnabled,
                        initialVolumeRatio = 1.0f,
                    )
                } else {
                    launch(Dispatchers.Main.immediate) {
                        beginPlayback(active, initialVolumeRatio = 1.0f)
                    }
                }
            }
            return START_STICKY
        }

        val nowMs = System.currentTimeMillis()
        if (autoSilenceAtMs > 0L && nowMs >= autoSilenceAtMs) {
            serviceScope.launch(Dispatchers.IO) {
                coordinator.handleRingTimeout(alarmId, instanceId)
                launch(Dispatchers.Main.immediate) { stopAlarmPlaybackAndSelf() }
            }
            return START_NOT_STICKY
        }

        if (isRemoteAlarm) {
            serviceScope.launch(Dispatchers.IO) {
                activateRemoteAndHandleResult(
                    alarmId = alarmId,
                    instanceId = instanceId,
                    vibrateEnabled = vibrateEnabled,
                    initialVolumeRatio = initialRatio,
                )
            }
            return START_STICKY
        }

        val state = ActiveRingingState(
            alarmId = alarmId,
            instanceId = instanceId,
            alarmRequestCode = requestCode,
            label = label,
            hour = hour,
            minute = minute,
            snoozeAllowed = snoozeAllowed,
            snoozeDurationMinutes = snoozeDuration,
            vibrateEnabled = vibrateEnabled,
            autoSilenceAtEpochMs = if (autoSilenceAtMs > 0L) {
                autoSilenceAtMs
            } else {
                nowMs + appConfig.maxAlarmRingDurationMinutes * 60_000L
            },
            isVolumeDucked = initialRatio < 0.99f,
        )
        beginPlayback(state, initialRatio)
        return START_STICKY
    }

    private suspend fun activateRemoteAndHandleResult(
        alarmId: String,
        instanceId: String,
        vibrateEnabled: Boolean,
        initialVolumeRatio: Float,
    ) {
        val result = remoteLifecycleDelegate.activateRemoteRingingInService(
            alarmId = alarmId,
            instanceId = instanceId,
            startAudioAndVibration = {
                audioController.startWithOutcome(
                    vibrateEnabled = vibrateEnabled,
                    initialVolumeRatio = initialVolumeRatio,
                )
            },
        )
        when (result) {
            is RemoteServiceActivationResult.ContinueRinging -> {
                serviceScope.launch(Dispatchers.Main.immediate) {
                    val state = result.state.copy(isVolumeDucked = initialVolumeRatio < 0.99f)
                    stateHolder.setActive(state)
                    acquireBoundedWakeLock(state.autoSilenceAtEpochMs)
                    scheduleBackupTimeout(state)
                }
            }
            RemoteServiceActivationResult.SwitchToFallbackNotification,
            RemoteServiceActivationResult.AbortSilence,
            -> {
                serviceScope.launch(Dispatchers.Main.immediate) { stopAlarmPlaybackAndSelf() }
            }
        }
    }

    private fun beginPlayback(state: ActiveRingingState, initialVolumeRatio: Float) {
        stateHolder.setActive(state)
        acquireBoundedWakeLock(state.autoSilenceAtEpochMs)
        audioController.start(
            vibrateEnabled = state.vibrateEnabled,
            initialVolumeRatio = initialVolumeRatio,
        )
        scheduleBackupTimeout(state)
    }

    private fun scheduleBackupTimeout(state: ActiveRingingState) {
        timeoutJob?.cancel()
        val remainingMs = (state.autoSilenceAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
        timeoutJob = serviceScope.launch {
            delay(remainingMs)
            coordinator.handleRingTimeout(state.alarmId, state.instanceId)
            stopAlarmPlaybackAndSelf()
        }
    }

    private fun acquireBoundedWakeLock(autoSilenceAtMs: Long) {
        releaseWakeLock()
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        val remainingMs = (autoSilenceAtMs - System.currentTimeMillis())
            .coerceIn(10_000L, appConfig.maxAlarmRingDurationMinutes * 60_000L + 30_000L)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "uplift:alarm_ringing",
        ).apply {
            setReferenceCounted(false)
            acquire(remainingMs)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        }
        wakeLock = null
    }

    private fun stopAlarmPlaybackAndSelf() {
        timeoutJob?.cancel()
        timeoutJob = null
        audioController.stop()
        stateHolder.setActive(null)
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        timeoutJob?.cancel()
        audioController.stop()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_RINGING = "com.uplift.app.alarm.service.START_RINGING"
        const val ACTION_SET_VOLUME_RATIO = "com.uplift.app.alarm.service.SET_VOLUME_RATIO"
        const val ACTION_STOP_SERVICE = "com.uplift.app.alarm.service.STOP_SERVICE"

        fun buildStartIntent(
            context: Context,
            state: ActiveRingingState,
            initialVolumeRatio: Float = 1.0f,
            isRemoteAlarm: Boolean = false,
        ): Intent = Intent(context, AlarmRingingService::class.java).apply {
            action = ACTION_START_RINGING
            putExtra(AlarmActions.EXTRA_ALARM_ID, state.alarmId)
            putExtra(AlarmActions.EXTRA_INSTANCE_ID, state.instanceId)
            putExtra(AlarmActions.EXTRA_ALARM_REQUEST_CODE, state.alarmRequestCode)
            putExtra(AlarmActions.EXTRA_ALARM_LABEL, state.label)
            putExtra(AlarmActions.EXTRA_ALARM_HOUR, state.hour)
            putExtra(AlarmActions.EXTRA_ALARM_MINUTE, state.minute)
            putExtra(AlarmActions.EXTRA_SNOOZE_ALLOWED, state.snoozeAllowed)
            putExtra(AlarmActions.EXTRA_SNOOZE_DURATION_MINUTES, state.snoozeDurationMinutes)
            putExtra(AlarmActions.EXTRA_VIBRATE_ENABLED, state.vibrateEnabled)
            putExtra(AlarmActions.EXTRA_AUTO_SILENCE_AT_EPOCH_MS, state.autoSilenceAtEpochMs)
            putExtra(AlarmActions.EXTRA_VOLUME_RATIO, initialVolumeRatio)
            putExtra(AlarmActions.EXTRA_IS_REMOTE_ALARM, isRemoteAlarm)
        }

        fun setVolumeRatio(context: Context, ratio: Float) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_SET_VOLUME_RATIO
                putExtra(AlarmActions.EXTRA_VOLUME_RATIO, ratio)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching { context.stopService(intent) }
        }
    }
}

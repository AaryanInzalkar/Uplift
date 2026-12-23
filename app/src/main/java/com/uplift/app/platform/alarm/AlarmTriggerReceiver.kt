package com.uplift.app.platform.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.uplift.app.domain.model.AlarmInstanceKind
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Non-exported internal receiver for `AlarmManager` triggers, persisted `ACTION_RING_TIMEOUT`,
 * and notification **Stop alarm** / **Snooze** actions.
 */
@AndroidEntryPoint
class AlarmTriggerReceiver : BroadcastReceiver() {

    @Inject lateinit var coordinator: AlarmTriggerCoordinator

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val alarmId = intent.getStringExtra(AlarmActions.EXTRA_ALARM_ID) ?: return
        val instanceId = intent.getStringExtra(AlarmActions.EXTRA_INSTANCE_ID)
        val snoozeCount = intent.getIntExtra(AlarmActions.EXTRA_SNOOZE_COUNT, 0)

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "uplift:alarm_receiver",
        )?.apply {
            setReferenceCounted(false)
            acquire(10_000L)
        }

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (action) {
                    AlarmActions.ACTION_TRIGGER_PRIMARY ->
                        coordinator.handleAlarmTriggered(alarmId, AlarmInstanceKind.PRIMARY, 0)
                    AlarmActions.ACTION_TRIGGER_SNOOZE ->
                        coordinator.handleAlarmTriggered(alarmId, AlarmInstanceKind.SNOOZE, snoozeCount)
                    AlarmActions.ACTION_TRIGGER_FOLLOW_UP ->
                        coordinator.handleAlarmTriggered(alarmId, AlarmInstanceKind.FOLLOW_UP, 0)
                    AlarmActions.ACTION_STOP_ALARM ->
                        if (instanceId != null) coordinator.handleUserStop(alarmId, instanceId)
                    AlarmActions.ACTION_SNOOZE_ALARM ->
                        if (instanceId != null) coordinator.handleSnooze(alarmId, instanceId)
                    AlarmActions.ACTION_RING_TIMEOUT ->
                        if (instanceId != null) coordinator.handleRingTimeout(alarmId, instanceId)
                }
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                pendingResult.finish()
            }
        }
    }
}

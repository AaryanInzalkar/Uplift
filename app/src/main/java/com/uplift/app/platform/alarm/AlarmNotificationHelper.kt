package com.uplift.app.platform.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import com.uplift.app.MainActivity
import com.uplift.app.R
import com.uplift.app.features.alarms.AlarmRingingActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 3-channel alarm notification manager:
 * 1. [CHANNEL_RINGING]: High-importance silent channel used when [AlarmRingingService]
 *    owns continuous `USAGE_ALARM` playback and vibration (avoids double audio).
 * 2. [CHANNEL_FALLBACK_AUDIBLE]: High-importance audible channel with OS-managed
 *    `USAGE_ALARM` sound and vibration, paired with [Notification.FLAG_INSISTENT] when
 *    foreground service startup is blocked.
 *    IMPORTANT LIMITATION: Android repeats `FLAG_INSISTENT` audio ONLY until the
 *    notification is cancelled or the notification window/shade is opened. Opening
 *    [AlarmRingingActivity] MUST immediately promote playback to foreground audio.
 * 3. [CHANNEL_STATUS]: Default-importance channel for non-ringing notices (missed,
 *    auto-silenced, exact-alarm permission revoked).
 */
@Singleton
class AlarmNotificationHelper @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val notificationManager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    fun ensureChannels() {
        val manager = notificationManager ?: return

        val ringingChannel = NotificationChannel(
            CHANNEL_RINGING,
            context.getString(R.string.notif_channel_alarm_ringing_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_alarm_ringing_desc)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }

        val alarmSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val alarmAudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val fallbackAudibleChannel = NotificationChannel(
            CHANNEL_FALLBACK_AUDIBLE,
            context.getString(R.string.notif_channel_alarm_fallback_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_alarm_fallback_desc)
            setSound(alarmSoundUri, alarmAudioAttributes)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 500L, 350L, 500L)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
        }

        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            context.getString(R.string.notif_channel_alarm_status_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_channel_alarm_status_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }

        manager.createNotificationChannels(
            listOf(ringingChannel, fallbackAudibleChannel, statusChannel),
        )
    }

    fun buildRingingServiceNotification(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        label: String?,
        hour: Int,
        minute: Int,
        snoozeAllowed: Boolean,
        snoozeDurationMinutes: Int,
    ): Notification {
        ensureChannels()
        val timeText = formatTime(hour, minute)
        val contentText = label?.takeIf { it.isNotBlank() } ?: context.getString(R.string.alarm_ringing_default_label)
        val fullScreenPi = createRingingActivityPendingIntent(alarmId, instanceId, alarmRequestCode)

        val builder = NotificationCompat.Builder(context, CHANNEL_RINGING)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(timeText)
            .setContentText(contentText)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)
            .addAction(
                0,
                context.getString(R.string.alarm_action_stop),
                createReceiverActionPendingIntent(
                    action = AlarmActions.ACTION_STOP_ALARM,
                    alarmId = alarmId,
                    instanceId = instanceId,
                    requestCode = alarmRequestCode * 10 + 1,
                ),
            )

        if (snoozeAllowed) {
            builder.addAction(
                0,
                context.getString(R.string.alarm_action_snooze_short, snoozeDurationMinutes),
                createReceiverActionPendingIntent(
                    action = AlarmActions.ACTION_SNOOZE_ALARM,
                    alarmId = alarmId,
                    instanceId = instanceId,
                    requestCode = alarmRequestCode * 10 + 2,
                ),
            )
        }

        return builder.build()
    }

    /**
     * Posts the audible `FLAG_INSISTENT` fallback notification used when
     * `startForegroundService()` throws `ForegroundServiceStartNotAllowedException`
     * or `SecurityException`.
     */
    fun postFallbackAudibleNotification(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        label: String?,
        hour: Int,
        minute: Int,
        snoozeAllowed: Boolean,
        snoozeDurationMinutes: Int,
    ): Notification = buildAndPostFallbackAudibleNotification(
        alarmId = alarmId,
        instanceId = instanceId,
        alarmRequestCode = alarmRequestCode,
        label = label,
        hour = hour,
        minute = minute,
        snoozeAllowed = snoozeAllowed,
        snoozeDurationMinutes = snoozeDurationMinutes,
    ).first

    fun postFallbackAudibleNotificationWithResult(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        label: String?,
        hour: Int,
        minute: Int,
        snoozeAllowed: Boolean,
        snoozeDurationMinutes: Int,
    ): Boolean = buildAndPostFallbackAudibleNotification(
        alarmId = alarmId,
        instanceId = instanceId,
        alarmRequestCode = alarmRequestCode,
        label = label,
        hour = hour,
        minute = minute,
        snoozeAllowed = snoozeAllowed,
        snoozeDurationMinutes = snoozeDurationMinutes,
    ).second

    private fun buildAndPostFallbackAudibleNotification(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
        label: String?,
        hour: Int,
        minute: Int,
        snoozeAllowed: Boolean,
        snoozeDurationMinutes: Int,
    ): Pair<Notification, Boolean> {
        ensureChannels()
        val timeText = formatTime(hour, minute)
        val contentText = label?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.alarm_ringing_default_label)
        val fullScreenPi = createRingingActivityPendingIntent(alarmId, instanceId, alarmRequestCode)

        val builder = NotificationCompat.Builder(context, CHANNEL_FALLBACK_AUDIBLE)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(timeText)
            .setContentText(contentText)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)
            .addAction(
                0,
                context.getString(R.string.alarm_action_stop),
                createReceiverActionPendingIntent(
                    action = AlarmActions.ACTION_STOP_ALARM,
                    alarmId = alarmId,
                    instanceId = instanceId,
                    requestCode = alarmRequestCode * 10 + 3,
                ),
            )

        if (snoozeAllowed) {
            builder.addAction(
                0,
                context.getString(R.string.alarm_action_snooze_short, snoozeDurationMinutes),
                createReceiverActionPendingIntent(
                    action = AlarmActions.ACTION_SNOOZE_ALARM,
                    alarmId = alarmId,
                    instanceId = instanceId,
                    requestCode = alarmRequestCode * 10 + 4,
                ),
            )
        }

        val notification = builder.build().apply {
            flags = flags or Notification.FLAG_INSISTENT
        }
        val posted = runCatching {
            notificationManager.notify(FALLBACK_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
        return notification to posted
    }

    fun cancelRingingAndFallbackNotifications() {
        runCatching {
            notificationManager.cancel(RINGING_NOTIFICATION_ID)
            notificationManager.cancel(FALLBACK_NOTIFICATION_ID)
        }
    }

    fun postStatusNotification(
        notificationId: Int,
        title: String,
        message: String,
        alarmId: String? = null,
    ) {
        ensureChannels()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (alarmId != null) {
                putExtra(AlarmActions.EXTRA_OPEN_ALARM_ID, alarmId)
            }
        }
        val pi = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching {
            notificationManager.notify(notificationId, notification)
        }
    }

    fun cancelAllAlarmNotifications() {
        runCatching {
            notificationManager.cancelAll()
        }
    }

    private fun createRingingActivityPendingIntent(
        alarmId: String,
        instanceId: String,
        alarmRequestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, AlarmRingingActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AlarmActions.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmActions.EXTRA_INSTANCE_ID, instanceId)
        }
        return PendingIntent.getActivity(
            context,
            alarmRequestCode * 10 + 9,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createReceiverActionPendingIntent(
        action: String,
        alarmId: String,
        instanceId: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).apply {
            this.action = action
            putExtra(AlarmActions.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmActions.EXTRA_INSTANCE_ID, instanceId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun formatTime(hour: Int, minute: Int): String =
        LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
            .format(DateTimeFormatter.ofPattern("HH:mm"))

    companion object {
        const val CHANNEL_RINGING = "uplift_alarm_ringing"
        const val CHANNEL_FALLBACK_AUDIBLE = "uplift_alarm_fallback_audible"
        const val CHANNEL_STATUS = "uplift_alarm_status"

        const val RINGING_NOTIFICATION_ID = 5001
        const val FALLBACK_NOTIFICATION_ID = 5002
        const val STATUS_EXACT_REVOKED_ID = 5100
        const val STATUS_MISSED_BASE_ID = 5200
        const val STATUS_AUTO_SILENCED_BASE_ID = 5300

        fun formatEpochClock(epochMs: Long): String =
            Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
                .toLocalTime()
                .format(DateTimeFormatter.ofPattern("HH:mm"))
    }
}

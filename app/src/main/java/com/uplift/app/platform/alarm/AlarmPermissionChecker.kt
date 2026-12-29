package com.uplift.app.platform.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.uplift.app.domain.model.AlarmCapabilityStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

interface AlarmPermissionChecker {
    fun getCapabilityStatus(): AlarmCapabilityStatus
    fun canScheduleExactAlarms(): Boolean
    fun areNotificationsEnabled(): Boolean
    fun isChannelEnabled(channelId: String): Boolean
    /** Fail-closed default so existing test fakes compile; [AndroidAlarmPermissionChecker] overrides with real channel checks. */
    fun canPostAudibleFallbackNotification(): Boolean = false
    fun canUseFullScreenIntent(): Boolean
    fun isIgnoringBatteryOptimizations(): Boolean

    fun createExactAlarmSettingsIntent(): Intent
    fun createNotificationSettingsIntent(): Intent
    fun createFullScreenIntentSettingsIntent(): Intent
    fun createBatteryOptimizationSettingsIntent(): Intent
}

@Singleton
class AndroidAlarmPermissionChecker @Inject constructor(
    @ApplicationContext private val context: Context,
) : AlarmPermissionChecker {

    private val alarmManager: AlarmManager?
        get() = context.getSystemService(AlarmManager::class.java)

    private val notificationManager: NotificationManager?
        get() = context.getSystemService(NotificationManager::class.java)

    private val powerManager: PowerManager?
        get() = context.getSystemService(PowerManager::class.java)

    override fun getCapabilityStatus(): AlarmCapabilityStatus = AlarmCapabilityStatus(
        canScheduleExactAlarms = canScheduleExactAlarms(),
        areNotificationsEnabled = areNotificationsEnabled(),
        isRingingChannelEnabled = isChannelEnabled(AlarmNotificationHelper.CHANNEL_RINGING),
        isFallbackChannelEnabled = isChannelEnabled(AlarmNotificationHelper.CHANNEL_FALLBACK_AUDIBLE),
        canUseFullScreenIntent = canUseFullScreenIntent(),
        isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
    )

    override fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager?.canScheduleExactAlarms() == true
        } else {
            true
        }
    }

    override fun areNotificationsEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    override fun isChannelEnabled(channelId: String): Boolean {
        if (!areNotificationsEnabled()) return false
        val channel = notificationManager?.getNotificationChannel(channelId) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun canPostAudibleFallbackNotification(): Boolean {
        if (!areNotificationsEnabled()) return false
        val channel = notificationManager?.getNotificationChannel(
            AlarmNotificationHelper.CHANNEL_FALLBACK_AUDIBLE,
        ) ?: return false
        if (channel.importance < NotificationManager.IMPORTANCE_DEFAULT) return false
        return channel.sound != null || channel.shouldVibrate()
    }

    override fun canUseFullScreenIntent(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            notificationManager?.canUseFullScreenIntent() == true
        } else {
            true
        }
    }

    override fun isIgnoringBatteryOptimizations(): Boolean {
        return powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    override fun createExactAlarmSettingsIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = "package:${context.packageName}".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            createAppDetailsIntent()
        }

    override fun createNotificationSettingsIntent(): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    override fun createFullScreenIntentSettingsIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = "package:${context.packageName}".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            createNotificationSettingsIntent()
        }

    override fun createBatteryOptimizationSettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun createAppDetailsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = "package:${context.packageName}".toUri()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}

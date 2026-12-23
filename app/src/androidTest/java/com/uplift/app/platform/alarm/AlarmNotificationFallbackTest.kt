package com.uplift.app.platform.alarm

import android.app.Notification
import android.app.NotificationManager
import android.media.AudioAttributes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlarmNotificationFallbackTest {

    @Test
    fun channels_areConfiguredCorrectly_forSilentFgsAndAudibleUsageAlarmFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = AlarmNotificationHelper(context)
        helper.ensureChannels()

        val nm = context.getSystemService(NotificationManager::class.java)

        val ringing = nm.getNotificationChannel(AlarmNotificationHelper.CHANNEL_RINGING)
        assertNotNull(ringing)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ringing.importance)
        assertEquals(null, ringing.sound)

        val fallback = nm.getNotificationChannel(AlarmNotificationHelper.CHANNEL_FALLBACK_AUDIBLE)
        assertNotNull(fallback)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, fallback.importance)
        assertNotNull("Fallback channel must have an OS-managed alarm sound", fallback.sound)
        assertEquals(AudioAttributes.USAGE_ALARM, fallback.audioAttributes.usage)
        assertTrue("Fallback channel must vibrate", fallback.shouldVibrate())

        val status = nm.getNotificationChannel(AlarmNotificationHelper.CHANNEL_STATUS)
        assertNotNull(status)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, status.importance)
    }

    @Test
    fun fallbackAudibleNotification_setsFlagInsistent_stopAndSnoozeActions_andCancelsCleanly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = AlarmNotificationHelper(context)
        val notification = helper.postFallbackAudibleNotification(
            alarmId = "test-alarm",
            instanceId = "test-inst",
            alarmRequestCode = 99,
            label = "Morning fallback test",
            hour = 7,
            minute = 30,
            snoozeAllowed = true,
            snoozeDurationMinutes = 10,
        )

        assertTrue(
            "Fallback notification must set FLAG_INSISTENT for OS-managed looping audio",
            (notification.flags and Notification.FLAG_INSISTENT) != 0,
        )
        assertEquals(2, notification.actions?.size)
        assertEquals("Stop alarm", notification.actions[0].title.toString())
        assertTrue(notification.actions[1].title.toString().contains("Snooze"))

        helper.cancelRingingAndFallbackNotifications()
    }
}

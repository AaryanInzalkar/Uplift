package com.uplift.app.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigTest {

    @Test
    fun defaults_matchApprovedProvisionalValues() {
        val config = AppConfig()

        assertEquals(3, config.defaultMaxIncomingRemoteAlarmsPerDay)
        assertEquals(30, config.defaultMinRemoteAlarmIntervalMinutes)
        assertEquals(7, config.defaultMaxSchedulingHorizonDays)
        assertEquals(5, config.minRemoteAlarmLeadTimeMinutes)
        assertEquals(45, config.standardExpiryLeadTimeThresholdMinutes)
        assertEquals(30, config.standardExpiryBufferBeforeAlarmMinutes)
        assertEquals(24L, config.standardExpiryMaxLifetimeHours)
        assertEquals(15L, config.shortHorizonExpiryMaxLifetimeMinutes)
        assertEquals(2L, config.minSchedulingSafetyBufferMinutes)
        assertEquals(15, config.wakeUpConfirmationWindowMinutes)
        assertEquals(15L * 1024L * 1024L, config.maxCelebrationMediaUploadBytes)
        assertEquals(15, config.maxCelebrationVideoDurationSeconds)
        assertTrue(config.sharedTaskTextCommentsEnabled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeDailyLimit_isRejected() {
        AppConfig(defaultMaxIncomingRemoteAlarmsPerDay = -1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun leadTimeNotExceedingSafetyBuffer_isRejected() {
        AppConfig(minRemoteAlarmLeadTimeMinutes = 2, minSchedulingSafetyBufferMinutes = 2L)
    }
}

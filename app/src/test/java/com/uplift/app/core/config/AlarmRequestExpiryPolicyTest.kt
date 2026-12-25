package com.uplift.app.core.config

import com.uplift.app.core.config.AlarmRequestExpiryPolicy.AlarmExpiryResult
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmRequestExpiryPolicyTest {

    private val now: Instant = Instant.parse("2026-12-22T12:00:00Z")
    private val config = AppConfig()

    @Test
    fun leadTimeUnder5Minutes_isRejectedTooSoon() {
        val result = AlarmRequestExpiryPolicy.calculateExpiry(
            now = now,
            scheduledAt = now.plus(Duration.ofMinutes(4).plusSeconds(59)),
            config = config,
        )
        assertEquals(AlarmExpiryResult.RejectedTooSoon, result)
    }

    @Test
    fun leadTimeExactly5Minutes_expires2MinutesBeforeAlarm() {
        val scheduledAt = now.plus(Duration.ofMinutes(5))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(3))), result)
    }

    @Test
    fun leadTime10Minutes_expiresAtScheduledMinus2Minutes() {
        val scheduledAt = now.plus(Duration.ofMinutes(10))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(8))), result)
    }

    @Test
    fun leadTime25Minutes_expiresAtNowPlus15Minutes() {
        val scheduledAt = now.plus(Duration.ofMinutes(25))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(15))), result)
    }

    @Test
    fun leadTime30Minutes_expiresAtNowPlus15Minutes() {
        val scheduledAt = now.plus(Duration.ofMinutes(30))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(15))), result)
    }

    @Test
    fun leadTime44Minutes_expiresAtNowPlus15Minutes() {
        val scheduledAt = now.plus(Duration.ofMinutes(44))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(15))), result)
    }

    @Test
    fun leadTime45Minutes_isContinuousAt15Minutes() {
        val scheduledAt = now.plus(Duration.ofMinutes(45))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(15))), result)
    }

    @Test
    fun leadTime2Hours_expires30MinutesBeforeAlarm() {
        val scheduledAt = now.plus(Duration.ofHours(2))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofMinutes(90))), result)
    }

    @Test
    fun leadTime3Days_capsExpiryAt24Hours() {
        val scheduledAt = now.plus(Duration.ofDays(3))
        val result = AlarmRequestExpiryPolicy.calculateExpiry(now, scheduledAt, config)
        assertEquals(AlarmExpiryResult.Accepted(now.plus(Duration.ofHours(24))), result)
    }

    @Test
    fun leadTimeOver7Days_isRejectedBeyondHorizon() {
        val result = AlarmRequestExpiryPolicy.calculateExpiry(
            now = now,
            scheduledAt = now.plus(Duration.ofDays(7).plusSeconds(1)),
            config = config,
        )
        assertEquals(AlarmExpiryResult.RejectedBeyondHorizon, result)
    }

    @Test
    fun expiryIsMonotonicallyNonDecreasingAcrossRange() {
        val sampleMinutes = listOf(5L, 6L, 10L, 16L, 17L, 25L, 30L, 44L, 45L, 46L, 60L, 120L, 1440L, 1470L, 4320L, 10080L)
        val expiries = sampleMinutes.map { minutes ->
            val result = AlarmRequestExpiryPolicy.calculateExpiry(
                now = now,
                scheduledAt = now.plus(Duration.ofMinutes(minutes)),
                config = config,
            )
            (result as AlarmExpiryResult.Accepted).expiresAt
        }

        for (i in 1 until expiries.size) {
            assertFalse(
                "Expected expiry at index $i (${expiries[i]}) >= index ${i - 1} (${expiries[i - 1]})",
                expiries[i].isBefore(expiries[i - 1]),
            )
        }
    }

    @Test
    fun canDeviceStillSchedule_respectsExpiryAndSafetyBuffer() {
        val scheduledAt = now.plus(Duration.ofMinutes(30))
        val expiresAt = now.plus(Duration.ofMinutes(15))

        assertTrue(AlarmRequestExpiryPolicy.canDeviceStillSchedule(now, scheduledAt, expiresAt, config))
        assertTrue(
            AlarmRequestExpiryPolicy.canDeviceStillSchedule(
                expiresAt.minusMillis(1),
                scheduledAt,
                expiresAt,
                config,
            ),
        )
        // Strict '<' boundary matching backend is_remote_alarm_schedulable.
        assertFalse(AlarmRequestExpiryPolicy.canDeviceStillSchedule(expiresAt, scheduledAt, expiresAt, config))
        assertFalse(
            AlarmRequestExpiryPolicy.canDeviceStillSchedule(
                expiresAt.plusSeconds(1),
                scheduledAt,
                expiresAt,
                config,
            ),
        )
        assertFalse(
            AlarmRequestExpiryPolicy.canDeviceStillSchedule(
                scheduledAt.minus(Duration.ofMinutes(2)),
                scheduledAt,
                scheduledAt,
                config,
            ),
        )
    }
}

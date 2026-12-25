package com.uplift.app.core.config

import java.time.Duration
import java.time.Instant

/**
 * Pure Kotlin implementation of the approved remote alarm request expiry policy
 * (`docs/TRD.md` §8.3). Mirror this exact rule server-side in `request-remote-alarm`.
 *
 * Rules (let `leadTime = scheduledAt - now`):
 * - If `leadTime < 5 min` -> rejected with [AlarmExpiryResult.RejectedTooSoon]
 * - If `leadTime > maxHorizon (7 days)` -> rejected with [AlarmExpiryResult.RejectedBeyondHorizon]
 * - Standard horizon (`leadTime >= 45 min`):
 *   `expiresAt = min(now + 24 hours, scheduledAt - 30 minutes)`
 * - Short horizon (`5 min <= leadTime < 45 min`, including `< 30 min` before scheduled time):
 *   `expiresAt = min(now + 15 minutes, scheduledAt - 2 minutes)`
 *
 * This policy is strictly monotonic and continuous at `leadTime = 45 minutes`, always guarantees
 * at least a 3-minute delivery window (at 5-minute lead time) and a 2-minute safety buffer before
 * `scheduledAt`, and caps idle pending requests at 24 hours.
 */
object AlarmRequestExpiryPolicy {

    sealed interface AlarmExpiryResult {
        data class Accepted(val expiresAt: Instant) : AlarmExpiryResult
        data object RejectedTooSoon : AlarmExpiryResult
        data object RejectedBeyondHorizon : AlarmExpiryResult
    }

    fun calculateExpiry(
        now: Instant,
        scheduledAt: Instant,
        config: AppConfig = AppConfig(),
    ): AlarmExpiryResult {
        val leadTime = Duration.between(now, scheduledAt)
        val minLead = Duration.ofMinutes(config.minRemoteAlarmLeadTimeMinutes.toLong())
        val maxHorizon = Duration.ofDays(config.defaultMaxSchedulingHorizonDays.toLong())

        if (leadTime < minLead) {
            return AlarmExpiryResult.RejectedTooSoon
        }
        if (leadTime > maxHorizon) {
            return AlarmExpiryResult.RejectedBeyondHorizon
        }

        val threshold = Duration.ofMinutes(config.standardExpiryLeadTimeThresholdMinutes.toLong())
        val expiresAt = if (leadTime >= threshold) {
            val maxLifetime = now.plus(Duration.ofHours(config.standardExpiryMaxLifetimeHours))
            val bufferDeadline = scheduledAt.minus(
                Duration.ofMinutes(config.standardExpiryBufferBeforeAlarmMinutes.toLong()),
            )
            minOf(maxLifetime, bufferDeadline)
        } else {
            val maxLifetime = now.plus(Duration.ofMinutes(config.shortHorizonExpiryMaxLifetimeMinutes))
            val bufferDeadline = scheduledAt.minus(
                Duration.ofMinutes(config.minSchedulingSafetyBufferMinutes),
            )
            minOf(maxLifetime, bufferDeadline)
        }

        return AlarmExpiryResult.Accepted(expiresAt)
    }

    /**
     * Returns true when a recipient device should still consider a pending request valid
     * to schedule locally.
     */
    fun canDeviceStillSchedule(
        now: Instant,
        scheduledAt: Instant,
        requestExpiresAt: Instant,
        config: AppConfig = AppConfig(),
    ): Boolean {
        val safetyDeadline = scheduledAt.minus(
            Duration.ofMinutes(config.minSchedulingSafetyBufferMinutes),
        )
        return now.isBefore(requestExpiresAt) && now.isBefore(safetyDeadline)
    }
}

package com.uplift.app.data.remote.api

import java.time.Instant
import java.time.OffsetDateTime

/**
 * Pure request/response boundary validators mirroring the audited Edge Function rules.
 */
object RemoteApiValidators {
    const val MAX_BODY_BYTES = 16_384
    const val MAX_KNOWN_LOCAL_ALARM_IDS = 200
    const val MAX_LIST_LIMIT = 100
    const val MAX_FCM_TOKEN_LENGTH = 512
    const val MAX_LABEL_LENGTH = 100
    const val MAX_QUIET_WINDOW_LABEL_LENGTH = 60
    const val MAX_TIMEZONE_LENGTH = 64
    const val MAX_IDEMPOTENCY_KEY_LENGTH = 128

    /**
     * Upper bound matching JavaScript `Number.MAX_SAFE_INTEGER` (2^53 - 1) so Android
     * never accepts or clamps remote `state_version` values the Deno backend cannot
     * represent safely as JSON integers.
     */
    const val MAX_SAFE_STATE_VERSION: Long = 9_007_199_254_740_991L

    private val UUID_REGEX =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private val ISO_TIMESTAMP_PREFIX_REGEX =
        Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")

    private val TIME_HH_MM_REGEX =
        Regex("^([01]\\d|2[0-3]):[0-5]\\d(:[0-5]\\d)?$")

    fun isValidUuid(value: String?): Boolean {
        if (value == null) return false
        return UUID_REGEX.matches(value.trim())
    }

    fun isValidStateVersion(value: Long): Boolean =
        value in 1L..MAX_SAFE_STATE_VERSION

    fun isValidIsoTimestamp(value: String?): Boolean {
        if (value == null) return false
        val trimmed = value.trim()
        if (!ISO_TIMESTAMP_PREFIX_REGEX.containsMatchIn(trimmed)) return false
        return runCatching { OffsetDateTime.parse(trimmed) }.isSuccess ||
            runCatching { Instant.parse(trimmed) }.isSuccess
    }

    fun isValidTimeHhMm(value: String?): Boolean {
        if (value == null) return false
        return TIME_HH_MM_REGEX.matches(value.trim())
    }

    fun normalizeTimeToHhMmSs(value: String): String {
        val trimmed = value.trim()
        return if (trimmed.length == 5) "$trimmed:00" else trimmed
    }

    fun validateQuietWindowDays(days: List<Int>): Boolean =
        days.isNotEmpty() && days.size <= 7 && days.all { it in 1..7 }
}

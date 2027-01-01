package com.uplift.app.core.notifications

import com.uplift.app.data.remote.api.RemoteApiValidators

private val COMMON_KEYS: Set<String> = setOf(
    "type",
    "alarm_id",
    "delivery_id",
    "dedup_key",
    "state_version",
    "recipient_user_id",
    "sent_at",
)

/**
 * Exact backend FCM data-only message types defined in `supabase/functions/_shared/fcm.ts`.
 */
enum class FcmAlarmMessageType(
    val wireValue: String,
    val allowedKeys: Set<String>,
) {
    ALARM_SCHEDULE_REQUESTED(
        wireValue = "ALARM_SCHEDULE_REQUESTED",
        allowedKeys = setOf(
            "type",
            "alarm_id",
            "delivery_id",
            "dedup_key",
            "state_version",
            "recipient_user_id",
            "scheduled_at",
            "request_expires_at",
            "sent_at",
        ),
    ),
    ALARM_CANCEL_REQUESTED(
        wireValue = "ALARM_CANCEL_REQUESTED",
        allowedKeys = COMMON_KEYS,
    ),
    ALARM_MIGRATION_RELEASE(
        wireValue = "ALARM_MIGRATION_RELEASE",
        allowedKeys = COMMON_KEYS,
    ),
    ALARM_STATUS_UPDATED(
        wireValue = "ALARM_STATUS_UPDATED",
        allowedKeys = COMMON_KEYS,
    ),
    ;

    companion object {
        private val byWireValue: Map<String, FcmAlarmMessageType> =
            entries.associateBy { it.wireValue }

        fun fromWireValue(value: String?): FcmAlarmMessageType? =
            if (value == null) null else byWireValue[value]
    }
}

/**
 * Strictly validated FCM data-only command hint.
 *
 * Security invariants:
 * - FCM is command transport only, never the alarm timer or authoritative state.
 * - `recipientUserId` identifies the target FCM device owner (for `ALARM_STATUS_UPDATED`,
 *   this is the sender user UUID owning the sender's primary device).
 * - Never carries labels, cancel reasons, device IDs, or tokens.
 */
sealed interface FcmAlarmPayload {
    val type: FcmAlarmMessageType
    val alarmId: String
    val deliveryId: String
    val dedupKey: String
    val stateVersion: Long
    val recipientUserId: String
    val sentAtIso: String

    data class ScheduleRequested(
        override val alarmId: String,
        override val deliveryId: String,
        override val dedupKey: String,
        override val stateVersion: Long,
        override val recipientUserId: String,
        override val sentAtIso: String,
        val scheduledAtIso: String,
        val requestExpiresAtIso: String,
    ) : FcmAlarmPayload {
        override val type: FcmAlarmMessageType = FcmAlarmMessageType.ALARM_SCHEDULE_REQUESTED
    }

    data class CancelRequested(
        override val alarmId: String,
        override val deliveryId: String,
        override val dedupKey: String,
        override val stateVersion: Long,
        override val recipientUserId: String,
        override val sentAtIso: String,
    ) : FcmAlarmPayload {
        override val type: FcmAlarmMessageType = FcmAlarmMessageType.ALARM_CANCEL_REQUESTED
    }

    data class MigrationRelease(
        override val alarmId: String,
        override val deliveryId: String,
        override val dedupKey: String,
        override val stateVersion: Long,
        override val recipientUserId: String,
        override val sentAtIso: String,
    ) : FcmAlarmPayload {
        override val type: FcmAlarmMessageType = FcmAlarmMessageType.ALARM_MIGRATION_RELEASE
    }

    data class StatusUpdated(
        override val alarmId: String,
        override val deliveryId: String,
        override val dedupKey: String,
        override val stateVersion: Long,
        override val recipientUserId: String,
        override val sentAtIso: String,
    ) : FcmAlarmPayload {
        override val type: FcmAlarmMessageType = FcmAlarmMessageType.ALARM_STATUS_UPDATED
    }
}

sealed interface FcmParseResult {
    data class Valid(val payload: FcmAlarmPayload) : FcmParseResult
    data class Rejected(val reason: String) : FcmParseResult
}

/**
 * Pure validator and ECMA-262-compatible byte-length calculator mirroring
 * `supabase/functions/_shared/fcm.ts` (`getSerializedUtf8ByteLength` and
 * `validateAndBuildFcmDataPayload`).
 *
 * Byte-limit note:
 * - [MAX_DATA_PAYLOAD_UTF8_BYTES] (4096) applies strictly to `JSON.stringify(data)`
 *   (the flat `Map<String, String>` data map), matching `_shared/fcm.ts`. It is distinct
 *   from the outer FCM HTTP v1 transport envelope (`message.token`, `message.android`).
 */
object FcmPayloadParser {
    const val MAX_DATA_PAYLOAD_UTF8_BYTES = 4096
    const val MIN_DEDUP_KEY_LENGTH = 8
    const val MAX_DEDUP_KEY_LENGTH = 200
    const val MAX_SAFE_STATE_VERSION: Long = RemoteApiValidators.MAX_SAFE_STATE_VERSION

    private val POSITIVE_INT_REGEX = Regex("^[1-9][0-9]*$")

    /**
     * Computes the exact UTF-8 byte length of `JSON.stringify(data)` as produced by
     * V8 / Deno `new TextEncoder().encode(JSON.stringify(data)).byteLength`.
     *
     * Handles ECMA-262 `QuoteJSONString` rules without Kotlin's lossy `Charsets.UTF_8`
     * replacement of lone UTF-16 surrogates:
     * - `"`, `\`, `\b`, `\f`, `\n`, `\r`, `\t` -> 2 bytes each.
     * - Other control chars `U+0000..U+001F` -> `\u00xx` (6 bytes each).
     * - Valid surrogate pairs (`D800..DBFF` + `DC00..DFFF`) -> 4 UTF-8 bytes.
     * - Lone high surrogates, lone low surrogates, and reversed pairs -> `\udxxx` (6 bytes each).
     * - BMP `<= U+007F` -> 1 byte, `<= U+07FF` -> 2 bytes, else -> 3 bytes.
     */
    fun computeSerializedDataUtf8Bytes(data: Map<String, String>): Int {
        var bytes = 2 // '{' and '}'
        var first = true
        for ((key, value) in data) {
            if (!first) {
                bytes += 1 // ','
            }
            first = false
            bytes += quoteJsonStringUtf8Bytes(key)
            bytes += 1 // ':'
            bytes += quoteJsonStringUtf8Bytes(value)
        }
        return bytes
    }

    fun isWithinSerializedUtf8ByteLimit(
        data: Map<String, String>,
        maxBytes: Int = MAX_DATA_PAYLOAD_UTF8_BYTES,
    ): Boolean = computeSerializedDataUtf8Bytes(data) <= maxBytes

    private fun quoteJsonStringUtf8Bytes(value: String): Int {
        var bytes = 2 // opening and closing '"'
        var i = 0
        val len = value.length
        while (i < len) {
            val ch = value[i]
            val code = ch.code
            when {
                code == 0x22 || code == 0x5C || // '"' or '\'
                    code == 0x08 || code == 0x09 || // '\b', '\t'
                    code == 0x0A || code == 0x0C || code == 0x0D -> { // '\n', '\f', '\r'
                    bytes += 2
                    i += 1
                }
                code in 0x00..0x1F -> {
                    bytes += 6 // \u00xx
                    i += 1
                }
                code in 0xD800..0xDBFF -> {
                    if (i + 1 < len && value[i + 1].code in 0xDC00..0xDFFF) {
                        bytes += 4 // valid surrogate pair -> 4-byte UTF-8 sequence
                        i += 2
                    } else {
                        bytes += 6 // lone high surrogate -> \udxxx
                        i += 1
                    }
                }
                code in 0xDC00..0xDFFF -> {
                    bytes += 6 // lone low surrogate (or reversed pair) -> \udxxx
                    i += 1
                }
                code <= 0x7F -> {
                    bytes += 1
                    i += 1
                }
                code <= 0x7FF -> {
                    bytes += 2
                    i += 1
                }
                else -> {
                    bytes += 3
                    i += 1
                }
            }
        }
        return bytes
    }

    fun parse(rawData: Map<String, String>): FcmParseResult {
        if (rawData.isEmpty()) {
            return FcmParseResult.Rejected("empty_payload")
        }

        // Enforce the exact 4096-byte UTF-8 data-map limit BEFORE deeper parsing.
        if (!isWithinSerializedUtf8ByteLimit(rawData, MAX_DATA_PAYLOAD_UTF8_BYTES)) {
            return FcmParseResult.Rejected("payload_too_large")
        }

        val type = FcmAlarmMessageType.fromWireValue(rawData["type"])
            ?: return FcmParseResult.Rejected("invalid_message_type")

        val allowed = type.allowedKeys
        for (key in rawData.keys) {
            if (key !in allowed) {
                return FcmParseResult.Rejected("unexpected_payload_key")
            }
        }
        for (requiredKey in allowed) {
            if (!rawData.containsKey(requiredKey)) {
                return FcmParseResult.Rejected("missing_required_field")
            }
        }

        val rawAlarmId = rawData["alarm_id"]
        val rawDeliveryId = rawData["delivery_id"]
        val rawRecipientUserId = rawData["recipient_user_id"]
        val rawDedupKey = rawData["dedup_key"]
        val rawStateVersion = rawData["state_version"]
        val rawSentAt = rawData["sent_at"]

        if (!RemoteApiValidators.isValidUuid(rawAlarmId)) {
            return FcmParseResult.Rejected("invalid_alarm_id")
        }
        if (!RemoteApiValidators.isValidUuid(rawDeliveryId)) {
            return FcmParseResult.Rejected("invalid_delivery_id")
        }
        if (!RemoteApiValidators.isValidUuid(rawRecipientUserId)) {
            return FcmParseResult.Rejected("invalid_recipient_id")
        }

        val dedupKey = rawDedupKey?.trim().orEmpty()
        if (dedupKey.length !in MIN_DEDUP_KEY_LENGTH..MAX_DEDUP_KEY_LENGTH) {
            return FcmParseResult.Rejected("invalid_dedup_key")
        }

        val stateVersionStr = rawStateVersion?.trim().orEmpty()
        if (!POSITIVE_INT_REGEX.matches(stateVersionStr)) {
            return FcmParseResult.Rejected("invalid_state_version")
        }
        val stateVersion = stateVersionStr.toLongOrNull()
            ?.takeIf { RemoteApiValidators.isValidStateVersion(it) }
            ?: return FcmParseResult.Rejected("invalid_state_version")

        if (!RemoteApiValidators.isValidIsoTimestamp(rawSentAt)) {
            return FcmParseResult.Rejected("invalid_timestamp")
        }

        val alarmId = rawAlarmId!!.trim().lowercase()
        val deliveryId = rawDeliveryId!!.trim().lowercase()
        val recipientUserId = rawRecipientUserId!!.trim().lowercase()
        val sentAtIso = rawSentAt!!.trim()

        val payload: FcmAlarmPayload = when (type) {
            FcmAlarmMessageType.ALARM_SCHEDULE_REQUESTED -> {
                val rawScheduledAt = rawData["scheduled_at"]
                val rawRequestExpiresAt = rawData["request_expires_at"]
                if (!RemoteApiValidators.isValidIsoTimestamp(rawScheduledAt) ||
                    !RemoteApiValidators.isValidIsoTimestamp(rawRequestExpiresAt)
                ) {
                    return FcmParseResult.Rejected("invalid_timestamp")
                }
                FcmAlarmPayload.ScheduleRequested(
                    alarmId = alarmId,
                    deliveryId = deliveryId,
                    dedupKey = dedupKey,
                    stateVersion = stateVersion,
                    recipientUserId = recipientUserId,
                    sentAtIso = sentAtIso,
                    scheduledAtIso = rawScheduledAt!!.trim(),
                    requestExpiresAtIso = rawRequestExpiresAt!!.trim(),
                )
            }
            FcmAlarmMessageType.ALARM_CANCEL_REQUESTED -> FcmAlarmPayload.CancelRequested(
                alarmId = alarmId,
                deliveryId = deliveryId,
                dedupKey = dedupKey,
                stateVersion = stateVersion,
                recipientUserId = recipientUserId,
                sentAtIso = sentAtIso,
            )
            FcmAlarmMessageType.ALARM_MIGRATION_RELEASE -> FcmAlarmPayload.MigrationRelease(
                alarmId = alarmId,
                deliveryId = deliveryId,
                dedupKey = dedupKey,
                stateVersion = stateVersion,
                recipientUserId = recipientUserId,
                sentAtIso = sentAtIso,
            )
            FcmAlarmMessageType.ALARM_STATUS_UPDATED -> FcmAlarmPayload.StatusUpdated(
                alarmId = alarmId,
                deliveryId = deliveryId,
                dedupKey = dedupKey,
                stateVersion = stateVersion,
                recipientUserId = recipientUserId,
                sentAtIso = sentAtIso,
            )
        }

        return FcmParseResult.Valid(payload)
    }
}

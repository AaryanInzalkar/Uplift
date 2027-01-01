package com.uplift.app.core.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FcmPayloadParserTest {

    private val alarmId = "11111111-1111-4111-8111-111111111111"
    private val deliveryId = "22222222-2222-4222-8222-222222222222"
    private val recipientId = "33333333-3333-4333-8333-333333333333"
    private val senderId = "44444444-4444-4444-8444-444444444444"
    private val sentAt = "2026-12-27T00:00:00.000Z"
    private val scheduledAt = "2026-12-27T07:00:00.000Z"
    private val requestExpiresAt = "2026-12-27T06:55:00.000Z"

    private fun baseCancelMap(overrides: Map<String, String> = emptyMap()): Map<String, String> {
        val m = linkedMapOf(
            "type" to "ALARM_CANCEL_REQUESTED",
            "alarm_id" to alarmId,
            "delivery_id" to deliveryId,
            "dedup_key" to "cancel_request:$alarmId:dev1:v2",
            "state_version" to "2",
            "recipient_user_id" to recipientId,
            "sent_at" to sentAt,
        )
        m.putAll(overrides)
        return m
    }

    private fun decodeFixtureData(fixture: JsonObject): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val entries = fixture.getValue("entries").jsonArray
        for (item in entries) {
            val obj = item.jsonObject
            val key = obj.getValue("key").jsonPrimitive.content
            val codeUnits = obj.getValue("valueCodeUnits").jsonArray
            val chars = CharArray(codeUnits.size) { idx ->
                codeUnits[idx].jsonPrimitive.int.toChar()
            }
            map[key] = chars.concatToString()
        }
        return map
    }

    @Test
    fun r9Fixtures_exactByteParityAndLimitEnforcementAcrossAllCharacterClasses() {
        val stream = javaClass.classLoader?.getResourceAsStream("fcm_payload_size_fixtures.json")
        assertNotNull("Missing test resource fcm_payload_size_fixtures.json", stream)
        val rawJson = stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Json.parseToJsonElement(rawJson).jsonObject
        assertEquals(4096, root.getValue("maxDataPayloadUtf8Bytes").jsonPrimitive.int)

        val fixtures = root.getValue("fixtures").jsonArray
        assertEquals(22, fixtures.size)

        for (element in fixtures) {
            val fixture = element.jsonObject
            val name = fixture.getValue("name").jsonPrimitive.content
            val expectedBytes = fixture.getValue("expectedUtf8Bytes").jsonPrimitive.int
            val expectedWithinLimit = fixture.getValue("expectedWithinLimit").jsonPrimitive.boolean
            val expectedParseValid = fixture.getValue("expectedParseValid").jsonPrimitive.boolean
            val expectedType = fixture.getValue("expectedType").jsonPrimitive.let {
                if (it.isString) it.content else null
            }
            val expectedRejectReason = fixture.getValue("expectedRejectReason").jsonPrimitive.let {
                if (it.isString) it.content else null
            }

            val data = decodeFixtureData(fixture)
            val actualBytes = FcmPayloadParser.computeSerializedDataUtf8Bytes(data)
            assertEquals("Byte mismatch for fixture '$name'", expectedBytes, actualBytes)
            assertEquals(
                "Within-limit mismatch for fixture '$name'",
                expectedWithinLimit,
                FcmPayloadParser.isWithinSerializedUtf8ByteLimit(data),
            )

            val parsed = FcmPayloadParser.parse(data)
            if (expectedParseValid) {
                assertTrue("Expected Valid for '$name', got $parsed", parsed is FcmParseResult.Valid)
                assertEquals(
                    "Type mismatch for '$name'",
                    expectedType,
                    (parsed as FcmParseResult.Valid).payload.type.wireValue,
                )
            } else {
                assertTrue("Expected Rejected for '$name', got $parsed", parsed is FcmParseResult.Rejected)
                assertEquals(
                    "Reject reason mismatch for '$name'",
                    expectedRejectReason,
                    (parsed as FcmParseResult.Rejected).reason,
                )
            }
        }
    }

    @Test
    fun parse_allFourValidTypesNormalizeUuidsAndPreserveFields() {
        val sched = FcmPayloadParser.parse(
            mapOf(
                "type" to "ALARM_SCHEDULE_REQUESTED",
                "alarm_id" to alarmId.uppercase(),
                "delivery_id" to deliveryId.uppercase(),
                "dedup_key" to "schedule_request:$alarmId:dev1:v1",
                "state_version" to "1",
                "recipient_user_id" to recipientId.uppercase(),
                "scheduled_at" to scheduledAt,
                "request_expires_at" to requestExpiresAt,
                "sent_at" to sentAt,
            ),
        )
        assertTrue(sched is FcmParseResult.Valid)
        val schedPayload = (sched as FcmParseResult.Valid).payload as FcmAlarmPayload.ScheduleRequested
        assertEquals(alarmId, schedPayload.alarmId)
        assertEquals(deliveryId, schedPayload.deliveryId)
        assertEquals(recipientId, schedPayload.recipientUserId)
        assertEquals(1L, schedPayload.stateVersion)
        assertEquals(scheduledAt, schedPayload.scheduledAtIso)
        assertEquals(requestExpiresAt, schedPayload.requestExpiresAtIso)

        val status = FcmPayloadParser.parse(
            mapOf(
                "type" to "ALARM_STATUS_UPDATED",
                "alarm_id" to alarmId,
                "delivery_id" to deliveryId,
                "dedup_key" to "status_update:$alarmId:sender:v5",
                "state_version" to "5",
                "recipient_user_id" to senderId,
                "sent_at" to sentAt,
            ),
        )
        assertTrue(status is FcmParseResult.Valid)
        val statusPayload = (status as FcmParseResult.Valid).payload as FcmAlarmPayload.StatusUpdated
        assertEquals(senderId, statusPayload.recipientUserId)
        assertEquals(5L, statusPayload.stateVersion)

        // Distinct values above Int.MAX_VALUE and at backend JS Number.MAX_SAFE_INTEGER remain exact.
        val aboveIntMax1 = FcmPayloadParser.parse(baseCancelMap(mapOf("state_version" to "2147483648")))
        val aboveIntMax2 = FcmPayloadParser.parse(baseCancelMap(mapOf("state_version" to "2147483649")))
        assertTrue(aboveIntMax1 is FcmParseResult.Valid)
        assertTrue(aboveIntMax2 is FcmParseResult.Valid)
        val v1 = (aboveIntMax1 as FcmParseResult.Valid).payload.stateVersion
        val v2 = (aboveIntMax2 as FcmParseResult.Valid).payload.stateVersion
        assertEquals(2_147_483_648L, v1)
        assertEquals(2_147_483_649L, v2)
        assertTrue(v2 > v1)

        val maxSafe = FcmPayloadParser.parse(baseCancelMap(mapOf("state_version" to "9007199254740991")))
        assertTrue(maxSafe is FcmParseResult.Valid)
        assertEquals(FcmPayloadParser.MAX_SAFE_STATE_VERSION, (maxSafe as FcmParseResult.Valid).payload.stateVersion)
    }

    @Test
    fun parse_rejectsEmptyUnknownExtraMissingAndInvalidFields() {
        assertEquals(FcmParseResult.Rejected("empty_payload"), FcmPayloadParser.parse(emptyMap()))
        assertEquals(
            FcmParseResult.Rejected("invalid_message_type"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("type" to "REMOTE_ALARM_CANCELLED"))),
        )

        // Extra / PII / spoofed keys rejected
        for (extra in listOf("label", "cancel_reason", "device_id", "fcm_token", "notification", "metadata")) {
            val withExtra = LinkedHashMap(baseCancelMap()).apply { put(extra, "spoof") }
            assertEquals(
                "Expected extra key '$extra' rejected",
                FcmParseResult.Rejected("unexpected_payload_key"),
                FcmPayloadParser.parse(withExtra),
            )
        }

        // Missing required key rejected
        val missing = LinkedHashMap(baseCancelMap()).apply { remove("sent_at") }
        assertEquals(FcmParseResult.Rejected("missing_required_field"), FcmPayloadParser.parse(missing))

        // Invalid UUIDs
        assertEquals(
            FcmParseResult.Rejected("invalid_alarm_id"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("alarm_id" to "not-a-uuid"))),
        )
        assertEquals(
            FcmParseResult.Rejected("invalid_delivery_id"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("delivery_id" to "bad"))),
        )
        assertEquals(
            FcmParseResult.Rejected("invalid_recipient_id"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("recipient_user_id" to ""))),
        )

        // Invalid dedup_key bounds
        assertEquals(
            FcmParseResult.Rejected("invalid_dedup_key"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("dedup_key" to "1234567"))),
        )
        assertEquals(
            FcmParseResult.Rejected("invalid_dedup_key"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("dedup_key" to "a".repeat(201)))),
        )

        // Invalid state_version values (zero, negative, leading zero, malformed, > MAX_SAFE_INTEGER, overflow)
        for (badVer in listOf("0", "-1", "01", "abc", "9007199254740992", "9223372036854775807", "9999999999999999999")) {
            assertEquals(
                "Expected state_version '$badVer' rejected",
                FcmParseResult.Rejected("invalid_state_version"),
                FcmPayloadParser.parse(baseCancelMap(mapOf("state_version" to badVer))),
            )
        }

        // Invalid timestamps
        assertEquals(
            FcmParseResult.Rejected("invalid_timestamp"),
            FcmPayloadParser.parse(baseCancelMap(mapOf("sent_at" to "not-a-timestamp"))),
        )
        assertEquals(
            FcmParseResult.Rejected("invalid_timestamp"),
            FcmPayloadParser.parse(
                mapOf(
                    "type" to "ALARM_SCHEDULE_REQUESTED",
                    "alarm_id" to alarmId,
                    "delivery_id" to deliveryId,
                    "dedup_key" to "schedule_request:$alarmId:dev1:v1",
                    "state_version" to "1",
                    "recipient_user_id" to recipientId,
                    "scheduled_at" to "invalid",
                    "request_expires_at" to requestExpiresAt,
                    "sent_at" to sentAt,
                ),
            ),
        )
    }

    @Test
    fun callbackHandler_isolatesMalformedMessagesAndValidatesTokens() {
        val receivedPayloads = mutableListOf<FcmAlarmPayload>()
        val receivedTokens = mutableListOf<String>()
        var executorCalls = 0
        val executor = object : FcmCallbackExecutor {
            override fun executeLocalHandoff(timeoutMs: Long, block: suspend () -> Unit): FcmCallbackHandoffResult {
                executorCalls++
                return BoundedLocalFcmCallbackExecutor().executeLocalHandoff(timeoutMs, block)
            }
        }
        val handler = FcmServiceCallbackHandler(
            dataIngressPort = object : FcmDataIngressPort {
                override suspend fun onValidAlarmPayload(payload: FcmAlarmPayload) {
                    receivedPayloads += payload
                }
            },
            tokenRotationPort = object : FcmTokenRotationPort {
                override suspend fun onNewFcmToken(newToken: String) {
                    receivedTokens += newToken
                }
            },
            callbackExecutor = executor,
        )

        // Empty and malformed messages do not touch executor or port
        assertEquals(FcmMessageHandlingOutcome.IgnoredEmpty, handler.handleIncomingData(emptyMap()))
        assertEquals(
            FcmMessageHandlingOutcome.RejectedPayload("invalid_message_type"),
            handler.handleIncomingData(mapOf("type" to "UNKNOWN")),
        )
        assertEquals(0, executorCalls)
        assertTrue(receivedPayloads.isEmpty())

        // Valid message forwarded cleanly
        val ok = handler.handleIncomingData(baseCancelMap())
        assertEquals(FcmMessageHandlingOutcome.Dispatched(FcmCallbackHandoffResult.Completed), ok)
        assertEquals(1, executorCalls)
        assertEquals(1, receivedPayloads.size)

        // Token validation
        assertEquals(FcmTokenHandlingOutcome.IgnoredInvalidToken, handler.handleNewToken(null))
        assertEquals(FcmTokenHandlingOutcome.IgnoredInvalidToken, handler.handleNewToken("   "))
        assertEquals(FcmTokenHandlingOutcome.IgnoredInvalidToken, handler.handleNewToken("bad token"))
        assertEquals(FcmTokenHandlingOutcome.IgnoredInvalidToken, handler.handleNewToken("t".repeat(513)))
        assertEquals(
            FcmTokenHandlingOutcome.Dispatched(FcmCallbackHandoffResult.Completed),
            handler.handleNewToken("  valid_fcm_tok_123  "),
        )
        assertEquals(listOf("valid_fcm_tok_123"), receivedTokens)
    }

    @Test
    fun boundedLocalExecutor_handlesFailureTimeoutCancellationAndFatalError() {
        val exec = BoundedLocalFcmCallbackExecutor()

        val failed = exec.executeLocalHandoff(timeoutMs = 500L) {
            throw IllegalStateException("secret_token_should_not_appear")
        }
        assertTrue(failed is FcmCallbackHandoffResult.Failed)
        assertEquals("IllegalStateException", (failed as FcmCallbackHandoffResult.Failed).exceptionType)

        val timedOut = exec.executeLocalHandoff(timeoutMs = 50L) {
            delay(5_000L)
        }
        assertEquals(FcmCallbackHandoffResult.TimedOut, timedOut)

        // Non-timeout CancellationException must propagate
        var cancelPropagated = false
        try {
            exec.executeLocalHandoff(timeoutMs = 500L) {
                throw CancellationException("caller_cancelled")
            }
        } catch (_: CancellationException) {
            cancelPropagated = true
        }
        assertTrue("Non-timeout CancellationException must not be swallowed", cancelPropagated)

        // Fatal JVM Error must propagate
        try {
            exec.executeLocalHandoff(timeoutMs = 500L) {
                throw AssertionError("fatal_error_probe")
            }
            fail("Fatal Error must propagate")
        } catch (err: AssertionError) {
            assertEquals("fatal_error_probe", err.message)
        }
        assertNull(null)
    }
}

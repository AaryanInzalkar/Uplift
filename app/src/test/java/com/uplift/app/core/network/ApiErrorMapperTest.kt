package com.uplift.app.core.network

import com.uplift.app.domain.model.AppError
import com.uplift.app.features.auth.toUserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class ApiErrorMapperTest {

    @Test
    fun map_translatesNetworkAndTimeoutErrorsSafely() {
        assertEquals(AppError.NetworkUnavailable, ApiErrorMapper.map(IOException("boom")))
        assertEquals(AppError.Timeout, ApiErrorMapper.map(SocketTimeoutException("timeout")))
        assertEquals(
            AppError.NotConfigured,
            ApiErrorMapper.map(IllegalStateException(ApiErrorMapper.NOT_CONFIGURED_MESSAGE)),
        )
    }

    @Test
    fun map_neverLeaksRawInternalExceptionMessages() {
        val result = ApiErrorMapper.map(RuntimeException("SELECT * FROM secret_table jwt=eyJhbG..."))
        assertTrue(result is AppError.Unknown)
        assertEquals(
            "Something went wrong. Please try again.",
            (result as AppError.Unknown).message,
        )
    }

    @Test
    fun mapEdgeErrorBody_mapsKnownEnvelopeCodesAndStatuses() {
        assertEquals(
            AppError.InvalidImageFormat,
            ApiErrorMapper.mapEdgeErrorBody(400, """{"error":{"code":"INVALID_IMAGE_FORMAT","message":"bad"}}"""),
        )
        assertEquals(
            AppError.FileTooLarge,
            ApiErrorMapper.mapEdgeErrorBody(413, """{"error":{"code":"FILE_TOO_LARGE","message":"big"}}"""),
        )
        assertEquals(AppError.RateLimited, ApiErrorMapper.mapEdgeErrorBody(429, null))
        assertEquals(AppError.Unauthorized, ApiErrorMapper.mapEdgeErrorBody(401, null))
        assertEquals(
            AppError.CircleConflict,
            ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"CIRCLE_CONFLICT","message":"conflict"}}"""),
        )
        assertEquals(
            AppError.InviteExhausted,
            ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"INVITE_EXHAUSTED","message":"full"}}"""),
        )
        assertEquals(
            AppError.InviteExpired,
            ApiErrorMapper.mapEdgeErrorBody(410, """{"error":{"code":"INVITE_EXPIRED","message":"old"}}"""),
        )
        assertEquals(
            AppError.InviteInvalid,
            ApiErrorMapper.mapEdgeErrorBody(404, """{"error":{"code":"INVITE_INVALID","message":"bad"}}"""),
        )
        assertEquals(
            AppError.OwnerTransferRequired,
            ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"OWNER_TRANSFER_REQUIRED","message":"transfer"}}"""),
        )
        assertEquals(
            AppError.SoleOwnerMustDelete,
            ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"SOLE_OWNER_MUST_DELETE","message":"delete"}}"""),
        )
        assertEquals(
            AppError.InsufficientCirclePermission,
            ApiErrorMapper.mapEdgeErrorBody(403, """{"error":{"code":"INSUFFICIENT_ROLE","message":"denied"}}"""),
        )
        assertEquals(
            AppError.AlreadyCircleMember,
            ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"ALREADY_MEMBER","message":"joined"}}"""),
        )
    }

    @Test
    fun mapEdgeErrorBody_mapsAllStage6RemoteAlarmCodesSafely() {
        val typedExpectations = listOf(
            "ALARM_PERMISSION_DENIED" to (403 to AppError.AlarmPermissionDenied),
            "CIRCLE_RELATIONSHIP_REQUIRED" to (403 to AppError.CircleRelationshipRequired),
            "DEVICE_REVOKED_OR_INVALID" to (403 to AppError.DeviceRevokedOrInvalid),
            "DEVICE_NOT_AUTHORIZED_FOR_ALARM" to (403 to AppError.DeviceNotAuthorizedForAlarm),
            "ALARM_NOT_FOUND" to (404 to AppError.AlarmNotFound),
            "QUIET_WINDOW_NOT_FOUND" to (404 to AppError.QuietWindowNotFound),
            "SLEEP_SHIELD_CONFLICT" to (409 to AppError.SleepShieldConflict),
            "IDEMPOTENCY_CONFLICT" to (409 to AppError.IdempotencyConflict),
            "RECIPIENT_DEVICE_UNAVAILABLE" to (409 to AppError.RecipientDeviceUnavailable),
            "CANCEL_LOCKED" to (409 to AppError.CancelLocked),
            "GRACE_WINDOW_ACTIVE" to (409 to AppError.GraceWindowActive),
            "ALARM_EXPIRED_FINAL" to (409 to AppError.AlarmExpiredFinal),
            "CONFIRMATION_REJECTED" to (409 to AppError.ConfirmationRejected),
            "INVALID_STATE_TRANSITION" to (409 to AppError.InvalidStateTransition),
            "ALARM_NOT_SCHEDULED" to (409 to AppError.AlarmNotScheduled),
            "QUIET_WINDOW_LIMIT_REACHED" to (409 to AppError.QuietWindowLimitReached),
            "ALARM_LEAD_TIME_TOO_SHORT" to (400 to AppError.AlarmLeadTimeTooShort),
            "RECURRING_NOT_SUPPORTED" to (400 to AppError.RecurringNotSupported),
            "EXACT_ALARM_REQUIRED" to (400 to AppError.ExactAlarmPermissionRequired),
        )
        for ((code, pair) in typedExpectations) {
            val (status, expected) = pair
            val mapped = ApiErrorMapper.mapEdgeErrorBody(
                status,
                """{"error":{"code":"$code","message":"raw SQL detail"}}""",
            )
            assertEquals("Code $code", expected, mapped)
            val userMsg = mapped.toUserMessage()
            assertTrue(userMsg.isNotBlank())
            assertFalse("Message must not leak raw server text", "raw SQL detail" in userMsg)
        }

        val validationCodes = listOf(
            "INVALID_REQUEST", "INVALID_LABEL", "INVALID_SCHEDULE_TIME", "INVALID_TIMEZONE",
            "INVALID_LIMIT", "INVALID_INTERVAL", "INVALID_HORIZON", "INVALID_CONFIRMATION_METHOD",
            "INVALID_FOLLOW_UP_DELAY", "INVALID_QUIET_WINDOW", "INVALID_QUIET_WINDOW_DAYS",
            "INVALID_QUIET_WINDOW_LABEL", "INVALID_PERMISSION_TARGET", "INVALID_FAILURE_REASON",
            "INVALID_EVENT_TYPE", "INVALID_UNCONFIRMED_REASON", "INVALID_TIMESTAMP", "TOO_MANY_ALARM_IDS",
        )
        for (code in validationCodes) {
            val mapped = ApiErrorMapper.mapEdgeErrorBody(
                400,
                """{"error":{"code":"$code","message":"secret_token=abc"}}""",
            )
            assertTrue("Expected Validation for $code", mapped is AppError.Validation)
            assertFalse("secret_token" in mapped.toUserMessage())
        }

        val unknown = ApiErrorMapper.mapEdgeErrorBody(
            500,
            """{"error":{"code":"DELIVERY_CLAIM_CONFLICT","message":"internal"}}""",
        )
        assertTrue(unknown is AppError.Unknown)
        assertFalse("DELIVERY_CLAIM_CONFLICT" in unknown.toUserMessage())
    }
}

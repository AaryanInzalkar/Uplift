package com.uplift.app.core.network

import com.uplift.app.domain.model.AppError
import com.uplift.app.features.auth.toUserMessage
import io.github.jan.supabase.exceptions.BadRequestRestException
import io.github.jan.supabase.exceptions.NotFoundRestException
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.exceptions.UnauthorizedRestException
import io.ktor.client.statement.HttpResponse
import io.mockk.every
import io.mockk.mockk
import io.ktor.http.HttpStatusCode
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
            "DEVICE_SESSION_BINDING_REQUIRED" to (403 to AppError.DeviceSessionBindingRequired),
            "DEVICE_NOT_AUTHORIZED_FOR_ALARM" to (403 to AppError.DeviceNotAuthorizedForAlarm),
            "FRESH_AUTH_REQUIRED" to (403 to AppError.FreshAuthRequired),
            "RE_ENROLLMENT_AUTH_INVALID" to (403 to AppError.ReEnrollmentAuthInvalid),
            "FCM_TOKEN_IN_USE" to (409 to AppError.FcmTokenInUse),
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

    @Test
    fun mapEdgeErrorBody_mapsStage6EnvelopeAndUserNotFoundCodes() {
        assertEquals(
            AppError.UserNotFound,
            ApiErrorMapper.mapEdgeErrorBody(404, """{"error":{"code":"USER_NOT_FOUND","message":"User not found."}}"""),
        )
        assertTrue(AppError.UserNotFound.toUserMessage().isNotBlank())

        for (code in listOf("INVALID_ACTION", "INVALID_JSON", "VALIDATION_ERROR", "UNSUPPORTED_MEDIA_TYPE", "PAYLOAD_TOO_LARGE")) {
            val mapped = ApiErrorMapper.mapEdgeErrorBody(
                400,
                """{"error":{"code":"$code","message":"internal_debug_info"}}""",
            )
            assertTrue("Expected Validation for $code", mapped is AppError.Validation)
            assertFalse("internal_debug_info" in mapped.toUserMessage())
        }

        val unavailable = ApiErrorMapper.mapEdgeErrorBody(
            503,
            """{"error":{"code":"SERVICE_UNAVAILABLE","message":"rate rpc down"}}""",
        )
        assertTrue(unavailable is AppError.Unknown)
        assertFalse("rate rpc down" in unavailable.toUserMessage())
    }

    @Test
    fun map_handlesThrownRestExceptionWithJsonInErrorOrDescription() {
        fun mockResponse(status: HttpStatusCode): HttpResponse =
            mockk(relaxed = true) { every { this@mockk.status } returns status }

        val deviceRevoked = UnauthorizedRestException(
            error = """{"error":{"code":"DEVICE_REVOKED_OR_INVALID","message":"secret SQL"}}""",
            response = mockResponse(HttpStatusCode.Forbidden),
        )
        assertEquals(AppError.DeviceRevokedOrInvalid, ApiErrorMapper.map(deviceRevoked))

        val sleepShieldConflict = UnauthorizedRestException(
            error = """{"error":{"code":"SLEEP_SHIELD_CONFLICT","message":"quiet window 22:00"}}""",
            response = mockResponse(HttpStatusCode.Conflict),
        )
        assertEquals(AppError.SleepShieldConflict, ApiErrorMapper.map(sleepShieldConflict))
        assertFalse("quiet window" in ApiErrorMapper.map(sleepShieldConflict).toUserMessage())

        val cancelLocked = UnauthorizedRestException(
            error = """{"error":{"code":"CANCEL_LOCKED","message":"too late"}}""",
            response = mockResponse(HttpStatusCode.Conflict),
        )
        assertEquals(AppError.CancelLocked, ApiErrorMapper.map(cancelLocked))

        val alarmNotFound = NotFoundRestException(
            error = """{"error":{"code":"ALARM_NOT_FOUND","message":"not found"}}""",
            response = mockResponse(HttpStatusCode.NotFound),
        )
        assertEquals(AppError.AlarmNotFound, ApiErrorMapper.map(alarmNotFound))

        val userNotFound = NotFoundRestException(
            error = """{"error":{"code":"USER_NOT_FOUND","message":"missing"}}""",
            response = mockResponse(HttpStatusCode.NotFound),
        )
        assertEquals(AppError.UserNotFound, ApiErrorMapper.map(userNotFound))

        val invalidAction = BadRequestRestException(
            error = """{"error":{"code":"INVALID_ACTION","message":"bad action"}}""",
            response = mockResponse(HttpStatusCode.BadRequest),
        )
        assertTrue(ApiErrorMapper.map(invalidAction) is AppError.Validation)

        val rateLimited = UnauthorizedRestException(
            error = """{"error":{"code":"RATE_LIMITED","message":"slow down"}}""",
            response = mockResponse(HttpStatusCode.TooManyRequests),
        )
        assertEquals(AppError.RateLimited, ApiErrorMapper.map(rateLimited))

        val descriptionFallback = RestException(
            error = "Error",
            description = """{"error":{"code":"INVALID_JSON","message":"bad json"}}""",
            response = mockResponse(HttpStatusCode.BadRequest),
        )
        assertTrue(ApiErrorMapper.map(descriptionFallback) is AppError.Validation)

        val usernameConflict = RestException(
            error = "Conflict",
            description = """{"code":"23505","message":"duplicate key value violates unique constraint profiles_username_lower_unique"}""",
            response = mockResponse(HttpStatusCode.Conflict),
        )
        assertEquals(AppError.UsernameTaken, ApiErrorMapper.map(usernameConflict))
    }

    @Test
    fun mapEdgeErrorBody_rejectsNullNonStringBlankAndMalformedCodesSafely() {
        val badBodies = listOf(
            """{"error":{"code":null,"message":"secret"}}""",
            """{"error":{"code":404,"message":"secret"}}""",
            """{"error":{"code":true,"message":"secret"}}""",
            """{"error":{"code":{},"message":"secret"}}""",
            """{"error":{"code":[],"message":"secret"}}""",
            """{"error":{"code":"   ","message":"secret"}}""",
            """{"error":{"message":"secret"}}""",
            """{"error":"boom"}""",
            """[]""",
            """{not-json""",
        )
        for (body in badBodies) {
            val mapped = ApiErrorMapper.mapEdgeErrorBody(500, body)
            assertTrue("Expected Unknown for body=$body, got=$mapped", mapped is AppError.Unknown)
            assertFalse("secret" in mapped.toUserMessage())
        }

        // JsonNull in description must NOT short-circuit before reading a real code from error.error.
        val response = mockk<HttpResponse>(relaxed = true) {
            every { status } returns HttpStatusCode.Forbidden
        }
        val nullDescRealError = RestException(
            error = """{"error":{"code":"DEVICE_REVOKED_OR_INVALID","message":"denied"}}""",
            description = """{"error":{"code":null,"message":"placeholder"}}""",
            response = response,
        )
        assertEquals(AppError.DeviceRevokedOrInvalid, ApiErrorMapper.map(nullDescRealError))

        // Non-string code in description with 404 must NOT turn into literal "null" or leak secrets.
        val notFoundResponse = mockk<HttpResponse>(relaxed = true) {
            every { status } returns HttpStatusCode.NotFound
        }
        val numericCode404 = RestException(
            error = """{"error":{"code":12345,"message":"internal detail"}}""",
            description = null,
            response = notFoundResponse,
        )
        val mapped404 = ApiErrorMapper.map(numericCode404)
        assertTrue(mapped404 is AppError.Unknown)
        assertFalse("internal detail" in mapped404.toUserMessage())
    }
}

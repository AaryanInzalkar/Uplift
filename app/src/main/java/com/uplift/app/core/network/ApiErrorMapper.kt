package com.uplift.app.core.network

import com.uplift.app.domain.model.AppError
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Translates network, Supabase Auth, PostgREST, and Edge Function errors into safe
 * [AppError] instances without ever exposing SQL errors, stack traces, or tokens.
 */
object ApiErrorMapper {

    private val json = Json { ignoreUnknownKeys = true }

    fun map(throwable: Throwable): AppError {
        if (throwable is IllegalStateException && throwable.message == NOT_CONFIGURED_MESSAGE) {
            return AppError.NotConfigured
        }

        return when (throwable) {
            is TimeoutCancellationException, is SocketTimeoutException -> AppError.Timeout
            is UnknownHostException -> AppError.NetworkUnavailable
            is AuthRestException -> mapAuthError(throwable)
            is HttpRequestException -> AppError.NetworkUnavailable
            is RestException -> mapRestError(throwable)
            is IOException -> AppError.NetworkUnavailable
            else -> AppError.Unknown()
        }
    }

    fun mapEdgeErrorBody(statusCode: Int, rawBody: String?): AppError {
        val code = rawBody?.let(::extractErrorCode)
        return when (code) {
            "UNAUTHORIZED" -> AppError.Unauthorized
            "RATE_LIMITED" -> AppError.RateLimited
            "INVALID_USERNAME" -> AppError.InvalidUsername
            "INVALID_IMAGE_FORMAT" -> AppError.InvalidImageFormat
            "FILE_TOO_LARGE" -> AppError.FileTooLarge
            "CIRCLE_UNAVAILABLE", "MEMBER_NOT_FOUND" -> AppError.CircleUnavailable
            "CIRCLE_CONFLICT" -> AppError.CircleConflict
            "INSUFFICIENT_ROLE" -> AppError.InsufficientCirclePermission
            "INVITE_INVALID" -> AppError.InviteInvalid
            "INVITE_EXPIRED" -> AppError.InviteExpired
            "INVITE_EXHAUSTED" -> AppError.InviteExhausted
            "ALREADY_MEMBER" -> AppError.AlreadyCircleMember
            "OWNER_TRANSFER_REQUIRED" -> AppError.OwnerTransferRequired
            "SOLE_OWNER_MUST_DELETE" -> AppError.SoleOwnerMustDelete
            "CIRCLE_LIMIT_REACHED" -> AppError.CircleLimitReached
            "MEMBER_LIMIT_REACHED" -> AppError.MemberLimitReached
            "ACTIVE_INVITE_LIMIT_REACHED" -> AppError.ActiveInviteLimitReached
            // Stage 6: Remote Alarms & Sleep Shield
            "ALARM_PERMISSION_DENIED" -> AppError.AlarmPermissionDenied
            "CIRCLE_RELATIONSHIP_REQUIRED" -> AppError.CircleRelationshipRequired
            "DEVICE_REVOKED_OR_INVALID" -> AppError.DeviceRevokedOrInvalid
            "DEVICE_SESSION_BINDING_REQUIRED" -> AppError.DeviceSessionBindingRequired
            "DEVICE_NOT_AUTHORIZED_FOR_ALARM" -> AppError.DeviceNotAuthorizedForAlarm
            "FRESH_AUTH_REQUIRED" -> AppError.FreshAuthRequired
            "RE_ENROLLMENT_AUTH_INVALID" -> AppError.ReEnrollmentAuthInvalid
            "FCM_TOKEN_IN_USE" -> AppError.FcmTokenInUse
            "ALARM_NOT_FOUND" -> AppError.AlarmNotFound
            "QUIET_WINDOW_NOT_FOUND" -> AppError.QuietWindowNotFound
            "SLEEP_SHIELD_CONFLICT" -> AppError.SleepShieldConflict
            "IDEMPOTENCY_CONFLICT" -> AppError.IdempotencyConflict
            "RECIPIENT_DEVICE_UNAVAILABLE" -> AppError.RecipientDeviceUnavailable
            "CANCEL_LOCKED" -> AppError.CancelLocked
            "GRACE_WINDOW_ACTIVE" -> AppError.GraceWindowActive
            "ALARM_EXPIRED_FINAL" -> AppError.AlarmExpiredFinal
            "CONFIRMATION_REJECTED" -> AppError.ConfirmationRejected
            "INVALID_STATE_TRANSITION" -> AppError.InvalidStateTransition
            "ALARM_NOT_SCHEDULED" -> AppError.AlarmNotScheduled
            "QUIET_WINDOW_LIMIT_REACHED" -> AppError.QuietWindowLimitReached
            "ALARM_LEAD_TIME_TOO_SHORT" -> AppError.AlarmLeadTimeTooShort
            "RECURRING_NOT_SUPPORTED" -> AppError.RecurringNotSupported
            "EXACT_ALARM_REQUIRED" -> AppError.ExactAlarmPermissionRequired
            "INVALID_REQUEST" -> AppError.Validation("The request is invalid.")
            "INVALID_LABEL" -> AppError.Validation("Alarm label must be 100 characters or fewer.")
            "INVALID_SCHEDULE_TIME" -> AppError.Validation("A valid scheduled time is required.")
            "INVALID_TIMEZONE" -> AppError.Validation("A valid IANA timezone identifier is required.")
            "INVALID_LIMIT" -> AppError.Validation("The requested limit value is out of range.")
            "INVALID_INTERVAL" -> AppError.Validation("The requested interval value is out of range.")
            "INVALID_HORIZON" -> AppError.Validation("The requested scheduling horizon is out of range.")
            "INVALID_CONFIRMATION_METHOD" -> AppError.Validation("Unsupported wake-up confirmation method.")
            "INVALID_FOLLOW_UP_DELAY" -> AppError.Validation("Follow-up delay must be between 1 and 60 minutes.")
            "INVALID_QUIET_WINDOW" -> AppError.Validation("Quiet window start and end times must differ.")
            "INVALID_QUIET_WINDOW_DAYS" -> AppError.Validation("Select at least one valid day of the week.")
            "INVALID_QUIET_WINDOW_LABEL" -> AppError.Validation("Quiet window label must be 60 characters or fewer.")
            "INVALID_PERMISSION_TARGET" -> AppError.Validation("Choose another valid user.")
            "INVALID_FAILURE_REASON" -> AppError.Validation("Unsupported scheduling failure reason.")
            "INVALID_EVENT_TYPE" -> AppError.Validation("Unsupported alarm event type.")
            "INVALID_UNCONFIRMED_REASON" -> AppError.Validation("Unsupported unconfirmed reason.")
            "INVALID_TIMESTAMP" -> AppError.Validation("The provided timestamp is outside the valid range.")
            "TOO_MANY_ALARM_IDS" -> AppError.Validation("Too many alarm IDs provided in a single reconciliation request.")
            "USER_NOT_FOUND" -> AppError.UserNotFound
            "INVALID_ACTION", "INVALID_JSON", "VALIDATION_ERROR" -> AppError.Validation("The request is invalid.")
            "UNSUPPORTED_MEDIA_TYPE" -> AppError.Validation("Unsupported request format.")
            "PAYLOAD_TOO_LARGE" -> AppError.Validation("The request payload is too large.")
            "SERVICE_UNAVAILABLE" -> AppError.Unknown("Service is temporarily unavailable. Please try again.")
            else -> when (statusCode) {
                401 -> AppError.Unauthorized
                403 -> AppError.InsufficientCirclePermission
                404 -> AppError.CircleUnavailable
                413 -> AppError.FileTooLarge
                429 -> AppError.RateLimited
                else -> AppError.Unknown()
            }
        }
    }

    private fun mapAuthError(error: AuthRestException): AppError {
        val msg = error.errorDescription.lowercase()
        val code = error.errorCode?.name?.lowercase().orEmpty()
        return when {
            error.statusCode == 429 || "rate limit" in msg || "too many" in msg ->
                AppError.RateLimited
            "email not confirmed" in msg || "email_not_confirmed" in code ->
                AppError.EmailNotVerified
            "invalid login credentials" in msg || "invalid_credentials" in code ->
                AppError.InvalidCredentials
            "already registered" in msg || "already exists" in msg || "user_already_exists" in code ->
                AppError.EmailAlreadyInUse
            "weak password" in msg || "password" in msg && "characters" in msg ->
                AppError.WeakPassword
            "jwt expired" in msg || "refresh_token_not_found" in code || "session_not_found" in code ->
                AppError.SessionExpired
            "invalid" in msg && ("code" in msg || "verifier" in msg || "expired" in msg) ->
                AppError.DeepLinkInvalidOrExpired
            else -> AppError.Unknown()
        }
    }

    private fun mapRestError(error: RestException): AppError {
        val raw = (error.message.orEmpty() + " " + error.description.orEmpty() + " " + error.error).lowercase()
        if (("23505" in raw && "username" in raw) || "profiles_username_lower_unique" in raw) {
            return AppError.UsernameTaken
        }
        val rawBody = listOfNotNull(error.description, error.error)
            .firstOrNull { extractErrorCode(it) != null }
        if (rawBody != null) {
            return mapEdgeErrorBody(error.statusCode, rawBody)
        }
        return when (error.statusCode) {
            401 -> AppError.Unauthorized
            403 -> AppError.InsufficientCirclePermission
            413 -> AppError.FileTooLarge
            429 -> AppError.RateLimited
            else -> AppError.Unknown()
        }
    }

    private fun extractErrorCode(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(raw) as? JsonObject ?: return null
            val errorObj = root["error"] as? JsonObject ?: return null
            val codePrimitive = errorObj["code"] as? JsonPrimitive ?: return null
            if (!codePrimitive.isString) return null
            codePrimitive.content.trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    const val NOT_CONFIGURED_MESSAGE = "SUPABASE_NOT_CONFIGURED"
}

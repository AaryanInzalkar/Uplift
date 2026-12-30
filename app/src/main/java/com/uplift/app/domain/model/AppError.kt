package com.uplift.app.domain.model

/**
 * Safe, user-presentable error categories mapped from network, auth, database,
 * and Edge Function failures. Never carries raw SQL, stack traces, or tokens.
 */
sealed interface AppError {
    data object NotConfigured : AppError
    data object NetworkUnavailable : AppError
    data object Timeout : AppError
    data object InvalidCredentials : AppError
    data object EmailNotVerified : AppError
    data object EmailAlreadyInUse : AppError
    data object WeakPassword : AppError
    data object UsernameTaken : AppError
    data object InvalidUsername : AppError
    data object InvalidImageFormat : AppError
    data object FileTooLarge : AppError
    data object RateLimited : AppError
    data object SessionExpired : AppError
    data object Unauthorized : AppError
    data object DeepLinkInvalidOrExpired : AppError
    // Stage 4: Circles
    data object CircleUnavailable : AppError
    data object CircleConflict : AppError
    data object InsufficientCirclePermission : AppError
    data object InviteInvalid : AppError
    data object InviteExpired : AppError
    data object InviteExhausted : AppError
    data object AlreadyCircleMember : AppError
    data object OwnerTransferRequired : AppError
    data object SoleOwnerMustDelete : AppError
    data object CircleLimitReached : AppError
    data object MemberLimitReached : AppError
    data object ActiveInviteLimitReached : AppError
    // Stage 5: Local Alarms
    data object AlarmNotFound : AppError
    data object AlarmLimitReached : AppError
    data object ExactAlarmPermissionRequired : AppError
    data object AlarmSchedulingFailed : AppError
    data object ConfirmationWindowClosed : AppError
    // Stage 6: Remote Alarms & Sleep Shield
    data object AlarmPermissionDenied : AppError
    data object CircleRelationshipRequired : AppError
    data object DeviceRevokedOrInvalid : AppError
    data object DeviceSessionBindingRequired : AppError
    data object DeviceNotAuthorizedForAlarm : AppError
    data object FreshAuthRequired : AppError
    data object ReEnrollmentAuthInvalid : AppError
    data object FcmTokenInUse : AppError
    data object SleepShieldConflict : AppError
    data object IdempotencyConflict : AppError
    data object RecipientDeviceUnavailable : AppError
    data object CancelLocked : AppError
    data object GraceWindowActive : AppError
    data object AlarmExpiredFinal : AppError
    data object ConfirmationRejected : AppError
    data object InvalidStateTransition : AppError
    data object AlarmNotScheduled : AppError
    data object QuietWindowNotFound : AppError
    data object QuietWindowLimitReached : AppError
    data object AlarmLeadTimeTooShort : AppError
    data object RecurringNotSupported : AppError
    data object UserNotFound : AppError
    data class Validation(val message: String) : AppError
    data class Unknown(val message: String = "Something went wrong. Please try again.") : AppError
}

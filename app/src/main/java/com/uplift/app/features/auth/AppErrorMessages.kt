package com.uplift.app.features.auth

import com.uplift.app.domain.model.AppError

/**
 * Converts safe [AppError] values into plain, supportive user-facing copy.
 * Never reveals internal SQL details, tokens, or whether an account exists during reset.
 */
fun AppError.toUserMessage(): String = when (this) {
    AppError.NotConfigured ->
        "Local backend is not configured yet. Add SUPABASE_URL and SUPABASE_PUBLISHABLE_KEY to local.properties."
    AppError.NetworkUnavailable ->
        "Couldn't connect. Check your connection and try again."
    AppError.Timeout ->
        "The request timed out. Please try again."
    AppError.InvalidCredentials ->
        "Email or password is incorrect."
    AppError.EmailNotVerified ->
        "Please verify your email address before logging in."
    AppError.EmailAlreadyInUse ->
        "An account with this email may already exist. Try logging in."
    AppError.WeakPassword ->
        "Password must be at least 8 characters long."
    AppError.UsernameTaken ->
        "That username is already taken. Try another one."
    AppError.InvalidUsername ->
        "Username must be 3–30 characters using letters, numbers, or underscores."
    AppError.InvalidImageFormat ->
        "Please choose a valid JPEG, PNG, or WebP image."
    AppError.FileTooLarge ->
        "Please choose an image that is 5 MB or smaller."
    AppError.RateLimited ->
        "Too many attempts. Please wait a moment and try again."
    AppError.SessionExpired ->
        "Your session expired. Please log in again."
    AppError.Unauthorized ->
        "Please log in to continue."
    AppError.DeepLinkInvalidOrExpired ->
        "This link is invalid or has expired. Request a new one to continue."
    AppError.CircleUnavailable ->
        "This Circle is no longer available."
    AppError.CircleConflict ->
        "This Circle was updated by someone else. Reload and try again."
    AppError.InsufficientCirclePermission ->
        "You don't have permission for this action."
    AppError.InviteInvalid ->
        "This invite link or code is invalid."
    AppError.InviteExpired ->
        "This invite link has expired. Ask an admin for a new one."
    AppError.InviteExhausted ->
        "This invite link has reached its usage limit."
    AppError.AlreadyCircleMember ->
        "You're already a member of this Circle."
    AppError.OwnerTransferRequired ->
        "Transfer ownership to another member before leaving this Circle."
    AppError.SoleOwnerMustDelete ->
        "You're the only member left. Delete the Circle instead of leaving."
    AppError.CircleLimitReached ->
        "You've reached the maximum number of Circles."
    AppError.MemberLimitReached ->
        "This Circle is currently full."
    AppError.ActiveInviteLimitReached ->
        "This Circle already has the maximum number of active invites. Revoke one first."
    AppError.AlarmNotFound ->
        "This alarm is no longer available."
    AppError.AlarmLimitReached ->
        "You've reached the maximum number of local alarms on this device."
    AppError.ExactAlarmPermissionRequired ->
        "Exact alarm access is turned off. Open Settings to allow exact timing, or choose approximate timing."
    AppError.AlarmSchedulingFailed ->
        "Couldn't schedule this alarm on your device. Please try again."
    AppError.ConfirmationWindowClosed ->
        "The confirmation window for this alarm has closed."
    is AppError.Validation -> message
    is AppError.Unknown -> message
}

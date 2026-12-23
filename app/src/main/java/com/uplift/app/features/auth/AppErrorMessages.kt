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
    is AppError.Validation -> message
    is AppError.Unknown -> message
}

package com.uplift.app.domain.model

/**
 * Outcome emitted by [com.uplift.app.core.network.AuthDeepLinkHandler] after safely
 * inspecting and exchanging an incoming `uplift://auth-callback` PKCE deep link.
 */
sealed interface AuthDeepLinkResult {
    data object EmailVerified : AuthDeepLinkResult
    data object PasswordRecoveryReady : AuthDeepLinkResult
    data class Error(val error: AppError) : AuthDeepLinkResult
}

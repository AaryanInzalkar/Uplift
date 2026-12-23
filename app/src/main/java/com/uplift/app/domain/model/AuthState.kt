package com.uplift.app.domain.model

sealed interface AuthState {
    data object Initializing : AuthState
    data object Unauthenticated : AuthState
    data class Authenticated(val userId: String, val email: String?) : AuthState
    data object BlockedByCleanup : AuthState
}

sealed interface AppResult<out T> {
    data class Success<T>(val data: T) : AppResult<T>
    data class Failure(val error: AppError) : AppResult<Nothing>
}

enum class SignUpOutcome {
    EmailVerificationRequired,
    SessionActive,
}

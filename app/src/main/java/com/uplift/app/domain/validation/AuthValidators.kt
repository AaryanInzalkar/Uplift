package com.uplift.app.domain.validation

import com.uplift.app.core.config.AppConfig

/**
 * Pure Kotlin validation rules for authentication forms.
 * Note: email inputs are trimmed; password inputs are NEVER silently trimmed
 * (`docs/APP_FLOW.md` S-003).
 */
object AuthValidators {

    private val EMAIL_REGEX = Regex(
        "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$",
    )

    fun normalizeEmail(raw: String): String = raw.trim()

    fun validateEmail(raw: String): String? {
        val email = normalizeEmail(raw)
        return when {
            email.isEmpty() -> "Email is required."
            !EMAIL_REGEX.matches(email) -> "Enter a valid email address."
            else -> null
        }
    }

    fun validateLoginPassword(raw: String): String? =
        if (raw.isEmpty()) "Password is required." else null

    fun validateNewPassword(raw: String, config: AppConfig = AppConfig()): String? = when {
        raw.isEmpty() -> "Password is required."
        raw.length < config.minPasswordLength ->
            "Password must be at least ${config.minPasswordLength} characters."
        else -> null
    }

    fun validateConfirmPassword(password: String, confirmPassword: String): String? = when {
        confirmPassword.isEmpty() -> "Please confirm your password."
        password != confirmPassword -> "Passwords do not match."
        else -> null
    }

    fun maskEmail(raw: String): String {
        val email = normalizeEmail(raw)
        val atIndex = email.indexOf('@')
        if (atIndex <= 1) return email
        val local = email.substring(0, atIndex)
        val domain = email.substring(atIndex)
        val visiblePrefix = local.take(2)
        return "$visiblePrefix***$domain"
    }
}

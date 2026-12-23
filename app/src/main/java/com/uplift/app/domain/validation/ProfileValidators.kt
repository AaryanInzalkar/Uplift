package com.uplift.app.domain.validation

import com.uplift.app.core.config.AppConfig

/**
 * Pure Kotlin validation rules for Profile Setup (S-007) and Edit Profile (S-081).
 * Mirrored by PostgreSQL CHECK constraints in Migration 001.
 */
object ProfileValidators {

    private val USERNAME_REGEX = Regex("^[a-zA-Z0-9_]+$")

    fun normalizeUsername(raw: String): String = raw.trim().lowercase()

    fun validateDisplayName(raw: String, config: AppConfig = AppConfig()): String? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> "Display name is required."
            trimmed.length > config.maxDisplayNameLength ->
                "Display name must be ${config.maxDisplayNameLength} characters or fewer."
            else -> null
        }
    }

    fun validateUsername(raw: String, config: AppConfig = AppConfig()): String? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> "Username is required."
            trimmed.length < config.minUsernameLength ->
                "Username must be at least ${config.minUsernameLength} characters."
            trimmed.length > config.maxUsernameLength ->
                "Username must be ${config.maxUsernameLength} characters or fewer."
            !USERNAME_REGEX.matches(trimmed) ->
                "Use only letters, numbers, and underscores."
            else -> null
        }
    }

    fun validateBio(raw: String, config: AppConfig = AppConfig()): String? =
        if (raw.length > config.maxBioLength) {
            "Bio must be ${config.maxBioLength} characters or fewer."
        } else {
            null
        }
}

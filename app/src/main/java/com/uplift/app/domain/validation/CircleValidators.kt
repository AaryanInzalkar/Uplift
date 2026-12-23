package com.uplift.app.domain.validation

import com.uplift.app.core.config.AppConfig

/**
 * Pure Kotlin validation rules for Circle names, descriptions, and invitation links/tokens.
 * Authoritative validation always runs server-side in PostgreSQL & Edge Functions.
 */
object CircleValidators {

    private val INVITE_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{16,64}$")

    fun validateName(name: String, config: AppConfig = AppConfig()): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Enter a Circle name."
            trimmed.length < config.minCircleNameLength ->
                "Circle name must be at least ${config.minCircleNameLength} characters."
            trimmed.length > config.maxCircleNameLength ->
                "Circle name must be ${config.maxCircleNameLength} characters or fewer."
            else -> null
        }
    }

    fun validateDescription(description: String?, config: AppConfig = AppConfig()): String? {
        if (description.isNullOrEmpty()) return null
        return if (description.length > config.maxCircleDescriptionLength) {
            "Description must be ${config.maxCircleDescriptionLength} characters or fewer."
        } else {
            null
        }
    }

    /**
     * Extracts a valid raw invite token from:
     * - a plain token (`AbCdEf1234567890_-xy`)
     * - a custom-scheme deep link (`uplift://circles/join?token=...`)
     * - a future HTTPS App Link (`https://uplift.app/join?token=...`)
     *
     * Returns null when the input is blank, malformed, or outside allowed token rules.
     */
    fun extractInviteToken(rawInput: String?): String? {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        if (INVITE_TOKEN_REGEX.matches(trimmed)) {
            return trimmed
        }

        // Parse query parameter without requiring android.net.Uri (keeps JVM unit tests pure).
        val queryStart = trimmed.indexOf('?')
        if (queryStart >= 0 && queryStart < trimmed.length - 1) {
            val isSupportedScheme = trimmed.startsWith("uplift://circles/join", ignoreCase = true) ||
                trimmed.startsWith("https://uplift.app/join", ignoreCase = true)
            if (!isSupportedScheme) return null

            val fragmentStripped = trimmed.substring(queryStart + 1).substringBefore('#')
            val tokenParam = fragmentStripped
                .split('&')
                .mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
                }
                .firstOrNull { (k, _) -> k.equals("token", ignoreCase = true) }
                ?.second
                ?.trim()

            if (tokenParam != null && INVITE_TOKEN_REGEX.matches(tokenParam)) {
                return tokenParam
            }
        }

        return null
    }
}

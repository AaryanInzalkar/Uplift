package com.uplift.app.domain.model

data class UserProfile(
    val id: String,
    val username: String,
    val displayName: String,
    val bio: String? = null,
    val avatarPath: String? = null,
    val avatarSignedUrl: String? = null,
    val onboardingCompletedAt: String? = null,
) {
    val isOnboardingComplete: Boolean
        get() = !onboardingCompletedAt.isNullOrBlank()

    /**
     * `handle_new_user()` seeds temporary usernames matching `user_<16-hex>`.
     */
    val hasTemporaryUsername: Boolean
        get() = TEMP_USERNAME_REGEX.matches(username)

    companion object {
        private val TEMP_USERNAME_REGEX = Regex("^user_[0-9a-f]{16}$")
    }
}

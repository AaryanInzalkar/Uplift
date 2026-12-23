package com.uplift.app.core.config

/**
 * Centralized, typed application configuration for adjustable product limits.
 *
 * IMPORTANT:
 * - These values are PROVISIONAL development defaults, not final product decisions.
 * - Server-side enforcement (Supabase Edge Functions & PostgreSQL constraints) is the
 *   authoritative source of truth. Mirror any change here in backend configuration:
 *   - Sleep Shield defaults: `public.remote_alarm_settings` & `request-remote-alarm`
 *   - Expiry & lead time rules: `request-remote-alarm` & `process-scheduled-jobs`
 *   - Wake-up confirmation window: `confirm-wakeup`
 *   - Media upload limits: `celebration-media` bucket policy & upload validator
 *   - Shared task comments: `public.task_comments` (enabled in v1, text-only)
 */
data class AppConfig(
    /** Maximum incoming remote alarms per recipient per day. Server: `remote_alarm_settings.daily_limit`. */
    val defaultMaxIncomingRemoteAlarmsPerDay: Int = 3,

    /** Minimum interval between remote alarms (minutes). Server: `remote_alarm_settings.minimum_interval_minutes`. */
    val defaultMinRemoteAlarmIntervalMinutes: Int = 30,

    /** Maximum scheduling horizon ahead of current time (days). Server: `remote_alarm_settings.max_days_ahead`. */
    val defaultMaxSchedulingHorizonDays: Int = 7,

    /** Minimum lead time before a remote alarm may be scheduled (minutes). Server: `request-remote-alarm`. */
    val minRemoteAlarmLeadTimeMinutes: Int = 5,

    /** Standard-horizon lead-time threshold (minutes). Server: `request-remote-alarm`. */
    val standardExpiryLeadTimeThresholdMinutes: Int = 45,

    /** Standard-horizon request expiry buffer before scheduled_at (minutes). Server: `request-remote-alarm`. */
    val standardExpiryBufferBeforeAlarmMinutes: Int = 30,

    /** Maximum lifetime of a pending standard-horizon remote alarm request (hours). Server: `request-remote-alarm`. */
    val standardExpiryMaxLifetimeHours: Long = 24L,

    /** Maximum lifetime of a short-horizon (< 45 min) remote alarm request (minutes). Server: `request-remote-alarm`. */
    val shortHorizonExpiryMaxLifetimeMinutes: Long = 15L,

    /** Final safety buffer before scheduled_at after which requests expire (minutes). Server: `request-remote-alarm`. */
    val minSchedulingSafetyBufferMinutes: Long = 2L,

    /** Window after alarm trigger/stop during which wake-up confirmation is accepted (minutes). Server: `confirm-wakeup`. */
    val wakeUpConfirmationWindowMinutes: Int = 15,

    /** Maximum celebration media upload size (bytes). Server: `celebration-media` storage limit (15 MB). */
    val maxCelebrationMediaUploadBytes: Long = 15L * 1024L * 1024L,

    /** Maximum celebration video duration (seconds). Server: media validator. */
    val maxCelebrationVideoDurationSeconds: Int = 15,

    /** Feature toggle: basic text-only comments on shared tasks (attachments deferred). Server: `task_comments`. */
    val sharedTaskTextCommentsEnabled: Boolean = true,

    // --- Stage 3: Auth, Profile & Avatar Validation Limits ---

    /** Minimum password length. Server: `supabase/config.toml` (`minimum_password_length = 8`). */
    val minPasswordLength: Int = 8,

    /** Minimum username length. Server: `profiles_username_format_chk` & `check-username`. */
    val minUsernameLength: Int = 3,

    /** Maximum username length. Server: `profiles_username_format_chk` & `check-username`. */
    val maxUsernameLength: Int = 30,

    /** Maximum display name length. Server: `profiles_display_name_length_chk`. */
    val maxDisplayNameLength: Int = 60,

    /** Maximum profile bio length. Server: `profiles_bio_length_chk`. */
    val maxBioLength: Int = 160,

    /** Maximum avatar image upload size (bytes). Server: `profile-avatars` bucket & `upload-avatar` (5 MB). */
    val maxAvatarUploadBytes: Long = 5L * 1024L * 1024L,

    /** Allowed avatar MIME types. Server: `profile-avatars` bucket & magic-byte validator. */
    val allowedAvatarMimeTypes: Set<String> = setOf("image/jpeg", "image/png", "image/webp"),

    /** Deep-link scheme for PKCE email verification & password recovery. */
    val authRedirectScheme: String = "uplift",

    /** Deep-link host for PKCE email verification & password recovery. */
    val authRedirectHost: String = "auth-callback",

    /** Cooldown between resend-verification requests (seconds). */
    val verificationResendCooldownSeconds: Int = 60,

    /** Public Terms of Service URL placeholder (HTTPS). */
    val termsOfServiceUrl: String = "https://uplift.app/terms",

    /** Public Privacy Policy URL placeholder (HTTPS). */
    val privacyPolicyUrl: String = "https://uplift.app/privacy",
) {
    val authRedirectBaseUrl: String
        get() = "$authRedirectScheme://$authRedirectHost"

    init {
        require(defaultMaxIncomingRemoteAlarmsPerDay >= 0)
        require(defaultMinRemoteAlarmIntervalMinutes >= 0)
        require(defaultMaxSchedulingHorizonDays > 0)
        require(minRemoteAlarmLeadTimeMinutes > minSchedulingSafetyBufferMinutes)
        require(standardExpiryLeadTimeThresholdMinutes > minRemoteAlarmLeadTimeMinutes)
        require(standardExpiryBufferBeforeAlarmMinutes >= minSchedulingSafetyBufferMinutes)
        require(standardExpiryMaxLifetimeHours > 0)
        require(shortHorizonExpiryMaxLifetimeMinutes > 0)
        require(minSchedulingSafetyBufferMinutes > 0)
        require(wakeUpConfirmationWindowMinutes > 0)
        require(maxCelebrationMediaUploadBytes > 0)
        require(maxCelebrationVideoDurationSeconds > 0)
        require(minPasswordLength >= 8)
        require(minUsernameLength in 1..maxUsernameLength)
        require(maxDisplayNameLength > 0)
        require(maxBioLength >= 0)
        require(maxAvatarUploadBytes > 0)
        require(allowedAvatarMimeTypes.isNotEmpty())
        require(verificationResendCooldownSeconds > 0)
    }
}

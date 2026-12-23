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

    // --- Stage 4: Circles, Membership, Invites & Image Limits (provisional defaults) ---

    /** Minimum trimmed Circle name length. Server: `circles_name_length_chk`. */
    val minCircleNameLength: Int = 2,

    /** Maximum trimmed Circle name length. Server: `circles_name_length_chk`. */
    val maxCircleNameLength: Int = 60,

    /** Maximum Circle description length. Server: `circles_description_length_chk`. */
    val maxCircleDescriptionLength: Int = 240,

    /** Maximum Circle memberships per user. Server: `create_circle_tx` & `redeem_circle_invite_tx`. */
    val maxCirclesPerUser: Int = 20,

    /** Maximum owned Circles per user. Server: `create_circle_tx`. */
    val maxOwnedCirclesPerUser: Int = 10,

    /** Maximum members per Circle. Server: `redeem_circle_invite_tx`. */
    val maxMembersPerCircle: Int = 25,

    /** Maximum active invite links per Circle. Server: `create_circle_invite_tx`. */
    val maxActiveInvitesPerCircle: Int = 5,

    /** Default invite expiry duration (days). */
    val defaultInviteExpiryDays: Int = 7,

    /** Allowed invite expiry presets (days). Server: `circle-invites`. */
    val inviteExpiryPresetDays: List<Int> = listOf(1, 7, 30),

    /** Default invite max uses. */
    val defaultInviteMaxUses: Int = 10,

    /** Allowed invite max-uses presets. Server: `circle-invites`. */
    val inviteMaxUsesPresets: List<Int> = listOf(1, 5, 10, 25),

    /** Maximum Circle image upload size (bytes). Server: `circle-images` bucket & `upload-circle-image` (5 MB). */
    val maxCircleImageUploadBytes: Long = 5L * 1024L * 1024L,

    /** Short-lived TTL for encrypted pending unauthenticated invite deep links (minutes). */
    val pendingInviteDeepLinkTtlMinutes: Long = 30L,

    /** Custom-scheme host for Circle invite deep links (`uplift://circles/join?token=...`). */
    val circleInviteHost: String = "circles",

    /** Custom-scheme path for Circle invite deep links. */
    val circleInvitePath: String = "/join",

    // --- Stage 5: Local Alarm Engine (provisional defaults) ---

    /** Default snooze duration (minutes). */
    val defaultSnoozeDurationMinutes: Int = 10,

    /** Allowed snooze duration presets (minutes). */
    val snoozeDurationPresetMinutes: List<Int> = listOf(5, 10, 15),

    /** Maximum consecutive snoozes per wake cycle before Snooze is disabled. */
    val defaultMaxSnoozeCount: Int = 3,

    /** Default recipient-controlled follow-up delay (minutes). */
    val defaultFollowUpDelayMinutes: Int = 10,

    /** Allowed follow-up delay presets (minutes). */
    val followUpDelayPresetMinutes: List<Int> = listOf(5, 10, 15, 30),

    /** Persisted maximum ringing duration before automatic silence (minutes). */
    val maxAlarmRingDurationMinutes: Int = 15,

    /** Ringing volume ratio while solving the S-028 maths challenge (~35%). */
    val mathsChallengeVolumeDuckRatio: Float = 0.35f,

    /** Maximum stored local alarms per user account on this device. */
    val maxLocalAlarmsPerUser: Int = 50,

    /** Maximum optional alarm label length (characters). */
    val maxAlarmLabelLength: Int = 80,

    /** Grace window (minutes) for treating a slightly past one-shot alarm as due vs. missed after clock/reboot. */
    val clockJumpGraceWindowMinutes: Int = 2,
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
        require(minCircleNameLength in 1..maxCircleNameLength)
        require(maxCircleDescriptionLength >= 0)
        require(maxCirclesPerUser > 0)
        require(maxOwnedCirclesPerUser in 1..maxCirclesPerUser)
        require(maxMembersPerCircle > 0)
        require(maxActiveInvitesPerCircle > 0)
        require(defaultInviteExpiryDays in inviteExpiryPresetDays)
        require(defaultInviteMaxUses in inviteMaxUsesPresets)
        require(maxCircleImageUploadBytes > 0)
        require(pendingInviteDeepLinkTtlMinutes > 0)
        require(defaultSnoozeDurationMinutes in snoozeDurationPresetMinutes)
        require(snoozeDurationPresetMinutes.all { it > 0 })
        require(defaultMaxSnoozeCount >= 0)
        require(defaultFollowUpDelayMinutes in followUpDelayPresetMinutes)
        require(followUpDelayPresetMinutes.all { it > 0 })
        require(maxAlarmRingDurationMinutes > 0)
        require(mathsChallengeVolumeDuckRatio in 0.0f..1.0f)
        require(maxLocalAlarmsPerUser > 0)
        require(maxAlarmLabelLength > 0)
        require(clockJumpGraceWindowMinutes >= 0)
    }
}

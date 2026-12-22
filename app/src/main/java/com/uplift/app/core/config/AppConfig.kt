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
) {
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
    }
}

package com.uplift.app.platform.alarm

object AlarmActions {
    const val ACTION_TRIGGER_PRIMARY = "com.uplift.app.alarm.TRIGGER_PRIMARY"
    const val ACTION_TRIGGER_SNOOZE = "com.uplift.app.alarm.TRIGGER_SNOOZE"
    const val ACTION_TRIGGER_FOLLOW_UP = "com.uplift.app.alarm.TRIGGER_FOLLOW_UP"
    const val ACTION_RING_TIMEOUT = "com.uplift.app.alarm.RING_TIMEOUT"
    const val ACTION_STOP_ALARM = "com.uplift.app.alarm.STOP_ALARM"
    const val ACTION_SNOOZE_ALARM = "com.uplift.app.alarm.SNOOZE_ALARM"

    const val EXTRA_ALARM_ID = "extra_alarm_id"
    const val EXTRA_INSTANCE_ID = "extra_instance_id"
    const val EXTRA_ALARM_REQUEST_CODE = "extra_alarm_request_code"
    const val EXTRA_ALARM_LABEL = "extra_alarm_label"
    const val EXTRA_ALARM_HOUR = "extra_alarm_hour"
    const val EXTRA_ALARM_MINUTE = "extra_alarm_minute"
    const val EXTRA_SNOOZE_ALLOWED = "extra_snooze_allowed"
    const val EXTRA_SNOOZE_DURATION_MINUTES = "extra_snooze_duration_minutes"
    const val EXTRA_VIBRATE_ENABLED = "extra_vibrate_enabled"
    const val EXTRA_AUTO_SILENCE_AT_EPOCH_MS = "extra_auto_silence_at_epoch_ms"
    const val EXTRA_SNOOZE_COUNT = "extra_snooze_count"
    const val EXTRA_OPEN_ALARM_ID = "extra_open_alarm_id"
    const val EXTRA_VOLUME_RATIO = "extra_volume_ratio"
    const val EXTRA_IS_REMOTE_ALARM = "extra_is_remote_alarm"
}

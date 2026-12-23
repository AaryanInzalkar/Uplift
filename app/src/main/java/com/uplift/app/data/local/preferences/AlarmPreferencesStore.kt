package com.uplift.app.data.local.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmPreferences
import com.uplift.app.domain.model.ConfirmationMethod
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DataStore-backed defaults for S-083 Alarm Settings.
 * Stored inside the standard `userDataStore`, which is wiped automatically on logout
 * by `AccountCleanupStage.CLEAR_USER_DATASTORE`.
 */
@Singleton
class AlarmPreferencesStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val config: AppConfig,
) {
    private object Keys {
        val confirmationMethod = stringPreferencesKey("alarm_default_confirmation_method")
        val snoozeEnabled = booleanPreferencesKey("alarm_default_snooze_enabled")
        val snoozeDurationMinutes = intPreferencesKey("alarm_default_snooze_duration_min")
        val followUpEnabled = booleanPreferencesKey("alarm_default_follow_up_enabled")
        val followUpDelayMinutes = intPreferencesKey("alarm_default_follow_up_delay_min")
        val vibrateEnabled = booleanPreferencesKey("alarm_default_vibrate_enabled")
    }

    val preferences: Flow<AlarmPreferences> = dataStore.data.map { prefs ->
        val method = prefs[Keys.confirmationMethod]
            ?.let { runCatching { ConfirmationMethod.valueOf(it) }.getOrNull() }
            ?: ConfirmationMethod.MATHS
        val snoozeDuration = prefs[Keys.snoozeDurationMinutes]
            ?.takeIf { it in config.snoozeDurationPresetMinutes }
            ?: config.defaultSnoozeDurationMinutes
        val followUpDelay = prefs[Keys.followUpDelayMinutes]
            ?.takeIf { it in config.followUpDelayPresetMinutes }
            ?: config.defaultFollowUpDelayMinutes
        AlarmPreferences(
            defaultConfirmationMethod = method,
            defaultSnoozeEnabled = prefs[Keys.snoozeEnabled] ?: true,
            defaultSnoozeDurationMinutes = snoozeDuration,
            defaultFollowUpEnabled = prefs[Keys.followUpEnabled] ?: false,
            defaultFollowUpDelayMinutes = followUpDelay,
            defaultVibrateEnabled = prefs[Keys.vibrateEnabled] ?: true,
        )
    }

    suspend fun save(prefs: AlarmPreferences) {
        dataStore.edit { mutable ->
            mutable[Keys.confirmationMethod] = prefs.defaultConfirmationMethod.name
            mutable[Keys.snoozeEnabled] = prefs.defaultSnoozeEnabled
            mutable[Keys.snoozeDurationMinutes] = prefs.defaultSnoozeDurationMinutes
            mutable[Keys.followUpEnabled] = prefs.defaultFollowUpEnabled
            mutable[Keys.followUpDelayMinutes] = prefs.defaultFollowUpDelayMinutes
            mutable[Keys.vibrateEnabled] = prefs.defaultVibrateEnabled
        }
    }
}

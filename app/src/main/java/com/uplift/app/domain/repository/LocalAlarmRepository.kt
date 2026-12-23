package com.uplift.app.domain.repository

import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmPreferences
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import kotlinx.coroutines.flow.Flow

interface LocalAlarmRepository {
    fun observeAlarms(ownerUserId: String): Flow<List<LocalAlarm>>
    fun observeNextUpcomingAlarm(ownerUserId: String): Flow<LocalAlarm?>
    fun observeAlarm(alarmId: String): Flow<LocalAlarm?>
    fun observeLatestInstance(alarmId: String): Flow<AlarmOccurrenceInstance?>
    fun observeInstances(alarmId: String): Flow<List<AlarmOccurrenceInstance>>
    fun observeActiveRingingInstance(ownerUserId: String): Flow<AlarmOccurrenceInstance?>
    fun observeOpenConfirmationInstance(ownerUserId: String): Flow<AlarmOccurrenceInstance?>
    fun observePreferences(): Flow<AlarmPreferences>

    suspend fun getAlarm(alarmId: String): LocalAlarm?
    suspend fun getInstance(instanceId: String): AlarmOccurrenceInstance?
    suspend fun saveAlarm(draft: SaveLocalAlarmDraft): AppResult<LocalAlarm>
    suspend fun setAlarmEnabled(
        alarmId: String,
        enabled: Boolean,
        allowApproximateFallback: Boolean = false,
    ): AppResult<LocalAlarm>
    suspend fun deleteAlarm(alarmId: String): AppResult<Unit>

    suspend fun confirmWakeUp(instanceId: String): AppResult<AlarmOccurrenceInstance>
    suspend fun dismissRingingAlarm(instanceId: String): AppResult<AlarmOccurrenceInstance>
    suspend fun snoozeRingingAlarm(instanceId: String): AppResult<AlarmOccurrenceInstance>

    suspend fun updatePreferences(preferences: AlarmPreferences)
    fun currentCapabilityStatus(): AlarmCapabilityStatus
    suspend fun reconcileAlarms(): Unit
}

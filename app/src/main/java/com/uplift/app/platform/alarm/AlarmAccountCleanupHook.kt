package com.uplift.app.platform.alarm

/**
 * Invoked by `AccountTransitionBarrier` during `CANCEL_LOCAL_ALARMS` (BEFORE `CLEAR_ROOM_DB`)
 * so scheduled `AlarmManager` intents, active ringing services, and alarm notifications from
 * the outgoing account are completely torn down on logout or account switch.
 */
interface AlarmAccountCleanupHook {
    suspend fun cancelAllAlarmsAndRinging()
}

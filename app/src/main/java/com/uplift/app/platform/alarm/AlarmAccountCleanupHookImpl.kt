package com.uplift.app.platform.alarm

import com.uplift.app.data.local.db.dao.LocalAlarmDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AlarmAccountCleanupHookImpl @Inject constructor(
    private val dao: LocalAlarmDao,
    private val scheduler: AlarmScheduler,
    private val presenter: AlarmRingingPresenter,
    private val notificationHelper: AlarmNotificationHelper,
) : AlarmAccountCleanupHook {

    override suspend fun cancelAllAlarmsAndRinging() = withContext(Dispatchers.IO) {
        presenter.stopForegroundService()
        val alarms = dao.getAllAlarms()
        for (alarm in alarms) {
            scheduler.cancelAllForAlarm(alarm.alarmRequestCode)
        }
        notificationHelper.cancelAllAlarmNotifications()
    }
}

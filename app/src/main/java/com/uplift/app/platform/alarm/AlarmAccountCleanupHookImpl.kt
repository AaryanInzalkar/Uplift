package com.uplift.app.platform.alarm

import com.uplift.app.core.security.DeviceIdentityStore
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
    private val lockManager: RemoteAlarmStateLockManager,
    private val deviceIdentityStore: DeviceIdentityStore,
) : AlarmAccountCleanupHook {

    override suspend fun cancelAllAlarmsAndRinging() = withContext(Dispatchers.IO) {
        lockManager.withExclusiveCleanupLock {
            presenter.stopForegroundService()
            val alarms = dao.getAllAlarms()
            for (alarm in alarms) {
                scheduler.cancelAllForAlarm(alarm.alarmRequestCode)
            }
            notificationHelper.cancelAllAlarmNotifications()
            val cleared = deviceIdentityStore.clear()
            check(cleared && deviceIdentityStore.getIdentity() == null) {
                "DeviceIdentityStore was not cleared."
            }
        }
    }
}

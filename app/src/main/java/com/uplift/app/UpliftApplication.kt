package com.uplift.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.uplift.app.platform.alarm.AlarmNotificationHelper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * Application entry point configuring Hilt dependency injection, Hilt-backed WorkManager,
 * and the three Stage 5 alarm notification channels.
 */
@HiltAndroidApp
class UpliftApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var alarmNotificationHelper: AlarmNotificationHelper

    override fun onCreate() {
        super.onCreate()
        alarmNotificationHelper.ensureChannels()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}

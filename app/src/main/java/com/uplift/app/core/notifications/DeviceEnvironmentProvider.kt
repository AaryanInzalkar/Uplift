package com.uplift.app.core.notifications

import android.os.Build
import com.uplift.app.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton

data class DeviceEnvironment(
    val deviceName: String,
    val appVersion: String,
    val osVersion: String,
)

interface DeviceEnvironmentProvider {
    fun current(): DeviceEnvironment
}

@Singleton
class AndroidDeviceEnvironmentProvider @Inject constructor() : DeviceEnvironmentProvider {
    override fun current(): DeviceEnvironment = DeviceEnvironment(
        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        appVersion = BuildConfig.VERSION_NAME,
        osVersion = Build.VERSION.RELEASE.orEmpty(),
    )
}

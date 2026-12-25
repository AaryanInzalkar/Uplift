package com.uplift.app.core.di

import com.uplift.app.core.notifications.AndroidDeviceEnvironmentProvider
import com.uplift.app.core.notifications.DeviceEnvironmentProvider
import com.uplift.app.data.remote.api.AlarmDeviceSyncApi
import com.uplift.app.data.remote.api.AlarmDeviceSyncApiImpl
import com.uplift.app.data.remote.api.AlarmPermissionsApi
import com.uplift.app.data.remote.api.AlarmPermissionsApiImpl
import com.uplift.app.data.remote.api.DeviceRegistrationApi
import com.uplift.app.data.remote.api.DeviceRegistrationApiImpl
import com.uplift.app.data.remote.api.EdgeFunctionTransport
import com.uplift.app.data.remote.api.RemoteAlarmApi
import com.uplift.app.data.remote.api.RemoteAlarmApiImpl
import com.uplift.app.data.remote.api.SleepShieldApi
import com.uplift.app.data.remote.api.SleepShieldApiImpl
import com.uplift.app.data.remote.api.SupabaseEdgeFunctionTransport
import com.uplift.app.data.remote.api.UserSafetyApi
import com.uplift.app.data.remote.api.UserSafetyApiImpl
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkApiProvidersModule {

    @OptIn(ExperimentalSerializationApi::class)
    @Provides
    @Singleton
    @Named("edgeApiJson")
    fun provideEdgeApiJson(): Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    @Named("applicationScope")
    fun provideApplicationScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkApiBindingsModule {

    @Binds
    @Singleton
    abstract fun bindEdgeFunctionTransport(
        impl: SupabaseEdgeFunctionTransport,
    ): EdgeFunctionTransport

    @Binds
    @Singleton
    abstract fun bindDeviceEnvironmentProvider(
        impl: AndroidDeviceEnvironmentProvider,
    ): DeviceEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindDeviceRegistrationApi(
        impl: DeviceRegistrationApiImpl,
    ): DeviceRegistrationApi

    @Binds
    @Singleton
    abstract fun bindRemoteAlarmApi(
        impl: RemoteAlarmApiImpl,
    ): RemoteAlarmApi

    @Binds
    @Singleton
    abstract fun bindAlarmDeviceSyncApi(
        impl: AlarmDeviceSyncApiImpl,
    ): AlarmDeviceSyncApi

    @Binds
    @Singleton
    abstract fun bindSleepShieldApi(
        impl: SleepShieldApiImpl,
    ): SleepShieldApi

    @Binds
    @Singleton
    abstract fun bindAlarmPermissionsApi(
        impl: AlarmPermissionsApiImpl,
    ): AlarmPermissionsApi

    @Binds
    @Singleton
    abstract fun bindUserSafetyApi(
        impl: UserSafetyApiImpl,
    ): UserSafetyApi
}

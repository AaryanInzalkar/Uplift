package com.uplift.app.core.di

import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.data.repository.LocalAlarmRepositoryImpl
import com.uplift.app.platform.alarm.AlarmAccountCleanupHook
import com.uplift.app.platform.alarm.AlarmAccountCleanupHookImpl
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmRingingPresenter
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AndroidAlarmPermissionChecker
import com.uplift.app.platform.alarm.AndroidAlarmRingingPresenter
import com.uplift.app.platform.alarm.AndroidAlarmScheduler
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AlarmModule {

    @Binds
    @Singleton
    abstract fun bindAlarmPermissionChecker(
        impl: AndroidAlarmPermissionChecker,
    ): AlarmPermissionChecker

    @Binds
    @Singleton
    abstract fun bindAlarmScheduler(
        impl: AndroidAlarmScheduler,
    ): AlarmScheduler

    @Binds
    @Singleton
    abstract fun bindAlarmRingingPresenter(
        impl: AndroidAlarmRingingPresenter,
    ): AlarmRingingPresenter

    @Binds
    @Singleton
    abstract fun bindAlarmAccountCleanupHook(
        impl: AlarmAccountCleanupHookImpl,
    ): AlarmAccountCleanupHook

    @Binds
    @Singleton
    abstract fun bindLocalAlarmRepository(
        impl: LocalAlarmRepositoryImpl,
    ): LocalAlarmRepository
}

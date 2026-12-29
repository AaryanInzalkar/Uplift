package com.uplift.app.core.di

import com.uplift.app.data.repository.AuthRepositoryImpl
import com.uplift.app.data.repository.CircleRepositoryImpl
import com.uplift.app.data.repository.DeviceRepositoryImpl
import com.uplift.app.data.repository.ProfileRepositoryImpl
import com.uplift.app.data.repository.SenderAlarmRepositoryImpl
import com.uplift.app.data.repository.UserSafetyRepositoryImpl
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.ProfileRepository
import com.uplift.app.domain.repository.SenderAlarmRepository
import com.uplift.app.domain.repository.UserSafetyRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindAuthRepository(impl: AuthRepositoryImpl): AuthRepository

    @Binds
    @Singleton
    abstract fun bindProfileRepository(impl: ProfileRepositoryImpl): ProfileRepository

    @Binds
    @Singleton
    abstract fun bindDeviceRepository(impl: DeviceRepositoryImpl): DeviceRepository

    @Binds
    @Singleton
    abstract fun bindCircleRepository(impl: CircleRepositoryImpl): CircleRepository

    @Binds
    @Singleton
    abstract fun bindUserSafetyRepository(impl: UserSafetyRepositoryImpl): UserSafetyRepository

    @Binds
    @Singleton
    abstract fun bindSenderAlarmRepository(impl: SenderAlarmRepositoryImpl): SenderAlarmRepository
}

package com.uplift.app.core.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.uplift.app.data.local.db.AppMetadataDao
import com.uplift.app.data.local.db.UpliftDatabase
import com.uplift.app.data.local.db.dao.CachedCircleDao
import com.uplift.app.data.local.db.dao.CachedProfileDao
import com.uplift.app.data.local.db.dao.FcmDeliveryDedupDao
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.dao.RemoteAlarmOutboxDao
import com.uplift.app.data.local.db.dao.SenderRemoteAlarmDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton

private val Context.upliftDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "uplift_preferences",
)

private val Context.upliftSecureAuthDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "uplift_secure_auth",
)

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideUpliftDatabase(
        @ApplicationContext context: Context,
    ): UpliftDatabase = Room.databaseBuilder(
        context,
        UpliftDatabase::class.java,
        UpliftDatabase.DATABASE_NAME,
    )
        .addMigrations(
            UpliftDatabase.MIGRATION_1_2,
            UpliftDatabase.MIGRATION_2_3,
            UpliftDatabase.MIGRATION_3_4,
            UpliftDatabase.MIGRATION_4_5,
            UpliftDatabase.MIGRATION_5_6,
        )
        .build()

    @Provides
    fun provideAppMetadataDao(database: UpliftDatabase): AppMetadataDao =
        database.appMetadataDao()

    @Provides
    fun provideCachedProfileDao(database: UpliftDatabase): CachedProfileDao =
        database.cachedProfileDao()

    @Provides
    fun provideCachedCircleDao(database: UpliftDatabase): CachedCircleDao =
        database.cachedCircleDao()

    @Provides
    fun provideLocalAlarmDao(database: UpliftDatabase): LocalAlarmDao =
        database.localAlarmDao()

    @Provides
    fun provideRemoteAlarmOutboxDao(database: UpliftDatabase): RemoteAlarmOutboxDao =
        database.remoteAlarmOutboxDao()

    @Provides
    fun provideFcmDeliveryDedupDao(database: UpliftDatabase): FcmDeliveryDedupDao =
        database.fcmDeliveryDedupDao()

    @Provides
    fun provideSenderRemoteAlarmDao(database: UpliftDatabase): SenderRemoteAlarmDao =
        database.senderRemoteAlarmDao()

    @Provides
    @Singleton
    fun provideDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> = context.upliftDataStore

    @Provides
    @Singleton
    @Named("secureAuthDataStore")
    fun provideSecureAuthDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> = context.upliftSecureAuthDataStore
}

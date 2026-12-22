package com.uplift.app.core.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.uplift.app.data.local.db.AppMetadataDao
import com.uplift.app.data.local.db.UpliftDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

private val Context.upliftDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "uplift_preferences",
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
    ).build()

    @Provides
    fun provideAppMetadataDao(database: UpliftDatabase): AppMetadataDao =
        database.appMetadataDao()

    @Provides
    @Singleton
    fun provideDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> = context.upliftDataStore
}

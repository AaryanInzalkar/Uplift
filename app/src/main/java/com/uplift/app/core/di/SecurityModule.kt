package com.uplift.app.core.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.notifications.MockFcmTokenProvider
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.EncryptedSessionManager
import com.uplift.app.core.security.SharedPrefsBarrierStateStore
import com.uplift.app.data.local.db.UpliftDatabase
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SecurityBindingsModule {

    @Binds
    @Singleton
    abstract fun bindBarrierStateStore(
        impl: SharedPrefsBarrierStateStore,
    ): BarrierStateStore

    @Binds
    @Singleton
    abstract fun bindFcmTokenProvider(
        impl: MockFcmTokenProvider,
    ): FcmTokenProvider
}

@Module
@InstallIn(SingletonComponent::class)
object SecurityModule {

    @OptIn(ExperimentalCoilApi::class)
    @Provides
    @Singleton
    fun provideAccountTransitionBarrier(
        @ApplicationContext context: Context,
        barrierStateStore: BarrierStateStore,
        encryptedSessionManager: EncryptedSessionManager,
        database: UpliftDatabase,
        userDataStore: DataStore<Preferences>,
    ): AccountTransitionBarrier = AccountTransitionBarrier(
        stateStore = barrierStateStore,
        stageRunners = mapOf(
            AccountCleanupStage.CLEAR_ENCRYPTED_AUTH to {
                encryptedSessionManager.clearAllEncryptedAuth()
            },
            AccountCleanupStage.CLEAR_COIL_CACHES to {
                withContext(Dispatchers.IO) {
                    val loader = SingletonImageLoader.get(context)
                    loader.memoryCache?.clear()
                    loader.diskCache?.clear()
                }
            },
            AccountCleanupStage.CLEAR_ROOM_DB to {
                withContext(Dispatchers.IO) {
                    database.clearAllTables()
                    val remaining = database.cachedProfileDao().countAll()
                    check(remaining == 0) { "Room cached_profiles was not cleared." }
                }
            },
            AccountCleanupStage.CLEAR_USER_DATASTORE to {
                userDataStore.edit { it.clear() }
            },
            AccountCleanupStage.CLEAR_LOCAL_FILES to {
                withContext(Dispatchers.IO) {
                    val avatarCache = File(context.cacheDir, "avatars")
                    if (avatarCache.exists() && !avatarCache.deleteRecursively()) {
                        error("Unable to delete cached avatar directory.")
                    }
                }
            },
        ),
    )
}

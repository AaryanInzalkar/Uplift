package com.uplift.app.core.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.BoundedLocalFcmCallbackExecutor
import com.uplift.app.core.notifications.ConditionalFirebaseTokenProvider
import com.uplift.app.core.notifications.DeviceTokenRotationScheduler
import com.uplift.app.core.notifications.FcmCallbackExecutor
import com.uplift.app.core.notifications.FcmDataIngressPort
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.notifications.FcmTokenRotationPort
import com.uplift.app.core.notifications.Stage6FcmDataIngressPort
import com.uplift.app.core.notifications.Stage6FcmTokenRotationPort
import com.uplift.app.core.notifications.WorkManagerDeviceTokenRotationScheduler
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.EncryptedSessionManager
import com.uplift.app.core.security.SharedPrefsBarrierStateStore
import com.uplift.app.core.security.SharedPrefsDeviceIdentityStore
import com.uplift.app.data.local.db.UpliftDatabase
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.platform.alarm.AlarmAccountCleanupHook
import com.uplift.app.platform.alarm.RemoteAlarmStateLockManager
import com.uplift.app.platform.alarm.remote.AccountWorkCleanupHook
import com.uplift.app.platform.alarm.remote.RemoteAlarmSyncScheduler
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Provider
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
        impl: ConditionalFirebaseTokenProvider,
    ): FcmTokenProvider

    @Binds
    @Singleton
    abstract fun bindFcmDataIngressPort(
        impl: Stage6FcmDataIngressPort,
    ): FcmDataIngressPort

    @Binds
    @Singleton
    abstract fun bindFcmTokenRotationPort(
        impl: Stage6FcmTokenRotationPort,
    ): FcmTokenRotationPort

    @Binds
    @Singleton
    abstract fun bindDeviceTokenRotationScheduler(
        impl: WorkManagerDeviceTokenRotationScheduler,
    ): DeviceTokenRotationScheduler

    @Binds
    @Singleton
    abstract fun bindFcmCallbackExecutor(
        impl: BoundedLocalFcmCallbackExecutor,
    ): FcmCallbackExecutor

    @Binds
    @Singleton
    abstract fun bindDeviceIdentityStore(
        impl: SharedPrefsDeviceIdentityStore,
    ): DeviceIdentityStore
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
        supabaseClientProvider: SupabaseClientProvider,
        circleRepositoryProvider: Provider<CircleRepository>,
        alarmCleanupHookProvider: Provider<AlarmAccountCleanupHook>,
        accountWorkCleanupHookProvider: Provider<AccountWorkCleanupHook>,
        deviceTokenRotationSchedulerProvider: Provider<DeviceTokenRotationScheduler>,
        remoteAlarmSyncSchedulerProvider: Provider<RemoteAlarmSyncScheduler>,
        remoteAlarmStateLockManager: RemoteAlarmStateLockManager,
        deviceIdentityStore: DeviceIdentityStore,
        database: UpliftDatabase,
        userDataStore: DataStore<Preferences>,
    ): AccountTransitionBarrier = AccountTransitionBarrier(
        stateStore = barrierStateStore,
        stageRunners = mapOf(
            AccountCleanupStage.CLEAR_ENCRYPTED_AUTH to {
                // Disconnect Realtime BEFORE clearing auth so no stale socket receives events.
                supabaseClientProvider.disconnectRealtimeSafely()
                encryptedSessionManager.clearAllEncryptedAuth()
            },
            AccountCleanupStage.CLEAR_COIL_CACHES to {
                circleRepositoryProvider.get().clearMemoryCaches()
                withContext(Dispatchers.IO) {
                    val loader = SingletonImageLoader.get(context)
                    loader.memoryCache?.clear()
                    loader.diskCache?.clear()
                }
            },
            AccountCleanupStage.CANCEL_LOCAL_ALARMS to {
                // Cancel AlarmManager PendingIntents, active ringing, and alarm notifications
                // BEFORE wiping Room so no previous-account alarms survive logout/account switch.
                alarmCleanupHookProvider.get().cancelAllAlarmsAndRinging()
                // Best-effort bounded cancellation of sender refresh, token-rotation, and
                // recipient sync/outbox/confirmation-window WorkManager work strictly outside
                // withExclusiveCleanupLock and before CLEAR_ROOM_DB.
                val lastActiveUserId = barrierStateStore.lastActiveUserId
                accountWorkCleanupHookProvider.get()
                    .cancelSenderRefreshWorkBestEffort(lastActiveUserId)
                deviceTokenRotationSchedulerProvider.get()
                    .cancelTokenRotationWorkBestEffort(lastActiveUserId)
                remoteAlarmSyncSchedulerProvider.get()
                    .cancelRecipientSyncWorkBestEffort(lastActiveUserId)
            },
            AccountCleanupStage.CLEAR_ROOM_DB to {
                withContext(Dispatchers.IO) {
                    remoteAlarmStateLockManager.withExclusiveCleanupLock {
                        database.clearAllTables()
                        check(database.cachedProfileDao().countAll() == 0) {
                            "Room cached_profiles was not cleared."
                        }
                        check(database.cachedCircleDao().countAllCircles() == 0) {
                            "Room cached_circles was not cleared."
                        }
                        check(database.cachedCircleDao().countAllMembers() == 0) {
                            "Room cached_circle_members was not cleared."
                        }
                        check(database.cachedCircleDao().countAllActivities() == 0) {
                            "Room cached_circle_activities was not cleared."
                        }
                        check(database.localAlarmDao().countAllAlarms() == 0) {
                            "Room local_alarms was not cleared."
                        }
                        check(database.localAlarmDao().countAllInstances() == 0) {
                            "Room alarm_instances was not cleared."
                        }
                        check(database.remoteAlarmOutboxDao().countAll() == 0) {
                            "Room remote_alarm_outbox was not cleared."
                        }
                        check(database.fcmDeliveryDedupDao().countAll() == 0) {
                            "Room fcm_delivery_dedup was not cleared."
                        }
                        check(database.senderRemoteAlarmDao().countAllSentAlarms() == 0) {
                            "Room cached_sent_remote_alarms was not cleared."
                        }
                        check(database.senderRemoteAlarmDao().countAllRefreshStates() == 0) {
                            "Room sender_refresh_state was not cleared."
                        }
                    }
                }
            },
            AccountCleanupStage.CLEAR_USER_DATASTORE to {
                userDataStore.edit { it.clear() }
                val cleared = deviceIdentityStore.clear()
                check(cleared && deviceIdentityStore.getIdentity() == null) {
                    "DeviceIdentityStore was not cleared."
                }
            },
            AccountCleanupStage.CLEAR_LOCAL_FILES to {
                withContext(Dispatchers.IO) {
                    listOf("avatars", "circle_images").forEach { dirName ->
                        val dir = File(context.cacheDir, dirName)
                        if (dir.exists() && !dir.deleteRecursively()) {
                            error("Unable to delete cached $dirName directory.")
                        }
                    }
                }
            },
        ),
    )
}

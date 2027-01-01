package com.uplift.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.network.AuthDeepLinkHandler
import com.uplift.app.core.network.CircleInviteDeepLinkHandler
import com.uplift.app.core.security.EncryptedPendingInviteStore
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmActions
import com.uplift.app.platform.alarm.remote.RecipientAlarmForegroundSyncTrigger
import com.uplift.app.platform.alarm.remote.RecipientForegroundSyncReason
import com.uplift.app.platform.alarm.remote.SenderAlarmForegroundRefreshTrigger
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Named

/**
 * Main single-top activity hosting the Uplift Compose shell and handling incoming
 * `uplift://auth-callback` PKCE and `uplift://circles/join` invitation deep links.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var authDeepLinkHandler: AuthDeepLinkHandler

    @Inject
    lateinit var circleInviteDeepLinkHandler: CircleInviteDeepLinkHandler

    @Inject
    lateinit var pendingInviteStore: EncryptedPendingInviteStore

    @Inject
    lateinit var authRepository: AuthRepository

    @Inject
    lateinit var deviceRepository: DeviceRepository

    @Inject
    lateinit var senderAlarmForegroundRefreshTrigger: SenderAlarmForegroundRefreshTrigger

    @Inject
    lateinit var recipientAlarmForegroundSyncTrigger: RecipientAlarmForegroundSyncTrigger

    @Inject
    @Named("applicationScope")
    lateinit var applicationScope: CoroutineScope

    private val openAlarmId = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    applicationScope.launch {
                        deviceRepository.ensureDeviceRegistered(DeviceRegistrationReason.ON_START)
                    }
                    senderAlarmForegroundRefreshTrigger.triggerAsync()
                    recipientAlarmForegroundSyncTrigger.triggerAsync(RecipientForegroundSyncReason.APP_FOREGROUND)
                }
            },
        )

        processDeepLink(intent)

        setContent {
            UpliftTheme {
                UpliftApp(
                    authDeepLinkHandler = authDeepLinkHandler,
                    circleInviteDeepLinkHandler = circleInviteDeepLinkHandler,
                    pendingInviteStore = pendingInviteStore,
                    authRepository = authRepository,
                    pendingOpenAlarmIdFlow = openAlarmId,
                    onConsumeOpenAlarmId = { openAlarmId.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processDeepLink(intent)
    }

    private fun processDeepLink(intent: Intent?) {
        intent?.getStringExtra(AlarmActions.EXTRA_OPEN_ALARM_ID)?.let { alarmId ->
            openAlarmId.value = alarmId
            return
        }
        if (intent?.data == null) return
        lifecycleScope.launch {
            val handledAuth = authDeepLinkHandler.handleIntent(intent) != null
            if (!handledAuth) {
                circleInviteDeepLinkHandler.handleIntent(
                    intent = intent,
                    currentUserId = authRepository.currentUserIdOrNull(),
                )
            }
        }
    }
}

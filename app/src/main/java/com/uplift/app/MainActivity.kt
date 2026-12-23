package com.uplift.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.network.AuthDeepLinkHandler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Main single-top activity hosting the Uplift Compose shell and handling incoming
 * `uplift://auth-callback` PKCE deep links for email verification and password recovery.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var authDeepLinkHandler: AuthDeepLinkHandler

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        processDeepLink(intent)

        setContent {
            UpliftTheme {
                UpliftApp(authDeepLinkHandler = authDeepLinkHandler)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processDeepLink(intent)
    }

    private fun processDeepLink(intent: Intent?) {
        if (intent?.data == null) return
        lifecycleScope.launch {
            authDeepLinkHandler.handleIntent(intent)
        }
    }
}

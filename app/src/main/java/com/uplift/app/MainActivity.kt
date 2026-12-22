package com.uplift.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.uplift.app.core.designsystem.theme.UpliftTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * Main activity hosting the Uplift Compose application shell.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            UpliftTheme {
                UpliftApp()
            }
        }
    }
}

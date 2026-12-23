package com.uplift.app.features.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-001 — Splash / Bootstrap screen.
 * Runs the fail-closed barrier and routes deterministically without infinite loops.
 */
@Composable
fun SplashScreen(
    onGoToWelcome: () -> Unit,
    onGoToProfileSetup: () -> Unit,
    onGoToOnboarding: () -> Unit,
    onGoToHome: () -> Unit,
    viewModel: AuthBootstrapViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state) {
        when (state) {
            BootstrapState.GoToWelcome -> onGoToWelcome()
            BootstrapState.GoToProfileSetup -> onGoToProfileSetup()
            BootstrapState.GoToOnboarding -> onGoToOnboarding()
            BootstrapState.GoToHome -> onGoToHome()
            else -> Unit
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
        contentAlignment = Alignment.Center,
    ) {
        when (val current = state) {
            BootstrapState.BlockedByCleanup -> {
                Column(
                    modifier = Modifier.widthIn(max = 420.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = UpliftTheme.colors.warning,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    Text(
                        text = stringResource(R.string.splash_cleanup_blocked_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.splash_cleanup_blocked_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))
                    UpliftPrimaryButton(
                        text = stringResource(R.string.action_retry),
                        onClick = viewModel::bootstrap,
                    )
                }
            }
            is BootstrapState.Error -> {
                UpliftErrorState(
                    title = stringResource(R.string.app_name),
                    message = current.message,
                    onRetry = viewModel::bootstrap,
                )
            }
            else -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(UpliftTheme.radius.lg),
                        modifier = Modifier.size(72.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.WbSunny,
                                contentDescription = stringResource(R.string.app_name),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(36.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineLarge,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    Text(
                        text = stringResource(R.string.splash_initializing),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            }
        }
    }
}

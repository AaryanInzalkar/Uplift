package com.uplift.app.features.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MarkEmailUnread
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
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-006 — Verify Email screen (`docs/APP_FLOW.md` §2.6).
 */
@Composable
fun VerifyEmailScreen(
    onChangeEmail: () -> Unit,
    onVerified: (LoginDestination) -> Unit,
    viewModel: VerifyEmailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val destination by viewModel.verifiedDestination.collectAsStateWithLifecycle()

    LaunchedEffect(destination) {
        destination?.let {
            viewModel.consumeDestination()
            onVerified(it)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding(),
    ) {
        UpliftTopBar(title = "", onNavigateBack = onChangeEmail)

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                    .padding(bottom = UpliftTheme.spacing.space6),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = CircleShape,
                    modifier = Modifier.size(72.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.MarkEmailUnread,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

                Text(
                    text = stringResource(R.string.verify_email_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.verify_email_message, state.maskedEmail),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                    textAlign = TextAlign.Center,
                )

                if (state.infoMessage != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftCard(containerColor = UpliftTheme.colors.infoContainer) {
                        Text(
                            text = state.infoMessage.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.info,
                        )
                    }
                }

                if (state.errorMessage != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                        Text(
                            text = state.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.error,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                UpliftPrimaryButton(
                    text = stringResource(R.string.verify_email_ive_verified),
                    onClick = viewModel::checkVerified,
                    loading = state.isChecking,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                UpliftSecondaryButton(
                    text = if (state.resendCooldownSeconds > 0) {
                        stringResource(R.string.verify_email_resend_cooldown, state.resendCooldownSeconds)
                    } else {
                        stringResource(R.string.verify_email_resend)
                    },
                    onClick = viewModel::resendEmail,
                    enabled = state.resendCooldownSeconds == 0,
                    loading = state.isResending,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                UpliftTextButton(
                    text = stringResource(R.string.verify_email_change_email),
                    onClick = onChangeEmail,
                )
            }
        }
    }
}

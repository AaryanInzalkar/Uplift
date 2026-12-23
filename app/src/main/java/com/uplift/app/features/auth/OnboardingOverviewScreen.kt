package com.uplift.app.features.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-008 — Onboarding Overview screen (`docs/APP_FLOW.md` §2.8).
 */
@Composable
fun OnboardingOverviewScreen(
    onGetStarted: () -> Unit,
    onSkippedToHome: () -> Unit,
    viewModel: SetupChecklistViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    if (state.finished) {
        viewModel.consumeFinished()
        onSkippedToHome()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(vertical = UpliftTheme.spacing.space6),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = stringResource(R.string.onboarding_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.onboarding_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                OnboardingIntroCard(
                    icon = Icons.Outlined.Alarm,
                    title = stringResource(R.string.onboarding_card_1_title),
                    body = stringResource(R.string.onboarding_card_1_body),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                OnboardingIntroCard(
                    icon = Icons.Outlined.CheckCircle,
                    title = stringResource(R.string.onboarding_card_2_title),
                    body = stringResource(R.string.onboarding_card_2_body),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                OnboardingIntroCard(
                    icon = Icons.Outlined.Groups,
                    title = stringResource(R.string.onboarding_card_3_title),
                    body = stringResource(R.string.onboarding_card_3_body),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = UpliftTheme.spacing.space6),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (state.errorMessage != null) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.error,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                }
                UpliftPrimaryButton(
                    text = stringResource(R.string.onboarding_get_started),
                    onClick = onGetStarted,
                    enabled = !state.isFinishing,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                UpliftTextButton(
                    text = stringResource(R.string.onboarding_skip),
                    onClick = viewModel::finishOnboarding,
                    enabled = !state.isFinishing,
                )
            }
        }
    }
}

@Composable
private fun OnboardingIntroCard(
    icon: ImageVector,
    title: String,
    body: String,
) {
    UpliftCard {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(UpliftTheme.radius.md),
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
        }
    }
}

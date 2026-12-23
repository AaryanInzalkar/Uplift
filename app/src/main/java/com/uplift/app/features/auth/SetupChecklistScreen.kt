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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Celebration
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-009 — Initial Setup Checklist (`docs/APP_FLOW.md` §2.9).
 * Requests zero runtime Android permissions during onboarding.
 */
@Composable
fun SetupChecklistScreen(
    onBack: () -> Unit,
    onFinish: () -> Unit,
    onOpenCircles: () -> Unit = {},
    onOpenAlarmEditor: () -> Unit = {},
    onOpenAlarmSettings: () -> Unit = {},
    viewModel: SetupChecklistViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.finished) {
        if (state.finished) {
            viewModel.consumeFinished()
            onFinish()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding(),
    ) {
        UpliftTopBar(title = "", onNavigateBack = onBack)

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                    .padding(bottom = UpliftTheme.spacing.space6),
            ) {
                Text(
                    text = stringResource(R.string.checklist_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.checklist_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

                ChecklistItemCard(
                    icon = Icons.Outlined.Groups,
                    title = stringResource(R.string.checklist_circle_title),
                    status = stringResource(R.string.checklist_circle_status),
                    onClick = onOpenCircles,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                ChecklistItemCard(
                    icon = Icons.Outlined.Alarm,
                    title = stringResource(R.string.checklist_alarm_title),
                    status = stringResource(R.string.checklist_alarm_status),
                    onClick = onOpenAlarmEditor,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                ChecklistItemCard(
                    icon = Icons.Outlined.Notifications,
                    title = stringResource(R.string.checklist_notifications_title),
                    status = stringResource(R.string.checklist_notifications_status),
                    onClick = onOpenAlarmSettings,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                ChecklistItemCard(
                    icon = Icons.Outlined.Shield,
                    title = stringResource(R.string.checklist_remote_alarm_title),
                    status = stringResource(R.string.checklist_remote_alarm_status),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                ChecklistItemCard(
                    icon = Icons.Outlined.Celebration,
                    title = stringResource(R.string.checklist_celebration_title),
                    status = stringResource(R.string.checklist_celebration_status),
                )

                if (state.errorMessage != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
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
                    text = stringResource(R.string.checklist_finish),
                    onClick = viewModel::finishOnboarding,
                    loading = state.isFinishing,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Box(modifier = Modifier.fillMaxWidth()) {
                    UpliftTextButton(
                        text = stringResource(R.string.checklist_later),
                        onClick = viewModel::finishOnboarding,
                        enabled = !state.isFinishing,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChecklistItemCard(
    icon: ImageVector,
    title: String,
    status: String,
    onClick: (() -> Unit)? = null,
) {
    UpliftCard(onClick = onClick) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = UpliftTheme.colors.iconPrimary,
                modifier = Modifier.size(24.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
        }
    }
}

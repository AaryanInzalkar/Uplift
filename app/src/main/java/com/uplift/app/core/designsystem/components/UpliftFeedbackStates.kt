package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Calm, non-judgmental empty state containing what is missing, why, and one optional action
 * (`docs/UI_UX_BRIEF.md` §7.12). Never displays fabricated metrics.
 */
@Composable
fun UpliftEmptyState(
    icon: ImageVector,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    UpliftCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(56.dp),
            ) {
                Column(
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = UpliftTheme.colors.textPrimary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = UpliftTheme.colors.textSecondary,
                textAlign = TextAlign.Center,
            )
            if (!actionLabel.isNullOrBlank() && onActionClick != null) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))
                UpliftPrimaryButton(
                    text = actionLabel,
                    onClick = onActionClick,
                    fullWidth = false,
                )
            }
        }
    }
}

/**
 * Inline recoverable error state with explicit Retry action.
 */
@Composable
fun UpliftErrorState(
    title: String,
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    retryLabel: String = stringResource(R.string.action_retry),
) {
    UpliftCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = UpliftTheme.colors.error,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
        }
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
        UpliftSecondaryButton(
            text = retryLabel,
            onClick = onRetry,
        )
    }
}

enum class UpliftPermissionStatus {
    Granted,
    NeedsSetup,
    Unavailable,
}

/**
 * Clear permission explanation and status card (`docs/UI_UX_BRIEF.md` §17, `docs/APP_FLOW.md` §10).
 * Always explains why a permission matters before sending users to system settings.
 */
@Composable
fun UpliftPermissionCard(
    title: String,
    description: String,
    status: UpliftPermissionStatus,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    val (statusLabel, statusTone, icon) = when (status) {
        UpliftPermissionStatus.Granted -> Triple(
            stringResource(R.string.permission_granted),
            UpliftStatusTone.Success,
            Icons.Outlined.CheckCircle,
        )
        UpliftPermissionStatus.NeedsSetup -> Triple(
            stringResource(R.string.permission_needs_setup),
            UpliftStatusTone.Warning,
            Icons.Outlined.WarningAmber,
        )
        UpliftPermissionStatus.Unavailable -> Triple(
            stringResource(R.string.permission_unavailable),
            UpliftStatusTone.Error,
            Icons.Outlined.Info,
        )
    }

    UpliftCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = UpliftTheme.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
            UpliftStatusChip(
                label = statusLabel,
                tone = statusTone,
                leadingIcon = icon,
            )
        }
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = UpliftTheme.colors.textSecondary,
        )
        if (!actionLabel.isNullOrBlank() && onActionClick != null) {
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
            UpliftSecondaryButton(
                text = actionLabel,
                onClick = onActionClick,
            )
        }
    }
}

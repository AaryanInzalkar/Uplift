package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Confirmation dialog for destructive or high-impact actions (`docs/UI_UX_BRIEF.md` §7.9).
 */
@Composable
fun UpliftConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String = stringResource(R.string.action_cancel),
    isDestructive: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = UpliftTheme.colors.surface,
        titleContentColor = UpliftTheme.colors.textPrimary,
        textContentColor = UpliftTheme.colors.textSecondary,
        shape = RoundedCornerShape(UpliftTheme.radius.lg),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            if (isDestructive) {
                UpliftDestructiveButton(
                    text = confirmLabel,
                    onClick = onConfirm,
                    fullWidth = false,
                )
            } else {
                UpliftPrimaryButton(
                    text = confirmLabel,
                    onClick = onConfirm,
                    fullWidth = false,
                )
            }
        },
        dismissButton = {
            UpliftTextButton(
                text = dismissLabel,
                onClick = onDismiss,
            )
        },
    )
}

/**
 * Standard Calm Energy bottom sheet for filters, quick pickers, and context menus.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpliftBottomSheet(
    title: String,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = UpliftTheme.colors.surface,
        contentColor = UpliftTheme.colors.textPrimary,
        scrimColor = UpliftTheme.colors.scrim.copy(alpha = 0.45f),
        shape = RoundedCornerShape(
            topStart = UpliftTheme.radius.lg,
            topEnd = UpliftTheme.radius.lg,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(bottom = UpliftTheme.spacing.space6)
                .navigationBarsPadding(),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = UpliftTheme.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
            content()
        }
    }
}

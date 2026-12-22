package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Primary Calm Energy call-to-action button (`docs/UI_UX_BRIEF.md` §7.1).
 * Prevents duplicate clicks while [loading] is true.
 */
@Composable
fun UpliftPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    fullWidth: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    val loadingDescription = stringResource(R.string.cd_loading)
    Button(
        onClick = { if (!loading) onClick() },
        enabled = enabled,
        shape = RoundedCornerShape(UpliftTheme.radius.button),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = UpliftTheme.colors.surfaceSubtle,
            disabledContentColor = UpliftTheme.colors.disabled,
        ),
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .defaultMinSize(minHeight = UpliftTheme.spacing.buttonMinHeight)
            .semantics {
                if (loading) {
                    stateDescription = loadingDescription
                    disabled()
                }
            },
    ) {
        ButtonContent(
            text = text,
            loading = loading,
            leadingIcon = leadingIcon,
            indicatorColor = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

/**
 * Tonal secondary button matching primary dimensions and loading safety.
 */
@Composable
fun UpliftSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    fullWidth: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    val loadingDescription = stringResource(R.string.cd_loading)
    Button(
        onClick = { if (!loading) onClick() },
        enabled = enabled,
        shape = RoundedCornerShape(UpliftTheme.radius.button),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            disabledContainerColor = UpliftTheme.colors.surfaceSubtle,
            disabledContentColor = UpliftTheme.colors.disabled,
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .defaultMinSize(minHeight = UpliftTheme.spacing.buttonMinHeight)
            .semantics {
                if (loading) {
                    stateDescription = loadingDescription
                    disabled()
                }
            },
    ) {
        ButtonContent(
            text = text,
            loading = loading,
            leadingIcon = leadingIcon,
            indicatorColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

/**
 * Low-emphasis tertiary text button.
 */
@Composable
fun UpliftTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = UpliftTheme.spacing.minTouchTarget),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * Destructive action button reserved strictly for delete, revoke, block, or high-risk actions.
 */
@Composable
fun UpliftDestructiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    fullWidth: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    val loadingDescription = stringResource(R.string.cd_loading)
    Button(
        onClick = { if (!loading) onClick() },
        enabled = enabled,
        shape = RoundedCornerShape(UpliftTheme.radius.button),
        colors = ButtonDefaults.buttonColors(
            containerColor = UpliftTheme.colors.errorContainer,
            contentColor = UpliftTheme.colors.error,
            disabledContainerColor = UpliftTheme.colors.surfaceSubtle,
            disabledContentColor = UpliftTheme.colors.disabled,
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .defaultMinSize(minHeight = UpliftTheme.spacing.buttonMinHeight)
            .semantics {
                if (loading) {
                    stateDescription = loadingDescription
                    disabled()
                }
            },
    ) {
        ButtonContent(
            text = text,
            loading = loading,
            leadingIcon = leadingIcon,
            indicatorColor = UpliftTheme.colors.error,
        )
    }
}

/**
 * Accessible icon button guaranteeing a >= 48 dp touch target and explicit description.
 */
@Composable
fun UpliftIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.size(UpliftTheme.spacing.minTouchTarget),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) {
                UpliftTheme.colors.iconPrimary
            } else {
                UpliftTheme.colors.disabled
            },
        )
    }
}

@Composable
private fun ButtonContent(
    text: String,
    loading: Boolean,
    leadingIcon: ImageVector?,
    indicatorColor: androidx.compose.ui.graphics.Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                color = indicatorColor,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
        } else if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

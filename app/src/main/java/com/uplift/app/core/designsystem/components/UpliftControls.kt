package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Accessible switch row with explanatory text for high-impact preferences
 * such as Sleep Shield, remote alarms, and sharing (`docs/UI_UX_BRIEF.md` §7.8).
 */
@Composable
fun UpliftSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = UpliftTheme.spacing.minListRowHeight)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = UpliftTheme.spacing.space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) {
                    UpliftTheme.colors.textPrimary
                } else {
                    UpliftTheme.colors.disabled
                },
            )
            if (!description.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) {
                        UpliftTheme.colors.textSecondary
                    } else {
                        UpliftTheme.colors.disabled
                    },
                )
            }
        }
        Spacer(modifier = Modifier.width(UpliftTheme.spacing.space4))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

/**
 * Accessible checkbox row with a >= 48 dp touch target for consent and terms acceptance.
 */
@Composable
fun UpliftCheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    errorText: String? = null,
    enabled: Boolean = true,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = UpliftTheme.spacing.minTouchTarget)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onCheckedChange,
                )
                .padding(vertical = UpliftTheme.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) {
                    UpliftTheme.colors.textPrimary
                } else {
                    UpliftTheme.colors.disabled
                },
                modifier = Modifier.weight(1f),
            )
        }
        if (!errorText.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
            Text(
                text = errorText,
                style = MaterialTheme.typography.bodySmall,
                color = UpliftTheme.colors.error,
                modifier = Modifier.padding(start = UpliftTheme.spacing.space2),
            )
        }
    }
}

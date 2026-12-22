package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Semantic tones for [UpliftStatusChip]. Always pair tone with explicit text
 * so color is never the sole indicator (`docs/UI_UX_BRIEF.md` §4.5, §7.4).
 */
enum class UpliftStatusTone {
    Neutral,
    Brand,
    Success,
    Warning,
    Error,
    Info,
}

@Composable
fun UpliftStatusChip(
    label: String,
    modifier: Modifier = Modifier,
    tone: UpliftStatusTone = UpliftStatusTone.Neutral,
    leadingIcon: ImageVector? = null,
) {
    val colors = UpliftTheme.colors
    val containerColor = when (tone) {
        UpliftStatusTone.Neutral -> colors.surfaceSubtle
        UpliftStatusTone.Brand -> MaterialTheme.colorScheme.primaryContainer
        UpliftStatusTone.Success -> colors.successContainer
        UpliftStatusTone.Warning -> colors.warningContainer
        UpliftStatusTone.Error -> colors.errorContainer
        UpliftStatusTone.Info -> colors.infoContainer
    }
    val contentColor = when (tone) {
        UpliftStatusTone.Neutral -> colors.textSecondary
        UpliftStatusTone.Brand -> MaterialTheme.colorScheme.onPrimaryContainer
        UpliftStatusTone.Success -> colors.success
        UpliftStatusTone.Warning -> colors.warning
        UpliftStatusTone.Error -> colors.error
        UpliftStatusTone.Info -> colors.info
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(percent = 50),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = UpliftTheme.spacing.space3,
                vertical = UpliftTheme.spacing.space1,
            ),
            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
    }
}

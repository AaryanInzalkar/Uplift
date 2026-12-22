package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers

/**
 * Linear progress bar always paired with text/numeric context (`docs/UI_UX_BRIEF.md` §7.7).
 */
@Composable
fun UpliftProgressBar(
    progress: Float,
    label: String,
    valueText: String,
    modifier: Modifier = Modifier,
) {
    val clamped = progress.coerceIn(0f, 1f)
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = UpliftTheme.colors.textSecondary,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                color = UpliftTheme.colors.textPrimary,
            )
        }
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
        LinearProgressIndicator(
            progress = { clamped },
            color = MaterialTheme.colorScheme.primary,
            trackColor = UpliftTheme.colors.surfaceSubtle,
            strokeCap = StrokeCap.Round,
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(percent = 50))
                .semantics {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = clamped,
                        range = 0f..1f,
                    )
                },
        )
    }
}

/**
 * Calm tonal skeleton placeholder without aggressive flashing animation (`docs/UI_UX_BRIEF.md` §7.11).
 */
@Composable
fun UpliftLoadingSkeleton(
    modifier: Modifier = Modifier,
    height: Dp = 16.dp,
    cornerRadius: Dp = UpliftTheme.radius.xs,
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(cornerRadius))
            .background(UpliftTheme.colors.surfaceSubtle),
    )
}

package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Standard Calm Energy card with thin tonal border and 16 dp corner radius (`docs/UI_UX_BRIEF.md` §7.3).
 */
@Composable
fun UpliftCard(
    modifier: Modifier = Modifier,
    containerColor: Color = UpliftTheme.colors.surface,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(UpliftTheme.radius.md)
    val colors = CardDefaults.cardColors(
        containerColor = containerColor,
        contentColor = UpliftTheme.colors.textPrimary,
    )
    val border = BorderStroke(1.dp, UpliftTheme.colors.border)
    val innerPadding = UpliftTheme.spacing.cardPadding

    if (onClick != null) {
        Card(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = colors,
            border = border,
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(modifier = Modifier.padding(innerPadding), content = content)
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = colors,
            border = border,
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(modifier = Modifier.padding(innerPadding), content = content)
        }
    }
}

/**
 * Featured tinted card reserved for high-emphasis content such as the next alarm (`docs/UI_UX_BRIEF.md` §7.3).
 */
@Composable
fun UpliftFeaturedCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(UpliftTheme.radius.lg)
    val colors = CardDefaults.cardColors(
        containerColor = UpliftTheme.colors.featuredSurface,
        contentColor = UpliftTheme.colors.textPrimary,
    )
    val border = BorderStroke(1.dp, UpliftTheme.colors.border)
    val innerPadding = UpliftTheme.spacing.featuredCardPadding

    if (onClick != null) {
        Card(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = colors,
            border = border,
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(modifier = Modifier.padding(innerPadding), content = content)
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = colors,
            border = border,
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(modifier = Modifier.padding(innerPadding), content = content)
        }
    }
}

/**
 * Semantic section header with an optional trailing action link.
 */
@Composable
fun UpliftSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = UpliftTheme.colors.textPrimary,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        if (!actionLabel.isNullOrBlank() && onActionClick != null) {
            UpliftTextButton(
                text = actionLabel,
                onClick = onActionClick,
            )
        }
    }
}

package com.uplift.app.core.designsystem.tokens

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Corner radius tokens sourced from `docs/UI_UX_BRIEF.md` §6.3.
 */
@Immutable
data class UpliftRadius(
    val xs: Dp = 8.dp,
    val sm: Dp = 12.dp,
    val md: Dp = 16.dp,
    val lg: Dp = 20.dp,
    val xl: Dp = 24.dp,
    val button: Dp = 14.dp,
    val input: Dp = 12.dp,
)

val DefaultUpliftRadius = UpliftRadius()

val LocalUpliftRadius = staticCompositionLocalOf { DefaultUpliftRadius }

val UpliftShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

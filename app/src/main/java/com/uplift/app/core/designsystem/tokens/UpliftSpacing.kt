package com.uplift.app.core.designsystem.tokens

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 4 dp base spacing grid and layout constants sourced from `docs/UI_UX_BRIEF.md` §6.
 */
@Immutable
data class UpliftSpacing(
    val space1: Dp = 4.dp,
    val space2: Dp = 8.dp,
    val space3: Dp = 12.dp,
    val space4: Dp = 16.dp,
    val space5: Dp = 20.dp,
    val space6: Dp = 24.dp,
    val space8: Dp = 32.dp,
    val space10: Dp = 40.dp,
    val space12: Dp = 48.dp,
    // Semantic layout constants
    val pageHorizontalCompact: Dp = 16.dp,
    val pageHorizontalStandard: Dp = 20.dp,
    val sectionGap: Dp = 24.dp,
    val cardPadding: Dp = 16.dp,
    val featuredCardPadding: Dp = 20.dp,
    val formFieldGap: Dp = 16.dp,
    val buttonMinHeight: Dp = 54.dp,
    val inputMinHeight: Dp = 56.dp,
    val minTouchTarget: Dp = 48.dp,
    val minListRowHeight: Dp = 64.dp,
    val maxReadableContentWidth: Dp = 640.dp,
    val navigationRailBreakpoint: Dp = 840.dp,
)

val DefaultUpliftSpacing = UpliftSpacing()

val LocalUpliftSpacing = staticCompositionLocalOf { DefaultUpliftSpacing }

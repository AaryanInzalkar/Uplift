package com.uplift.app.core.designsystem.tokens

import androidx.compose.ui.graphics.Color

/**
 * Raw Calm Energy color palette tokens sourced directly from `docs/UI_UX_BRIEF.md` §4.2–§4.5.
 *
 * Feature screens should consume semantic roles from `UpliftTheme.colors` or
 * `MaterialTheme.colorScheme` instead of referencing these raw values directly.
 */
object UpliftColorTokens {
    // Core brand palette (§4.2)
    val Brand900 = Color(0xFF173B2D)
    val Brand800 = Color(0xFF20513B)
    val Brand700 = Color(0xFF2D6A4F)
    val Brand600 = Color(0xFF39845F)
    val Brand100 = Color(0xFFE5F1E8)
    val Brand050 = Color(0xFFF1F7F1)
    val Accent500 = Color(0xFFB8D96B)
    val Accent200 = Color(0xFFE5F2C6)

    // Light theme semantic palette (§4.3)
    val LightBackground = Color(0xFFF7F8F4)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceSubtle = Color(0xFFF0F3ED)
    val LightSurfaceSelected = Color(0xFFE8F2E8)
    val LightTextPrimary = Color(0xFF17231D)
    val LightTextSecondary = Color(0xFF59665E)
    // Tuned from #78847C (3.89:1 on white) to #637067 (>= 4.9:1 on white, >= 4.6:1 on #F7F8F4)
    // to meet WCAG 2.2 AA contrast (`docs/UI_UX_BRIEF.md` §4.6).
    val LightTextTertiary = Color(0xFF637067)
    val LightBorder = Color(0xFFDDE4DC)
    val LightBorderStrong = Color(0xFFB9C7BA)
    val LightIconPrimary = Color(0xFF25382D)
    val LightIconSecondary = Color(0xFF66756B)
    val LightDisabled = Color(0xFFA7B0A8)
    val LightScrim = Color(0xFF101B14)

    // Dark theme semantic palette (§4.4)
    val DarkBackground = Color(0xFF101914)
    val DarkSurface = Color(0xFF19251E)
    val DarkSurfaceSubtle = Color(0xFF202E26)
    val DarkSurfaceSelected = Color(0xFF263B2D)
    val DarkTextPrimary = Color(0xFFF0F5EF)
    val DarkTextSecondary = Color(0xFFC0CCC1)
    val DarkTextTertiary = Color(0xFF91A095)
    val DarkBorder = Color(0xFF304137)
    val DarkBorderStrong = Color(0xFF52685A)
    val DarkBrandPrimary = Color(0xFF91C9A2)
    val DarkBrandOnPrimary = Color(0xFF102218)
    val DarkAccent = Color(0xFFC5E58B)

    // Semantic status colors — Light (§4.5)
    val LightSuccess = Color(0xFF287A4B)
    val LightSuccessContainer = Color(0xFFE4F3E8)
    val LightWarning = Color(0xFF946200)
    val LightWarningContainer = Color(0xFFFFF2D2)
    val LightError = Color(0xFFB3261E)
    val LightErrorContainer = Color(0xFFFCE8E6)
    val LightInfo = Color(0xFF315F83)
    val LightInfoContainer = Color(0xFFE7F1F8)

    // Semantic status colors — Dark (WCAG AA >= 4.5:1 paired with containers & surfaces)
    val DarkSuccess = Color(0xFF8CD9A8)
    val DarkSuccessContainer = Color(0xFF163825)
    val DarkWarning = Color(0xFFF4C553)
    val DarkWarningContainer = Color(0xFF3B2B08)
    val DarkError = Color(0xFFFFB4AB)
    val DarkErrorContainer = Color(0xFF4A1411)
    val DarkInfo = Color(0xFF94C5EB)
    val DarkInfoContainer = Color(0xFF132E42)
}

package com.uplift.app.core.designsystem

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Minimal Stage 1 Calm Energy palette shell (`docs/UI_UX_BRIEF.md` §4).
// Full color tokens, Inter typography, spacing/radius tokens, and shared components belong to Stage 2.
private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF2D6A4F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE5F1E8),
    onPrimaryContainer = Color(0xFF173B2D),
    secondary = Color(0xFF39845F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE5F2C6),
    onSecondaryContainer = Color(0xFF173B2D),
    background = Color(0xFFF7F8F4),
    onBackground = Color(0xFF17231D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF17231D),
    surfaceVariant = Color(0xFFF0F3ED),
    onSurfaceVariant = Color(0xFF59665E),
    outline = Color(0xFFDDE4DC),
    error = Color(0xFFB3261E),
    errorContainer = Color(0xFFFCE8E6),
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF91C9A2),
    onPrimary = Color(0xFF102218),
    primaryContainer = Color(0xFF263B2D),
    onPrimaryContainer = Color(0xFFF0F5EF),
    secondary = Color(0xFFC5E58B),
    onSecondary = Color(0xFF102218),
    background = Color(0xFF101914),
    onBackground = Color(0xFFF0F5EF),
    surface = Color(0xFF19251E),
    onSurface = Color(0xFFF0F5EF),
    surfaceVariant = Color(0xFF202E26),
    onSurfaceVariant = Color(0xFFC0CCC1),
    outline = Color(0xFF304137),
    error = Color(0xFFFFB4AB),
)

@Composable
fun UpliftTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}

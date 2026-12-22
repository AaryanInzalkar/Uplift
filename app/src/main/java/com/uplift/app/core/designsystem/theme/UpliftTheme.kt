package com.uplift.app.core.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import com.uplift.app.core.designsystem.tokens.DarkMaterialColorScheme
import com.uplift.app.core.designsystem.tokens.DarkUpliftExtendedColors
import com.uplift.app.core.designsystem.tokens.DefaultUpliftRadius
import com.uplift.app.core.designsystem.tokens.DefaultUpliftSpacing
import com.uplift.app.core.designsystem.tokens.LightMaterialColorScheme
import com.uplift.app.core.designsystem.tokens.LightUpliftExtendedColors
import com.uplift.app.core.designsystem.tokens.LocalUpliftColors
import com.uplift.app.core.designsystem.tokens.LocalUpliftRadius
import com.uplift.app.core.designsystem.tokens.LocalUpliftSpacing
import com.uplift.app.core.designsystem.tokens.UpliftExtendedColors
import com.uplift.app.core.designsystem.tokens.UpliftRadius
import com.uplift.app.core.designsystem.tokens.UpliftShapes
import com.uplift.app.core.designsystem.tokens.UpliftSpacing
import com.uplift.app.core.designsystem.tokens.UpliftTypography

/**
 * Convenience accessors for Uplift's Calm Energy design tokens.
 */
object UpliftTheme {
    val colors: UpliftExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalUpliftColors.current

    val spacing: UpliftSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalUpliftSpacing.current

    val radius: UpliftRadius
        @Composable
        @ReadOnlyComposable
        get() = LocalUpliftRadius.current
}

/**
 * Root theme applying Uplift's Calm Energy light/dark color schemes, typography, shapes,
 * spacing, and extended semantic colors.
 */
@Composable
fun UpliftTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkMaterialColorScheme else LightMaterialColorScheme
    val extendedColors = if (darkTheme) DarkUpliftExtendedColors else LightUpliftExtendedColors

    CompositionLocalProvider(
        LocalUpliftColors provides extendedColors,
        LocalUpliftSpacing provides DefaultUpliftSpacing,
        LocalUpliftRadius provides DefaultUpliftRadius,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = UpliftTypography,
            shapes = UpliftShapes,
            content = content,
        )
    }
}

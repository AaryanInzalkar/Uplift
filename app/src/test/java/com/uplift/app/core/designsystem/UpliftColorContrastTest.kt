package com.uplift.app.core.designsystem

import androidx.compose.ui.graphics.Color
import com.uplift.app.core.designsystem.tokens.DarkMaterialColorScheme
import com.uplift.app.core.designsystem.tokens.DarkUpliftExtendedColors
import com.uplift.app.core.designsystem.tokens.LightMaterialColorScheme
import com.uplift.app.core.designsystem.tokens.LightUpliftExtendedColors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies WCAG 2.2 luminance contrast ratios across all Calm Energy light and dark
 * semantic color pairings (`docs/UI_UX_BRIEF.md` §4.6, §13.1).
 */
class UpliftColorContrastTest {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrast(
        label: String,
        foreground: Color,
        background: Color,
        minimumRatio: Double = 4.5,
    ) {
        val ratio = contrastRatio(foreground, background)
        assertTrue(
            "$label contrast ratio %.2f:1 is below required %.1f:1".format(ratio, minimumRatio),
            ratio >= minimumRatio,
        )
    }

    @Test
    fun lightTheme_primaryAndBodyText_meetWcagAaAndAaa() {
        val c = LightUpliftExtendedColors
        val m = LightMaterialColorScheme

        assertContrast("Light textPrimary on background", c.textPrimary, c.background, 7.0)
        assertContrast("Light textPrimary on surface", c.textPrimary, c.surface, 7.0)
        assertContrast("Light textSecondary on background", c.textSecondary, c.background, 4.5)
        assertContrast("Light textSecondary on surface", c.textSecondary, c.surface, 4.5)
        assertContrast("Light textTertiary on background", c.textTertiary, c.background, 4.5)
        assertContrast("Light textTertiary on surface", c.textTertiary, c.surface, 4.5)
        assertContrast("Light onPrimary on primary", m.onPrimary, m.primary, 4.5)
        assertContrast("Light onPrimaryContainer on primaryContainer", m.onPrimaryContainer, m.primaryContainer, 4.5)
        assertContrast("Light onSecondaryContainer on secondaryContainer", m.onSecondaryContainer, m.secondaryContainer, 4.5)
        assertContrast("Light textPrimary on featuredSurface", c.textPrimary, c.featuredSurface, 7.0)
    }

    @Test
    fun lightTheme_statusColors_meetWcagAa() {
        val c = LightUpliftExtendedColors

        assertContrast("Light success on successContainer", c.success, c.successContainer, 4.5)
        assertContrast("Light warning on warningContainer", c.warning, c.warningContainer, 4.5)
        assertContrast("Light error on errorContainer", c.error, c.errorContainer, 4.5)
        assertContrast("Light info on infoContainer", c.info, c.infoContainer, 4.5)
    }

    @Test
    fun darkTheme_primaryAndBodyText_meetWcagAaAndAaa() {
        val c = DarkUpliftExtendedColors
        val m = DarkMaterialColorScheme

        assertContrast("Dark textPrimary on background", c.textPrimary, c.background, 7.0)
        assertContrast("Dark textPrimary on surface", c.textPrimary, c.surface, 7.0)
        assertContrast("Dark textSecondary on background", c.textSecondary, c.background, 4.5)
        assertContrast("Dark textSecondary on surface", c.textSecondary, c.surface, 4.5)
        assertContrast("Dark textTertiary on background", c.textTertiary, c.background, 4.5)
        assertContrast("Dark textTertiary on surface", c.textTertiary, c.surface, 4.5)
        assertContrast("Dark onPrimary on primary", m.onPrimary, m.primary, 4.5)
        assertContrast("Dark onPrimaryContainer on primaryContainer", m.onPrimaryContainer, m.primaryContainer, 4.5)
        assertContrast("Dark textPrimary on featuredSurface", c.textPrimary, c.featuredSurface, 7.0)
    }

    @Test
    fun darkTheme_statusColors_meetWcagAa() {
        val c = DarkUpliftExtendedColors

        assertContrast("Dark success on successContainer", c.success, c.successContainer, 4.5)
        assertContrast("Dark warning on warningContainer", c.warning, c.warningContainer, 4.5)
        assertContrast("Dark error on errorContainer", c.error, c.errorContainer, 4.5)
        assertContrast("Dark info on infoContainer", c.info, c.infoContainer, 4.5)
    }
}

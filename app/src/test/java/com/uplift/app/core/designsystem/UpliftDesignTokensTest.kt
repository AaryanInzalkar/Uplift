package com.uplift.app.core.designsystem

import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.extractInitials
import com.uplift.app.core.designsystem.tokens.DefaultUpliftRadius
import com.uplift.app.core.designsystem.tokens.DefaultUpliftSpacing
import com.uplift.app.core.designsystem.tokens.UpliftTypography
import com.uplift.app.core.designsystem.tokens.tabularNumbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpliftDesignTokensTest {

    @Test
    fun spacingGrid_uses4DpMultiplesAndAccessibleTargets() {
        val s = DefaultUpliftSpacing
        val gridValues = listOf(
            s.space1, s.space2, s.space3, s.space4,
            s.space5, s.space6, s.space8, s.space10, s.space12,
        )
        gridValues.forEach { dp ->
            assertEquals("Expected $dp to be a multiple of 4 dp", 0f, dp.value % 4f, 0.001f)
        }
        assertTrue(s.minTouchTarget.value >= 48f)
        assertTrue(s.buttonMinHeight.value in 52f..56f)
        assertTrue(s.minListRowHeight.value >= 64f)
    }

    @Test
    fun typographyScale_enforcesMinimum12SpFloorAndHierarchy() {
        val t = UpliftTypography
        val styles = listOf(
            t.displayLarge, t.headlineLarge, t.headlineMedium, t.headlineSmall,
            t.titleLarge, t.titleMedium, t.bodyLarge, t.bodyMedium,
            t.bodySmall, t.labelLarge, t.labelMedium,
        )
        styles.forEach { style ->
            assertTrue("Font size ${style.fontSize} below 12 sp floor", style.fontSize.value >= 12f)
            assertTrue("Line height ${style.lineHeight} must exceed font size ${style.fontSize}", style.lineHeight.value > style.fontSize.value)
        }
        assertTrue(t.displayLarge.fontSize.value > t.headlineLarge.fontSize.value)
        assertTrue(t.headlineLarge.fontSize.value > t.headlineMedium.fontSize.value)
        assertTrue(t.headlineMedium.fontSize.value > t.headlineSmall.fontSize.value)
        assertEquals("tnum", t.displayLarge.tabularNumbers().fontFeatureSettings)
    }

    @Test
    fun radiusAndAvatarTokens_matchDesignBrief() {
        val r = DefaultUpliftRadius
        assertEquals(8f, r.xs.value, 0.001f)
        assertEquals(12f, r.sm.value, 0.001f)
        assertEquals(16f, r.md.value, 0.001f)
        assertEquals(20f, r.lg.value, 0.001f)
        assertEquals(24f, r.xl.value, 0.001f)

        assertEquals(32f, UpliftAvatarSize.Small.dp.value, 0.001f)
        assertEquals(40f, UpliftAvatarSize.Medium.dp.value, 0.001f)
        assertEquals(48f, UpliftAvatarSize.Large.dp.value, 0.001f)
    }

    @Test
    fun extractInitials_handlesCommonAndEdgeCases() {
        assertEquals("?", extractInitials(""))
        assertEquals("?", extractInitials("   "))
        assertEquals("AR", extractInitials("Aarav Rao"))
        assertEquals("AK", extractInitials("  Aarav   Middle   Khan  "))
        assertEquals("MA", extractInitials("Maya"))
        assertEquals("Z", extractInitials("Z"))
    }
}

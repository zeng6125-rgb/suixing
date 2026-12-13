package com.suixing.agent.ui.theme

import androidx.compose.material3.contentColorFor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import com.suixing.agent.ui.drawer.resolvedDrawerContainerColor
import com.suixing.agent.ui.drawer.resolvedDrawerContentColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearancePaletteTest {
    @Test
    fun `Claude uses one typeface for body titles and UI labels while preserving the size setting`() {
        val normal = suixingTypography(3)
        val claude = suixingTypography(3, serif = true)
        assertEquals(FontFamily.Serif, claude.bodyMedium.fontFamily)
        assertEquals(FontFamily.Serif, claude.titleLarge.fontFamily)
        assertEquals(normal.bodyMedium.fontSize, claude.bodyMedium.fontSize)
        assertEquals(FontFamily.Serif, claude.labelLarge.fontFamily)
        assertEquals(normal.labelLarge.fontSize, claude.labelLarge.fontSize)
    }

    @Test
    fun `only light Claude uses the warm user bubble colour`() {
        // 用户给的截图：Claude 纸底 #FAF9F5 上的气泡是 #EAE4D5。
        // 其它配色与深色 Claude 不受影响，仍沿用 primaryContainer。
        assertEquals(Color(0xFFEAE4D5), AppearancePalette.CLAUDE.userBubbleColor(dark = false))
        assertEquals(null, AppearancePalette.CLAUDE.userBubbleColor(dark = true))
        for (palette in listOf(
            AppearancePalette.WALLPAPER,
            AppearancePalette.MIUIX,
        )) {
            for (dark in listOf(false, true)) {
                assertEquals("$palette dark=$dark", null, palette.userBubbleColor(dark))
            }
        }
    }

    @Test
    fun `saved palette ids retain their meaning and retired ids fall back to JAgent`() {
        // id 0（已移除的墨绿）、id 3（已移除的 Codex）与未知值都落到默认的 JAgent 配色；id 4 对应「MIUIX 默认」。
        assertEquals(AppearancePalette.CLAUDE, AppearancePalette.fromId(0))
        assertEquals(AppearancePalette.WALLPAPER, AppearancePalette.fromId(1))
        assertEquals(AppearancePalette.CLAUDE, AppearancePalette.fromId(2))
        assertEquals(AppearancePalette.CLAUDE, AppearancePalette.fromId(3))
        assertEquals(AppearancePalette.MIUIX, AppearancePalette.fromId(4))
        assertEquals(AppearancePalette.CLAUDE, AppearancePalette.fromId(99))
        assertEquals(3, AppearancePalette.entries.size)
    }

    @Test
    fun `miuix standalone theme resolves selected palette tokens in both light and dark`() {
        for (palette in AppearancePalette.entries) {
            for (dark in listOf(false, true)) {
                val scheme = resolvedScheme(UI_THEME_MIUIX, paletteMode = palette.id, dark = dark)
                assertEquals(palette.scheme(dark), scheme)
                val label = "MIUIX-$palette dark=$dark"
                val accentMin = if (palette == AppearancePalette.MIUIX) 3.0f else 4.5f
                val cardBg = if (palette == AppearancePalette.MIUIX) scheme.surface else scheme.surfaceContainerHighest
                assertContrast("$label body", scheme.onBackground, scheme.background)
                assertContrast("$label card", scheme.onSurface, cardBg)
                assertContrast("$label supporting text", scheme.onSurfaceVariant, cardBg)
                assertContrast("$label accent", scheme.primary, cardBg, minRatio = accentMin)
                assertContrast("$label button", scheme.onPrimary, scheme.primary, minRatio = accentMin)
                assertContrast("$label chip", scheme.onPrimaryContainer, scheme.primaryContainer)
            }
        }
    }

    @Test
    fun `new palettes keep main text and accents legible in light and dark`() {
        for (palette in listOf(AppearancePalette.CLAUDE, AppearancePalette.MIUIX)) {
            for (dark in listOf(false, true)) {
                val scheme = palette.scheme(dark)
                val label = "$palette dark=$dark"
                val accentMin = if (palette == AppearancePalette.MIUIX) 3.0f else 4.5f
                val cardBg = if (palette == AppearancePalette.MIUIX) scheme.surface else scheme.surfaceContainerHighest
                assertContrast("$label body", scheme.onBackground, scheme.background)
                assertContrast("$label card", scheme.onSurface, cardBg)
                assertContrast("$label supporting text", scheme.onSurfaceVariant, cardBg)
                assertContrast("$label accent", scheme.primary, cardBg, minRatio = accentMin)
                assertContrast("$label button", scheme.onPrimary, scheme.primary, minRatio = accentMin)
                assertContrast("$label chip", scheme.onPrimaryContainer, scheme.primaryContainer)
            }
        }
    }

    @Test
    fun `drawer content colour remains legible over custom MIUIX dark drawer surface`() {
        for (palette in AppearancePalette.entries) {
            for (dark in listOf(false, true)) {
                val scheme = resolvedScheme(UI_THEME_MIUIX, paletteMode = palette.id, dark = dark)
                val drawerBg = resolvedDrawerContainerColor(palette.drawerSurfaceColor(dark), scheme)
                val drawerFg = resolvedDrawerContentColor(scheme)
                assertContrast("$palette dark=$dark drawer", drawerFg, drawerBg)
            }
        }
        val miuixDarkScheme = AppearancePalette.MIUIX.scheme(dark = true)
        val miuixDarkDrawer = miuixDrawerSurface(dark = true)
        assertEquals(Color.Unspecified, miuixDarkScheme.contentColorFor(miuixDarkDrawer))
        assertEquals(miuixDarkScheme.onSurface, resolvedDrawerContentColor(miuixDarkScheme))
    }

    @Test
    fun `text field outlines maintain visible contrast against page and card surfaces`() {
        for (palette in AppearancePalette.entries) {
            for (dark in listOf(false, true)) {
                val scheme = palette.scheme(dark)
                val label = "$palette dark=$dark"
                assertContrast("$label outline vs background", scheme.outline, scheme.background, minRatio = 2.0f)
                assertContrast("$label outline vs card", scheme.outline, scheme.surfaceContainer, minRatio = 2.0f)
            }
        }
    }

    private fun assertContrast(label: String, foreground: Color, background: Color, minRatio: Float = 4.5f) {
        val first = foreground.luminance()
        val second = background.luminance()
        val ratio = (maxOf(first, second) + 0.05f) / (minOf(first, second) + 0.05f)
        assertTrue("$label contrast was $ratio", ratio >= minRatio)
    }

    @Test
    fun `suixingTypography and suixingShapes reuse cached instances across valid and fallback tiers`() {
        assertSame(suixingShapes(0), suixingShapes(0))
        assertSame(suixingShapes(1), SuixingShapes)
        assertSame(suixingShapes(1), suixingShapes(-1))
        assertSame(suixingShapes(1), suixingShapes(99))

        assertSame(suixingTypography(1), SuixingTypography)
        assertSame(suixingTypography(1, serif = false), suixingTypography(-2, serif = false))
        assertSame(suixingTypography(1, serif = true), suixingTypography(99, serif = true))
        assertSame(suixingTypography(3, serif = true), suixingTypography(3, serif = true))
    }

    @Test
    fun `resolveCachedWallpaperScheme reuses identical ColorScheme across config changes and rebuilds when palette shifts`() {
        val keyA = WallpaperPaletteKey(
            darkTheme = false,
            accent1 = 0xFF112233.toInt(),
            accent2 = 0xFF223344.toInt(),
            accent3 = 0xFF334455.toInt(),
            neutral1 = 0xFF445566.toInt(),
            neutral2 = 0xFF556677.toInt(),
        )
        val keyB = keyA.copy(accent1 = 0xFF667788.toInt())
        var builds = 0
        val first = resolveCachedWallpaperScheme(keyA) {
            builds++
            AppearancePalette.CLAUDE.scheme(dark = false).copy(primary = Color(0xFF112233))
        }
        val second = resolveCachedWallpaperScheme(keyA.copy()) {
            builds++
            AppearancePalette.CLAUDE.scheme(dark = false).copy(primary = Color(0xFF112233))
        }
        assertSame("same wallpaper fingerprint must reuse the exact ColorScheme instance", first, second)
        assertEquals(1, builds)

        val shifted = resolveCachedWallpaperScheme(keyB) {
            builds++
            AppearancePalette.CLAUDE.scheme(dark = false).copy(primary = Color(0xFF667788))
        }
        assertEquals(2, builds)
        assertEquals(Color(0xFF667788), shifted.primary)
        assertSame(first, resolveCachedWallpaperScheme(keyA) { error("cached wallpaper scheme must still hit") })
    }
}

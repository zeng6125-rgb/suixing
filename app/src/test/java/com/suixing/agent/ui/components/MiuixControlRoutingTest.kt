package com.suixing.agent.ui.components

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.theme.miuixScaledCorner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiuixControlRoutingTest {
    @Test
    fun `resolveThemedColor falls back when override is null or Unspecified`() {
        val fallback = Color(0xFF3482FF)
        val explicit = Color(0xFFE94634)
        assertEquals(fallback, resolveThemedColor(null, fallback))
        assertEquals(fallback, resolveThemedColor(Color.Unspecified, fallback))
        assertEquals(Color.Transparent, resolveThemedColor(Color.Transparent, fallback))
        assertEquals(explicit, resolveThemedColor(explicit, fallback))
    }

    @Test
    fun `miuix text button defaults to transparent container and aligned 12dp corner`() {
        val primary = Color(0xFF3482FF)
        val disabled = Color(0x61000000)
        val explicitFill = Color(0xFFEEEEEE)
        assertEquals(
            Color.Transparent,
            resolveTextButtonContainerColor(override = null, disabledOverride = null, enabled = true),
        )
        assertEquals(
            Color.Transparent,
            resolveTextButtonContainerColor(
                override = Color.Unspecified,
                disabledOverride = Color.Unspecified,
                enabled = false,
            ),
        )
        assertEquals(
            explicitFill,
            resolveTextButtonContainerColor(override = explicitFill, disabledOverride = null, enabled = true),
        )
        assertEquals(
            primary,
            resolveTextButtonContentColor(null, null, enabled = true, defaultInk = primary, disabledInk = disabled),
        )
        assertEquals(
            disabled,
            resolveTextButtonContentColor(
                primary,
                Color.Unspecified,
                enabled = false,
                defaultInk = primary,
                disabledInk = disabled,
            ),
        )
        assertEquals(12.dp, miuixScaledCorner(MIUIX_UNIFIED_BUTTON_CORNER_DP.dp, 1))
    }

    @Test
    fun `level slider step count and index mapping stay within bounds`() {
        assertEquals(0, levelSliderStepCount(1))
        assertEquals(0, levelSliderStepCount(2))
        assertEquals(2, levelSliderStepCount(4))
        assertEquals(3, levelSliderStepCount(5))

        assertEquals(0, levelSliderIndexFromValue(-0.4f, 4))
        assertEquals(0, levelSliderIndexFromValue(0.49f, 4))
        assertEquals(1, levelSliderIndexFromValue(0.51f, 4))
        assertEquals(2, levelSliderIndexFromValue(2.4f, 4))
        assertEquals(3, levelSliderIndexFromValue(2.6f, 4))
        assertEquals(3, levelSliderIndexFromValue(9.0f, 4))
    }

    @Test
    fun `popup card corners and menu insets stay proportional across MIUIX modes`() {
        assertEquals(20.dp, resolvedPopupCardCornerDp(useMiuix = false, useGlass = false))
        assertEquals(20.dp, resolvedPopupCardCornerDp(useMiuix = true, useGlass = false))
        assertEquals(24.dp, resolvedPopupCardCornerDp(useMiuix = true, useGlass = true))
        assertEquals(16.dp, ActionMenuStyle.HorizontalPadding)
        assertEquals(9.dp, resolvedMenuItemInnerHorizontalDp(totalHorizontal = ActionMenuStyle.HorizontalPadding, pressInset = 7.dp))
        assertEquals(13.dp, resolvedMenuItemInnerHorizontalDp(totalHorizontal = 20.dp, pressInset = 7.dp))
        assertEquals(20.dp, resolvedMenuItemInnerHorizontalDp(totalHorizontal = 20.dp, pressInset = 0.dp))
        assertEquals(0.dp, resolvedMenuItemInnerHorizontalDp(totalHorizontal = 4.dp, pressInset = 7.dp))
        assertEquals(8, MIUIX_MENU_CONTAINER_VERTICAL_PADDING_DP)
        assertEquals(44, MIUIX_MENU_ROW_MIN_HEIGHT_DP)
        assertEquals(32.dp, INLINE_ICON_RIPPLE * 2)
    }

    @Test
    fun `glass dropdown anchor routes left triggers left, right triggers right, and respects IME clearance`() {
        val bottomLeftTrigger = Rect(left = 48f, top = 1280f, right = 156f, bottom = 1388f)
        val imeSpec = resolveGlassDropdownAnchor(
            trigger = bottomLeftTrigger,
            windowWidthPx = 1080f,
            windowHeightPx = 2400f,
            safeTopPx = 120f,
            usableBottomPx = 1480f,
            safeMarginPx = 48f,
            gapPx = 24f,
            estimatedMenuWidthPx = 612f,
            nudgePx = 0f,
            anchorMode = GlassPopupAnchorMode.AutoSide,
            preferAbove = false,
            minAboveSpacePx = 360f,
            minBelowSpacePx = 360f,
            layoutDirection = LayoutDirection.Ltr,
        )
        assertTrue(imeSpec.openAbove)
        assertEquals(48f, imeSpec.virtualAnchor.left, 0.01f)
        assertEquals(1256f, imeSpec.virtualAnchor.bottom, 0.01f)
        assertTrue(imeSpec.virtualAnchor.center.x <= 540f)

        val rightTrigger = Rect(left = 920f, top = 120f, right = 1032f, bottom = 228f)
        val rightSpec = resolveGlassDropdownAnchor(
            trigger = rightTrigger,
            windowWidthPx = 1080f,
            windowHeightPx = 2400f,
            safeTopPx = 120f,
            usableBottomPx = 2352f,
            safeMarginPx = 48f,
            gapPx = 24f,
            estimatedMenuWidthPx = 564f,
            nudgePx = 0f,
            anchorMode = GlassPopupAnchorMode.AutoSide,
            preferAbove = true,
            minAboveSpacePx = 450f,
            minBelowSpacePx = 360f,
            layoutDirection = LayoutDirection.Ltr,
        )
        assertFalse(rightSpec.openAbove)
        assertEquals(1032f, rightSpec.virtualAnchor.right, 0.01f)
        assertEquals(252f, rightSpec.virtualAnchor.top, 0.01f)
        assertTrue(rightSpec.virtualAnchor.center.x > 540f)
    }

    @Test
    fun `composer scrim is suppressed when generation sheet uses glass popup`() {
        assertFalse(
            resolveGlassCardScrimOpen(
                useMiuix = true,
                useGlass = true,
                sheetOpen = true,
                menuOpen = false,
                approvalOpen = false,
            ),
        )
        assertTrue(
            resolveGlassCardScrimOpen(
                useMiuix = true,
                useGlass = false,
                sheetOpen = true,
                menuOpen = false,
                approvalOpen = false,
            ),
        )
        assertTrue(
            resolveGlassCardScrimOpen(
                useMiuix = false,
                useGlass = false,
                sheetOpen = false,
                menuOpen = true,
                approvalOpen = false,
            ),
        )
    }

    @Test
    fun `miuix settings margins match native SmallTitle and BasicComponent proportions`() {
        assertEquals(12.dp, SettingsStyle.MiuixPageMargin)
        assertEquals(16.dp, SettingsStyle.MiuixSectionIndent)
        assertEquals(28.dp, SettingsStyle.MiuixPageMargin + SettingsStyle.MiuixSectionIndent)
        assertEquals(8.dp, SettingsStyle.MiuixSectionVertical)
        assertEquals(16.dp, SettingsStyle.MiuixRowPadding)
        assertEquals(16.dp, SettingsStyle.PageMargin)
        assertEquals(0.dp, SettingsStyle.SectionIndent)
        assertEquals(12.dp, SettingsStyle.RowPadding)
    }
}

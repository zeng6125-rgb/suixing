package com.suixing.agent.ui.components

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMenuAlignmentTest {

    private fun resolve(
        trigger: Rect,
        windowWidthPx: Float = 1080f,
        windowHeightPx: Float = 2400f,
        safeTopPx: Float = 100f,
        usableBottomPx: Float = 2352f,
        safeMarginPx: Float = 48f,
        gapPx: Float = 24f,
        estimatedMenuWidthPx: Float = 660f,
        nudgePx: Float = 0f,
        anchorMode: GlassPopupAnchorMode = GlassPopupAnchorMode.AutoSide,
        preferAbove: Boolean = false,
        minAboveSpacePx: Float = 360f,
        minBelowSpacePx: Float = 360f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ): GlassDropdownAnchorSpec = resolveGlassDropdownAnchor(
        trigger = trigger,
        windowWidthPx = windowWidthPx,
        windowHeightPx = windowHeightPx,
        safeTopPx = safeTopPx,
        usableBottomPx = usableBottomPx,
        safeMarginPx = safeMarginPx,
        gapPx = gapPx,
        estimatedMenuWidthPx = estimatedMenuWidthPx,
        nudgePx = nudgePx,
        anchorMode = anchorMode,
        preferAbove = preferAbove,
        minAboveSpacePx = minAboveSpacePx,
        minBelowSpacePx = minBelowSpacePx,
        layoutDirection = layoutDirection,
    )

    @Test
    fun composerPlusAndApprovalExpandBottomLeftToTopRight() {
        val plus = resolve(trigger = Rect(left = 48f, top = 2120f, right = 156f, bottom = 2228f))
        assertTrue(plus.openAbove)
        assertTrue(plus.virtualAnchor.center.x <= 540f)
        assertEquals(48f, plus.virtualAnchor.left, 0.01f)
        assertEquals(2096f, plus.virtualAnchor.bottom, 0.01f)

        val approval = resolve(trigger = Rect(left = 156f, top = 2120f, right = 264f, bottom = 2228f))
        assertTrue(approval.openAbove)
        assertTrue(approval.virtualAnchor.center.x <= 540f)
        assertEquals(156f, approval.virtualAnchor.left, 0.01f)
        assertEquals(2096f, approval.virtualAnchor.bottom, 0.01f)
    }

    @Test
    fun composerMenusOpenUpwardAboveOpenIme() {
        val plusWithIme = resolve(
            trigger = Rect(left = 48f, top = 1360f, right = 156f, bottom = 1468f),
            usableBottomPx = 1500f,
        )
        assertTrue(plusWithIme.openAbove)
        assertTrue(plusWithIme.virtualAnchor.center.x <= 540f)
        assertEquals(1336f, plusWithIme.virtualAnchor.bottom, 0.01f)
    }

    @Test
    fun listViewportUsesTheLargerOfTheKeyboardClearanceAndBottomInset() {
        assertEquals(
            540,
            glassPopupAvailableHeightPx(
                windowHeightPx = 1200,
                safeTopPx = 60,
                safeBottomPx = 78,
                bottomClearancePx = 552,
                safeMarginPx = 24,
            ),
        )
        assertEquals(
            1014,
            glassPopupAvailableHeightPx(
                windowHeightPx = 1200,
                safeTopPx = 60,
                safeBottomPx = 78,
                bottomClearancePx = 40,
                safeMarginPx = 24,
            ),
        )
    }

    @Test
    fun topBarAndFilesRightIconsExpandTopRightToBottomLeft() {
        val files = resolve(trigger = Rect(left = 750f, top = 120f, right = 846f, bottom = 216f))
        assertFalse(files.openAbove)
        assertTrue(files.virtualAnchor.center.x > 540f)
        assertEquals(846f, files.virtualAnchor.right, 0.01f)
        assertEquals(240f, files.virtualAnchor.top, 0.01f)

        val topBarMore = resolve(trigger = Rect(left = 940f, top = 120f, right = 1044f, bottom = 216f))
        assertFalse(topBarMore.openAbove)
        assertTrue(topBarMore.virtualAnchor.center.x > 540f)
        assertEquals(1032f, topBarMore.virtualAnchor.right, 0.01f)
    }

    @Test
    fun fullWidthSelectorAlignsLeftEdge() {
        val fullWidth = resolve(trigger = Rect(left = 48f, top = 400f, right = 1032f, bottom = 520f))
        assertFalse(fullWidth.openAbove)
        assertTrue(fullWidth.virtualAnchor.center.x <= 540f)
        assertEquals(48f, fullWidth.virtualAnchor.left, 0.01f)
        assertEquals(544f, fullWidth.virtualAnchor.top, 0.01f)
    }

    @Test
    fun contextRingPinsRightScreenMarginAndOpensAbove() {
        val ring = resolve(
            trigger = Rect(left = 860f, top = 2140f, right = 932f, bottom = 2212f),
            estimatedMenuWidthPx = 732f,
            anchorMode = GlassPopupAnchorMode.ScreenRight,
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertTrue(ring.openAbove)
        assertTrue(ring.virtualAnchor.center.x > 540f)
        assertEquals(1032f, ring.virtualAnchor.right, 0.01f)
        assertEquals(2116f, ring.virtualAnchor.bottom, 0.01f)
    }

    @Test
    fun generationSheetNudgesLeftCenteredOverSelectorAndExpandsBottomLeftToTopRight() {
        val sheetCollapsed = resolve(
            trigger = Rect(left = 400f, top = 2130f, right = 760f, bottom = 2220f),
            estimatedMenuWidthPx = 708f,
            nudgePx = 96f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(),
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertTrue(sheetCollapsed.openAbove)
        assertTrue(sheetCollapsed.virtualAnchor.center.x <= 540f)
        assertEquals(304f, sheetCollapsed.virtualAnchor.left, 0.01f)
        assertEquals(2106f, sheetCollapsed.virtualAnchor.bottom, 0.01f)

        val sheetPicking = resolve(
            trigger = Rect(left = 400f, top = 2130f, right = 760f, bottom = 2220f),
            estimatedMenuWidthPx = 840f,
            nudgePx = 96f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(),
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertTrue(sheetPicking.openAbove)
        assertTrue(sheetPicking.virtualAnchor.center.x <= 540f)
        assertEquals(192f, sheetPicking.virtualAnchor.left, 0.01f)
    }

    @Test
    fun turnMetricsOpensAboveExceptWhenTooCloseToStatusBar() {
        val midScreen = resolve(
            trigger = Rect(left = 60f, top = 1100f, right = 240f, bottom = 1180f),
            estimatedMenuWidthPx = 732f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(),
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertTrue(midScreen.openAbove)
        assertTrue(midScreen.virtualAnchor.center.x <= 540f)
        assertEquals(60f, midScreen.virtualAnchor.left, 0.01f)
        assertEquals(1076f, midScreen.virtualAnchor.bottom, 0.01f)

        val nearTop = resolve(
            trigger = Rect(left = 60f, top = 220f, right = 240f, bottom = 300f),
            estimatedMenuWidthPx = 732f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(),
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertFalse(nearTop.openAbove)
        assertEquals(324f, nearTop.virtualAnchor.top, 0.01f)
    }

    @Test
    fun topBarContextEntryOpensBelowWithRightOriginWhenClamped() {
        val topBarContext = resolve(
            trigger = Rect(left = 720f, top = 120f, right = 816f, bottom = 216f),
            estimatedMenuWidthPx = 732f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(),
            preferAbove = false,
            minAboveSpacePx = 450f,
        )
        assertFalse(topBarContext.openAbove)
        assertTrue(topBarContext.virtualAnchor.center.x > 540f)
        assertEquals(1032f, topBarContext.virtualAnchor.right, 0.01f)
        assertEquals(240f, topBarContext.virtualAnchor.top, 0.01f)
    }

    @Test
    fun zeroBoundsGuardReturnsNonInvertedSafeRect() {
        val zero = resolve(trigger = Rect.Zero)
        assertTrue(zero.virtualAnchor.left <= zero.virtualAnchor.right)
        assertTrue(zero.virtualAnchor.top <= zero.virtualAnchor.bottom)
        assertFalse(zero.openAbove)

        val zeroWindow = resolve(
            trigger = Rect(left = 860f, top = 120f, right = 956f, bottom = 216f),
            windowWidthPx = 0f,
        )
        assertTrue(zeroWindow.virtualAnchor.top <= zeroWindow.virtualAnchor.bottom)
        assertFalse(zeroWindow.openAbove)
    }

    @Test
    fun composerPopupsFollowEachTriggerAtItsOwnHeight() {
        val plusButton = Rect(left = 102f, top = 2288f, right = 162f, bottom = 2348f)
        val genButton = Rect(left = 294f, top = 2247f, right = 838f, bottom = 2391f)

        val plusSpec = resolve(trigger = plusButton, estimatedMenuWidthPx = 612f)
        assertTrue(plusSpec.openAbove)
        assertEquals(2264f, plusSpec.virtualAnchor.bottom, 0.01f)
        assertEquals(102f, plusSpec.virtualAnchor.left, 0.01f)

        val genSpec = resolve(
            trigger = genButton,
            estimatedMenuWidthPx = 708f,
            nudgePx = 96f,
            anchorMode = GlassPopupAnchorMode.TriggerLeft(32.dp),
            preferAbove = true,
            minAboveSpacePx = 450f,
        )
        assertTrue(genSpec.openAbove)
        assertEquals(2223f, genSpec.virtualAnchor.bottom, 0.01f)
        assertEquals(198f, genSpec.virtualAnchor.left, 0.01f)
    }

    @Test
    fun wideAsymmetricFullWidthSelectorStaysLeftAnchored() {
        val asymmetricWide = Rect(left = 52f, top = 500f, right = 1032f, bottom = 640f)
        val spec = resolve(
            trigger = asymmetricWide,
            estimatedMenuWidthPx = 980f,
            anchorMode = GlassPopupAnchorMode.AutoSide,
            preferAbove = false,
        )
        assertFalse(spec.openAbove)
        assertTrue(spec.virtualAnchor.center.x <= 540f)
        assertEquals(52f, spec.virtualAnchor.left, 0.01f)
    }
}

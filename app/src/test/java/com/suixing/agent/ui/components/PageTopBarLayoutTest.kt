package com.suixing.agent.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTopBarLayoutTest {

    @Test
    fun `standard miuix top bar preserves spacious height and symmetric center`() {
        val metrics = miuixTopBarVerticalMetrics(
            collapsedHeightPx = 192, // ~64dp @3x
            desiredCenterY = 108,    // ~36dp @3x (centered in 72dp total with 8dp bottom spacer)
            navHeight = 144,
            titleHeight = 72,
            actionsHeight = 144,
            subtitleHeight = 0,
            minEdgeInsetPx = 12,
            subtitleGapPx = 6,
            subtitleBottomInsetPx = 24,
        )
        assertEquals(192, metrics.barHeight)
        assertEquals(108, metrics.centerY)
        assertTrue(metrics.centerY - 144 / 2 >= 12)
        assertTrue(metrics.centerY + 144 / 2 <= metrics.barHeight - 12)
    }

    @Test
    fun `subtitle pushes bar height cleanly below title without overlapping`() {
        val metrics = miuixTopBarVerticalMetrics(
            collapsedHeightPx = 192,
            desiredCenterY = 108,
            navHeight = 120,
            titleHeight = 80,
            actionsHeight = 120,
            subtitleHeight = 60,
            minEdgeInsetPx = 12,
            subtitleGapPx = 6,
            subtitleBottomInsetPx = 24,
        )
        assertEquals(108 + 40 + 6, metrics.subtitleY)
        assertEquals(108 + 40 + 6 + 60 + 24, metrics.barHeight)
    }

    @Test
    fun `oversized font scale raises centerY so controls never clip top or bottom`() {
        val metrics = miuixTopBarVerticalMetrics(
            collapsedHeightPx = 192,
            desiredCenterY = 108,
            navHeight = 144,
            titleHeight = 260,
            actionsHeight = 144,
            subtitleHeight = 0,
            minEdgeInsetPx = 12,
            subtitleGapPx = 6,
            subtitleBottomInsetPx = 24,
        )
        assertTrue(metrics.centerY - 260 / 2 >= 12)
        assertTrue(metrics.centerY + 260 / 2 + 12 <= metrics.barHeight)
    }

    @Test
    fun `page top bar action glyphs stay unified per theme`() {
        assertEquals(22, pageTopBarActionGlyphDp(useMiuix = true))
        assertEquals(20, pageTopBarActionGlyphDp(useMiuix = false))
    }

    @Test
    fun `page backdrop overlay and scroll transition only activate in miuix glass mode`() {
        assertTrue(pageBackdropOverlayActive(useMiuixGlass = true))
        assertFalse(pageBackdropOverlayActive(useMiuixGlass = false))

        assertFalse(pageBackdropScrolled(useMiuixGlass = false, canScrollBackward = false))
        assertFalse(pageBackdropScrolled(useMiuixGlass = false, canScrollBackward = true))
        assertFalse(pageBackdropScrolled(useMiuixGlass = false, canScrollBackward = false, verticalOverscrollOffsetPx = -24f))
        assertFalse(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false))
        assertFalse(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false, verticalOverscrollOffsetPx = -0.5f))
        assertFalse(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false, verticalOverscrollOffsetPx = 24f))
        assertTrue(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false, verticalOverscrollOffsetPx = -1.5f))
        assertTrue(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = true))
        assertTrue(isVerticalOverscrollFloated(-1.5f))
        assertFalse(isVerticalOverscrollFloated(-0.5f))
        assertTrue(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false, verticalOverscrolled = true))
        assertFalse(pageBackdropScrolled(useMiuixGlass = true, canScrollBackward = false, verticalOverscrolled = false))
    }

    @Test
    fun `resolveTopBarScrolled short-circuits scroll provider when glass is off or already overscrolled`() {
        var calls = 0
        assertFalse(resolveTopBarScrolled(useGlass = false, verticalOverscrolled = false) { calls++; true })
        assertFalse(resolveTopBarScrolled(useGlass = false, verticalOverscrolled = true) { calls++; true })
        assertEquals(0, calls)

        assertTrue(resolveTopBarScrolled(useGlass = true, verticalOverscrolled = true) { calls++; false })
        assertEquals(0, calls)

        assertFalse(resolveTopBarScrolled(useGlass = true, verticalOverscrolled = false) { calls++; false })
        assertTrue(resolveTopBarScrolled(useGlass = true, verticalOverscrolled = false) { calls++; true })
        assertEquals(2, calls)
    }
}

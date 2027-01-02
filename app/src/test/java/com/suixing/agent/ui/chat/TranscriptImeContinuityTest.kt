package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.ui.unit.IntSize
import com.suixing.agent.ui.components.ImeTransitionCoordinator
import com.suixing.agent.ui.components.imeFrameHeldPx
import com.suixing.agent.ui.components.imeFrameLayoutPx
import io.mockk.every
import io.mockk.mockk
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Simulates a top-anchored LazyColumn coupled with [ImeTransitionCoordinator] and
 * [TranscriptImeMotionState], asserting exact pixel continuity (0px jump) across open,
 * close, spring overshoot, mid-flight reversal, short/medium/long chats, near-bottom
 * readers, streaming/send, and EmptyHero.
 */
class TranscriptImeContinuityTest {
    private class SimulatedTranscript(
        val fullViewportHeightPx: Int = 2200,
        val navBarPx: Int = 80,
        val beforePaddingPx: Int = 200,
        val afterPaddingPx: Int = 300,
        val spacingPx: Int = 36,
        itemHeights: List<Int>,
        initialScrollPx: Int = 0,
    ) {
        val items = itemHeights.toMutableList()
        val coordinator = ImeTransitionCoordinator()
        val motion = TranscriptImeMotionState()
        var layoutHeightPx = fullViewportHeightPx
        var scrollPx = 0
        var lastTranslationY = 0f
        var stickToBottom = true
        var latestRequestGeneration = 0L

        init {
            scrollPx = initialScrollPx.coerceIn(0, maxScrollPx(layoutHeightPx))
        }

        val totalContentHeightPx: Int
            get() {
                if (items.isEmpty()) return beforePaddingPx + afterPaddingPx
                val itemsSum = items.sum() + spacingPx * (items.size - 1)
                return beforePaddingPx + itemsSum + afterPaddingPx
            }

        fun maxScrollPx(viewportHeight: Int): Int =
            (totalContentHeightPx - viewportHeight).coerceAtLeast(0)

        fun canScrollForward(): Boolean = scrollPx < maxScrollPx(layoutHeightPx)

        fun itemTopInContent(index: Int): Int {
            var y = 0
            for (i in 0 until index) {
                y += items[i] + spacingPx
            }
            return y
        }

        fun visualTopOfItem(index: Int): Float =
            beforePaddingPx + itemTopInContent(index) - scrollPx + lastTranslationY

        fun visualContentBottom(): Float =
            totalContentHeightPx - scrollPx + lastTranslationY

        fun layoutInfo(): LazyListLayoutInfo {
            val visible = mutableListOf<LazyListItemInfo>()
            var y = 0
            for (i in items.indices) {
                val h = items[i]
                val offset = y - scrollPx
                val viewportTop = beforePaddingPx + offset
                val viewportBottom = viewportTop + h
                if (viewportBottom > 0 && viewportTop < layoutHeightPx) {
                    val info = mockk<LazyListItemInfo>(relaxed = true) {
                        every { index } returns i
                        every { key } returns "row-$i"
                        every { this@mockk.offset } returns offset
                        every { size } returns h
                    }
                    visible += info
                }
                y += h + spacingPx
            }
            return mockk(relaxed = true) {
                every { visibleItemsInfo } returns visible
                every { totalItemsCount } returns items.size
                every { viewportSize } returns IntSize(1080, layoutHeightPx)
                every { beforeContentPadding } returns beforePaddingPx
                every { afterContentPadding } returns afterPaddingPx
                every { mainAxisItemSpacing } returns spacingPx
            }
        }

        /** Runs one combined coordinator -> measure -> draw frame. */
        fun step(rawPx: Int, sourcePx: Int, targetPx: Int, frozen: Boolean = false) {
            val packed = coordinator.update(rawPx, sourcePx, targetPx, frozen)
            val liveIme = imeFrameHeldPx(packed)
            val layoutIme = imeFrameLayoutPx(packed)
            val nextPadPx = (layoutIme - navBarPx).coerceAtLeast(0)
            val prevPadPx = motion.lastLayoutPadPx

            if (nextPadPx > prevPadPx) {
                val preLayout = layoutInfo()
                val last = preLayout.visibleItemsInfo.lastOrNull()
                val contentBottom = if (last == null) {
                    0
                } else {
                    preLayout.beforeContentPadding + last.offset + last.size + preLayout.afterContentPadding
                }
                val commit = motion.planShrinkCommit(
                    nextPadPx = nextPadPx,
                    viewportHeightPx = preLayout.viewportSize.height,
                    contentBottomPx = contentBottom,
                    stickToBottom = stickToBottom,
                    canScrollForward = canScrollForward(),
                    hasVisibleItems = last != null,
                    isLastItemVisible = last != null && last.index == preLayout.totalItemsCount - 1,
                )
                val nextHeight = fullViewportHeightPx - nextPadPx
                when (commit) {
                    TranscriptImeShrinkCommit.None -> {
                        layoutHeightPx = nextHeight
                        scrollPx = scrollPx.coerceIn(0, maxScrollPx(layoutHeightPx))
                    }
                    TranscriptImeShrinkCommit.ScrollToBottom -> {
                        layoutHeightPx = nextHeight
                        scrollPx = maxScrollPx(layoutHeightPx)
                    }
                    is TranscriptImeShrinkCommit.ScrollForwardBy -> {
                        val target = findForwardScrollTarget(preLayout, commit.deltaPx)
                        layoutHeightPx = nextHeight
                        if (target != null) {
                            val targetScroll = itemTopInContent(target.first) + target.second
                            scrollPx = targetScroll.coerceIn(0, maxScrollPx(layoutHeightPx))
                        }
                    }
                }
            } else if (nextPadPx < prevPadPx) {
                val preLayout = layoutInfo()
                layoutHeightPx = fullViewportHeightPx - nextPadPx
                // Compose LazyList clamps scroll back when expanding past content end.
                scrollPx = scrollPx.coerceIn(0, maxScrollPx(layoutHeightPx))
                val postLayout = layoutInfo()
                val shiftBackPx = computeExpandShiftBackPx(preLayout, postLayout)
                motion.onLayoutExpanded(nextPadPx, shiftBackPx, latestRequestGeneration)
            }

            val maxShift = transcriptImeExtraPadPx(navBarPx, liveIme, layoutIme)
            lastTranslationY = if (maxShift > 0) {
                val layout = layoutInfo()
                val last = layout.visibleItemsInfo.lastOrNull()
                val contentBottom = if (last == null) {
                    0
                } else {
                    layout.beforeContentPadding + last.offset + last.size + layout.afterContentPadding
                }
                motion.computeTranslationY(
                    viewportHeightPx = layout.viewportSize.height,
                    contentBottomPx = contentBottom,
                    maxShiftPx = maxShift,
                    stickToBottom = stickToBottom,
                    canScrollForward = canScrollForward(),
                    hasVisibleItems = last != null,
                    isLastItemVisible = last != null && last.index == layout.totalItemsCount - 1,
                    latestRequestGeneration = latestRequestGeneration,
                )
            } else {
                motion.onAnimationIdle()
                0f
            }
        }
    }

    @Test
    fun `long chat at bottom has zero discontinuity across full open overshoot and close`() {
        val sim = SimulatedTranscript(
            itemHeights = List(30) { 200 },
            initialScrollPx = 100_000,
        )
        sim.stickToBottom = true
        assertEquals(2200f, sim.visualContentBottom(), 0.01f)

        // Open 0 -> 900 with spring overshoot -> settled onEnd.
        val openFrames = listOf(
            Triple(0, 0, 900),
            Triple(60, 0, 900),
            Triple(180, 0, 900),
            Triple(420, 0, 900),
            Triple(720, 0, 900),
            Triple(900, 0, 900),
            Triple(914, 0, 900),
            Triple(903, 0, 900),
            Triple(900, 900, 900),
        )
        for ((raw, src, tgt) in openFrames) {
            sim.step(raw, src, tgt)
            val expectedBottom = 2200f - (raw.coerceAtMost(900) - 80).coerceAtLeast(0)
            assertEquals("open frame raw=$raw src=$src tgt=$tgt", expectedBottom, sim.visualContentBottom(), 0.5f)
        }
        assertEquals(1380, sim.layoutHeightPx)
        assertEquals(0f, sim.lastTranslationY, 0.01f)

        // Close 900 -> 0 with frame-0 raw=900 and rebound near 0 -> settled onEnd.
        val closeFrames = listOf(
            Triple(900, 900, 0),
            Triple(860, 900, 0),
            Triple(620, 900, 0),
            Triple(310, 900, 0),
            Triple(80, 900, 0),
            Triple(20, 900, 0),
            Triple(0, 900, 0),
            Triple(5, 900, 0),
            Triple(0, 0, 0),
        )
        var minRaw = 900
        for ((raw, src, tgt) in closeFrames) {
            sim.step(raw, src, tgt)
            minRaw = minOf(minRaw, raw)
            val expectedBottom = 2200f - (minRaw - 80).coerceAtLeast(0)
            assertEquals("close frame raw=$raw src=$src tgt=$tgt", expectedBottom, sim.visualContentBottom(), 0.5f)
        }
        assertEquals(2200, sim.layoutHeightPx)
        assertEquals(0f, sim.lastTranslationY, 0.01f)
    }

    @Test
    fun `bottom push-up works immediately when visually at bottom even if stickToBottom is false`() {
        val sim = SimulatedTranscript(
            itemHeights = List(30) { 200 },
            initialScrollPx = 100_000,
        )
        // Simulates user scrolling to bottom <420ms ago, allowBottomResume=false, or autoFollow=false.
        sim.stickToBottom = false
        assertFalse(sim.canScrollForward())

        for (raw in listOf(0, 140, 480, 820, 900)) {
            sim.step(raw, sourcePx = 0, targetPx = 900)
            val expectedBottom = 2200f - (raw - 80).coerceAtLeast(0)
            assertEquals("open with stickToBottom=false raw=$raw", expectedBottom, sim.visualContentBottom(), 0.5f)
        }
        // Settled open MUST commit bottom position with 0px snap back behind keyboard!
        sim.step(900, sourcePx = 900, targetPx = 900)
        assertEquals(1380f, sim.visualContentBottom(), 0.5f)
        assertFalse(sim.canScrollForward())

        // Closing with stickToBottom still false also has 0px jump on frame 0/1 through end!
        for (raw in listOf(900, 880, 500, 120, 0)) {
            sim.step(raw, sourcePx = 900, targetPx = 0)
            val expectedBottom = 2200f - (raw - 80).coerceAtLeast(0)
            assertEquals("close with stickToBottom=false raw=$raw", expectedBottom, sim.visualContentBottom(), 0.5f)
        }
        sim.step(0, sourcePx = 0, targetPx = 0)
        assertEquals(2200f, sim.visualContentBottom(), 0.5f)
    }

    @Test
    fun `near-bottom history reader has zero snap on close and exact return on mid-flight reversal`() {
        val sim = SimulatedTranscript(
            itemHeights = List(30) { 200 },
            initialScrollPx = 100_000,
        )
        // Settle open first, then scroll UP 200px (reading near bottom, stickToBottom=false).
        sim.step(900, 900, 900)
        sim.stickToBottom = false
        sim.scrollPx = sim.maxScrollPx(1380) - 200
        assertTrue(sim.canScrollForward())
        val preCloseAnchorTop = sim.visualTopOfItem(25)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)

        // Close frame 0 (raw=900, layout expands 1380 -> 2200, LazyList pulls back 620px):
        // visual position MUST NOT JUMP!
        sim.step(900, sourcePx = 900, targetPx = 0)
        assertEquals(preCloseAnchorTop, sim.visualTopOfItem(25), 0.5f)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)

        // While keyboard drops 900 -> 700 (extraPad 820 -> 620), content stays pinned while bottom 200px uncovers.
        sim.step(760, sourcePx = 900, targetPx = 0)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)
        sim.step(700, sourcePx = 900, targetPx = 0)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)

        // Below 700 (extraPad < 620), bottom rides down smoothly with keyboard to 450 (extraPad=370 -> bottom=1830).
        sim.step(450, sourcePx = 900, targetPx = 0)
        assertEquals(1830f, sim.visualContentBottom(), 0.5f)

        // Mid-flight reversal back to open (450 -> 900, even with source==target==900 after onEnd)!
        sim.step(600, sourcePx = 900, targetPx = 900)
        assertEquals(1680f, sim.visualContentBottom(), 0.5f)
        sim.step(700, sourcePx = 900, targetPx = 900)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)
        sim.step(840, sourcePx = 900, targetPx = 900)
        assertEquals(1580f, sim.visualContentBottom(), 0.5f)

        // Settled open returns to exact pre-close position (1580f), NOT 1380f!
        sim.step(900, sourcePx = 900, targetPx = 900)
        assertEquals(preCloseAnchorTop, sim.visualTopOfItem(25), 1.0f)
        assertEquals(1580f, sim.visualContentBottom(), 1.0f)
    }

    @Test
    fun `mid-history reader stays completely pinned during open settled and close`() {
        val sim = SimulatedTranscript(
            itemHeights = List(40) { 200 },
            initialScrollPx = 2000,
        )
        sim.stickToBottom = false
        val initialTop = sim.visualTopOfItem(10)

        for (raw in listOf(0, 200, 600, 900)) {
            sim.step(raw, sourcePx = 0, targetPx = 900)
            assertEquals(initialTop, sim.visualTopOfItem(10), 0.5f)
        }
        sim.step(900, sourcePx = 900, targetPx = 900)
        assertEquals(initialTop, sim.visualTopOfItem(10), 0.5f)

        for (raw in listOf(900, 500, 100, 0)) {
            sim.step(raw, sourcePx = 900, targetPx = 0)
            assertEquals(initialTop, sim.visualTopOfItem(10), 0.5f)
        }
        sim.step(0, sourcePx = 0, targetPx = 0)
        assertEquals(initialTop, sim.visualTopOfItem(10), 0.5f)
    }

    @Test
    fun `short chat stays fixed and medium chat lifts only by keyboard overlap`() {
        // Short chat: 200 + 200 + 36 + 200 + 300 = 936px (< 1380px open viewport).
        val shortSim = SimulatedTranscript(itemHeights = listOf(200, 200))
        shortSim.stickToBottom = false
        val shortTop = shortSim.visualTopOfItem(0)
        for (raw in listOf(0, 450, 900)) {
            shortSim.step(raw, 0, 900)
            assertEquals(shortTop, shortSim.visualTopOfItem(0), 0.5f)
        }
        shortSim.step(900, 900, 900)
        assertEquals(shortTop, shortSim.visualTopOfItem(0), 0.5f)
        for (raw in listOf(900, 450, 0)) {
            shortSim.step(raw, 900, 0)
            assertEquals(shortTop, shortSim.visualTopOfItem(0), 0.5f)
        }

        // Medium chat: total = 200 + (5*200 + 4*36) + 300 = 1644px (between 1380 and 2200).
        val medSim = SimulatedTranscript(itemHeights = List(5) { 200 })
        medSim.stickToBottom = false
        assertEquals(1644, medSim.totalContentHeightPx)
        // At raw=500 (extra=420, kb top=1780 > 1644): no shift yet!
        medSim.step(500, 0, 900)
        assertEquals(1644f, medSim.visualContentBottom(), 0.5f)
        // At raw=700 (extra=620, kb top=1580 < 1644): lifts by 64px to 1580!
        medSim.step(700, 0, 900)
        assertEquals(1580f, medSim.visualContentBottom(), 0.5f)
        // At raw=900 (extra=820, kb top=1380): lifts by 264px to 1380!
        medSim.step(900, 0, 900)
        assertEquals(1380f, medSim.visualContentBottom(), 0.5f)
        // Settled open commits exact 264px scroll!
        medSim.step(900, 900, 900)
        assertEquals(1380f, medSim.visualContentBottom(), 0.5f)
        // Close glides smoothly 1380 -> 1644 and stops at 1644!
        medSim.step(900, 900, 0)
        assertEquals(1380f, medSim.visualContentBottom(), 0.5f)
        medSim.step(700, 900, 0)
        assertEquals(1580f, medSim.visualContentBottom(), 0.5f)
        medSim.step(500, 900, 0)
        assertEquals(1644f, medSim.visualContentBottom(), 0.5f)
        medSim.step(0, 0, 0)
        assertEquals(1644f, medSim.visualContentBottom(), 0.5f)
    }

    @Test
    fun `non animated keyboard toolbar growth keeps bottom pinned`() {
        val sim = SimulatedTranscript(
            itemHeights = List(20) { 200 },
            initialScrollPx = 100_000,
        )
        sim.stickToBottom = false
        sim.step(900, 900, 900)
        assertEquals(1380f, sim.visualContentBottom(), 0.5f)

        // Keyboard suggestion/emoji toolbar expands 900 -> 1040 without animation.
        sim.step(1040, 900, 900)
        assertEquals(1240, sim.layoutHeightPx)
        assertEquals(1240f, sim.visualContentBottom(), 0.5f)
    }

    @Test
    fun `short empty screen stays between the toolbar and composer while IME settles`() {
        val coordinator = ImeTransitionCoordinator()
        val top = 158
        val nav = 22
        val natural = 612
        val composer = 180
        fun heroTop(raw: Int, source: Int, target: Int): Int {
            val frame = coordinator.update(raw, source, target, frozen = false)
            val live = imeFrameHeldPx(frame)
            val space = 1280 - top - emptyHeroBottomPx(composer, nav, live)
            val visible = natural.coerceAtMost(space)
            val y = top + (space - visible) / 2
            assertTrue("avatar behind toolbar at $raw: $y", y >= top)
            assertTrue("suggestions covered by composer at $raw", y + visible <= 1280 - composer - maxOf(nav, live))
            return y
        }
        val initial = heroTop(0, 0, 0)
        val opening = listOf(100, 260, 380, 450, 506, 528, 536).map { heroTop(it, 0, 528) }
        assertEquals(opening.sortedDescending(), opening)
        assertEquals(top, opening.last())
        assertEquals(opening.last(), heroTop(528, 528, 528))
        assertEquals(top, heroTop(528, 528, 0))
        assertEquals(initial, heroTop(0, 0, 0))
    }

    @Test
    fun `empty hero visual center stays continuous across open overshoot close and reversal`() {
        val coordinator = ImeTransitionCoordinator()
        val fullH = 2200f
        val navBarPx = 80
        val topPad = 240f
        val bottomPad = 360f

        fun visualCenterY(raw: Int, src: Int, tgt: Int): Float {
            val packed = coordinator.update(raw, src, tgt, frozen = false)
            val live = imeFrameHeldPx(packed)
            return (topPad + fullH - emptyHeroBottomPx(bottomPad.toInt(), navBarPx, live)) / 2f
        }

        val expectedClosed = (topPad + fullH - bottomPad - navBarPx) / 2f
        assertEquals(expectedClosed, visualCenterY(0, 0, 0), 0.01f)

        // Open 0 -> 900 with overshoot -> settled.
        var prev = expectedClosed
        for ((raw, src, tgt) in listOf(
            Triple(0, 0, 900),
            Triple(200, 0, 900),
            Triple(500, 0, 900),
            Triple(900, 0, 900),
            Triple(912, 0, 900),
            Triple(900, 900, 900),
        )) {
            val center = visualCenterY(raw, src, tgt)
            val expected = expectedClosed - (raw.coerceAtMost(900) - navBarPx).coerceAtLeast(0) / 2f
            assertEquals("hero open raw=$raw", expected, center, 0.01f)
            assertTrue(center <= prev + 0.01f)
            prev = center
        }

        // Close 900 -> 450 -> reverse -> 900 -> close -> 0.
        assertEquals(expectedClosed - 410f, visualCenterY(900, 900, 0), 0.01f)
        assertEquals(expectedClosed - 185f, visualCenterY(450, 900, 0), 0.01f)
        assertEquals(expectedClosed - 260f, visualCenterY(600, 900, 900), 0.01f)
        assertEquals(expectedClosed - 410f, visualCenterY(900, 900, 900), 0.01f)
        assertEquals(expectedClosed - 410f, visualCenterY(900, 900, 0), 0.01f)
        assertEquals(expectedClosed, visualCenterY(0, 0, 0), 0.01f)
    }

    @Test
    fun `isTranscriptVisuallyAtBottom handles tolerance and last-item visibility accurately`() {
        assertTrue(isTranscriptVisuallyAtBottom(2200, 2200, canScrollForward = false, hasVisibleItems = true))
        assertTrue(isTranscriptVisuallyAtBottom(2200, 2206, canScrollForward = true, hasVisibleItems = true, isLastItemVisible = true))
        assertFalse(isTranscriptVisuallyAtBottom(2200, 2220, canScrollForward = true, hasVisibleItems = true, isLastItemVisible = true))
        assertFalse(isTranscriptVisuallyAtBottom(2200, 2200, canScrollForward = true, hasVisibleItems = true, isLastItemVisible = false))
        assertFalse(isTranscriptVisuallyAtBottom(2200, 0, canScrollForward = false, hasVisibleItems = false))
    }

    @Test
    fun `findForwardScrollTarget handles item spacing gaps accurately`() {
        val items = listOf(
            mockk<LazyListItemInfo>(relaxed = true) {
                every { index } returns 42
                every { offset } returns -50
                every { size } returns 300
            },
            mockk<LazyListItemInfo>(relaxed = true) {
                every { index } returns 43
                every { offset } returns 286
                every { size } returns 300
            },
            mockk<LazyListItemInfo>(relaxed = true) {
                every { index } returns 44
                every { offset } returns 622
                every { size } returns 300
            },
        )
        val layout = mockk<LazyListLayoutInfo>(relaxed = true) {
            every { visibleItemsInfo } returns items
            every { mainAxisItemSpacing } returns 36
        }
        // 600 falls inside the 36px gap after item 43 (286 + 300 = 586, next item at 622).
        assertEquals(43 to 314, findForwardScrollTarget(layout, 600))
        // 622 lands exactly on item 44 offset 0.
        assertEquals(44 to 0, findForwardScrollTarget(layout, 622))
    }

    @Test
    fun `send from mid-history during keyboard close does not pop translationY upward`() {
        val motion = TranscriptImeMotionState()
        motion.onLayoutExpanded(
            nextPadPx = 0,
            shiftBackPx = 0,
            latestRequestGeneration = 1L,
            startedAtBottom = false,
        )
        // Glide reaches bottom (!canScrollForward) while keyboard is still 350px above bottom.
        val shift = motion.computeTranslationY(
            viewportHeightPx = 2200,
            contentBottomPx = 2200,
            maxShiftPx = 350,
            stickToBottom = true,
            canScrollForward = false,
            hasVisibleItems = true,
            isLastItemVisible = true,
            latestRequestGeneration = 2L,
        )
        assertEquals(0f, shift, 0.01f)
    }
}

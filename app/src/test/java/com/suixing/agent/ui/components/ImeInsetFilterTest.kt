package com.suixing.agent.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ImeInsetFilterTest {
    @Test fun `opening and closing retain every pixel and reach zero`() {
        val filter = ImeInsetFilter()
        for (px in 0..100) assertEquals(px, filter.update(px, 100, false))
        for (px in 100 downTo 0) assertEquals(px, filter.update(px, 0, false))
    }

    @Test fun `rebound cannot overshoot the target or reverse an animation`() {
        val filter = ImeInsetFilter()
        assertEquals(90, filter.update(90, 100, false))
        assertEquals(90, filter.update(88, 100, false))
        assertEquals(100, filter.update(105, 100, false))
        assertEquals(100, filter.update(98, 100, false))
        assertEquals(95, filter.update(95, 0, false))
        assertEquals(95, filter.update(98, 0, false))
        assertEquals(0, filter.update(0, 0, false))
    }

    @Test fun `a quick reversal accepts the first pixel instead of waiting for a threshold`() {
        val filter = ImeInsetFilter()
        assertEquals(80, filter.update(80, 100, false))
        assertEquals(79, filter.update(79, 0, false))
        assertEquals(80, filter.update(80, 120, false))
    }

    @Test fun `selection freeze retains the inset then follows the current target`() {
        val filter = ImeInsetFilter()
        assertEquals(100, filter.update(100, 100, false))
        assertEquals(100, filter.update(300, 300, true))
        assertEquals(99, filter.update(99, 0, false))
    }

    @Test fun `non animated height updates and settled dismissals sync without target lag`() {
        val filter = ImeInsetFilter()
        assertEquals(900, filter.update(900, 900, frozen = false, animating = false))
        // Keyboard strip toggles taller or shorter without an animation target update.
        assertEquals(1040, filter.update(1040, 900, frozen = false, animating = false))
        assertEquals(780, filter.update(780, 900, frozen = false, animating = false))
        // Aborted or settled dismiss with stale non-zero target snaps cleanly when animating=false.
        assertEquals(0, filter.update(0, 900, frozen = false, animating = false))
    }

    @Test fun `navBarExcludingImePx subtracts ime overlap and clamps at zero`() {
        assertEquals(72, navBarExcludingImePx(72, 0))
        assertEquals(42, navBarExcludingImePx(72, 30))
        assertEquals(0, navBarExcludingImePx(72, 72))
        assertEquals(0, navBarExcludingImePx(72, 900))
        assertEquals(0, navBarExcludingImePx(-10, 0))
        assertEquals(72, navBarExcludingImePx(72, -5))
    }

    @Test fun `coordinator keeps layout pinned at zero through open spring overshoot until onEnd`() {
        val coordinator = ImeTransitionCoordinator()
        // Idle closed.
        var frame = coordinator.update(rawPx = 0, sourcePx = 0, targetPx = 0, frozen = false)
        assertEquals(0, imeFrameHeldPx(frame))
        assertEquals(0, imeFrameReservePx(frame))
        assertEquals(0, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))

        // Open animation frames including hitting target early and spring overshoot (900 -> 915 -> 904 -> 900).
        for (raw in listOf(0, 120, 450, 880, 900, 915, 904, 900)) {
            frame = coordinator.update(rawPx = raw, sourcePx = 0, targetPx = 900, frozen = false)
            assertEquals("held clamped at target for raw=$raw", raw.coerceAtMost(900), imeFrameHeldPx(frame))
            assertEquals("reserve stays 900 during open for raw=$raw", 900, imeFrameReservePx(frame))
            assertEquals("layout must not snap early on overshoot raw=$raw", 0, imeFrameLayoutPx(frame))
            assertEquals(true, imeFrameAnimating(frame))
        }

        // onEnd equates source == target == 900 and commits layout once.
        frame = coordinator.update(rawPx = 900, sourcePx = 900, targetPx = 900, frozen = false)
        assertEquals(900, imeFrameHeldPx(frame))
        assertEquals(900, imeFrameReservePx(frame))
        assertEquals(900, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))
    }

    @Test fun `coordinator keeps close smooth through rebound and mid-flight reversals`() {
        val coordinator = ImeTransitionCoordinator()
        coordinator.update(rawPx = 900, sourcePx = 900, targetPx = 900, frozen = false)

        // Close starts: frame 0 still has raw=900, source=900, target=0.
        var frame = coordinator.update(rawPx = 900, sourcePx = 900, targetPx = 0, frozen = false)
        assertEquals(900, imeFrameHeldPx(frame))
        assertEquals(900, imeFrameReservePx(frame))
        assertEquals(0, imeFrameLayoutPx(frame))
        assertEquals(true, imeFrameAnimating(frame))

        // Mid-close descent + rebound near zero.
        for ((raw, expectedHeld) in listOf(600 to 600, 200 to 200, 0 to 0, 6 to 0, 0 to 0)) {
            frame = coordinator.update(rawPx = raw, sourcePx = 900, targetPx = 0, frozen = false)
            assertEquals(expectedHeld, imeFrameHeldPx(frame))
            assertEquals(900, imeFrameReservePx(frame))
            assertEquals(0, imeFrameLayoutPx(frame))
            assertEquals(true, imeFrameAnimating(frame))
        }

        // onEnd settles cleanly at 0.
        frame = coordinator.update(rawPx = 0, sourcePx = 0, targetPx = 0, frozen = false)
        assertEquals(0, imeFrameHeldPx(frame))
        assertEquals(0, imeFrameReservePx(frame))
        assertEquals(0, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))

        // Open -> mid-flight reversal to close where cancelled animation's onEnd equated source == target == 0.
        coordinator.update(rawPx = 450, sourcePx = 0, targetPx = 900, frozen = false)
        for (raw in listOf(430, 300, 120)) {
            frame = coordinator.update(rawPx = raw, sourcePx = 0, targetPx = 0, frozen = false)
            assertEquals(raw, imeFrameHeldPx(frame))
            assertEquals(900, imeFrameReservePx(frame))
            assertEquals(0, imeFrameLayoutPx(frame))
            assertEquals(true, imeFrameAnimating(frame))
        }

        // Reverse again mid-close back to open where source == target == 900 while raw climbs 180 -> 900.
        for (raw in listOf(180, 500, 820)) {
            frame = coordinator.update(rawPx = raw, sourcePx = 900, targetPx = 900, frozen = false)
            assertEquals(raw, imeFrameHeldPx(frame))
            assertEquals(900, imeFrameReservePx(frame))
            assertEquals(0, imeFrameLayoutPx(frame))
            assertEquals(true, imeFrameAnimating(frame))
        }
        frame = coordinator.update(rawPx = 900, sourcePx = 900, targetPx = 900, frozen = false)
        assertEquals(900, imeFrameHeldPx(frame))
        assertEquals(900, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))
    }

    @Test fun `coordinator handles non animated toolbar resize and selection freeze cleanly`() {
        val coordinator = ImeTransitionCoordinator()
        coordinator.update(rawPx = 900, sourcePx = 900, targetPx = 900, frozen = false)

        // Toolbar toggles taller and shorter without animation while settled open.
        var frame = coordinator.update(rawPx = 1040, sourcePx = 900, targetPx = 900, frozen = false)
        assertEquals(1040, imeFrameHeldPx(frame))
        assertEquals(1040, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))

        frame = coordinator.update(rawPx = 780, sourcePx = 900, targetPx = 900, frozen = false)
        assertEquals(780, imeFrameHeldPx(frame))
        assertEquals(780, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))

        // Selection freeze retains 780 despite transient inset spike.
        frame = coordinator.update(rawPx = 1120, sourcePx = 900, targetPx = 900, frozen = true)
        assertEquals(780, imeFrameHeldPx(frame))
        assertEquals(780, imeFrameReservePx(frame))
        assertEquals(780, imeFrameLayoutPx(frame))
        assertEquals(false, imeFrameAnimating(frame))

        // Duplicate evaluation in same frame is idempotent.
        val repeated = coordinator.update(rawPx = 1120, sourcePx = 900, targetPx = 900, frozen = true)
        assertEquals(frame, repeated)
    }
}

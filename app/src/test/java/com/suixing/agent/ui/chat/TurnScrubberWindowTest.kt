package com.suixing.agent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnScrubberWindowTest {

    @Test fun `navigation uses the same padded viewport probe as highlighting`() {
        assertEquals(-180, TurnMarks.navigationScrollOffset(-100, 900))
        assertEquals(180f, TurnMarks.probeOffset(-100, 900), 0.001f)
        assertEquals(-280, TurnMarks.navigationScrollOffset(0, 1000))
    }

    @Test fun `target stays on the highlighted side of a fractional probe`() {
        for (height in 1..1000) {
            val probe = TurnMarks.probeOffset(-100, height - 100)
            val placed = -TurnMarks.navigationScrollOffset(-100, height - 100)
            assertTrue(placed <= probe)
            assertTrue(probe - placed < 1f)
        }
    }

    @Test fun `a large top inset can put the probe before the content origin`() {
        assertEquals(72, TurnMarks.navigationScrollOffset(-100, 0))
    }
    @Test fun `rail has twelve slots for every current position`() {
        for (current in 1..40) {
            assertEquals(12, scrubberRowCount(40, current))
            assertEquals(12, scrubberSlots(scrubberWindow(40, current, 40)).size)
        }
    }

    @Test fun `short conversations show only existing turns without placeholders`() {
        assertEquals(listOf(1, 2, 3), scrubberSlots(scrubberWindow(3, 2, 3)))
        assertEquals(listOf(1), scrubberSlots(scrubberWindow(1, 1, 1)))
        assertEquals(emptyList<Int>(), scrubberSlots(IntRange.EMPTY))
    }

    @Test fun `newest window covers twelve consecutive loaded turns`() {
        assertEquals(29..40, scrubberWindow(40, 40, 12))
        assertEquals(29..40, scrubberWindow(40, 30, 12))
    }

    @Test fun `historical current turn leaves targets on both sides when available`() {
        assertEquals(14..25, scrubberWindow(40, 20, 40))
        assertEquals(1..12, scrubberWindow(40, 1, 40))
        assertEquals(29..40, scrubberWindow(40, 40, 40))
    }

    @Test fun `current turn always has exactly one real slot`() {
        for (drawn in listOf(1, 3, 6, 12, 40)) {
            for (current in (41 - drawn)..40) {
                val slots = scrubberSlots(scrubberWindow(40, current, drawn))
                assertEquals(minOf(12, drawn), slots.size)
                assertEquals(1, slots.count { it == current })
                assertTrue(slots.filter { it > 0 }.all { it in (41 - drawn)..40 })
            }
        }
    }

    @Test fun `pull slides twelve real targets without changing rail height`() {
        val base = scrubberWindow(40, 40, 40)
        val pulled = scrubberWindow(40, 40, 40, unlocked = 5)
        assertEquals(base.first - 5, pulled.first)
        assertEquals(12, pulled.count())
        assertEquals(1..12, scrubberWindow(40, 40, 40, unlocked = 99))
    }

    @Test fun `large loaded history cannot expand the twelve-slot rail`() {
        assertEquals(29..40, scrubberWindow(40, 40, 40))
    }

    @Test fun `unloaded turns never become navigation targets`() {
        assertEquals(listOf(39, 40), scrubberSlots(scrubberWindow(40, 40, 2)))
        assertEquals(IntRange.EMPTY, scrubberWindow(40, 40, 0))
        assertEquals(IntRange.EMPTY, scrubberWindow(0, 1, 0))
        assertEquals(scrubberWindow(40, 40, 40), scrubberWindow(40, 40, 40, unlocked = -3))
    }

    @Test fun `hit testing follows the actual short rail and clamps both ends`() {
        for (count in 1..12) {
            val slots = scrubberSlots(scrubberWindow(count, count, count))
            assertEquals(count, slots.size)
            for (row in slots.indices) {
                assertEquals(row, scrubberRowFor(4f + row * 11f, 8f, 11f, slots.size))
            }
            assertEquals(0, scrubberRowFor(-50f, 8f, 11f, slots.size))
            assertEquals(count - 1, scrubberRowFor(1000f, 8f, 11f, slots.size))
        }
    }

    @Test fun `a window-slide nudge needs a real change and no rail gesture`() {
        // First frame: baseline equals current, no nudge.
        assertFalse(scrubberNudgeNeeded(14, 14, -1, false))
        // Middle reading: the window actually slides.
        assertTrue(scrubberNudgeNeeded(14, 15, -1, false))
        // Clamped near top/bottom: the start does not move even if the turn does.
        assertFalse(scrubberNudgeNeeded(1, 1, -1, false))
        // A press/drag/long-press on the rail must never fire a competing nudge.
        assertFalse(scrubberNudgeNeeded(14, 15, 3, false))
        assertFalse(scrubberNudgeNeeded(14, 15, -1, true))
        // Direction: scrolling down to newer turns shifts ticks upward (+pitch -> 0);
        // scrolling up to older turns shifts ticks downward (-pitch -> 0), clamped to 2 rows.
        assertEquals(11f, scrubberWindowNudgeShift(14, 15, 11f, -1, false))
        assertEquals(-11f, scrubberWindowNudgeShift(15, 14, 11f, -1, false))
        assertEquals(22f, scrubberWindowNudgeShift(10, 18, 11f, -1, false))
        assertEquals(-22f, scrubberWindowNudgeShift(18, 10, 11f, -1, false))
        assertEquals(null, scrubberWindowNudgeShift(14, 14, 11f, -1, false))
        assertEquals(null, scrubberWindowNudgeShift(14, 15, 11f, 3, false))
        // Continuous multi-turn scroll accumulates monotonically without sawtoothing backward.
        assertEquals(16f, combineScrubberNudge(5f, 11f, 16.5f), 0.001f)
        assertEquals(16.5f, combineScrubberNudge(10f, 11f, 16.5f), 0.001f)
        assertEquals(-16.5f, combineScrubberNudge(-10f, -11f, 16.5f), 0.001f)
        // Coupled shift preserves exact C0 screen-Y continuity (indicator * pitch + nudge == const).
        val (nudge1, ind1) = scrubberCoupledShift(0f, 5f, 11f, 11f, 16.5f, 11)
        assertEquals(11f, nudge1, 0.001f)
        assertEquals(4f, ind1, 0.001f)
        assertEquals(5f * 11f, ind1 * 11f + nudge1, 0.001f)
        val (nudge2, ind2) = scrubberCoupledShift(10f, 4.7f, 11f, 11f, 16.5f, 11)
        assertEquals(16.5f, nudge2, 0.001f)
        assertEquals(4.7f * 11f + 10f, ind2 * 11f + nudge2, 0.001f)
    }

    @Test fun `normal physical row mapping includes earlier prefix once`() {
        val turns = listOf(1, 4, 7, 10)
        assertEquals(37, TurnMarks.currentAtRow(1, turns, 4, 40))
        assertEquals(38, TurnMarks.currentAtRow(5, turns, 4, 40))
        assertEquals(39, TurnMarks.currentAtRow(9, turns, 4, 40))
        assertEquals(40, TurnMarks.currentAtRow(10, turns, 4, 40))
        assertEquals(37, TurnMarks.currentAtRow(0, turns, 4, 40))
        assertEquals(40, TurnMarks.currentAtRow(99, turns, 4, 40))
        assertEquals(40, TurnMarks.currentAtRow(0, emptyList(), 0, 40))
    }

    @Test fun `release target taps topmost visible turn when conversation exceeds twelve turns`() {
        // Conversation grew from 12 to 15 turns (drawn = 12, window = 4..15): tapping row 0 must target turn 4.
        val grownRows = scrubberSlots(scrubberWindow(totalTurns = 15, currentTurn = 15, drawnTurns = 12))
        assertEquals(4, grownRows.first())
        assertEquals(
            4,
            resolveScrubberReleaseTarget(
                railRows = grownRows,
                destinationRow = 0,
                dragged = false,
                pull = 0,
                totalTurns = 15,
                anchorTurn = 15,
                drawnTurns = 12,
            ),
        )

        // After loading earlier on a 24-turn chat (drawn = 24), tapping row 0 reaches turns above the old 12-turn cap.
        val midRows = scrubberSlots(scrubberWindow(totalTurns = 24, currentTurn = 9, drawnTurns = 24))
        assertEquals(3, midRows.first())
        assertEquals(
            3,
            resolveScrubberReleaseTarget(
                railRows = midRows,
                destinationRow = 0,
                dragged = false,
                pull = 0,
                totalTurns = 24,
                anchorTurn = 9,
                drawnTurns = 24,
            ),
        )

        val topRows = scrubberSlots(scrubberWindow(totalTurns = 24, currentTurn = 3, drawnTurns = 24))
        assertEquals(1, topRows.first())
        assertEquals(
            1,
            resolveScrubberReleaseTarget(
                railRows = topRows,
                destinationRow = 0,
                dragged = false,
                pull = 0,
                totalTurns = 24,
                anchorTurn = 3,
                drawnTurns = 24,
            ),
        )

        // Pulling upward past row 0 on a 24-turn loaded chat unlocks turns above the anchored window.
        assertEquals(
            9,
            resolveScrubberReleaseTarget(
                railRows = scrubberSlots(scrubberWindow(totalTurns = 24, currentTurn = 24, drawnTurns = 24)),
                destinationRow = 0,
                dragged = true,
                pull = 4,
                totalTurns = 24,
                anchorTurn = 24,
                drawnTurns = 24,
            ),
        )
    }
}

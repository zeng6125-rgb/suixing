package com.suixing.agent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TurnScrubberIndicatorTest {
    @Test fun `unchanged window keeps continuous animation without snapping`() {
        val rows = 1..12
        assertNull(scrubberIndicatorSnapRow(2, rows, 6, rows))
    }

    @Test fun `sliding window keeps indicator steady while tick ruler glides`() {
        val prevRows = 2..13
        val curRows = 3..14
        // Previous active turn 7 -> 8 slides the window; ruler nudge carries the motion, so
        // the active capsule stays centered at slot 5 instead of snapping backward to slot 4.
        assertNull(scrubberIndicatorSnapRow(7, prevRows, 8, curRows))
    }

    @Test fun `loading earlier while anchored on same turn snaps cleanly onto that turn new slot`() {
        val prevRows = 13..24
        val curRows = 8..19
        // Current turn stayed 13: its slot moved from 0 to 5 inside curRows.
        assertEquals(5f, scrubberIndicatorSnapRow(13, prevRows, 13, curRows)!!, 0.001f)
    }

    @Test fun `large jump off previous window animates directly without edge snap`() {
        val prevRows = 1..12
        val curRows = 20..31
        assertNull(scrubberIndicatorSnapRow(3, prevRows, 25, curRows))
        assertNull(scrubberIndicatorSnapRow(35, 25..36, 4, prevRows))
    }
}

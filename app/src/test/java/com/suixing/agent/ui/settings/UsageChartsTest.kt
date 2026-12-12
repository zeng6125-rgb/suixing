package com.suixing.agent.ui.settings

import com.suixing.agent.data.DayUsage
import com.suixing.agent.data.TokenTally
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class UsageChartsTest {

    @Test
    fun `usageHeatColumns precomputes month labels without composition date parsing`() {
        val days = listOf(
            DayUsage("2026-03-30", TokenTally(prompt = 10, completion = 5), reported = 1),
            DayUsage("2026-03-31"),
            DayUsage("2026-04-01", TokenTally(prompt = 20, completion = 5), reported = 1),
            DayUsage("2026-04-06"),
            DayUsage("2026-04-13", TokenTally(prompt = 1, completion = 1), reported = 1),
        )
        val columns = usageHeatColumns(days)
        assertTrue(columns.isNotEmpty())
        assertEquals("3", columns.first().monthLabel)
    }

    @Test
    fun `usageExact formats integer consistently across repeated calls`() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("1,234,567", usageExact(1_234_567L))
            Locale.setDefault(Locale.GERMANY)
            assertEquals("1.234.567", usageExact(1_234_567L))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun `usageHeatLevel clamps nonzero values between 1 and 4`() {
        assertEquals(0, usageHeatLevel(0, 100))
        assertEquals(0, usageHeatLevel(50, 0))
        assertEquals(1, usageHeatLevel(1, 100))
        assertEquals(4, usageHeatLevel(100, 100))
    }

    @Test
    fun `prepareDailyBars precomputes normalized total and prompt ratios`() {
        val days = listOf(
            DayUsage("2026-04-01", TokenTally(prompt = 0, completion = 0)),
            DayUsage("2026-04-02", TokenTally(prompt = 25, completion = 25)),
            DayUsage("2026-04-03", TokenTally(prompt = 80, completion = 20)),
        )
        val bars = prepareDailyBars(days, peak = 100L)
        assertEquals(3, bars.totalRatios.size)
        assertEquals(0f, bars.totalRatios[0], 1e-6f)
        assertEquals(0f, bars.promptRatios[0], 1e-6f)
        assertEquals(0.5f, bars.totalRatios[1], 1e-6f)
        assertEquals(0.5f, bars.promptRatios[1], 1e-6f)
        assertEquals(1.0f, bars.totalRatios[2], 1e-6f)
        assertEquals(0.8f, bars.promptRatios[2], 1e-6f)

        val zeroPeak = prepareDailyBars(days, peak = 0L)
        assertEquals(0f, zeroPeak.totalRatios[2], 1e-6f)
        assertEquals(0f, zeroPeak.promptRatios[2], 1e-6f)
    }
}

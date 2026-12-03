package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativePerfStatsParityTest {

    private fun sampleRecords(): List<PerfRecord> = listOf(
        PerfRecord(at = 5, ttftMs = 0, totalMs = 60_001, promptTokens = 0, completionTokens = 0, cachedTokens = 0),
        PerfRecord(at = 4, ttftMs = 450, totalMs = 60_000, promptTokens = 300, completionTokens = 45, cachedTokens = 100),
        PerfRecord(at = 3, ttftMs = 180, totalMs = 1_500, promptTokens = 1_000, completionTokens = 60, cachedTokens = 750),
        PerfRecord(at = 2, ttftMs = 0, totalMs = 0, promptTokens = 21_474_838, completionTokens = 0, cachedTokens = 21_474_838),
        PerfRecord(at = 1, ttftMs = 920, totalMs = 4_200, promptTokens = 500, completionTokens = 120, cachedTokens = 0),
    )

    @Test
    fun `native and kotlin perf summary, health, and percentiles match identically`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val windows = listOf(
            emptyList(),
            listOf(sampleRecords().first()),
            sampleRecords(),
        )
        val nativeSummaries = windows.map { PerfSummary.fromRecent(it) }
        val nativeHealth = windows.map { PerfHealth.of(it) }
        val pctInputs = listOf(
            emptyList<Long>() to 0.90,
            listOf(7L) to 0.50,
            listOf(40L, 10L, 30L, 20L) to 0.50,
            listOf(40L, 10L, 30L, 20L) to 0.90,
        )
        val nativePct = pctInputs.map { (v, p) -> PerfHealth.percentile(v, p) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            windows.forEachIndexed { idx, w ->
                val expectedSum = nativeSummaries[idx]
                val actualSum = PerfSummary.fromRecent(w)
                assertEquals(expectedSum.latest, actualSum.latest)
                assertEquals(expectedSum.count, actualSum.count)
                assertEquals(expectedSum.avgTtftMs, actualSum.avgTtftMs)
                assertEquals(expectedSum.avgTotalMs, actualSum.avgTotalMs)
                assertEquals(expectedSum.avgCachePercent, actualSum.avgCachePercent, 1e-12)
                assertEquals(expectedSum.avgTokensPerSecond, actualSum.avgTokensPerSecond, 1e-12)

                val expectedH = nativeHealth[idx]
                val actualH = PerfHealth.of(w)
                assertEquals(expectedH.runs, actualH.runs)
                assertEquals(expectedH.ttftP50, actualH.ttftP50)
                assertEquals(expectedH.ttftP90, actualH.ttftP90)
                assertEquals(expectedH.totalP50, actualH.totalP50)
                assertEquals(expectedH.totalP90, actualH.totalP90)
                assertEquals(expectedH.cachePercent, actualH.cachePercent, 1e-12)
                assertEquals(expectedH.tokensPerSecond, actualH.tokensPerSecond, 1e-12)
                assertEquals(expectedH.noUsageRuns, actualH.noUsageRuns)
                assertEquals(expectedH.slowRuns, actualH.slowRuns)
                assertEquals(expectedH.jitter, actualH.jitter, 1e-12)
            }
            pctInputs.forEachIndexed { idx, (v, p) ->
                assertEquals(nativePct[idx], PerfHealth.percentile(v, p))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `kotlin fallback counts exact slow threshold and large token cache ratio`() {
        val health = PerfHealth.of(sampleRecords())
        assertEquals(5, health.runs)
        assertEquals(1, health.slowRuns)
        assertEquals(1, health.noUsageRuns)
        assertEquals(450L, health.ttftP50)
        assertEquals(920L, health.ttftP90)
        assertEquals(4_200L, health.totalP50)
        assertEquals(60_001L, health.totalP90)
        val summary = PerfSummary.fromRecent(sampleRecords())
        assertEquals(516L, summary.avgTtftMs)
        assertEquals(31_425L, summary.avgTotalMs)
    }
}

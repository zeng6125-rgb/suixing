package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeTpsParityTest {

    private fun ratesToFormat() = listOf(
        -5.0,
        Double.NaN,
        Double.POSITIVE_INFINITY,
        0.0,
        0.04,
        0.05,
        7.34,
        7.35,
        9.94,
        9.96,
        10.0,
        10.4,
        10.5,
        273.88,
        11814.8,
    )

    private fun turnSamples() = listOf(
        Triple(780, 4594L, 1746L),
        Triple(120, 4594L, 0L),
        Triple(100, 100L, 500L),
        Triple(0, 5000L, 100L),
        Triple(10, 0L, 0L),
        Triple(5, 1000L, 100L),
    )

    @Test
    fun `kotlin fallback and unlinked native guard match DSH TPS rules`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(-1L, NativePerfStats.tpsDecodeMs(4594L, 1746L))
            assertEquals(-1.0, NativePerfStats.tpsOf(780, 2848L), 0.0)
            assertEquals(NativePerfStats.TPS_CODE_FALLBACK, NativePerfStats.tpsFormatCode(9.96))
            assertEquals(NativePerfStats.TPS_CODE_FALLBACK, NativePerfStats.tpsLabelCode(780, 4594L, 1746L))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertEquals(-1L, NativePerfStats.tpsDecodeMs(4594L, 1746L))
                assertEquals(-1.0, NativePerfStats.tpsOf(780, 2848L), 0.0)
                assertEquals(NativePerfStats.TPS_CODE_FALLBACK, NativePerfStats.tpsFormatCode(9.96))
                assertEquals(NativePerfStats.TPS_CODE_FALLBACK, NativePerfStats.tpsLabelCode(780, 4594L, 1746L))
            }

            assertEquals(2848L, Tps.decodeMs(4594L, 1746L))
            assertEquals("10", Tps.format(9.96))
            assertEquals("7.4", Tps.format(7.35))
            assertEquals("274 tok/s", Tps.label(780, 4594L, 1746L))
            assertNull(Tps.label(0, 4594L, 1746L))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin TPS functions match across official boundaries`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val rates = ratesToFormat()
        val turns = turnSamples()
        val nativeDecodes = turns.map { (_, e, f) -> Tps.decodeMs(e, f) }
        val nativeRates = turns.map { (tok, e, f) -> Tps.of(tok, e, f) }
        val nativeFormatted = rates.map(Tps::format)
        val nativeLabels = turns.map { (tok, e, f) -> Tps.label(tok, e, f) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            turns.forEachIndexed { idx, (tok, e, f) ->
                assertEquals(Tps.decodeMs(e, f), nativeDecodes[idx])
                assertEquals(Tps.of(tok, e, f), nativeRates[idx], 1e-12)
                assertEquals(Tps.label(tok, e, f), nativeLabels[idx])
            }
            rates.forEachIndexed { idx, r ->
                assertEquals("format($r)", Tps.format(r), nativeFormatted[idx])
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

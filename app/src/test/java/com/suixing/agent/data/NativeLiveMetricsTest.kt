package com.suixing.agent.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLiveMetricsTest {
    private fun encodeProbe(busy: String?, freq: String?): ByteArray {
        val busyBytes = busy?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val freqBytes = freq?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val buf = ByteBuffer.allocate(12 + busyBytes.size + freqBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeLiveMetrics.MAGIC_PROBE)
        buf.putInt(busyBytes.size)
        buf.put(busyBytes)
        buf.putInt(freqBytes.size)
        buf.put(freqBytes)
        return buf.array()
    }

    @Test fun `decodeProbe handles both paths single path and absent paths`() {
        val both = checkNotNull(
            NativeLiveMetrics.decodeProbe(
                encodeProbe(
                    "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                    "/sys/class/kgsl/kgsl-3d0/gpuclk",
                ),
            ),
        )
        assertEquals(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            both.busyPathUtf8?.toString(Charsets.UTF_8),
        )
        assertEquals(
            "/sys/class/kgsl/kgsl-3d0/gpuclk",
            both.freqPathUtf8?.toString(Charsets.UTF_8),
        )

        val freqOnly = checkNotNull(
            NativeLiveMetrics.decodeProbe(
                encodeProbe(null, "/sys/class/devfreq/gpufreq/cur_freq"),
            ),
        )
        assertNull(freqOnly.busyPathUtf8)
        assertEquals(
            "/sys/class/devfreq/gpufreq/cur_freq",
            freqOnly.freqPathUtf8?.toString(Charsets.UTF_8),
        )

        val empty = checkNotNull(NativeLiveMetrics.decodeProbe(encodeProbe(null, null)))
        assertNull(empty.busyPathUtf8)
        assertNull(empty.freqPathUtf8)
    }

    @Test fun `decodeProbe rejects invalid magic negative lengths truncation and trailing bytes`() {
        assertNull(NativeLiveMetrics.decodeProbe(ByteArray(11)))
        val valid = encodeProbe("/a", "/b")
        assertNull(NativeLiveMetrics.decodeProbe(valid.copyOf(valid.size - 1)))
        assertNull(NativeLiveMetrics.decodeProbe(valid + byteArrayOf(0)))
        assertNull(NativeLiveMetrics.decodeProbe(valid.copyOf().also { it[0] = 0 }))

        val negativeBusy = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeLiveMetrics.MAGIC_PROBE)
            .putInt(-1)
            .putInt(0)
            .array()
        assertNull(NativeLiveMetrics.decodeProbe(negativeBusy))

        val negativeFreq = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeLiveMetrics.MAGIC_PROBE)
            .putInt(0)
            .putInt(-3)
            .array()
        assertNull(NativeLiveMetrics.decodeProbe(negativeFreq))
    }

    @Test fun `liveSampler runs JVM fallback cleanly when native library is absent`() {
        val sampler = LiveSampler()
        val first = sampler.sample()
        assertNull(first.processCpuPercent)
        assertNotNull(first.javaHeapMb)
        assertNotNull(first.javaHeapMaxMb)
        assertTrue((first.javaHeapMaxMb ?: 0) > 0)
        assertTrue((first.threads ?: 0) > 0)

        val second = sampler.sample()
        assertNotNull(second.javaHeapMb)
        assertTrue((second.threads ?: 0) > 0)
    }
}

package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeLiveMetricsJni {
    external fun nativeProbeGpu(): ByteArray?
    external fun nativeSample(
        readStat: Boolean,
        busyPathUtf8: ByteArray?,
        freqPathUtf8: ByteArray?,
        outValues: LongArray,
    ): Boolean
}

internal data class NativeGpuProbe(val busyPathUtf8: ByteArray?, val freqPathUtf8: ByteArray?)

internal object NativeLiveMetrics {
    internal const val MAGIC_PROBE = 0x314D5853
    internal const val STAT_NOT_REQUESTED = 0L
    internal const val STAT_OK = 1L
    internal const val STAT_UNREADABLE = -1L

    fun probeGpu(): NativeGpuProbe? {
        if (!NativeCore.available) return null
        val bytes = try {
            NativeLiveMetricsJni.nativeProbeGpu()
        } catch (_: UnsatisfiedLinkError) {
            null
        } ?: return null
        return decodeProbe(bytes)
    }

    fun sample(
        readStat: Boolean,
        busyPathUtf8: ByteArray?,
        freqPathUtf8: ByteArray?,
        outValues: LongArray,
    ): Boolean {
        if (!NativeCore.available || outValues.size < 6) return false
        return try {
            NativeLiveMetricsJni.nativeSample(readStat, busyPathUtf8, freqPathUtf8, outValues)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    internal fun decodeProbe(bytes: ByteArray): NativeGpuProbe? {
        if (bytes.size < 12) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC_PROBE) return null
        val busyLen = buf.int
        if (busyLen < 0 || busyLen > buf.remaining()) return null
        val busy = if (busyLen == 0) null else ByteArray(busyLen).also { buf.get(it) }
        if (buf.remaining() < 4) return null
        val freqLen = buf.int
        if (freqLen < 0 || freqLen > buf.remaining()) return null
        val freq = if (freqLen == 0) null else ByteArray(freqLen).also { buf.get(it) }
        return if (buf.hasRemaining()) null else NativeGpuProbe(busy, freq)
    }
}

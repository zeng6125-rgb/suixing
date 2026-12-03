package com.suixing.agent.data

import com.suixing.agent.core.NativeCore

internal object NativePerfStatsJni {
    external fun nativeAggregate(longs: LongArray, ints: IntArray, count: Int, mode: Int): LongArray?
    external fun nativePercentile(values: LongArray, count: Int, p: Double): LongArray?
    external fun nativeTpsDecodeMs(elapsedMs: Long, firstTokenMs: Long): Long
    external fun nativeTpsOf(outputTokens: Int, decodeMs: Long): Double
    external fun nativeTpsFormatCode(tps: Double): Long
    external fun nativeTpsLabelCode(outputTokens: Int, elapsedMs: Long, firstTokenMs: Long): Long
}

internal object NativePerfStats {
    private const val MODE_SUMMARY = 1
    private const val MODE_HEALTH = 2

    fun summarize(records: List<PerfRecord>): PerfSummary? {
        if (!NativeCore.available || records.isEmpty()) return null
        val n = records.size
        val longs = LongArray(n * 2)
        val ints = IntArray(n * 3)
        for (i in 0 until n) {
            val r = records[i]
            longs[i * 2] = r.ttftMs
            longs[i * 2 + 1] = r.totalMs
            ints[i * 3] = r.promptTokens
            ints[i * 3 + 1] = r.completionTokens
            ints[i * 3 + 2] = r.cachedTokens
        }
        val raw = try {
            NativePerfStatsJni.nativeAggregate(longs, ints, n, MODE_SUMMARY)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (raw.size != 4) return null
        return PerfSummary(
            latest = records.first(),
            count = n,
            avgTtftMs = raw[0],
            avgTotalMs = raw[1],
            avgCachePercent = java.lang.Double.longBitsToDouble(raw[2]),
            avgTokensPerSecond = java.lang.Double.longBitsToDouble(raw[3]),
        )
    }

    fun health(records: List<PerfRecord>): PerfHealth? {
        if (!NativeCore.available || records.isEmpty()) return null
        val n = records.size
        val longs = LongArray(n * 2)
        val ints = IntArray(n * 3)
        for (i in 0 until n) {
            val r = records[i]
            longs[i * 2] = r.ttftMs
            longs[i * 2 + 1] = r.totalMs
            ints[i * 3] = r.promptTokens
            ints[i * 3 + 1] = r.completionTokens
            ints[i * 3 + 2] = r.cachedTokens
        }
        val raw = try {
            NativePerfStatsJni.nativeAggregate(longs, ints, n, MODE_HEALTH)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (raw.size != 8) return null
        return PerfHealth(
            runs = n,
            ttftP50 = raw[0],
            ttftP90 = raw[1],
            totalP50 = raw[2],
            totalP90 = raw[3],
            cachePercent = java.lang.Double.longBitsToDouble(raw[4]),
            tokensPerSecond = java.lang.Double.longBitsToDouble(raw[5]),
            noUsageRuns = raw[6].toInt(),
            slowRuns = raw[7].toInt(),
        )
    }

    fun percentile(values: List<Long>, p: Double): Long? {
        if (!NativeCore.available || values.isEmpty()) return null
        val arr = LongArray(values.size) { values[it] }
        val raw = try {
            NativePerfStatsJni.nativePercentile(arr, arr.size, p)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return if (raw.size == 1) raw[0] else null
    }

    const val TPS_CODE_FALLBACK = -4L

    fun tpsDecodeMs(elapsedMs: Long, firstTokenMs: Long): Long {
        if (!NativeCore.available) return -1L
        val res = try {
            NativePerfStatsJni.nativeTpsDecodeMs(elapsedMs, firstTokenMs)
        } catch (_: UnsatisfiedLinkError) {
            return -1L
        }
        return if (res >= 0L) res else -1L
    }

    fun tpsOf(outputTokens: Int, decodeMs: Long): Double {
        if (!NativeCore.available) return -1.0
        val res = try {
            NativePerfStatsJni.nativeTpsOf(outputTokens, decodeMs)
        } catch (_: UnsatisfiedLinkError) {
            return -1.0
        }
        return if (res >= 0.0) res else -1.0
    }

    fun tpsFormatCode(tps: Double): Long {
        if (!NativeCore.available) return TPS_CODE_FALLBACK
        val code = try {
            NativePerfStatsJni.nativeTpsFormatCode(tps)
        } catch (_: UnsatisfiedLinkError) {
            return TPS_CODE_FALLBACK
        }
        return if (code >= 0L) code else TPS_CODE_FALLBACK
    }

    fun tpsLabelCode(outputTokens: Int, elapsedMs: Long, firstTokenMs: Long): Long {
        if (!NativeCore.available) return TPS_CODE_FALLBACK
        val code = try {
            NativePerfStatsJni.nativeTpsLabelCode(outputTokens, elapsedMs, firstTokenMs)
        } catch (_: UnsatisfiedLinkError) {
            return TPS_CODE_FALLBACK
        }
        return if (code >= -1L) code else TPS_CODE_FALLBACK
    }

    fun formatTpsCode(code: Long): String {
        val value = code ushr 1
        return if ((code and 1L) == 0L) {
            value.toString()
        } else {
            val tenths = value.toInt()
            "${tenths / 10}.${tenths % 10}"
        }
    }
}

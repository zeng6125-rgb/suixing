package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore

internal object NativeToolSpillJni {
    external fun nativeSanitizeToolFilename(tool: String): String?
    external fun nativePlanSpillPrune(timestamps: LongArray, keep: Int): IntArray?
}

internal object NativeToolSpill {
    private const val MAX_UNITS = 2 * 1024 * 1024
    private const val MAX_FILES = 131_072

    fun sanitizeToolFilename(tool: String): String? {
        if (!NativeCore.available || tool.length > MAX_UNITS) return null
        return try {
            NativeToolSpillJni.nativeSanitizeToolFilename(tool)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun planPruneDeleteIndices(timestamps: LongArray, keep: Int): IntArray? {
        if (!NativeCore.available || timestamps.size > MAX_FILES) return null
        if (keep <= 0 || timestamps.size <= keep) return EMPTY_INDICES
        val expectedDrop = timestamps.size - keep
        val indices = try {
            NativeToolSpillJni.nativePlanSpillPrune(timestamps, keep)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (indices.size != expectedDrop) return null
        for (idx in indices) {
            if (idx !in timestamps.indices) return null
        }
        return indices
    }

    private val EMPTY_INDICES = IntArray(0)
}

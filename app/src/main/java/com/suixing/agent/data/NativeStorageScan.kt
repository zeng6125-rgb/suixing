package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import java.io.ByteArrayOutputStream
import java.io.File

internal object NativeStorageScanJni {
    external fun nativeMeasurePath(pathUtf8: ByteArray): LongArray?
    external fun nativeMeasureCleanable(
        pathUtf8: ByteArray,
        protectedPacked: ByteArray?,
        canUseRoot: Boolean,
    ): LongArray?
}

/** Native Rust directory tree scanner for [StorageAnalyzer] with 100% JVM fallback. */
internal object NativeStorageScan {
    private const val MAX_PATH_BYTES = 4096
    private const val MAX_PROTECTED_BYTES = 256 * 1024

    fun measurePath(root: File): Pair<Long, Int>? {
        if (!NativeCore.available || root.javaClass != File::class.java) return null
        val pathBytes = root.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val stats = try {
            NativeStorageScanJni.nativeMeasurePath(pathBytes)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (stats.size != 2) return null
        return stats[0].coerceAtLeast(0L) to stats[1].coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    /** Returns `[cleanableBytes, cleanableFiles, unremovableBytes, unremovableFiles]` or `null`. */
    fun measureCleanable(
        root: File,
        protectedPaths: Set<String>,
        canUseRoot: Boolean,
    ): LongArray? {
        if (!NativeCore.available || root.javaClass != File::class.java) return null
        val pathBytes = root.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val packed = if (protectedPaths.isEmpty()) {
            null
        } else {
            packProtectedPaths(protectedPaths) ?: return null
        }
        val stats = try {
            NativeStorageScanJni.nativeMeasureCleanable(pathBytes, packed, canUseRoot)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return if (stats.size == 4) stats else null
    }

    private fun packProtectedPaths(paths: Set<String>): ByteArray? {
        val out = ByteArrayOutputStream(paths.size * 64)
        for (p in paths) {
            val bytes = p.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty() || bytes.size > MAX_PATH_BYTES) return null
            val len = bytes.size
            out.write(len and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 24) and 0xFF)
            out.write(bytes)
            if (out.size() > MAX_PROTECTED_BYTES) return null
        }
        return out.toByteArray()
    }
}

package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import java.io.File

internal object NativeJobLogJni {
    external fun nativeLastLine(pathUtf8: ByteArray, windowBytes: Int, maxUnits: Int): ByteArray?
    external fun nativeTail(pathUtf8: ByteArray, tailLines: Int, maxReadBytes: Int): ByteArray?
}

/** Native reverse-scan log readers for [JobStore] with 100% JVM fallback. */
internal object NativeJobLog {
    private const val MAX_PATH_BYTES = 4096

    fun readLastLine(file: File, windowBytes: Int, maxUnits: Int = 0): String? {
        if (!NativeCore.available || file.javaClass != File::class.java) return null
        val pathBytes = file.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val bytes = try {
            NativeJobLogJni.nativeLastLine(pathBytes, windowBytes, maxUnits)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
    }

    fun readTail(file: File, tailLines: Int, maxReadBytes: Int): String? {
        if (!NativeCore.available || file.javaClass != File::class.java) return null
        val pathBytes = file.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val bytes = try {
            NativeJobLogJni.nativeTail(pathBytes, tailLines.coerceAtLeast(1), maxReadBytes)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
    }
}

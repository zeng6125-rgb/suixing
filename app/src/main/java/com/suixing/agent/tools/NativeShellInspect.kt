package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore

internal object NativeShellInspectJni {
    external fun nativeDrivesUi(command: String): Int
    external fun nativeInspectInputFx(command: String): IntArray?
    external fun nativePreInspect(command: String): IntArray?
    external fun nativeParseSettingWrite(command: String): IntArray?
}

/** Zero-backtracking native shell scanners; callers keep Kotlin parity fallbacks for host JVM tests. */
internal object NativeShellInspect {
    internal const val FX_TAP = 1 shl 0
    internal const val FX_LONG_PRESS = 1 shl 1
    internal const val FX_SWIPE_HOLD = 1 shl 2
    internal const val FX_SWIPE = 1 shl 3
    internal const val FX_HANDOFF = 1 shl 4
    internal const val FX_TEXT_OR_KEY = 1 shl 5
    internal const val PRE_DRIVES_UI = 1 shl 6
    internal const val PRE_READ_ONLY = 1 shl 7
    internal const val PRE_NEEDS_BASH = 1 shl 8
    internal const val PRE_SETTING_PUT = 1 shl 9

    internal val available: Boolean get() = NativeCore.available

    fun drivesUi(command: String): Boolean? {
        if (!available || command.length > 1024 * 1024) return null
        val code = try {
            NativeShellInspectJni.nativeDrivesUi(command)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun inspectInputFx(command: String): IntArray? {
        if (!available || command.length > 1024 * 1024) return null
        return try {
            NativeShellInspectJni.nativeInspectInputFx(command)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    /** Fused single-JNI scan returning `[flags, (optional 8 FX coord words)]` or `null` to fall back. */
    fun preInspect(command: String): IntArray? {
        if (!available || command.length > 1024 * 1024) return null
        return try {
            NativeShellInspectJni.nativePreInspect(command)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    /** Returns non-null `[nsCode, keyStart, keyEnd, rawStart, rawEnd]` on match, `[0]` on miss, or `null` to fall back. */
    fun parseSettingWrite(command: String): IntArray? {
        if (!available || command.length > 1024 * 1024) return null
        return try {
            NativeShellInspectJni.nativeParseSettingWrite(command)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }
}

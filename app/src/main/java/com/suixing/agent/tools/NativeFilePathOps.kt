package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore

internal object NativeFilePathOpsJni {
    external fun nativeExtractObservedLiterals(command: String): Array<String>?
    external fun nativeHasNoParentSegment(path: String): Int
    external fun nativeRevisionOf(text: String): String?
    external fun nativeIsValidPackageName(pkg: String): Int
}

internal object NativeFilePathOps {
    private const val MAX_INPUT_UNITS = 4 * 1024 * 1024

    fun extractObservedLiterals(command: String): List<String>? {
        if (!NativeCore.available || command.length > MAX_INPUT_UNITS) return null
        val items = try {
            NativeFilePathOpsJni.nativeExtractObservedLiterals(command)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return items.asList()
    }

    fun hasNoParentSegment(path: String): Boolean? {
        if (!NativeCore.available || path.length > MAX_INPUT_UNITS) return null
        val code = try {
            NativeFilePathOpsJni.nativeHasNoParentSegment(path)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun revisionOf(text: String): String? {
        if (!NativeCore.available || text.length > MAX_INPUT_UNITS) return null
        return try {
            NativeFilePathOpsJni.nativeRevisionOf(text)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun isValidPackageName(pkg: String): Boolean? {
        if (!NativeCore.available || pkg.length > MAX_INPUT_UNITS) return null
        val code = try {
            NativeFilePathOpsJni.nativeIsValidPackageName(pkg)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            0 -> false
            1 -> true
            else -> null
        }
    }
}

package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore

internal object NativeGlobJni {
    external fun nativeNameMatches(pattern: String, name: String): Int
    external fun nativePathMatches(pattern: String, rawPath: String, base: String): Int
    external fun nativeDirPrefixMatches(pattern: String, rawPath: String, base: String): Int
}

internal object NativeGlob {
    fun nameMatches(pattern: String, name: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeGlobJni.nativeNameMatches(pattern, name)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return decodeBoolStatus(status)
    }

    fun pathMatches(pattern: String, rawPath: String, base: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeGlobJni.nativePathMatches(pattern, rawPath, base)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return decodeBoolStatus(status)
    }

    fun dirPrefixMatches(pattern: String, rawPath: String, base: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeGlobJni.nativeDirPrefixMatches(pattern, rawPath, base)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return decodeBoolStatus(status)
    }

    private fun decodeBoolStatus(status: Int): Boolean? = when (status) {
        0 -> false
        1 -> true
        else -> null
    }
}

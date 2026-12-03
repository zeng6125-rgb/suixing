package com.suixing.agent.mcp

import com.suixing.agent.core.NativeCore

internal object NativeMcpOpsJni {
    external fun nativeSplitCommand(line: String): Array<String>?
    external fun nativeParseKvLines(text: String, sep: Char): Array<String>?
    external fun nativeToolName(server: String, tool: String): String?
}

internal object NativeMcpOps {
    private const val MAX_INPUT_UNITS = 1024 * 1024

    fun splitCommand(line: String): List<String>? {
        if (!NativeCore.available || line.length > MAX_INPUT_UNITS) return null
        val items = try {
            NativeMcpOpsJni.nativeSplitCommand(line)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return items.asList()
    }

    fun parseKvLines(text: String, sep: Char): Map<String, String>? {
        if (!NativeCore.available || text.length > MAX_INPUT_UNITS) return null
        val flat = try {
            NativeMcpOpsJni.nativeParseKvLines(text, sep)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (flat.size % 2 != 0) return null
        if (flat.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(flat.size / 2)
        var i = 0
        while (i < flat.size) {
            out[flat[i]] = flat[i + 1]
            i += 2
        }
        return out
    }

    fun toolName(server: String, tool: String): String? {
        if (!NativeCore.available || server.length > MAX_INPUT_UNITS || tool.length > MAX_INPUT_UNITS) return null
        return try {
            NativeMcpOpsJni.nativeToolName(server, tool)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }
}

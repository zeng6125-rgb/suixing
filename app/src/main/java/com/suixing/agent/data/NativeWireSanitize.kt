package com.suixing.agent.data

import com.suixing.agent.core.NativeCore

internal object NativeWireSanitizeJni {
    external fun nativeSanitize(kinds: IntArray, counts: IntArray, ids: Array<String>): IntArray?
}

internal object NativeWireSanitize {
    private const val KIND_ORDINARY = 0
    private const val KIND_ASSISTANT_CALLS = 1
    private const val KIND_TOOL_NULL = 2
    private const val KIND_TOOL_ID = 3

    fun sanitize(messages: List<StoredMessage>): List<StoredMessage>? {
        if (!NativeCore.available) return null
        val n = messages.size
        if (n == 0) return messages

        var batchCount = 0
        var idCount = 0
        val kinds = IntArray(n)
        for (i in 0 until n) {
            val m = messages[i]
            if (m.role == Roles.ASSISTANT && m.toolCalls.isNotEmpty()) {
                kinds[i] = KIND_ASSISTANT_CALLS
                batchCount++
                idCount += m.toolCalls.size
            } else if (m.role == Roles.TOOL) {
                if (m.toolCallId == null) {
                    kinds[i] = KIND_TOOL_NULL
                } else {
                    kinds[i] = KIND_TOOL_ID
                    idCount++
                }
            } else {
                kinds[i] = KIND_ORDINARY
            }
        }

        val counts = IntArray(batchCount)
        val ids = arrayOfNulls<String>(idCount)
        var batchPos = 0
        var idPos = 0
        if (batchCount > 0 || idCount > 0) {
            for (i in 0 until n) {
                when (kinds[i]) {
                    KIND_ASSISTANT_CALLS -> {
                        val calls = messages[i].toolCalls
                        counts[batchPos++] = calls.size
                        for (c in 0 until calls.size) {
                            ids[idPos++] = calls[c].id
                        }
                    }
                    KIND_TOOL_ID -> {
                        ids[idPos++] = messages[i].toolCallId
                    }
                }
            }
        }

        @Suppress("UNCHECKED_CAST")
        val words = try {
            NativeWireSanitizeJni.nativeSanitize(kinds, counts, ids as Array<String>)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null

        if (words.isEmpty()) return null
        val header = words[0]
        if (header == -1 && words.size == 1) return messages
        if (header == 0 && words.size == 1) return emptyList()
        if (header <= 0 || header > n || words.size != header + 1) return null

        val out = ArrayList<StoredMessage>(header)
        for (i in 1..header) {
            val idx = words[i]
            if (idx !in 0 until n) return null
            out.add(messages[idx])
        }
        return out
    }
}

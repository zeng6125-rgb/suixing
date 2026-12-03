package com.suixing.agent.data

import com.suixing.agent.core.NativeCore

internal object NativeDataPlanJni {
    @JvmStatic
    external fun nativeActiveIndices(
        ids: Array<String>,
        runIds: Array<String?>,
        flags: ByteArray,
        activeTurns: Array<String>,
        activeRuns: Array<String>,
        pendingRun: String?,
    ): IntArray?

    @JvmStatic
    external fun nativeChosenRunPairs(
        ids: Array<String>,
        runIds: Array<String?>,
        flags: ByteArray,
        activeTurns: Array<String>,
        activeRuns: Array<String>,
        pendingRun: String?,
    ): IntArray?

    @JvmStatic
    external fun nativeWithoutLastIndices(
        ids: Array<String>,
        flags: ByteArray,
    ): IntArray?
}

internal object NativeDataPlan {
    private const val MAX_ROWS = 131_072
    private val EMPTY_STRINGS = emptyArray<String>()

    fun active(
        messages: List<StoredMessage>,
        activeRuns: Map<String, String>,
        pendingRun: String?,
    ): List<StoredMessage>? {
        if (!NativeCore.available || messages.size > MAX_ROWS || activeRuns.size > MAX_ROWS) return null
        if (messages.isEmpty()) return emptyList()
        val count = messages.size
        val ids = Array(count) { messages[it].id }
        val runIds = Array(count) { messages[it].runId }
        val flags = ByteArray(count) { messageFlags(messages[it]) }
        val (activeKeys, activeValues) = unpackActiveMap(activeRuns)
        val indices = try {
            NativeDataPlanJni.nativeActiveIndices(ids, runIds, flags, activeKeys, activeValues, pendingRun)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (indices.size == 1 && indices[0] == -1) return messages
        val out = ArrayList<StoredMessage>(indices.size)
        for (idx in indices) {
            if (idx !in 0 until count) return null
            out.add(messages[idx])
        }
        return out
    }

    fun chosenRuns(
        messages: List<StoredMessage>,
        activeRuns: Map<String, String>,
        pendingRun: String?,
    ): Map<String, String>? {
        if (!NativeCore.available || messages.size > MAX_ROWS || activeRuns.size > MAX_ROWS) return null
        if (messages.isEmpty()) return emptyMap()
        val count = messages.size
        val ids = Array(count) { messages[it].id }
        val runIds = Array(count) { messages[it].runId }
        val flags = ByteArray(count) { messageFlags(messages[it]) }
        val (activeKeys, activeValues) = unpackActiveMap(activeRuns)
        val triples = try {
            NativeDataPlanJni.nativeChosenRunPairs(ids, runIds, flags, activeKeys, activeValues, pendingRun)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (triples.isEmpty()) return emptyMap()
        if (triples.size % 3 != 0) return null
        val out = LinkedHashMap<String, String>(triples.size / 3)
        var offset = 0
        while (offset < triples.size) {
            val turnIdx = triples[offset++]
            val kind = triples[offset++]
            val srcIdx = triples[offset++]
            if (turnIdx !in 0 until count) return null
            val run = when (kind) {
                0 -> {
                    if (srcIdx !in 0 until count) return null
                    messages[srcIdx].runId ?: BASE_RUN
                }
                1 -> BASE_RUN
                2 -> pendingRun ?: return null
                3 -> {
                    if (srcIdx !in activeValues.indices) return null
                    activeValues[srcIdx]
                }
                else -> return null
            }
            out[messages[turnIdx].id] = run
        }
        return out
    }

    fun withoutLastAnswer(messages: List<StoredMessage>): List<StoredMessage>? {
        if (!NativeCore.available || messages.size > MAX_ROWS) return null
        if (messages.isEmpty()) return messages
        val count = messages.size
        val ids = Array(count) { messages[it].id }
        val flags = ByteArray(count) { messageFlags(messages[it]) }
        val indices = try {
            NativeDataPlanJni.nativeWithoutLastIndices(ids, flags)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (indices.size == 1 && indices[0] == -1) return messages
        val out = ArrayList<StoredMessage>(indices.size)
        for (idx in indices) {
            if (idx !in 0 until count) return null
            out.add(messages[idx])
        }
        return out
    }

    private fun messageFlags(message: StoredMessage): Byte {
        var bits = 0
        if (message.role == Roles.USER) bits = bits or 1
        if (message.steer) bits = bits or 2
        return bits.toByte()
    }

    private fun unpackActiveMap(activeRuns: Map<String, String>): Pair<Array<String>, Array<String>> {
        if (activeRuns.isEmpty()) return EMPTY_STRINGS to EMPTY_STRINGS
        val keys = ArrayList<String>(activeRuns.size)
        val values = ArrayList<String>(activeRuns.size)
        for ((k, v) in activeRuns) {
            keys.add(k)
            values.add(v)
        }
        return keys.toTypedArray() to values.toTypedArray()
    }
}

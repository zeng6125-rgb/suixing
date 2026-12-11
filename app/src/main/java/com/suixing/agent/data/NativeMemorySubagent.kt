package com.suixing.agent.data

import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeMemorySubagentJni {
    external fun nativeReadMemoryFile(
        pathUtf8: ByteArray,
        prevSha256: ByteArray?,
        statusOut: IntArray,
    ): ByteArray?

    external fun nativeEncodeAndHashMemory(
        keys: Array<String>,
        values: Array<String>,
        updatedAts: LongArray,
        digestOut: ByteArray,
        flagsOut: IntArray,
    ): ByteArray?

    external fun nativeProjectSubagentSummary(
        bytes: ByteArray,
        statusOut: IntArray,
    ): ByteArray?

    external fun nativeScanSubagentSummaries(
        dirPathUtf8: ByteArray,
        parentChatIdUtf8: ByteArray,
        statusOut: IntArray,
    ): ByteArray?

    external fun nativeProjectSubagentUsage(
        pathUtf8: ByteArray,
        expectedIdUtf8: ByteArray,
        expectedParentIdUtf8: ByteArray,
        statusOut: IntArray,
    ): ByteArray?
}

/** Zero-DOM native bridge for [MemoryStore] and [com.suixing.agent.agent.SubagentRecords]. */
internal object NativeMemorySubagent {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_UNCHANGED = 5
    internal const val STATUS_EMPTY = 6
    internal const val STATUS_CORRUPT = 7

    internal const val MAGIC_MEM_READ = 0x314D5853
    internal const val MAGIC_SUBAGENT_SUMMARY = 0x31535853
    internal const val MAGIC_SUBAGENT_SCAN = 0x32535853
    internal const val MAGIC_SUBAGENT_USAGE = 0x33535853

    internal const val SCAN_ITEM_SUMMARY = 0
    internal const val SCAN_ITEM_NEEDS_FULL = 1
    internal const val SUMMARY_FLAG_FINISHED_AT = 1

    private const val MAX_ENTRIES = 65_536
    private const val MAX_STRING_UNITS = 8 * 1_048_576
    private val SUBAGENT_STATUSES = SubagentStatus.entries
    private val APPROVAL_MODES = ApprovalMode.entries
    private val USAGE_NON_ASSISTANT_PLACEHOLDER = StoredMessage(id = "", role = Roles.USER, timestamp = 0L)

    sealed interface MemoryReadResult {
        data object Unchanged : MemoryReadResult
        data object Empty : MemoryReadResult
        data object Corrupt : MemoryReadResult
        data object Fallback : MemoryReadResult
        class Loaded(val digest: ByteArray, val entries: LinkedHashMap<String, MemoryEntry>) : MemoryReadResult
    }

    class EncodedMemory(
        val bytes: ByteArray,
        val digest: ByteArray,
        val hasUnpairedSurrogate: Boolean,
    )

    sealed interface SubagentSummaryResult {
        class Summary(val value: ChildRunSummary) : SubagentSummaryResult
        data object Corrupt : SubagentSummaryResult
        data object Fallback : SubagentSummaryResult
    }

    class SubagentScanResult(
        val summaries: List<ChildRunSummary>,
        val needsFullReadFiles: List<String>,
    )

    sealed interface SubagentUsageResult {
        class Projected(val messages: List<StoredMessage>) : SubagentUsageResult
        data object Corrupt : SubagentUsageResult
        data object Fallback : SubagentUsageResult
    }

    fun readMemoryFile(file: File, prevSha256: ByteArray?): MemoryReadResult {
        if (!NativeCore.available) return MemoryReadResult.Fallback
        val statusOut = IntArray(1)
        val payload = try {
            NativeMemorySubagentJni.nativeReadMemoryFile(
                file.path.toByteArray(Charsets.UTF_8),
                prevSha256?.takeIf { it.size == 32 },
                statusOut,
            )
        } catch (_: UnsatisfiedLinkError) {
            return MemoryReadResult.Fallback
        }
        return when (statusOut[0]) {
            STATUS_UNCHANGED -> MemoryReadResult.Unchanged
            STATUS_EMPTY -> MemoryReadResult.Empty
            STATUS_CORRUPT -> MemoryReadResult.Corrupt
            STATUS_OK -> payload?.let(::decodeMemoryReadWire) ?: MemoryReadResult.Fallback
            else -> MemoryReadResult.Fallback
        }
    }

    fun encodeAndHashMemory(map: Map<String, MemoryEntry>): EncodedMemory? {
        if (!NativeCore.available || map.size > MAX_ENTRIES) return null
        val count = map.size
        val keys = Array(count) { "" }
        val values = Array(count) { "" }
        val updatedAts = LongArray(count)
        var i = 0
        for ((k, entry) in map) {
            keys[i] = k
            values[i] = entry.value
            updatedAts[i] = entry.updatedAt
            i++
        }
        val digestOut = ByteArray(32)
        val flagsOut = IntArray(1)
        val bytes = try {
            NativeMemorySubagentJni.nativeEncodeAndHashMemory(keys, values, updatedAts, digestOut, flagsOut)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return EncodedMemory(
            bytes = bytes,
            digest = digestOut,
            hasUnpairedSurrogate = (flagsOut[0] and 1) != 0,
        )
    }

    fun projectSubagentSummary(bytes: ByteArray): SubagentSummaryResult {
        if (!NativeCore.available) return SubagentSummaryResult.Fallback
        val statusOut = IntArray(1)
        val payload = try {
            NativeMemorySubagentJni.nativeProjectSubagentSummary(bytes, statusOut)
        } catch (_: UnsatisfiedLinkError) {
            return SubagentSummaryResult.Fallback
        }
        return when (statusOut[0]) {
            STATUS_CORRUPT -> SubagentSummaryResult.Corrupt
            STATUS_OK -> payload?.let(::decodeSummaryWire)?.let(SubagentSummaryResult::Summary)
                ?: SubagentSummaryResult.Fallback
            else -> SubagentSummaryResult.Fallback
        }
    }

    fun scanSubagentSummaries(dir: File, parentChatId: String): SubagentScanResult? {
        if (!NativeCore.available) return null
        val statusOut = IntArray(1)
        val payload = try {
            NativeMemorySubagentJni.nativeScanSubagentSummaries(
                dir.path.toByteArray(Charsets.UTF_8),
                parentChatId.toByteArray(Charsets.UTF_8),
                statusOut,
            )
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (statusOut[0]) {
            STATUS_EMPTY -> SubagentScanResult(emptyList(), emptyList())
            STATUS_OK -> payload?.let(::decodeScanWire)
            else -> null
        }
    }

    fun projectSubagentUsage(file: File, expectedId: String, expectedParentId: String): SubagentUsageResult {
        if (!NativeCore.available) return SubagentUsageResult.Fallback
        val statusOut = IntArray(1)
        val payload = try {
            NativeMemorySubagentJni.nativeProjectSubagentUsage(
                file.path.toByteArray(Charsets.UTF_8),
                expectedId.toByteArray(Charsets.UTF_8),
                expectedParentId.toByteArray(Charsets.UTF_8),
                statusOut,
            )
        } catch (_: UnsatisfiedLinkError) {
            return SubagentUsageResult.Fallback
        }
        return when (statusOut[0]) {
            STATUS_CORRUPT -> SubagentUsageResult.Corrupt
            STATUS_OK -> payload?.let(::decodeUsageWire)?.let(SubagentUsageResult::Projected)
                ?: SubagentUsageResult.Fallback
            else -> SubagentUsageResult.Fallback
        }
    }

    internal fun decodeMemoryReadWire(bytes: ByteArray): MemoryReadResult? {
        if (bytes.size < 40) return null
        return runCatching {
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != MAGIC_MEM_READ) return null
            val digest = ByteArray(32)
            input.get(digest)
            val count = input.int
            if (count !in 0..MAX_ENTRIES) return null
            val decoded = LinkedHashMap<String, MemoryEntry>(count + (count + 2) / 3)
            repeat(count) {
                val key = readUtf16(input)
                val value = readUtf16(input)
                val updatedAt = readLong(input)
                decoded[key] = MemoryEntry(value, updatedAt)
            }
            if (input.hasRemaining()) return null
            MemoryReadResult.Loaded(digest, decoded)
        }.getOrNull()
    }

    internal fun decodeSummaryWire(bytes: ByteArray): ChildRunSummary? {
        if (bytes.size < 4) return null
        return runCatching {
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != MAGIC_SUBAGENT_SUMMARY) return null
            val summary = readSummaryPayload(input)
            if (input.hasRemaining()) return null
            summary
        }.getOrNull()
    }

    internal fun decodeScanWire(bytes: ByteArray): SubagentScanResult? {
        if (bytes.size < 8) return null
        return runCatching {
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != MAGIC_SUBAGENT_SCAN) return null
            val count = input.int
            if (count !in 0..MAX_ENTRIES) return null
            val summaries = ArrayList<ChildRunSummary>(count)
            val needsFull = ArrayList<String>()
            repeat(count) {
                NativeJsonTree.valid(input.hasRemaining())
                when (input.get().toInt() and 0xff) {
                    SCAN_ITEM_SUMMARY -> summaries += readSummaryPayload(input)
                    SCAN_ITEM_NEEDS_FULL -> needsFull += readUtf16(input)
                    else -> return null
                }
            }
            if (input.hasRemaining()) return null
            SubagentScanResult(summaries, needsFull)
        }.getOrNull()
    }

    internal fun decodeUsageWire(bytes: ByteArray): List<StoredMessage>? {
        if (bytes.size < 12) return null
        return runCatching {
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != MAGIC_SUBAGENT_USAGE) return null
            val messageCount = input.int
            val assistantCount = input.int
            if (messageCount !in 0..MAX_ENTRIES || assistantCount !in 0..messageCount) return null
            if (messageCount == 0) {
                return if (input.hasRemaining()) null else emptyList()
            }
            val result = MutableList(messageCount) { USAGE_NON_ASSISTANT_PLACEHOLDER }
            repeat(assistantCount) {
                val index = readInt(input)
                NativeJsonTree.valid(index in 0 until messageCount)
                val timestamp = readLong(input)
                val prompt = readInt(input)
                val completion = readInt(input)
                val reasoning = readInt(input)
                val cached = readInt(input)
                val model = readUtf16(input)
                result[index] = StoredMessage(
                    id = "",
                    role = Roles.ASSISTANT,
                    model = model,
                    promptTokens = prompt,
                    completionTokens = completion,
                    reasoningTokens = reasoning,
                    cachedTokens = cached,
                    timestamp = timestamp,
                )
            }
            if (input.hasRemaining()) return null
            result
        }.getOrNull()
    }

    private fun readSummaryPayload(input: ByteBuffer): ChildRunSummary {
        NativeJsonTree.valid(input.remaining() >= 2)
        val statusIdx = input.get().toInt() and 0xff
        val flags = input.get().toInt() and 0xff
        NativeJsonTree.valid(statusIdx in SUBAGENT_STATUSES.indices)
        val status = SUBAGENT_STATUSES[statusIdx]
        val id = readUtf16(input)
        val parentChatId = readUtf16(input)
        val parentRunId = readUtf16(input)
        val name = readUtf16(input)
        val result = readUtf16(input)
        val task = readUtf16(input)
        val currentTool = readUtf16(input)
        val statusLine = readUtf16(input)
        val createdAt = readLong(input)
        val updatedAt = readLong(input)
        val totalTokens = readInt(input)
        val finishedAt = if ((flags and SUMMARY_FLAG_FINISHED_AT) != 0) readLong(input) else null

        NativeJsonTree.valid(input.remaining() >= 1)
        val approvalIdx = input.get().toInt() and 0xff
        NativeJsonTree.valid(approvalIdx in APPROVAL_MODES.indices)
        val approvalMode = APPROVAL_MODES[approvalIdx]
        val maxToolRounds = readInt(input)
        val timeoutSeconds = readInt(input)
        val profileId = readUtf16(input)
        val profileName = readUtf16(input)
        val assistantId = readUtf16(input)
        val assistantName = readUtf16(input)
        val providerId = readUtf16(input)
        val model = readUtf16(input)
        val extraInstructions = readUtf16(input)
        val toolsCount = readInt(input)
        NativeJsonTree.valid(toolsCount in 0..MAX_ENTRIES)
        val allowedTools = if (toolsCount == 0) emptyList() else List(toolsCount) { readUtf16(input) }
        val actionsCount = readInt(input)
        NativeJsonTree.valid(actionsCount in 0..MAX_ENTRIES)
        val allowedActions = if (actionsCount == 0) {
            emptyMap()
        } else {
            val map = LinkedHashMap<String, List<String>>(actionsCount + (actionsCount + 2) / 3)
            repeat(actionsCount) {
                val toolName = readUtf16(input)
                val listCount = readInt(input)
                NativeJsonTree.valid(listCount in 0..MAX_ENTRIES)
                map[toolName] = if (listCount == 0) emptyList() else List(listCount) { readUtf16(input) }
            }
            map
        }

        val config = ChildRunConfig(
            profileId = profileId,
            profileName = profileName,
            assistantId = assistantId,
            assistantName = assistantName,
            providerId = providerId,
            model = model,
            approvalMode = approvalMode,
            allowedTools = allowedTools,
            allowedActions = allowedActions,
            maxToolRounds = maxToolRounds,
            timeoutSeconds = timeoutSeconds,
            extraInstructions = extraInstructions,
        )
        return ChildRunSummary(
            id = id,
            parentChatId = parentChatId,
            parentRunId = parentRunId,
            name = name,
            status = status,
            result = result,
            config = config,
            createdAt = createdAt,
            updatedAt = updatedAt,
            task = task,
            currentTool = currentTool,
            statusLine = statusLine,
            finishedAt = finishedAt,
            totalTokens = totalTokens,
        )
    }

    private fun readInt(input: ByteBuffer): Int = NativeJsonTree.integer(input)

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
    }

    private fun readUtf16(input: ByteBuffer): String {
        val units = NativeJsonTree.integer(input)
        NativeJsonTree.valid(units in 0..MAX_STRING_UNITS && units.toLong() * 2L <= input.remaining())
        return NativeJsonTree.readUtf16String(input, units)
    }
}

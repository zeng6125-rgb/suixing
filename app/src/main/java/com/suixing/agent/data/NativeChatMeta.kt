package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeChatMetaJni {
    external fun nativeScanDir(dirUtf8: ByteArray, sink: NativeChatMetaScanSink): Int
    external fun nativeStat(pathUtf8: ByteArray, outFields: LongArray): Int
    external fun nativeDecode(bytes: ByteArray, sink: NativeChatMetaDecodeSink): Boolean
    external fun nativeEncode(strings: Array<String?>, ints: IntArray, longs: LongArray): ByteArray?
}

@Keep
internal class NativeChatMetaScanSink(private val dir: File) {
    var result: NativeChatMeta.ScanOutcome.Scanned? = null

    /** The native buffer is borrowed until this method returns. */
    @Keep
    fun accept(input: ByteBuffer) {
        result = NativeChatMeta.decodeScanBuffer(dir, input)
    }
}

@Keep
internal class NativeChatMetaDecodeSink {
    var meta: ChatStore.ConversationMeta? = null

    /** The native buffer is borrowed until this method returns. */
    @Keep
    fun accept(input: ByteBuffer) {
        meta = NativeChatMeta.decodeSingleBuffer(input)
    }
}

internal object NativeChatMeta {
    private const val STATUS_OK = 0
    private const val STATUS_NOT_FOUND = 5

    internal const val MAGIC_SCAN = 0x314D_5853 // "SXM1"
    internal const val MAGIC_ONE = 0x3143_5853 // "SXC1"

    internal const val ENTRY_STATUS_OK = 0
    internal const val ENTRY_STATUS_INVALID = 1
    internal const val ENTRY_STATUS_FALLBACK = 2

    private const val MAX_PATH_BYTES = 4096
    private const val MAX_META_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_DIRECT_STRING_UNITS = 4 * 1_048_576
    private const val MAX_COLLECTION_ITEMS = 65_536
    private const val MAX_SCAN_ITEMS = 100_000

    // Presence bitmask for binary `ConversationMeta`.
    internal const val BIT_PINNED = 1 shl 0
    internal const val BIT_ARCHIVED = 1 shl 1
    internal const val BIT_ASSISTANT_ID = 1 shl 2
    internal const val BIT_ACTIVE_RUNS = 1 shl 3
    internal const val BIT_PROVIDER_ID = 1 shl 4
    internal const val BIT_MODEL = 1 shl 5
    internal const val BIT_REASONING_EFFORT = 1 shl 6
    internal const val BIT_APPROVAL_MODE = 1 shl 7
    internal const val APPROVAL_MODE_SHIFT = 8
    internal const val BIT_CHECKPOINTS = 1 shl 10
    internal const val BIT_GEN = 1 shl 11
    internal const val BIT_LOG_BYTES = 1 shl 12
    internal const val BIT_MESSAGE_COUNT = 1 shl 13
    internal const val BIT_TURN_COUNT = 1 shl 14
    internal const val BIT_LAST_MESSAGE_ID = 1 shl 15
    internal const val BIT_TOTALS = 1 shl 16
    internal const val BIT_TOTALS_AT = 1 shl 17

    // Presence bitmask for binary `ChatTotals`.
    internal const val TB_TURNS = 1 shl 0
    internal const val TB_STEPS = 1 shl 1
    internal const val TB_PROMPT_TOKENS = 1 shl 2
    internal const val TB_COMPLETION_TOKENS = 1 shl 3
    internal const val TB_CACHED_TOKENS = 1 shl 4
    internal const val TB_ELAPSED_MS = 1 shl 5
    internal const val TB_FIRST_TOKEN_MS = 1 shl 6
    internal const val TB_CONTEXT_TOKENS = 1 shl 7
    internal const val TB_LONGEST_TURN_TOKENS = 1 shl 8
    internal const val TB_TRAILING_RUN_ID = 1 shl 9
    internal const val TB_TRAILING_RUN_PROMPT = 1 shl 10
    internal const val TB_TRAILING_RUN_COMPLETION = 1 shl 11
    internal const val TB_WALL_ELAPSED_MS = 1 shl 12
    internal const val TB_TRAILING_RUN_REQUEST_MS = 1 shl 13
    internal const val TB_TRAILING_RUN_WALL_MS = 1 shl 14

    // Input flags for `sx_chat_meta_encode`.
    internal const val ENC_FLAG_PINNED = 1 shl 0
    internal const val ENC_FLAG_ARCHIVED = 1 shl 1
    internal const val ENC_FLAG_APPROVAL_PRESENT = 1 shl 2
    internal const val ENC_APPROVAL_SHIFT = 3
    internal const val ENC_FLAG_WALL_ELAPSED_PRESENT = 1 shl 5
    internal const val ENC_FLAG_TRAILING_WALL_PRESENT = 1 shl 6

    private val APPROVAL_MODES = ApprovalMode.entries

    internal enum class EntryStatus { OK, INVALID, FALLBACK }

    internal data class ScannedEntry(
        val fileName: String,
        val status: EntryStatus,
        val key: ChatStore.MetaKey,
        val meta: ChatStore.ConversationMeta?,
    )

    internal sealed interface ScanOutcome {
        data object DirectoryMissing : ScanOutcome
        data class Scanned(
            val entries: List<ScannedEntry>,
            val logNames: List<String>,
        ) : ScanOutcome
    }

    internal sealed interface StatOutcome {
        data object NotFound : StatOutcome
        data class Found(val key: ChatStore.MetaKey) : StatOutcome
        data object Fallback : StatOutcome
    }

    internal class PackedEncodeRequest(
        val strings: Array<String?>,
        val ints: IntArray,
        val longs: LongArray,
    )

    fun scanDir(dir: File): ScanOutcome? {
        if (!NativeCore.available) return null
        val pathBytes = dir.absolutePath.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val sink = NativeChatMetaScanSink(dir)
        val status = try {
            NativeChatMetaJni.nativeScanDir(pathBytes, sink)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } catch (_: Throwable) {
            return null
        }
        return when (status) {
            STATUS_OK -> sink.result
            STATUS_NOT_FOUND -> ScanOutcome.DirectoryMissing
            else -> null
        }
    }

    fun stat(file: File): StatOutcome {
        if (!NativeCore.available) return StatOutcome.Fallback
        val absolutePath = file.absolutePath
        val pathBytes = absolutePath.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return StatOutcome.Fallback
        val fields = LongArray(6)
        val status = try {
            NativeChatMetaJni.nativeStat(pathBytes, fields)
        } catch (_: UnsatisfiedLinkError) {
            return StatOutcome.Fallback
        } catch (_: Throwable) {
            return StatOutcome.Fallback
        }
        return when (status) {
            STATUS_OK -> StatOutcome.Found(
                ChatStore.MetaKey(
                    path = absolutePath,
                    length = fields[0],
                    modifiedSec = fields[1],
                    modifiedNsec = fields[2].toInt(),
                    dev = fields[3],
                    ino = fields[4],
                    hasNativeIdentity = fields[5] != 0L,
                    javaIdentity = null,
                ),
            )
            STATUS_NOT_FOUND -> StatOutcome.NotFound
            else -> StatOutcome.Fallback
        }
    }

    fun decode(bytes: ByteArray): ChatStore.ConversationMeta? {
        if (!NativeCore.available || bytes.size > MAX_META_FILE_BYTES) return null
        val sink = NativeChatMetaDecodeSink()
        val ok = try {
            NativeChatMetaJni.nativeDecode(bytes, sink)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } catch (_: Throwable) {
            return null
        }
        return if (ok) sink.meta else null
    }

    fun encode(meta: ChatStore.ConversationMeta): ByteArray? {
        if (!NativeCore.available) return null
        if (meta.activeRuns.size > MAX_COLLECTION_ITEMS || meta.checkpoints.size > MAX_COLLECTION_ITEMS) {
            return null
        }
        val packed = packEncodeRequest(meta)
        return try {
            NativeChatMetaJni.nativeEncode(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    internal fun packEncodeRequest(meta: ChatStore.ConversationMeta): PackedEncodeRequest {
        val activeRuns = meta.activeRuns
        val checkpoints = meta.checkpoints
        val totals = meta.totals
        val wallElapsed = totals.wallElapsedMs
        val trailingWall = totals.trailingRunWallMs

        val strCount = 8 + activeRuns.size * 2 + checkpoints.size * 5
        val intCount = 13 + checkpoints.size * 2
        val longCount = 9 +
            (if (wallElapsed != null) 1 else 0) +
            (if (trailingWall != null) 1 else 0) +
            checkpoints.size

        val strings = arrayOfNulls<String>(strCount)
        val ints = IntArray(intCount)
        val longs = LongArray(longCount)

        var flags = 0
        if (meta.pinned) flags = flags or ENC_FLAG_PINNED
        if (meta.archived) flags = flags or ENC_FLAG_ARCHIVED
        meta.approvalMode?.let { mode ->
            flags = flags or ENC_FLAG_APPROVAL_PRESENT or (mode.ordinal shl ENC_APPROVAL_SHIFT)
        }
        if (wallElapsed != null) flags = flags or ENC_FLAG_WALL_ELAPSED_PRESENT
        if (trailingWall != null) flags = flags or ENC_FLAG_TRAILING_WALL_PRESENT

        var ip = 0
        ints[ip++] = flags
        ints[ip++] = activeRuns.size
        ints[ip++] = checkpoints.size
        ints[ip++] = meta.gen
        ints[ip++] = meta.messageCount
        ints[ip++] = meta.turnCount
        ints[ip++] = totals.turns
        ints[ip++] = totals.steps
        ints[ip++] = totals.promptTokens
        ints[ip++] = totals.completionTokens
        ints[ip++] = totals.cachedTokens
        ints[ip++] = totals.contextTokens
        ints[ip++] = meta.totalsAt

        var lp = 0
        longs[lp++] = meta.createdAt
        longs[lp++] = meta.updatedAt
        longs[lp++] = meta.logBytes
        longs[lp++] = totals.elapsedMs
        longs[lp++] = totals.firstTokenMs
        longs[lp++] = totals.longestTurnTokens
        longs[lp++] = totals.trailingRunPromptTokens
        longs[lp++] = totals.trailingRunCompletionTokens
        longs[lp++] = totals.trailingRunRequestMs
        if (wallElapsed != null) longs[lp++] = wallElapsed
        if (trailingWall != null) longs[lp++] = trailingWall

        var sp = 0
        strings[sp++] = meta.id
        strings[sp++] = meta.title
        strings[sp++] = meta.assistantId
        strings[sp++] = meta.providerId
        strings[sp++] = meta.model
        strings[sp++] = meta.reasoningEffort
        strings[sp++] = meta.lastMessageId
        strings[sp++] = totals.trailingRunId

        for ((k, v) in activeRuns) {
            strings[sp++] = k
            strings[sp++] = v
        }
        for (i in checkpoints.indices) {
            val cp = checkpoints[i]
            ints[ip++] = cp.messages
            ints[ip++] = cp.promptTokens
            longs[lp++] = cp.at
            strings[sp++] = cp.id
            strings[sp++] = cp.fromMessageId
            strings[sp++] = cp.toMessageId
            strings[sp++] = cp.summary
            strings[sp++] = cp.anchorId
        }
        return PackedEncodeRequest(strings, ints, longs)
    }

    internal fun decodeSingleBuffer(input: ByteBuffer): ChatStore.ConversationMeta {
        input.order(ByteOrder.LITTLE_ENDIAN)
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_ONE)
        val meta = decodeBinaryMeta(input)
        NativeJsonTree.valid(!input.hasRemaining())
        return meta
    }

    internal fun decodeScanBuffer(dir: File, input: ByteBuffer): ScanOutcome.Scanned {
        input.order(ByteOrder.LITTLE_ENDIAN)
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SCAN)
        val metaCount = NativeJsonTree.integer(input)
        val logCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(metaCount in 0..MAX_SCAN_ITEMS && logCount in 0..MAX_SCAN_ITEMS)

        val entries = ArrayList<ScannedEntry>(metaCount)
        repeat(metaCount) {
            NativeJsonTree.valid(input.remaining() >= 2 + 8 + 8 + 4 + 8 + 8)
            val statusCode = input.get().toInt() and 0xff
            val hasNativeIdentity = input.get().toInt() != 0
            val size = input.long
            val mtimeSec = input.long
            val mtimeNsec = input.int
            val dev = input.long
            val ino = input.long
            val fileName = readString(input)
            val status = when (statusCode) {
                ENTRY_STATUS_OK -> EntryStatus.OK
                ENTRY_STATUS_INVALID -> EntryStatus.INVALID
                ENTRY_STATUS_FALLBACK -> EntryStatus.FALLBACK
                else -> {
                    NativeJsonTree.valid(false)
                    EntryStatus.FALLBACK
                }
            }
            val meta = if (status == EntryStatus.OK) {
                val payloadLen = NativeJsonTree.integer(input)
                NativeJsonTree.valid(payloadLen >= 0 && payloadLen <= input.remaining())
                val endPos = input.position() + payloadLen
                val parsed = decodeBinaryMeta(input)
                NativeJsonTree.valid(input.position() == endPos)
                parsed
            } else {
                null
            }
            val key = ChatStore.MetaKey(
                path = File(dir, fileName).absolutePath,
                length = size,
                modifiedSec = mtimeSec,
                modifiedNsec = mtimeNsec,
                dev = dev,
                ino = ino,
                hasNativeIdentity = hasNativeIdentity,
                javaIdentity = null,
            )
            entries.add(ScannedEntry(fileName = fileName, status = status, key = key, meta = meta))
        }

        val logNames = ArrayList<String>(logCount)
        repeat(logCount) {
            logNames.add(readString(input))
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return ScanOutcome.Scanned(entries = entries, logNames = logNames)
    }

    internal fun decodeBinaryMeta(input: ByteBuffer): ChatStore.ConversationMeta {
        val presence = NativeJsonTree.integer(input)
        val id = readString(input)
        val title = readString(input)
        val createdAt = readLong(input)
        val updatedAt = readLong(input)
        val pinned = (presence and BIT_PINNED) != 0
        val archived = (presence and BIT_ARCHIVED) != 0
        val assistantId = if ((presence and BIT_ASSISTANT_ID) != 0) readString(input) else ""
        val activeRuns = if ((presence and BIT_ACTIVE_RUNS) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            val map = LinkedHashMap<String, String>(n + (n + 2) / 3)
            repeat(n) {
                val k = readString(input)
                val v = readString(input)
                map[k] = v
            }
            map
        } else {
            emptyMap()
        }
        val providerId = if ((presence and BIT_PROVIDER_ID) != 0) readString(input) else null
        val model = if ((presence and BIT_MODEL) != 0) readString(input) else null
        val reasoningEffort = if ((presence and BIT_REASONING_EFFORT) != 0) readString(input) else null
        val approvalMode = if ((presence and BIT_APPROVAL_MODE) != 0) {
            val code = (presence ushr APPROVAL_MODE_SHIFT) and 0x03
            NativeJsonTree.valid(code in APPROVAL_MODES.indices)
            APPROVAL_MODES[code]
        } else {
            null
        }
        val checkpoints = if ((presence and BIT_CHECKPOINTS) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) {
                NativeJsonTree.valid(input.hasRemaining())
                val cpFlags = input.get().toInt() and 0xff
                val cpId = readString(input)
                val cpAt = readLong(input)
                val fromId = readString(input)
                val toId = readString(input)
                val summary = readString(input)
                val messages = NativeJsonTree.integer(input)
                val promptTokens = NativeJsonTree.integer(input)
                val anchorId = if ((cpFlags and 1) != 0) readString(input) else ""
                ContextCheckpoint(
                    id = cpId,
                    at = cpAt,
                    fromMessageId = fromId,
                    toMessageId = toId,
                    summary = summary,
                    messages = messages,
                    promptTokens = promptTokens,
                    anchorId = anchorId,
                )
            }
        } else {
            emptyList()
        }
        val gen = if ((presence and BIT_GEN) != 0) NativeJsonTree.integer(input) else 0
        val logBytes = if ((presence and BIT_LOG_BYTES) != 0) readLong(input) else 0L
        val messageCount = if ((presence and BIT_MESSAGE_COUNT) != 0) NativeJsonTree.integer(input) else 0
        val turnCount = if ((presence and BIT_TURN_COUNT) != 0) NativeJsonTree.integer(input) else 0
        val lastMessageId = if ((presence and BIT_LAST_MESSAGE_ID) != 0) readString(input) else ""
        val totals = if ((presence and BIT_TOTALS) != 0) {
            NativeJsonTree.valid(input.remaining() >= 2)
            val mask = input.short.toInt() and 0xffff
            val turns = if ((mask and TB_TURNS) != 0) NativeJsonTree.integer(input) else 0
            val steps = if ((mask and TB_STEPS) != 0) NativeJsonTree.integer(input) else 0
            val promptTokens = if ((mask and TB_PROMPT_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val completionTokens = if ((mask and TB_COMPLETION_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val cachedTokens = if ((mask and TB_CACHED_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val elapsedMs = if ((mask and TB_ELAPSED_MS) != 0) readLong(input) else 0L
            val firstTokenMs = if ((mask and TB_FIRST_TOKEN_MS) != 0) readLong(input) else 0L
            val contextTokens = if ((mask and TB_CONTEXT_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val longestTurnTokens = if ((mask and TB_LONGEST_TURN_TOKENS) != 0) readLong(input) else 0L
            val trailingRunId = if ((mask and TB_TRAILING_RUN_ID) != 0) readString(input) else null
            val trailingRunPromptTokens = if ((mask and TB_TRAILING_RUN_PROMPT) != 0) readLong(input) else 0L
            val trailingRunCompletionTokens = if ((mask and TB_TRAILING_RUN_COMPLETION) != 0) readLong(input) else 0L
            val wallElapsedMs = if ((mask and TB_WALL_ELAPSED_MS) != 0) readLong(input) else null
            val trailingRunRequestMs = if ((mask and TB_TRAILING_RUN_REQUEST_MS) != 0) readLong(input) else 0L
            val trailingRunWallMs = if ((mask and TB_TRAILING_RUN_WALL_MS) != 0) readLong(input) else null
            ChatTotals(
                turns = turns,
                steps = steps,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                cachedTokens = cachedTokens,
                elapsedMs = elapsedMs,
                firstTokenMs = firstTokenMs,
                contextTokens = contextTokens,
                longestTurnTokens = longestTurnTokens,
                trailingRunId = trailingRunId,
                trailingRunPromptTokens = trailingRunPromptTokens,
                trailingRunCompletionTokens = trailingRunCompletionTokens,
                wallElapsedMs = wallElapsedMs,
                trailingRunRequestMs = trailingRunRequestMs,
                trailingRunWallMs = trailingRunWallMs,
            )
        } else {
            ChatTotals.EMPTY
        }
        val totalsAt = if ((presence and BIT_TOTALS_AT) != 0) NativeJsonTree.integer(input) else -1

        return ChatStore.ConversationMeta(
            id = id,
            title = title,
            createdAt = createdAt,
            updatedAt = updatedAt,
            pinned = pinned,
            archived = archived,
            assistantId = assistantId,
            activeRuns = activeRuns,
            providerId = providerId,
            model = model,
            reasoningEffort = reasoningEffort,
            approvalMode = approvalMode,
            checkpoints = checkpoints,
            gen = gen,
            logBytes = logBytes,
            messageCount = messageCount,
            turnCount = turnCount,
            lastMessageId = lastMessageId,
            totals = totals,
            totalsAt = totalsAt,
        )
    }

    private fun readString(input: ByteBuffer): String {
        val length = NativeJsonTree.integer(input)
        NativeJsonTree.valid(length in 0..MAX_DIRECT_STRING_UNITS && length.toLong() * 2L <= input.remaining())
        if (length == 0) return ""
        if (length >= 64 && !input.hasArray()) {
            val chars = CharArray(length)
            input.asCharBuffer().get(chars)
            input.position(input.position() + length * 2)
            return String(chars)
        }
        return NativeJsonTree.readUtf16String(input, length)
    }

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
    }
}

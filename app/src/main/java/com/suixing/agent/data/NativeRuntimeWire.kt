package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.agent.ChildRunRecord
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import com.suixing.agent.terminal.TerminalInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.JsonObject

internal object NativeRuntimeWireJni {
    external fun nativeReadChildRecord(
        pathUtf8: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeDecodeChildRecord(
        bytes: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeEncodeChildRecord(
        strings: Array<String?>, ints: IntArray, longs: LongArray,
    ): ByteArray?

    external fun nativeReadLiveDraft(
        pathUtf8: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeDecodeLiveDraft(
        bytes: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeEncodeLiveDraft(
        strings: Array<String?>, ints: IntArray, longs: LongArray,
    ): ByteArray?

    external fun nativeReadMessageList(
        pathUtf8: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeDecodeMessageList(
        bytes: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeEncodeMessageList(
        strings: Array<String?>, ints: IntArray, longs: LongArray,
    ): ByteArray?

    external fun nativeReadTerminalList(
        pathUtf8: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeDecodeTerminalList(
        bytes: ByteArray, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeEncodeTerminalList(
        strings: Array<String?>, ints: IntArray,
    ): ByteArray?

    external fun nativeSlashParseCommand(
        text: String, outRanges: IntArray,
    ): Int

    external fun nativeSlashParseJsonObject(
        text: String, sink: NativeRuntimeWireBufferSink<*>,
    ): Int

    external fun nativeSlashFilterCommands(
        text: String, names: Array<String?>, limit: Int, mode: Int, sink: NativeRuntimeWireBufferSink<*>,
    ): Int
}

@Keep
internal class NativeRuntimeWireBufferSink<T>(private val decode: (ByteBuffer) -> T) {
    var result: T? = null
        private set

    /** The native DirectByteBuffer is borrowed until this synchronous callback returns. */
    @Keep
    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        result = decode(input)
    }
}

/**
 * Zero-DOM Safe Rust wire bridge for runtime hot paths:
 * - [com.suixing.agent.agent.SubagentRecords] full [ChildRunRecord]
 * - [ChatRepository] [LiveDraft] and `List<StoredMessage>` recovery payloads
 * - [com.suixing.agent.terminal.TerminalSessionManager] `List<TerminalInfo>` snapshots
 * - [com.suixing.agent.ui.chat.SlashCommand] token/argument parsing and command filtering
 */
internal object NativeRuntimeWire {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_MISSING = 5
    internal const val STATUS_NOT_MATCH = 6

    internal const val MAGIC_CHILD_RECORD = 0x3152_4353 // "SCR1"
    internal const val MAGIC_LIVE_DRAFT = 0x3144_4C53 // "SLD1"
    internal const val MAGIC_MSG_LIST = 0x314C_4D53 // "SML1"
    internal const val MAGIC_TERMINAL_LIST = 0x3153_5453 // "STS1"
    internal const val MAGIC_SLASH_JSON = 0x314A_5353 // "SSJ1"
    internal const val MAGIC_SLASH_FILTER = 0x3146_5353 // "SSF1"

    // StoredMessage decode bitmask
    internal const val MSG_BIT_TEXT = 1 shl 0
    internal const val MSG_BIT_REASONING = 1 shl 1
    internal const val MSG_BIT_TOOL_NAME = 1 shl 2
    internal const val MSG_BIT_TOOL_ARGS = 1 shl 3
    internal const val MSG_BIT_TOOL_OUTPUT = 1 shl 4
    internal const val MSG_BIT_TOOL_OK_PRESENT = 1 shl 5
    internal const val MSG_BIT_TOOL_OK_TRUE = 1 shl 6
    internal const val MSG_BIT_TOOL_CALL_ID = 1 shl 7
    internal const val MSG_BIT_IMAGE_BASE64 = 1 shl 8
    internal const val MSG_BIT_IMAGES_BASE64 = 1 shl 9
    internal const val MSG_BIT_TOOL_CALLS = 1 shl 10
    internal const val MSG_BIT_RUN_ID = 1 shl 11
    internal const val MSG_BIT_MODEL = 1 shl 12
    internal const val MSG_BIT_PROMPT_TOKENS = 1 shl 13
    internal const val MSG_BIT_COMPLETION_TOKENS = 1 shl 14
    internal const val MSG_BIT_REASONING_TOKENS = 1 shl 15
    internal const val MSG_BIT_CACHED_TOKENS = 1 shl 16
    internal const val MSG_BIT_ELAPSED_MS = 1 shl 17
    internal const val MSG_BIT_FIRST_TOKEN_MS = 1 shl 18
    internal const val MSG_BIT_EDITED_TRUE = 1 shl 19
    internal const val MSG_BIT_TRACE_NOTE = 1 shl 20
    internal const val MSG_BIT_STEER_TRUE = 1 shl 21
    internal const val MSG_BIT_FILE_ACTIVITIES = 1 shl 22
    internal const val MSG_BIT_RUN_ELAPSED_MS = 1 shl 23
    private const val MSG_ALL_BITS = (1 shl 24) - 1

    internal const val FA_BIT_ADDED_LINES = 1 shl 3
    internal const val FA_BIT_REMOVED_LINES = 1 shl 4
    internal const val FA_BIT_SIZE_BYTES = 1 shl 5
    internal const val FA_BIT_DESCRIPTION = 1 shl 6
    internal const val FA_BIT_PREVIOUS_PATH = 1 shl 7

    // StoredMessage encode input flags
    internal const val ENC_MSG_TOOL_OK_PRESENT = 1 shl 0
    internal const val ENC_MSG_TOOL_OK_TRUE = 1 shl 1
    internal const val ENC_MSG_EDITED = 1 shl 2
    internal const val ENC_MSG_STEER = 1 shl 3
    internal const val ENC_MSG_RUN_ELAPSED_PRESENT = 1 shl 4
    internal const val ENC_FA_ADDED_LINES = 1 shl 3
    internal const val ENC_FA_REMOVED_LINES = 1 shl 4
    internal const val ENC_FA_SIZE_BYTES = 1 shl 5

    // ChildRunRecord decode wire flags
    internal const val CR_APPROVAL_SHIFT = 3
    internal const val CR_BIT_LIVE_TEXT = 1 shl 5
    internal const val CR_BIT_LIVE_REASONING = 1 shl 6
    internal const val CR_BIT_CURRENT_TOOL = 1 shl 7
    internal const val CR_BIT_CURRENT_TOOL_ARGS = 1 shl 8
    internal const val CR_BIT_STATUS_LINE = 1 shl 9
    internal const val CR_BIT_RESULT = 1 shl 10
    internal const val CR_BIT_FINISHED_AT = 1 shl 11
    internal const val CR_BIT_SAVE_ERROR = 1 shl 12
    internal const val CR_BIT_MESSAGES = 1 shl 13
    private const val CR_ALL_BITS = (1 shl 14) - 1

    internal const val CFG_BIT_PROFILE_ID = 1 shl 0
    internal const val CFG_BIT_PROFILE_NAME_CUSTOM = 1 shl 1
    internal const val CFG_BIT_ASSISTANT_ID = 1 shl 2
    internal const val CFG_BIT_ASSISTANT_NAME_CUSTOM = 1 shl 3
    internal const val CFG_BIT_PROVIDER_ID = 1 shl 4
    internal const val CFG_BIT_MODEL = 1 shl 5
    internal const val CFG_BIT_ALLOWED_TOOLS = 1 shl 6
    internal const val CFG_BIT_ALLOWED_ACTIONS = 1 shl 7
    internal const val CFG_BIT_MAX_TOOL_ROUNDS = 1 shl 8
    internal const val CFG_BIT_TIMEOUT_SECONDS = 1 shl 9
    internal const val CFG_BIT_EXTRA_INSTRUCTIONS = 1 shl 10
    private const val CFG_ALL_BITS = (1 shl 11) - 1

    internal const val ENC_CR_FINISHED_AT_PRESENT = 1 shl 5

    // LiveDraft decode wire flags
    internal const val LD_BIT_REASONING = 1 shl 0
    internal const val LD_BIT_MESSAGES = 1 shl 1
    internal const val LD_BIT_MESSAGE_SNAPSHOT = 1 shl 2
    internal const val LD_BIT_PENDING_PROMPT = 1 shl 3
    private const val LD_ALL_BITS = (1 shl 4) - 1

    // TerminalInfo decode wire flags
    internal const val TI_BIT_PID = 1 shl 0
    internal const val TI_BIT_PHASE_CUSTOM = 1 shl 1
    internal const val TI_BIT_OWNER_CHAT_ID = 1 shl 2
    internal const val TI_BIT_EXIT_CODE = 1 shl 3
    internal const val TI_BIT_NOTE = 1 shl 4
    private const val TI_ALL_BITS = (1 shl 5) - 1

    internal const val ENC_TI_HAS_PID = 1 shl 0
    internal const val ENC_TI_HAS_EXIT_CODE = 1 shl 1

    internal const val SLASH_FILTER_PREFIX = 0
    internal const val SLASH_FILTER_FUZZY = 1

    private const val MAX_PATH_BYTES = 4096
    private const val MAX_COLLECTION_ITEMS = 65_536
    private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576
    private const val MAX_SLASH_JSON_UNITS = 1_048_576

    private val SUBAGENT_STATUSES = SubagentStatus.entries
    private val APPROVAL_MODES = ApprovalMode.entries
    private val FILE_ACTIVITY_KINDS = FileActivityKind.entries

    internal sealed interface ReadResult<out T> {
        class Loaded<T>(val value: T) : ReadResult<T>
        object Missing : ReadResult<Nothing>
        object Fallback : ReadResult<Nothing>
    }

    internal sealed interface DecodeResult<out T> {
        class Loaded<T>(val value: T) : DecodeResult<T>
        object Fallback : DecodeResult<Nothing>
    }

    internal sealed interface SlashParseResult {
        class Matched(
            val tokenStart: Int,
            val tokenEnd: Int,
            val argStart: Int,
            val argEnd: Int,
        ) : SlashParseResult

        object NotMatch : SlashParseResult
        object Fallback : SlashParseResult
    }

    internal class PackedIntLongStringEncode(
        val strings: Array<String?>,
        val ints: IntArray,
        val longs: LongArray,
    )

    internal class PackedTerminalEncode(
        val strings: Array<String?>,
        val ints: IntArray,
    )

    // ─── 1. SubagentRecords: ChildRunRecord ─────────────────────────────────

    fun readChildRunRecord(file: File): ReadResult<ChildRunRecord> =
        readWireFile(file, ::decodeChildRunRecordBuffer, NativeRuntimeWireJni::nativeReadChildRecord)

    fun decodeChildRunRecord(bytes: ByteArray): DecodeResult<ChildRunRecord> =
        decodeWireBytes(bytes, ::decodeChildRunRecordBuffer, NativeRuntimeWireJni::nativeDecodeChildRecord)

    fun encodeChildRunRecord(record: ChildRunRecord): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packChildRunRecordEncode(record) ?: return null
        return try {
            NativeRuntimeWireJni.nativeEncodeChildRecord(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 2. ChatRepository: LiveDraft & List<StoredMessage> ─────────────────

    fun readLiveDraft(file: File): ReadResult<LiveDraft> =
        readWireFile(file, ::decodeLiveDraftBuffer, NativeRuntimeWireJni::nativeReadLiveDraft)

    fun decodeLiveDraft(bytes: ByteArray): DecodeResult<LiveDraft> =
        decodeWireBytes(bytes, ::decodeLiveDraftBuffer, NativeRuntimeWireJni::nativeDecodeLiveDraft)

    fun encodeLiveDraft(draft: LiveDraft): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packLiveDraftEncode(draft) ?: return null
        return try {
            NativeRuntimeWireJni.nativeEncodeLiveDraft(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun readStoredMessageList(file: File): ReadResult<List<StoredMessage>> =
        readWireFile(file, ::decodeStoredMessageListBuffer, NativeRuntimeWireJni::nativeReadMessageList)

    fun decodeStoredMessageList(bytes: ByteArray): DecodeResult<List<StoredMessage>> =
        decodeWireBytes(bytes, ::decodeStoredMessageListBuffer, NativeRuntimeWireJni::nativeDecodeMessageList)

    fun encodeStoredMessageList(messages: List<StoredMessage>): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packStoredMessageListEncode(messages) ?: return null
        return try {
            NativeRuntimeWireJni.nativeEncodeMessageList(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 3. TerminalSessionManager: List<TerminalInfo> ──────────────────────

    fun readTerminalSessions(file: File): ReadResult<List<TerminalInfo>> =
        readWireFile(file, ::decodeTerminalSessionsBuffer, NativeRuntimeWireJni::nativeReadTerminalList)

    fun decodeTerminalSessions(bytes: ByteArray): DecodeResult<List<TerminalInfo>> =
        decodeWireBytes(bytes, ::decodeTerminalSessionsBuffer, NativeRuntimeWireJni::nativeDecodeTerminalList)

    fun encodeTerminalSessions(items: List<TerminalInfo>): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packTerminalSessionsEncode(items) ?: return null
        return try {
            NativeRuntimeWireJni.nativeEncodeTerminalList(packed.strings, packed.ints)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 4. SlashCommand Parsing, JSON Arguments & Filtering ────────────────

    fun parseSlashCommandSpan(text: String): SlashParseResult {
        if (!NativeCore.available) return SlashParseResult.Fallback
        val outRanges = IntArray(4)
        val status = try {
            NativeRuntimeWireJni.nativeSlashParseCommand(text, outRanges)
        } catch (_: UnsatisfiedLinkError) {
            return SlashParseResult.Fallback
        } catch (_: Exception) {
            return SlashParseResult.Fallback
        }
        return when (status) {
            STATUS_OK -> SlashParseResult.Matched(
                tokenStart = outRanges[0],
                tokenEnd = outRanges[1],
                argStart = outRanges[2],
                argEnd = outRanges[3],
            )
            STATUS_NOT_MATCH -> SlashParseResult.NotMatch
            else -> SlashParseResult.Fallback
        }
    }

    fun parseSlashJsonObject(text: String): DecodeResult<JsonObject> {
        if (!NativeCore.available || text.isEmpty() || text.length > MAX_SLASH_JSON_UNITS) {
            return DecodeResult.Fallback
        }
        val sink = NativeRuntimeWireBufferSink(::decodeSlashJsonObjectBuffer)
        val status = try {
            NativeRuntimeWireJni.nativeSlashParseJsonObject(text, sink)
        } catch (_: UnsatisfiedLinkError) {
            return DecodeResult.Fallback
        } catch (_: Exception) {
            return DecodeResult.Fallback
        }
        return if (status == STATUS_OK && sink.result != null) {
            DecodeResult.Loaded(sink.result!!)
        } else {
            DecodeResult.Fallback
        }
    }

    fun filterSlashCommands(
        text: String,
        names: List<String>,
        limit: Int = 5,
        fuzzy: Boolean = false,
    ): IntArray? {
        if (!NativeCore.available || limit < 0 || names.size > MAX_COLLECTION_ITEMS) return null
        val arr = Array<String?>(names.size) { names[it] }
        val mode = if (fuzzy) SLASH_FILTER_FUZZY else SLASH_FILTER_PREFIX
        val sink = NativeRuntimeWireBufferSink { buf -> decodeSlashFilterBuffer(buf, names.size, limit) }
        val status = try {
            NativeRuntimeWireJni.nativeSlashFilterCommands(text, arr, limit, mode, sink)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } catch (_: Exception) {
            return null
        }
        return if (status == STATUS_OK) sink.result else null
    }

    // ─── Shared Native Dispatch Helpers ─────────────────────────────────────

    private inline fun <T> readWireFile(
        file: File,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeRuntimeWireBufferSink<T>) -> Int,
    ): ReadResult<T> {
        if (!NativeCore.available) return ReadResult.Fallback
        val pathUtf8 = file.path.toByteArray(Charsets.UTF_8)
        if (pathUtf8.isEmpty() || pathUtf8.size > MAX_PATH_BYTES) return ReadResult.Fallback
        val sink = NativeRuntimeWireBufferSink(decode)
        val status = try {
            jniCall(pathUtf8, sink)
        } catch (_: UnsatisfiedLinkError) {
            return ReadResult.Fallback
        } catch (_: Exception) {
            return ReadResult.Fallback
        }
        return when (status) {
            STATUS_OK -> sink.result?.let { ReadResult.Loaded(it) } ?: ReadResult.Fallback
            STATUS_MISSING -> ReadResult.Missing
            else -> ReadResult.Fallback
        }
    }

    private inline fun <T> decodeWireBytes(
        bytes: ByteArray,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeRuntimeWireBufferSink<T>) -> Int,
    ): DecodeResult<T> {
        if (!NativeCore.available) return DecodeResult.Fallback
        val sink = NativeRuntimeWireBufferSink(decode)
        val status = try {
            jniCall(bytes, sink)
        } catch (_: UnsatisfiedLinkError) {
            return DecodeResult.Fallback
        } catch (_: Exception) {
            return DecodeResult.Fallback
        }
        return if (status == STATUS_OK && sink.result != null) {
            DecodeResult.Loaded(sink.result!!)
        } else {
            DecodeResult.Fallback
        }
    }

    // ─── Binary Wire Decoders ───────────────────────────────────────────────

    private fun readByte(input: ByteBuffer): Int {
        NativeJsonTree.valid(input.hasRemaining())
        return input.get().toInt() and 0xFF
    }

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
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

    internal fun readStoredMessage(input: ByteBuffer): StoredMessage {
        val presence = NativeJsonTree.integer(input)
        NativeJsonTree.valid((presence and MSG_ALL_BITS.inv()) == 0)
        val id = readString(input)
        val role = readString(input)
        val timestamp = readLong(input)
        val text = if ((presence and MSG_BIT_TEXT) != 0) readString(input) else ""
        val reasoning = if ((presence and MSG_BIT_REASONING) != 0) readString(input) else null
        val toolName = if ((presence and MSG_BIT_TOOL_NAME) != 0) readString(input) else null
        val toolArgs = if ((presence and MSG_BIT_TOOL_ARGS) != 0) readString(input) else null
        val toolOutput = if ((presence and MSG_BIT_TOOL_OUTPUT) != 0) readString(input) else null
        val toolOk = if ((presence and MSG_BIT_TOOL_OK_PRESENT) != 0) (presence and MSG_BIT_TOOL_OK_TRUE) != 0 else null
        val toolCallId = if ((presence and MSG_BIT_TOOL_CALL_ID) != 0) readString(input) else null
        val imageBase64 = if ((presence and MSG_BIT_IMAGE_BASE64) != 0) readString(input) else null
        val imagesBase64 = if ((presence and MSG_BIT_IMAGES_BASE64) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) { readString(input) }
        } else {
            emptyList()
        }
        val toolCalls = if ((presence and MSG_BIT_TOOL_CALLS) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) {
                val callId = readString(input)
                val callName = readString(input)
                val callArgs = readString(input)
                StoredToolCall(id = callId, name = callName, arguments = callArgs)
            }
        } else {
            emptyList()
        }
        val runId = if ((presence and MSG_BIT_RUN_ID) != 0) readString(input) else null
        val model = if ((presence and MSG_BIT_MODEL) != 0) readString(input) else ""
        val promptTokens = if ((presence and MSG_BIT_PROMPT_TOKENS) != 0) NativeJsonTree.integer(input) else 0
        val completionTokens = if ((presence and MSG_BIT_COMPLETION_TOKENS) != 0) NativeJsonTree.integer(input) else 0
        val reasoningTokens = if ((presence and MSG_BIT_REASONING_TOKENS) != 0) NativeJsonTree.integer(input) else 0
        val cachedTokens = if ((presence and MSG_BIT_CACHED_TOKENS) != 0) NativeJsonTree.integer(input) else 0
        val elapsedMs = if ((presence and MSG_BIT_ELAPSED_MS) != 0) readLong(input) else 0L
        val firstTokenMs = if ((presence and MSG_BIT_FIRST_TOKEN_MS) != 0) readLong(input) else 0L
        val edited = (presence and MSG_BIT_EDITED_TRUE) != 0
        val traceNote = if ((presence and MSG_BIT_TRACE_NOTE) != 0) readString(input) else null
        val steer = (presence and MSG_BIT_STEER_TRUE) != 0
        val fileActivities = if ((presence and MSG_BIT_FILE_ACTIVITIES) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) {
                val faFlags = readByte(input)
                val kindIdx = faFlags and 0x07
                NativeJsonTree.valid(kindIdx in FILE_ACTIVITY_KINDS.indices)
                val path = readString(input)
                val addedLines = if ((faFlags and FA_BIT_ADDED_LINES) != 0) NativeJsonTree.integer(input) else null
                val removedLines = if ((faFlags and FA_BIT_REMOVED_LINES) != 0) NativeJsonTree.integer(input) else null
                val sizeBytes = if ((faFlags and FA_BIT_SIZE_BYTES) != 0) readLong(input) else null
                val description = if ((faFlags and FA_BIT_DESCRIPTION) != 0) readString(input) else ""
                val previousPath = if ((faFlags and FA_BIT_PREVIOUS_PATH) != 0) readString(input) else null
                FileActivity(
                    path = path,
                    kind = FILE_ACTIVITY_KINDS[kindIdx],
                    addedLines = addedLines,
                    removedLines = removedLines,
                    sizeBytes = sizeBytes,
                    description = description,
                    previousPath = previousPath,
                )
            }
        } else {
            emptyList()
        }
        val runElapsedMs = if ((presence and MSG_BIT_RUN_ELAPSED_MS) != 0) readLong(input) else null
        return StoredMessage(
            id = id,
            role = role,
            text = text,
            reasoning = reasoning,
            toolName = toolName,
            toolArgs = toolArgs,
            toolOutput = toolOutput,
            toolOk = toolOk,
            toolCallId = toolCallId,
            imageBase64 = imageBase64,
            imagesBase64 = imagesBase64,
            toolCalls = toolCalls,
            runId = runId,
            model = model,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            reasoningTokens = reasoningTokens,
            cachedTokens = cachedTokens,
            elapsedMs = elapsedMs,
            firstTokenMs = firstTokenMs,
            edited = edited,
            traceNote = traceNote,
            steer = steer,
            timestamp = timestamp,
            fileActivities = fileActivities,
            runElapsedMs = runElapsedMs,
        )
    }

    internal fun decodeChildRunRecordBuffer(input: ByteBuffer): ChildRunRecord {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_CHILD_RECORD)
        val flags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((flags and CR_ALL_BITS.inv()) == 0)
        val statusIdx = flags and 0x07
        val approvalIdx = (flags ushr CR_APPROVAL_SHIFT) and 0x03
        NativeJsonTree.valid(statusIdx in SUBAGENT_STATUSES.indices && approvalIdx in APPROVAL_MODES.indices)

        val id = readString(input)
        val parentChatId = readString(input)
        val parentRunId = readString(input)
        val name = readString(input)
        val task = readString(input)
        val context = readString(input)
        val createdAt = readLong(input)
        val updatedAt = readLong(input)

        val liveText = if ((flags and CR_BIT_LIVE_TEXT) != 0) readString(input) else ""
        val liveReasoning = if ((flags and CR_BIT_LIVE_REASONING) != 0) readString(input) else ""
        val currentTool = if ((flags and CR_BIT_CURRENT_TOOL) != 0) readString(input) else ""
        val currentToolArgs = if ((flags and CR_BIT_CURRENT_TOOL_ARGS) != 0) readString(input) else ""
        val statusLine = if ((flags and CR_BIT_STATUS_LINE) != 0) readString(input) else ""
        val result = if ((flags and CR_BIT_RESULT) != 0) readString(input) else ""
        val finishedAt = if ((flags and CR_BIT_FINISHED_AT) != 0) readLong(input) else null
        val saveError = if ((flags and CR_BIT_SAVE_ERROR) != 0) readString(input) else ""

        val cfgFlags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((cfgFlags and CFG_ALL_BITS.inv()) == 0)
        val profileId = if ((cfgFlags and CFG_BIT_PROFILE_ID) != 0) readString(input) else ""
        val profileName = if ((cfgFlags and CFG_BIT_PROFILE_NAME_CUSTOM) != 0) readString(input) else "跟随父任务"
        val assistantId = if ((cfgFlags and CFG_BIT_ASSISTANT_ID) != 0) readString(input) else ""
        val assistantName = if ((cfgFlags and CFG_BIT_ASSISTANT_NAME_CUSTOM) != 0) readString(input) else "跟随父助手"
        val providerId = if ((cfgFlags and CFG_BIT_PROVIDER_ID) != 0) readString(input) else ""
        val model = if ((cfgFlags and CFG_BIT_MODEL) != 0) readString(input) else ""
        val allowedTools = if ((cfgFlags and CFG_BIT_ALLOWED_TOOLS) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) { readString(input) }
        } else {
            emptyList()
        }
        val allowedActions = if ((cfgFlags and CFG_BIT_ALLOWED_ACTIONS) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            val map = LinkedHashMap<String, List<String>>(n + (n + 2) / 3)
            repeat(n) {
                val toolName = readString(input)
                val listCount = NativeJsonTree.integer(input)
                NativeJsonTree.valid(listCount in 0..MAX_COLLECTION_ITEMS)
                map[toolName] = if (listCount == 0) emptyList() else List(listCount) { readString(input) }
            }
            map
        } else {
            emptyMap()
        }
        val maxToolRounds = if ((cfgFlags and CFG_BIT_MAX_TOOL_ROUNDS) != 0) NativeJsonTree.integer(input) else 0
        val timeoutSeconds = if ((cfgFlags and CFG_BIT_TIMEOUT_SECONDS) != 0) NativeJsonTree.integer(input) else 0
        val extraInstructions = if ((cfgFlags and CFG_BIT_EXTRA_INSTRUCTIONS) != 0) readString(input) else ""

        val messages = if ((flags and CR_BIT_MESSAGES) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) { readStoredMessage(input) }
        } else {
            emptyList()
        }
        NativeJsonTree.valid(!input.hasRemaining())

        return ChildRunRecord(
            id = id,
            parentChatId = parentChatId,
            parentRunId = parentRunId,
            name = name,
            task = task,
            context = context,
            config = ChildRunConfig(
                profileId = profileId,
                profileName = profileName,
                assistantId = assistantId,
                assistantName = assistantName,
                providerId = providerId,
                model = model,
                approvalMode = APPROVAL_MODES[approvalIdx],
                allowedTools = allowedTools,
                allowedActions = allowedActions,
                maxToolRounds = maxToolRounds,
                timeoutSeconds = timeoutSeconds,
                extraInstructions = extraInstructions,
            ),
            status = SUBAGENT_STATUSES[statusIdx],
            messages = messages,
            liveText = liveText,
            liveReasoning = liveReasoning,
            currentTool = currentTool,
            currentToolArgs = currentToolArgs,
            statusLine = statusLine,
            result = result,
            createdAt = createdAt,
            updatedAt = updatedAt,
            finishedAt = finishedAt,
            saveError = saveError,
        )
    }

    internal fun decodeLiveDraftBuffer(input: ByteBuffer): LiveDraft {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_LIVE_DRAFT)
        val flags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((flags and LD_ALL_BITS.inv()) == 0)
        val chatId = readString(input)
        val runId = readString(input)
        val at = readLong(input)
        val text = readString(input)
        val reasoning = if ((flags and LD_BIT_REASONING) != 0) readString(input) else null
        val messageSnapshot = if ((flags and LD_BIT_MESSAGE_SNAPSHOT) != 0) readString(input) else null
        val pendingPrompt = if ((flags and LD_BIT_PENDING_PROMPT) != 0) readString(input) else null
        val messages = if ((flags and LD_BIT_MESSAGES) != 0) {
            val n = NativeJsonTree.integer(input)
            NativeJsonTree.valid(n in 0..MAX_COLLECTION_ITEMS)
            List(n) { readStoredMessage(input) }
        } else {
            emptyList()
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return LiveDraft(
            chatId = chatId,
            runId = runId,
            at = at,
            text = text,
            reasoning = reasoning,
            messages = messages,
            messageSnapshot = messageSnapshot,
            pendingPrompt = pendingPrompt,
        )
    }

    internal fun decodeStoredMessageListBuffer(input: ByteBuffer): List<StoredMessage> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_MSG_LIST)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS)
        val list = if (count == 0) emptyList() else List(count) { readStoredMessage(input) }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    internal fun decodeTerminalSessionsBuffer(input: ByteBuffer): List<TerminalInfo> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_TERMINAL_LIST)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS)
        val list = if (count == 0) {
            emptyList()
        } else {
            List(count) {
                val flags = readByte(input)
                NativeJsonTree.valid((flags and TI_ALL_BITS.inv()) == 0)
                val id = readString(input)
                val name = readString(input)
                val kind = readString(input)
                val shell = readString(input)
                val cwd = readString(input)
                val pid = if ((flags and TI_BIT_PID) != 0) NativeJsonTree.integer(input) else null
                val phase = if ((flags and TI_BIT_PHASE_CUSTOM) != 0) readString(input) else "running"
                val ownerChatId = if ((flags and TI_BIT_OWNER_CHAT_ID) != 0) readString(input) else null
                val exitCode = if ((flags and TI_BIT_EXIT_CODE) != 0) NativeJsonTree.integer(input) else null
                val note = if ((flags and TI_BIT_NOTE) != 0) readString(input) else null
                TerminalInfo(
                    id = id,
                    name = name,
                    kind = kind,
                    shell = shell,
                    cwd = cwd,
                    pid = pid,
                    phase = phase,
                    ownerChatId = ownerChatId,
                    exitCode = exitCode,
                    note = note,
                )
            }
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    internal fun decodeSlashJsonObjectBuffer(input: ByteBuffer): JsonObject {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SLASH_JSON)
        val element = NativeJsonTree.element(input)
        NativeJsonTree.valid(!input.hasRemaining() && element is JsonObject)
        return element as JsonObject
    }

    internal fun decodeSlashFilterBuffer(input: ByteBuffer, maxIndex: Int, limit: Int): IntArray {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SLASH_FILTER)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..minOf(maxIndex, limit) && count.toLong() * 4L == input.remaining().toLong())
        val out = IntArray(count)
        for (i in 0 until count) {
            val idx = NativeJsonTree.integer(input)
            NativeJsonTree.valid(idx in 0 until maxIndex)
            out[i] = idx
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return out
    }

    // ─── Flat Primitive + String Array Packers ──────────────────────────────

    private class MessageCounts(val strings: Int, val ints: Int, val longs: Int)

    private fun countMessages(messages: List<StoredMessage>): MessageCounts? {
        if (messages.size > MAX_COLLECTION_ITEMS) return null
        var strCount = 0
        var intCount = 1 // message count
        var longCount = 0
        for (i in messages.indices) {
            val m = messages[i]
            if (m.imagesBase64.size > MAX_COLLECTION_ITEMS ||
                m.toolCalls.size > MAX_COLLECTION_ITEMS ||
                m.fileActivities.size > MAX_COLLECTION_ITEMS
            ) {
                return null
            }
            strCount += 12 + m.imagesBase64.size + m.toolCalls.size * 3 + m.fileActivities.size * 3
            intCount += 8
            longCount += if (m.runElapsedMs != null) 4 else 3
            val activities = m.fileActivities
            for (j in activities.indices) {
                val fa = activities[j]
                intCount++
                if (fa.addedLines != null) intCount++
                if (fa.removedLines != null) intCount++
                if (fa.sizeBytes != null) longCount++
            }
        }
        return MessageCounts(strCount, intCount, longCount)
    }

    private fun writeMessagesInto(
        messages: List<StoredMessage>,
        strings: Array<String?>,
        ints: IntArray,
        longs: LongArray,
        startStr: Int,
        startInt: Int,
        startLong: Int,
    ) {
        var s = startStr
        var p = startInt
        var l = startLong
        ints[p++] = messages.size
        for (i in messages.indices) {
            val m = messages[i]
            var flags = 0
            val toolOk = m.toolOk
            if (toolOk != null) {
                flags = flags or ENC_MSG_TOOL_OK_PRESENT
                if (toolOk) flags = flags or ENC_MSG_TOOL_OK_TRUE
            }
            if (m.edited) flags = flags or ENC_MSG_EDITED
            if (m.steer) flags = flags or ENC_MSG_STEER
            val runElapsed = m.runElapsedMs
            if (runElapsed != null) flags = flags or ENC_MSG_RUN_ELAPSED_PRESENT

            ints[p++] = flags
            ints[p++] = m.promptTokens
            ints[p++] = m.completionTokens
            ints[p++] = m.reasoningTokens
            ints[p++] = m.cachedTokens
            ints[p++] = m.imagesBase64.size
            ints[p++] = m.toolCalls.size
            ints[p++] = m.fileActivities.size

            longs[l++] = m.elapsedMs
            longs[l++] = m.firstTokenMs
            longs[l++] = m.timestamp
            if (runElapsed != null) longs[l++] = runElapsed

            strings[s++] = m.id
            strings[s++] = m.role
            strings[s++] = m.text
            strings[s++] = m.reasoning
            strings[s++] = m.toolName
            strings[s++] = m.toolArgs
            strings[s++] = m.toolOutput
            strings[s++] = m.toolCallId
            strings[s++] = m.imageBase64
            strings[s++] = m.runId
            strings[s++] = m.model
            strings[s++] = m.traceNote

            val images = m.imagesBase64
            for (j in images.indices) strings[s++] = images[j]
            val calls = m.toolCalls
            for (j in calls.indices) {
                val c = calls[j]
                strings[s++] = c.id
                strings[s++] = c.name
                strings[s++] = c.arguments
            }
            val activities = m.fileActivities
            for (j in activities.indices) {
                val fa = activities[j]
                var faFlags = fa.kind.ordinal
                if (fa.addedLines != null) faFlags = faFlags or ENC_FA_ADDED_LINES
                if (fa.removedLines != null) faFlags = faFlags or ENC_FA_REMOVED_LINES
                if (fa.sizeBytes != null) faFlags = faFlags or ENC_FA_SIZE_BYTES
                ints[p++] = faFlags
                fa.addedLines?.let { ints[p++] = it }
                fa.removedLines?.let { ints[p++] = it }
                fa.sizeBytes?.let { longs[l++] = it }
                strings[s++] = fa.path
                strings[s++] = fa.description
                strings[s++] = fa.previousPath
            }
        }
    }

    internal fun packChildRunRecordEncode(record: ChildRunRecord): PackedIntLongStringEncode? {
        val cfg = record.config
        if (cfg.allowedTools.size > MAX_COLLECTION_ITEMS || cfg.allowedActions.size > MAX_COLLECTION_ITEMS) {
            return null
        }
        val msgCounts = countMessages(record.messages) ?: return null
        var actionValueStrings = 0
        for ((_, vals) in cfg.allowedActions) {
            if (vals.size > MAX_COLLECTION_ITEMS) return null
            actionValueStrings += 1 + vals.size
        }

        val strCount = 20 + cfg.allowedTools.size + actionValueStrings + msgCounts.strings
        val intCount = 5 + cfg.allowedActions.size + msgCounts.ints
        val longCount = 2 + (if (record.finishedAt != null) 1 else 0) + msgCounts.longs

        val strings = arrayOfNulls<String>(strCount)
        val ints = IntArray(intCount)
        val longs = LongArray(longCount)

        var flags = record.status.ordinal or (cfg.approvalMode.ordinal shl CR_APPROVAL_SHIFT)
        if (record.finishedAt != null) flags = flags or ENC_CR_FINISHED_AT_PRESENT

        var ip = 0
        ints[ip++] = flags
        ints[ip++] = cfg.maxToolRounds
        ints[ip++] = cfg.timeoutSeconds
        ints[ip++] = cfg.allowedTools.size
        ints[ip++] = cfg.allowedActions.size
        for ((_, vals) in cfg.allowedActions) {
            ints[ip++] = vals.size
        }

        var lp = 0
        longs[lp++] = record.createdAt
        longs[lp++] = record.updatedAt
        record.finishedAt?.let { longs[lp++] = it }

        var sp = 0
        strings[sp++] = record.id
        strings[sp++] = record.parentChatId
        strings[sp++] = record.parentRunId
        strings[sp++] = record.name
        strings[sp++] = record.task
        strings[sp++] = record.context
        strings[sp++] = record.liveText
        strings[sp++] = record.liveReasoning
        strings[sp++] = record.currentTool
        strings[sp++] = record.currentToolArgs
        strings[sp++] = record.statusLine
        strings[sp++] = record.result
        strings[sp++] = record.saveError

        strings[sp++] = cfg.profileId
        strings[sp++] = cfg.profileName
        strings[sp++] = cfg.assistantId
        strings[sp++] = cfg.assistantName
        strings[sp++] = cfg.providerId
        strings[sp++] = cfg.model
        strings[sp++] = cfg.extraInstructions

        for (t in cfg.allowedTools) strings[sp++] = t
        for ((k, vals) in cfg.allowedActions) {
            strings[sp++] = k
            for (v in vals) strings[sp++] = v
        }

        writeMessagesInto(record.messages, strings, ints, longs, sp, ip, lp)
        return PackedIntLongStringEncode(strings, ints, longs)
    }

    internal fun packLiveDraftEncode(draft: LiveDraft): PackedIntLongStringEncode? {
        val msgCounts = countMessages(draft.messages) ?: return null
        val strings = arrayOfNulls<String>(6 + msgCounts.strings)
        val ints = IntArray(msgCounts.ints)
        val longs = LongArray(1 + msgCounts.longs)

        strings[0] = draft.chatId
        strings[1] = draft.runId
        strings[2] = draft.text
        strings[3] = draft.reasoning
        strings[4] = draft.messageSnapshot
        strings[5] = draft.pendingPrompt
        longs[0] = draft.at

        writeMessagesInto(draft.messages, strings, ints, longs, 6, 0, 1)
        return PackedIntLongStringEncode(strings, ints, longs)
    }

    internal fun packStoredMessageListEncode(messages: List<StoredMessage>): PackedIntLongStringEncode? {
        val msgCounts = countMessages(messages) ?: return null
        val strings = arrayOfNulls<String>(msgCounts.strings)
        val ints = IntArray(msgCounts.ints)
        val longs = LongArray(msgCounts.longs)
        writeMessagesInto(messages, strings, ints, longs, 0, 0, 0)
        return PackedIntLongStringEncode(strings, ints, longs)
    }

    internal fun packTerminalSessionsEncode(items: List<TerminalInfo>): PackedTerminalEncode? {
        if (items.size > MAX_COLLECTION_ITEMS) return null
        var intCount = 1
        for (item in items) {
            intCount++
            if (item.pid != null) intCount++
            if (item.exitCode != null) intCount++
        }
        val strings = arrayOfNulls<String>(items.size * 8)
        val ints = IntArray(intCount)
        var ip = 0
        var sp = 0
        ints[ip++] = items.size
        for (item in items) {
            var flags = 0
            if (item.pid != null) flags = flags or ENC_TI_HAS_PID
            if (item.exitCode != null) flags = flags or ENC_TI_HAS_EXIT_CODE
            ints[ip++] = flags
            item.pid?.let { ints[ip++] = it }
            item.exitCode?.let { ints[ip++] = it }
            strings[sp++] = item.id
            strings[sp++] = item.name
            strings[sp++] = item.kind
            strings[sp++] = item.shell
            strings[sp++] = item.cwd
            strings[sp++] = item.phase
            strings[sp++] = item.ownerChatId
            strings[sp++] = item.note
        }
        return PackedTerminalEncode(strings, ints)
    }
}

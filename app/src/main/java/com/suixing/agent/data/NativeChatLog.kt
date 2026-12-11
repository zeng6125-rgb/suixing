package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import com.suixing.agent.core.decodeCoreObject
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal object NativeChatLogJni {
    external fun nativeRead(
        fd: FileDescriptor, from: Long, end: Long, sink: NativeChatLogSink, checkpoint: ChatLogCheckpoint?,
    ): Boolean
    external fun nativeLocate(fd: FileDescriptor, from: Long, end: Long, needle: ByteArray): Long
    external fun nativeLocatePair(fd: FileDescriptor, end: Long, first: ByteArray, last: ByteArray): LongArray
    external fun nativeCut(turns: ByteArray, want: Int, atStart: Boolean): Int
    external fun nativeWindowStart(fd: FileDescriptor, end: Long, turns: Int, checkpoint: ChatLogCheckpoint?): Long
    external fun nativeEncodeJsonl(strings: Array<String?>, ints: IntArray, longs: LongArray): ByteArray?
}

internal object NativeChatLog {
    private const val ENC_FLAG_TOOL_OK_PRESENT = 1 shl 0
    private const val ENC_FLAG_TOOL_OK_TRUE = 1 shl 1
    private const val ENC_FLAG_EDITED = 1 shl 2
    private const val ENC_FLAG_STEER = 1 shl 3
    private const val ENC_FLAG_RUN_ELAPSED_PRESENT = 1 shl 4
    private const val ENC_FA_ADDED_LINES = 1 shl 3
    private const val ENC_FA_REMOVED_LINES = 1 shl 4
    private const val ENC_FA_SIZE_BYTES = 1 shl 5

    internal class PackedEncodeRequest(
        val strings: Array<String?>,
        val ints: IntArray,
        val longs: LongArray,
    )

    internal fun packEncodeRequest(messages: List<StoredMessage>): PackedEncodeRequest {
        var strCount = 0
        var intCount = 1
        var longCount = 0
        for (i in messages.indices) {
            val m = messages[i]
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
        val strings = arrayOfNulls<String>(strCount)
        val ints = IntArray(intCount)
        val longs = LongArray(longCount)
        var s = 0
        var p = 0
        var l = 0
        ints[p++] = messages.size
        for (i in messages.indices) {
            val m = messages[i]
            var flags = 0
            val toolOk = m.toolOk
            if (toolOk != null) {
                flags = flags or ENC_FLAG_TOOL_OK_PRESENT
                if (toolOk) flags = flags or ENC_FLAG_TOOL_OK_TRUE
            }
            if (m.edited) flags = flags or ENC_FLAG_EDITED
            if (m.steer) flags = flags or ENC_FLAG_STEER
            val runElapsed = m.runElapsedMs
            if (runElapsed != null) flags = flags or ENC_FLAG_RUN_ELAPSED_PRESENT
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
        return PackedEncodeRequest(strings, ints, longs)
    }

    fun encodeJsonl(messages: List<StoredMessage>): ByteArray? {
        if (messages.isEmpty()) return ByteArray(0)
        if (!NativeCore.available) return null
        val packed = packEncodeRequest(messages)
        return try {
            NativeChatLogJni.nativeEncodeJsonl(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun encodeMessageLine(message: StoredMessage): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packEncodeRequest(listOf(message))
        return try {
            NativeChatLogJni.nativeEncodeJsonl(packed.strings, packed.ints, packed.longs)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun read(
        file: RandomAccessFile, name: String, from: Long, end: Long, json: Json,
        checkpoint: ChatLogCheckpoint? = null,
    ): List<ChatStore.Entry>? {
        if (!NativeCore.available) return null
        val sink = NativeChatLogSink(name, json, checkpoint)
        return if (NativeChatLogJni.nativeRead(file.fd, from, end, sink, checkpoint)) sink.entries else null
    }

    fun locate(file: RandomAccessFile, from: Long, end: Long, needle: ByteArray): Long? =
        if (NativeCore.available) NativeChatLogJni.nativeLocate(file.fd, from, end, needle) else null

    fun windowStart(file: RandomAccessFile, end: Long, turns: Int, checkpoint: ChatLogCheckpoint? = null): Long? =
        if (NativeCore.available) NativeChatLogJni.nativeWindowStart(file.fd, end, turns, checkpoint).takeIf { it >= 0 }
        else null

    fun locatePair(file: RandomAccessFile, end: Long, first: ByteArray, last: ByteArray): LongArray? =
        if (NativeCore.available) NativeChatLogJni.nativeLocatePair(file.fd, end, first, last) else null

    fun nextLine(file: RandomAccessFile, from: Long, end: Long, probe: Long): Long? {
        if (!NativeCore.available) return null
        val found = NativeChatLogJni.nativeLocate(file.fd, from, minOf(end, from + probe), byteArrayOf())
        return if (found < 0) end else found
    }

    fun cut(entries: List<ChatStore.Entry>, want: Int, atStart: Boolean): Int? {
        if (!NativeCore.available) return null
        val turns = ByteArray(entries.size) { if (isTurnStart(entries[it].message)) 1 else 0 }
        return NativeChatLogJni.nativeCut(turns, want, atStart)
    }
}

@Keep
internal class ChatLogCheckpoint(private val ensureActive: () -> Unit) {
    @Keep fun check() = ensureActive()
}

@Keep
internal class NativeChatLogSink(
    private val name: String, private val json: Json, private val checkpoint: ChatLogCheckpoint?,
) {
    val entries = ArrayList<ChatStore.Entry>()

    /** The native batch is borrowed until this method returns. Entries own their decoded data. */
    @Keep
    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        val count = input.int
        if (count > 0) entries.ensureCapacity(entries.size + count)
        var scratch: ByteArray? = null
        repeat(count) {
            checkpoint?.check()
            val offset = input.long
            val lineBytes = input.int
            val mode = input.int
            val size = input.int
            val next = input.position() + size
            val message = runCatching {
                when (mode) {
                    2 -> decodeDirectStoredMessage(input).also { NativeJsonTree.valid(input.position() == next) }
                    0 -> json.decodeFromJsonElement(StoredMessage.serializer(), NativeJsonTree.element(input))
                    else -> {
                        val line = scratch?.takeIf { it.size >= size } ?: ByteArray(size).also { scratch = it }
                        input.get(line, 0, size)
                        json.decodeCoreObject(StoredMessage.serializer(), String(line, 0, size, Charsets.UTF_8))
                    }
                }
            }.getOrElse { cause ->
                throw ConversationLogDamagedException(
                    "chat $name: line $lineBytes bytes at offset $offset does not parse: ${cause.message}",
                )
            }
            input.position(next)
            entries += ChatStore.Entry(message, offset)
        }
    }

    companion object {
        private const val BIT_TEXT = 1 shl 0
        private const val BIT_REASONING = 1 shl 1
        private const val BIT_TOOL_NAME = 1 shl 2
        private const val BIT_TOOL_ARGS = 1 shl 3
        private const val BIT_TOOL_OUTPUT = 1 shl 4
        private const val BIT_TOOL_OK_PRESENT = 1 shl 5
        private const val BIT_TOOL_OK_TRUE = 1 shl 6
        private const val BIT_TOOL_CALL_ID = 1 shl 7
        private const val BIT_IMAGE_BASE64 = 1 shl 8
        private const val BIT_IMAGES_BASE64 = 1 shl 9
        private const val BIT_TOOL_CALLS = 1 shl 10
        private const val BIT_RUN_ID = 1 shl 11
        private const val BIT_MODEL = 1 shl 12
        private const val BIT_PROMPT_TOKENS = 1 shl 13
        private const val BIT_COMPLETION_TOKENS = 1 shl 14
        private const val BIT_REASONING_TOKENS = 1 shl 15
        private const val BIT_CACHED_TOKENS = 1 shl 16
        private const val BIT_ELAPSED_MS = 1 shl 17
        private const val BIT_FIRST_TOKEN_MS = 1 shl 18
        private const val BIT_EDITED_TRUE = 1 shl 19
        private const val BIT_TRACE_NOTE = 1 shl 20
        private const val BIT_STEER_TRUE = 1 shl 21
        private const val BIT_FILE_ACTIVITIES = 1 shl 22
        private const val BIT_RUN_ELAPSED_MS = 1 shl 23

        private const val FA_BIT_ADDED_LINES = 1 shl 3
        private const val FA_BIT_REMOVED_LINES = 1 shl 4
        private const val FA_BIT_SIZE_BYTES = 1 shl 5
        private const val FA_BIT_DESCRIPTION = 1 shl 6
        private const val FA_BIT_PREVIOUS_PATH = 1 shl 7
        private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576
        private val FILE_ACTIVITY_KINDS = FileActivityKind.entries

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

        internal fun decodeDirectStoredMessage(input: ByteBuffer): StoredMessage {
            val presence = NativeJsonTree.integer(input)
            val id = readString(input)
            val role = readString(input)
            val timestamp = readLong(input)
            val text = if ((presence and BIT_TEXT) != 0) readString(input) else ""
            val reasoning = if ((presence and BIT_REASONING) != 0) readString(input) else null
            val toolName = if ((presence and BIT_TOOL_NAME) != 0) readString(input) else null
            val toolArgs = if ((presence and BIT_TOOL_ARGS) != 0) readString(input) else null
            val toolOutput = if ((presence and BIT_TOOL_OUTPUT) != 0) readString(input) else null
            val toolOk = if ((presence and BIT_TOOL_OK_PRESENT) != 0) (presence and BIT_TOOL_OK_TRUE) != 0 else null
            val toolCallId = if ((presence and BIT_TOOL_CALL_ID) != 0) readString(input) else null
            val imageBase64 = if ((presence and BIT_IMAGE_BASE64) != 0) readString(input) else null
            val imagesBase64 = if ((presence and BIT_IMAGES_BASE64) != 0) {
                val n = NativeJsonTree.integer(input)
                NativeJsonTree.valid(n in 0..65_536)
                List(n) { readString(input) }
            } else emptyList()
            val toolCalls = if ((presence and BIT_TOOL_CALLS) != 0) {
                val n = NativeJsonTree.integer(input)
                NativeJsonTree.valid(n in 0..65_536)
                List(n) {
                    val callId = readString(input)
                    val callName = readString(input)
                    val callArgs = readString(input)
                    StoredToolCall(id = callId, name = callName, arguments = callArgs)
                }
            } else emptyList()
            val runId = if ((presence and BIT_RUN_ID) != 0) readString(input) else null
            val model = if ((presence and BIT_MODEL) != 0) readString(input) else ""
            val promptTokens = if ((presence and BIT_PROMPT_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val completionTokens = if ((presence and BIT_COMPLETION_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val reasoningTokens = if ((presence and BIT_REASONING_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val cachedTokens = if ((presence and BIT_CACHED_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val elapsedMs = if ((presence and BIT_ELAPSED_MS) != 0) readLong(input) else 0L
            val firstTokenMs = if ((presence and BIT_FIRST_TOKEN_MS) != 0) readLong(input) else 0L
            val edited = (presence and BIT_EDITED_TRUE) != 0
            val traceNote = if ((presence and BIT_TRACE_NOTE) != 0) readString(input) else null
            val steer = (presence and BIT_STEER_TRUE) != 0
            val fileActivities = if ((presence and BIT_FILE_ACTIVITIES) != 0) {
                val n = NativeJsonTree.integer(input)
                NativeJsonTree.valid(n in 0..65_536)
                List(n) {
                    NativeJsonTree.valid(input.hasRemaining())
                    val faFlags = input.get().toInt() and 0xff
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
            } else emptyList()
            val runElapsedMs = if ((presence and BIT_RUN_ELAPSED_MS) != 0) readLong(input) else null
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
    }
}

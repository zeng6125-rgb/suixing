package com.suixing.agent.llm

import java.io.IOException
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.suixing.agent.core.NativeJsonTree
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_RESPONSES
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

internal object NativeSseStreamJni {
    external fun nativeCreate(protocol: Int): Long
    external fun nativeCancel(handle: Long)
    external fun nativeRelease(handle: Long)
    external fun nativeFeed(handle: Long, bytes: ByteArray, offset: Int, length: Int, mode: Int): ByteArray
}

internal class NativeTurnCall(
    val mode: Int,
    val index: Int,
    val itemId: String?,
    val id: String?,
    val name: String?,
    val arguments: String?,
)

internal class NativeTurnEvent(
    val text: String?,
    val reasoning: String?,
    val stopIfNull: Boolean,
    val calls: List<NativeTurnCall>,
    val finishReason: String? = null,
    val finishByTools: Boolean = false,
    val usage: Usage? = null,
    val mergeUsage: Boolean = false,
)

internal data class NativeSseEvent(
    val consumed: Int,
    val chunk: JsonObject? = null,
    val compatibilityPayload: String? = null,
    val sawDone: Boolean = false,
    val eof: Boolean = false,
    val text: String? = null,
    val reasoning: String? = null,
    val turnEvent: NativeTurnEvent? = null,
)

/** Rust projects text and reasoning deltas and decodes other events for StreamTurn. */
internal class NativeSseStream private constructor(id: Long) : Closeable {
    private val lifeLock = Any()
    private var handle: Long = id
    private var activeFeeds: Int = 0
    private var closing: Boolean = false

    fun cancel() {
        synchronized(lifeLock) {
            if (!closing && handle > 0L) NativeSseStreamJni.nativeCancel(handle)
        }
    }

    override fun close() {
        val releaseId = synchronized(lifeLock) {
            closing = true
            if (activeFeeds > 0) 0L else handle.also { handle = 0L }
        }
        if (releaseId > 0L) NativeSseStreamJni.nativeRelease(releaseId)
    }

    /** Return after at most one event. The caller immediately delivers it before feeding more. */
    fun feed(bytes: ByteArray, offset: Int, length: Int, eof: Boolean = false): NativeSseEvent {
        val id = synchronized(lifeLock) {
            if (closing || handle <= 0L) throw LlmException("原生流式解析任务已释放")
            activeFeeds++
            handle
        }
        return try {
            val response = decode(NativeSseStreamJni.nativeFeed(id, bytes, offset, length, if (eof) 1 else 0), length)
            if (response is NativeSseEvent) return response
            val raw = response as RawLineRetry
            // readSseLine used the platform's UTF-8 replacement rules. An invalid byte sequence is
            // normalized once here, preserving that behavior without moving ordinary JSON parsing back
            // to Kotlin or replaying any frames already delivered by this native stream.
            val normalized = raw.rawLine.toString(Charsets.UTF_8).toByteArray(Charsets.UTF_8)
            val resumed = decode(NativeSseStreamJni.nativeFeed(id, normalized, 0, normalized.size, 2), normalized.size)
            valid(resumed is NativeSseEvent && resumed.consumed == normalized.size)
            (resumed as NativeSseEvent).copy(consumed = raw.consumed)
        } finally {
            val releaseId = synchronized(lifeLock) {
                activeFeeds--
                if (closing && activeFeeds == 0) handle.also { handle = 0L } else 0L
            }
            if (releaseId > 0L) NativeSseStreamJni.nativeRelease(releaseId)
        }
    }

    private class RawLineRetry(val consumed: Int, val rawLine: ByteArray)

    companion object {
        private fun valid(ok: Boolean) = NativeJsonTree.valid(ok)
        private fun decode(bytes: ByteArray, inputLength: Int): Any {
            valid(bytes.size in HEADER_BYTES..MAX_RESPONSE_BYTES)
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            valid(NativeJsonTree.integer(input) == MAGIC)
            val consumed = NativeJsonTree.integer(input)
            val flags = NativeJsonTree.integer(input)
            val kind = NativeJsonTree.integer(input)
            val length = NativeJsonTree.integer(input)
            valid(consumed in 0..inputLength && flags in 0..2 && length == input.remaining())
            val sawDone = flags == 1
            val eof = flags == 2
            val decoded: Any = when (kind) {
                0 -> NativeSseEvent(consumed, sawDone = sawDone, eof = eof)
                1 -> {
                    val chunk = NativeJsonTree.element(input) as? JsonObject
                        ?: throw LlmException("原生流式响应不是 JSON 对象")
                    NativeSseEvent(consumed, chunk = chunk, sawDone = sawDone, eof = eof)
                }
                2 -> NativeSseEvent(consumed, compatibilityPayload = NativeJsonTree.string(input), sawDone = sawDone, eof = eof)
                3 -> when (NativeJsonTree.integer(input)) {
                    1 -> throw LlmException("流式响应无法解析：单行 SSE 数据过大，端点格式可能不兼容")
                    2 -> throw LlmException("流式响应无法解析：单个 SSE 事件超过 1 MiB 字符上限，端点格式可能不兼容")
                    else -> throw LlmException("原生流式响应错误类型无效")
                }
                4 -> {
                    valid(flags == 0 && length <= MAX_SSE_LINE_BYTES)
                    RawLineRetry(consumed, ByteArray(length).also { input.get(it) })
                }
                5 -> NativeSseEvent(
                    consumed,
                    sawDone = sawDone,
                    eof = eof,
                    text = NativeJsonTree.string(input),
                    reasoning = NativeJsonTree.string(input),
                )
                6 -> NativeSseEvent(consumed, sawDone = sawDone, eof = eof, turnEvent = turnEvent(input))
                else -> throw LlmException("原生流式响应事件类型无效")
            }
            valid(!input.hasRemaining())
            return decoded
        }

        private fun optString(input: ByteBuffer): String? {
            val length = NativeJsonTree.integer(input)
            if (length == -1) return null
            if (length == 0) return ""
            valid(length in 0..MAX_FRAME_UNITS && input.remaining() >= length * 2L)
            return NativeJsonTree.readUtf16String(input, length)
        }

        internal fun decodeTurnEventPayload(input: ByteBuffer): NativeTurnEvent = turnEvent(input)

        private fun turnEvent(input: ByteBuffer): NativeTurnEvent {
            val mask = NativeJsonTree.integer(input)
            val text = optString(input)
            val reasoning = optString(input)
            val callCount = NativeJsonTree.integer(input)
            valid(callCount in 0..1024)
            val calls = if (callCount == 0) emptyList() else List(callCount) {
                val mode = NativeJsonTree.integer(input)
                val index = NativeJsonTree.integer(input)
                valid(mode in 0..2)
                NativeTurnCall(
                    mode = mode,
                    index = index,
                    itemId = optString(input),
                    id = optString(input),
                    name = optString(input),
                    arguments = optString(input),
                )
            }
            val finishReason = if ((mask and 2) != 0) optString(input) else null
            val usage = if ((mask and 8) != 0) {
                Usage(
                    promptTokens = NativeJsonTree.integer(input),
                    completionTokens = NativeJsonTree.integer(input),
                    reasoningTokens = NativeJsonTree.integer(input),
                    cachedTokens = NativeJsonTree.integer(input),
                )
            } else {
                null
            }
            return NativeTurnEvent(
                text = text,
                reasoning = reasoning,
                stopIfNull = (mask and 1) != 0,
                calls = calls,
                finishReason = finishReason,
                finishByTools = (mask and 4) != 0,
                usage = usage,
                mergeUsage = (mask and 16) != 0,
            )
        }
        internal fun decodeObject(bytes: ByteArray): JsonObject =
            (decode(bytes, 0) as? NativeSseEvent)?.chunk ?: throw LlmException("原生 JSON 响应不是对象")

        const val READ_BYTES = 8192
        private const val MAGIC = 0x31535853
        private const val HEADER_BYTES = 20
        private const val MAX_FRAME_UNITS = 1_048_576
        private const val MAX_RESPONSE_BYTES = 8 * 1_048_576 + HEADER_BYTES
        private const val MAX_DEPTH = 128
        private const val MAX_NODES = 131_072
        private val available: Boolean by lazy {
            try {
                System.loadLibrary("suixing_search")
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

        /** Fallback is chosen before reading any bytes; a running stream is never replayed. */
        fun open(protocol: String): NativeSseStream? {
            if (!available) return null
            val nativeProtocol = when (protocol) {
                PROTOCOL_ANTHROPIC -> 2
                PROTOCOL_RESPONSES -> 3
                else -> 1
            }
            return try {
                NativeSseStreamJni.nativeCreate(nativeProtocol).takeIf { it > 0L }?.let(::NativeSseStream)
            } catch (_: UnsatisfiedLinkError) {
                null
            } catch (_: IOException) {
                null
            }
        }
    }
}

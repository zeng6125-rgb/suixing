package com.suixing.agent.llm

import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonSink
import com.suixing.agent.core.NativeJsonStrings
import com.suixing.agent.core.ensureIoActive
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_RESPONSES
import com.suixing.agent.data.Roles
import com.suixing.agent.tools.ToolSpec
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.Sink
import okio.Timeout
import okio.buffer

internal object NativeLlmRequestJni {
    external fun nativeMeasure(descriptor: ByteArray, strings: NativeJsonStrings, count: Int): LongArray?
    external fun nativeWrite(
        descriptor: ByteArray,
        strings: NativeJsonStrings,
        count: Int,
        bytes: Long,
        chars: Long,
        sink: NativeJsonSink,
        scratch: ByteArray,
    )
}

/**
 * Repeatable zero-DOM streaming [RequestBody] backed by Rust `llm_request_wire`.
 *
 * Retains only the compact binary descriptor and the immutable String pool so OkHttp retries
 * can re-stream identical bytes without building any JSON DOM tree.
 */
internal class NativeLlmRequestBody private constructor(
    private val descriptor: ByteArray,
    private val strings: NativeJsonStrings,
    private val stringCount: Int,
    val byteLength: Long,
    val characterLength: Long,
    private val mediaType: MediaType?,
    private val context: CoroutineContext,
) : RequestBody() {
    override fun contentType(): MediaType? = mediaType
    override fun contentLength(): Long = byteLength

    override fun writeTo(sink: BufferedSink) {
        context.ensureIoActive()
        val scratch = ByteArray(SCRATCH_BYTES)
        val nativeSink = NativeJsonSink(sink, context)
        NativeLlmRequestJni.nativeWrite(
            descriptor,
            strings,
            stringCount,
            byteLength,
            characterLength,
            nativeSink,
            scratch,
        )
        context.ensureIoActive()
    }

    /** Opt-in diagnostic preview that materializes only a bounded UTF-8 prefix. */
    fun preview(maxChars: Int): String {
        if (maxChars <= 0) return ""
        val buffer = Buffer()
        val quota = maxChars.toLong() * 3 + 4
        val stop = object : IOException() {}
        val limiter = object : Sink {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun flush() = Unit
            override fun write(source: Buffer, byteCount: Long) {
                val kept = minOf(byteCount, quota - buffer.size)
                if (kept > 0) buffer.write(source, kept)
                if (kept != byteCount) throw stop
            }
        }
        val sink = limiter.buffer()
        try {
            writeTo(sink)
            sink.flush()
        } catch (error: IOException) {
            if (error !== stop) throw error
        }
        return buffer.readUtf8().take(maxChars)
    }

    internal companion object {
        private const val SCRATCH_BYTES = 32_768

        fun create(
            descriptor: ByteArray,
            strings: NativeJsonStrings,
            stringCount: Int,
            byteLength: Long,
            characterLength: Long,
            mediaType: MediaType?,
            context: CoroutineContext,
        ): NativeLlmRequestBody = NativeLlmRequestBody(
            descriptor = descriptor,
            strings = strings,
            stringCount = stringCount,
            byteLength = byteLength,
            characterLength = characterLength,
            mediaType = mediaType,
            context = context,
        )
    }
}

internal object NativeLlmRequest {
    internal const val MAGIC = 0x31524C53 // "SLR1"
    internal const val HEADER_BYTES = 40
    internal const val MAX_DESCRIPTOR_BYTES = 4 * 1024 * 1024
    internal const val MAX_STRINGS = 131_072
    internal const val MAX_MESSAGES = 65_536
    internal const val MAX_TOOLS = 4_096
    internal const val MAX_IMAGES_PER_MSG = 4_096
    internal const val MAX_CALLS_PER_MSG = 4_096
    internal const val NONE_IDX = -1

    internal const val PROTO_OPENAI = 0
    internal const val PROTO_ANTHROPIC = 1
    internal const val PROTO_RESPONSES = 2

    internal const val FLAG_SEND_TEMPERATURE = 1 shl 0
    internal const val FLAG_SEND_TOP_P = 1 shl 1
    internal const val FLAG_HAS_REASONING_EFFORT = 1 shl 2

    internal const val ROLE_SYSTEM = 0
    internal const val ROLE_USER = 1
    internal const val ROLE_ASSISTANT = 2
    internal const val ROLE_TOOL = 3
    internal const val ROLE_CUSTOM = 4

    internal const val MSG_FLAG_TEXT_NON_EMPTY = 1 shl 0
    internal const val MSG_FLAG_TEXT_NON_BLANK = 1 shl 1
    internal const val MSG_FLAG_HAS_TOOL_CALL_ID = 1 shl 2

    internal class EncodedDescriptor(val bytes: ByteArray, val pool: Array<String>)

    fun prepare(
        settings: AppSettings,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        protocol: String,
        mediaType: MediaType?,
        context: CoroutineContext,
        orderedMessages: (List<ChatMessage>) -> List<ChatMessage>,
        serializeTool: (ToolSpec) -> String,
    ): NativeLlmRequestBody? {
        context.ensureIoActive()
        if (!NativeCore.available) return null
        val ordered = orderedMessages(messages)
        val encoded = encodeDescriptor(settings, ordered, tools, protocol, context, serializeTool)
            ?: return null
        val strings = NativeJsonStrings(encoded.pool, context)
        val measured = try {
            NativeLlmRequestJni.nativeMeasure(encoded.bytes, strings, encoded.pool.size)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        context.ensureIoActive()
        if (measured.size != 2 || measured[0] < 0 || measured[1] < 0) {
            throw IOException("原生 LLM 请求长度无效")
        }
        return NativeLlmRequestBody.create(
            descriptor = encoded.bytes,
            strings = strings,
            stringCount = encoded.pool.size,
            byteLength = measured[0],
            characterLength = measured[1],
            mediaType = mediaType,
            context = context,
        )
    }

    internal fun encodeDescriptor(
        settings: AppSettings,
        orderedMessages: List<ChatMessage>,
        tools: List<ToolSpec>,
        protocol: String,
        context: CoroutineContext,
        serializeTool: (ToolSpec) -> String,
    ): EncodedDescriptor? {
        context.ensureIoActive()
        if (tools.size > MAX_TOOLS || orderedMessages.size > MAX_MESSAGES) return null
        val protoCode = when (protocol) {
            PROTOCOL_ANTHROPIC -> PROTO_ANTHROPIC
            PROTOCOL_RESPONSES -> PROTO_RESPONSES
            else -> PROTO_OPENAI
        }
        val builder = DescriptorBuilder()

        val modelIdx = builder.intern(settings.model)
        if (modelIdx < 0) return null

        var flags = 0
        val temperatureIdx = if (settings.sendTemperature) {
            flags = flags or FLAG_SEND_TEMPERATURE
            val idx = builder.intern(settings.temperature.toString())
            if (idx < 0) return null
            idx
        } else {
            NONE_IDX
        }
        val topPIdx = if (settings.sendTopP) {
            flags = flags or FLAG_SEND_TOP_P
            val idx = builder.intern(settings.topP.toString())
            if (idx < 0) return null
            idx
        } else {
            NONE_IDX
        }
        val reasoningIdx = if (settings.reasoningEffort.isNotBlank()) {
            flags = flags or FLAG_HAS_REASONING_EFFORT
            val idx = builder.intern(settings.reasoningEffort)
            if (idx < 0) return null
            idx
        } else {
            NONE_IDX
        }

        for (i in tools.indices) {
            context.ensureIoActive()
            val toolIdx = builder.intern(serializeTool(tools[i]))
            if (toolIdx < 0 || !builder.putInt(toolIdx)) return null
        }

        for (i in orderedMessages.indices) {
            context.ensureIoActive()
            val message = orderedMessages[i]
            val roleKind: Int
            val roleIdx: Int
            when (message.role) {
                Roles.SYSTEM -> {
                    roleKind = ROLE_SYSTEM
                    roleIdx = NONE_IDX
                }
                Roles.USER -> {
                    roleKind = ROLE_USER
                    roleIdx = NONE_IDX
                }
                Roles.ASSISTANT -> {
                    roleKind = ROLE_ASSISTANT
                    roleIdx = NONE_IDX
                }
                Roles.TOOL -> {
                    roleKind = ROLE_TOOL
                    roleIdx = NONE_IDX
                }
                else -> {
                    roleKind = ROLE_CUSTOM
                    roleIdx = builder.intern(message.role)
                    if (roleIdx < 0) return null
                }
            }

            var msgFlags = 0
            val textIdx = if (message.text.isNotEmpty()) {
                msgFlags = msgFlags or MSG_FLAG_TEXT_NON_EMPTY
                if (message.text.isNotBlank()) {
                    msgFlags = msgFlags or MSG_FLAG_TEXT_NON_BLANK
                }
                val idx = builder.intern(message.text)
                if (idx < 0) return null
                idx
            } else {
                NONE_IDX
            }

            val toolCallId = message.toolCallId
            val toolCallIdIdx = if (toolCallId != null) {
                msgFlags = msgFlags or MSG_FLAG_HAS_TOOL_CALL_ID
                val idx = builder.intern(toolCallId)
                if (idx < 0) return null
                idx
            } else {
                NONE_IDX
            }

            val imageList = message.imagesBase64
            val singleImage = if (imageList.isEmpty()) message.imageBase64 else null
            val imageCount = if (imageList.isNotEmpty()) imageList.size else if (singleImage != null) 1 else 0
            val calls = message.toolCalls
            if (imageCount > MAX_IMAGES_PER_MSG || calls.size > MAX_CALLS_PER_MSG) return null

            if (!builder.putByte(roleKind) ||
                !builder.putByte(msgFlags) ||
                !builder.putShort(0) ||
                !builder.putInt(roleIdx) ||
                !builder.putInt(textIdx) ||
                !builder.putInt(toolCallIdIdx) ||
                !builder.putInt(imageCount) ||
                !builder.putInt(calls.size)
            ) {
                return null
            }

            if (imageList.isNotEmpty()) {
                for (j in imageList.indices) {
                    val imgIdx = builder.intern(imageList[j])
                    if (imgIdx < 0 || !builder.putInt(imgIdx)) return null
                }
            } else if (singleImage != null) {
                val imgIdx = builder.intern(singleImage)
                if (imgIdx < 0 || !builder.putInt(imgIdx)) return null
            }

            for (j in calls.indices) {
                val call = calls[j]
                val idIdx = builder.intern(call.id)
                val nameIdx = builder.intern(call.name)
                val argsIdx = builder.intern(call.arguments)
                if (idIdx < 0 || nameIdx < 0 || argsIdx < 0) return null
                if (!builder.putInt(idIdx) || !builder.putInt(nameIdx) || !builder.putInt(argsIdx)) {
                    return null
                }
            }
        }

        return builder.finish(
            protocol = protoCode,
            flags = flags,
            modelIdx = modelIdx,
            maxTokens = settings.maxTokens,
            temperatureIdx = temperatureIdx,
            topPIdx = topPIdx,
            reasoningIdx = reasoningIdx,
            toolCount = tools.size,
            messageCount = orderedMessages.size,
        )
    }

    private class DescriptorBuilder {
        private var output = ByteArray(1024)
        private var size = HEADER_BYTES
        private val pool = ArrayList<String>(64)
        private val identities = IdentityHashMap<String, Int>()

        private fun ensureCapacity(extra: Int): Boolean {
            val needed = size + extra
            if (needed > MAX_DESCRIPTOR_BYTES) return false
            if (needed > output.size) {
                var nextCap = output.size shl 1
                while (nextCap < needed) nextCap = nextCap shl 1
                output = output.copyOf(nextCap.coerceAtMost(MAX_DESCRIPTOR_BYTES))
            }
            return true
        }

        private fun putIntAt(at: Int, value: Int) {
            output[at] = (value and 0xff).toByte()
            output[at + 1] = ((value ushr 8) and 0xff).toByte()
            output[at + 2] = ((value ushr 16) and 0xff).toByte()
            output[at + 3] = ((value ushr 24) and 0xff).toByte()
        }

        fun putByte(value: Int): Boolean {
            if (!ensureCapacity(1)) return false
            output[size++] = value.toByte()
            return true
        }

        fun putShort(value: Int): Boolean {
            if (!ensureCapacity(2)) return false
            output[size++] = (value and 0xff).toByte()
            output[size++] = ((value ushr 8) and 0xff).toByte()
            return true
        }

        fun putInt(value: Int): Boolean {
            if (!ensureCapacity(4)) return false
            putIntAt(size, value)
            size += 4
            return true
        }

        fun intern(value: String): Int {
            identities[value]?.let { return it }
            if (pool.size >= MAX_STRINGS) return -1
            val next = pool.size
            pool.add(value)
            identities[value] = next
            return next
        }

        fun finish(
            protocol: Int,
            flags: Int,
            modelIdx: Int,
            maxTokens: Int,
            temperatureIdx: Int,
            topPIdx: Int,
            reasoningIdx: Int,
            toolCount: Int,
            messageCount: Int,
        ): EncodedDescriptor {
            putIntAt(0, MAGIC)
            putIntAt(4, pool.size)
            output[8] = protocol.toByte()
            output[9] = flags.toByte()
            output[10] = 0
            output[11] = 0
            putIntAt(12, modelIdx)
            putIntAt(16, maxTokens)
            putIntAt(20, temperatureIdx)
            putIntAt(24, topPIdx)
            putIntAt(28, reasoningIdx)
            putIntAt(32, toolCount)
            putIntAt(36, messageCount)
            val bytes = if (size == output.size) output else output.copyOf(size)
            return EncodedDescriptor(bytes, pool.toTypedArray())
        }
    }
}

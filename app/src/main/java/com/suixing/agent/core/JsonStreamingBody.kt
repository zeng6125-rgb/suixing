package com.suixing.agent.core

import androidx.annotation.Keep
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.buffer

/** OkHttp uploads run on its own worker; unchecked cancellation must not escape that worker. */
internal fun CoroutineContext.ensureIoActive() {
    try { ensureActive() } catch (cancelled: CancellationException) {
        throw IOException("Request upload cancelled", cancelled)
    }
}

/** Identity binding prevents user text from being interpreted as an image placeholder. */
internal class WireStringParts {
    private val values = IdentityHashMap<JsonPrimitive, Array<String>>()
    fun imageDataUri(image: String): JsonPrimitive = JsonPrimitive("").also {
        values[it] = arrayOf("data:image/jpeg;base64,", image)
    }
    fun get(value: JsonPrimitive): Array<String>? = values[value]
    fun snapshot(): WireStringParts {
        if (values.isEmpty()) return EMPTY_WIRE_STRING_PARTS
        return WireStringParts().also { copy ->
            values.forEach { (primitive, parts) -> copy.values[primitive] = parts.copyOf() }
        }
    }
}

private val EMPTY_WIRE_STRING_PARTS = WireStringParts()

@Keep
internal class NativeJsonSink(private val sink: BufferedSink, private val context: CoroutineContext) {
    @Keep
    fun writeBytes(bytes: ByteArray, count: Int) {
        context.ensureIoActive()
        if (count !in 0..bytes.size) throw IOException("Invalid native JSON chunk")
        sink.write(bytes, 0, count)
    }
}

/** No complete JSON String or request ByteArray; one scratch buffer is reused for each write. */
internal class JsonStreamingBody(
    document: JsonElement,
    strings: WireStringParts = WireStringParts(),
    private val mediaType: MediaType? = null,
    private val context: CoroutineContext = EmptyCoroutineContext,
    ownDocument: Boolean = false,
) : RequestBody() {
    // Containers are copied unless caller created and owns an unshared JSON tree.
    private var document: JsonElement? = if (ownDocument) document else snapshotDocument(document)
    private var strings: WireStringParts? = strings.snapshot()
    private data class Size(val bytes: Long, val chars: Long) {
        operator fun plus(other: Size) = Size(Math.addExact(bytes, other.bytes), Math.addExact(chars, other.chars))
    }
    private val native: NativeJsonDocument? by lazy {
        NativeJsonDocument.prepare(document, strings, context).also {
            if (it != null) {
                // The native protocol and String pool retain everything needed for repeatable uploads.
                this.document = null
                this.strings = null
            }
        }
    }
    private val size: Size by lazy {
        native?.let { Size(it.byteLength, it.characterLength) } ?: measure(document)
    }
    val characterLength: Long get() = size.chars
    override fun contentType(): MediaType? = mediaType
    override fun contentLength(): Long = size.bytes

    private fun stringSize(text: String): Size {
        context.ensureIoActive()
        if (NativeCore.available) {
            val values = NativeCoreJni.nativeMeasureString(text)
            if (values.size != 2 || values[0] < 2 || values[1] < 2) throw IOException("原生 JSON 字符串长度无效")
            return Size(values[0], values[1])
        }
        val quoted = JsonPrimitive(text).toString()
        return Size(utf8ByteLength(quoted), quoted.length.toLong())
    }
    private fun primitiveSize(value: JsonPrimitive): Size {
        if (!value.isString) {
            val raw = value.toString()
            return Size(utf8ByteLength(raw), raw.length.toLong())
        }
        val parts = strings!!.get(value) ?: return stringSize(value.content)
        var result = Size(2, 2)
        for (part in parts) {
            val measured = stringSize(part)
            result += Size(measured.bytes - 2, measured.chars - 2)
        }
        return result
    }
    private fun measure(value: JsonElement): Size {
        context.ensureIoActive()
        return when (value) {
            is JsonPrimitive -> primitiveSize(value)
            is JsonArray -> {
                var size = Size(2L + maxOf(0, value.size - 1), 2L + maxOf(0, value.size - 1))
                for (item in value) size += measure(item)
                size
            }
            is JsonObject -> {
                var size = Size(2L + maxOf(0, value.size - 1), 2L + maxOf(0, value.size - 1))
                for ((key, item) in value) size += stringSize(key) + Size(1, 1) + measure(item)
                size
            }
        }
    }
    override fun writeTo(sink: BufferedSink) {
        context.ensureIoActive()
        val scratch = ByteArray(32768)
        val nativeSink = NativeJsonSink(sink, context)
        native?.let {
            it.write(nativeSink, scratch)
            context.ensureIoActive()
            return
        }
        fun string(text: String, quoted: Boolean = true) {
            context.ensureIoActive()
            if (NativeCore.available) {
                NativeCoreJni.nativeWriteString(text, nativeSink, scratch, quoted)
            } else {
                val encoded = JsonPrimitive(text).toString()
                if (quoted) sink.writeUtf8(encoded) else sink.writeUtf8(encoded, 1, encoded.length - 1)
            }
        }
        fun value(item: JsonElement) {
            context.ensureIoActive()
            when (item) {
                is JsonPrimitive -> {
                    if (!item.isString) sink.writeUtf8(item.toString()) else {
                        val parts = strings!!.get(item)
                        if (parts == null) string(item.content) else {
                            sink.writeByte('"'.code)
                            for (part in parts) string(part, false)
                            sink.writeByte('"'.code)
                        }
                    }
                }
                is JsonArray -> {
                    sink.writeByte('['.code)
                    for (index in item.indices) {
                        if (index > 0) sink.writeByte(','.code)
                        value(item[index])
                    }
                    sink.writeByte(']'.code)
                }
                is JsonObject -> {
                    sink.writeByte('{'.code)
                    var first = true
                    for ((key, child) in item) {
                        if (!first) sink.writeByte(','.code)
                        first = false
                        string(key)
                        sink.writeByte(':'.code)
                        value(child)
                    }
                    sink.writeByte('}'.code)
                }
            }
        }
        value(document!!)
    }
    private fun snapshotDocument(value: JsonElement): JsonElement {
        context.ensureIoActive()
        return when (value) {
            is JsonPrimitive -> value
            is JsonArray -> {
                val copy = ArrayList<JsonElement>(value.size)
                for (i in value.indices) copy.add(snapshotDocument(value[i]))
                JsonArray(java.util.Collections.unmodifiableList(copy))
            }
            is JsonObject -> {
                val copy = LinkedHashMap<String, JsonElement>(value.size + (value.size + 2) / 3)
                for ((key, child) in value) copy[key] = snapshotDocument(child)
                JsonObject(java.util.Collections.unmodifiableMap(copy))
            }
        }
    }

    /** Computes UTF-8 byte length matching [String.toByteArray] replacement on unpaired surrogates. */
    private fun utf8ByteLength(text: CharSequence): Long {
        var bytes = 0L
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            val code = c.code
            if (code < 0x80) {
                bytes += 1L
                i++
            } else if (code < 0x800) {
                bytes += 2L
                i++
            } else if (c in '\uD800'..'\uDBFF') {
                if (i + 1 < len && text[i + 1] in '\uDC00'..'\uDFFF') {
                    bytes += 4L
                    i += 2
                } else {
                    bytes += 1L
                    i++
                }
            } else if (c in '\uDC00'..'\uDFFF') {
                bytes += 1L
                i++
            } else {
                bytes += 3L
                i++
            }
        }
        return bytes
    }
    /** The existing opt-in diagnostic path materializes only a bounded preview. */
    fun preview(maxChars: Int): String {
        if (maxChars <= 0) return ""
        val buffer = Buffer()
        val quota = maxChars.toLong() * 3 + 4
        val stop = object : IOException() {}
        val limiter = object : okio.Sink {
            override fun timeout() = okio.Timeout.NONE
            override fun close() = Unit
            override fun flush() = Unit
            override fun write(source: Buffer, byteCount: Long) {
                val kept = minOf(byteCount, quota - buffer.size)
                if (kept > 0) buffer.write(source, kept)
                if (kept != byteCount) throw stop
            }
        }
        val sink = limiter.buffer()
        try { writeTo(sink); sink.flush() } catch (error: IOException) { if (error !== stop) throw error }
        return buffer.readUtf8().take(maxChars)
    }
}

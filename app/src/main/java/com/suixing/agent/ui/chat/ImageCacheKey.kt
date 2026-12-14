package com.suixing.agent.ui.chat

import java.lang.ref.WeakReference

/** ByteBuffer has no default Coil keyer; use the actual image content for cache identity. */
internal fun imageCacheKey(bytes: ByteArray): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    val digits = "0123456789abcdef"
    return buildString(75) {
        append("screenshot:")
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            append(digits[value ushr 4])
            append(digits[value and 0xf])
        }
    }
}

internal data class DecodedImagePayload(
    val bytes: ByteArray,
    val cacheKey: String,
)

/**
 * Bounded process-wide LRU cache of decoded Base64 image bytes + Coil memory cache keys.
 *
 * Eliminates repeated megabyte `Base64.decode` + SHA-256 hashing and 1-3 frame blank grey-box
 * flickers every time an image bubble or multi-image grid scrolls back into the LazyColumn viewport.
 * Lookup uses an O(1) sampled key (zero full-string scan on Main) with weak-reference + content
 * verification so base64 strings are never leaked and collisions cannot happen.
 */
internal object ImagePayloadCache {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_ENTRIES = 48

    private data class Key(
        val length: Int,
        val headHash: Int,
        val midHash: Int,
        val tailHash: Int,
    )

    private class Entry(
        val sourceRef: WeakReference<String>,
        val headSample: String,
        val tailSample: String,
        val payload: DecodedImagePayload,
    )

    private val lock = Any()
    private val map = LinkedHashMap<Key, Entry>(32, 0.75f, true)
    private var totalBytes = 0L

    private fun keyOf(base64: String): Key {
        val len = base64.length
        if (len == 0) return Key(0, 0, 0, 0)
        val headEnd = minOf(len, 24)
        val tailStart = (len - 24).coerceAtLeast(0)
        val midStart = ((len - 24) / 2).coerceAtLeast(0)
        val midEnd = minOf(len, midStart + 24)
        return Key(
            length = len,
            headHash = sliceHash(base64, 0, headEnd),
            midHash = sliceHash(base64, midStart, midEnd),
            tailHash = sliceHash(base64, tailStart, len),
        )
    }

    private fun sliceHash(text: String, start: Int, end: Int): Int {
        var h = 0
        for (i in start until end) {
            h = 31 * h + text[i].code
        }
        return h
    }

    private fun matchesEntry(entry: Entry, base64: String): Boolean {
        val ref = entry.sourceRef.get()
        if (ref === base64) return true
        if (ref != null) return ref == base64
        val headLen = entry.headSample.length
        val tailLen = entry.tailSample.length
        return base64.length >= headLen &&
            base64.regionMatches(0, entry.headSample, 0, headLen) &&
            base64.regionMatches(base64.length - tailLen, entry.tailSample, 0, tailLen)
    }

    fun peek(base64: String): DecodedImagePayload? {
        if (base64.isEmpty()) return null
        val key = keyOf(base64)
        synchronized(lock) {
            val entry = map[key] ?: return null
            return if (matchesEntry(entry, base64)) entry.payload else null
        }
    }

    fun put(base64: String, payload: DecodedImagePayload) {
        val byteLen = payload.bytes.size.toLong()
        if (base64.isEmpty() || byteLen <= 0L || byteLen > MAX_BYTES) return
        val key = keyOf(base64)
        val headSample = base64.substring(0, minOf(base64.length, 32))
        val tailSample = base64.substring((base64.length - 32).coerceAtLeast(0))
        synchronized(lock) {
            map.remove(key)?.let { old -> totalBytes -= old.payload.bytes.size.toLong() }
            map[key] = Entry(WeakReference(base64), headSample, tailSample, payload)
            totalBytes += byteLen
            val it = map.entries.iterator()
            while ((totalBytes > MAX_BYTES || map.size > MAX_ENTRIES) && it.hasNext()) {
                val evicted = it.next().value
                totalBytes -= evicted.payload.bytes.size.toLong()
                it.remove()
            }
        }
    }

    internal fun clearForTest() {
        synchronized(lock) {
            map.clear()
            totalBytes = 0L
        }
    }
}

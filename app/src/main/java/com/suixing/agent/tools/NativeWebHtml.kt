package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeWebHtmlJni {
    external fun nativeHtmlToText(html: String): String?
    external fun nativeDecodeEntities(text: String): String?
    external fun nativeParseDuckDuckGo(html: String, count: Int): ByteArray?
    external fun nativeFetchBytesToText(
        bytes: ByteArray,
        bytesLen: Int,
        contentType: String?,
        truncatedNotice: String?,
        raw: Boolean,
        maxChars: Int,
    ): String?
    external fun nativeParseDuckDuckGoBytes(
        bytes: ByteArray,
        bytesLen: Int,
        contentType: String?,
        truncatedNotice: String?,
        count: Int,
    ): ByteArray?
    external fun nativeFormatTavilyBytes(
        bytes: ByteArray,
        bytesLen: Int,
        count: Int,
    ): String?
}

internal object NativeWebHtml {
    private const val MAX_UNITS = 4 * 1024 * 1024

    fun htmlToText(html: String): String? {
        if (!NativeCore.available || html.length > MAX_UNITS) return null
        return try {
            NativeWebHtmlJni.nativeHtmlToText(html)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun fetchBytesToText(
        bytes: ByteArray,
        bytesLen: Int = bytes.size,
        contentType: String?,
        truncatedNotice: String?,
        raw: Boolean,
        maxChars: Int,
    ): String? {
        if (!NativeCore.available || bytesLen < 0 || bytesLen > bytes.size ||
            bytesLen > MAX_UNITS || maxChars <= 0
        ) {
            return null
        }
        return try {
            NativeWebHtmlJni.nativeFetchBytesToText(
                bytes,
                bytesLen,
                contentType,
                truncatedNotice,
                raw,
                maxChars,
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun decodeEntities(text: String): String? {
        if (!NativeCore.available || text.length > MAX_UNITS || !text.contains('&')) return null
        return try {
            NativeWebHtmlJni.nativeDecodeEntities(text)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun parseDuckDuckGo(html: String, count: Int): List<String>? {
        if (!NativeCore.available || count < 0 || html.length > MAX_UNITS) return null
        val bytes = try {
            NativeWebHtmlJni.nativeParseDuckDuckGo(html, count)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return decodeDdgHits(bytes)
    }

    fun parseDuckDuckGoBytes(
        rawBytes: ByteArray,
        bytesLen: Int = rawBytes.size,
        contentType: String?,
        truncatedNotice: String?,
        count: Int,
    ): List<String>? {
        if (!NativeCore.available || count < 0 || bytesLen < 0 ||
            bytesLen > rawBytes.size || bytesLen > MAX_UNITS
        ) {
            return null
        }
        val bytes = try {
            NativeWebHtmlJni.nativeParseDuckDuckGoBytes(
                rawBytes,
                bytesLen,
                contentType,
                truncatedNotice,
                count,
            )
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        return decodeDdgHits(bytes)
    }

    fun formatTavilyBytes(
        rawBytes: ByteArray,
        bytesLen: Int = rawBytes.size,
        count: Int,
    ): String? {
        if (!NativeCore.available || count < 0 || bytesLen < 0 ||
            bytesLen > rawBytes.size || bytesLen > MAX_UNITS
        ) {
            return null
        }
        return try {
            NativeWebHtmlJni.nativeFormatTavilyBytes(rawBytes, bytesLen, count)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    private fun decodeDdgHits(bytes: ByteArray): List<String>? {
        if (bytes.size < 4) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val hitCount = buf.int
        if (hitCount < 0) return null
        val hits = ArrayList<String>(hitCount)
        repeat(hitCount) {
            if (buf.remaining() < 4) return null
            val unitLen = buf.int
            if (unitLen < 0 || buf.remaining() < unitLen * 2) return null
            if (unitLen == 0) {
                hits += ""
            } else {
                var pos = buf.position()
                val chars = CharArray(unitLen)
                for (i in 0 until unitLen) {
                    val lo = bytes[pos].toInt() and 0xff
                    val hi = bytes[pos + 1].toInt() and 0xff
                    chars[i] = ((hi shl 8) or lo).toChar()
                    pos += 2
                }
                buf.position(pos)
                hits += chars.concatToString()
            }
        }
        return if (buf.hasRemaining()) null else hits
    }
}

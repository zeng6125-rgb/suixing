package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** JNI has no access to UI state or permissions; all inputs have already passed the file tool. */
internal object NativeFileSearchJni {
    external fun nativeCreate(): Long
    external fun nativeCancel(handle: Long)
    external fun nativeRelease(handle: Long)
    external fun nativeScan(handle: Long, request: ByteArray): ByteArray
    external fun nativeWalkAndScan(handle: Long, request: ByteArray): ByteArray?
    external fun nativeLineMatches(line: String, query: String, caseSensitive: Boolean): Int
}

internal data class NativeSearchRow(val fileIndex: Int, val number: Int, val marker: Int, val snippet: String)

internal data class NativeWalkSearchResult(
    val scannedFiles: Int,
    val paths: List<String>,
    val rows: List<NativeSearchRow>,
)

internal data class NativeSearchBatch(
    val processedCount: Int,
    val compatibilityIndex: Int?,
    val rows: List<NativeSearchRow>,
)

/** Exact literal searches use a batched native scanner; unsupported queries keep Kotlin semantics. */
internal object NativeFileSearch {
    const val BATCH_SIZE = 16
    private const val MAGIC = 0x31525853
    private const val MAGIC_WALK = 0x32525853
    private const val MAX_REQUEST_BYTES = 1024 * 1024
    private const val MAX_QUERY_BYTES = 256 * 1024
    private const val MAX_FILE_BYTES = 2 * 1024 * 1024
    internal val available: Boolean by lazy {
        try {
            System.loadLibrary("suixing_search")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun supports(query: String, caseSensitive: Boolean, regex: Boolean): Boolean =
        !regex && query.isNotEmpty() &&
            query.toByteArray(Charsets.UTF_8).let { it.size <= MAX_QUERY_BYTES && it.toString(Charsets.UTF_8) == query &&
                (caseSensitive || isNativeCaseFoldQuery(query)) } &&
            available

    /** Single-JNI tree walk supports both literal and regex queries (unsupported syntax falls back cleanly). */
    fun supportsWalk(query: String, caseSensitive: Boolean, regex: Boolean): Boolean =
        query.isNotEmpty() &&
            query.toByteArray(Charsets.UTF_8).let { it.size <= MAX_QUERY_BYTES && it.toString(Charsets.UTF_8) == query &&
                (caseSensitive || isNativeCaseFoldQuery(query)) } &&
            available

    internal fun isNativeCaseFoldQuery(query: String): Boolean = isNativeCaseFoldText(query)

    internal fun isNativeCaseFoldText(text: String): Boolean {
        for (i in text.indices) {
            val ch = text[i]
            if (ch.code >= 0x80 && !isCaselessNonAsciiChar(ch)) return false
        }
        return true
    }

    internal fun isCaselessNonAsciiChar(ch: Char): Boolean = ch in '\u2000'..'\u206F' ||
        ch in '\u2190'..'\u24B5' ||
        ch in '\u2500'..'\u27BF' ||
        ch in '\u3000'..'\u31EF' ||
        ch in '\u3400'..'\u4DBF' ||
        ch in '\u4E00'..'\u9FFF' ||
        ch in '\uAC00'..'\uD7AF' ||
        ch in '\uF900'..'\uFAFF' ||
        ch in '\uFE10'..'\uFE6F' ||
        ch in '\uFF01'..'\uFF20' ||
        ch in '\uFF3B'..'\uFF40' ||
        ch in '\uFF5B'..'\uFF9F'

    /** Library absence and unrepresentable paths fall back before any native work starts. */
    suspend fun scan(
        files: List<File>, query: String, context: Int, filesOnly: Boolean, limit: Int,
        caseSensitive: Boolean = true,
    ): NativeSearchBatch? = withContext(Dispatchers.IO) {
        require(files.size in 1..BATCH_SIZE && context in 0..5 && limit in 1..500)
        val request = encode(files, query, context, filesOnly, limit, caseSensitive) ?: return@withContext null
        if (!available) return@withContext null
        suspendCancellableCoroutine { continuation ->
            val handle = NativeFileSearchJni.nativeCreate()
            if (handle <= 0L) {
                continuation.resumeWithException(IOException("无法创建原生搜索任务"))
                return@suspendCancellableCoroutine
            }
            // Cancellation is delivered before scan returns, rather than waiting for Job completion.
            // A registry ID is safe if cancellation races with release; it is never a raw pointer.
            continuation.invokeOnCancellation { NativeFileSearchJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    val result = decode(NativeFileSearchJni.nativeScan(handle, request), files.size, filesOnly, limit)
                    continuation.resume(result)
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                // The synchronous native call has exited before its task registration is released.
                NativeFileSearchJni.nativeRelease(handle)
            }
        }
    }

    private fun encode(files: List<File>, query: String, context: Int, filesOnly: Boolean, limit: Int, caseSensitive: Boolean): ByteArray? {
        val strings = (listOf(query) + files.map { it.absolutePath }).map { value ->
            value.toByteArray(Charsets.UTF_8).also {
                if (it.toString(Charsets.UTF_8) != value) return null
            }
        }
        if (strings.first().size > MAX_QUERY_BYTES) return null
        if (!caseSensitive && !isNativeCaseFoldQuery(query)) return null
        val size = 24L + strings.sumOf { 4L + it.size }
        if (size > MAX_REQUEST_BYTES) return null
        val output = ByteArrayOutputStream(size.toInt())
        fun integer(value: Int) {
            repeat(4) { output.write(value ushr (it * 8) and 0xff) }
        }
        integer(MAGIC)
        integer(files.size)
        integer(limit)
        integer(context)
        integer((if (filesOnly) 1 else 0) or (if (caseSensitive) 0 else 2))
        integer(MAX_FILE_BYTES)
        strings.forEach { integer(it.size); output.write(it) }
        return output.toByteArray()
    }

    private fun decode(bytes: ByteArray, fileCount: Int, filesOnly: Boolean, limit: Int): NativeSearchBatch {
        if (bytes.size !in 16..MAX_REQUEST_BYTES) throw IOException("原生搜索结果大小无效")
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun integer(): Int {
            if (input.remaining() < 4) throw IOException("原生搜索结果不完整")
            return input.int
        }
        fun valid(condition: Boolean) {
            if (!condition) throw IOException("原生搜索结果格式无效")
        }
        valid(integer() == MAGIC)
        val processed = integer()
        val count = integer()
        val compatibility = integer().takeUnless { it == -1 }
        valid(processed in 1..fileCount && count in 0..limit)
        valid(compatibility == null || compatibility == processed - 1)
        val rows = ArrayList<NativeSearchRow>(count)
        var lastFile = -1
        var lastNumber = 0
        repeat(count) {
            val file = integer()
            val number = integer()
            val marker = integer()
            val length = integer()
            valid(file in 0 until processed && file != compatibility && file >= lastFile)
            valid(length in 0..200 && input.remaining() >= length * 2)
            valid(if (filesOnly) marker == 2 && number == 0 && length == 0 && file > lastFile
                else marker in 0..1 && number > 0 && (file > lastFile || number > lastNumber))
            val snippet = CharArray(length) { input.short.toInt().and(0xffff).toChar() }.concatToString()
            rows += NativeSearchRow(file, number, marker, snippet)
            lastFile = file
            lastNumber = number
        }
        valid(!input.hasRemaining())
        return NativeSearchBatch(processed, compatibility, rows)
    }

    /** Single-JNI tree walk + SIMD literal or Thompson NFA regex scan; returns null on fallback. */
    suspend fun walkAndScan(
        root: File,
        query: String,
        exclude: String,
        context: Int,
        filesOnly: Boolean,
        maxFiles: Int,
        limit: Int,
        caseSensitive: Boolean,
        regex: Boolean = false,
        maxDepth: Int = 12,
    ): NativeWalkSearchResult? = withContext(Dispatchers.IO) {
        if (!available || root.javaClass != File::class.java) return@withContext null
        val request = encodeWalk(root, query, exclude, context, filesOnly, maxFiles, limit, caseSensitive, regex, maxDepth)
            ?: return@withContext null
        val bytes = suspendCancellableCoroutine<ByteArray?> { continuation ->
            val handle = NativeFileSearchJni.nativeCreate()
            if (handle <= 0L) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { NativeFileSearchJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    continuation.resume(
                        try {
                            NativeFileSearchJni.nativeWalkAndScan(handle, request)
                        } catch (_: UnsatisfiedLinkError) {
                            null
                        },
                    )
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeFileSearchJni.nativeRelease(handle)
            }
        } ?: return@withContext null
        decodeWalk(bytes, filesOnly, limit)
    }

    private fun encodeWalk(
        root: File,
        query: String,
        exclude: String,
        context: Int,
        filesOnly: Boolean,
        maxFiles: Int,
        limit: Int,
        caseSensitive: Boolean,
        regex: Boolean,
        maxDepth: Int,
    ): ByteArray? {
        if (context !in 0..5 || maxFiles !in 1..5000 || limit !in 1..500 || maxDepth !in 0..30) return null
        val rootPath = root.absolutePath
        val rootBytes = rootPath.toByteArray(Charsets.UTF_8)
        if (rootBytes.isEmpty() || rootBytes.size > 4096 || rootBytes.toString(Charsets.UTF_8) != rootPath) return null
        val queryBytes = query.toByteArray(Charsets.UTF_8)
        if (queryBytes.isEmpty() || queryBytes.size > MAX_QUERY_BYTES || queryBytes.toString(Charsets.UTF_8) != query) return null
        if (!caseSensitive && !isNativeCaseFoldQuery(query)) return null
        val excludeBytes = exclude.toByteArray(Charsets.UTF_8)
        if (excludeBytes.size > 4096 || excludeBytes.toString(Charsets.UTF_8) != exclude) return null
        val total = 28 + 4 + rootBytes.size + 4 + queryBytes.size + 4 + excludeBytes.size
        val output = ByteArrayOutputStream(total)
        fun integer(value: Int) {
            repeat(4) { output.write(value ushr (it * 8) and 0xff) }
        }
        integer(MAGIC_WALK)
        integer(maxDepth)
        integer(maxFiles)
        integer(limit)
        integer(context)
        integer((if (filesOnly) 1 else 0) or (if (caseSensitive) 0 else 2) or (if (regex) 4 else 0))
        integer(MAX_FILE_BYTES)
        integer(rootBytes.size); output.write(rootBytes)
        integer(queryBytes.size); output.write(queryBytes)
        integer(excludeBytes.size); output.write(excludeBytes)
        return output.toByteArray()
    }

    internal fun decodeWalk(bytes: ByteArray, filesOnly: Boolean, limit: Int): NativeWalkSearchResult? {
        if (bytes.size < 16) return null
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (input.int != MAGIC_WALK) return null
        val scanned = input.int
        val pathCount = input.int
        val rowCount = input.int
        if (scanned < 0 || pathCount < 0 || rowCount !in 0..limit) return null
        val paths = ArrayList<String>(pathCount)
        repeat(pathCount) {
            if (input.remaining() < 4) return null
            val len = input.int
            if (len < 0 || len > input.remaining()) return null
            val start = input.position()
            paths.add(String(bytes, start, len, Charsets.UTF_8))
            input.position(start + len)
        }
        val rows = ArrayList<NativeSearchRow>(rowCount)
        repeat(rowCount) {
            if (input.remaining() < 16) return null
            val fileIdx = input.int
            val number = input.int
            val marker = input.int
            val len = input.int
            if (fileIdx !in 0 until pathCount || len !in 0..200 || input.remaining() < len * 2) return null
            if (filesOnly) {
                if (marker != 2 || number != 0 || len != 0) return null
            } else if (marker !in 0..1 || number <= 0) {
                return null
            }
            val snippet = if (len == 0) "" else CharArray(len) { input.short.toInt().and(0xffff).toChar() }.concatToString()
            rows.add(NativeSearchRow(fileIdx, number, marker, snippet))
        }
        return if (input.hasRemaining()) null else NativeWalkSearchResult(scanned, paths, rows)
    }

    private const val MAX_LINE_MATCH_UNITS = 4 * 1024 * 1024

    fun lineMatches(line: String, query: String, caseSensitive: Boolean): Boolean? {
        if (!NativeCore.available || line.length > MAX_LINE_MATCH_UNITS || query.length > MAX_LINE_MATCH_UNITS) {
            return null
        }
        val status = try {
            NativeFileSearchJni.nativeLineMatches(line, query, caseSensitive)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }
}

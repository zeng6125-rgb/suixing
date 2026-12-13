package com.suixing.agent.ui.files

import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeCoreJni
import com.suixing.agent.ui.chat.FileReferenceSuggestion
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

internal object NativeFileListJni {
    external fun nativeListDirectory(handle: Long, dirUtf8: ByteArray, allowNativeSort: Boolean): ByteArray?
    external fun nativeListToolDirectory(
        handle: Long,
        dirUtf8: ByteArray,
        patternUtf8: ByteArray?,
        includeHidden: Boolean,
        limit: Int,
    ): ByteArray?
    external fun nativeSuggestTop(handle: Long, dirUtf8: ByteArray, queryUtf8: ByteArray, limit: Int): ByteArray?
}

internal data class NativeFileListResult(
    val entries: ArrayList<FileListingEntry>,
    val sorted: Boolean,
)

internal data class NativeToolDirEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
)

internal data class NativeToolDirListResult(
    val totalCount: Int,
    val entries: List<NativeToolDirEntry>,
)

/** Native directory stat/sort and Top-K suggestion bridge with 100% JVM fallback. */
internal object NativeFileList {
    internal const val MAGIC_LIST = 0x314C5853
    internal const val MAGIC_TOOL_LIST = 0x324C5853
    internal const val MAGIC_SUGGEST = 0x31525853
    private const val MAX_PATH_BYTES = 4096
    private const val MAX_QUERY_BYTES = 4096

    /** Locales where ASCII `'I'.lowercase()` differs from ASCII `'i'`. */
    internal fun supportsAsciiLowercaseLocale(locale: Locale = Locale.getDefault()): Boolean {
        val lang = locale.language
        return lang != "tr" && lang != "az" && lang != "lt"
    }

    suspend fun listDirectory(directory: File): NativeFileListResult? {
        currentCoroutineContext().ensureActive()
        if (!NativeCore.available || directory.javaClass != File::class.java) return null
        val pathBytes = directory.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val allowSort = supportsAsciiLowercaseLocale()
        val bytes = suspendCancellableCoroutine<ByteArray?> { continuation ->
            val handle = NativeCoreJni.nativeCreate()
            if (handle <= 0L) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { NativeCoreJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    continuation.resume(
                        try {
                            NativeFileListJni.nativeListDirectory(handle, pathBytes, allowSort)
                        } catch (_: UnsatisfiedLinkError) {
                            null
                        },
                    )
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeCoreJni.nativeRelease(handle)
            }
        } ?: return null
        currentCoroutineContext().ensureActive()
        return decodeList(directory, bytes)
    }

    suspend fun listToolDirectory(
        directory: File,
        pattern: String?,
        includeHidden: Boolean,
        limit: Int,
    ): NativeToolDirListResult? {
        currentCoroutineContext().ensureActive()
        if (!NativeCore.available || directory.javaClass != File::class.java) return null
        if (limit !in 1..1000) return null
        val pathBytes = directory.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val patBytes = pattern?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        if (patBytes != null && patBytes.size > MAX_QUERY_BYTES) return null
        val bytes = suspendCancellableCoroutine<ByteArray?> { continuation ->
            val handle = NativeCoreJni.nativeCreate()
            if (handle <= 0L) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { NativeCoreJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    continuation.resume(
                        try {
                            NativeFileListJni.nativeListToolDirectory(
                                handle,
                                pathBytes,
                                patBytes,
                                includeHidden,
                                limit,
                            )
                        } catch (_: UnsatisfiedLinkError) {
                            null
                        },
                    )
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeCoreJni.nativeRelease(handle)
            }
        } ?: return null
        currentCoroutineContext().ensureActive()
        return decodeToolList(bytes)
    }

    suspend fun suggestTop(directory: File, query: String, limit: Int = 24): List<FileReferenceSuggestion>? {
        currentCoroutineContext().ensureActive()
        if (!NativeCore.available || directory.javaClass != File::class.java) return null
        if (limit !in 1..256 || !supportsAsciiLowercaseLocale()) return null
        val pathBytes = directory.path.toByteArray(Charsets.UTF_8)
        if (pathBytes.isEmpty() || pathBytes.size > MAX_PATH_BYTES) return null
        val queryBytes = query.toByteArray(Charsets.UTF_8)
        if (queryBytes.size > MAX_QUERY_BYTES) return null
        val bytes = suspendCancellableCoroutine<ByteArray?> { continuation ->
            val handle = NativeCoreJni.nativeCreate()
            if (handle <= 0L) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { NativeCoreJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    continuation.resume(
                        try {
                            NativeFileListJni.nativeSuggestTop(handle, pathBytes, queryBytes, limit)
                        } catch (_: UnsatisfiedLinkError) {
                            null
                        },
                    )
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeCoreJni.nativeRelease(handle)
            }
        } ?: return null
        currentCoroutineContext().ensureActive()
        return decodeSuggestions(directory, bytes)
    }

    internal fun decodeList(directory: File, bytes: ByteArray): NativeFileListResult? {
        if (bytes.size < 12) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC_LIST) return null
        val sorted = (buf.int and 1) != 0
        val count = buf.int
        if (count < 0 || count > buf.remaining() / 21) return null
        val entries = ArrayList<FileListingEntry>(count)
        repeat(count) {
            if (buf.remaining() < 21) return null
            val isDir = buf.get() != 0.toByte()
            val size = buf.long
            val modified = buf.long
            val nameLen = buf.int
            if (nameLen < 0 || nameLen > buf.remaining()) return null
            val start = buf.position()
            val name = String(bytes, start, nameLen, Charsets.UTF_8)
            buf.position(start + nameLen)
            entries.add(
                FileListingEntry(
                    file = File(directory, name),
                    metadata = FileListingMetadata(isDir, size, modified),
                ),
            )
        }
        return if (buf.hasRemaining()) null else NativeFileListResult(entries, sorted)
    }

    internal fun decodeSuggestions(directory: File, bytes: ByteArray): List<FileReferenceSuggestion>? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC_SUGGEST) return null
        val count = buf.int
        if (count < 0 || count > 256 || count > buf.remaining() / 5) return null
        val out = ArrayList<FileReferenceSuggestion>(count)
        repeat(count) {
            if (buf.remaining() < 5) return null
            val isDir = buf.get() != 0.toByte()
            val nameLen = buf.int
            if (nameLen < 0 || nameLen > buf.remaining()) return null
            val start = buf.position()
            val name = String(bytes, start, nameLen, Charsets.UTF_8)
            buf.position(start + nameLen)
            out.add(FileReferenceSuggestion(File(directory, name).absolutePath, name, isDir))
        }
        return if (buf.hasRemaining()) null else out
    }

    internal fun decodeToolList(bytes: ByteArray): NativeToolDirListResult? {
        if (bytes.size < 12) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC_TOOL_LIST) return null
        val total = buf.int
        val shown = buf.int
        if (total < 0 || shown < 0 || shown > total || shown > buf.remaining() / 13) return null
        val entries = ArrayList<NativeToolDirEntry>(shown)
        repeat(shown) {
            if (buf.remaining() < 13) return null
            val isDir = buf.get() != 0.toByte()
            val size = buf.long
            val nameLen = buf.int
            if (nameLen < 0 || nameLen > buf.remaining()) return null
            val start = buf.position()
            val name = String(bytes, start, nameLen, Charsets.UTF_8)
            buf.position(start + nameLen)
            entries.add(NativeToolDirEntry(name, isDir, size))
        }
        return if (buf.hasRemaining()) null else NativeToolDirListResult(total, entries)
    }
}

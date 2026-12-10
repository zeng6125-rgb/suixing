package com.suixing.agent.tools

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

internal object NativeFileEditsJni {
    external fun nativeApply(
        handle: Long, text: String, old: String, replacement: String, replaceAll: Boolean,
        oversizedReplacement: Boolean, maxUnits: Int,
    ): ByteArray?
    external fun nativeActivityCounts(before: String, after: String): Long
}

internal data class NativeFileEditResult(
    val count: Int,
    val lines: List<Int>,
    val changed: String?,
    val tooLarge: Boolean,
    val revision: String?,
    val activityCounts: Pair<Int, Int>? = null,
)

/** Pure UTF-16 literal matching; file access, revision checks and commits stay in FileTools. */
internal object NativeFileEdits {
    private const val MAGIC = 0x32455853
    private const val MAX_UNITS = 4 * 1024 * 1024
    private const val SUMMARY_LIMIT = 8
    private const val HEADER_BYTES = 32
    private const val SUMMARY_ONLY = 0
    private const val CHANGED = 1
    private const val TOO_LARGE = 2
    private const val ACTIVITY_LINE_LIMIT = 4_000

    fun activityCounts(before: String, after: String): Pair<Int, Int>? {
        val packed = NativeFileEditsJni.nativeActivityCounts(before, after)
        if (packed < 0L) return null
        val added = (packed ushr 32).toInt()
        val removed = packed.toInt()
        if (added !in 0..ACTIVITY_LINE_LIMIT || removed !in 0..ACTIVITY_LINE_LIMIT) {
            throw IOException("原生文本行数响应无效")
        }
        return added to removed
    }

    /** The caller runs on IO. Null means bounded-input compatibility or library absence only. */
    suspend fun apply(
        text: String, old: String, replacement: String, replaceAll: Boolean, maxUnits: Int,
    ): NativeFileEditResult? {
        require(old.isNotEmpty() && maxUnits in 1..MAX_UNITS)
        val context = currentCoroutineContext()
        context.ensureActive()
        if (text.length > maxUnits || !NativeFileSearch.available) return null
        // An impossible needle does not need a potentially very large JNI string copy.
        if (old.length > text.length) {
            context.ensureActive()
            return NativeFileEditResult(0, emptyList(), null, false, null)
        }
        val oversizedReplacement = replacement.length > maxUnits
        return suspendCancellableCoroutine { continuation ->
            val handle = NativeFileSearchJni.nativeCreate()
            if (handle <= 0) {
                continuation.resumeWithException(IOException("无法创建原生文本编辑任务"))
                return@suspendCancellableCoroutine
            }
            // Registry IDs remain safe if cancellation races with release after the native call.
            continuation.invokeOnCancellation { NativeFileSearchJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) {
                    val bytes = NativeFileEditsJni.nativeApply(
                        handle, text, old, if (oversizedReplacement) "" else replacement,
                        replaceAll, oversizedReplacement, maxUnits,
                    )
                    continuation.resume(bytes?.let {
                        decode(it, text.length, old.length, replacement.length, replaceAll, maxUnits, context)
                    })
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeFileSearchJni.nativeRelease(handle)
            }
        }
    }

    private fun decode(
        bytes: ByteArray, textUnits: Int, oldUnits: Int, replacementUnits: Int,
        replaceAll: Boolean, maxUnits: Int, context: CoroutineContext,
    ): NativeFileEditResult {
        fun valid(condition: Boolean) {
            if (!condition) throw IOException("原生文本编辑响应无效")
        }
        context.ensureActive()
        valid(bytes.size in HEADER_BYTES..(HEADER_BYTES + SUMMARY_LIMIT * 4 + maxUnits * 2))
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun integer(): Int {
            valid(input.remaining() >= 4)
            return input.int
        }
        valid(integer() == MAGIC)
        val kind = integer()
        val count = integer()
        val summaryCount = integer()
        val changedUnits = integer()
        val hash = integer()
        val added = integer()
        val removed = integer()
        valid((added == -1 && removed == -1) ||
            (kind == CHANGED && added in 0..4_000 && removed in 0..4_000))
        val activityCounts = if (added == -1) null else added to removed
        valid(kind in SUMMARY_ONLY..TOO_LARGE && count in 0..(textUnits / oldUnits))
        valid(summaryCount == minOf(SUMMARY_LIMIT, count) && changedUnits in 0..maxUnits)
        valid(input.remaining().toLong() == summaryCount * 4L + changedUnits * 2L)
        val canReplace = count > 0 && (replaceAll || count == 1)
        valid((kind == SUMMARY_ONLY) == !canReplace)
        valid(kind == CHANGED || (changedUnits == 0 && hash == 0))
        val lines = List(summaryCount) { integer().also { valid(it in 1..(textUnits + 1)) } }
        valid(lines.zipWithNext().all { (before, after) -> before <= after })
        if (kind != CHANGED) {
            valid(!input.hasRemaining())
            context.ensureActive()
            return NativeFileEditResult(count, lines, null, kind == TOO_LARGE, null)
        }
        valid(replacementUnits <= maxUnits)
        val expectedUnits = textUnits.toLong() + count.toLong() * (replacementUnits.toLong() - oldUnits)
        valid(changedUnits.toLong() == expectedUnits && (changedUnits != 0 || hash == 0))
        val changed = if (changedUnits == 0) "" else {
            var pos = input.position()
            val chars = CharArray(changedUnits)
            for (at in 0 until changedUnits) {
                if ((at and 8191) == 0) context.ensureActive()
                val lo = bytes[pos].toInt() and 0xff
                val hi = bytes[pos + 1].toInt() and 0xff
                chars[at] = ((hi shl 8) or lo).toChar()
                pos += 2
            }
            input.position(pos)
            chars.concatToString()
        }
        valid(!input.hasRemaining())
        context.ensureActive()
        return NativeFileEditResult(
            count, lines, changed, false, "${changedUnits.toString(16)}-${hash.toUInt().toString(16)}",
            activityCounts,
        )
    }
}

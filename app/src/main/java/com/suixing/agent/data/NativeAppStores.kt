package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeAppStoresJni {
    external fun nativeDecodeViewport(
        bytes: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeViewportBatch(
        jsons: Array<String?>, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeViewport(
        strings: Array<String?>, ints: IntArray,
    ): ByteArray?

    external fun nativeReadTodosFile(
        pathUtf8: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeTodos(
        bytes: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeTodos(
        strings: Array<String?>, count: Int, pretty: Boolean,
    ): ByteArray?

    external fun nativeReadGoalFile(
        pathUtf8: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeGoal(
        bytes: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeGoal(
        strings: Array<String?>, ints: IntArray, longs: LongArray, pretty: Boolean,
    ): ByteArray?

    external fun nativeReadSchedulesFile(
        pathUtf8: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeSchedules(
        bytes: ByteArray, sink: NativeAppStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeSchedules(
        strings: Array<String?>, enabledFlags: IntArray, longs: LongArray, pretty: Boolean,
    ): ByteArray?
}

@Keep
internal class NativeAppStoresBufferSink<T>(private val decode: (ByteBuffer) -> T) {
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
 * Zero-DOM Safe Rust wire bridge for persistent JSON app stores:
 * - [ConversationViewports] (`ViewportBookmark`)
 * - [TodoStore] (`todos.json`)
 * - [GoalStore] (`goal.json`)
 * - [ScheduleStore] (`schedules.json`)
 *
 * Falls back cleanly to Kotlin `kotlinx.serialization` whenever the native library is unavailable
 * or any compatibility/parse/quarantine edge case arises.
 */
internal object NativeAppStores {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_MISSING = 5

    internal const val MAGIC_VIEWPORT = 0x31505653 // "SVP1"
    internal const val MAGIC_VIEWPORT_BATCH = 0x31425653 // "SVB1"
    internal const val MAGIC_TODOS = 0x31445453 // "STD1"
    internal const val MAGIC_GOAL = 0x314C4753 // "SGL1"
    internal const val MAGIC_SCHEDULES = 0x31435353 // "SSC1"

    internal const val BATCH_ENTRY_OK = 0
    internal const val BATCH_ENTRY_FALLBACK = 1

    // ViewportBookmark decode wire flags
    internal const val VP_BIT_ROW_KEY = 1 shl 0
    internal const val VP_BIT_MESSAGE_ID = 1 shl 1
    internal const val VP_BIT_RUN_ID = 1 shl 2
    internal const val VP_BIT_NEARBY = 1 shl 3
    internal const val VP_BIT_OFFSET = 1 shl 4
    internal const val VP_BIT_FOLLOW_LATEST_FALSE = 1 shl 5
    internal const val VP_BIT_SHOWN_TURNS = 1 shl 6
    internal const val VP_BIT_TOTAL_TURNS = 1 shl 7
    internal const val VP_BIT_WIDTH = 1 shl 8
    internal const val VP_BIT_FONT_SCALE = 1 shl 9
    internal const val VP_BIT_TOP_ANCHORED_TRUE = 1 shl 10
    private const val VP_ALL_BITS = (1 shl 11) - 1

    // ViewportBookmark encode input flags
    internal const val ENC_VP_FOLLOW_LATEST = 1 shl 0
    internal const val ENC_VP_TOP_ANCHORED = 1 shl 1
    internal const val ENC_VP_HAS_FONT_SCALE = 1 shl 2

    // TodoItem status wire codes
    internal const val TODO_STATUS_PENDING = 0
    internal const val TODO_STATUS_IN_PROGRESS = 1
    internal const val TODO_STATUS_COMPLETED = 2
    internal const val TODO_STATUS_CUSTOM = 3

    // Goal decode wire flags
    internal const val GOAL_BIT_TEXT = 1 shl 0
    internal const val GOAL_BIT_UPDATED_AT = 1 shl 1
    internal const val GOAL_BIT_ID = 1 shl 2
    internal const val GOAL_BIT_CHAT_ID = 1 shl 3
    internal const val GOAL_STATUS_SHIFT = 4
    internal const val GOAL_BIT_PROGRESS = 1 shl 6
    internal const val GOAL_BIT_DETAIL = 1 shl 7
    internal const val GOAL_BIT_REVISION = 1 shl 8
    internal const val GOAL_BIT_WAKE_AT = 1 shl 9
    private const val GOAL_ALL_BITS = (1 shl 10) - 1

    // Schedule decode wire flags
    internal const val SCH_BIT_AT_MILLIS = 1 shl 0
    internal const val SCH_BIT_EVERY_SECONDS = 1 shl 1
    internal const val SCH_BIT_TIME_OF_DAY = 1 shl 2
    internal const val SCH_BIT_NEXT_AT = 1 shl 3
    internal const val SCH_BIT_DISABLED = 1 shl 4
    internal const val SCH_BIT_MISSED_AT = 1 shl 5
    internal const val SCH_KIND_SHIFT = 6
    private const val SCH_ALL_BITS = (1 shl 8) - 1

    internal const val SCH_KIND_AT = 0
    internal const val SCH_KIND_EVERY = 1
    internal const val SCH_KIND_DAILY = 2
    internal const val SCH_KIND_CUSTOM = 3

    private const val MAX_PATH_BYTES = 4096
    private const val MAX_COLLECTION_ITEMS = 65_536
    private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576

    internal sealed interface ReadResult<out T> {
        class Loaded<T>(val value: T) : ReadResult<T>
        object Missing : ReadResult<Nothing>
        object Fallback : ReadResult<Nothing>
    }

    internal sealed interface DecodeResult<out T> {
        class Loaded<T>(val value: T) : DecodeResult<T>
        object Fallback : DecodeResult<Nothing>
    }

    internal class PackedViewportEncode(
        val strings: Array<String?>,
        val ints: IntArray,
    )

    internal class PackedGoalEncode(
        val strings: Array<String?>,
        val ints: IntArray,
        val longs: LongArray,
    )

    internal class PackedSchedulesEncode(
        val strings: Array<String?>,
        val enabledFlags: IntArray,
        val longs: LongArray,
    )

    // ─── 1. ConversationViewports ───────────────────────────────────────────

    fun decodeViewport(bytes: ByteArray): DecodeResult<ViewportBookmark> {
        if (!NativeCore.available) return DecodeResult.Fallback
        val sink = NativeAppStoresBufferSink(::decodeViewportBuffer)
        val status = try {
            NativeAppStoresJni.nativeDecodeViewport(bytes, sink)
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

    fun decodeViewportBatch(rawJsons: List<String>): Array<ViewportBookmark?>? {
        if (!NativeCore.available) return null
        val count = rawJsons.size
        if (count == 0) return emptyArray()
        if (count > MAX_COLLECTION_ITEMS) return null
        val array = Array<String?>(count) { rawJsons[it] }
        val sink = NativeAppStoresBufferSink { buf -> decodeViewportBatchBuffer(buf, count) }
        val status = try {
            NativeAppStoresJni.nativeDecodeViewportBatch(array, sink)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } catch (_: Exception) {
            return null
        }
        return if (status == STATUS_OK) sink.result else null
    }

    fun encodeViewportBytes(bookmark: ViewportBookmark): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packViewportEncode(bookmark) ?: return null
        return try {
            NativeAppStoresJni.nativeEncodeViewport(packed.strings, packed.ints)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun encodeViewport(bookmark: ViewportBookmark): String? =
        encodeViewportBytes(bookmark)?.let { String(it, Charsets.UTF_8) }

    // ─── 2. TodoStore ───────────────────────────────────────────────────────

    fun readTodos(file: File): ReadResult<List<TodoItem>> =
        readStoreFile(file, ::decodeTodosBuffer, NativeAppStoresJni::nativeReadTodosFile)

    fun decodeTodos(bytes: ByteArray): DecodeResult<List<TodoItem>> =
        decodeStoreBytes(bytes, ::decodeTodosBuffer, NativeAppStoresJni::nativeDecodeTodos)

    fun encodeTodos(items: List<TodoItem>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || items.size > MAX_COLLECTION_ITEMS) return null
        val strings = packTodosEncode(items)
        return try {
            NativeAppStoresJni.nativeEncodeTodos(strings, items.size, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 3. GoalStore ───────────────────────────────────────────────────────

    fun readGoal(file: File): ReadResult<Goal> =
        readStoreFile(file, ::decodeGoalBuffer, NativeAppStoresJni::nativeReadGoalFile)

    fun decodeGoal(bytes: ByteArray): DecodeResult<Goal> =
        decodeStoreBytes(bytes, ::decodeGoalBuffer, NativeAppStoresJni::nativeDecodeGoal)

    fun encodeGoal(goal: Goal, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packGoalEncode(goal)
        return try {
            NativeAppStoresJni.nativeEncodeGoal(packed.strings, packed.ints, packed.longs, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 4. ScheduleStore ───────────────────────────────────────────────────

    fun readSchedules(file: File): ReadResult<List<Schedule>> =
        readStoreFile(file, ::decodeSchedulesBuffer, NativeAppStoresJni::nativeReadSchedulesFile)

    fun decodeSchedules(bytes: ByteArray): DecodeResult<List<Schedule>> =
        decodeStoreBytes(bytes, ::decodeSchedulesBuffer, NativeAppStoresJni::nativeDecodeSchedules)

    fun encodeSchedules(items: List<Schedule>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || items.size > MAX_COLLECTION_ITEMS) return null
        val packed = packSchedulesEncode(items)
        return try {
            NativeAppStoresJni.nativeEncodeSchedules(
                packed.strings, packed.enabledFlags, packed.longs, pretty,
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── Shared Native Dispatch Helpers ─────────────────────────────────────

    private inline fun <T> readStoreFile(
        file: File,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeAppStoresBufferSink<T>) -> Int,
    ): ReadResult<T> {
        if (!NativeCore.available) return ReadResult.Fallback
        val pathUtf8 = file.path.toByteArray(Charsets.UTF_8)
        if (pathUtf8.isEmpty() || pathUtf8.size > MAX_PATH_BYTES) return ReadResult.Fallback
        val sink = NativeAppStoresBufferSink(decode)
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

    private inline fun <T> decodeStoreBytes(
        bytes: ByteArray,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeAppStoresBufferSink<T>) -> Int,
    ): DecodeResult<T> {
        if (!NativeCore.available) return DecodeResult.Fallback
        val sink = NativeAppStoresBufferSink(decode)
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

    // ─── Binary Wire Decoders (DirectByteBuffer / heap ByteBuffer) ──────────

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

    private fun readViewportRecord(input: ByteBuffer): ViewportBookmark {
        val flags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((flags and VP_ALL_BITS.inv()) == 0)
        val conversationId = readString(input)
        val rowKey = if ((flags and VP_BIT_ROW_KEY) != 0) readString(input) else null
        val messageId = if ((flags and VP_BIT_MESSAGE_ID) != 0) readString(input) else null
        val runId = if ((flags and VP_BIT_RUN_ID) != 0) readString(input) else null
        val nearbyMessageIds = if ((flags and VP_BIT_NEARBY) != 0) {
            val count = NativeJsonTree.integer(input)
            NativeJsonTree.valid(count in 1..MAX_COLLECTION_ITEMS && count.toLong() * 4L <= input.remaining())
            List(count) { readString(input) }
        } else {
            emptyList()
        }
        val offset = if ((flags and VP_BIT_OFFSET) != 0) NativeJsonTree.integer(input) else 0
        val followLatest = (flags and VP_BIT_FOLLOW_LATEST_FALSE) == 0
        val shownTurns = if ((flags and VP_BIT_SHOWN_TURNS) != 0) NativeJsonTree.integer(input) else 12
        val totalTurns = if ((flags and VP_BIT_TOTAL_TURNS) != 0) NativeJsonTree.integer(input) else 0
        val width = if ((flags and VP_BIT_WIDTH) != 0) NativeJsonTree.integer(input) else 0
        val fontScale = if ((flags and VP_BIT_FONT_SCALE) != 0) {
            Float.fromBits(NativeJsonTree.integer(input))
        } else {
            1f
        }
        val topAnchored = (flags and VP_BIT_TOP_ANCHORED_TRUE) != 0
        return ViewportBookmark(
            conversationId = conversationId,
            rowKey = rowKey,
            messageId = messageId,
            runId = runId,
            nearbyMessageIds = nearbyMessageIds,
            offset = offset,
            followLatest = followLatest,
            shownTurns = shownTurns,
            totalTurns = totalTurns,
            width = width,
            fontScale = fontScale,
            topAnchored = topAnchored,
        )
    }

    internal fun decodeViewportBuffer(input: ByteBuffer): ViewportBookmark {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_VIEWPORT)
        val bookmark = readViewportRecord(input)
        NativeJsonTree.valid(!input.hasRemaining())
        return bookmark
    }

    internal fun decodeViewportBatchBuffer(input: ByteBuffer, expectedCount: Int): Array<ViewportBookmark?> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_VIEWPORT_BATCH)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count == expectedCount && count in 0..MAX_COLLECTION_ITEMS)
        val out = arrayOfNulls<ViewportBookmark>(count)
        for (i in 0 until count) {
            when (readByte(input)) {
                BATCH_ENTRY_OK -> out[i] = readViewportRecord(input)
                BATCH_ENTRY_FALLBACK -> out[i] = null
                else -> NativeJsonTree.valid(false)
            }
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return out
    }

    internal fun decodeTodosBuffer(input: ByteBuffer): List<TodoItem> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_TODOS)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 9L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyList()
        }
        val list = ArrayList<TodoItem>(count)
        repeat(count) {
            val statusCode = readByte(input)
            val id = readString(input)
            val subject = readString(input)
            val status = when (statusCode) {
                TODO_STATUS_PENDING -> TODO_PENDING
                TODO_STATUS_IN_PROGRESS -> TODO_IN_PROGRESS
                TODO_STATUS_COMPLETED -> TODO_COMPLETED
                TODO_STATUS_CUSTOM -> readString(input)
                else -> {
                    NativeJsonTree.valid(false)
                    TODO_PENDING
                }
            }
            list.add(TodoItem(id = id, subject = subject, status = status))
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    internal fun decodeGoalBuffer(input: ByteBuffer): Goal {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_GOAL)
        val flags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((flags and GOAL_ALL_BITS.inv()) == 0)
        val status = when ((flags ushr GOAL_STATUS_SHIFT) and 0x3) {
            0 -> GoalStatus.ACTIVE
            1 -> GoalStatus.PAUSED
            2 -> GoalStatus.BLOCKED
            3 -> GoalStatus.COMPLETED
            else -> GoalStatus.PAUSED
        }
        val text = if ((flags and GOAL_BIT_TEXT) != 0) readString(input) else ""
        val updatedAt = if ((flags and GOAL_BIT_UPDATED_AT) != 0) readLong(input) else 0L
        val id = if ((flags and GOAL_BIT_ID) != 0) readString(input) else ""
        val chatId = if ((flags and GOAL_BIT_CHAT_ID) != 0) readString(input) else ""
        val progress = if ((flags and GOAL_BIT_PROGRESS) != 0) readString(input) else ""
        val detail = if ((flags and GOAL_BIT_DETAIL) != 0) readString(input) else ""
        val revision = if ((flags and GOAL_BIT_REVISION) != 0) NativeJsonTree.integer(input) else 0
        val wakeAt = if ((flags and GOAL_BIT_WAKE_AT) != 0) readLong(input) else 0L
        NativeJsonTree.valid(!input.hasRemaining())
        return Goal(
            text = text,
            updatedAt = updatedAt,
            id = id,
            chatId = chatId,
            status = status,
            progress = progress,
            detail = detail,
            revision = revision,
            wakeAt = wakeAt,
        )
    }

    internal fun decodeSchedulesBuffer(input: ByteBuffer): List<Schedule> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SCHEDULES)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 16L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyList()
        }
        val list = ArrayList<Schedule>(count)
        repeat(count) {
            val flags = NativeJsonTree.integer(input)
            NativeJsonTree.valid((flags and SCH_ALL_BITS.inv()) == 0)
            val id = readString(input)
            val title = readString(input)
            val prompt = readString(input)
            val kind = when ((flags ushr SCH_KIND_SHIFT) and 0x3) {
                SCH_KIND_AT -> SCHEDULE_AT
                SCH_KIND_EVERY -> SCHEDULE_EVERY
                SCH_KIND_DAILY -> SCHEDULE_DAILY
                SCH_KIND_CUSTOM -> readString(input)
                else -> {
                    NativeJsonTree.valid(false)
                    SCHEDULE_AT
                }
            }
            val atMillis = if ((flags and SCH_BIT_AT_MILLIS) != 0) readLong(input) else 0L
            val everySeconds = if ((flags and SCH_BIT_EVERY_SECONDS) != 0) readLong(input) else 0L
            val timeOfDay = if ((flags and SCH_BIT_TIME_OF_DAY) != 0) readString(input) else ""
            val nextAt = if ((flags and SCH_BIT_NEXT_AT) != 0) readLong(input) else 0L
            val enabled = (flags and SCH_BIT_DISABLED) == 0
            val missedAt = if ((flags and SCH_BIT_MISSED_AT) != 0) readLong(input) else 0L
            list.add(
                Schedule(
                    id = id,
                    title = title,
                    prompt = prompt,
                    kind = kind,
                    atMillis = atMillis,
                    everySeconds = everySeconds,
                    timeOfDay = timeOfDay,
                    nextAt = nextAt,
                    enabled = enabled,
                    missedAt = missedAt,
                ),
            )
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    // ─── Flat Primitive + String Array Packers ──────────────────────────────

    internal fun packViewportEncode(bookmark: ViewportBookmark): PackedViewportEncode? {
        if (!bookmark.fontScale.isFinite()) return null
        val nearby = bookmark.nearbyMessageIds
        if (nearby.size > MAX_COLLECTION_ITEMS) return null
        val hasFontScale = bookmark.fontScale != 1f
        var flags = 0
        if (bookmark.followLatest) flags = flags or ENC_VP_FOLLOW_LATEST
        if (bookmark.topAnchored) flags = flags or ENC_VP_TOP_ANCHORED
        if (hasFontScale) flags = flags or ENC_VP_HAS_FONT_SCALE

        val strings = arrayOfNulls<String>(5 + nearby.size)
        strings[0] = bookmark.conversationId
        strings[1] = bookmark.rowKey
        strings[2] = bookmark.messageId
        strings[3] = bookmark.runId
        strings[4] = if (hasFontScale) bookmark.fontScale.toString() else null
        for (i in nearby.indices) {
            strings[5 + i] = nearby[i]
        }
        val ints = intArrayOf(
            flags,
            bookmark.offset,
            bookmark.shownTurns,
            bookmark.totalTurns,
            bookmark.width,
            nearby.size,
        )
        return PackedViewportEncode(strings = strings, ints = ints)
    }

    internal fun packTodosEncode(items: List<TodoItem>): Array<String?> {
        val strings = arrayOfNulls<String>(items.size * 3)
        var s = 0
        for (item in items) {
            strings[s++] = item.id
            strings[s++] = item.subject
            strings[s++] = item.status
        }
        return strings
    }

    internal fun packGoalEncode(goal: Goal): PackedGoalEncode {
        val statusCode = when (goal.status) {
            GoalStatus.ACTIVE -> 0
            GoalStatus.PAUSED -> 1
            GoalStatus.BLOCKED -> 2
            GoalStatus.COMPLETED -> 3
        }
        return PackedGoalEncode(
            strings = arrayOf(goal.text, goal.id, goal.chatId, goal.progress, goal.detail),
            ints = intArrayOf(statusCode, goal.revision),
            longs = longArrayOf(goal.updatedAt, goal.wakeAt),
        )
    }

    internal fun packSchedulesEncode(items: List<Schedule>): PackedSchedulesEncode {
        val count = items.size
        val strings = arrayOfNulls<String>(count * 5)
        val enabledFlags = IntArray(count)
        val longs = LongArray(count * 4)
        var s = 0
        var l = 0
        for (i in 0 until count) {
            val item = items[i]
            enabledFlags[i] = if (item.enabled) 1 else 0
            strings[s++] = item.id
            strings[s++] = item.title
            strings[s++] = item.prompt
            strings[s++] = item.kind
            strings[s++] = item.timeOfDay
            longs[l++] = item.atMillis
            longs[l++] = item.everySeconds
            longs[l++] = item.nextAt
            longs[l++] = item.missedAt
        }
        return PackedSchedulesEncode(strings = strings, enabledFlags = enabledFlags, longs = longs)
    }
}

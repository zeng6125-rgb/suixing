package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId

internal object NativeUsageAggregationJni {
    /** Metadata only. Null means a complete operation must use its original Kotlin fold. */
    external fun nativeAggregate(request: ByteArray): ByteArray?
}

internal data class UsageMergeResult(
    val days: Map<String, TokenTally>,
    val models: Map<String, TokenTally>,
    val dailyModels: Map<String, Map<String, UsageBucket>>,
    val newest: Long,
)

/**
 * Bounded pure aggregation. Strings cross as exact UTF-16 keys; transcript bodies and images
 * never enter this protocol. Kotlin retains calendar dates, generations, watermarks and commits.
 */
internal object NativeUsageAggregation {
    private const val MAGIC = 0x31415855
    private const val MERGE = 1
    private const val SNAPSHOT = 2
    private const val WINDOW = 3
    private const val TOTALS = 4
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_ROWS = 262_144
    private const val MAX_KEYS = 65_536

    fun merge(
        previous: ChatUsage, messages: Sequence<UsageProjectedMessage>, zone: ZoneId,
    ): UsageMergeResult? = attempt(MERGE, { request ->
        request.integer(request.key(UNKNOWN_MODEL_LABEL))
        request.long(previous.scannedUpTo)
        request.tallyMap(previous.days)
        request.tallyMap(previous.models)
        request.dailyModels(previous.dailyModels)
        val rows = ByteSink(512)
        var count = 0
        for (message in messages) {
            request.charge(1)
            if (++count > MAX_ROWS || rows.size.toLong() + 32L > MAX_BYTES) throw MetadataLimit()
            rows.writeIntLe(request.key(dayKey(message.timestamp, zone)))
            rows.writeIntLe(request.key(message.model))
            rows.writeLongLe(message.timestamp)
            rows.writeIntLe(message.promptTokens)
            rows.writeIntLe(message.completionTokens)
            rows.writeIntLe(message.reasoningTokens)
            rows.writeIntLe(message.cachedTokens)
        }
        request.integer(count)
        request.append(rows)
    }) { response ->
        UsageMergeResult(response.tallyMap(), response.tallyMap(), response.dailyModels(), response.long())
    }

    fun aggregate(chats: Collection<ChatUsage>): UsageAggregate? = attempt(SNAPSHOT, estimateAggregateBody(chats), { request ->
        request.count(chats.size)
        for (chat in chats) {
            request.integer(if (chat.deletedAt > 0L) 1 else 0)
            // Old caches may contain independent maps; do not reconstruct them from dailyModels.
            request.tallyMap(chat.days)
            request.tallyMap(chat.models)
            request.dailyModels(chat.dailyModels)
        }
    }) { response ->
        UsageAggregate(response.tallyMap(), response.tallyMap(), response.tally(),
            response.bucket(), response.bucket())
    }

    fun window(chats: Collection<ChatUsage>, dates: List<String>): UsageWindow? =
        attempt(WINDOW, estimateWindowBody(chats, dates.size), { request ->
            request.count(dates.size)
            for (i in 0 until dates.size) request.integer(request.key(dates[i]))
            request.count(chats.size)
            for (chat in chats) request.dailyModels(chat.dailyModels)
        }) { response ->
            response.window(dates)
        }

    /** All roles participate in ordered run grouping, exactly as ChatStore's original fold. */
    fun foldTotals(messages: List<StoredMessage>, initial: ChatTotals): ChatTotals? =
        attempt(TOTALS, estimateTotalsBody(messages.size), { request ->
            request.totals(initial)
            request.count(messages.size)
            for (message in messages) {
                request.integer(request.key(message.role))
                request.integer(if (message.steer) 1 else 0)
                request.integer(request.key(message.runId.orEmpty()))
                request.integer(message.promptTokens)
                request.integer(message.completionTokens)
                request.integer(message.cachedTokens)
                request.long(message.elapsedMs)
                request.long(message.firstTokenMs)
                request.integer(if (message.runElapsedMs != null) 1 else 0)
                request.long(message.runElapsedMs ?: 0L)
            }
        }, Response::totals)

    private fun estimateAggregateBody(chats: Collection<ChatUsage>): Int {
        var total = 4L + chats.size.toLong() * 16L
        for (chat in chats) {
            total += chat.days.size.toLong() * 36L
            total += chat.models.size.toLong() * 36L
            total += chat.dailyModels.size.toLong() * 8L
            for (models in chat.dailyModels.values) {
                total += models.size.toLong() * 52L
            }
            if (total >= MAX_BYTES) return MAX_BYTES
        }
        return total.coerceAtLeast(256L).toInt()
    }

    private fun estimateWindowBody(chats: Collection<ChatUsage>, dateCount: Int): Int {
        var total = 8L + dateCount.toLong() * 4L + chats.size.toLong() * 4L
        for (chat in chats) {
            total += chat.dailyModels.size.toLong() * 8L
            for (models in chat.dailyModels.values) {
                total += models.size.toLong() * 52L
            }
            if (total >= MAX_BYTES) return MAX_BYTES
        }
        return total.coerceAtLeast(256L).toInt()
    }

    private fun estimateTotalsBody(messageCount: Int): Int =
        (104L + messageCount.toLong() * 52L).coerceIn(256L, MAX_BYTES.toLong()).toInt()

    private inline fun <T> attempt(
        operation: Int, initialBodyBytes: Int = 512, write: (Request) -> Unit, decode: (Response) -> T,
    ): T? {
        if (!NativeCore.available) return null
        val request = Request(operation, initialBodyBytes)
        val bytes = try {
            write(request)
            request.finish()
        } catch (_: MetadataLimit) {
            return null
        }
        val result = try {
            NativeUsageAggregationJni.nativeAggregate(bytes)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        val response = Response(result, operation, request.keys)
        return decode(response).also { response.done() }
    }

    private inline fun <T> attempt(
        operation: Int, write: (Request) -> Unit, decode: (Response) -> T,
    ): T? = attempt(operation, 512, write, decode)

    private class MetadataLimit : RuntimeException()

    private class ByteSink(initialCapacity: Int) {
        private var chunks: ArrayList<ByteArray>? = null
        private var current = ByteArray(initialCapacity.coerceAtLeast(256))
        private var pos = 0
        private var previousBytes = 0

        val size: Int get() = previousBytes + pos

        private fun roll(need: Int) {
            val list = chunks ?: ArrayList<ByteArray>(4).also { chunks = it }
            list.add(if (pos == current.size) current else current.copyOf(pos))
            previousBytes += pos
            current = ByteArray(maxOf(need, (current.size shl 2).coerceIn(1024, 1 shl 20)))
            pos = 0
        }

        fun writeIntLe(value: Int) {
            if (pos + 4 > current.size) roll(4)
            writeLe32(current, pos, value)
            pos += 4
        }

        fun writeLongLe(value: Long) {
            if (pos + 8 > current.size) roll(8)
            writeLe64(current, pos, value)
            pos += 8
        }

        fun append(other: ByteSink) {
            val otherChunks = other.chunks
            if (otherChunks != null) {
                for (i in 0 until otherChunks.size) {
                    appendArray(otherChunks[i], otherChunks[i].size)
                }
            }
            if (other.pos > 0) appendArray(other.current, other.pos)
        }

        private fun appendArray(src: ByteArray, len: Int) {
            var srcOff = 0
            var remaining = len
            while (remaining > 0) {
                val space = current.size - pos
                if (space == 0) {
                    roll(remaining)
                    continue
                }
                val chunk = minOf(remaining, space)
                System.arraycopy(src, srcOff, current, pos, chunk)
                pos += chunk
                srcOff += chunk
                remaining -= chunk
            }
        }

        fun copyTo(dest: ByteArray, destOffset: Int) {
            var offset = destOffset
            val list = chunks
            if (list != null) {
                for (i in 0 until list.size) {
                    val chunk = list[i]
                    System.arraycopy(chunk, 0, dest, offset, chunk.size)
                    offset += chunk.size
                }
            }
            if (pos > 0) System.arraycopy(current, 0, dest, offset, pos)
        }
    }

    private class Request(private val operation: Int, initialBodyBytes: Int) {
        private val body = ByteSink(initialBodyBytes)
        val keys = ArrayList<String>()
        private var tableKeys = arrayOfNulls<String>(32)
        private var tableVals = IntArray(32)
        private var threshold = 16
        private var keyBytes = 0L
        private var rows = 0

        fun key(value: String): Int {
            var mask = tableKeys.size - 1
            val h = value.hashCode()
            var slot = (h xor (h ushr 16)) and mask
            while (true) {
                val existing = tableKeys[slot]
                if (existing == null) break
                if (existing == value) return tableVals[slot]
                slot = (slot + 1) and mask
            }
            val added = 4L + value.length * 2L
            if (keys.size >= MAX_KEYS || keyBytes + added > MAX_BYTES) throw MetadataLimit()
            keyBytes += added
            val index = keys.size
            keys.add(value)
            if (keys.size > threshold) {
                rehashKeys()
                mask = tableKeys.size - 1
                slot = (h xor (h ushr 16)) and mask
                while (tableKeys[slot] != null) slot = (slot + 1) and mask
            }
            tableKeys[slot] = value
            tableVals[slot] = index
            return index
        }

        private fun rehashKeys() {
            val nextSize = tableKeys.size shl 1
            val nextKeys = arrayOfNulls<String>(nextSize)
            val nextVals = IntArray(nextSize)
            val mask = nextSize - 1
            for (i in 0 until tableKeys.size) {
                val k = tableKeys[i] ?: continue
                val h = k.hashCode()
                var slot = (h xor (h ushr 16)) and mask
                while (nextKeys[slot] != null) slot = (slot + 1) and mask
                nextKeys[slot] = k
                nextVals[slot] = tableVals[i]
            }
            tableKeys = nextKeys
            tableVals = nextVals
            threshold = nextSize ushr 1
        }

        fun charge(count: Int) {
            if (count < 0 || rows.toLong() + count > MAX_ROWS) throw MetadataLimit()
            rows += count
        }

        fun count(count: Int) { charge(count); integer(count) }
        private fun space(count: Long) {
            if (body.size.toLong() + count + keyBytes + 12L > MAX_BYTES) throw MetadataLimit()
        }
        fun integer(value: Int) { space(4); body.writeIntLe(value) }
        fun long(value: Long) { space(8); body.writeLongLe(value) }
        fun append(other: ByteSink) { space(other.size.toLong()); body.append(other) }
        fun tally(value: TokenTally) {
            space(32)
            body.writeLongLe(value.prompt)
            body.writeLongLe(value.completion)
            body.writeLongLe(value.reasoning)
            body.writeLongLe(value.cached)
        }
        fun bucket(value: UsageBucket) {
            space(48)
            body.writeLongLe(value.tokens.prompt)
            body.writeLongLe(value.tokens.completion)
            body.writeLongLe(value.tokens.reasoning)
            body.writeLongLe(value.tokens.cached)
            body.writeLongLe(value.reported)
            body.writeLongLe(value.unreported)
        }
        fun tallyMap(values: Map<String, TokenTally>) {
            count(values.size)
            for ((name, value) in values) { integer(key(name)); tally(value) }
        }
        fun dailyModels(values: Map<String, Map<String, UsageBucket>>) {
            count(values.size)
            for ((date, models) in values) {
                integer(key(date))
                count(models.size)
                for ((model, value) in models) { integer(key(model)); bucket(value) }
            }
        }
        fun totals(value: ChatTotals) {
            integer(value.turns); integer(value.steps)
            integer(value.promptTokens); integer(value.completionTokens); integer(value.cachedTokens)
            integer(value.contextTokens)
            long(value.elapsedMs); long(value.firstTokenMs); long(value.longestTurnTokens)
            long(value.trailingRunPromptTokens); long(value.trailingRunCompletionTokens)
            integer(key(value.trailingRunId.orEmpty()))
            integer(if (value.wallElapsedMs != null) 1 else 0)
            long(value.wallElapsedMs ?: 0L)
            long(value.trailingRunRequestMs)
            integer(if (value.trailingRunWallMs != null) 1 else 0)
            long(value.trailingRunWallMs ?: 0L)
        }
        fun finish(): ByteArray {
            space(0)
            val headerSize = 12 + keyBytes.toInt()
            val out = ByteArray(headerSize + body.size)
            writeLe32(out, 0, MAGIC)
            writeLe32(out, 4, operation)
            writeLe32(out, 8, keys.size)
            var offset = 12
            for (i in 0 until keys.size) {
                val key = keys[i]
                val len = key.length
                writeLe32(out, offset, len)
                offset += 4
                for (j in 0 until len) {
                    val unit = key[j].code
                    out[offset++] = unit.toByte()
                    out[offset++] = (unit ushr 8).toByte()
                }
            }
            body.copyTo(out, offset)
            return out
        }
    }

    private fun writeLe32(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = value.toByte()
        dest[offset + 1] = (value ushr 8).toByte()
        dest[offset + 2] = (value ushr 16).toByte()
        dest[offset + 3] = (value ushr 24).toByte()
    }

    private fun writeLe64(dest: ByteArray, offset: Int, value: Long) {
        dest[offset] = value.toByte()
        dest[offset + 1] = (value ushr 8).toByte()
        dest[offset + 2] = (value ushr 16).toByte()
        dest[offset + 3] = (value ushr 24).toByte()
        dest[offset + 4] = (value ushr 32).toByte()
        dest[offset + 5] = (value ushr 40).toByte()
        dest[offset + 6] = (value ushr 48).toByte()
        dest[offset + 7] = (value ushr 56).toByte()
    }

    private class Response(bytes: ByteArray, operation: Int, private val keys: List<String>) {
        private val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private var rows = 0
        init {
            valid(bytes.size in 8..MAX_BYTES)
            valid(integer() == MAGIC && integer() == operation)
        }
        fun valid(condition: Boolean) {
            if (!condition) throw IOException("原生用量聚合响应无效")
        }
        fun integer(): Int { valid(input.remaining() >= 4); return input.int }
        fun long(): Long { valid(input.remaining() >= 8); return input.long }
        fun key(): String {
            val index = integer()
            valid(index in keys.indices)
            return keys[index]
        }
        fun count(minBytes: Int): Int {
            val count = integer()
            valid(count >= 0 && rows.toLong() + count <= MAX_ROWS)
            if (minBytes > 0) valid(count <= input.remaining() / minBytes)
            rows += count
            return count
        }
        fun tally(): TokenTally = TokenTally(long(), long(), long(), long())
        fun bucket(): UsageBucket = UsageBucket(tally(), long(), long())
        fun window(dates: List<String>): UsageWindow {
            val dayCount = count(52)
            valid(dayCount == dates.size)
            val days = List(dayCount) { index ->
                val date = key()
                valid(date == dates[index])
                val value = bucket()
                DayUsage(date, value.tokens, value.reported, value.unreported)
            }
            val seen = HashSet<String>()
            val models = List(count(52)) {
                val model = key()
                valid(seen.add(model))
                val value = bucket()
                ModelUsage(model, value.tokens, value.reported, value.unreported)
            }
            return UsageWindow(days, models, bucket())
        }
        fun tallyMap(): Map<String, TokenTally> {
            val values = LinkedHashMap<String, TokenTally>()
            repeat(count(36)) {
                val key = key()
                valid(!values.containsKey(key))
                values[key] = tally()
            }
            return values
        }
        fun dailyModels(): Map<String, Map<String, UsageBucket>> {
            val values = LinkedHashMap<String, Map<String, UsageBucket>>()
            repeat(count(8)) {
                val date = key()
                valid(!values.containsKey(date))
                val models = LinkedHashMap<String, UsageBucket>()
                repeat(count(52)) {
                    val model = key()
                    valid(!models.containsKey(model))
                    models[model] = bucket()
                }
                values[date] = models
            }
            return values
        }
        fun totals(): ChatTotals {
            val turns = integer()
            val steps = integer()
            val prompt = integer()
            val completion = integer()
            val cached = integer()
            val context = integer()
            val elapsed = long()
            val firstToken = long()
            val longest = long()
            val trailingPrompt = long()
            val trailingCompletion = long()
            val trailingRunId = key()
            val wallElapsed = long()
            val trailingRunRequestMs = long()
            val hasTrailingRunWall = when (integer()) {
                0 -> false
                1 -> true
                else -> throw IOException("原生用量聚合响应无效")
            }
            val rawTrailingRunWall = long()
            val trailingRunWallMs = if (hasTrailingRunWall) rawTrailingRunWall else null
            return ChatTotals(
                turns, steps, prompt, completion, cached, elapsed, firstToken, context,
                longest, trailingRunId, trailingPrompt, trailingCompletion,
                wallElapsedMs = wallElapsed,
                trailingRunRequestMs = trailingRunRequestMs,
                trailingRunWallMs = trailingRunWallMs,
            )
        }
        fun done() { valid(!input.hasRemaining()) }
    }
}

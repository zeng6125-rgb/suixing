package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeUsageCacheJni {
    external fun nativeReadSnapshotFile(
        pathUtf8: ByteArray, expectedSchemaVersion: Int, sink: NativeUsageCacheBufferSink<*>,
    ): Int

    external fun nativeDecodeSnapshot(
        bytes: ByteArray, expectedSchemaVersion: Int, sink: NativeUsageCacheBufferSink<*>,
    ): Int

    external fun nativeEncodeSnapshot(
        strings: Array<String?>, ints: IntArray, longs: LongArray, pretty: Boolean,
    ): ByteArray?

    external fun nativeScanDeletedDir(
        dirUtf8: ByteArray, sink: NativeUsageCacheBufferSink<*>,
    ): Int

    external fun nativeEncodeDeletedUsage(
        strings: Array<String?>, ints: IntArray, longs: LongArray, outFileName: ByteArray,
    ): ByteArray?
}

@Keep
internal class NativeUsageCacheBufferSink<T>(private val decode: (ByteBuffer) -> T) {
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
 * Zero-DOM Rust wire bridge for `usage.json` (`UsageSnapshot`) and `deleted-usage/` JSON records
 * (`DeletedUsageStore`). Falls back cleanly to Kotlin `kotlinx.serialization` whenever the
 * native library is unavailable or compatibility cases (surrogate escapes, duplicate keys,
 * invalid UTF-8, oversized caches) arise.
 */
internal object NativeUsageCache {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_SCHEMA_MISMATCH = 5
    internal const val STATUS_MISSING = 6
    internal const val STATUS_INVALID = 7

    internal const val MAGIC_SNAPSHOT = 0x31535553 // "SUS1"
    internal const val MAGIC_DELETED_SCAN = 0x31445553 // "SUD1"

    internal const val CU_BIT_DAYS = 1 shl 0
    internal const val CU_BIT_MODELS = 1 shl 1
    internal const val CU_BIT_SCANNED = 1 shl 2
    internal const val CU_BIT_SCANNED_UP_TO = 1 shl 3
    internal const val CU_BIT_SCANNED_BYTES = 1 shl 4
    internal const val CU_BIT_SCANNED_GEN = 1 shl 5
    internal const val CU_BIT_DAILY_MODELS = 1 shl 6
    internal const val CU_BIT_SOURCE_STAMP = 1 shl 7
    internal const val CU_BIT_DELETED_AT = 1 shl 8
    private const val CU_ALL_BITS = (1 shl 9) - 1

    private const val MAX_PATH_BYTES = 4096
    private const val MAX_MAP_ENTRIES = 262_144
    private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576
    internal const val DELETED_FILENAME_LEN = 69

    internal sealed interface SnapshotResult {
        class Loaded(val snapshot: UsageSnapshot) : SnapshotResult
        object Empty : SnapshotResult
        object Fallback : SnapshotResult
    }

    internal sealed interface DeletedScanOutcome {
        class Loaded(val entries: LinkedHashMap<String, ChatUsage>, val corruptCount: Int) : DeletedScanOutcome
        object Missing : DeletedScanOutcome
        object Fallback : DeletedScanOutcome
    }

    internal data class DeletedScanResult(
        val entries: LinkedHashMap<String, ChatUsage>,
        val corruptCount: Int,
    )

    internal class PackedEncodeRequest(
        val strings: Array<String?>,
        val ints: IntArray,
        val longs: LongArray,
    )

    internal class EncodedDeletedUsage(
        val fileName: String,
        val jsonBytes: ByteArray,
    )

    fun readSnapshot(file: File, expectedSchemaVersion: Int): SnapshotResult {
        if (!NativeCore.available) return SnapshotResult.Fallback
        val pathUtf8 = file.path.toByteArray(Charsets.UTF_8)
        if (pathUtf8.isEmpty() || pathUtf8.size > MAX_PATH_BYTES) return SnapshotResult.Fallback
        val sink = NativeUsageCacheBufferSink(::decodeSnapshotBuffer)
        val status = try {
            NativeUsageCacheJni.nativeReadSnapshotFile(pathUtf8, expectedSchemaVersion, sink)
        } catch (_: UnsatisfiedLinkError) {
            return SnapshotResult.Fallback
        } catch (_: Exception) {
            return SnapshotResult.Fallback
        }
        return mapSnapshotStatus(status, sink.result)
    }

    fun decodeSnapshot(bytes: ByteArray, expectedSchemaVersion: Int): SnapshotResult {
        if (!NativeCore.available) return SnapshotResult.Fallback
        val sink = NativeUsageCacheBufferSink(::decodeSnapshotBuffer)
        val status = try {
            NativeUsageCacheJni.nativeDecodeSnapshot(bytes, expectedSchemaVersion, sink)
        } catch (_: UnsatisfiedLinkError) {
            return SnapshotResult.Fallback
        } catch (_: Exception) {
            return SnapshotResult.Fallback
        }
        return mapSnapshotStatus(status, sink.result)
    }

    private fun mapSnapshotStatus(status: Int, loaded: UsageSnapshot?): SnapshotResult = when (status) {
        STATUS_OK -> if (loaded != null) SnapshotResult.Loaded(loaded) else SnapshotResult.Fallback
        STATUS_SCHEMA_MISMATCH, STATUS_MISSING, STATUS_INVALID -> SnapshotResult.Empty
        else -> SnapshotResult.Fallback
    }

    fun encodeSnapshot(snapshot: UsageSnapshot, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available) return null
        val packed = packSnapshotEncode(snapshot)
        return try {
            NativeUsageCacheJni.nativeEncodeSnapshot(packed.strings, packed.ints, packed.longs, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun scanDeletedDir(directory: File): DeletedScanOutcome {
        if (!NativeCore.available) return DeletedScanOutcome.Fallback
        val dirUtf8 = directory.path.toByteArray(Charsets.UTF_8)
        if (dirUtf8.isEmpty() || dirUtf8.size > MAX_PATH_BYTES) return DeletedScanOutcome.Fallback
        val sink = NativeUsageCacheBufferSink(::decodeDeletedScanBuffer)
        val status = try {
            NativeUsageCacheJni.nativeScanDeletedDir(dirUtf8, sink)
        } catch (_: UnsatisfiedLinkError) {
            return DeletedScanOutcome.Fallback
        } catch (_: Exception) {
            return DeletedScanOutcome.Fallback
        }
        return when (status) {
            STATUS_OK -> sink.result?.let { DeletedScanOutcome.Loaded(it.entries, it.corruptCount) }
                ?: DeletedScanOutcome.Fallback
            STATUS_MISSING -> DeletedScanOutcome.Missing
            else -> DeletedScanOutcome.Fallback
        }
    }

    fun encodeDeletedUsage(id: String, usage: ChatUsage, zoneId: String): EncodedDeletedUsage? {
        if (!NativeCore.available) return null
        val packed = packDeletedEncode(id, usage, zoneId)
        val nameBytes = ByteArray(DELETED_FILENAME_LEN)
        val jsonBytes = try {
            NativeUsageCacheJni.nativeEncodeDeletedUsage(
                packed.strings, packed.ints, packed.longs, nameBytes,
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        } ?: return null
        return EncodedDeletedUsage(String(nameBytes, Charsets.US_ASCII), jsonBytes)
    }

    // ─── Binary Wire Decoders (DirectByteBuffer / heap ByteBuffer) ──────────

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

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
    }

    private fun readStringPool(input: ByteBuffer): Array<String> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_MAP_ENTRIES)
        return Array(count) { readString(input) }
    }

    private fun readPoolString(input: ByteBuffer, pool: Array<String>): String {
        val idx = NativeJsonTree.integer(input)
        NativeJsonTree.valid(idx in pool.indices)
        return pool[idx]
    }

    private fun readTally(input: ByteBuffer): TokenTally {
        NativeJsonTree.valid(input.remaining() >= 32)
        return TokenTally(
            prompt = input.long,
            completion = input.long,
            reasoning = input.long,
            cached = input.long,
        )
    }

    private fun readBucket(input: ByteBuffer): UsageBucket {
        NativeJsonTree.valid(input.remaining() >= 48)
        val tokens = TokenTally(
            prompt = input.long,
            completion = input.long,
            reasoning = input.long,
            cached = input.long,
        )
        val reported = input.long
        val unreported = input.long
        return UsageBucket(tokens = tokens, reported = reported, unreported = unreported)
    }

    private fun mapCapacity(size: Int): Int =
        if (size < 3) size + 1 else (size + size / 3 + 1).coerceAtLeast(size)

    private fun readTallyMap(input: ByteBuffer, pool: Array<String>): Map<String, TokenTally> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_MAP_ENTRIES && count.toLong() * 36L <= input.remaining())
        if (count == 0) return emptyMap()
        val map = LinkedHashMap<String, TokenTally>(mapCapacity(count))
        repeat(count) {
            val key = readPoolString(input, pool)
            NativeJsonTree.valid(!map.containsKey(key))
            map[key] = readTally(input)
        }
        return map
    }

    private fun readDailyModels(input: ByteBuffer, pool: Array<String>): Map<String, Map<String, UsageBucket>> {
        val dayCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(dayCount in 0..MAX_MAP_ENTRIES && dayCount.toLong() * 8L <= input.remaining())
        if (dayCount == 0) return emptyMap()
        val days = LinkedHashMap<String, Map<String, UsageBucket>>(mapCapacity(dayCount))
        repeat(dayCount) {
            val date = readPoolString(input, pool)
            NativeJsonTree.valid(!days.containsKey(date))
            val modelCount = NativeJsonTree.integer(input)
            NativeJsonTree.valid(modelCount in 0..MAX_MAP_ENTRIES && modelCount.toLong() * 52L <= input.remaining())
            if (modelCount == 0) {
                days[date] = emptyMap()
            } else {
                val models = LinkedHashMap<String, UsageBucket>(mapCapacity(modelCount))
                repeat(modelCount) {
                    val model = readPoolString(input, pool)
                    NativeJsonTree.valid(!models.containsKey(model))
                    models[model] = readBucket(input)
                }
                days[date] = models
            }
        }
        return days
    }

    private fun readChatUsage(input: ByteBuffer, pool: Array<String>): ChatUsage {
        val flags = NativeJsonTree.integer(input)
        NativeJsonTree.valid((flags and CU_ALL_BITS.inv()) == 0)
        val days = if ((flags and CU_BIT_DAYS) != 0) readTallyMap(input, pool) else emptyMap()
        val models = if ((flags and CU_BIT_MODELS) != 0) readTallyMap(input, pool) else emptyMap()
        val scanned = if ((flags and CU_BIT_SCANNED) != 0) NativeJsonTree.integer(input) else 0
        val scannedUpTo = if ((flags and CU_BIT_SCANNED_UP_TO) != 0) readLong(input) else 0L
        val scannedBytes = if ((flags and CU_BIT_SCANNED_BYTES) != 0) readLong(input) else 0L
        val scannedGen = if ((flags and CU_BIT_SCANNED_GEN) != 0) NativeJsonTree.integer(input) else -1
        val dailyModels = if ((flags and CU_BIT_DAILY_MODELS) != 0) readDailyModels(input, pool) else emptyMap()
        val sourceStamp = if ((flags and CU_BIT_SOURCE_STAMP) != 0) readPoolString(input, pool) else ""
        val deletedAt = if ((flags and CU_BIT_DELETED_AT) != 0) readLong(input) else 0L
        return ChatUsage(
            days = days,
            models = models,
            scanned = scanned,
            scannedUpTo = scannedUpTo,
            scannedBytes = scannedBytes,
            scannedGen = scannedGen,
            dailyModels = dailyModels,
            sourceStamp = sourceStamp,
            deletedAt = deletedAt,
        )
    }

    internal fun decodeSnapshotBuffer(input: ByteBuffer): UsageSnapshot {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SNAPSHOT)
        val pool = readStringPool(input)
        val schemaVersion = NativeJsonTree.integer(input)
        val zoneId = readPoolString(input, pool)
        val chatCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(chatCount in 0..MAX_MAP_ENTRIES && chatCount.toLong() * 8L <= input.remaining())
        val chats: Map<String, ChatUsage> = if (chatCount == 0) {
            emptyMap()
        } else {
            val map = LinkedHashMap<String, ChatUsage>(mapCapacity(chatCount))
            repeat(chatCount) {
                val chatId = readPoolString(input, pool)
                NativeJsonTree.valid(!map.containsKey(chatId))
                map[chatId] = readChatUsage(input, pool)
            }
            map
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return UsageSnapshot(
            schemaVersion = schemaVersion,
            chats = chats,
            zoneId = zoneId,
        )
    }

    internal fun decodeDeletedScanBuffer(input: ByteBuffer): DeletedScanResult {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_DELETED_SCAN)
        val corruptCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(corruptCount >= 0)
        val pool = readStringPool(input)
        val entryCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(entryCount in 0..MAX_MAP_ENTRIES && entryCount.toLong() * 8L <= input.remaining())
        val entries = LinkedHashMap<String, ChatUsage>(mapCapacity(entryCount))
        repeat(entryCount) {
            val id = readPoolString(input, pool)
            val usage = readChatUsage(input, pool)
            entries[id] = usage
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return DeletedScanResult(entries = entries, corruptCount = corruptCount)
    }

    // ─── Flat Primitive + String Array Packers ──────────────────────────────

    private class PackSizes {
        var ints = 0
        var longs = 0
        var strings = 0

        fun addChatUsage(usage: ChatUsage) {
            ints += 5 + usage.dailyModels.size
            longs += 3 + usage.days.size * 4 + usage.models.size * 4
            strings += 1 + usage.days.size + usage.models.size + usage.dailyModels.size
            for (byModel in usage.dailyModels.values) {
                longs += byModel.size * 6
                strings += byModel.size
            }
        }
    }

    private class PackWriter(sizes: PackSizes) {
        val strings = arrayOfNulls<String>(sizes.strings)
        val ints = IntArray(sizes.ints)
        val longs = LongArray(sizes.longs)
        var s = 0
        var p = 0
        var l = 0

        fun writeChatUsage(usage: ChatUsage) {
            ints[p++] = usage.scanned
            ints[p++] = usage.scannedGen
            ints[p++] = usage.days.size
            ints[p++] = usage.models.size
            ints[p++] = usage.dailyModels.size

            longs[l++] = usage.scannedUpTo
            longs[l++] = usage.scannedBytes
            longs[l++] = usage.deletedAt

            strings[s++] = usage.sourceStamp

            for ((day, tally) in usage.days) {
                strings[s++] = day
                longs[l++] = tally.prompt
                longs[l++] = tally.completion
                longs[l++] = tally.reasoning
                longs[l++] = tally.cached
            }
            for ((model, tally) in usage.models) {
                strings[s++] = model
                longs[l++] = tally.prompt
                longs[l++] = tally.completion
                longs[l++] = tally.reasoning
                longs[l++] = tally.cached
            }
            for ((date, byModel) in usage.dailyModels) {
                strings[s++] = date
                ints[p++] = byModel.size
                for ((model, bucket) in byModel) {
                    strings[s++] = model
                    longs[l++] = bucket.tokens.prompt
                    longs[l++] = bucket.tokens.completion
                    longs[l++] = bucket.tokens.reasoning
                    longs[l++] = bucket.tokens.cached
                    longs[l++] = bucket.reported
                    longs[l++] = bucket.unreported
                }
            }
        }

        fun finish() = PackedEncodeRequest(strings, ints, longs)
    }

    internal fun packSnapshotEncode(snapshot: UsageSnapshot): PackedEncodeRequest {
        val sizes = PackSizes()
        sizes.ints = 2
        sizes.strings = 1 + snapshot.chats.size
        for (usage in snapshot.chats.values) {
            sizes.addChatUsage(usage)
        }
        val writer = PackWriter(sizes)
        writer.ints[writer.p++] = snapshot.schemaVersion
        writer.ints[writer.p++] = snapshot.chats.size
        writer.strings[writer.s++] = snapshot.zoneId
        for ((chatId, usage) in snapshot.chats) {
            writer.strings[writer.s++] = chatId
            writer.writeChatUsage(usage)
        }
        return writer.finish()
    }

    internal fun packDeletedEncode(id: String, usage: ChatUsage, zoneId: String): PackedEncodeRequest {
        val sizes = PackSizes()
        sizes.strings = 2
        sizes.addChatUsage(usage)
        val writer = PackWriter(sizes)
        writer.strings[writer.s++] = id
        writer.strings[writer.s++] = zoneId
        writer.writeChatUsage(usage)
        return writer.finish()
    }
}

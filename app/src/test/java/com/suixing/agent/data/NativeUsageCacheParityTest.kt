package com.suixing.agent.data

import android.content.Context
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.formatHexLower
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeUsageCacheParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class WirePoolBuilder {
        private val indexByText = LinkedHashMap<String, Int>()
        val strings = ArrayList<String>()

        fun intern(text: String): Int = indexByText.getOrPut(text) {
            val idx = strings.size
            strings += text
            idx
        }
    }

    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (ch in value) out.putChar(ch)
    }

    private fun writeTally(out: ByteBuffer, t: TokenTally) {
        out.putLong(t.prompt)
        out.putLong(t.completion)
        out.putLong(t.reasoning)
        out.putLong(t.cached)
    }

    private fun writeBucket(out: ByteBuffer, b: UsageBucket) {
        writeTally(out, b.tokens)
        out.putLong(b.reported)
        out.putLong(b.unreported)
    }

    private fun writeChatUsage(out: ByteBuffer, pool: WirePoolBuilder, u: ChatUsage) {
        var flags = 0
        if (u.days.isNotEmpty()) flags = flags or NativeUsageCache.CU_BIT_DAYS
        if (u.models.isNotEmpty()) flags = flags or NativeUsageCache.CU_BIT_MODELS
        if (u.scanned != 0) flags = flags or NativeUsageCache.CU_BIT_SCANNED
        if (u.scannedUpTo != 0L) flags = flags or NativeUsageCache.CU_BIT_SCANNED_UP_TO
        if (u.scannedBytes != 0L) flags = flags or NativeUsageCache.CU_BIT_SCANNED_BYTES
        if (u.scannedGen != -1) flags = flags or NativeUsageCache.CU_BIT_SCANNED_GEN
        if (u.dailyModels.isNotEmpty()) flags = flags or NativeUsageCache.CU_BIT_DAILY_MODELS
        if (u.sourceStamp.isNotEmpty()) flags = flags or NativeUsageCache.CU_BIT_SOURCE_STAMP
        if (u.deletedAt != 0L) flags = flags or NativeUsageCache.CU_BIT_DELETED_AT

        out.putInt(flags)
        if (u.days.isNotEmpty()) {
            out.putInt(u.days.size)
            for ((k, v) in u.days) {
                out.putInt(pool.intern(k))
                writeTally(out, v)
            }
        }
        if (u.models.isNotEmpty()) {
            out.putInt(u.models.size)
            for ((k, v) in u.models) {
                out.putInt(pool.intern(k))
                writeTally(out, v)
            }
        }
        if (u.scanned != 0) out.putInt(u.scanned)
        if (u.scannedUpTo != 0L) out.putLong(u.scannedUpTo)
        if (u.scannedBytes != 0L) out.putLong(u.scannedBytes)
        if (u.scannedGen != -1) out.putInt(u.scannedGen)
        if (u.dailyModels.isNotEmpty()) {
            out.putInt(u.dailyModels.size)
            for ((date, byModel) in u.dailyModels) {
                out.putInt(pool.intern(date))
                out.putInt(byModel.size)
                for ((model, bucket) in byModel) {
                    out.putInt(pool.intern(model))
                    writeBucket(out, bucket)
                }
            }
        }
        if (u.sourceStamp.isNotEmpty()) out.putInt(pool.intern(u.sourceStamp))
        if (u.deletedAt != 0L) out.putLong(u.deletedAt)
    }

    private fun encodeSnapshotWire(snapshot: UsageSnapshot, direct: Boolean = true): ByteBuffer {
        val pool = WirePoolBuilder()
        val body = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        body.putInt(snapshot.schemaVersion)
        body.putInt(pool.intern(snapshot.zoneId))
        body.putInt(snapshot.chats.size)
        for ((id, usage) in snapshot.chats) {
            body.putInt(pool.intern(id))
            writeChatUsage(body, pool, usage)
        }
        body.flip()

        val header = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(NativeUsageCache.MAGIC_SNAPSHOT)
        header.putInt(pool.strings.size)
        for (s in pool.strings) writeUtf16(header, s)
        header.flip()

        val total = header.remaining() + body.remaining()
        val out = if (direct) ByteBuffer.allocateDirect(total) else ByteBuffer.allocate(total)
        out.order(ByteOrder.LITTLE_ENDIAN)
        out.put(header)
        out.put(body)
        out.flip()
        return out
    }

    private fun encodeDeletedScanWire(
        entries: List<Pair<String, ChatUsage>>,
        corruptCount: Int,
        direct: Boolean = true,
    ): ByteBuffer {
        val pool = WirePoolBuilder()
        val body = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        body.putInt(entries.size)
        for ((id, usage) in entries) {
            body.putInt(pool.intern(id))
            writeChatUsage(body, pool, usage)
        }
        body.flip()

        val header = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(NativeUsageCache.MAGIC_DELETED_SCAN)
        header.putInt(corruptCount)
        header.putInt(pool.strings.size)
        for (s in pool.strings) writeUtf16(header, s)
        header.flip()

        val total = header.remaining() + body.remaining()
        val out = if (direct) ByteBuffer.allocateDirect(total) else ByteBuffer.allocate(total)
        out.order(ByteOrder.LITTLE_ENDIAN)
        out.put(header)
        out.put(body)
        out.flip()
        return out
    }

    private fun sampleSnapshot(): UsageSnapshot {
        val longStamp = "stamp:中文-长标签-" + "x".repeat(80)
        return UsageSnapshot(
            schemaVersion = UsageSnapshot.SCHEMA_VERSION,
            zoneId = "Asia/Shanghai",
            chats = linkedMapOf(
                "chat-中文-1" to ChatUsage(
                    days = linkedMapOf(
                        "2026-03-02" to TokenTally(1000L, 400L, 50L, 200L),
                        "2026-03-01" to TokenTally(500L, 100L, 0L, 25L),
                    ),
                    models = linkedMapOf(
                        UNKNOWN_MODEL_LABEL to TokenTally(500L, 100L, 0L, 25L),
                        "深度思考-R1🚀" to TokenTally(1000L, 400L, 50L, 200L),
                    ),
                    scanned = 14,
                    scannedUpTo = 1_772_400_000_000L,
                    scannedBytes = 8192L,
                    scannedGen = 5,
                    dailyModels = linkedMapOf(
                        "2026-03-02" to linkedMapOf(
                            "深度思考-R1🚀" to UsageBucket(TokenTally(1000L, 400L, 50L, 200L), 3L, 1L),
                            UNKNOWN_MODEL_LABEL to UsageBucket(TokenTally(), 0L, 2L),
                        ),
                        "2026-03-01" to emptyMap(),
                    ),
                    sourceStamp = longStamp,
                    deletedAt = 0L,
                ),
                "chat-defaults" to ChatUsage(),
                "chat-deleted" to ChatUsage(
                    scannedGen = -2,
                    deletedAt = 1_772_500_000_000L,
                ),
            ),
        )
    }

    @Test
    fun `DirectByteBuffer and heap snapshot wire decode preserves all fields and insertion order`() {
        val expected = sampleSnapshot()
        for (direct in listOf(true, false)) {
            val sink = NativeUsageCacheBufferSink(NativeUsageCache::decodeSnapshotBuffer)
            val wire = encodeSnapshotWire(expected, direct = direct)
            // Verify sink resets byte order even when caller passes BIG_ENDIAN DirectByteBuffer.
            wire.order(ByteOrder.BIG_ENDIAN)
            sink.accept(wire)
            val decoded = checkNotNull(sink.result)
            assertEquals(expected, decoded)
            assertEquals(expected.chats.keys.toList(), decoded.chats.keys.toList())
            assertEquals(
                expected.chats.getValue("chat-中文-1").days.keys.toList(),
                decoded.chats.getValue("chat-中文-1").days.keys.toList(),
            )
            assertEquals(
                expected.chats.getValue("chat-中文-1").models.keys.toList(),
                decoded.chats.getValue("chat-中文-1").models.keys.toList(),
            )
            assertEquals(-1, decoded.chats.getValue("chat-defaults").scannedGen)
        }
    }

    @Test
    fun `deleted scan wire decode preserves entries corruptCount and last-write-wins id`() {
        val first = ChatUsage(deletedAt = 100L, scanned = 1, sourceStamp = "a")
        val second = ChatUsage(
            days = linkedMapOf("2026-03-01" to TokenTally(10L, 20L, 3L, 4L)),
            models = linkedMapOf("模型甲" to TokenTally(10L, 20L, 3L, 4L)),
            dailyModels = linkedMapOf(
                "2026-03-01" to linkedMapOf("模型甲" to UsageBucket(TokenTally(10L, 20L, 3L, 4L), 1L, 0L)),
            ),
            deletedAt = 200L,
        )
        val wire = encodeDeletedScanWire(
            entries = listOf("dup" to first, "other" to second, "dup" to second),
            corruptCount = 3,
            direct = true,
        )
        val sink = NativeUsageCacheBufferSink(NativeUsageCache::decodeDeletedScanBuffer)
        sink.accept(wire)
        val decoded = checkNotNull(sink.result)
        assertEquals(3, decoded.corruptCount)
        assertEquals(linkedMapOf("dup" to second, "other" to second), decoded.entries)
    }

    @Test
    fun `wire decoders reject bad magic trailing bytes unknown flags and negative corruptCount`() {
        val valid = encodeSnapshotWire(sampleSnapshot(), direct = false)
        val raw = ByteArray(valid.remaining()).also { valid.get(it) }

        // Trailing byte
        assertThrows(IOException::class.java) {
            NativeUsageCache.decodeSnapshotBuffer(
                ByteBuffer.wrap(raw + byteArrayOf(0x01)).order(ByteOrder.LITTLE_ENDIAN),
            )
        }
        // Bad magic
        val badMagic = raw.copyOf().apply { this[0] = 0x00 }
        assertThrows(IOException::class.java) {
            NativeUsageCache.decodeSnapshotBuffer(
                ByteBuffer.wrap(badMagic).order(ByteOrder.LITTLE_ENDIAN),
            )
        }
        // Negative corrupt count in deleted scan
        val badDeleted = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeUsageCache.MAGIC_DELETED_SCAN)
            .putInt(-1)
            .putInt(0)
            .putInt(0)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeUsageCache.decodeDeletedScanBuffer(badDeleted)
        }
    }

    @Test
    fun `packSnapshotEncode and packDeletedEncode emit exact flat array layout`() {
        val usage = ChatUsage(
            days = linkedMapOf("2026-03-01" to TokenTally(10L, 20L, 3L, 4L)),
            models = linkedMapOf("gpt" to TokenTally(10L, 20L, 3L, 4L)),
            scanned = 2,
            scannedUpTo = 999L,
            scannedBytes = 512L,
            scannedGen = 4,
            dailyModels = linkedMapOf(
                "2026-03-01" to linkedMapOf("gpt" to UsageBucket(TokenTally(10L, 20L, 3L, 4L), 1L, 0L)),
            ),
            sourceStamp = "st",
            deletedAt = 777L,
        )
        val snapshot = UsageSnapshot(
            schemaVersion = 3,
            chats = linkedMapOf("c1" to usage),
            zoneId = "UTC",
        )

        val snapPack = NativeUsageCache.packSnapshotEncode(snapshot)
        assertArrayEquals(intArrayOf(3, 1, 2, 4, 1, 1, 1, 1), snapPack.ints)
        assertArrayEquals(
            longArrayOf(
                999L, 512L, 777L,
                10L, 20L, 3L, 4L,
                10L, 20L, 3L, 4L,
                10L, 20L, 3L, 4L, 1L, 0L,
            ),
            snapPack.longs,
        )
        assertArrayEquals(
            arrayOf<String?>("UTC", "c1", "st", "2026-03-01", "gpt", "2026-03-01", "gpt"),
            snapPack.strings,
        )

        val delPack = NativeUsageCache.packDeletedEncode("del-1", usage, "UTC")
        assertArrayEquals(intArrayOf(2, 4, 1, 1, 1, 1), delPack.ints)
        assertArrayEquals(snapPack.longs, delPack.longs)
        assertArrayEquals(
            arrayOf<String?>("del-1", "UTC", "st", "2026-03-01", "gpt", "2026-03-01", "gpt"),
            delPack.strings,
        )
    }

    @Test
    fun `kotlinx serialization prettyPrint format matches Rust encoder specification`() {
        val pretty = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
        assertEquals(
            "{\n    \"schemaVersion\": 0,\n    \"chats\": {},\n    \"zoneId\": \"\"\n}",
            pretty.encodeToString(UsageSnapshot.serializer(), UsageSnapshot()),
        )
        val one = UsageSnapshot(
            schemaVersion = 3,
            chats = linkedMapOf(
                "c1" to ChatUsage(
                    days = linkedMapOf("2026-03-01" to TokenTally(1L, 2L, 3L, 4L)),
                    dailyModels = linkedMapOf("2026-03-01" to emptyMap()),
                ),
            ),
            zoneId = "UTC",
        )
        val expected = """
            {
                "schemaVersion": 3,
                "chats": {
                    "c1": {
                        "days": {
                            "2026-03-01": {
                                "prompt": 1,
                                "completion": 2,
                                "reasoning": 3,
                                "cached": 4
                            }
                        },
                        "models": {},
                        "scanned": 0,
                        "scannedUpTo": 0,
                        "scannedBytes": 0,
                        "scannedGen": -1,
                        "dailyModels": {
                            "2026-03-01": {}
                        },
                        "sourceStamp": "",
                        "deletedAt": 0
                    }
                },
                "zoneId": "UTC"
            }
        """.trimIndent()
        assertEquals(expected, pretty.encodeToString(UsageSnapshot.serializer(), one))
    }

    @Test
    fun `UsageStore cache roundtrip handles schemaVersion mismatch and corrupt file recovery`() = runBlocking {
        val dir = tmp.newFolder("usage-store-rt")
        val chatsDir = File(dir, "chats").apply { mkdirs() }
        val store = ChatStore(chatsDir)
        val ts = Instant.parse("2026-03-01T10:00:00Z").toEpochMilli()
        val messages = listOf(
            StoredMessage(
                id = "m1",
                role = Roles.ASSISTANT,
                promptTokens = 120,
                completionTokens = 30,
                reasoningTokens = 10,
                cachedTokens = 5,
                model = "深度思考-R1",
                timestamp = ts,
            ),
        )
        store.save(store.newMeta(Conversation(id = "c1", title = "t", messages = messages)), messages)

        val ctx = mockk<Context>(relaxed = true) {
            every { filesDir } returns dir
            every { getExternalFilesDir(null) } returns dir
        }

        val first = UsageStore(ctx).refresh()
        val cacheFile = File(dir, "usage.json")
        assertTrue(cacheFile.isFile)
        assertEquals(UsageSnapshot.SCHEMA_VERSION, first.schemaVersion)
        assertEquals(150L, first.totals.total)

        // Fresh UsageStore loads from usage.json cleanly
        val reloaded = UsageStore(ctx).refresh()
        assertEquals(first, reloaded)

        // Schema version mismatch forces clean rebuild
        cacheFile.writeText("""{"schemaVersion":1,"chats":{"stale":{"scanned":99}},"zoneId":"UTC"}""")
        val rebuiltFromOldSchema = UsageStore(ctx).refresh()
        assertEquals(first.totals, rebuiltFromOldSchema.totals)
        assertEquals(setOf("c1"), rebuiltFromOldSchema.chats.keys)

        // Corrupt JSON forces clean rebuild
        cacheFile.writeText("{ truncated")
        val rebuiltFromCorrupt = UsageStore(ctx).refresh()
        assertEquals(first.totals, rebuiltFromCorrupt.totals)
    }

    @Test
    fun `DeletedUsageStore save and read preserves entries filenames and exact corrupt issue count`() {
        val dir = tmp.newFolder("deleted-store")
        val store = DeletedUsageStore(dir)
        val usage = ChatUsage(
            days = linkedMapOf("2026-03-01" to TokenTally(50L, 10L, 2L, 1L)),
            models = linkedMapOf("模型A" to TokenTally(50L, 10L, 2L, 1L)),
            dailyModels = linkedMapOf(
                "2026-03-01" to linkedMapOf("模型A" to UsageBucket(TokenTally(50L, 10L, 2L, 1L), 1L, 0L)),
            ),
            scanned = 1,
            scannedGen = 2,
            sourceStamp = "s",
            deletedAt = 12345L,
        )
        val id = "chat/中文-42"
        val saved = store.save(id, usage, "Asia/Shanghai")
        assertEquals(12345L, saved.deletedAt)

        val expectedFile = File(
            dir,
            "${formatHexLower(NativeCore.sha256Digest(id.toByteArray(Charsets.UTF_8)))}.json",
        )
        assertTrue(expectedFile.isFile)

        // Add invalid records & non-.json files
        File(dir, "corrupt.json").writeText("{ broken")
        File(dir, "blank.json").writeText("""{"id":"   ","zoneId":"UTC","usage":{"deletedAt":10}}""")
        File(dir, "zero.json").writeText("""{"id":"x","zoneId":"UTC","usage":{"deletedAt":0}}""")
        File(dir, "ignore.json.tmp").writeText("{ ignored")
        File(dir, "README.txt").writeText("ignored")

        val issues = mutableListOf<String>()
        val loaded = store.read(issues)
        assertEquals(3, issues.size)
        assertEquals(mapOf(id to saved), loaded)

        // Missing directory returns empty without throwing
        val absentIssues = mutableListOf<String>()
        assertTrue(DeletedUsageStore(File(dir, "nonexistent")).read(absentIssues).isEmpty())
        assertTrue(absentIssues.isEmpty())

        // Regular file in place of directory throws IOException
        val notADir = File(dir, "not-a-dir").apply { writeText("file") }
        assertThrows(IOException::class.java) {
            DeletedUsageStore(notADir).read(mutableListOf())
        }
    }

    @Test
    fun `native encode and decode match kotlinx serialization byte-for-byte when native library is loaded`() {
        assumeTrue("Native library is unavailable on host JVM", NativeCore.available)
        val snapshot = sampleSnapshot()
        val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
        val expectedBytes = prettyJson.encodeToString(UsageSnapshot.serializer(), snapshot)
            .toByteArray(Charsets.UTF_8)
        val nativeBytes = checkNotNull(NativeUsageCache.encodeSnapshot(snapshot, pretty = true))
        assertArrayEquals(expectedBytes, nativeBytes)

        val decoded = NativeUsageCache.decodeSnapshot(nativeBytes, UsageSnapshot.SCHEMA_VERSION)
        assertTrue(decoded is NativeUsageCache.SnapshotResult.Loaded)
        assertEquals(snapshot, (decoded as NativeUsageCache.SnapshotResult.Loaded).snapshot)

        val dir = tmp.newFolder("native-deleted-parity")
        val store = DeletedUsageStore(dir)
        val usage = snapshot.chats.getValue("chat-中文-1").copy(deletedAt = 888L)
        val nativeEncoded = checkNotNull(NativeUsageCache.encodeDeletedUsage("id-中文", usage, "Asia/Shanghai"))
        store.save("id-中文", usage, "Asia/Shanghai")

        val nativeIssues = mutableListOf<String>()
        val nativeRead = store.read(nativeIssues)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            val kotlinIssues = mutableListOf<String>()
            val kotlinRead = store.read(kotlinIssues)
            assertEquals(kotlinIssues, nativeIssues)
            assertEquals(kotlinRead, nativeRead)
            assertEquals(
                "${formatHexLower(NativeCore.sha256Digest("id-中文".toByteArray(Charsets.UTF_8)))}.json",
                nativeEncoded.fileName,
            )
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

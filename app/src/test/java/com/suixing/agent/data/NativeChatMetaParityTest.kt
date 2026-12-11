package com.suixing.agent.data

import android.content.Context
import com.suixing.agent.core.encodeCoreBytes
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeChatMetaParityTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val chatJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (unit in value) out.putChar(unit)
    }

    private fun encodeBinaryMetaPayload(meta: ChatStore.ConversationMeta): ByteArray {
        val buf = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        val t = meta.totals
        var tmask = 0
        if (t.turns != 0) tmask = tmask or NativeChatMeta.TB_TURNS
        if (t.steps != 0) tmask = tmask or NativeChatMeta.TB_STEPS
        if (t.promptTokens != 0) tmask = tmask or NativeChatMeta.TB_PROMPT_TOKENS
        if (t.completionTokens != 0) tmask = tmask or NativeChatMeta.TB_COMPLETION_TOKENS
        if (t.cachedTokens != 0) tmask = tmask or NativeChatMeta.TB_CACHED_TOKENS
        if (t.elapsedMs != 0L) tmask = tmask or NativeChatMeta.TB_ELAPSED_MS
        if (t.firstTokenMs != 0L) tmask = tmask or NativeChatMeta.TB_FIRST_TOKEN_MS
        if (t.contextTokens != 0) tmask = tmask or NativeChatMeta.TB_CONTEXT_TOKENS
        if (t.longestTurnTokens != 0L) tmask = tmask or NativeChatMeta.TB_LONGEST_TURN_TOKENS
        if (t.trailingRunId != null) tmask = tmask or NativeChatMeta.TB_TRAILING_RUN_ID
        if (t.trailingRunPromptTokens != 0L) tmask = tmask or NativeChatMeta.TB_TRAILING_RUN_PROMPT
        if (t.trailingRunCompletionTokens != 0L) tmask = tmask or NativeChatMeta.TB_TRAILING_RUN_COMPLETION
        if (t.wallElapsedMs != null) tmask = tmask or NativeChatMeta.TB_WALL_ELAPSED_MS
        if (t.trailingRunRequestMs != 0L) tmask = tmask or NativeChatMeta.TB_TRAILING_RUN_REQUEST_MS
        if (t.trailingRunWallMs != null) tmask = tmask or NativeChatMeta.TB_TRAILING_RUN_WALL_MS

        var presence = 0
        if (meta.pinned) presence = presence or NativeChatMeta.BIT_PINNED
        if (meta.archived) presence = presence or NativeChatMeta.BIT_ARCHIVED
        if (meta.assistantId.isNotEmpty()) presence = presence or NativeChatMeta.BIT_ASSISTANT_ID
        if (meta.activeRuns.isNotEmpty()) presence = presence or NativeChatMeta.BIT_ACTIVE_RUNS
        if (meta.providerId != null) presence = presence or NativeChatMeta.BIT_PROVIDER_ID
        if (meta.model != null) presence = presence or NativeChatMeta.BIT_MODEL
        if (meta.reasoningEffort != null) presence = presence or NativeChatMeta.BIT_REASONING_EFFORT
        meta.approvalMode?.let {
            presence = presence or NativeChatMeta.BIT_APPROVAL_MODE or
                (it.ordinal shl NativeChatMeta.APPROVAL_MODE_SHIFT)
        }
        if (meta.checkpoints.isNotEmpty()) presence = presence or NativeChatMeta.BIT_CHECKPOINTS
        if (meta.gen != 0) presence = presence or NativeChatMeta.BIT_GEN
        if (meta.logBytes != 0L) presence = presence or NativeChatMeta.BIT_LOG_BYTES
        if (meta.messageCount != 0) presence = presence or NativeChatMeta.BIT_MESSAGE_COUNT
        if (meta.turnCount != 0) presence = presence or NativeChatMeta.BIT_TURN_COUNT
        if (meta.lastMessageId.isNotEmpty()) presence = presence or NativeChatMeta.BIT_LAST_MESSAGE_ID
        if (tmask != 0) presence = presence or NativeChatMeta.BIT_TOTALS
        if (meta.totalsAt != -1) presence = presence or NativeChatMeta.BIT_TOTALS_AT

        buf.putInt(presence)
        writeUtf16(buf, meta.id)
        writeUtf16(buf, meta.title)
        buf.putLong(meta.createdAt)
        buf.putLong(meta.updatedAt)
        if (meta.assistantId.isNotEmpty()) writeUtf16(buf, meta.assistantId)
        if (meta.activeRuns.isNotEmpty()) {
            buf.putInt(meta.activeRuns.size)
            for ((k, v) in meta.activeRuns) {
                writeUtf16(buf, k)
                writeUtf16(buf, v)
            }
        }
        meta.providerId?.let { writeUtf16(buf, it) }
        meta.model?.let { writeUtf16(buf, it) }
        meta.reasoningEffort?.let { writeUtf16(buf, it) }
        if (meta.checkpoints.isNotEmpty()) {
            buf.putInt(meta.checkpoints.size)
            for (cp in meta.checkpoints) {
                buf.put(if (cp.anchorId.isNotEmpty()) 1 else 0)
                writeUtf16(buf, cp.id)
                buf.putLong(cp.at)
                writeUtf16(buf, cp.fromMessageId)
                writeUtf16(buf, cp.toMessageId)
                writeUtf16(buf, cp.summary)
                buf.putInt(cp.messages)
                buf.putInt(cp.promptTokens)
                if (cp.anchorId.isNotEmpty()) writeUtf16(buf, cp.anchorId)
            }
        }
        if (meta.gen != 0) buf.putInt(meta.gen)
        if (meta.logBytes != 0L) buf.putLong(meta.logBytes)
        if (meta.messageCount != 0) buf.putInt(meta.messageCount)
        if (meta.turnCount != 0) buf.putInt(meta.turnCount)
        if (meta.lastMessageId.isNotEmpty()) writeUtf16(buf, meta.lastMessageId)
        if (tmask != 0) {
            buf.putShort(tmask.toShort())
            if (t.turns != 0) buf.putInt(t.turns)
            if (t.steps != 0) buf.putInt(t.steps)
            if (t.promptTokens != 0) buf.putInt(t.promptTokens)
            if (t.completionTokens != 0) buf.putInt(t.completionTokens)
            if (t.cachedTokens != 0) buf.putInt(t.cachedTokens)
            if (t.elapsedMs != 0L) buf.putLong(t.elapsedMs)
            if (t.firstTokenMs != 0L) buf.putLong(t.firstTokenMs)
            if (t.contextTokens != 0) buf.putInt(t.contextTokens)
            if (t.longestTurnTokens != 0L) buf.putLong(t.longestTurnTokens)
            t.trailingRunId?.let { writeUtf16(buf, it) }
            if (t.trailingRunPromptTokens != 0L) buf.putLong(t.trailingRunPromptTokens)
            if (t.trailingRunCompletionTokens != 0L) buf.putLong(t.trailingRunCompletionTokens)
            t.wallElapsedMs?.let { buf.putLong(it) }
            if (t.trailingRunRequestMs != 0L) buf.putLong(t.trailingRunRequestMs)
            t.trailingRunWallMs?.let { buf.putLong(it) }
        }
        if (meta.totalsAt != -1) buf.putInt(meta.totalsAt)
        return buf.array().copyOf(buf.position())
    }

    private fun fullSampleMeta(
        id: String = "chat-full",
        updatedAt: Long = 1_735_000_999_999L,
        approvalMode: ApprovalMode? = ApprovalMode.DENY,
    ) = ChatStore.ConversationMeta(
        id = id,
        title = "中文会话\n\"引用\"\\路径 🚀 " + "a".repeat(80),
        createdAt = 1_735_000_000_001L,
        updatedAt = updatedAt,
        pinned = true,
        archived = true,
        assistantId = "persona-中文",
        activeRuns = linkedMapOf("u1" to "r1", "u2" to "r2🙂"),
        providerId = "provider-1",
        model = "gpt-5.4",
        reasoningEffort = "high",
        approvalMode = approvalMode,
        checkpoints = listOf(
            ContextCheckpoint(
                id = "cp-1",
                at = 1_735_000_100_000L,
                fromMessageId = "u1",
                toMessageId = "a4",
                summary = "摘要\r\n\"内容\" 🦖",
                messages = 8,
                promptTokens = 1234,
                anchorId = "a5",
            ),
            ContextCheckpoint(
                id = "cp-2",
                at = 1_735_000_200_000L,
                fromMessageId = "u5",
                toMessageId = "a8",
                summary = "第二段",
                messages = 4,
                promptTokens = 567,
                anchorId = "",
            ),
        ),
        gen = 3,
        logBytes = 128_456L,
        messageCount = 42,
        turnCount = 11,
        lastMessageId = "msg-99",
        totals = ChatTotals(
            turns = 11,
            steps = 7,
            promptTokens = 5000,
            completionTokens = 1800,
            cachedTokens = 1200,
            elapsedMs = 15_200L,
            firstTokenMs = 1_350L,
            contextTokens = 3400,
            longestTurnTokens = 4_100L,
            trailingRunId = "run-tail-7",
            trailingRunPromptTokens = 2_900L,
            trailingRunCompletionTokens = 600L,
            wallElapsedMs = 48_000L,
            trailingRunRequestMs = 2_100L,
            trailingRunWallMs = 9_500L,
        ),
        totalsAt = 42,
    )

    @Test
    fun `decodeSingleBuffer roundtrips full minimal and nullable-zero ConversationMeta via DirectByteBuffer`() {
        val cases = listOf(
            fullSampleMeta(approvalMode = ApprovalMode.AUTO),
            fullSampleMeta(approvalMode = ApprovalMode.ASK),
            fullSampleMeta(approvalMode = ApprovalMode.DENY),
            ChatStore.ConversationMeta(
                id = "min-1",
                title = "简单标题",
                createdAt = 1L,
                updatedAt = 2L,
            ),
            ChatStore.ConversationMeta(
                id = "zero-nulls",
                title = "",
                createdAt = 0L,
                updatedAt = 0L,
                totals = ChatTotals(
                    trailingRunId = "",
                    wallElapsedMs = 0L,
                    trailingRunWallMs = 0L,
                ),
                totalsAt = 0,
            ),
        )

        for (expected in cases) {
            val payload = encodeBinaryMetaPayload(expected)
            val direct = ByteBuffer.allocateDirect(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            direct.putInt(NativeChatMeta.MAGIC_ONE)
            direct.put(payload)
            direct.flip()
            // Flip order back to big-endian to verify sink sets LITTLE_ENDIAN itself.
            direct.order(ByteOrder.BIG_ENDIAN)

            val sink = NativeChatMetaDecodeSink()
            sink.accept(direct)
            assertEquals("binary decode parity for ${expected.id}", expected, sink.meta)
        }
    }

    @Test
    fun `decodeSingleBuffer rejects bad magic trailing bytes and invalid approval code`() {
        val sample = encodeBinaryMetaPayload(
            ChatStore.ConversationMeta(id = "c1", title = "t", createdAt = 1L, updatedAt = 2L),
        )

        val badMagic = ByteBuffer.allocate(4 + sample.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x12345678).put(sample).apply { flip() }
        assertThrows(IOException::class.java) { NativeChatMeta.decodeSingleBuffer(badMagic) }

        val trailing = ByteBuffer.allocate(4 + sample.size + 1).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeChatMeta.MAGIC_ONE).put(sample).put(0x7f).apply { flip() }
        assertThrows(IOException::class.java) { NativeChatMeta.decodeSingleBuffer(trailing) }

        val badApproval = sample.copyOf()
        val badPresence = NativeChatMeta.BIT_APPROVAL_MODE or (3 shl NativeChatMeta.APPROVAL_MODE_SHIFT)
        ByteBuffer.wrap(badApproval).order(ByteOrder.LITTLE_ENDIAN).putInt(0, badPresence)
        val badBuf = ByteBuffer.allocate(4 + badApproval.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeChatMeta.MAGIC_ONE).put(badApproval).apply { flip() }
        assertThrows(IOException::class.java) { NativeChatMeta.decodeSingleBuffer(badBuf) }
    }

    @Test
    fun `packEncodeRequest lays out strings ints and longs in exact wire order`() {
        val full = fullSampleMeta(approvalMode = ApprovalMode.DENY)
        val packed = NativeChatMeta.packEncodeRequest(full)

        val expectedFlags = NativeChatMeta.ENC_FLAG_PINNED or
            NativeChatMeta.ENC_FLAG_ARCHIVED or
            NativeChatMeta.ENC_FLAG_APPROVAL_PRESENT or
            (ApprovalMode.DENY.ordinal shl NativeChatMeta.ENC_APPROVAL_SHIFT) or
            NativeChatMeta.ENC_FLAG_WALL_ELAPSED_PRESENT or
            NativeChatMeta.ENC_FLAG_TRAILING_WALL_PRESENT
        assertEquals(expectedFlags, packed.ints[0])
        assertEquals(
            listOf(2, 2, 3, 42, 11, 11, 7, 5000, 1800, 1200, 3400, 42, 8, 1234, 4, 567),
            packed.ints.slice(1 until packed.ints.size),
        )
        assertEquals(
            listOf(
                1_735_000_000_001L,
                1_735_000_999_999L,
                128_456L,
                15_200L,
                1_350L,
                4_100L,
                2_900L,
                600L,
                2_100L,
                48_000L,
                9_500L,
                1_735_000_100_000L,
                1_735_000_200_000L,
            ),
            packed.longs.toList(),
        )
        assertEquals(8 + 2 * 2 + 2 * 5, packed.strings.size)
        assertEquals(full.id, packed.strings[0])
        assertEquals(full.title, packed.strings[1])
        assertEquals(full.assistantId, packed.strings[2])
        assertEquals(full.providerId, packed.strings[3])
        assertEquals(full.model, packed.strings[4])
        assertEquals(full.reasoningEffort, packed.strings[5])
        assertEquals(full.lastMessageId, packed.strings[6])
        assertEquals(full.totals.trailingRunId, packed.strings[7])
        assertEquals(listOf("u1", "r1", "u2", "r2🙂"), packed.strings.slice(8..11))
        assertEquals(listOf("cp-1", "u1", "a4", "摘要\r\n\"内容\" 🦖", "a5"), packed.strings.slice(12..16))
        assertEquals(listOf("cp-2", "u5", "a8", "第二段", ""), packed.strings.slice(17..21))

        val minimal = ChatStore.ConversationMeta(id = "m", title = "t", createdAt = 1L, updatedAt = 2L)
        val minPacked = NativeChatMeta.packEncodeRequest(minimal)
        assertEquals(13, minPacked.ints.size)
        assertEquals(9, minPacked.longs.size)
        assertEquals(8, minPacked.strings.size)
        assertEquals(0, minPacked.ints[0])
        assertEquals(-1, minPacked.ints[12])
        assertNull(minPacked.strings[3])
        assertNull(minPacked.strings[4])
        assertNull(minPacked.strings[5])
        assertNull(minPacked.strings[7])
    }

    @Test
    fun `kotlin encodeCoreBytes matches exact ConversationMeta field order and defaults`() {
        val minimal = ChatStore.ConversationMeta(id = "m1", title = "t1", createdAt = 10L, updatedAt = 20L)
        val encoded = chatJson.encodeCoreBytes(ChatStore.ConversationMeta.serializer(), minimal)
            .decodeToString()
        val expected = """{"id":"m1","title":"t1","createdAt":10,"updatedAt":20,"pinned":false,"archived":false,""" +
            """"assistantId":"","activeRuns":{},"providerId":null,"model":null,"reasoningEffort":null,""" +
            """"approvalMode":null,"checkpoints":[],"gen":0,"logBytes":0,"messageCount":0,"turnCount":0,""" +
            """"lastMessageId":"","totals":{"turns":0,"steps":0,"promptTokens":0,"completionTokens":0,""" +
            """"cachedTokens":0,"elapsedMs":0,"firstTokenMs":0,"contextTokens":0,"longestTurnTokens":0,""" +
            """"trailingRunId":null,"trailingRunPromptTokens":0,"trailingRunCompletionTokens":0,""" +
            """"wallElapsedMs":null,"trailingRunRequestMs":0,"trailingRunWallMs":null},"totalsAt":-1}"""
        assertEquals(expected, encoded)
    }

    @Test
    fun `decodeScanBuffer and applyScannedStore preserve quarantine fallback caching sort and stale gen pruning`() = runBlocking {
        val context = mockk<Context>()
        every { context.filesDir } returns folder.root
        val chatsDir = File(folder.root, "chats")
        val storeDir = File(chatsDir, STORE_DIR).apply { mkdirs() }

        val olderMeta = fullSampleMeta(id = "c-old", updatedAt = 1_000L, approvalMode = ApprovalMode.AUTO).copy(gen = 2)
        val newerMeta = ChatStore.ConversationMeta(
            id = "c-new",
            title = "更新会话",
            createdAt = 500L,
            updatedAt = 2_000L,
            gen = 1,
        )

        // Seed files on disk matching what scan_dir would observe.
        val oldMetaFile = File(storeDir, "c-old.meta").apply {
            writeBytes(chatJson.encodeCoreBytes(ChatStore.ConversationMeta.serializer(), olderMeta))
        }
        val corruptMetaFile = File(storeDir, "c-bad.meta").apply { writeText("{ corrupt") }
        val fallbackMetaFile = File(storeDir, "c-new.meta").apply {
            // Surrogate escape + duplicate key forces conservative FALLBACK -> readMetaFromFile.
            writeText("""{"id":"c-new","title":"old","title":"\u66f4\u65b0\u4f1a\u8bdd","createdAt":500,"updatedAt":2000,"gen":1}""")
        }
        // Logs: active gens + stale gen + quarantined chat's log (must survive pruning!).
        val oldActiveLog = File(storeDir, "c-old.2.jsonl").apply { writeText("") }
        val oldStaleLog = File(storeDir, "c-old.1.jsonl").apply { writeText("") }
        val newActiveLog = File(storeDir, "c-new.1.jsonl").apply { writeText("") }
        val badChatLog = File(storeDir, "c-bad.0.jsonl").apply { writeText("") }

        // Build a DirectByteBuffer matching `sx_chat_meta_scan_dir`'s wire format.
        val olderPayload = encodeBinaryMetaPayload(olderMeta)
        val buf = ByteBuffer.allocateDirect(32_768).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeChatMeta.MAGIC_SCAN)
        buf.putInt(3) // metaCount
        buf.putInt(4) // logCount

        // Entry 0: OK (c-old.meta)
        buf.put(NativeChatMeta.ENTRY_STATUS_OK.toByte())
        buf.put(1) // hasNativeIdentity
        buf.putLong(oldMetaFile.length())
        buf.putLong(1_735_000_000L)
        buf.putInt(123_456_789)
        buf.putLong(42L)
        buf.putLong(99_001L)
        writeUtf16(buf, "c-old.meta")
        buf.putInt(olderPayload.size)
        buf.put(olderPayload)

        // Entry 1: INVALID (c-bad.meta)
        buf.put(NativeChatMeta.ENTRY_STATUS_INVALID.toByte())
        buf.put(1)
        buf.putLong(corruptMetaFile.length())
        buf.putLong(1_735_000_000L)
        buf.putInt(0)
        buf.putLong(42L)
        buf.putLong(99_002L)
        writeUtf16(buf, "c-bad.meta")

        // Entry 2: FALLBACK (c-new.meta)
        buf.put(NativeChatMeta.ENTRY_STATUS_FALLBACK.toByte())
        buf.put(1)
        buf.putLong(fallbackMetaFile.length())
        buf.putLong(1_735_000_000L)
        buf.putInt(0)
        buf.putLong(42L)
        buf.putLong(99_003L)
        writeUtf16(buf, "c-new.meta")

        // Log filenames
        writeUtf16(buf, oldActiveLog.name)
        writeUtf16(buf, oldStaleLog.name)
        writeUtf16(buf, newActiveLog.name)
        writeUtf16(buf, badChatLog.name)
        buf.flip()

        val scanSink = NativeChatMetaScanSink(storeDir)
        scanSink.accept(buf)
        val scanned = scanSink.result!!
        assertEquals(3, scanned.entries.size)
        assertEquals(4, scanned.logNames.size)
        assertEquals(olderMeta, scanned.entries[0].meta)
        assertEquals(NativeChatMeta.EntryStatus.INVALID, scanned.entries[1].status)
        assertEquals(NativeChatMeta.EntryStatus.FALLBACK, scanned.entries[2].status)
        assertEquals(42L, scanned.entries[0].key.dev)
        assertEquals(99_001L, scanned.entries[0].key.ino)
        assertTrue(scanned.entries[0].key.hasNativeIdentity)

        val repo = ChatRepository(context)
        repo.applyScannedStore(scanned)

        // Sorted descending by updatedAt: c-new (2000) before c-old (1000).
        assertEquals(listOf("c-new", "c-old"), repo.conversations.value.map { it.id })
        assertEquals(newerMeta.toConversation(), repo.conversations.value[0])
        assertEquals(olderMeta.toConversation(), repo.conversations.value[1])

        // Corrupt meta quarantined into chats/c-bad.meta.corrupt; its log stays recoverable.
        assertFalse("corrupt meta should be moved out of store/", corruptMetaFile.exists())
        assertTrue("corrupt meta should be quarantined", File(chatsDir, "c-bad.meta.corrupt").isFile)
        assertTrue("quarantined chat log must remain recoverable", badChatLog.isFile)

        // Stale gen pruned; active gens preserved.
        assertFalse("stale gen must be pruned", oldStaleLog.exists())
        assertTrue("active gen for c-old kept", oldActiveLog.isFile)
        assertTrue("active gen for c-new kept", newActiveLog.isFile)

        // Reloading via normal load() on the cleaned directory produces the exact same list.
        val reloaded = ChatRepository(context)
        reloaded.load()
        assertEquals(repo.conversations.value, reloaded.conversations.value)
    }

    @Test
    fun `ChatStore writeMeta and readMeta roundtrip full metadata and throw on corrupt meta`() {
        val chatsDir = File(folder.root, "chats")
        val store = ChatStore(chatsDir)
        val meta = fullSampleMeta(id = "roundtrip", approvalMode = ApprovalMode.ASK)
        store.writeMeta(meta)

        val fresh = ChatStore(chatsDir)
        val readBack = fresh.readMeta("roundtrip")
        assertNotNull(readBack)
        assertEquals(meta, readBack)

        // Corrupt meta still throws SerializationException on readMeta.
        File(File(chatsDir, STORE_DIR), "broken$META_SUFFIX").writeText("{ invalid")
        assertThrows(SerializationException::class.java) {
            fresh.readMeta("broken")
        }
    }
}

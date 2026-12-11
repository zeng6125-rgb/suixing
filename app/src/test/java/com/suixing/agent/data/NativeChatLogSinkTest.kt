package com.suixing.agent.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeChatLogSinkTest {
    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (unit in value) out.putChar(unit)
    }

    private fun encodeDirectMode2(msg: StoredMessage): ByteArray {
        val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        var presence = 0
        if (msg.text.isNotEmpty()) presence = presence or (1 shl 0)
        if (msg.reasoning != null) presence = presence or (1 shl 1)
        if (msg.toolName != null) presence = presence or (1 shl 2)
        if (msg.toolArgs != null) presence = presence or (1 shl 3)
        if (msg.toolOutput != null) presence = presence or (1 shl 4)
        if (msg.toolOk != null) {
            presence = presence or (1 shl 5)
            if (msg.toolOk) presence = presence or (1 shl 6)
        }
        if (msg.toolCallId != null) presence = presence or (1 shl 7)
        if (msg.imageBase64 != null) presence = presence or (1 shl 8)
        if (msg.imagesBase64.isNotEmpty()) presence = presence or (1 shl 9)
        if (msg.toolCalls.isNotEmpty()) presence = presence or (1 shl 10)
        if (msg.runId != null) presence = presence or (1 shl 11)
        if (msg.model.isNotEmpty()) presence = presence or (1 shl 12)
        if (msg.promptTokens != 0) presence = presence or (1 shl 13)
        if (msg.completionTokens != 0) presence = presence or (1 shl 14)
        if (msg.reasoningTokens != 0) presence = presence or (1 shl 15)
        if (msg.cachedTokens != 0) presence = presence or (1 shl 16)
        if (msg.elapsedMs != 0L) presence = presence or (1 shl 17)
        if (msg.firstTokenMs != 0L) presence = presence or (1 shl 18)
        if (msg.edited) presence = presence or (1 shl 19)
        if (msg.traceNote != null) presence = presence or (1 shl 20)
        if (msg.steer) presence = presence or (1 shl 21)
        if (msg.fileActivities.isNotEmpty()) presence = presence or (1 shl 22)
        if (msg.runElapsedMs != null) presence = presence or (1 shl 23)

        buf.putInt(presence)
        writeUtf16(buf, msg.id)
        writeUtf16(buf, msg.role)
        buf.putLong(msg.timestamp)
        if (msg.text.isNotEmpty()) writeUtf16(buf, msg.text)
        msg.reasoning?.let { writeUtf16(buf, it) }
        msg.toolName?.let { writeUtf16(buf, it) }
        msg.toolArgs?.let { writeUtf16(buf, it) }
        msg.toolOutput?.let { writeUtf16(buf, it) }
        msg.toolCallId?.let { writeUtf16(buf, it) }
        msg.imageBase64?.let { writeUtf16(buf, it) }
        if (msg.imagesBase64.isNotEmpty()) {
            buf.putInt(msg.imagesBase64.size)
            for (img in msg.imagesBase64) writeUtf16(buf, img)
        }
        if (msg.toolCalls.isNotEmpty()) {
            buf.putInt(msg.toolCalls.size)
            for (c in msg.toolCalls) {
                writeUtf16(buf, c.id)
                writeUtf16(buf, c.name)
                writeUtf16(buf, c.arguments)
            }
        }
        msg.runId?.let { writeUtf16(buf, it) }
        if (msg.model.isNotEmpty()) writeUtf16(buf, msg.model)
        if (msg.promptTokens != 0) buf.putInt(msg.promptTokens)
        if (msg.completionTokens != 0) buf.putInt(msg.completionTokens)
        if (msg.reasoningTokens != 0) buf.putInt(msg.reasoningTokens)
        if (msg.cachedTokens != 0) buf.putInt(msg.cachedTokens)
        if (msg.elapsedMs != 0L) buf.putLong(msg.elapsedMs)
        if (msg.firstTokenMs != 0L) buf.putLong(msg.firstTokenMs)
        msg.traceNote?.let { writeUtf16(buf, it) }
        if (msg.fileActivities.isNotEmpty()) {
            buf.putInt(msg.fileActivities.size)
            for (fa in msg.fileActivities) {
                var faFlags = fa.kind.ordinal
                if (fa.addedLines != null) faFlags = faFlags or (1 shl 3)
                if (fa.removedLines != null) faFlags = faFlags or (1 shl 4)
                if (fa.sizeBytes != null) faFlags = faFlags or (1 shl 5)
                if (fa.description.isNotEmpty()) faFlags = faFlags or (1 shl 6)
                if (fa.previousPath != null) faFlags = faFlags or (1 shl 7)
                buf.put(faFlags.toByte())
                writeUtf16(buf, fa.path)
                fa.addedLines?.let { buf.putInt(it) }
                fa.removedLines?.let { buf.putInt(it) }
                fa.sizeBytes?.let { buf.putLong(it) }
                if (fa.description.isNotEmpty()) writeUtf16(buf, fa.description)
                fa.previousPath?.let { writeUtf16(buf, it) }
            }
        }
        msg.runElapsedMs?.let { buf.putLong(it) }
        return buf.array().copyOf(buf.position())
    }

    @Test
    fun `reused native batch memory leaves earlier messages intact`() {
        val sink = NativeChatLogSink("test", Json, null)
        val batch = ByteBuffer.allocateDirect(512)
        val tree = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        tree.put(6).putInt(3)
        for ((key, value) in mapOf("id" to "u1", "role" to "user", "text" to "你好🙂")) {
            writeUtf16(tree, key)
            tree.put(3)
            writeUtf16(tree, value)
        }

        fun accept(offset: Long, mode: Int, bytes: ByteArray) {
            batch.clear()
            batch.order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1).putLong(offset).putInt(bytes.size)
                .putInt(mode).putInt(bytes.size).put(bytes)
            batch.flip()
            batch.order(ByteOrder.BIG_ENDIAN)
            sink.accept(batch)
        }
        accept(17, 0, tree.array().copyOf(tree.position()))
        accept(99, 1, """{"id":"a1","role":"assistant","text":"回复"}""".encodeToByteArray())
        val directMsg = StoredMessage(id = "d1", role = Roles.USER, text = "直接解码🚀", timestamp = 123456L)
        accept(200, 2, encodeDirectMode2(directMsg))

        assertEquals(listOf(17L, 99L, 200L), sink.entries.map { it.offset })
        assertEquals(listOf("u1", "a1", "d1"), sink.entries.map { it.message.id })
        assertEquals(listOf("你好🙂", "回复", "直接解码🚀"), sink.entries.map { it.message.text })
        assertEquals(directMsg, sink.entries[2].message)
    }

    @Test
    fun `direct typed mode 2 decodes full and minimal StoredMessage with exact parity`() {
        val full = StoredMessage(
            id = "full-1",
            role = Roles.ASSISTANT,
            text = "中文正文\n\"quoted\"\\path 🚀 " + "x".repeat(96),
            reasoning = "深度思考🙂",
            toolName = "edit_file",
            toolArgs = """{"path":"/tmp/a.kt"}""",
            toolOutput = "patched\r\nline2",
            toolOk = false,
            toolCallId = "call_77",
            imageBase64 = "BASE64_SINGLE",
            imagesBase64 = listOf("IMG_1", "IMG_2"),
            toolCalls = listOf(
                StoredToolCall("tc_1", "read_file", """{"path":"/tmp/中文.kt"}"""),
                StoredToolCall("tc_2", "run_shell", "{}"),
            ),
            runId = "run-9",
            model = "claude-sonnet",
            promptTokens = 2048,
            completionTokens = 512,
            reasoningTokens = 128,
            cachedTokens = 1024,
            elapsedMs = 4500L,
            firstTokenMs = 320L,
            edited = true,
            traceNote = "自动重试 1 次 · 服务器限流（429）",
            steer = true,
            timestamp = 1_735_000_123_456L,
            fileActivities = listOf(
                FileActivity(
                    path = "/tmp/new.kt",
                    kind = FileActivityKind.MOVED,
                    addedLines = 15,
                    removedLines = 3,
                    sizeBytes = 8192L,
                    description = "重命名并优化",
                    previousPath = "/tmp/old.kt",
                ),
                FileActivity(
                    path = "/tmp/empty.txt",
                    kind = FileActivityKind.CREATED,
                ),
            ),
            runElapsedMs = 12_345L,
        )
        val minimal = StoredMessage(
            id = "min-1",
            role = Roles.USER,
            timestamp = 42L,
        )

        val sink = NativeChatLogSink("parity", Json { ignoreUnknownKeys = true }, null)
        val payloadFull = encodeDirectMode2(full)
        val payloadMin = encodeDirectMode2(minimal)
        val batch = ByteBuffer.allocateDirect(payloadFull.size + payloadMin.size + 64)
            .order(ByteOrder.LITTLE_ENDIAN)
        batch.putInt(2)
        batch.putLong(0L).putInt(100).putInt(2).putInt(payloadFull.size).put(payloadFull)
        batch.putLong(101L).putInt(40).putInt(2).putInt(payloadMin.size).put(payloadMin)
        batch.flip()
        sink.accept(batch)

        assertEquals(listOf(full, minimal), sink.entries.map { it.message })
    }

    @Test
    fun `direct typed mode 2 rejects trailing bytes as ConversationLogDamagedException`() {
        val msg = StoredMessage(id = "bad-1", role = Roles.USER, text = "ok", timestamp = 1L)
        val good = encodeDirectMode2(msg)
        val bad = good + byteArrayOf(0x7f)
        val batch = ByteBuffer.allocateDirect(bad.size + 32).order(ByteOrder.LITTLE_ENDIAN)
        batch.putInt(1).putLong(55L).putInt(20).putInt(2).putInt(bad.size).put(bad)
        batch.flip()
        val sink = NativeChatLogSink("corrupt", Json, null)
        assertThrows(ConversationLogDamagedException::class.java) {
            sink.accept(batch)
        }
    }

    @Test
    fun `packEncodeRequest lays out strings ints and longs in exact wire order`() {
        val msg = StoredMessage(
            id = "e1",
            role = Roles.TOOL,
            text = "",
            reasoning = null,
            toolName = "write_file",
            toolArgs = "{}",
            toolOutput = "ok",
            toolOk = true,
            toolCallId = "c1",
            imageBase64 = null,
            imagesBase64 = listOf("I1"),
            toolCalls = listOf(StoredToolCall("tc1", "t", "{}")),
            runId = "r1",
            model = "m1",
            promptTokens = 10,
            completionTokens = 20,
            reasoningTokens = 3,
            cachedTokens = 5,
            elapsedMs = 100L,
            firstTokenMs = 20L,
            edited = false,
            traceNote = null,
            steer = true,
            timestamp = 999L,
            fileActivities = listOf(
                FileActivity(
                    path = "/p",
                    kind = FileActivityKind.MODIFIED,
                    addedLines = 4,
                    removedLines = null,
                    sizeBytes = 64L,
                    description = "desc",
                    previousPath = null,
                ),
            ),
            runElapsedMs = 200L,
        )
        val packed = NativeChatLog.packEncodeRequest(listOf(msg))
        assertEquals(1, packed.ints[0])
        // flags: TOOL_OK_PRESENT(1) | TOOL_OK_TRUE(2) | STEER(8) | RUN_ELAPSED(16) = 27
        assertEquals(27, packed.ints[1])
        assertEquals(listOf(10, 20, 3, 5, 1, 1, 1), packed.ints.slice(2..8))
        // FileActivity: MODIFIED(1) | ADDED_LINES(8) | SIZE_BYTES(32) = 41, addedLines = 4
        assertEquals(41, packed.ints[9])
        assertEquals(4, packed.ints[10])
        assertEquals(11, packed.ints.size)
        assertEquals(listOf(100L, 20L, 999L, 200L, 64L), packed.longs.toList())
        assertEquals("e1", packed.strings[0])
        assertEquals(Roles.TOOL, packed.strings[1])
        assertNull(packed.strings[3])
        assertEquals("I1", packed.strings[12])
        assertEquals("tc1", packed.strings[13])
        assertEquals("/p", packed.strings[16])
        assertEquals("desc", packed.strings[17])
        assertNull(packed.strings[18])
        assertEquals(19, packed.strings.size)
    }
}

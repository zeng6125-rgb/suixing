package com.suixing.agent.data

import android.content.Context
import com.suixing.agent.agent.ChildRunRecord
import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.Core
import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeMemorySubagentParityTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val createdChats = CopyOnWriteArrayList<String>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before
    fun bindCore() {
        val context = mockk<Context> { every { filesDir } returns folder.root }
        mockkObject(Core)
        every { Core.appContext } returns context
    }

    @After
    fun tearDown() = runBlocking {
        try {
            createdChats.forEach { SubagentRecords.delete(it) }
        } finally {
            unmockkObject(Core)
        }
    }

    private fun store(): MemoryStore {
        val context = mockk<Context> { every { filesDir } returns folder.root }
        return MemoryStore(context)
    }

    private fun ByteArrayOutputStream.putU8(v: Int) = write(v and 0xff)

    private fun ByteArrayOutputStream.putI32(v: Int) {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        write(b)
    }

    private fun ByteArrayOutputStream.putI64(v: Long) {
        val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
        write(b)
    }

    private fun ByteArrayOutputStream.putUtf16(text: String) {
        putI32(text.length)
        val b = ByteBuffer.allocate(text.length * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (ch in text) b.putShort(ch.code.toShort())
        write(b.array())
    }

    private fun ByteArrayOutputStream.putSummaryPayload(summary: ChildRunSummary) {
        putU8(summary.status.ordinal)
        putU8(if (summary.finishedAt != null) NativeMemorySubagent.SUMMARY_FLAG_FINISHED_AT else 0)
        putUtf16(summary.id)
        putUtf16(summary.parentChatId)
        putUtf16(summary.parentRunId)
        putUtf16(summary.name)
        putUtf16(summary.result)
        putUtf16(summary.task)
        putUtf16(summary.currentTool)
        putUtf16(summary.statusLine)
        putI64(summary.createdAt)
        putI64(summary.updatedAt)
        putI32(summary.totalTokens)
        summary.finishedAt?.let { putI64(it) }

        val cfg = summary.config
        putU8(cfg.approvalMode.ordinal)
        putI32(cfg.maxToolRounds)
        putI32(cfg.timeoutSeconds)
        putUtf16(cfg.profileId)
        putUtf16(cfg.profileName)
        putUtf16(cfg.assistantId)
        putUtf16(cfg.assistantName)
        putUtf16(cfg.providerId)
        putUtf16(cfg.model)
        putUtf16(cfg.extraInstructions)
        putI32(cfg.allowedTools.size)
        cfg.allowedTools.forEach { putUtf16(it) }
        putI32(cfg.allowedActions.size)
        cfg.allowedActions.forEach { (tool, actions) ->
            putUtf16(tool)
            putI32(actions.size)
            actions.forEach { putUtf16(it) }
        }
    }

    @Test
    fun `decodeMemoryReadWire decodes UTF-16 entries in order and rejects malformed payloads`() {
        val digest = ByteArray(32) { (it * 7).toByte() }
        val buf = ByteArrayOutputStream().apply {
            putI32(NativeMemorySubagent.MAGIC_MEM_READ)
            write(digest)
            putI32(3)
            putUtf16("city")
            putUtf16("杭州😀")
            putI64(1700000001234L)
            putUtf16("legacy")
            putUtf16("老笔记")
            putI64(0L)
            putUtf16("neg")
            putUtf16("line1\nline2")
            putI64(-99L)
        }.toByteArray()

        val result = NativeMemorySubagent.decodeMemoryReadWire(buf) as? NativeMemorySubagent.MemoryReadResult.Loaded
        assertNotNull(result)
        assertArrayEquals(digest, result!!.digest)
        assertEquals(listOf("city", "legacy", "neg"), result.entries.keys.toList())
        assertEquals(MemoryEntry("杭州😀", 1700000001234L), result.entries["city"])
        assertEquals(MemoryEntry("老笔记", 0L), result.entries["legacy"])
        assertEquals(MemoryEntry("line1\nline2", -99L), result.entries["neg"])

        // Bad magic or trailing byte rejected cleanly
        assertNull(NativeMemorySubagent.decodeMemoryReadWire(buf + byteArrayOf(0)))
        val badMagic = buf.copyOf().also { it[0] = 0 }
        assertNull(NativeMemorySubagent.decodeMemoryReadWire(badMagic))
    }

    @Test
    fun `decodeSummaryWire and decodeScanWire preserve full ChildRunSummary and ChildRunConfig`() {
        val expected = ChildRunSummary(
            id = "child_1",
            parentChatId = "chat_1",
            parentRunId = "run_9",
            name = "审计任务",
            status = SubagentStatus.COMPLETED,
            result = "结果文本🚀",
            config = ChildRunConfig(
                profileId = "p1",
                profileName = "模板A",
                assistantId = "a1",
                assistantName = "审查专家",
                providerId = "prov1",
                model = "gpt-5",
                approvalMode = ApprovalMode.DENY,
                allowedTools = listOf("read_file", "grep"),
                allowedActions = linkedMapOf("shell" to listOf("status", "diff")),
                maxToolRounds = 8,
                timeoutSeconds = 120,
                extraInstructions = "strict mode",
            ),
            createdAt = 1000L,
            updatedAt = 2500L,
            task = "检查代码",
            currentTool = "grep",
            statusLine = "完成",
            finishedAt = 2500L,
            totalTokens = 445,
        )

        val singleBytes = ByteArrayOutputStream().apply {
            putI32(NativeMemorySubagent.MAGIC_SUBAGENT_SUMMARY)
            putSummaryPayload(expected)
        }.toByteArray()
        assertEquals(expected, NativeMemorySubagent.decodeSummaryWire(singleBytes))

        val noFinished = expected.copy(id = "child_2", status = SubagentStatus.FAILED, finishedAt = null, totalTokens = 0)
        val scanBytes = ByteArrayOutputStream().apply {
            putI32(NativeMemorySubagent.MAGIC_SUBAGENT_SCAN)
            putI32(3)
            putU8(NativeMemorySubagent.SCAN_ITEM_SUMMARY)
            putSummaryPayload(expected)
            putU8(NativeMemorySubagent.SCAN_ITEM_NEEDS_FULL)
            putUtf16("running_1.json")
            putU8(NativeMemorySubagent.SCAN_ITEM_SUMMARY)
            putSummaryPayload(noFinished)
        }.toByteArray()

        val scanned = NativeMemorySubagent.decodeScanWire(scanBytes)
        assertNotNull(scanned)
        assertEquals(listOf(expected, noFinished), scanned!!.summaries)
        assertEquals(listOf("running_1.json"), scanned.needsFullReadFiles)
    }

    @Test
    fun `decodeUsageWire reconstructs sparse assistant indices and exact token counts`() {
        val bytes = ByteArrayOutputStream().apply {
            putI32(NativeMemorySubagent.MAGIC_SUBAGENT_USAGE)
            putI32(4) // total messages
            putI32(2) // assistant messages at index 1 and 3
            putI32(1)
            putI64(2000L)
            putI32(120)
            putI32(45)
            putI32(10)
            putI32(20)
            putUtf16("gpt-5")
            putI32(3)
            putI64(3000L)
            putI32(200)
            putI32(80)
            putI32(0)
            putI32(0)
            putUtf16("claude-4")
        }.toByteArray()

        val projected = NativeMemorySubagent.decodeUsageWire(bytes)
        assertNotNull(projected)
        assertEquals(4, projected!!.size)
        assertEquals(Roles.USER, projected[0].role)
        assertEquals(Roles.ASSISTANT, projected[1].role)
        assertEquals("gpt-5", projected[1].model)
        assertEquals(120, projected[1].promptTokens)
        assertEquals(45, projected[1].completionTokens)
        assertEquals(10, projected[1].reasoningTokens)
        assertEquals(20, projected[1].cachedTokens)
        assertEquals(2000L, projected[1].timestamp)
        assertEquals(Roles.USER, projected[2].role)
        assertEquals(Roles.ASSISTANT, projected[3].role)
        assertEquals("claude-4", projected[3].model)
        assertEquals(200, projected[3].promptTokens)
        assertEquals(80, projected[3].completionTokens)
        assertEquals(3000L, projected[3].timestamp)
    }

    @Test
    fun `MemoryStore round-trip cache invalidation legacy upgrade and quarantine parity`() = runBlocking {
        val memFile = File(folder.root, "memory.json")
        val s = store()
        assertTrue(s.put("k1", "杭州😀"))
        assertTrue(s.put("k2", "line1\n\"quoted\"\\path"))

        // Reload with unchanged file keeps exact entries
        s.load()
        assertEquals("杭州😀", s.entries.value["k1"]?.value)
        assertEquals("line1\n\"quoted\"\\path", s.entries.value["k2"]?.value)

        // Same-length external overwrite must invalidate SHA-256 cache
        val raw = memFile.readText()
        val mutated = raw.replace("k1", "k9")
        assertEquals(raw.length, mutated.length)
        memFile.writeText(mutated)
        s.load()
        assertTrue("k9" in s.entries.value)
        assertFalse("k1" in s.entries.value)

        // Legacy bare string + modern object + non-object array skip
        memFile.writeText("""{"old":"老笔记","modern":{"value":"新","updatedAt":77},"bad":[1,2]}""")
        s.load()
        assertEquals(MemoryEntry("老笔记", 0L), s.entries.value["old"])
        assertEquals(MemoryEntry("新", 77L), s.entries.value["modern"])
        assertFalse("bad" in s.entries.value)

        // Blank file clears entries without quarantining
        memFile.writeText("   \n\t ")
        s.load()
        assertTrue(s.entries.value.isEmpty())
        assertTrue(memFile.exists())

        // Corrupt JSON quarantines
        memFile.writeText("[1,2,3]")
        s.load()
        assertTrue(s.entries.value.isEmpty())
        assertTrue(File(folder.root, "memory.corrupt.json").isFile)
        assertFalse(memFile.exists())
    }

    @Test
    fun `SubagentRecords load and usageSources preserve summary truncation tokens interruption and issues`() = runBlocking {
        val parentChat = "parity-chat-${UUID.randomUUID()}".also { createdChats += it }
        val key = NativeCore.sha256Digest(parentChat.toByteArray(Charsets.UTF_8)).toHexString()
        val parentDir = File(folder.root, "subagent_records/$key").apply { mkdirs() }

        val longTask = "T".repeat(260)
        val longResult = "R".repeat(300)
        val doneRecord = ChildRunRecord(
            id = "done_1",
            parentChatId = parentChat,
            parentRunId = "run_1",
            name = "Worker Done",
            task = longTask,
            context = "ctx ".repeat(500),
            config = ChildRunConfig(
                model = "gpt-5",
                approvalMode = ApprovalMode.DENY,
                allowedTools = listOf("read_file"),
                allowedActions = mapOf("shell" to listOf("status")),
                maxToolRounds = 4,
                timeoutSeconds = 60,
            ),
            status = SubagentStatus.COMPLETED,
            messages = listOf(
                StoredMessage(id = "u0", role = Roles.USER, text = "huge ".repeat(2000), promptTokens = 500, timestamp = 1000L),
                StoredMessage(
                    id = "a1",
                    role = Roles.ASSISTANT,
                    text = "answer ".repeat(2000),
                    model = "gpt-5",
                    promptTokens = 100,
                    completionTokens = 50,
                    reasoningTokens = 12,
                    cachedTokens = 5,
                    timestamp = 2000L,
                ),
                StoredMessage(
                    id = "a2",
                    role = Roles.ASSISTANT,
                    text = "second",
                    model = "claude-4",
                    promptTokens = 40,
                    completionTokens = 10,
                    timestamp = 3000L,
                ),
            ),
            result = longResult,
            createdAt = 1000L,
            updatedAt = 3000L,
            finishedAt = 3000L,
        )
        val runningRecord = ChildRunRecord(
            id = "running_1",
            parentChatId = parentChat,
            parentRunId = "run_2",
            name = "Interrupted Worker",
            task = "in flight",
            context = "",
            config = ChildRunConfig(model = "m2"),
            status = SubagentStatus.RUNNING,
            messages = listOf(
                StoredMessage(id = "a3", role = Roles.ASSISTANT, text = "partial", model = "m2", promptTokens = 10, completionTokens = 5, timestamp = 4000L),
            ),
            createdAt = 3500L,
            updatedAt = 4000L,
        )
        File(parentDir, "done_1.json").writeText(json.encodeToString(ChildRunRecord.serializer(), doneRecord))
        File(parentDir, "running_1.json").writeText(json.encodeToString(ChildRunRecord.serializer(), runningRecord))
        File(parentDir, "corrupt_1.json").writeText("{ broken json")
        File(parentDir, "mismatch_1.json").writeText(
            json.encodeToString(ChildRunRecord.serializer(), doneRecord.copy(id = "other_id")),
        )

        // First test usageSources while records are still only on disk
        val firstUsage = SubagentRecords.usageSources(folder.root, setOf(parentChat), emptyMap())
        assertTrue(firstUsage.issues.any { it.contains("部分子对话无法读取") })
        val doneSource = firstUsage.sources.first { it.key == "child/$parentChat/done_1" }
        assertNotNull(doneSource.messages)
        assertEquals(3, doneSource.messages!!.size)
        val asstMessages = doneSource.messages!!.filter { it.role == Roles.ASSISTANT }
        assertEquals(2, asstMessages.size)
        assertEquals(100, asstMessages[0].promptTokens)
        assertEquals(50, asstMessages[0].completionTokens)
        assertEquals("gpt-5", asstMessages[0].model)
        assertEquals(40, asstMessages[1].promptTokens)
        assertEquals(10, asstMessages[1].completionTokens)
        assertEquals("claude-4", asstMessages[1].model)

        // Re-scan with matching stamp short-circuits messages to null
        val cachedUsage = SubagentRecords.usageSources(
            folder.root,
            setOf(parentChat),
            mapOf(doneSource.key to doneSource.stamp),
        )
        assertNull(cachedUsage.sources.first { it.key == doneSource.key }.messages)

        // Load summaries into SubagentRecords
        SubagentRecords.load(parentChat, folder.root)
        val summaries = SubagentRecords.summaries(parentChat).first()
        assertEquals(listOf("done_1", "running_1"), summaries.map { it.id })

        val doneSummary = summaries[0]
        assertEquals(SubagentStatus.COMPLETED, doneSummary.status)
        assertEquals(longTask.take(240), doneSummary.task)
        assertEquals(longResult.take(240), doneSummary.result)
        assertEquals(200, doneSummary.totalTokens)
        assertEquals(doneRecord.config, doneSummary.config)
        assertEquals(3000L, doneSummary.finishedAt)

        val interruptedSummary = summaries[1]
        assertEquals(SubagentStatus.CANCELLED, interruptedSummary.status)
        assertEquals("应用已重启，子任务未继续运行。", interruptedSummary.statusLine)
        assertEquals(15, interruptedSummary.totalTokens)
    }
}

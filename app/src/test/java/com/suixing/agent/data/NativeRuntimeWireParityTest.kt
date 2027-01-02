package com.suixing.agent.data

import com.suixing.agent.agent.ChildRunRecord
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.NativeCore
import com.suixing.agent.terminal.TerminalInfo
import com.suixing.agent.tools.Schema
import com.suixing.agent.tools.ToolSpec
import com.suixing.agent.ui.chat.SlashCommand
import com.suixing.agent.ui.chat.filterSlashCommandCandidates
import com.suixing.agent.ui.chat.parseSlashCommand
import com.suixing.agent.ui.chat.slashArguments
import com.suixing.agent.ui.chat.slashCommandToken
import com.suixing.agent.ui.chat.slashSuggestions
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeRuntimeWireParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val jsonDefaults = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonNoDefaults = Json { ignoreUnknownKeys = true }

    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (ch in value) out.putChar(ch)
    }

    private fun toBuffer(raw: ByteBuffer, direct: Boolean): ByteBuffer {
        val len = raw.remaining()
        val out = if (direct) ByteBuffer.allocateDirect(len) else ByteBuffer.allocate(len)
        out.order(ByteOrder.LITTLE_ENDIAN)
        out.put(raw)
        out.flip()
        return out
    }

    private fun writeStoredMessage(out: ByteBuffer, msg: StoredMessage) {
        var presence = 0
        if (msg.text.isNotEmpty()) presence = presence or NativeRuntimeWire.MSG_BIT_TEXT
        if (msg.reasoning != null) presence = presence or NativeRuntimeWire.MSG_BIT_REASONING
        if (msg.toolName != null) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_NAME
        if (msg.toolArgs != null) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_ARGS
        if (msg.toolOutput != null) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_OUTPUT
        if (msg.toolOk != null) {
            presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_OK_PRESENT
            if (msg.toolOk) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_OK_TRUE
        }
        if (msg.toolCallId != null) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_CALL_ID
        if (msg.imageBase64 != null) presence = presence or NativeRuntimeWire.MSG_BIT_IMAGE_BASE64
        if (msg.imagesBase64.isNotEmpty()) presence = presence or NativeRuntimeWire.MSG_BIT_IMAGES_BASE64
        if (msg.toolCalls.isNotEmpty()) presence = presence or NativeRuntimeWire.MSG_BIT_TOOL_CALLS
        if (msg.runId != null) presence = presence or NativeRuntimeWire.MSG_BIT_RUN_ID
        if (msg.model.isNotEmpty()) presence = presence or NativeRuntimeWire.MSG_BIT_MODEL
        if (msg.promptTokens != 0) presence = presence or NativeRuntimeWire.MSG_BIT_PROMPT_TOKENS
        if (msg.completionTokens != 0) presence = presence or NativeRuntimeWire.MSG_BIT_COMPLETION_TOKENS
        if (msg.reasoningTokens != 0) presence = presence or NativeRuntimeWire.MSG_BIT_REASONING_TOKENS
        if (msg.cachedTokens != 0) presence = presence or NativeRuntimeWire.MSG_BIT_CACHED_TOKENS
        if (msg.elapsedMs != 0L) presence = presence or NativeRuntimeWire.MSG_BIT_ELAPSED_MS
        if (msg.firstTokenMs != 0L) presence = presence or NativeRuntimeWire.MSG_BIT_FIRST_TOKEN_MS
        if (msg.edited) presence = presence or NativeRuntimeWire.MSG_BIT_EDITED_TRUE
        if (msg.traceNote != null) presence = presence or NativeRuntimeWire.MSG_BIT_TRACE_NOTE
        if (msg.steer) presence = presence or NativeRuntimeWire.MSG_BIT_STEER_TRUE
        if (msg.fileActivities.isNotEmpty()) presence = presence or NativeRuntimeWire.MSG_BIT_FILE_ACTIVITIES
        if (msg.runElapsedMs != null) presence = presence or NativeRuntimeWire.MSG_BIT_RUN_ELAPSED_MS

        out.putInt(presence)
        writeUtf16(out, msg.id)
        writeUtf16(out, msg.role)
        out.putLong(msg.timestamp)
        if (msg.text.isNotEmpty()) writeUtf16(out, msg.text)
        msg.reasoning?.let { writeUtf16(out, it) }
        msg.toolName?.let { writeUtf16(out, it) }
        msg.toolArgs?.let { writeUtf16(out, it) }
        msg.toolOutput?.let { writeUtf16(out, it) }
        msg.toolCallId?.let { writeUtf16(out, it) }
        msg.imageBase64?.let { writeUtf16(out, it) }
        if (msg.imagesBase64.isNotEmpty()) {
            out.putInt(msg.imagesBase64.size)
            for (img in msg.imagesBase64) writeUtf16(out, img)
        }
        if (msg.toolCalls.isNotEmpty()) {
            out.putInt(msg.toolCalls.size)
            for (c in msg.toolCalls) {
                writeUtf16(out, c.id)
                writeUtf16(out, c.name)
                writeUtf16(out, c.arguments)
            }
        }
        msg.runId?.let { writeUtf16(out, it) }
        if (msg.model.isNotEmpty()) writeUtf16(out, msg.model)
        if (msg.promptTokens != 0) out.putInt(msg.promptTokens)
        if (msg.completionTokens != 0) out.putInt(msg.completionTokens)
        if (msg.reasoningTokens != 0) out.putInt(msg.reasoningTokens)
        if (msg.cachedTokens != 0) out.putInt(msg.cachedTokens)
        if (msg.elapsedMs != 0L) out.putLong(msg.elapsedMs)
        if (msg.firstTokenMs != 0L) out.putLong(msg.firstTokenMs)
        msg.traceNote?.let { writeUtf16(out, it) }
        if (msg.fileActivities.isNotEmpty()) {
            out.putInt(msg.fileActivities.size)
            for (fa in msg.fileActivities) {
                var faFlags = fa.kind.ordinal
                if (fa.addedLines != null) faFlags = faFlags or NativeRuntimeWire.FA_BIT_ADDED_LINES
                if (fa.removedLines != null) faFlags = faFlags or NativeRuntimeWire.FA_BIT_REMOVED_LINES
                if (fa.sizeBytes != null) faFlags = faFlags or NativeRuntimeWire.FA_BIT_SIZE_BYTES
                if (fa.description.isNotEmpty()) faFlags = faFlags or NativeRuntimeWire.FA_BIT_DESCRIPTION
                if (fa.previousPath != null) faFlags = faFlags or NativeRuntimeWire.FA_BIT_PREVIOUS_PATH
                out.put(faFlags.toByte())
                writeUtf16(out, fa.path)
                fa.addedLines?.let { out.putInt(it) }
                fa.removedLines?.let { out.putInt(it) }
                fa.sizeBytes?.let { out.putLong(it) }
                if (fa.description.isNotEmpty()) writeUtf16(out, fa.description)
                fa.previousPath?.let { writeUtf16(out, it) }
            }
        }
        msg.runElapsedMs?.let { out.putLong(it) }
    }

    private fun encodeChildRecordWire(rec: ChildRunRecord, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(32_768).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeRuntimeWire.MAGIC_CHILD_RECORD)
        var flags = rec.status.ordinal or (rec.config.approvalMode.ordinal shl NativeRuntimeWire.CR_APPROVAL_SHIFT)
        if (rec.liveText.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_LIVE_TEXT
        if (rec.liveReasoning.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_LIVE_REASONING
        if (rec.currentTool.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_CURRENT_TOOL
        if (rec.currentToolArgs.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_CURRENT_TOOL_ARGS
        if (rec.statusLine.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_STATUS_LINE
        if (rec.result.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_RESULT
        if (rec.finishedAt != null) flags = flags or NativeRuntimeWire.CR_BIT_FINISHED_AT
        if (rec.saveError.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_SAVE_ERROR
        if (rec.messages.isNotEmpty()) flags = flags or NativeRuntimeWire.CR_BIT_MESSAGES
        scratch.putInt(flags)

        writeUtf16(scratch, rec.id)
        writeUtf16(scratch, rec.parentChatId)
        writeUtf16(scratch, rec.parentRunId)
        writeUtf16(scratch, rec.name)
        writeUtf16(scratch, rec.task)
        writeUtf16(scratch, rec.context)
        scratch.putLong(rec.createdAt)
        scratch.putLong(rec.updatedAt)

        if (rec.liveText.isNotEmpty()) writeUtf16(scratch, rec.liveText)
        if (rec.liveReasoning.isNotEmpty()) writeUtf16(scratch, rec.liveReasoning)
        if (rec.currentTool.isNotEmpty()) writeUtf16(scratch, rec.currentTool)
        if (rec.currentToolArgs.isNotEmpty()) writeUtf16(scratch, rec.currentToolArgs)
        if (rec.statusLine.isNotEmpty()) writeUtf16(scratch, rec.statusLine)
        if (rec.result.isNotEmpty()) writeUtf16(scratch, rec.result)
        rec.finishedAt?.let { scratch.putLong(it) }
        if (rec.saveError.isNotEmpty()) writeUtf16(scratch, rec.saveError)

        val cfg = rec.config
        var cfgFlags = 0
        if (cfg.profileId.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_PROFILE_ID
        if (cfg.profileName != "跟随父任务") cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_PROFILE_NAME_CUSTOM
        if (cfg.assistantId.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_ASSISTANT_ID
        if (cfg.assistantName != "跟随父助手") cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_ASSISTANT_NAME_CUSTOM
        if (cfg.providerId.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_PROVIDER_ID
        if (cfg.model.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_MODEL
        if (cfg.allowedTools.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_ALLOWED_TOOLS
        if (cfg.allowedActions.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_ALLOWED_ACTIONS
        if (cfg.maxToolRounds != 0) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_MAX_TOOL_ROUNDS
        if (cfg.timeoutSeconds != 0) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_TIMEOUT_SECONDS
        if (cfg.extraInstructions.isNotEmpty()) cfgFlags = cfgFlags or NativeRuntimeWire.CFG_BIT_EXTRA_INSTRUCTIONS
        scratch.putInt(cfgFlags)

        if (cfg.profileId.isNotEmpty()) writeUtf16(scratch, cfg.profileId)
        if (cfg.profileName != "跟随父任务") writeUtf16(scratch, cfg.profileName)
        if (cfg.assistantId.isNotEmpty()) writeUtf16(scratch, cfg.assistantId)
        if (cfg.assistantName != "跟随父助手") writeUtf16(scratch, cfg.assistantName)
        if (cfg.providerId.isNotEmpty()) writeUtf16(scratch, cfg.providerId)
        if (cfg.model.isNotEmpty()) writeUtf16(scratch, cfg.model)
        if (cfg.allowedTools.isNotEmpty()) {
            scratch.putInt(cfg.allowedTools.size)
            for (t in cfg.allowedTools) writeUtf16(scratch, t)
        }
        if (cfg.allowedActions.isNotEmpty()) {
            scratch.putInt(cfg.allowedActions.size)
            for ((k, vals) in cfg.allowedActions) {
                writeUtf16(scratch, k)
                scratch.putInt(vals.size)
                for (v in vals) writeUtf16(scratch, v)
            }
        }
        if (cfg.maxToolRounds != 0) scratch.putInt(cfg.maxToolRounds)
        if (cfg.timeoutSeconds != 0) scratch.putInt(cfg.timeoutSeconds)
        if (cfg.extraInstructions.isNotEmpty()) writeUtf16(scratch, cfg.extraInstructions)

        if (rec.messages.isNotEmpty()) {
            scratch.putInt(rec.messages.size)
            for (m in rec.messages) writeStoredMessage(scratch, m)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeLiveDraftWire(draft: LiveDraft, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(32_768).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeRuntimeWire.MAGIC_LIVE_DRAFT)
        var flags = 0
        if (draft.reasoning != null) flags = flags or NativeRuntimeWire.LD_BIT_REASONING
        if (draft.messages.isNotEmpty()) flags = flags or NativeRuntimeWire.LD_BIT_MESSAGES
        if (draft.messageSnapshot != null) flags = flags or NativeRuntimeWire.LD_BIT_MESSAGE_SNAPSHOT
        if (draft.pendingPrompt != null) flags = flags or NativeRuntimeWire.LD_BIT_PENDING_PROMPT
        scratch.putInt(flags)
        writeUtf16(scratch, draft.chatId)
        writeUtf16(scratch, draft.runId)
        scratch.putLong(draft.at)
        writeUtf16(scratch, draft.text)
        draft.reasoning?.let { writeUtf16(scratch, it) }
        draft.messageSnapshot?.let { writeUtf16(scratch, it) }
        draft.pendingPrompt?.let { writeUtf16(scratch, it) }
        if (draft.messages.isNotEmpty()) {
            scratch.putInt(draft.messages.size)
            for (m in draft.messages) writeStoredMessage(scratch, m)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeMessageListWire(messages: List<StoredMessage>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(32_768).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeRuntimeWire.MAGIC_MSG_LIST)
        scratch.putInt(messages.size)
        for (m in messages) writeStoredMessage(scratch, m)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeTerminalListWire(items: List<TerminalInfo>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeRuntimeWire.MAGIC_TERMINAL_LIST)
        scratch.putInt(items.size)
        for (info in items) {
            var flags = 0
            if (info.pid != null) flags = flags or NativeRuntimeWire.TI_BIT_PID
            if (info.phase != "running") flags = flags or NativeRuntimeWire.TI_BIT_PHASE_CUSTOM
            if (info.ownerChatId != null) flags = flags or NativeRuntimeWire.TI_BIT_OWNER_CHAT_ID
            if (info.exitCode != null) flags = flags or NativeRuntimeWire.TI_BIT_EXIT_CODE
            if (info.note != null) flags = flags or NativeRuntimeWire.TI_BIT_NOTE
            scratch.put(flags.toByte())
            writeUtf16(scratch, info.id)
            writeUtf16(scratch, info.name)
            writeUtf16(scratch, info.kind)
            writeUtf16(scratch, info.shell)
            writeUtf16(scratch, info.cwd)
            info.pid?.let { scratch.putInt(it) }
            if (info.phase != "running") writeUtf16(scratch, info.phase)
            info.ownerChatId?.let { writeUtf16(scratch, it) }
            info.exitCode?.let { scratch.putInt(it) }
            info.note?.let { writeUtf16(scratch, it) }
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun sampleMessages(): List<StoredMessage> = listOf(
        StoredMessage(
            id = "m-user",
            role = Roles.USER,
            text = "检查长文本🚀-" + "中".repeat(80),
            imagesBase64 = listOf("aW1nMQ==", "aW1nMg=="),
            steer = true,
            edited = true,
            timestamp = 1_700_000_000_000L,
        ),
        StoredMessage(
            id = "m-asst",
            role = Roles.ASSISTANT,
            text = "执行结果\n第二行",
            reasoning = "思考过程\t细节",
            toolCalls = listOf(StoredToolCall("tc1", "read_file", "{\"path\":\"/a\"}")),
            runId = "run-1",
            model = "gpt-test",
            promptTokens = 123,
            completionTokens = 456,
            reasoningTokens = 78,
            cachedTokens = 12,
            elapsedMs = 1_250L,
            firstTokenMs = 120L,
            traceNote = "自动重试 1 次",
            timestamp = 1_700_000_001_000L,
            fileActivities = listOf(
                FileActivity(
                    path = "/workspace/a.kt",
                    kind = FileActivityKind.MODIFIED,
                    addedLines = 10,
                    removedLines = 2,
                    sizeBytes = 4096L,
                    description = "updated",
                    previousPath = "/workspace/old.kt",
                ),
            ),
            runElapsedMs = 3_400L,
        ),
        StoredMessage(
            id = "m-tool",
            role = Roles.TOOL,
            toolName = "read_file",
            toolArgs = "{\"path\":\"/a\"}",
            toolOutput = "ok",
            toolOk = true,
            toolCallId = "tc1",
            imageBase64 = "c2NyZWVu",
            timestamp = 1_700_000_002_000L,
        ),
    )

    private fun sampleChildRecord(): ChildRunRecord = ChildRunRecord(
        id = "agent_abc",
        parentChatId = "chat_parent",
        parentRunId = "run_parent",
        name = "代码审查",
        task = "审查关键模块🚀",
        context = "上下文-" + "x".repeat(96),
        config = ChildRunConfig(
            profileId = "prof-1",
            profileName = "严格审查",
            assistantId = "asst-1",
            assistantName = "主助手",
            providerId = "prov-1",
            model = "model-1",
            approvalMode = ApprovalMode.DENY,
            allowedTools = listOf("read_file", "grep_search"),
            allowedActions = linkedMapOf("shell" to listOf("ls", "git"), "fs" to emptyList()),
            maxToolRounds = 12,
            timeoutSeconds = 300,
            extraInstructions = "不要修改文件",
        ),
        status = SubagentStatus.COMPLETED,
        messages = sampleMessages(),
        liveText = "live",
        liveReasoning = "reason",
        currentTool = "grep_search",
        currentToolArgs = "{\"q\":\"foo\"}",
        statusLine = "正在调用 grep_search",
        result = "全部通过",
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_010_000L,
        finishedAt = 1_700_000_020_000L,
        saveError = "",
    )

    @Test
    fun `DirectByteBuffer and heap wire decode preserve ChildRunRecord LiveDraft MessageList TerminalInfo and Slash`() {
        val fullRecord = sampleChildRecord()
        val minimalRecord = ChildRunRecord(
            id = "agent_min",
            parentChatId = "chat_p",
            parentRunId = "run_p",
            name = "min",
            task = "t",
            context = "",
            config = ChildRunConfig(),
            createdAt = 100L,
            updatedAt = 100L,
        )
        val draftSnapshot = LiveDraft(
            chatId = "c1",
            runId = "r1",
            at = 1_700_000_000_000L,
            text = "流式正文-" + "a".repeat(80),
            reasoning = "思考中",
            messages = emptyList(),
            messageSnapshot = "c1.live-uuid.messages",
            pendingPrompt = "@prompt:目录",
        )
        val draftInline = LiveDraft(
            chatId = "c2",
            runId = "r2",
            at = 1_700_000_005_000L,
            text = "legacy",
            messages = sampleMessages(),
        )
        val terminals = listOf(
            TerminalInfo("t1", "bash", "android", "bash", "/data", pid = 4242, ownerChatId = "chat1"),
            TerminalInfo("t2", "alpine", "alpine", "sh", "/root", phase = "exited", exitCode = 0, note = "done"),
        )

        for (direct in listOf(true, false)) {
            for (rec in listOf(fullRecord, minimalRecord)) {
                val sink = NativeRuntimeWireBufferSink(NativeRuntimeWire::decodeChildRunRecordBuffer)
                sink.accept(encodeChildRecordWire(rec, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(rec, sink.result)
            }

            for (draft in listOf(draftSnapshot, draftInline)) {
                val sink = NativeRuntimeWireBufferSink(NativeRuntimeWire::decodeLiveDraftBuffer)
                sink.accept(encodeLiveDraftWire(draft, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(draft, sink.result)
            }

            for (list in listOf(sampleMessages(), emptyList())) {
                val sink = NativeRuntimeWireBufferSink(NativeRuntimeWire::decodeStoredMessageListBuffer)
                sink.accept(encodeMessageListWire(list, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(list, sink.result)
            }

            for (list in listOf(terminals, emptyList())) {
                val sink = NativeRuntimeWireBufferSink(NativeRuntimeWire::decodeTerminalSessionsBuffer)
                sink.accept(encodeTerminalListWire(list, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(list, sink.result)
            }

            // SlashJsonObject wire (MAGIC_SLASH_JSON + NativeJsonTree.element)
            val jsonScratch = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
            jsonScratch.putInt(NativeRuntimeWire.MAGIC_SLASH_JSON)
            jsonScratch.put(6) // object
            jsonScratch.putInt(3)
            writeUtf16(jsonScratch, "query")
            jsonScratch.put(3)
            writeUtf16(jsonScratch, "weather")
            writeUtf16(jsonScratch, "limit")
            jsonScratch.put(4)
            writeUtf16(jsonScratch, "3")
            writeUtf16(jsonScratch, "nested")
            jsonScratch.put(5) // array
            jsonScratch.putInt(2)
            jsonScratch.put(2) // true
            jsonScratch.put(0) // null
            jsonScratch.flip()
            val jsonSink = NativeRuntimeWireBufferSink(NativeRuntimeWire::decodeSlashJsonObjectBuffer)
            jsonSink.accept(toBuffer(jsonScratch, direct).order(ByteOrder.BIG_ENDIAN))
            val expectedObj = buildJsonObject {
                put("query", "weather")
                put("limit", 3)
                put("nested", JsonArray(listOf(JsonPrimitive(true), JsonNull)))
            }
            assertEquals(expectedObj, jsonSink.result)

            // SlashFilter wire
            val filterScratch = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            filterScratch.putInt(NativeRuntimeWire.MAGIC_SLASH_FILTER)
            filterScratch.putInt(2)
            filterScratch.putInt(3)
            filterScratch.putInt(0)
            filterScratch.flip()
            val filterSink = NativeRuntimeWireBufferSink { NativeRuntimeWire.decodeSlashFilterBuffer(it, 5, 5) }
            filterSink.accept(toBuffer(filterScratch, direct).order(ByteOrder.BIG_ENDIAN))
            assertArrayEquals(intArrayOf(3, 0), filterSink.result)
        }
    }

    @Test
    fun `wire decoders reject bad magic unknown flags trailing bytes and out-of-range indices`() {
        val badMagic = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(0x12345678).also { it.flip() }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeChildRunRecordBuffer(badMagic.duplicate()) }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeLiveDraftBuffer(badMagic.duplicate()) }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeStoredMessageListBuffer(badMagic.duplicate()) }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeTerminalSessionsBuffer(badMagic.duplicate()) }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeSlashJsonObjectBuffer(badMagic.duplicate()) }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeSlashFilterBuffer(badMagic.duplicate(), 4, 4) }

        val badFilterIdx = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeRuntimeWire.MAGIC_SLASH_FILTER)
            .putInt(1)
            .putInt(99)
            .also { it.flip() }
        assertThrows(IOException::class.java) { NativeRuntimeWire.decodeSlashFilterBuffer(badFilterIdx, 4, 4) }
    }

    @Test
    fun `packers produce exact array dimensions and expected flags`() {
        val rec = sampleChildRecord()
        val packedRec = checkNotNull(NativeRuntimeWire.packChildRunRecordEncode(rec))
        assertEquals(rec.id, packedRec.strings[0])
        assertEquals(rec.config.profileId, packedRec.strings[13])
        assertEquals(rec.config.extraInstructions, packedRec.strings[19])
        assertEquals(rec.createdAt, packedRec.longs[0])
        assertEquals(rec.updatedAt, packedRec.longs[1])
        assertEquals(rec.finishedAt, packedRec.longs[2])
        assertTrue((packedRec.ints[0] and NativeRuntimeWire.ENC_CR_FINISHED_AT_PRESENT) != 0)

        val draft = LiveDraft("c1", "r1", 42L, "hello", "think", sampleMessages(), "snap", "@prompt:目录")
        val packedDraft = checkNotNull(NativeRuntimeWire.packLiveDraftEncode(draft))
        assertEquals("c1", packedDraft.strings[0])
        assertEquals("r1", packedDraft.strings[1])
        assertEquals("hello", packedDraft.strings[2])
        assertEquals("think", packedDraft.strings[3])
        assertEquals("snap", packedDraft.strings[4])
        assertEquals("@prompt:目录", packedDraft.strings[5])
        assertEquals(42L, packedDraft.longs[0])
        assertEquals(3, packedDraft.ints[0])

        val terms = listOf(
            TerminalInfo("t1", "bash", "android", "bash", "/data", pid = 100),
            TerminalInfo("t2", "sh", "alpine", "sh", "/root", phase = "exited", exitCode = 1, note = "bye"),
        )
        val packedTerms = checkNotNull(NativeRuntimeWire.packTerminalSessionsEncode(terms))
        assertEquals(16, packedTerms.strings.size)
        assertArrayEquals(
            intArrayOf(2, NativeRuntimeWire.ENC_TI_HAS_PID, 100, NativeRuntimeWire.ENC_TI_HAS_EXIT_CODE, 1),
            packedTerms.ints,
        )
    }

    @Test
    fun `slash command parsing JSON arguments and filtering preserve exact semantics`() {
        val commands = listOf(
            "goal_read" to "read goal",
            "goal" to "set goal",
            "goal_resume" to "resume goal",
            "web_search" to "search web",
            "read_file" to "read file",
        )
        // Prefix filtering matches slashSuggestions exactly
        for (input in listOf("/", "  /", "/g", "/GOAL", "/web", "/goal arg", "plain", "\u00A0/g", "\u3000/go")) {
            assertEquals(
                "prefix parity for '$input'",
                slashSuggestions(commands, input, limit = 5),
                filterSlashCommandCandidates(commands, input, limit = 5, fuzzy = false),
            )
        }
        // Fuzzy filtering finds ordered subsequence matches
        assertEquals(
            listOf("web_search"),
            filterSlashCommandCandidates(commands, "/ws", limit = 5, fuzzy = true).map { it.first },
        )
        // Kotlin Char.isWhitespace() matches Character.isWhitespace || Character.isSpaceChar (includes \u00A0, \u2007, \u202F, \u3000)
        assertEquals(1..5, slashCommandToken("\u00A0/goal"))
        assertEquals(SlashCommand("goal", ""), parseSlashCommand("\u2007/goal"))
        assertEquals(SlashCommand("goal", "arg"), parseSlashCommand("\u202F/goal\u00A0arg\u2007"))
        assertEquals(SlashCommand("goal", "hi"), parseSlashCommand("\u3000/Goal\u3000hi\u3000"))
        // Exhaustively verify Rust is_kotlin_whitespace_u16 table matches Kotlin Char.isWhitespace() for all 65536 BMP chars
        for (code in 0..0xFFFF) {
            val expected = code in 0x0009..0x000D ||
                code in 0x001C..0x0020 ||
                code == 0x00A0 ||
                code == 0x1680 ||
                code in 0x2000..0x200A ||
                code == 0x2028 ||
                code == 0x2029 ||
                code == 0x202F ||
                code == 0x205F ||
                code == 0x3000
            assertEquals("BMP whitespace parity for U+%04X".format(code), expected, code.toChar().isWhitespace())
        }

        val search = ToolSpec(
            name = "web_search",
            description = "",
            parameters = Schema.objectOf(listOf("query" to Schema.string("")), required = listOf("query")),
        )
        assertEquals(
            "{\"query\":\"abc\",\"limit\":5}",
            slashArguments(search, "{\"query\":\"abc\",\"limit\":5}").toString(),
        )
        assertNull(slashArguments(search, "{invalid"))
        assertNull(slashArguments(search, "{}{}"))
        assertEquals("{\"query\":\"[1,2,3]\"}", slashArguments(search, "[1,2,3]").toString())
    }

    @Test
    fun `native roundtrip matches kotlinx serialization byte-for-byte when native library is loaded`() {
        assumeTrue(NativeCore.available)

        val rec = sampleChildRecord()
        val expectedRecJson = jsonDefaults.encodeToString(ChildRunRecord.serializer(), rec).toByteArray(Charsets.UTF_8)
        val nativeRecBytes = checkNotNull(NativeRuntimeWire.encodeChildRunRecord(rec))
        assertArrayEquals(expectedRecJson, nativeRecBytes)
        val decodedRec = NativeRuntimeWire.decodeChildRunRecord(nativeRecBytes)
        assertTrue(decodedRec is NativeRuntimeWire.DecodeResult.Loaded)
        assertEquals(rec, (decodedRec as NativeRuntimeWire.DecodeResult.Loaded).value)

        val recFile = File(tmp.root, "child.json").apply { writeBytes(nativeRecBytes) }
        val readRec = NativeRuntimeWire.readChildRunRecord(recFile)
        assertTrue(readRec is NativeRuntimeWire.ReadResult.Loaded)
        assertEquals(rec, (readRec as NativeRuntimeWire.ReadResult.Loaded).value)

        val draft = LiveDraft("c1", "r1", 1234L, "hello\nworld", "think", sampleMessages(), null)
        val expectedDraftJson = jsonDefaults.encodeToString(LiveDraft.serializer(), draft).toByteArray(Charsets.UTF_8)
        val nativeDraftBytes = checkNotNull(NativeRuntimeWire.encodeLiveDraft(draft))
        assertArrayEquals(expectedDraftJson, nativeDraftBytes)
        val decodedDraft = NativeRuntimeWire.decodeLiveDraft(nativeDraftBytes)
        assertEquals(draft, (decodedDraft as NativeRuntimeWire.DecodeResult.Loaded).value)

        val msgs = sampleMessages()
        val expectedMsgsJson = jsonDefaults.encodeToString(ListSerializer(StoredMessage.serializer()), msgs)
            .toByteArray(Charsets.UTF_8)
        val nativeMsgsBytes = checkNotNull(NativeRuntimeWire.encodeStoredMessageList(msgs))
        assertArrayEquals(expectedMsgsJson, nativeMsgsBytes)
        val decodedMsgs = NativeRuntimeWire.decodeStoredMessageList(nativeMsgsBytes)
        assertEquals(msgs, (decodedMsgs as NativeRuntimeWire.DecodeResult.Loaded).value)

        val terms = listOf(
            TerminalInfo("t1", "bash", "android", "bash", "/data", pid = 42, ownerChatId = "c1"),
            TerminalInfo("t2", "sh", "alpine", "sh", "/root", phase = "exited", exitCode = 0, note = "ok"),
        )
        val expectedTermsJson = jsonNoDefaults.encodeToString(terms).toByteArray(Charsets.UTF_8)
        val nativeTermsBytes = checkNotNull(NativeRuntimeWire.encodeTerminalSessions(terms))
        assertArrayEquals(expectedTermsJson, nativeTermsBytes)
        val decodedTerms = NativeRuntimeWire.decodeTerminalSessions(nativeTermsBytes)
        assertEquals(terms, (decodedTerms as NativeRuntimeWire.DecodeResult.Loaded).value)
    }
}

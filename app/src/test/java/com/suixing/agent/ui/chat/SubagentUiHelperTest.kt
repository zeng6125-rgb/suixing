package com.suixing.agent.ui.chat

import com.suixing.agent.agent.ChildRunRecord
import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SubagentUiHelperTest {
    @Test fun `extractSubagentRefs parses spawn_agent and wait_agents arrays cleanly`() {
        val spawnJson = """[{"id":"agent_111","name":"代码审查","status":"queued"}]"""
        assertEquals(listOf("agent_111" to "代码审查"), extractSubagentRefs("spawn_agent", spawnJson))

        val waitJson = """[{"id":"agent_111","name":"代码审查","status":"completed"},{"id":"agent_222","name":"文档检查","status":"failed"},{"id":"agent_111","name":"重复","status":"completed"}]"""
        assertEquals(
            listOf("agent_111" to "代码审查", "agent_222" to "文档检查"),
            extractSubagentRefs("wait_agents", waitJson),
        )

        assertEquals(emptyList<Pair<String, String>>(), extractSubagentRefs("read_file", spawnJson))
        assertEquals(emptyList<Pair<String, String>>(), extractSubagentRefs("wait_agents", "not json"))
    }

    @Test fun `formatSubagentSummaryMeta renders non-empty fields concisely`() {
        val summary = ChildRunSummary(
            id = "agent_1",
            parentChatId = "chat",
            parentRunId = "run",
            name = "分析",
            status = SubagentStatus.COMPLETED,
            result = "done",
            config = ChildRunConfig(model = "deepseek-chat", profileName = "默认审查"),
            createdAt = 1_000L,
            updatedAt = 3_500L,
            finishedAt = 3_500L,
            totalTokens = 420,
        )
        assertEquals("deepseek-chat · 默认审查 · 2.5s · 420 tokens", formatSubagentSummaryMeta(summary))

        val defaultProfile = ChildRunSummary(
            id = "agent_2",
            parentChatId = "chat",
            parentRunId = "run",
            name = "默认",
            status = SubagentStatus.QUEUED,
            result = "",
            config = ChildRunConfig(),
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals("跟随父任务", formatSubagentSummaryMeta(defaultProfile))

        val minimal = defaultProfile.copy(config = ChildRunConfig(profileName = ""))
        assertEquals("", formatSubagentSummaryMeta(minimal))
    }

    @Test fun `subagent viewer settings slice ignores unrelated settings and tracks displayed fields`() {
        val matching = Assistant(id = "a1", name = "审查员", avatar = "🔍", avatarPath = "/tmp/a1.png")
        val other = Assistant(id = "a2", name = "其它", avatar = "✨")
        val base = AppSettings(assistants = listOf(matching, other))
        val slice = base.toSubagentViewerSettings("a1")

        // Unrelated settings writes must not invalidate SubagentTranscriptList.
        val unrelated = base.copy(
            model = "other-model",
            apiKey = "secret",
            consoleWidthDp = 360,
            consoleHeightDp = 240,
            floatingConsole = !base.floatingConsole,
            asrModel = "whisper-large",
            assistants = listOf(matching, other.copy(avatar = "🎯")),
        )
        assertEquals(slice, unrelated.toSubagentViewerSettings("a1"))

        // Fields read by SubagentTranscriptList / SubagentTranscriptRow must change the slice.
        assertNotEquals(slice, base.copy(autoFollow = !base.autoFollow).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(showTimestamps = !base.showTimestamps).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(showReasoning = !base.showReasoning).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(expandTools = !base.expandTools).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(assistantCard = !base.assistantCard).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(bubbleWidth = if (base.bubbleWidth == 0) 1 else 0).toSubagentViewerSettings("a1"))
        assertNotEquals(slice, base.copy(assistants = listOf(matching.copy(avatar = "🧪"), other)).toSubagentViewerSettings("a1"))
    }

    @Test fun `subagent footer and details projections stay unchanged during live token streaming`() {
        val messages = listOf(StoredMessage("u1", Roles.USER, "task"))
        val base = ChildRunRecord(
            id = "child_1",
            parentChatId = "chat",
            parentRunId = "run",
            name = "分析",
            task = "task",
            context = "ctx",
            config = ChildRunConfig(model = "m1"),
            status = SubagentStatus.RUNNING,
            messages = messages,
            liveText = "hello",
            liveReasoning = "thinking",
            currentTool = "read_file",
            currentToolArgs = "{\"path\":\"a.kt\"}",
            statusLine = "运行中",
        )
        val streamed = base.copy(
            liveText = "hello world, more tokens arriving",
            liveReasoning = "thinking deeper",
            currentTool = "grep_files",
            currentToolArgs = "{\"query\":\"foo\"}",
            updatedAt = base.updatedAt + 50L,
        )

        assertEquals(base.toSubagentFooterState(), streamed.toSubagentFooterState())
        assertEquals(base.toSubagentDetailsState(), streamed.toSubagentDetailsState())

        assertNotEquals(base.toSubagentFooterState(), base.copy(statusLine = "已完成").toSubagentFooterState())
        assertNotEquals(base.toSubagentFooterState(), base.copy(saveError = "disk full").toSubagentFooterState())
        assertNotEquals(base.toSubagentFooterState(), base.copy(status = SubagentStatus.COMPLETED, result = "done").toSubagentFooterState())
        assertNotEquals(base.toSubagentDetailsState(), base.copy(status = SubagentStatus.FAILED, result = "err").toSubagentDetailsState())
    }
}

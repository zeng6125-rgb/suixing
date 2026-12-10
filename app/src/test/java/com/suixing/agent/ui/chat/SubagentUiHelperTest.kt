package com.suixing.agent.ui.chat

import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.data.ChildRunConfig
import org.junit.Assert.assertEquals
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
}

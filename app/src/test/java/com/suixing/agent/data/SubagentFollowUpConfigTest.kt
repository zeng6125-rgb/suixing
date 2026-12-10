package com.suixing.agent.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentFollowUpConfigTest {
    private val primaryProvider = ProviderConfig(
        id = "primary",
        name = "主力",
        baseUrl = "https://primary.example/v1",
        apiKey = "secret-primary",
        enabled = listOf("main-model"),
    )
    private val reviewProvider = ProviderConfig(
        id = "review",
        name = "审查",
        baseUrl = "https://review.example/v1",
        apiKey = "secret-review",
        enabled = listOf("review-model"),
    )
    private val reviewer = Assistant(
        id = "assistant_review",
        name = "审查助手",
        systemPrompt = "你专注代码审查。",
        providerId = "review",
        model = "review-model",
    )

    @Test fun `rehydrates credentials assistant and enforces strict parent bounds`() {
        val parent = AppSettings(
            baseUrl = primaryProvider.baseUrl,
            apiKey = primaryProvider.apiKey,
            model = "main-model",
            providers = listOf(primaryProvider, reviewProvider),
            assistants = listOf(reviewer),
            approvalMode = ApprovalMode.ASK,
            maxToolRounds = 8,
            requestHeaders = mapOf("X-Parent" to "1"),
        )
        val stored = ChildRunConfig(
            assistantId = reviewer.id,
            assistantName = reviewer.name,
            providerId = reviewProvider.id,
            model = "review-model",
            approvalMode = ApprovalMode.AUTO,
            maxToolRounds = 20,
            timeoutSeconds = 120,
            extraInstructions = "只读分析，不修改文件",
            allowedTools = listOf("read_file"),
        )

        val resolved = parent.resolveSubagentConfigFromChildConfig(stored)

        assertEquals(ApprovalMode.ASK, resolved.config.approvalMode)
        assertEquals(8, resolved.config.maxToolRounds)
        assertEquals(reviewProvider.apiKey, resolved.settings.apiKey)
        assertEquals(reviewProvider.baseUrl, resolved.settings.baseUrl)
        assertEquals("review-model", resolved.settings.model)
        assertEquals(emptyMap<String, String>(), resolved.settings.requestHeaders)
        assertTrue(resolved.settings.systemPrompt.contains("你专注代码审查。"))
        assertTrue(resolved.settings.systemPrompt.contains("只读分析，不修改文件"))
    }

    @Test fun `fails when explicit provider model was disabled in current settings`() {
        val parent = AppSettings(
            baseUrl = primaryProvider.baseUrl,
            apiKey = primaryProvider.apiKey,
            model = "main-model",
            providers = listOf(primaryProvider, reviewProvider.copy(enabled = emptyList())),
        )
        val stored = ChildRunConfig(
            providerId = reviewProvider.id,
            model = "review-model",
            approvalMode = ApprovalMode.AUTO,
        )

        val failure = assertThrows(IllegalStateException::class.java) {
            parent.resolveSubagentConfigFromChildConfig(stored)
        }
        assertTrue(failure.message.orEmpty().contains("未启用"))
    }

    @Test fun `falls back to enabled provider matching model name when providerId is blank`() {
        val parent = AppSettings(
            baseUrl = primaryProvider.baseUrl,
            apiKey = primaryProvider.apiKey,
            model = "main-model",
            providers = listOf(primaryProvider, reviewProvider),
            requestHeaders = mapOf("X-Trace" to "yes"),
        )
        val stored = ChildRunConfig(
            assistantId = "deleted_assistant",
            assistantName = "旧助手",
            providerId = "",
            model = "review-model",
            approvalMode = ApprovalMode.AUTO,
        )

        val resolved = parent.resolveSubagentConfigFromChildConfig(stored)

        assertEquals("review", resolved.config.providerId)
        assertEquals("review-model", resolved.settings.model)
        assertEquals(reviewProvider.apiKey, resolved.settings.apiKey)
    }

    @Test fun `keeps parent headers only when child targets same connection`() {
        val parent = AppSettings(
            baseUrl = primaryProvider.baseUrl,
            apiKey = primaryProvider.apiKey,
            model = "main-model",
            providers = listOf(primaryProvider),
            requestHeaders = mapOf("X-Custom" to "parent"),
        )
        val stored = ChildRunConfig(
            providerId = primaryProvider.id,
            model = "main-model",
            approvalMode = ApprovalMode.AUTO,
        )

        val resolved = parent.resolveSubagentConfigFromChildConfig(stored)

        assertEquals(mapOf("X-Custom" to "parent"), resolved.settings.requestHeaders)
    }
}

package com.suixing.agent.agent

import android.content.Context
import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.capability.CapabilityState
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.MemoryEntry
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.StoredToolCall
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.data.WireSanitize
import com.suixing.agent.llm.AssistantTurn
import com.suixing.agent.llm.ChatMessage
import com.suixing.agent.llm.LlmClient
import com.suixing.agent.skills.Skill
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.tools.ToolRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubagentContinuationHardeningTest {
    @get:Rule val temporary = TemporaryFolder()

    private val createdChats = CopyOnWriteArrayList<String>()
    private val capabilities = mockk<CapabilityHub> { every { state } returns MutableStateFlow(CapabilityState()) }
    private val skills = mockk<SkillStore> {
        coEvery { listHeaders() } returns emptyList<Skill>()
        every { catalog(any()) } returns ""
    }
    private val memory = mockk<MemoryStore> { every { entries } returns MutableStateFlow(emptyMap<String, MemoryEntry>()) }
    private val profile = mockk<UserProfileStore> { every { text } returns MutableStateFlow("") }

    private fun emptyRegistry(): ToolRegistry =
        ToolRegistry::class.java.getDeclaredConstructor().let { ctor ->
            ctor.isAccessible = true
            ctor.newInstance()
        }

    @Before fun bindCoreContext() {
        val context = mockk<Context> { every { filesDir } returns temporary.root }
        mockkObject(Core)
        every { Core.appContext } returns context
    }

    @After fun cleanupSubagentRecords() = runBlocking {
        try {
            createdChats.forEach { SubagentRecords.delete(it) }
        } finally {
            unmockkObject(Core)
        }
    }

    @Test fun `evicted records reload via AtomicFiles and coalesce concurrent continuation loads`() = runBlocking {
        val parentChat = "coalesce-${UUID.randomUUID()}".also { createdChats += it }
        val ids = (0 until 8).map { idx ->
            val id = "evict_${idx}_${UUID.randomUUID().toString().take(8)}"
            SubagentRecords.createStandalone(
                id = id,
                parentChatId = parentChat,
                parentRunId = "run-$idx",
                name = "Worker $idx",
                task = "Task $idx",
                context = "",
                config = ChildRunConfig(model = "m1"),
            )
            SubagentRecords.update(id, SubagentStatus.COMPLETED, "done $idx")
            SubagentRecords.terminated(id)
            id
        }
        SubagentRecords.flush(parentChat)

        val targetId = ids.first()
        val flow = SubagentRecords.record(targetId)
        val (snapA, snapB, observedRecord) = withTimeout(5_000) {
            listOf(
                async(Dispatchers.Default) { SubagentRecords.snapshotForContinuation(parentChat, targetId, temporary.root) },
                async(Dispatchers.Default) { SubagentRecords.snapshotForContinuation(parentChat, targetId, temporary.root) },
                async(Dispatchers.Default) { flow.first { it != null } },
            ).awaitAll()
        }
        assertNotNull(snapA)
        assertNotNull(snapB)
        assertNotNull(observedRecord)
        assertEquals("Task 0", snapA!!.task)
        assertEquals("Task 0", snapB!!.task)
    }

    @Test fun `reopenForContinuation repairs unanswered tool calls before replay`() = runBlocking {
        val parentChat = "repair-${UUID.randomUUID()}".also { createdChats += it }
        val id = "dangling_${UUID.randomUUID()}"
        SubagentRecords.createStandalone(
            id = id,
            parentChatId = parentChat,
            parentRunId = "run-1",
            name = "Interrupted",
            task = "check files",
            context = "",
            config = ChildRunConfig(model = "m1"),
        )
        SubagentRecords.complete(
            id,
            listOf(
                StoredMessage(id = "${id}_input", role = Roles.USER, text = "check files"),
                StoredMessage(
                    id = "a1",
                    role = Roles.ASSISTANT,
                    text = "opening file",
                    toolCalls = listOf(StoredToolCall("c_open", "read_file", "{\"path\":\"a.txt\"}")),
                ),
            ),
        )
        SubagentRecords.update(id, SubagentStatus.CANCELLED, "子任务已取消")
        SubagentRecords.terminated(id)

        val reopened = SubagentRecords.reopenForContinuation(parentChat, id, null, temporary.root)!!
        val repairedTool = reopened.messages.single { it.role == Roles.TOOL && it.toolCallId == "c_open" }
        assertEquals(INTERRUPTED_TOOL_OUTPUT, repairedTool.toolOutput)

        val sanitized = WireSanitize.apply(reopened.messages)
        assertTrue(sanitized.any { it.id == "a1" && it.text == "opening file" })
        assertTrue(sanitized.any { it.id == repairedTool.id && it.toolCallId == "c_open" })
    }

    @Test fun `continueSubagent validates config before mutating and synthesizes user retry turn`() = runBlocking {
        val parentChat = "validate-retry-${UUID.randomUUID()}".also { createdChats += it }
        val id = "child_${UUID.randomUUID()}"
        val provider = ProviderConfig(
            id = "review",
            name = "Review",
            baseUrl = "https://review.example/v1",
            apiKey = "k-review",
            enabled = listOf("review-model"),
        )
        SubagentRecords.createStandalone(
            id = id,
            parentChatId = parentChat,
            parentRunId = "run-1",
            name = "Review Task",
            task = "review changes",
            context = "",
            config = ChildRunConfig(providerId = "review", model = "review-model", approvalMode = ApprovalMode.AUTO),
        )
        SubagentRecords.complete(
            id,
            listOf(
                StoredMessage(id = "${id}_input", role = Roles.USER, text = "review changes"),
                StoredMessage(id = "partial_asst", role = Roles.ASSISTANT, text = "partial analysis"),
            ),
        )
        SubagentRecords.update(id, SubagentStatus.FAILED, "upstream 429")
        SubagentRecords.terminated(id)

        val disabledSettings = AppSettings(
            baseUrl = provider.baseUrl,
            apiKey = provider.apiKey,
            model = "review-model",
            providers = listOf(provider.copy(enabled = emptyList())),
            approvalMode = ApprovalMode.AUTO,
        )
        val engineWithDisabled = AgentEngine(llm = mockk())
        var failure: IllegalStateException? = null
        try {
            engineWithDisabled.continueSubagent(
                parentChatId = parentChat,
                parentTitle = "Main",
                childId = id,
                followUpText = "please finish",
                settings = disabledSettings,
                registry = emptyRegistry(),
                capabilities = capabilities,
                skills = skills,
                memory = memory,
                profile = profile,
                gate = ApprovalGate(),
            )
        } catch (err: IllegalStateException) {
            failure = err
        }
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("未启用"))
        val untouched = SubagentRecords.record(id).first { it != null }!!
        assertEquals(SubagentStatus.FAILED, untouched.status)
        assertEquals("upstream 429", untouched.result)
        assertTrue(untouched.messages.none { it.text == "please finish" })

        val seenMessages = CompletableDeferred<List<ChatMessage>>()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val messages = secondArg<List<ChatMessage>>()
                seenMessages.complete(messages.toList())
                AssistantTurn("final answer", emptyList(), "stop")
            }
        }
        val enabledSettings = AppSettings(
            baseUrl = provider.baseUrl,
            apiKey = provider.apiKey,
            model = "review-model",
            providers = listOf(provider),
            approvalMode = ApprovalMode.AUTO,
        )
        val engine = AgentEngine(llm = client)
        engine.continueSubagent(
            parentChatId = parentChat,
            parentTitle = "Main",
            childId = id,
            followUpText = null,
            settings = enabledSettings,
            registry = emptyRegistry(),
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
        )
        val wire = withTimeout(5_000) { seenMessages.await() }
        assertEquals(Roles.USER, wire.last().role)
        val finished = withTimeout(5_000) {
            SubagentRecords.record(id).first { it?.status == SubagentStatus.COMPLETED }!!
        }
        assertEquals("final answer", finished.result)
    }
}

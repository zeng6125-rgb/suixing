package com.suixing.agent.agent

import android.content.Context
import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.capability.CapabilityState
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.MemoryEntry
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.SubagentModelSelection
import com.suixing.agent.data.SubagentProfile
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.llm.AssistantTurn
import com.suixing.agent.llm.ChatMessage
import com.suixing.agent.llm.LlmClient
import com.suixing.agent.llm.ToolCallRequest
import com.suixing.agent.skills.Skill
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.tools.ToolGroup
import com.suixing.agent.tools.ToolRegistry
import com.suixing.agent.tools.ToolResult
import com.suixing.agent.tools.ToolSpec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubagentSteerAndLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()

    private val createdChats = CopyOnWriteArrayList<String>()
    private val capabilities = mockk<CapabilityHub> { every { state } returns MutableStateFlow(CapabilityState()) }
    private val skills = mockk<SkillStore> {
        coEvery { listHeaders() } returns emptyList<Skill>()
        every { catalog(any()) } returns ""
    }
    private val memory = mockk<MemoryStore> { every { entries } returns MutableStateFlow(emptyMap<String, MemoryEntry>()) }
    private val profile = mockk<UserProfileStore> { every { text } returns MutableStateFlow("") }

    private fun testRegistry(vararg extra: ToolGroup): ToolRegistry =
        ToolRegistry::class.java.getDeclaredConstructor().let { ctor ->
            ctor.isAccessible = true
            ctor.newInstance()
        }.also { registry -> extra.forEach(registry::add) }

    private fun testSettings(): AppSettings {
        val provider = ProviderConfig(
            id = "p1",
            name = "Test",
            baseUrl = "https://example.test/v1",
            apiKey = "test-key",
            enabled = listOf("test-model"),
        )
        return AppSettings(
            baseUrl = provider.baseUrl,
            apiKey = provider.apiKey,
            model = "test-model",
            providers = listOf(provider),
            approvalMode = ApprovalMode.AUTO,
            subagentsEnabled = true,
            maxToolRounds = 10,
        )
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

    @Test fun `buildSystemPrompt lists steer_agent and subagent templates only when enabled`() {
        val profiles = (1..14).map { idx ->
            SubagentProfile(
                id = "prof_$idx",
                name = "模板$idx",
                assistantId = if (idx == 1) "a1" else "",
                model = if (idx == 1) SubagentModelSelection("p1", "review-model") else null,
                allowedTools = if (idx == 1) listOf("read_file", "grep") else emptyList(),
                extraInstructions = if (idx == 1) "line1\nline2" else "",
            )
        }
        val settings = AppSettings(
            subagentsEnabled = true,
            approvalMode = ApprovalMode.AUTO,
            assistants = listOf(Assistant(id = "a1", name = "审查专家")),
            subagentProfiles = profiles,
            defaultSubagentProfileId = "prof_1",
        )
        val visible = buildSystemPrompt(settings, testRegistry(), "", emptyMap(), "", "", false)
        assertTrue(visible.contains("steer_agent"))
        assertTrue(visible.contains("Available subagent templates"))
        assertTrue(visible.contains("- prof_1: 模板1 (default, assistant=审查专家, model=review-model, 2 tools, note=line1 line2)"))
        assertTrue(visible.contains("- prof_2: 模板2 (text-only)"))
        assertFalse(visible.contains("prof_13"))

        val hidden = buildSystemPrompt(
            settings,
            testRegistry().excluding(setOf("spawn_agent")),
            "",
            emptyMap(),
            "",
            "",
            false,
        )
        assertFalse(hidden.contains("steer_agent"))
        assertFalse(hidden.contains("Available subagent templates"))
    }

    @Test fun `SubagentPool steer queues while waiting, delivers live, and validates state`() = runBlocking {
        val blockerGate = CompletableDeferred<Unit>()
        val childGate = CompletableDeferred<Unit>()
        val delivered = CopyOnWriteArrayList<String>()
        lateinit var pool: SubagentPool
        pool = SubagentPool(this, parallelism = 1) { task ->
            if (task.name == "blocker") {
                blockerGate.await()
                "blocker-done"
            } else {
                val queued = pool.attachSteer(task.id) { line ->
                    delivered += "live:$line"
                    true
                }
                delivered += queued.map { "queued:$it" }
                childGate.await()
                pool.detachSteer(task.id)
                "child-done"
            }
        }
        try {
            pool.spawn("hold slot", name = "blocker")
            val queuedSnap = pool.spawn("worker task", name = "worker")
            assertEquals(SubagentStatus.QUEUED, queuedSnap.status)

            pool.steer(queuedSnap.id, "  focus on edge cases  ")
            assertThrows(IllegalArgumentException::class.java) { pool.steer(queuedSnap.id, "   ") }

            blockerGate.complete(Unit)
            withTimeout(3000) {
                while (pool.snapshots().first { it.id == queuedSnap.id }.status != SubagentStatus.RUNNING) {
                    kotlinx.coroutines.delay(10)
                }
            }
            val liveResult = pool.execute(
                "steer_agent",
                Json.parseToJsonElement("""{"id":"${queuedSnap.id}","message":"add summary"}""").jsonObject,
            )
            assertTrue(liveResult.ok)
            childGate.complete(Unit)
            pool.waitFor(listOf(queuedSnap.id), timeoutMs = 3000)

            assertEquals(listOf("queued:focus on edge cases", "live:add summary"), delivered)
            val afterDone = pool.execute(
                "steer_agent",
                Json.parseToJsonElement("""{"id":"${queuedSnap.id}","message":"too late"}""").jsonObject,
            )
            assertFalse(afterDone.ok)
        } finally {
            blockerGate.complete(Unit)
            childGate.complete(Unit)
            pool.close()
        }
    }

    @Test fun `steer_agent guides live child inside AgentEngine run`() = runBlocking {
        val parentChat = "steer-parent-${UUID.randomUUID()}".also { createdChats += it }
        val inProbe = CompletableDeferred<Unit>()
        val allowProbe = CompletableDeferred<Unit>()
        val probeRegistry = testRegistry(object : ToolGroup() {
            override val specs = listOf(ToolSpec("probe", "wait for steer", JsonObject(emptyMap())))
            override suspend fun execute(name: String, args: JsonObject): ToolResult {
                inProbe.complete(Unit)
                withTimeout(5000) { allowProbe.await() }
                return ToolResult.success("probe-ok")
            }
        })

        val seenSteerText = CompletableDeferred<Boolean>()
        val parentRounds = AtomicInteger()
        val childRounds = AtomicInteger()
        var spawnedId = ""
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val messages = secondArg<List<ChatMessage>>()
                val isChild = messages.any { msg -> msg.role == Roles.SYSTEM && msg.text.contains("subagent") }
                if (!isChild) {
                    when (parentRounds.incrementAndGet()) {
                        1 -> AssistantTurn("", listOf(ToolCallRequest("s1", "spawn_agent", """{"task":"analyse","name":"worker"}""")), "tool_calls")
                        2 -> {
                            val spawnOutput = messages.last { msg -> msg.role == "tool" }.text
                            spawnedId = Json.parseToJsonElement(spawnOutput).jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
                            withTimeout(5000) { inProbe.await() }
                            AssistantTurn("", listOf(ToolCallRequest("st1", "steer_agent", """{"id":"$spawnedId","message":"include metrics"}""")), "tool_calls")
                        }
                        3 -> {
                            allowProbe.complete(Unit)
                            AssistantTurn("", listOf(ToolCallRequest("w1", "wait_agents", """{"ids":["$spawnedId"],"timeout_seconds":5}""")), "tool_calls")
                        }
                        else -> {
                            val waitOutput = messages.last { msg -> msg.role == "tool" }.text
                            AssistantTurn("Parent got: $waitOutput", emptyList(), "stop")
                        }
                    }
                } else {
                    when (childRounds.incrementAndGet()) {
                        1 -> AssistantTurn("", listOf(ToolCallRequest("p1", "probe", "{}")), "tool_calls")
                        else -> {
                            seenSteerText.complete(messages.any { msg -> msg.role == Roles.USER && msg.text.contains("include metrics") })
                            AssistantTurn("Child finished with metrics", emptyList(), "stop")
                        }
                    }
                }
            }
        }

        val engine = AgentEngine(llm = client)
        val result = engine.startRun(
            chatId = parentChat,
            title = "Main",
            history = listOf(StoredMessage(id = "u1", role = Roles.USER, text = "go")),
            settings = testSettings(),
            registry = probeRegistry,
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
            onEvent = {},
            runId = "run-steer-1",
        )
        assertTrue(withTimeout(5000) { seenSteerText.await() })
        assertTrue(result.last().text.contains("Child finished with metrics"))
    }

    @Test fun `standalone launch steer and continueSubagent work end to end`() = runBlocking {
        val parentChat = "standalone-${UUID.randomUUID()}".also { createdChats += it }
        val inProbe = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        val probeRegistry = testRegistry(object : ToolGroup() {
            override val specs = listOf(ToolSpec("probe", "probe", JsonObject(emptyMap())))
            override suspend fun execute(name: String, args: JsonObject): ToolResult {
                inProbe.complete(Unit)
                withTimeout(5000) { releaseProbe.await() }
                return ToolResult.success("probe-finished")
            }
        })
        val childCalls = AtomicInteger()
        val seenSteer = CompletableDeferred<Boolean>()
        val seenFollowUp = CompletableDeferred<Boolean>()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val messages = secondArg<List<ChatMessage>>()
                when (childCalls.incrementAndGet()) {
                    1 -> AssistantTurn("", listOf(ToolCallRequest("p1", "probe", "{}")), "tool_calls")
                    2 -> {
                        seenSteer.complete(messages.any { msg -> msg.role == Roles.USER && msg.text.contains("focus on tests") })
                        AssistantTurn("first result", emptyList(), "stop")
                    }
                    else -> {
                        val hasFirst = messages.any { msg -> msg.role == Roles.ASSISTANT && msg.text.contains("first result") }
                        val hasFollow = messages.any { msg -> msg.role == Roles.USER && msg.text.contains("check edge cases") }
                        seenFollowUp.complete(hasFirst && hasFollow)
                        AssistantTurn("second result", emptyList(), "stop")
                    }
                }
            }
        }
        val engine = AgentEngine(llm = client)
        val snap = engine.launchStandaloneSubagent(
            parentChatId = parentChat,
            parentTitle = "主对话",
            task = "audit module",
            name = "审计任务",
            settings = testSettings(),
            registry = probeRegistry,
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
        )
        withTimeout(5000) { inProbe.await() }
        assertTrue(engine.hasActiveStandaloneSubagent(parentChat))
        assertTrue(engine.steerSubagent(parentChat, snap.id, "focus on tests"))
        releaseProbe.complete(Unit)

        assertTrue(withTimeout(5000) { seenSteer.await() })
        val completed = withTimeout(5000) {
            SubagentRecords.record(snap.id).first { it?.status == SubagentStatus.COMPLETED }!!
        }
        assertEquals("first result", completed.result)
        assertFalse(engine.hasActiveStandaloneSubagent(parentChat))

        engine.continueSubagent(
            parentChatId = parentChat,
            parentTitle = "主对话",
            childId = snap.id,
            followUpText = "check edge cases",
            settings = testSettings(),
            registry = probeRegistry,
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
        )
        assertTrue(withTimeout(5000) { seenFollowUp.await() })
        val continued = withTimeout(5000) {
            SubagentRecords.record(snap.id).first { it?.status == SubagentStatus.COMPLETED && it.result == "second result" }!!
        }
        assertEquals("second result", continued.result)
    }

    @Test fun `SubagentRecords deleteRecord clearFinished and reopenForContinuation respect active guards`() = runBlocking {
        val parentChat = "records-${UUID.randomUUID()}".also { createdChats += it }
        val activeId = "active_${UUID.randomUUID()}"
        val doneId = "done_${UUID.randomUUID()}"
        val failId = "fail_${UUID.randomUUID()}"

        SubagentRecords.createStandalone(activeId, parentChat, "r1", "运行中", "task A", "", ChildRunConfig(model = "m1"))
        SubagentRecords.createStandalone(doneId, parentChat, "r2", "已完成", "task B", "", ChildRunConfig(model = "m2"))
        SubagentRecords.update(doneId, SubagentStatus.COMPLETED, "ok")
        SubagentRecords.terminated(doneId)
        SubagentRecords.createStandalone(failId, parentChat, "r3", "失败", "task C", "", ChildRunConfig(model = "m3"))
        SubagentRecords.update(failId, SubagentStatus.FAILED, "boom")
        SubagentRecords.terminated(failId)

        assertFalse(SubagentRecords.deleteRecord(parentChat, activeId, filesDir = null))
        assertNull(SubagentRecords.reopenForContinuation(parentChat, activeId, null, filesDir = null))

        val reopened = SubagentRecords.reopenForContinuation(
            parentChatId = parentChat,
            id = doneId,
            followUp = StoredMessage(id = "f1", role = Roles.USER, text = "more details"),
            filesDir = null,
        )
        assertNotNull(reopened)
        assertEquals(SubagentStatus.RUNNING, reopened!!.status)
        assertTrue(reopened.messages.any { it.id == "f1" && it.text == "more details" })
        SubagentRecords.update(doneId, SubagentStatus.COMPLETED, "ok2")
        SubagentRecords.terminated(doneId)

        val dummyDir = File(temporary.root, "custom_subagents")
        assertTrue(SubagentRecords.deleteRecord(parentChat, doneId, filesDir = dummyDir))
        val cleared = SubagentRecords.clearFinished(parentChat, filesDir = dummyDir)
        assertEquals(1, cleared)
        val remaining = SubagentRecords.summaries(parentChat).first()
        assertEquals(listOf(activeId), remaining.map { it.id })
    }

    @Test fun `partial child progress is preserved on failure and retry succeeds`() = runBlocking {
        val parentChat = "retry-parent-${UUID.randomUUID()}".also { createdChats += it }
        val calls = AtomicInteger()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                when (calls.incrementAndGet()) {
                    1 -> {
                        arg<(String) -> Unit>(3).invoke("partial draft findings")
                        throw RuntimeException("upstream timeout")
                    }
                    else -> AssistantTurn("recovered result", emptyList(), "stop")
                }
            }
        }
        val engine = AgentEngine(llm = client)
        val snap = engine.launchStandaloneSubagent(
            parentChatId = parentChat,
            parentTitle = "主对话",
            task = "retryable task",
            name = "可重试",
            settings = testSettings().copy(retryOnFailure = false),
            registry = testRegistry(),
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
        )
        val failed = withTimeout(5000) {
            SubagentRecords.record(snap.id).first { it?.status == SubagentStatus.FAILED }!!
        }
        assertTrue(failed.result.contains("upstream timeout"))
        assertTrue(failed.result.contains("部分已生成进展"))
        assertTrue(failed.result.contains("partial draft findings"))

        engine.continueSubagent(
            parentChatId = parentChat,
            parentTitle = "主对话",
            childId = snap.id,
            followUpText = null,
            settings = testSettings().copy(retryOnFailure = false),
            registry = testRegistry(),
            capabilities = capabilities,
            skills = skills,
            memory = memory,
            profile = profile,
            gate = ApprovalGate(),
        )
        val recovered = withTimeout(5000) {
            SubagentRecords.record(snap.id).first { it?.status == SubagentStatus.COMPLETED }!!
        }
        assertEquals("recovered result", recovered.result)
    }
}

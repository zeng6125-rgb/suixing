package com.suixing.agent.agent

import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.capability.CapabilityState
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.withConversationApproval
import com.suixing.agent.data.MemoryEntry
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.llm.AssistantTurn
import com.suixing.agent.llm.ChatMessage
import com.suixing.agent.llm.LlmClient
import com.suixing.agent.llm.ToolCallRequest
import com.suixing.agent.llm.Usage
import com.suixing.agent.skills.Skill
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.tools.TIER_NONE
import com.suixing.agent.tools.Tool
import com.suixing.agent.tools.ToolRegistry
import com.suixing.agent.tools.ToolResult
import com.suixing.agent.tools.ToolSpec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The multi-run audit's holes, pinned on the JVM.
 *
 * Gate half: the approval gate is a process singleton shared by every run, so its storage
 * is keyed by conversation — two runs asking at once must both stay answerable (the single
 * waiter used to hang the first run forever and lock its conversation), and stopping one
 * run must not answer another run's prompt.
 *
 * Engine half: the Android-bound collaborators (CapabilityHub hooks Shizuku in its init,
 * SkillStore and MemoryStore want a Context, ToolRegistry's only usable constructor takes
 * nine Android dependencies) are MockK stand-ins; the proxy never runs their constructors,
 * so no Android class loads. The tool the registry hands out is a real [Tool], so the
 * loop's own paths run for real. What is pinned:
 *  - a double start of one conversation runs exactly once and the live run stays
 *    registered (the lost update made a running run invisible to isRunning/cancel),
 *  - stateOf mirrors the run live and keeps its terminal value (the per-conversation
 *    flow used to sit at Idle forever),
 *  - cancelling one conversation interrupts only that run: its fake wire call is the one
 *    that gets cancelled, the other conversation keeps streaming.
 */
class ParallelRunTest {

    // ── gate ──────────────────────────────────────────────────────────────────────

    @Test
    fun `two approvals coexist and each resolves its own run`() = runBlocking {
        val gate = ApprovalGate()
        // UNDISPATCHED so each request reaches its await before the next line runs: a
        // plain async would not start until this coroutine suspends.
        val a = async(start = CoroutineStart.UNDISPATCHED) {
            gate.request("a", "run_shell", "ls", ApprovalMode.ASK)
        }
        val b = async(start = CoroutineStart.UNDISPATCHED) {
            gate.request("b", "run_shell", "rm", ApprovalMode.ASK)
        }
        assertEquals("both prompts on screen", setOf("a", "b"), gate.pending.value.keys)
        // UI must choose the oldest request even if a different map reverses iteration.
        val reversed = gate.pending.value.entries.reversed().associate { it.toPair() }
        assertEquals("a", gate.oldestPending(reversed)?.key)

        gate.resolve("a", approved = true)
        gate.resolve("b", approved = false)
        assertTrue("A was allowed", a.await())
        assertFalse("B was refused", b.await())
        assertTrue("no prompt left behind", gate.pending.value.isEmpty())
    }

    @Test
    fun `cancelling one run leaves the other prompt standing`() = runBlocking {
        val gate = ApprovalGate()
        val a = async(start = CoroutineStart.UNDISPATCHED) {
            gate.request("a", "run_shell", "ls", ApprovalMode.ASK)
        }
        val b = async(start = CoroutineStart.UNDISPATCHED) {
            gate.request("b", "run_shell", "rm", ApprovalMode.ASK)
        }

        gate.cancelPending("a")
        assertFalse("A's prompt dies as refused with its run", a.await())
        assertEquals("B's prompt survives", setOf("b"), gate.pending.value.keys)
        assertEquals("b", gate.oldestPending(gate.pending.value)?.key)
        assertFalse("B is still waiting on the user", b.isCompleted)

        gate.resolve("b", approved = true)
        assertTrue("B is answered by the user", b.await())
    }

    // ── engine ────────────────────────────────────────────────────────────────────

    private data class Deps(
        val capabilities: CapabilityHub,
        val skills: SkillStore,
        val memory: MemoryStore,
        val profile: UserProfileStore,
    )

    private fun quietDeps(): Deps = Deps(
        capabilities = mockk { every { state } returns MutableStateFlow(CapabilityState()) },
        skills = mockk {
            coEvery { listHeaders() } returns emptyList<Skill>()
            every { catalog(any()) } returns ""
        },
        memory = mockk {
            every { entries } returns MutableStateFlow(emptyMap<String, MemoryEntry>())
        },
        profile = mockk { every { text } returns MutableStateFlow("") },
    )

    private fun registryWith(tool: Tool): ToolRegistry = mockk {
        every { isHidden(any()) } returns false
        every { all() } returns listOf(tool)
        every { find(tool.spec.name) } returns tool
        every { promptSummary() } returns "- ${tool.spec.name}: test"
    }

    private fun echoTool(): Tool = object : Tool {
        override val spec = ToolSpec("echo", "echoes", JsonObject(emptyMap()))
        override val tier = TIER_NONE
        override suspend fun run(args: JsonObject) = ToolResult.success("ok")
    }

    private fun autoSettings(model: String = "deepseek-chat") =
        AppSettings().copy(approvalMode = ApprovalMode.AUTO, model = model)

    @Test fun `no skill catalog is scanned when skill reading cannot be used`() = runBlocking {
        val deps = quietDeps()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
                AssistantTurn("完成", emptyList(), "stop")
        }
        val read = object : Tool {
            override val spec = ToolSpec("skill_read", "read", JsonObject(emptyMap()))
            override val tier = TIER_NONE
            override suspend fun run(args: JsonObject) = error("must not read")
        }
        for ((mode, tool) in listOf(ApprovalMode.DENY to read, ApprovalMode.AUTO to echoTool())) {
            val result = AgentEngine(llm = client).startRun("disabled", "", listOf(StoredMessage("q", "user", "hello")),
                autoSettings().copy(approvalMode = mode, subagentsEnabled = false, autoProfile = false), registryWith(tool),
                deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(), {})
            assertEquals("完成", result.last().text)
        }
        io.mockk.coVerify(exactly = 0) { deps.skills.listHeaders() }
    }

    @Test fun `skill instructions reach only the requesting run and leave a paired history receipt`() = runBlocking {
        val deps = quietDeps()
        val skill = Skill("build", "Build", "package a project", "", "/skills/build/SKILL.md")
        coEvery { deps.skills.listHeaders() } returns listOf(skill, skill.copy(name = "Hidden", enabled = false))
        every { deps.skills.catalog(any()) } answers { com.suixing.agent.skills.catalogOf(firstArg<List<Skill>>().filter { it.enabled }) }
        var reads = 0
        val tool = object : Tool {
            override val spec = ToolSpec("skill_read", "read", JsonObject(emptyMap()))
            override val tier = TIER_NONE
            override suspend fun run(args: JsonObject): ToolResult {
                reads++
                return ToolResult.success("INSTRUCTIONS_ONLY_FOR_THIS_TASK")
            }
        }
        val requests = mutableListOf<List<ChatMessage>>()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                requests += secondArg<List<ChatMessage>>().toList()
                if (requests.size == 1) AssistantTurn("", listOf(ToolCallRequest("load", "skill_read",
                    """{"name":"build"}""")), "tool_calls") else AssistantTurn("完成", emptyList(), "stop")
            }
        }
        val engine = AgentEngine(llm = client)
        val settings = autoSettings().copy(subagentsEnabled = false, autoProfile = false)
        val history = mutableListOf(StoredMessage("q", "user", "build"))
        suspend fun send(prompt: String) = engine.startRun("skill", "skill", history, settings.copy(systemPrompt = prompt),
            registryWith(tool), deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(), {})
        val first = send("private original")
        history += first
        history += StoredMessage("q2", "user", "another task")
        val second = send("private original")
        history += second
        history += StoredMessage("q3", "user", "third task")
        val third = send("private modified")
        assertTrue("package a project" in requests.first().first().text)
        assertFalse("Hidden" in requests.first().first().text)
        assertEquals(1, reads)
        assertEquals("INSTRUCTIONS_ONLY_FOR_THIS_TASK", requests[1].last().text)
        assertEquals("load", requests[2].single { it.role == "tool" }.toolCallId)
        assertTrue(requests.drop(2).flatten().none { "INSTRUCTIONS_ONLY_FOR_THIS_TASK" in it.text })
        assertTrue(first.first().traceNote.orEmpty().contains("Build"))
        assertFalse(second.first().traceNote.orEmpty().contains("变更"))
        assertTrue(third.first().traceNote.orEmpty().contains("变更"))
        assertFalse(third.first().traceNote.orEmpty().contains("private"))
    }

    @Test fun `tool output crossing the window threshold is compacted before the next request`() = runBlocking {
        val deps = quietDeps()
        val payload = "result ".repeat(900)
        val tool = object : Tool {
            override val spec = ToolSpec("echo", "echo", JsonObject(emptyMap()))
            override val tier = TIER_NONE
            override suspend fun run(args: JsonObject) = ToolResult.success(payload)
        }
        val history = (1..6).flatMap { i ->
            listOf(StoredMessage(id = "u$i", role = "user", text = "任务 $i"),
                StoredMessage(id = "a$i", role = "assistant", text = "已完成 $i"))
        } + StoredMessage(id = "next", role = "user", text = "继续核对剩余文件")
        val requests = mutableListOf<List<ChatMessage>>()
        val client = mockk<LlmClient> {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val request = secondArg<List<ChatMessage>>().toList()
                requests += request
                when {
                    request.first().text == COMPRESS_PROMPT -> AssistantTurn("已核对早期文件", emptyList(), "stop")
                    requests.size == 1 -> AssistantTurn("", listOf(ToolCallRequest("inspect", "echo", "{}")),
                        "tool_calls", usage = Usage(promptTokens = 25_000))
                    else -> AssistantTurn("完成", emptyList(), "stop")
                }
            }
        }
        val settings = autoSettings("model").copy(modelContexts = mapOf("model" to 32_000),
            compressAtPercent = 80, autoCompress = true, subagentsEnabled = false, autoProfile = false)
        val result = AgentEngine(llm = client).startRun("long", "long", history, settings, registryWith(tool),
            deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(), {})
        assertEquals("完成", result.last().text)
        assertEquals("先处理新增工具结果带来的上下文增长", 3, requests.size)
        assertEquals(COMPRESS_PROMPT, requests[1].first().text)
        val resumed = requests.last()
        assertTrue(resumed.any { it.text == "[上下文摘要] 已核对早期文件" })
        assertTrue(resumed.any { it.role == "user" && it.text == "继续核对剩余文件" })
        assertEquals("inspect", resumed[resumed.lastIndex - 1].toolCalls.single().id)
        assertEquals("inspect", resumed.last().toolCallId)
        assertEquals(payload, resumed.last().text)
    }

    @Test
    fun `console answer snapshot keeps full paragraphs through tools and the next thinking round`() = runBlocking {
        withTimeout(10_000) {
            val firstText = CompletableDeferred<Unit>()
            val finishFirst = CompletableDeferred<Unit>()
            val toolStarted = CompletableDeferred<Unit>()
            val finishTool = CompletableDeferred<Unit>()
            val thinking = CompletableDeferred<Unit>()
            val finishThinking = CompletableDeferred<Unit>()
            val thinkingRestarted = CompletableDeferred<Unit>()
            val finishThinkingRetry = CompletableDeferred<Unit>()
            val nextText = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val retryCleared = CompletableDeferred<Unit>()
            val finishRetry = CompletableDeferred<Unit>()
            val firstAnswer = "First paragraph\n\n" + "full answer ".repeat(20) + "\nLast line"
            val nextAnswer = firstAnswer.replace("First paragraph", "Final paragraph")
            val tool = object : Tool {
                override val spec = ToolSpec("echo", "echoes", JsonObject(emptyMap()))
                override val tier = TIER_NONE
                override suspend fun run(args: JsonObject): ToolResult {
                    toolStarted.complete(Unit)
                    finishTool.await()
                    return ToolResult.success("ok")
                }
            }
            var rounds = 0
            val client = mockk<LlmClient> {
                coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    val delta = arg<(String) -> Unit>(3)
                    if (++rounds == 1) {
                        delta(firstAnswer)
                        firstText.complete(Unit)
                        finishFirst.await()
                        AssistantTurn(firstAnswer, listOf(ToolCallRequest("echo-call", "echo", "{}")), "tool_calls")
                    } else {
                        arg<(String) -> Unit>(4)("reasoning\nstill thinking")
                        thinking.complete(Unit)
                        finishThinking.await()
                        arg<() -> Unit>(7)()
                        thinkingRestarted.complete(Unit)
                        finishThinkingRetry.await()
                        delta(nextAnswer)
                        nextText.complete(Unit)
                        finish.await()
                        arg<() -> Unit>(7)()
                        retryCleared.complete(Unit)
                        finishRetry.await()
                        delta(nextAnswer)
                        AssistantTurn(nextAnswer, emptyList(), "stop")
                    }
                }
            }
            val deps = quietDeps()
            val engine = AgentEngine(llm = client)
            val committed = mutableListOf<StoredMessage>()
            val running = async(Dispatchers.Default) {
                engine.startRun("console", "Console", emptyList(),
                    autoSettings().copy(subagentsEnabled = false, autoProfile = false), registryWith(tool),
                    deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(),
                    { if (it is AgentEvent.AssistantMessage) committed += it.message })
            }
            try {
                firstText.await()
                val handle = engine.runsFlow.value.getValue("console")
                val snapshot = requireNotNull(handle.liveAnswerSnapshot())
                assertEquals(firstAnswer, snapshot.text)
                assertSame("unchanged text should reuse its snapshot", snapshot, handle.liveAnswerSnapshot())
                finishFirst.complete(Unit)
                toolStarted.await()
                assertTrue(handle.liveLine.startsWith("🔧 echo"))
                assertEquals(1, handle.liveLine.lines().size)
                assertEquals(snapshot.messageId, committed.single().id)
                assertSame(snapshot, handle.liveAnswerSnapshot())
                finishTool.complete(Unit)
                thinking.await()
                assertEquals("思考中…", handle.liveLine)
                assertSame(snapshot, handle.liveAnswerSnapshot())
                finishThinking.complete(Unit)
                thinkingRestarted.await()
                assertSame("a thinking-only retry must keep the previous answer", snapshot, handle.liveAnswerSnapshot())
                finishThinkingRetry.complete(Unit)
                nextText.await()
                val nextSnapshot = requireNotNull(handle.liveAnswerSnapshot())
                assertEquals(nextAnswer, nextSnapshot.text)
                assertNotEquals(snapshot.messageId, nextSnapshot.messageId)
                finish.complete(Unit)
                retryCleared.await()
                assertNull("a restarted round discards its abandoned answer", handle.liveAnswerSnapshot())
                assertEquals("", handle.liveLine)
                finishRetry.complete(Unit)
                val saved = running.await().last()
                assertEquals(nextAnswer, saved.text)
                assertNotEquals(nextSnapshot.messageId, saved.id)
                assertEquals(listOf(firstAnswer, nextAnswer), committed.map { it.text })
            } finally {
                finishFirst.complete(Unit)
                finishTool.complete(Unit)
                finishThinking.complete(Unit)
                finishThinkingRetry.complete(Unit)
                finish.complete(Unit)
                finishRetry.complete(Unit)
                running.cancelAndJoin()
            }
        }
    }

    @Test
    fun `an output-free immediate steer retains the previous console answer`() = runBlocking {
        withTimeout(10_000) {
            val firstText = CompletableDeferred<Unit>()
            val finishFirst = CompletableDeferred<Unit>()
            val waitingForReply = CompletableDeferred<Unit>()
            val cut = CompletableDeferred<Unit>()
            val nextRound = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val call = mockk<Call> {
                every { cancel() } answers { cut.complete(Unit) }
            }
            var rounds = 0
            val client = mockk<LlmClient> {
                coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    val delta = arg<(String) -> Unit>(3)
                    if (++rounds == 1) {
                        delta("Previous completed answer")
                        firstText.complete(Unit)
                        finishFirst.await()
                        return@coAnswers AssistantTurn(
                            "Previous completed answer",
                            listOf(ToolCallRequest("echo-call", "echo", "{}")),
                            "tool_calls",
                        )
                    }
                    if (rounds == 2) {
                        arg<((Call) -> Unit)?>(5)?.invoke(call)
                        waitingForReply.complete(Unit)
                        cut.await()
                        throw IOException("Canceled")
                    }
                    arg<(String) -> Unit>(4)("Reading the new instruction")
                    nextRound.complete(Unit)
                    finish.await()
                    delta("Answer to the new instruction")
                    AssistantTurn("Answer to the new instruction", emptyList(), "stop")
                }
            }
            val deps = quietDeps()
            val engine = AgentEngine(llm = client)
            val committed = mutableListOf<StoredMessage>()
            val running = async(Dispatchers.Default) {
                engine.startRun("console", "Console", emptyList(),
                    autoSettings().copy(subagentsEnabled = false, autoProfile = false), registryWith(echoTool()),
                    deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(),
                    { if (it is AgentEvent.AssistantMessage) committed += it.message })
            }
            try {
                firstText.await()
                val handle = engine.runsFlow.value.getValue("console")
                val snapshot = requireNotNull(handle.liveAnswerSnapshot())
                assertEquals("Previous completed answer", snapshot.text)
                finishFirst.complete(Unit)
                waitingForReply.await()
                assertEquals(snapshot.messageId, committed.single().id)
                assertTrue(engine.steer("console", "steer", "Change the instruction", immediate = true))
                nextRound.await()
                assertSame("a new round without an answer must not clear the previous one", snapshot, handle.liveAnswerSnapshot())
                finish.complete(Unit)
                running.await()
                assertEquals(listOf("Previous completed answer", "Answer to the new instruction"), committed.map { it.text })
            } finally {
                finishFirst.complete(Unit)
                cut.complete(Unit)
                finish.complete(Unit)
                running.cancelAndJoin()
            }
        }
    }

    @Test
    fun `a stopped answer keeps its console message identity when saved`() = runBlocking {
        withTimeout(10_000) {
            val textSeen = CompletableDeferred<Unit>()
            val client = mockk<LlmClient> {
                coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    arg<(String) -> Unit>(3)("Partial answer\nStill readable")
                    textSeen.complete(Unit)
                    CompletableDeferred<AssistantTurn>().await()
                }
            }
            val deps = quietDeps()
            val engine = AgentEngine(llm = client)
            val committed = mutableListOf<StoredMessage>()
            val running = async(Dispatchers.Default) {
                engine.startRun("console", "Console", emptyList(),
                    autoSettings().copy(subagentsEnabled = false, autoProfile = false), registryWith(echoTool()),
                    deps.capabilities, deps.skills, deps.memory, deps.profile, ApprovalGate(),
                    { if (it is AgentEvent.AssistantMessage) committed += it.message })
            }
            try {
                textSeen.await()
                val snapshot = requireNotNull(engine.runsFlow.value.getValue("console").liveAnswerSnapshot())
                assertTrue(engine.cancel("console"))
                running.await()
                assertEquals("Partial answer\nStill readable", committed.single().text)
                assertEquals(snapshot.messageId, committed.single().id)
            } finally {
                running.cancelAndJoin()
            }
        }
    }

    @Test
    fun `conversation approval keeps waiting denied and automatic tool runs isolated`() = runBlocking {
        withTimeout(10_000) {
            val global = autoSettings().copy(subagentsEnabled = false, autoProfile = false, autoCompress = false)
            val deps = quietDeps()
            val calls = AtomicInteger()
            val tool = object : Tool {
                override val spec = ToolSpec("echo", "echoes", JsonObject(emptyMap()))
                override val tier = TIER_NONE
                override suspend fun run(args: JsonObject): ToolResult {
                    calls.incrementAndGet()
                    return ToolResult.success("ok")
                }
            }
            val client = mockk<LlmClient> {
                coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
                    AssistantTurn("done", emptyList(), "stop")
            }
            val engine = AgentEngine(llm = client)
            val gate = ApprovalGate()
            suspend fun runChat(id: String, mode: ApprovalMode) = engine.startRun(
                chatId = id,
                title = id,
                history = listOf(StoredMessage("user-$id", "user", "/echo")),
                settings = global.withConversationApproval(mode),
                registry = registryWith(tool),
                capabilities = deps.capabilities,
                skills = deps.skills,
                memory = deps.memory,
                profile = deps.profile,
                gate = gate,
                onEvent = {},
                initialTool = ToolCallRequest("call-$id", "echo", "{}"),
            )

            val waiting = async { runChat("waiting", ApprovalMode.ASK) }
            gate.pending.first { "waiting" in it }
            val denied = runChat("denied", ApprovalMode.DENY)
            assertEquals(false, denied.last().toolOk)
            runChat("automatic", ApprovalMode.AUTO)

            assertEquals("only the automatic conversation executes its tool", 1, calls.get())
            assertEquals(setOf("waiting"), gate.pending.value.keys)
            assertFalse(waiting.isCompleted)
            assertEquals(ApprovalMode.AUTO, global.approvalMode)
            gate.resolve("waiting", approved = false)
            waiting.await()
            assertTrue(gate.pending.value.isEmpty())
        }
    }

    /**
     * A wire that parks until its own hold completes, and whose fake [Call] completes that
     * hold when the engine cancels it — so [AgentEngine.cancel] has a real thing to cut,
     * exactly as it does against OkHttp in production.
     */
    private class ParkingLlm {
        val started = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val holds = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val cuts = ConcurrentHashMap<String, Boolean>()
        val client: LlmClient = mockk {
            coEvery { complete(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val model = firstArg<AppSettings>().model
                // The hold exists before the run is announced, so a test that sees
                // `started` can always find the matching hold.
                val hold = holds.getOrPut(model) { CompletableDeferred() }
                started.getOrPut(model) { CompletableDeferred() }.complete(Unit)
                withTimeout(5000) { hold.await() }
                // What a real cancelled OkHttp call does: the body read throws. The engine
                // has to read that as a stop, not as a failure.
                if (cuts[model] == true) throw IOException("Canceled")
                AssistantTurn(text = "done", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        /** Releases [model]'s hold the way cutting its call would: with an IOException. */
        fun cut(model: String) {
            cuts[model] = true
            holds.getValue(model).complete(Unit)
        }
    }

    /** Waits for the run to reach its LLM call; the map fills in on another thread. */
    private suspend fun awaitStarted(wire: ParkingLlm, model: String? = null) {
        withTimeout(5000) {
            while (true) {
                val started = if (model == null) {
                    wire.started.values.firstOrNull()
                } else {
                    wire.started[model]
                }
                if (started != null) {
                    started.await()
                    return@withTimeout
                }
                delay(10)
            }
        }
    }

    private fun holdFor(wire: ParkingLlm, model: String? = null): CompletableDeferred<Unit> =
        if (model == null) wire.holds.values.first() else wire.holds.getValue(model)

    @Test
    fun `a double start runs once and the live run stays registered`() = runBlocking {
        val wire = ParkingLlm()
        val engine = AgentEngine(llm = wire.client)
        val deps = quietDeps()
        fun start(): Deferred<List<StoredMessage>> = async(Dispatchers.Default) {
            engine.startRun(
                chatId = "c", title = "t", history = emptyList(),
                settings = autoSettings(), registry = registryWith(echoTool()),
                capabilities = deps.capabilities, skills = deps.skills, memory = deps.memory,
                profile = deps.profile, gate = ApprovalGate(), onEvent = {},
            )
        }
        val run = start()
        awaitStarted(wire)
        assertTrue("the run is registered while in flight", engine.isRunning("c"))

        val refused = start().await()
        assertEquals("the double start produced nothing", emptyList<StoredMessage>(), refused)
        assertTrue("and the first run is still registered", engine.isRunning("c"))

        holdFor(wire).complete(Unit)
        run.await()
        assertFalse("the run unregisters when it ends", engine.isRunning("c"))
    }

    @Test
    fun `stateOf mirrors the run live and keeps its terminal value`() = runBlocking {
        val wire = ParkingLlm()
        val engine = AgentEngine(llm = wire.client)
        val deps = quietDeps()
        assertEquals("nothing has run yet", RunState.Idle, engine.stateOf("c").value)
        val run = async(Dispatchers.Default) {
            engine.startRun(
                chatId = "c", title = "t", history = emptyList(),
                settings = autoSettings(), registry = registryWith(echoTool()),
                capabilities = deps.capabilities, skills = deps.skills, memory = deps.memory,
                profile = deps.profile, gate = ApprovalGate(), onEvent = {},
            )
        }
        awaitStarted(wire)
        assertTrue(
            "the chat screen sees the run live through stateOf",
            engine.stateOf("c").value is RunState.Running,
        )
        holdFor(wire).complete(Unit)
        run.await()
        assertTrue(
            "and keeps the terminal state after it ends",
            engine.stateOf("c").value is RunState.Done,
        )
    }

    @Test
    fun `cancelling one conversation interrupts only that run`() = runBlocking {
        val wire = ParkingLlm()
        val engine = AgentEngine(llm = wire.client)
        val deps = quietDeps()
        val a = async(Dispatchers.Default) {
            engine.startRun(
                chatId = "a", title = "a", history = emptyList(),
                settings = autoSettings(model = "a"), registry = registryWith(echoTool()),
                capabilities = deps.capabilities, skills = deps.skills, memory = deps.memory,
                profile = deps.profile, gate = ApprovalGate(), onEvent = {},
            )
        }
        val b = async(Dispatchers.Default) {
            engine.startRun(
                chatId = "b", title = "b", history = emptyList(),
                settings = autoSettings(model = "b"), registry = registryWith(echoTool()),
                capabilities = deps.capabilities, skills = deps.skills, memory = deps.memory,
                profile = deps.profile, gate = ApprovalGate(), onEvent = {},
            )
        }
        awaitStarted(wire, "a")
        awaitStarted(wire, "b")

        assertTrue("A's run is cancelled", engine.cancel("a"))
        // Cutting A's wire throws IOException("Canceled") out of the model call, exactly as
        // OkHttp does in production. A stop must read as Cancelled — not Failed, which would
        // put an error card on screen for a button the user just pressed.
        wire.cut("a")
        a.await()
        assertTrue("A ended cancelled, not failed", engine.stateOf("a").value is RunState.Cancelled)
        assertFalse("A is gone", engine.isRunning("a"))
        assertTrue("B is still in flight", engine.isRunning("b"))
        assertTrue("and still streaming", engine.stateOf("b").value is RunState.Running)

        holdFor(wire, "b").complete(Unit)
        b.await()
        assertTrue("B finished normally", engine.stateOf("b").value is RunState.Done)
        assertFalse("B unregisters when it ends", engine.isRunning("b"))
    }
}

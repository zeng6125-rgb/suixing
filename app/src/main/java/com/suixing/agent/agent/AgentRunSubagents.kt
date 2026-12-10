package com.suixing.agent.agent

import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.resolveSubagentConfig
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.llm.LlmClient
import com.suixing.agent.tools.ToolSpec
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.tools.GOAL_TOOL_NAMES
import com.suixing.agent.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.withPermit
import com.suixing.agent.agent.AgentRun.Companion.SUBAGENT_EXECUTION_SLOTS
import com.suixing.agent.agent.AgentRun.Companion.CHILD_AGENT_INSTRUCTIONS
import java.util.UUID

/** Engine-only or parent-state tools that must never be delegated to a child subagent. */
internal val CHILD_EXCLUDED_TOOL_NAMES: Set<String> = SUBAGENT_TOOL_NAMES + GOAL_TOOL_NAMES +
    setOf("todo_read", "todo_write", "create_assistant", "get_session_status", ASK_USER_TOOL)

/** Format initial child task input, folding any queued instructions sent while waiting for a slot. */
internal fun formatChildTaskInput(
    task: String,
    context: String,
    parentGoal: String = "",
    queuedSteers: List<String> = emptyList(),
): String = buildString {
    append("Task:\n").append(task)
    if (context.isNotBlank()) append("\n\nRelevant context:\n").append(context)
    if (parentGoal.isNotBlank()) append("\n\nParent objective:\n").append(parentGoal)
    if (queuedSteers.isNotEmpty()) {
        append("\n\nAdditional instructions:\n")
        queuedSteers.forEachIndexed { index, line ->
            if (index > 0) append('\n')
            append("- ").append(line)
        }
    }
}

/** Shared child runner used by parent-owned subagent pools and standalone/resumed UI child runs. */
internal suspend fun runChildAgentExecution(
    childId: String,
    taskName: String,
    parentTitle: String,
    config: ChildRunConfig,
    resolvedSettings: AppSettings,
    llm: LlmClient,
    registry: ToolRegistry,
    capabilities: CapabilityHub,
    skills: SkillStore,
    memory: MemoryStore,
    profile: UserProfileStore,
    gate: ApprovalGate,
    onBindEngine: (AgentEngine) -> Unit = {},
    onUnbindEngine: () -> Unit = {},
    buildHistory: () -> List<StoredMessage>,
): String {
    val child = AgentEngine(
        llm = llm,
        approvalSourceTitle = "$parentTitle · 子任务：$taskName",
        childConfig = config,
    )
    onBindEngine(child)
    val relay = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            child.cancel(childId)
        }
    }
    return try {
        var failure: String? = null
        val streamed = StringBuilder()
        var lastAssistantText = ""
        val childSettings = resolvedSettings.copy(
            subagentsEnabled = false,
            autoProfile = false,
            systemPrompt = resolvedSettings.systemPrompt + "\n\n" + CHILD_AGENT_INSTRUCTIONS,
        )
        val childRegistry = registry.excluding(
            CHILD_EXCLUDED_TOOL_NAMES + (registry.names().toSet() - config.allowedTools.toSet()),
        )
        val initialHistory = buildHistory()
        SubagentRecords.complete(childId, initialHistory)
        val messages = try {
            child.startRun(
                chatId = childId,
                title = taskName,
                history = initialHistory,
                settings = childSettings,
                registry = childRegistry,
                capabilities = capabilities,
                skills = skills,
                memory = memory,
                profile = profile,
                gate = gate,
                onEvent = { event ->
                    SubagentRecords.onEvent(childId, event)
                    when (event) {
                        is AgentEvent.TextDelta -> if (streamed.length < 1_600) streamed.append(event.text)
                        AgentEvent.RoundRestarted -> streamed.setLength(0)
                        is AgentEvent.AssistantMessage -> {
                            streamed.setLength(0)
                            if (event.message.text.isNotBlank()) lastAssistantText = event.message.text.trim()
                        }
                        is AgentEvent.Failed -> failure = event.message
                        else -> Unit
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val baseMessage = error.message ?: error.javaClass.simpleName
            val partial = streamed.toString().trim().ifEmpty { lastAssistantText }
            throw IllegalStateException(formatChildFailureWithPartial(baseMessage, partial), error)
        }
        SubagentRecords.complete(childId, initialHistory + messages)
        failure?.let { message ->
            val partial = streamed.toString().trim().ifEmpty {
                messages.lastOrNull { it.role == Roles.ASSISTANT && it.text.isNotBlank() }?.text?.trim() ?: lastAssistantText
            }
            error(formatChildFailureWithPartial(message, partial))
        }
        messages.lastOrNull { it.role == Roles.ASSISTANT && it.text.isNotBlank() }?.text
            ?: "子任务结束，未返回文字结果。"
    } finally {
        onUnbindEngine()
        relay.cancel()
    }
}

private fun formatChildFailureWithPartial(message: String, partial: String): String =
    if (partial.isEmpty()) message else "$message\n\n[部分已生成进展：\n${partial.take(800)}]"

/** Create children on this run's job; the parent objective stays a live provider. */
internal suspend fun AgentRun.createSubagentPool(
    settings: AppSettings,
    specs: List<ToolSpec>,
    registry: ToolRegistry,
    capabilities: CapabilityHub,
    skills: SkillStore,
    memory: MemoryStore,
    profile: UserProfileStore,
    gate: ApprovalGate,
    parentGoalText: () -> String,
): SubagentPool {
    val childCatalogue = specs.mapTo(HashSet()) { it.name } - CHILD_EXCLUDED_TOOL_NAMES
    lateinit var pool: SubagentPool
    pool = SubagentPool(
        CoroutineScope(currentCoroutineContext() + Dispatchers.Default),
        parallelism = settings.subagentParallelism,
        resolveConfig = { options -> settings.resolveSubagentConfig(options, childCatalogue) },
        onCreated = { task -> SubagentRecords.create(chatId, childParentRunId, task, task.config) },
        onStatusChanged = { task, snapshot -> SubagentRecords.update(task.id, snapshot.status, snapshot.result) },
        onTerminated = { task -> SubagentRecords.terminated(task.id) },
        onChanged = { snapshots -> childStates.update { it + (chatId to snapshots) } },
    ) { task ->
        SUBAGENT_EXECUTION_SLOTS.withPermit {
            var queuedSteers: List<String> = emptyList()
            runChildAgentExecution(
                childId = task.id,
                taskName = task.name,
                parentTitle = title,
                config = task.config,
                resolvedSettings = task.resolvedSettings,
                llm = llm,
                registry = registry,
                capabilities = capabilities,
                skills = skills,
                memory = memory,
                profile = profile,
                gate = gate,
                onBindEngine = { engine ->
                    queuedSteers = pool.attachSteer(task.id) { text ->
                        engine.steer(task.id, "steer_${UUID.randomUUID().toString().take(12)}", text, immediate = false)
                    }
                },
                onUnbindEngine = { pool.detachSteer(task.id) },
                buildHistory = {
                    val input = formatChildTaskInput(task.task, task.context, parentGoalText(), queuedSteers)
                    listOf(StoredMessage(id = task.id + "_input", role = Roles.USER, text = input))
                },
            )
        }
    }
    return pool
}

package com.suixing.agent.agent

import com.suixing.agent.core.AtomicFiles
import com.suixing.agent.core.decodeCoreObject
import com.suixing.agent.core.encodeCoreBytes
import androidx.compose.runtime.Immutable
import com.suixing.agent.core.Core
import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.NativeMemorySubagent
import com.suixing.agent.data.NativeRuntimeWire
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.TranscriptRedaction
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Immutable
@Serializable
internal data class ChildRunRecord(
    val id: String,
    val parentChatId: String,
    val parentRunId: String,
    val name: String,
    val task: String,
    val context: String,
    val config: ChildRunConfig,
    val status: SubagentStatus = SubagentStatus.QUEUED,
    val messages: List<StoredMessage> = emptyList(),
    val liveText: String = "",
    val liveReasoning: String = "",
    val currentTool: String = "",
    val currentToolArgs: String = "",
    val statusLine: String = "",
    val result: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val finishedAt: Long? = null,
    val saveError: String = "",
)

@Immutable
internal data class ChildRunSummary(
    val id: String,
    val parentChatId: String,
    val parentRunId: String,
    val name: String,
    val status: SubagentStatus,
    val result: String,
    val config: ChildRunConfig,
    val createdAt: Long,
    val updatedAt: Long,
    val task: String = "",
    val currentTool: String = "",
    val statusLine: String = "",
    val finishedAt: Long? = null,
    val totalTokens: Int = 0,
)

internal data class ChildUsageSource(val key: String, val stamp: String, val messages: List<StoredMessage>?)
internal data class ChildUsageRead(val sources: List<ChildUsageSource>, val issues: List<String>)

/** Persistent independent child conversations. Only the selected record emits token progress. */
internal object SubagentRecords {
    private class Entry(initial: ChildRunRecord, val flow: MutableStateFlow<ChildRunRecord?>,
        var runnerActive: Boolean = false,
        var filesDirOverride: File? = null) {
        val lock = Any()
        val writeLock = Mutex()
        var value = initial
        val messages = LinkedHashMap<String, StoredMessage>().apply { initial.messages.forEach { put(it.id, it) } }
        var cachedMessages: List<StoredMessage> = messages.values.toList()
        var messagesChanged = false
        var transcriptVersion = 0L
        val usageIdentity = java.util.UUID.randomUUID().toString()
        val text = StringBuilder(initial.liveText)
        val reasoning = StringBuilder(initial.liveReasoning)
        var publishedAt = 0L
        var publishJob: Job? = null
        var saveJob: Job? = null
        var dirty = false
        var saving = false
        var saveFailures = 0
        var lastAccessAt = System.nanoTime()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val entries = ConcurrentHashMap<String, Entry>()
    private val flows = ConcurrentHashMap<String, MutableStateFlow<ChildRunRecord?>>()
    private val flowWatchers = ConcurrentHashMap<String, Job>()
    private val loadingRecords = ConcurrentHashMap<String, CompletableDeferred<Entry?>>()
    private val loadedChats = ConcurrentHashMap.newKeySet<String>()
    private val deletedChats = ConcurrentHashMap.newKeySet<String>()
    private val deletedRecords = ConcurrentHashMap.newKeySet<String>()
    // Retained for deleted parents too: late writers must meet the same lock and tombstone.
    private val parentFileLocks = ConcurrentHashMap<String, Mutex>()
    private val parentDirKeys = ConcurrentHashMap<String, String>()
    private val summaryLock = Any()
    private val summaryValues = LinkedHashMap<String, ChildRunSummary>()
    private val summariesByChat = LinkedHashMap<String, LinkedHashMap<String, ChildRunSummary>>()
    /**
     * Summaries are consumed by one parent chat at a time. Keeping one flow per parent avoids
     * rebuilding and filtering the complete cross-chat list whenever an unrelated child changes.
     */
    private val summaryFlows = ConcurrentHashMap<String, MutableStateFlow<List<ChildRunSummary>>>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private const val COMPLETED_CACHE_SIZE = 6
    private val missingRecord = MutableStateFlow<ChildRunRecord?>(null).asStateFlow()

    fun summaries(chatId: String): Flow<List<ChildRunSummary>> = synchronized(summaryLock) {
        summaryFlows.computeIfAbsent(chatId) {
            MutableStateFlow(summariesForChatLocked(chatId))
        }.asStateFlow()
    }

    fun record(id: String): StateFlow<ChildRunRecord?> {
        val flow = synchronized(summaryLock) {
            if (id in deletedRecords) return missingRecord
            flows.computeIfAbsent(id) { MutableStateFlow(null) }.also { flow ->
                flowWatchers.computeIfAbsent(id) {
                    scope.launch {
                        flow.subscriptionCount.collect { count ->
                            if (count > 0) ensureLoaded(id) else trimCache()
                        }
                    }
                }
            }
        }
        entries[id]?.let { synchronized(it.lock) { it.lastAccessAt = System.nanoTime() }; publish(it) }
            ?: scope.launch { ensureLoaded(id) }
        return flow.asStateFlow()
    }

    fun create(parentChatId: String, parentRunId: String, task: SubagentTask, config: ChildRunConfig = task.config): ChildRunRecord {
        val input = formatChildTaskInput(task.task, task.context)
        return createRecord(
            id = task.id,
            parentChatId = parentChatId,
            parentRunId = parentRunId,
            name = task.name,
            task = task.task,
            context = task.context,
            config = config,
            status = SubagentStatus.QUEUED,
            inputText = input,
        )
    }

    fun createStandalone(
        id: String,
        parentChatId: String,
        parentRunId: String,
        name: String,
        task: String,
        context: String,
        config: ChildRunConfig,
    ): ChildRunRecord = createRecord(
        id = id,
        parentChatId = parentChatId,
        parentRunId = parentRunId,
        name = name,
        task = task,
        context = context,
        config = config,
        status = SubagentStatus.RUNNING,
        inputText = formatChildTaskInput(task, context),
    )

    private fun createRecord(
        id: String,
        parentChatId: String,
        parentRunId: String,
        name: String,
        task: String,
        context: String,
        config: ChildRunConfig,
        status: SubagentStatus,
        inputText: String,
    ): ChildRunRecord {
        val value = ChildRunRecord(
            id = id,
            parentChatId = parentChatId,
            parentRunId = parentRunId,
            name = name,
            task = task,
            context = context,
            config = config,
            status = status,
            messages = listOf(StoredMessage(id = id + "_input", role = Roles.USER, text = inputText)),
        )
        val entry = synchronized(summaryLock) {
            check(parentChatId !in deletedChats) { "父会话已删除，无法创建子任务。" }
            deletedRecords.remove(id)
            Entry(value, flows.computeIfAbsent(id) { MutableStateFlow(null) }, runnerActive = true).also {
                check(entries.putIfAbsent(id, it) == null) { "子任务记录已存在" }
            }
        }
        publish(entry)
        summary(entry)
        saveSoon(entry)
        return value
    }

    fun onEvent(id: String, event: AgentEvent) {
        val entry = entries[id] ?: return
        val streaming = event is AgentEvent.TextDelta || event is AgentEvent.ReasoningDelta
        synchronized(entry.lock) {
            if (!retained(entry)) return
            when (event) {
                is AgentEvent.TextDelta -> entry.text.append(event.text)
                is AgentEvent.ReasoningDelta -> entry.reasoning.append(event.text)
                is AgentEvent.AssistantMessage -> {
                    entry.messages[event.message.id] = event.message
                    entry.messagesChanged = true
                    entry.transcriptVersion++
                    entry.text.setLength(0)
                    entry.reasoning.setLength(0)
                }
                is AgentEvent.ToolMessage -> {
                    entry.messages[event.message.id] = event.message
                    entry.messagesChanged = true
                    entry.transcriptVersion++
                }
                is AgentEvent.ToolStarted -> entry.value = entry.value.copy(
                    currentTool = event.name,
                    currentToolArgs = TranscriptRedaction.argumentsForTranscript(event.name, event.args),
                    statusLine = "正在调用 ${event.name}")
                is AgentEvent.ToolPrepared -> if (entry.value.currentTool.isBlank()) {
                    entry.value = entry.value.copy(statusLine = "正在准备调用 ${event.name}")
                }
                is AgentEvent.ToolFinished -> entry.value = entry.value.copy(currentTool = "", currentToolArgs = "", statusLine = "")
                is AgentEvent.Failed -> entry.value = entry.value.copy(statusLine = event.message)
                is AgentEvent.Finished -> entry.value = entry.value.copy(currentTool = "", currentToolArgs = "", statusLine = "")
                is AgentEvent.RunDuration -> entry.messages.entries.lastOrNull()?.let { last ->
                    last.setValue(last.value.copy(runElapsedMs = event.elapsedMs))
                    entry.messagesChanged = true
                    entry.transcriptVersion++
                }
                is AgentEvent.Steered -> {
                    entry.messages[event.id] = StoredMessage(
                        id = event.id, role = "user", text = event.text, imagesBase64 = event.imagesBase64, steer = true)
                    entry.messagesChanged = true
                    entry.transcriptVersion++
                }
                is AgentEvent.PromptPrepared -> Unit // Stored with the next assistant round.
                is AgentEvent.Retrying -> entry.value = entry.value.copy(statusLine = "正在重试：${event.reason}")
                AgentEvent.RoundRestarted -> {
                    entry.text.setLength(0)
                    entry.reasoning.setLength(0)
                    if (entry.value.statusLine.startsWith("正在准备调用 ")) {
                        entry.value = entry.value.copy(statusLine = "")
                    }
                }
                is AgentEvent.Compressing -> entry.value = entry.value.copy(statusLine = if (event.on) "正在压缩上下文" else "")
            }
            entry.dirty = true
            saveSoonLocked(entry)
            if (streaming) publishSoonLocked(entry)
        }
        if (!streaming) {
            publish(entry)
            summary(entry)
        }
    }

    /** Exact engine messages replace matching event messages, including the initial input. */
    fun complete(id: String, messages: List<StoredMessage>) {
        val entry = entries[id] ?: return
        synchronized(entry.lock) {
            if (!retained(entry)) return
            messages.forEach { entry.messages[it.id] = it }
            if (messages.isNotEmpty()) {
                entry.messagesChanged = true
                entry.transcriptVersion++
            }
            entry.text.setLength(0)
            entry.reasoning.setLength(0)
            entry.dirty = true
        }
        publish(entry)
        summary(entry)
        saveSoon(entry)
    }

    fun update(id: String, status: SubagentStatus, result: String = "") {
        val entry = entries[id] ?: return
        synchronized(entry.lock) {
            if (!retained(entry)) return
            val terminal = status !in setOf(SubagentStatus.QUEUED, SubagentStatus.RUNNING)
            entry.value = entry.value.copy(status = status, result = result,
                currentTool = if (terminal) "" else entry.value.currentTool,
                currentToolArgs = if (terminal) "" else entry.value.currentToolArgs,
                statusLine = if (terminal && entry.value.statusLine.startsWith("正在准备调用 ")) "" else entry.value.statusLine,
                finishedAt = if (terminal) System.currentTimeMillis() else null)
            entry.dirty = true
        }
        publish(entry)
        summary(entry)
        saveSoon(entry)
    }

    /** A cancelled status can arrive before the runner emits its final transcript events. */
    fun terminated(id: String) {
        val entry = entries[id] ?: return
        synchronized(entry.lock) {
            if (!retained(entry)) return
            entry.runnerActive = false
        }
        trimCache()
    }

    /** Immediately hide/tombstone a single terminal child record and remove its disk file. */
    suspend fun deleteRecord(parentChatId: String, id: String, filesDir: File? = defaultFilesDirOrNull()): Boolean {
        val removed = synchronized(summaryLock) {
            val active = entries[id]?.let { entry ->
                synchronized(entry.lock) { entry.runnerActive || entry.value.status.isActive() }
            } == true
            val existingSummary = summariesByChat[parentChatId]?.get(id)
            if (active || existingSummary?.status?.isActive() == true) return false
            if (existingSummary == null && entries[id] == null) return false
            deletedRecords.add(id)
            val entry = entries.remove(id)
            summaryValues.remove(id)
            summariesByChat[parentChatId]?.remove(id)
            loadingRecords.remove(id)?.complete(null)
            flowWatchers.remove(id)?.cancel()
            flows.remove(id)?.value = null
            summaryFlows[parentChatId]?.value = summariesForChatLocked(parentChatId)
            entry
        }
        removed?.let { entry ->
            synchronized(entry.lock) {
                entry.dirty = false
                entry.publishJob?.cancel()
                entry.saveJob?.cancel()
                entry.flow.value = null
            }
        }
        if (filesDir != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                parentFileLock(parentChatId).withLock {
                    val file = File(parentDirectory(parentChatId, filesDir), "$id.json")
                    if (file.exists() && !file.delete()) {
                        throw IOException("无法删除子任务记录。")
                    }
                }
            }
        }
        return true
    }

    /** Delete all non-active child records belonging to [parentChatId]. */
    suspend fun clearFinished(parentChatId: String, filesDir: File? = defaultFilesDirOrNull()): Int {
        val ids = synchronized(summaryLock) {
            summariesByChat[parentChatId].orEmpty().values
                .filter { !it.status.isActive() }
                .map { it.id }
        }
        var deleted = 0
        for (id in ids) {
            if (deleteRecord(parentChatId, id, filesDir)) deleted++
        }
        return deleted
    }

    /** Read a non-active child record snapshot for validation before mutating its state. */
    suspend fun snapshotForContinuation(
        parentChatId: String,
        id: String,
        filesDir: File? = defaultFilesDirOrNull(),
    ): ChildRunRecord? {
        if (entries[id] == null) {
            if (synchronized(summaryLock) { id !in summaryValues }) load(parentChatId, filesDir)
            ensureLoaded(id, filesDir)
        }
        val entry = synchronized(summaryLock) {
            if (parentChatId in deletedChats || id in deletedRecords) return null
            entries[id] ?: return null
        }
        return synchronized(entry.lock) {
            if (!retained(entry) || entry.runnerActive || entry.value.status.isActive()) null
            else if (entry.value.parentChatId != parentChatId) null
            else snapshot(entry)
        }
    }

    /** Re-open a finished/failed/cancelled child conversation so it can run a follow-up or retry. */
    suspend fun reopenForContinuation(
        parentChatId: String,
        id: String,
        followUp: StoredMessage?,
        filesDir: File? = defaultFilesDirOrNull(),
    ): ChildRunRecord? {
        if (entries[id] == null) {
            if (synchronized(summaryLock) { id !in summaryValues }) load(parentChatId, filesDir)
            ensureLoaded(id, filesDir)
        }
        val entry = synchronized(summaryLock) {
            if (parentChatId in deletedChats || id in deletedRecords) return null
            val existing = entries[id] ?: return null
            synchronized(existing.lock) {
                if (!retained(existing) || existing.runnerActive || existing.value.status.isActive()) return null
                if (existing.value.parentChatId != parentChatId) return null
                existing.runnerActive = true
                if (filesDir != null) existing.filesDirOverride = filesDir
                existing.text.setLength(0)
                existing.reasoning.setLength(0)
                if (existing.messages.isEmpty() && existing.value.task.isNotBlank()) {
                    val seed = StoredMessage(
                        id = "${id}_input",
                        role = Roles.USER,
                        text = formatChildTaskInput(existing.value.task, existing.value.context),
                    )
                    existing.messages[seed.id] = seed
                    existing.messagesChanged = true
                    existing.transcriptVersion++
                }
                if (repairUnansweredToolCallsLocked(existing.messages)) {
                    existing.messagesChanged = true
                    existing.transcriptVersion++
                }
                if (followUp != null) {
                    existing.messages[followUp.id] = followUp
                    existing.messagesChanged = true
                    existing.transcriptVersion++
                }
                existing.value = existing.value.copy(
                    status = SubagentStatus.RUNNING,
                    liveText = "",
                    liveReasoning = "",
                    currentTool = "",
                    currentToolArgs = "",
                    statusLine = "",
                    result = "",
                    finishedAt = null,
                    saveError = "",
                )
                existing.dirty = true
            }
            existing
        }
        val resultSnapshot = snapshot(entry)
        publish(entry)
        summary(entry)
        writeLatest(entry)
        return resultSnapshot
    }

    private fun repairUnansweredToolCallsLocked(messages: LinkedHashMap<String, StoredMessage>): Boolean {
        if (messages.isEmpty()) return false
        val ordered = messages.values.toList()
        val rebuilt = LinkedHashMap<String, StoredMessage>(ordered.size + 4)
        var pendingAssistant: StoredMessage? = null
        val answeredIds = HashSet<String>()
        var modified = false
        fun flushPending() {
            val assistant = pendingAssistant ?: return
            for (call in assistant.toolCalls) {
                if (call.id !in answeredIds) {
                    val repairId = "${assistant.id}_interrupted_${call.id}"
                    rebuilt[repairId] = StoredMessage(
                        id = repairId,
                        role = Roles.TOOL,
                        toolName = call.name,
                        toolArgs = TranscriptRedaction.argumentsForTranscript(call.name, call.arguments),
                        toolOutput = INTERRUPTED_TOOL_OUTPUT,
                        toolOk = false,
                        toolCallId = call.id,
                        runId = assistant.runId,
                    )
                    modified = true
                }
            }
            pendingAssistant = null
            answeredIds.clear()
        }
        for (message in ordered) {
            if (message.role == Roles.ASSISTANT && message.toolCalls.isNotEmpty()) {
                flushPending()
                rebuilt[message.id] = message
                pendingAssistant = message
            } else if (message.role == Roles.TOOL) {
                rebuilt[message.id] = message
                message.toolCallId?.let { answeredIds.add(it) }
            } else {
                flushPending()
                rebuilt[message.id] = message
            }
        }
        flushPending()
        if (modified) {
            messages.clear()
            messages.putAll(rebuilt)
        }
        return modified
    }

    /** Immediately hide/tombstone records; serialize disk removal with any in-flight save. */
    suspend fun delete(chatId: String) {
        val removed = synchronized(summaryLock) {
            deletedChats.add(chatId)
            loadedChats.remove(chatId)
            val matching = entries.values.filter { it.value.parentChatId == chatId }
            val ids = summaryValues.values.filter { it.parentChatId == chatId }.map { it.id }.toSet() +
                matching.map { it.value.id }
            deletedRecords.addAll(ids)
            ids.forEach { id ->
                entries.remove(id)
                summaryValues.remove(id)
                loadingRecords.remove(id)?.complete(null)
                flowWatchers.remove(id)?.cancel()
                flows.remove(id)?.value = null
            }
            summariesByChat.remove(chatId)
            summaryFlows.remove(chatId)?.value = emptyList()
            parentDirKeys.remove(chatId)
            matching
        }
        removed.forEach { entry -> synchronized(entry.lock) {
            entry.dirty = false
            entry.publishJob?.cancel()
            entry.saveJob?.cancel()
            entry.flow.value = null
        } }
        withContext(NonCancellable + Dispatchers.IO) {
            parentFileLock(chatId).withLock {
                val directory = parentDirectory(chatId)
                if (directory.exists() && !directory.deleteRecursively()) {
                    throw IOException("无法删除此会话的子任务记录。")
                }
            }
        }
    }

    suspend fun load(chatId: String, filesDirOverride: File? = null) = withContext(Dispatchers.IO) {
        val admitted = synchronized(summaryLock) { chatId !in deletedChats && loadedChats.add(chatId) }
        if (!admitted) return@withContext
        try {
            val rootDir = filesDirOverride ?: defaultFilesDirOrNull() ?: return@withContext
            val dir = parentDirectory(chatId, rootDir)
            val nativeBatch = parentFileLock(chatId).withLock {
                if (chatId in deletedChats) return@withLock null
                val scanned = NativeMemorySubagent.scanSubagentSummaries(dir, chatId) ?: return@withLock null
                val fullRecords = if (scanned.needsFullReadFiles.isEmpty()) {
                    emptyList()
                } else {
                    scanned.needsFullReadFiles.mapNotNull { fileName ->
                        val file = File(dir, fileName)
                        readRecord(file)?.let { file.nameWithoutExtension to it }
                    }
                }
                scanned.summaries to fullRecords
            }
            if (chatId in deletedChats) return@withContext
            if (nativeBatch != null) {
                val (summaries, fullRecords) = nativeBatch
                if (summaries.isNotEmpty()) {
                    synchronized(summaryLock) {
                        if (chatId !in deletedChats) {
                            var changed = false
                            for (item in summaries) {
                                if (entries.containsKey(item.id)) continue
                                if (applySummaryLocked(item)) changed = true
                            }
                            if (changed) {
                                summaryFlows[chatId]?.value = summariesForChatLocked(chatId)
                            }
                        }
                    }
                }
                for ((expectedId, loaded) in fullRecords) {
                    restoreLoadedRecord(chatId, expectedId, loaded, rootDir)
                }
                return@withContext
            }
            dir.listFiles().orEmpty().filter { it.extension == "json" }.forEach { file ->
                val loaded = parentFileLock(chatId).withLock {
                    if (chatId in deletedChats) null else readRecord(file)
                } ?: return@forEach
                restoreLoadedRecord(chatId, file.nameWithoutExtension, loaded, rootDir)
            }
        } catch (failure: Exception) {
            loadedChats.remove(chatId)
            throw failure
        }
    }

    private fun restoreLoadedRecord(chatId: String, expectedId: String, loaded: ChildRunRecord, rootDir: File) {
        if (loaded.parentChatId != chatId || loaded.id != expectedId) return
        val interrupted = loaded.status in setOf(SubagentStatus.QUEUED, SubagentStatus.RUNNING)
        val value = if (interrupted) loaded.copy(status = SubagentStatus.CANCELLED,
            statusLine = "应用已重启，子任务未继续运行。", currentTool = "", currentToolArgs = "",
            finishedAt = System.currentTimeMillis()) else loaded
        val restored = synchronized(summaryLock) {
            if (chatId in deletedChats || entries.containsKey(value.id)) return
            summary(value)
            // Completed histories contribute only metadata until the user opens one.
            if (interrupted) {
                Entry(value, flows.computeIfAbsent(value.id) { MutableStateFlow(null) }, filesDirOverride = rootDir).also {
                    it.dirty = true
                    entries[value.id] = it
                }
            } else null
        }
        if (restored != null) {
            publish(restored)
            saveSoon(restored)
        }
    }

    /** Called after parent cleanup so the last status/transcript is on disk before returning. */
    suspend fun flush(chatId: String? = null) {
        val selected = entries.values.filter { chatId == null || it.value.parentChatId == chatId }
        selected.mapNotNull { synchronized(it.lock) { it.saveJob } }.joinAll()
        selected.forEach { writeLatest(it) }
    }

    private fun snapshot(entry: Entry): ChildRunRecord = synchronized(entry.lock) {
        if (entry.messagesChanged) {
            entry.cachedMessages = entry.messages.values.toList()
            entry.messagesChanged = false
        }
        entry.value.copy(messages = entry.cachedMessages, liveText = entry.text.toString(),
            liveReasoning = entry.reasoning.toString(), updatedAt = System.currentTimeMillis())
    }

    private fun publish(entry: Entry) {
        synchronized(entry.lock) {
            if (!retained(entry)) return
            entry.publishedAt = System.nanoTime()
            entry.flow.value = snapshot(entry)
        }
    }

    private fun publishSoon(entry: Entry) {
        synchronized(entry.lock) { publishSoonLocked(entry) }
    }

    private fun publishSoonLocked(entry: Entry) {
        if (!retained(entry) || entry.flow.subscriptionCount.value == 0 || entry.publishJob?.isActive == true) return
        val elapsedMs = (System.nanoTime() - entry.publishedAt) / 1_000_000L
        entry.publishJob = scope.launch {
            delay((80L - elapsedMs).coerceAtLeast(0L))
            publish(entry)
        }
    }

    private fun entryTotalTokensLocked(entry: Entry): Int {
        var total = 0
        for (message in entry.messages.values) {
            if (message.role == Roles.ASSISTANT) {
                total += (message.promptTokens + message.completionTokens).coerceAtLeast(0)
            }
        }
        return total
    }

    private fun summary(entry: Entry) {
        val (value, tokens) = synchronized(entry.lock) {
            entry.value.copy(updatedAt = System.currentTimeMillis()) to entryTotalTokensLocked(entry)
        }
        summary(value, tokens)
    }

    private fun summary(value: ChildRunRecord, totalTokensOverride: Int? = null) {
        val tokens = totalTokensOverride ?: value.messages.sumOf { msg ->
            if (msg.role == Roles.ASSISTANT) (msg.promptTokens + msg.completionTokens).coerceAtLeast(0) else 0
        }
        val summary = ChildRunSummary(
            id = value.id,
            parentChatId = value.parentChatId,
            parentRunId = value.parentRunId,
            name = value.name,
            status = value.status,
            result = value.result.take(240),
            config = value.config,
            createdAt = value.createdAt,
            updatedAt = value.updatedAt,
            task = value.task.take(240),
            currentTool = value.currentTool,
            statusLine = value.statusLine,
            finishedAt = value.finishedAt,
            totalTokens = tokens,
        )
        synchronized(summaryLock) {
            if (value.parentChatId in deletedChats) return
            if (applySummaryLocked(summary)) {
                summaryFlows[value.parentChatId]?.value = summariesForChatLocked(value.parentChatId)
            }
        }
    }

    /** Must be called while holding [summaryLock] after checking `deletedChats`. */
    private fun applySummaryLocked(summary: ChildRunSummary): Boolean {
        // Tool status updates and repeated terminal events can arrive with identical
        // user-visible metadata. Avoid allocating/sorting/emitting when the summary did not
        // actually change; the selected record has its own throttled stream for live text.
        val changed = summaryValues[summary.id]?.sameVisibleContentAs(summary) != true
        summaryValues[summary.id] = summary
        summariesByChat.getOrPut(summary.parentChatId) { LinkedHashMap() }[summary.id] = summary
        return changed
    }

    /** `updatedAt` is bookkeeping; it must not turn an identical UI summary into a new emission. */
    private fun ChildRunSummary.sameVisibleContentAs(other: ChildRunSummary): Boolean =
        id == other.id && parentChatId == other.parentChatId && parentRunId == other.parentRunId &&
            name == other.name && status == other.status && result == other.result &&
            config == other.config && createdAt == other.createdAt &&
            task == other.task && currentTool == other.currentTool &&
            statusLine == other.statusLine && finishedAt == other.finishedAt &&
            totalTokens == other.totalTokens

    /** Must be called while holding [summaryLock]. */
    private fun summariesForChatLocked(chatId: String): List<ChildRunSummary> =
        summariesByChat[chatId].orEmpty().values.asSequence()
            .sortedBy { it.createdAt }
            .toList()

    private fun saveSoon(entry: Entry) {
        synchronized(entry.lock) { saveSoonLocked(entry) }
    }

    private fun saveSoonLocked(entry: Entry) {
        if (!retained(entry)) return
        entry.dirty = true
        if (entry.saveJob?.isActive == true) return
        val backoffMs = if (entry.saveFailures > 0) (1_000L shl entry.saveFailures.coerceAtMost(3)) else 1_000L
        val job = scope.launch { delay(backoffMs); writeLatest(entry) }
        entry.saveJob = job
        job.invokeOnCompletion {
            val retry = synchronized(entry.lock) {
                retained(entry) && entry.dirty && (entry.value.saveError.isBlank() || entry.saveFailures in 1..3)
            }
            if (retry) saveSoon(entry)
        }
    }

    private suspend fun writeLatest(entry: Entry) = entry.writeLock.withLock write@{
        val (value, overrideDir) = synchronized(entry.lock) {
            if (!retained(entry) || !entry.dirty) return@write
            entry.dirty = false
            entry.saving = true
            snapshot(entry).copy(saveError = "") to entry.filesDirOverride
        }
        var committed = false
        try {
            withContext(Dispatchers.IO) {
                parentFileLock(value.parentChatId).withLock disk@{
                    if (!retained(entry)) return@disk
                    val rootDir = overrideDir ?: defaultFilesDirOrNull() ?: run {
                        committed = true
                        return@disk
                    }
                    try {
                        val directory = parentDirectory(value.parentChatId, rootDir)
                        val bytes = NativeRuntimeWire.encodeChildRunRecord(value)
                            ?: json.encodeCoreBytes(ChildRunRecord.serializer(), value)
                        AtomicFiles.writeBytes(File(directory, "${value.id}.json"), bytes)
                        committed = true
                        val recovered = synchronized(entry.lock) {
                            val hadError = entry.value.saveError.isNotBlank()
                            entry.saveFailures = 0
                            entry.value = entry.value.copy(saveError = "")
                            hadError
                        }
                        if (recovered) publish(entry)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        saveFailed(entry, failure)
                    }
                }
            }
        } finally {
            synchronized(entry.lock) {
                entry.saving = false
                if (!committed && retained(entry)) entry.dirty = true
            }
            trimCache()
        }
    }

    private fun saveFailed(entry: Entry, failure: Exception) {
        synchronized(entry.lock) {
            if (!retained(entry)) return
            entry.dirty = true
            entry.saveFailures = (entry.saveFailures + 1).coerceAtMost(4)
            entry.value = entry.value.copy(saveError = "记录保存失败：${failure.message ?: failure.javaClass.simpleName}")
        }
        publish(entry)
    }

    private suspend fun ensureLoaded(id: String, filesDirOverride: File? = null): Entry? {
        if (id in deletedRecords) return null
        entries[id]?.let { entry ->
            synchronized(entry.lock) {
                if (filesDirOverride != null) entry.filesDirOverride = filesDirOverride
                entry.lastAccessAt = System.nanoTime()
            }
            publish(entry)
            return entry
        }
        val created = CompletableDeferred<Entry?>()
        val inFlight = loadingRecords.putIfAbsent(id, created)
        if (inFlight != null) {
            return inFlight.await()
        }
        try {
            val resolved = performEnsureLoaded(id, filesDirOverride)
            created.complete(resolved)
            return resolved
        } catch (failure: Throwable) {
            created.completeExceptionally(failure)
            throw failure
        } finally {
            loadingRecords.remove(id, created)
        }
    }

    private suspend fun performEnsureLoaded(id: String, filesDirOverride: File?): Entry? {
        val summary = synchronized(summaryLock) { summaryValues[id] } ?: return null
        val rootDir = filesDirOverride ?: defaultFilesDirOrNull()
        val loaded = if (rootDir == null) null else withContext(Dispatchers.IO) {
            parentFileLock(summary.parentChatId).withLock {
                if (summary.parentChatId in deletedChats) null else
                    readRecord(File(parentDirectory(summary.parentChatId, rootDir), "$id.json"))
            }
        }
        val kept = synchronized(summaryLock) {
            if (id in deletedRecords || summary.parentChatId in deletedChats) return null
            val flow = flows.computeIfAbsent(id) { MutableStateFlow(null) }
            if (loaded == null || loaded.id != id || loaded.parentChatId != summary.parentChatId) {
                flow.value = ChildRunRecord(id, summary.parentChatId, summary.parentRunId, summary.name, "", "", summary.config,
                    status = summary.status, result = summary.result, createdAt = summary.createdAt,
                    saveError = "无法读取此子任务的完整记录。")
                return null
            }
            val value = if (summary.status == SubagentStatus.CANCELLED &&
                loaded.status in setOf(SubagentStatus.QUEUED, SubagentStatus.RUNNING)) {
                loaded.copy(status = summary.status, statusLine = "应用已重启，子任务未继续运行。")
            } else loaded
            val entry = Entry(value, flow, filesDirOverride = filesDirOverride)
            entries.putIfAbsent(id, entry) ?: entry
        }
        synchronized(kept.lock) {
            if (filesDirOverride != null) kept.filesDirOverride = filesDirOverride
            kept.lastAccessAt = System.nanoTime()
        }
        publish(kept)
        trimCache()
        return kept
    }

    /** Only persisted, unselected terminal records may leave the full-record cache. */
    private fun trimCache() {
        val eligible = entries.values.filter { entry -> synchronized(entry.lock) {
            entry.value.status !in setOf(SubagentStatus.QUEUED, SubagentStatus.RUNNING) &&
                !entry.runnerActive && !entry.saving && !entry.dirty && entry.value.saveError.isBlank() &&
                entry.flow.subscriptionCount.value == 0
        } }.sortedBy { synchronized(it.lock) { it.lastAccessAt } }
        eligible.take((eligible.size - COMPLETED_CACHE_SIZE).coerceAtLeast(0)).forEach { entry ->
            synchronized(entry.lock) {
                if (entry.flow.subscriptionCount.value == 0 && !entry.dirty && entry.value.saveError.isBlank() &&
                    !entry.runnerActive && !entry.saving && entry.value.status !in setOf(SubagentStatus.QUEUED, SubagentStatus.RUNNING) &&
                    entries.remove(entry.value.id, entry)) {
                    entry.flow.value = null
                }
            }
        }
    }

    private fun readRecord(file: File): ChildRunRecord? {
        when (val native = NativeRuntimeWire.readChildRunRecord(file)) {
            is NativeRuntimeWire.ReadResult.Loaded -> return native.value
            NativeRuntimeWire.ReadResult.Missing -> return null
            NativeRuntimeWire.ReadResult.Fallback -> Unit
        }
        return if (!file.isFile) null else runCatching {
            json.decodeCoreObject(ChildRunRecord.serializer(), file.readBytes().toString(Charsets.UTF_8))
        }.getOrNull()
    }

    /** Read committed child messages without mounting their UI flows or flushing their files. */
    suspend fun usageSources(filesDir: File, parentIds: Set<String>, stamps: Map<String, String>): ChildUsageRead =
        withContext(Dispatchers.IO) {
            val sources = LinkedHashMap<String, ChildUsageSource>()
            val issues = mutableListOf<String>()
            val subagentRoot = File(filesDir, "subagent_records")
            val existingParentDirs: Set<String>? = if (parentIds.isEmpty() || !subagentRoot.exists()) {
                emptySet()
            } else {
                subagentRoot.list()?.toHashSet()
            }
            if (existingParentDirs == null || existingParentDirs.isNotEmpty()) {
                parentIds.forEach { parentId ->
                    val dirKey = parentDirectoryKey(parentId)
                    if (existingParentDirs != null && dirKey !in existingParentDirs) return@forEach
                    val directory = File(subagentRoot, dirKey)
                    val files = directory.listFiles { file -> file.extension == "json" }
                    if (files == null && directory.exists()) {
                        issues += "部分子对话未能刷新，已保留此前统计。"
                        stamps.filterKeys { it.startsWith("child/$parentId/") }.forEach { (key, stamp) ->
                            sources[key] = ChildUsageSource(key, stamp, null)
                        }
                    }
                    files.orEmpty().forEach { file ->
                        val id = file.nameWithoutExtension
                        if (entries.containsKey(id) || parentId in deletedChats) return@forEach
                        val key = "child/$parentId/$id"
                        val stamp = "disk:${file.length()}:${file.lastModified()}"
                        if (stamps[key] == stamp) sources[key] = ChildUsageSource(key, stamp, null)
                        else {
                            val projected = parentFileLock(parentId).withLock {
                                when (val native = NativeMemorySubagent.projectSubagentUsage(file, id, parentId)) {
                                    is NativeMemorySubagent.SubagentUsageResult.Projected -> native.messages
                                    NativeMemorySubagent.SubagentUsageResult.Corrupt -> null
                                    NativeMemorySubagent.SubagentUsageResult.Fallback -> {
                                        val record = readRecord(file)
                                        if (record?.id == id && record.parentChatId == parentId) record.messages else null
                                    }
                                }
                            }
                            if (projected != null) {
                                sources[key] = ChildUsageSource(key, stamp, projected)
                            } else {
                                sources[key] = ChildUsageSource(key, stamps[key].orEmpty(), null)
                                issues += "部分子对话无法读取，统计可能不完整。"
                            }
                        }
                    }
                }
            }
            entries.values.forEach { entry -> synchronized(entry.lock) {
                val parent = entry.value.parentChatId
                if (parent in parentIds && retained(entry)) {
                    val key = "child/$parent/${entry.value.id}"
                    val stamp = "live:${entry.usageIdentity}:${entry.transcriptVersion}"
                    sources[key] = ChildUsageSource(key, stamp,
                        if (stamps[key] == stamp) null else snapshot(entry).messages)
                }
            } }
            ChildUsageRead(sources.values.toList(), issues.distinct())
        }

    private fun defaultFilesDirOrNull(): File? = runCatching { Core.appContext.filesDir }.getOrNull()

    private fun parentDirectoryKey(chatId: String): String {
        parentDirKeys[chatId]?.let { return it }
        val key = NativeCore.sha256Digest(chatId.toByteArray(Charsets.UTF_8)).toHexString()
        if (parentDirKeys.size >= 4096) parentDirKeys.clear()
        parentDirKeys[chatId] = key
        return key
    }

    private fun parentDirectory(chatId: String, filesDir: File = Core.appContext.filesDir): File =
        File(filesDir, "subagent_records/${parentDirectoryKey(chatId)}")

    private fun parentFileLock(chatId: String): Mutex = parentFileLocks.computeIfAbsent(chatId) { Mutex() }

    private fun retained(entry: Entry): Boolean = entry.value.parentChatId !in deletedChats &&
        entries[entry.value.id] === entry
}

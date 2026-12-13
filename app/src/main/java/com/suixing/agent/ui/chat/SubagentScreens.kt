package com.suixing.agent.ui.chat

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.agent.CHILD_EXCLUDED_TOOL_NAMES
import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.Core
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.SubagentLaunchOptions
import com.suixing.agent.data.SubagentProfile
import com.suixing.agent.data.resolveSubagentConfig
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.MiuixCardContainer
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.PageTopBarTextAction
import com.suixing.agent.ui.components.RowChevron
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarContentPadding
import com.suixing.agent.ui.settings.SubagentConfigEditor
import com.suixing.agent.ui.settings.rememberSubagentToolNames
import com.suixing.agent.ui.settings.subagentProfileValidation
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

private val SubagentListArrangement = Arrangement.spacedBy(12.dp)
private val SubagentCardContentPadding = PaddingValues(16.dp)
private val SubagentCardDetailsArrangement = Arrangement.spacedBy(6.dp)
private val SubagentCardDetailsModifier = Modifier.padding(16.dp)
private val SubagentCardModifier = Modifier.fillMaxWidth()
private val SubagentHeaderArrangement = Arrangement.spacedBy(8.dp)
private val CreateDialogColumnArrangement = Arrangement.spacedBy(SettingsStyle.FieldGap)
private val CreateDialogColumnBaseModifier = Modifier.fillMaxWidth().heightIn(max = 480.dp)
private val CreateDialogProperties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false)

@Immutable
private data class DeletingSubagent(val id: String, val name: String)

@Immutable
private data class SubagentHeading(val name: String, val status: SubagentStatus)

@Composable
internal fun SubagentListScreen(chatId: String, onBack: () -> Unit, onOpenChild: (String) -> Unit) {
    LaunchedEffect(chatId) { SubagentRecords.load(chatId) }
    val context = LocalContext.current
    val summaryFlow = remember(chatId) { SubagentRecords.summaries(chatId) }
    val tasks by summaryFlow.collectAsStateWithLifecycle(
        initialValue = remember(summaryFlow) {
            (summaryFlow as? kotlinx.coroutines.flow.StateFlow<List<ChildRunSummary>>)?.value.orEmpty()
        },
    )
    val pendingIds by remember {
        Core.gate.pending.map { it.keys }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember { Core.gate.pending.value.keys })
    val continuingIds by Core.engine.continuingIdsFlow.collectAsStateWithLifecycle()

    var creating by remember(chatId) { mutableStateOf(false) }
    var confirmClear by remember(chatId) { mutableStateOf(false) }
    var deletingChild by remember(chatId) { mutableStateOf<DeletingSubagent?>(null) }

    val hasFinished = remember(tasks) { tasks.any { !it.status.isActive() } }
    val bottomPadding = navBarContentPadding(16.dp).calculateBottomPadding()
    val listState = rememberLazyListState()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val useMiuix = LocalUseMiuix.current
    val onOpenCreate = remember(chatId) { { creating = true } }
    val onOpenClear = remember(chatId) { { confirmClear = true } }

    PageBackdropScaffold(
        title = "子智能体",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
        actions = {
            if (hasFinished) {
                PageTopBarTextAction(label = "清空", onClick = onOpenClear)
            }
            PageTopBarTextAction(label = "新建", onClick = onOpenCreate, primary = true)
        },
    ) { contentModifier, topPadding ->
        val listPadding = remember(topPadding, bottomPadding) {
            PaddingValues(start = 16.dp, top = topPadding + 16.dp, end = 16.dp, bottom = bottomPadding)
        }
        val listModifier = remember(contentModifier) {
            contentModifier.preferredFrameRate(FrameRateCategory.High)
        }
        LazyColumn(
            state = listState,
            modifier = listModifier,
            contentPadding = listPadding,
            verticalArrangement = SubagentListArrangement,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (tasks.isEmpty()) {
                item(key = "subagent-empty", contentType = "empty") {
                    Text(
                        "当前会话还没有子智能体记录。可由助手自动派发，或点击右上角「新建」手动创建子任务。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(tasks, key = { it.id }, contentType = { "subagent" }) { child ->
                val waitingApproval = child.id in pendingIds
                val continuing = child.id in continuingIds
                val openChild = remember(onOpenChild, child.id) { { onOpenChild(child.id) } }
                val stopChild = remember(chatId, child.id) { { Core.engine.cancelSubagent(chatId, child.id); Unit } }
                val requestDelete = remember(child.id, child.name) {
                    { deletingChild = DeletingSubagent(child.id, child.name) }
                }
                val retryChild = remember(chatId, child.id, context, onOpenChild) {
                    {
                        if (!Core.engine.isSubagentContinuing(child.id)) {
                            val parentTitle = parentTitleFor(chatId)
                            val appContext = context.applicationContext
                            Core.appScope.launch(Dispatchers.Main.immediate) {
                                try {
                                    Core.engine.continueSubagent(
                                        parentChatId = chatId,
                                        parentTitle = parentTitle,
                                        childId = child.id,
                                        followUpText = null,
                                        settings = Core.settings.peekOrDefault(),
                                        registry = Core.tools,
                                        capabilities = Core.capabilities,
                                        skills = Core.skills,
                                        memory = Core.memory,
                                        profile = Core.profile,
                                        gate = Core.gate,
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    Toast.makeText(appContext, failure.message ?: "无法重试子任务", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        onOpenChild(child.id)
                    }
                }
                SubagentTaskCard(
                    child = child,
                    waitingApproval = waitingApproval,
                    continuing = continuing,
                    useMiuix = useMiuix,
                    onOpen = openChild,
                    onStop = stopChild,
                    onRetry = retryChild,
                    onDelete = requestDelete,
                )
            }
        }
    }

    if (creating) {
        CreateSubagentDialog(
            chatId = chatId,
            onDismiss = { creating = false },
            onCreated = { id ->
                creating = false
                onOpenChild(id)
            },
        )
    }

    if (confirmClear) {
        SuixingDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空已结束的子任务？") },
            text = { Text("将删除本会话内所有已完成、失败或已取消的子智能体记录；仍在运行中的子任务会保留。") },
            confirmButton = { dialog ->
                SuixingTextButton(onClick = {
                    dialog.closeThen {
                        confirmClear = false
                        val appContext = context.applicationContext
                        Core.appScope.launch {
                            try {
                                SubagentRecords.clearFinished(chatId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                withContext(Dispatchers.Main.immediate) {
                                    Toast.makeText(appContext, failure.message ?: "清空记录失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }) { Text("清空") }
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen { confirmClear = false } }) { Text("取消") }
            },
        )
    }

    deletingChild?.let { child ->
        SuixingDialog(
            onDismissRequest = { deletingChild = null },
            title = { Text("删除子任务记录？") },
            text = { Text("将永久删除“${child.name}”的执行日志与记录。") },
            confirmButton = { dialog ->
                SuixingTextButton(onClick = {
                    dialog.closeThen {
                        deletingChild = null
                        val appContext = context.applicationContext
                        Core.appScope.launch {
                            try {
                                SubagentRecords.deleteRecord(chatId, child.id)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                withContext(Dispatchers.Main.immediate) {
                                    Toast.makeText(appContext, failure.message ?: "删除记录失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }) { Text("删除") }
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen { deletingChild = null } }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SubagentTaskCard(
    child: ChildRunSummary,
    waitingApproval: Boolean,
    continuing: Boolean,
    useMiuix: Boolean,
    onOpen: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    if (useMiuix) {
        MiuixCardContainer(onClick = onOpen, contentPadding = SubagentCardContentPadding) {
            Column(verticalArrangement = SubagentCardDetailsArrangement) {
                SubagentSummaryCardContent(child, waitingApproval, continuing, onOpen, onStop, onRetry, onDelete)
            }
        }
    } else {
        Surface(
            onClick = onOpen,
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = SubagentCardModifier,
        ) {
            Column(SubagentCardDetailsModifier, verticalArrangement = SubagentCardDetailsArrangement) {
                SubagentSummaryCardContent(child, waitingApproval, continuing, onOpen, onStop, onRetry, onDelete)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentSummaryCardContent(
    child: ChildRunSummary,
    waitingApproval: Boolean,
    continuing: Boolean,
    onOpen: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusText = when {
        waitingApproval -> "待审批"
        child.status == SubagentStatus.RUNNING -> "执行中"
        child.status == SubagentStatus.QUEUED -> "排队中"
        child.status == SubagentStatus.COMPLETED -> "已完成"
        child.status == SubagentStatus.FAILED -> "失败"
        else -> "已取消"
    }
    val tone = when {
        waitingApproval -> Tone.WARN
        child.status == SubagentStatus.RUNNING -> Tone.INFO
        child.status == SubagentStatus.QUEUED -> Tone.OFF
        child.status == SubagentStatus.COMPLETED -> Tone.OK
        child.status == SubagentStatus.FAILED -> Tone.WARN
        else -> Tone.OFF
    }
    Row(
        modifier = SubagentCardModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = SubagentHeaderArrangement,
    ) {
        Text(
            child.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        StatusPill(text = statusText, tone = tone)
    }
    val meta = remember(child) { formatSubagentSummaryMeta(child) }
    if (meta.isNotBlank()) {
        Text(
            meta,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val preview = remember(child, waitingApproval) {
        when {
            waitingApproval -> child.statusLine.ifBlank { "等待工具调用确认…" }
            child.status == SubagentStatus.RUNNING && child.currentTool.isNotBlank() -> "正在调用 ${child.currentTool}"
            child.status == SubagentStatus.RUNNING && child.statusLine.isNotBlank() -> child.statusLine
            !child.status.isActive() && child.result.isNotBlank() -> child.result
            else -> child.task
        }
    }
    if (preview.isNotBlank()) {
        Text(
            preview,
            style = MaterialTheme.typography.bodySmall,
            color = if (child.status == SubagentStatus.FAILED && !waitingApproval) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    FlowRow(horizontalArrangement = SubagentHeaderArrangement) {
        if (waitingApproval) {
            SuixingTextButton(onClick = onOpen) { Text("去审批") }
        }
        if (child.status.isActive()) {
            SuixingTextButton(onClick = onStop) { Text("停止") }
        } else {
            if (child.status == SubagentStatus.FAILED || child.status == SubagentStatus.CANCELLED) {
                SuixingTextButton(enabled = !continuing, onClick = onRetry) {
                    Text(if (continuing) "启动中…" else "重试")
                }
            }
            SuixingTextButton(onClick = onDelete) { Text("删除") }
        }
    }
}

@Composable
private fun CreateSubagentDialog(
    chatId: String,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val canAttachToParent by remember(chatId) {
        Core.engine.subagentAvailabilityFlow.map { chatId in it }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember(chatId) { Core.engine.canCreateSubagent(chatId) })
    val settings by Core.settings.flow.collectAsStateWithLifecycle(
        initialValue = remember { Core.settings.peekOrDefault() },
    )
    val availableTools = rememberSubagentToolNames()
    var name by remember { mutableStateOf("") }
    var task by remember { mutableStateOf("") }
    var context by remember { mutableStateOf("") }
    var selectedProfileId by remember(settings.defaultSubagentProfileId) {
        mutableStateOf<String?>(settings.defaultSubagentProfileId.takeIf { it.isNotBlank() })
    }
    var customizeConfig by remember { mutableStateOf(false) }
    var draft by remember(settings.defaultSubagentProfileId) {
        mutableStateOf(
            settings.subagentProfiles.firstOrNull { it.id == settings.defaultSubagentProfileId }
                ?: SubagentProfile(id = "manual_${UUID.randomUUID().toString().take(8)}", name = "本次配置"),
        )
    }
    var templateMenuOpen by remember { mutableStateOf(false) }
    val templateAnchorWidthPx = remember { IntArray(1) }
    val density = LocalDensity.current
    var error by remember { mutableStateOf("") }
    val dialogScroll = rememberScrollState()
    val dialogColumnModifier = remember(dialogScroll) {
        CreateDialogColumnBaseModifier.verticalScroll(dialogScroll)
    }

    val selectedProfile = remember(selectedProfileId, settings.subagentProfiles) {
        selectedProfileId?.let { id -> settings.subagentProfiles.firstOrNull { it.id == id } }
    }
    val launchOptions = remember(selectedProfileId, customizeConfig, draft) {
        if (customizeConfig) {
            SubagentLaunchOptions(profileId = draft.id, draftProfile = draft)
        } else {
            SubagentLaunchOptions(profileId = selectedProfileId ?: "")
        }
    }
    val previewConfig: ChildRunConfig? = remember(chatId, canAttachToParent, launchOptions, settings, availableTools) {
        val catalogue = availableTools.orEmpty().toSet() - CHILD_EXCLUDED_TOOL_NAMES
        if (canAttachToParent) {
            runCatching { Core.engine.previewSubagent(chatId, launchOptions) }.getOrNull()
        } else {
            null
        } ?: runCatching { settings.resolveSubagentConfig(launchOptions, catalogue).config }.getOrNull()
    }

    SuixingDialog(
        onDismissRequest = onDismiss,
        properties = CreateDialogProperties,
        title = { Text("新建子任务") },
        text = {
            Column(
                modifier = dialogColumnModifier,
                verticalArrangement = CreateDialogColumnArrangement,
            ) {
                Text(
                    if (canAttachToParent) {
                        "当前主任务正在运行：创建后将与主任务并发执行，完成后自动把结果回传给主对话汇总。"
                    } else {
                        "当前没有运行中的主任务：将作为独立子任务执行并保留完整对话记录。"
                    },
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CompactOutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("任务名称（可选）") },
                    placeholder = { Text("留空则自动取任务首行") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompactOutlinedTextField(
                    value = task,
                    onValueChange = { task = it; if (error.isNotBlank()) error = "" },
                    label = { Text("任务目标 *") },
                    placeholder = { Text("清晰描述子任务要完成的事情和输出格式") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompactOutlinedTextField(
                    value = context,
                    onValueChange = { context = it },
                    label = { Text("补充上下文（可选）") },
                    placeholder = { Text("粘贴相关路径、约束或片段；子任务不读取主会话历史") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Box(Modifier.fillMaxWidth().onSizeChanged { templateAnchorWidthPx[0] = it.width }) {
                    val templateTitle = selectedProfile?.name ?: "跟随父任务 / 默认子任务设置"
                    SettingRow(
                        title = "子任务模板",
                        subtitle = templateTitle,
                        onClick = { templateMenuOpen = true },
                        control = { RowChevron() },
                    )
                    ActionMenu(
                        expanded = templateMenuOpen,
                        onDismissRequest = { templateMenuOpen = false },
                        anchorWidth = with(density) { templateAnchorWidthPx[0].toDp() },
                    ) {
                        ActionMenuItem(
                            text = { Text("跟随父任务 / 默认设置") },
                            selected = selectedProfile == null,
                            onClick = {
                                templateMenuOpen = false
                                selectedProfileId = null
                                draft = SubagentProfile(id = "manual_${UUID.randomUUID().toString().take(8)}", name = "本次配置")
                            },
                        )
                        settings.subagentProfiles.forEach { profile ->
                            ActionMenuItem(
                                text = { Text(profile.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                selected = profile.id == selectedProfileId,
                                onClick = {
                                    templateMenuOpen = false
                                    selectedProfileId = profile.id
                                    draft = profile.copy(name = profile.name)
                                },
                            )
                        }
                    }
                }
                SettingRow(
                    title = "仅本次覆盖参数",
                    subtitle = "不影响已保存的模板",
                    control = {
                        SettingsSwitch(
                            checked = customizeConfig,
                            onCheckedChange = { customizeConfig = it },
                        )
                    },
                )
                if (customizeConfig) {
                    if (availableTools == null) {
                        Text("正在读取工具目录…", style = SettingsStyle.description)
                    } else {
                        SubagentConfigEditor(
                            profile = draft,
                            onChange = { draft = it },
                            settings = settings,
                            toolNames = availableTools,
                        )
                    }
                }
                previewConfig?.let { preview ->
                    SuixingHorizontalDivider()
                    Text("生效预览", style = SettingsStyle.metadata)
                    Text(
                        "${preview.assistantName} · ${preview.model.ifBlank { "默认模型" }} · ${subagentApprovalLabel(preview.approvalMode)} · 工具 ${preview.allowedTools.size} 个",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (error.isNotBlank()) {
                    Text(error, style = SettingsStyle.description, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { dialog ->
            SuixingTextButton(onClick = {
                val trimmedTask = task.trim()
                val validation = when {
                    trimmedTask.isBlank() -> "请填写任务目标。"
                    customizeConfig -> subagentProfileValidation(draft, settings, availableTools.orEmpty())
                    else -> null
                }
                if (validation != null) {
                    error = validation
                    return@SuixingTextButton
                }
                try {
                    val snapshot = if (Core.engine.canCreateSubagent(chatId)) {
                        Core.engine.createSubagent(
                            chatId = chatId,
                            task = trimmedTask,
                            context = context.trim(),
                            name = name.trim(),
                            options = launchOptions,
                        )
                    } else {
                        Core.engine.launchStandaloneSubagent(
                            parentChatId = chatId,
                            parentTitle = parentTitleFor(chatId),
                            task = trimmedTask,
                            context = context.trim(),
                            name = name.trim(),
                            options = launchOptions,
                            settings = Core.settings.peekOrDefault(),
                            registry = Core.tools,
                            capabilities = Core.capabilities,
                            skills = Core.skills,
                            memory = Core.memory,
                            profile = Core.profile,
                            gate = Core.gate,
                        )
                    }
                    dialog.closeThen { onCreated(snapshot.id) }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    error = failure.message ?: "启动子任务失败。"
                }
            }) { Text("启动") }
        },
        dismissButton = { dialog ->
            SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("取消") }
        },
    )
}

internal fun parentTitleFor(chatId: String): String =
    runCatching { Core.chats.conversations.value.firstOrNull { it.id == chatId }?.title.orEmpty() }
        .getOrDefault("")
        .ifBlank { "对话" }

internal fun formatSubagentSummaryMeta(child: ChildRunSummary): String = buildList {
    child.config.model.takeIf { it.isNotBlank() }?.let { add(it) }
    child.config.profileName.takeIf { it.isNotBlank() }?.let { add(it) }
    val end = child.finishedAt
    if (end != null && end >= child.createdAt) {
        add(formatDuration(end - child.createdAt))
    }
    if (child.totalTokens > 0) {
        add("${child.totalTokens} tokens")
    }
}.joinToString(" · ")

/** Each navigation destination opens one persistent child conversation. */
@Composable
internal fun SubagentConversationScreen(
    chatId: String,
    id: String,
    readingState: SaveableStateHolder,
    onBack: () -> Unit,
) {
    LaunchedEffect(chatId) { SubagentRecords.load(chatId) }
    val recordFlow = remember(id) { SubagentRecords.record(id) }
    val heading by remember(recordFlow) {
        recordFlow.map { child -> child?.let { SubagentHeading(it.name, it.status) } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = remember(recordFlow) { recordFlow.value?.let { SubagentHeading(it.name, it.status) } },
    )
    var details by remember(id) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val onOpenDetails = remember(id) { { details = true } }
    val onDismissDetails = remember(id) { { details = false } }
    PageBackdropScaffold(
        title = heading?.name ?: "子智能体",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
        subtitle = heading?.status?.let { "子智能体 · ${subagentStatusLabel(it)}" },
        actions = { if (heading != null) PageTopBarTextAction(label = "详情", onClick = onOpenDetails) },
    ) { contentModifier, topPadding ->
        readingState.SaveableStateProvider("child:$id") {
            SubagentConversation(
                chatId,
                id,
                details,
                onDismissDetails = onDismissDetails,
                modifier = contentModifier,
                listState = listState,
                topPadding = topPadding,
            )
        }
    }
}

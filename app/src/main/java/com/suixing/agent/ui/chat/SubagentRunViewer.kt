package com.suixing.agent.ui.chat

import android.widget.Toast
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.Core
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.Roles
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.MiuixExtraIcons
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.suixingVector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val ExpansionSaver = mapSaver<androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>>(
    save = { it.toMap() },
    restore = { values -> mutableStateMapOf<String, Boolean>().apply {
        values.forEach { (key, value) -> put(key, value as Boolean) }
    } },
)

@OptIn(ExperimentalFoundationApi::class)
private val SubagentCacheWindow = LazyLayoutCacheWindow(aheadFraction = 0.75f, behindFraction = 0.5f)
private val SubagentListArrangement = Arrangement.spacedBy(16.dp)
private val SubagentTimeSpacerModifier = Modifier.height(12.dp)
private val SubagentFooterModifier = Modifier
    .fillMaxWidth()
    .navigationBarsPadding()
    .imePadding()
    .padding(horizontal = 16.dp, vertical = 8.dp)
private val SubagentInputRowModifier = Modifier.fillMaxWidth()
private val SubagentInputRowArrangement = Arrangement.spacedBy(8.dp)
private val SubagentSendIconModifier = Modifier.size(18.dp)
private val SubagentFooterSpacerModifier = Modifier.height(6.dp)
private val SubagentDetailsHeightModifier = Modifier.heightIn(max = 480.dp)
private val SubagentRowPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val SubagentRowFadeInSpec = tween<Float>(180)
private val SubagentRowFadeOutSpec = tween<Float>(120)
private val SubagentNoOpBranch: (String, String) -> Unit = { _, _ -> }
private val SubagentNoOpUnit: () -> Unit = {}
private val SubagentNoOpEdit: (com.suixing.agent.data.StoredMessage) -> Unit = {}

private fun anyPointerPressed(changes: List<PointerInputChange>): Boolean {
    for (index in changes.indices) {
        if (changes[index].pressed) return true
    }
    return false
}

/** Only the selected child subscribes to token updates; reading state belongs to that child. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SubagentConversation(
    chatId: String,
    id: String,
    details: Boolean,
    onDismissDetails: () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    topPadding: Dp = 0.dp,
) {
    val record by remember(id) { SubagentRecords.record(id) }.collectAsStateWithLifecycle()
    val approval by remember(id) { Core.gate.pending.map { it[id] }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = remember(id) { Core.gate.pending.value[id] })
    val settings by remember { Core.settings.flow.distinctUntilChanged { a, b -> a.sameForChat(b) } }
        .collectAsStateWithLifecycle(initialValue = remember { Core.settings.peekOrDefault() })
    val value = record
    if (value == null) {
        Text("正在读取对话…", modifier.padding(top = topPadding).padding(SettingsStyle.PageMargin))
        return
    }
    val runElapsed = rememberRunElapsed(value.createdAt, value.status.isActive(), id)
    val finishedElapsed = value.finishedAt?.let { (it - value.createdAt).coerceAtLeast(0L) } ?: 0L
    val isActive = value.status.isActive()
    val history = remember(IdentityKey(value.messages), isActive) {
        subagentHistory(value.messages, running = isActive)
    }
    val rows = remember(
        IdentityKey(history),
        value.status,
        value.liveReasoning,
        value.liveText,
        value.currentTool,
        value.currentToolArgs,
        value.result,
    ) {
        subagentTranscript(value, history)
    }
    val scope = rememberCoroutineScope()
    val atBottom by remember(listState) { derivedStateOf { !listState.canScrollForward } }
    var followLatest by rememberSaveable(id) { mutableStateOf(true) }
    val expanded = rememberSaveable(id, saver = ExpansionSaver) { mutableStateMapOf<String, Boolean>() }
    val expansion = remember(id) { ReasoningExpansion(id, expanded) }
    val position = remember(listState) { TranscriptPosition(listState) }
    var pressed by remember { mutableStateOf(false) }
    val followNow = rememberUpdatedState {
        followLatest && settings.autoFollow && !pressed && !listState.isScrollInProgress
    }
    SideEffect {
        position.following = { followNow.value() }
        position.reading = { !followLatest && !pressed && !listState.isScrollInProgress }
    }
    val assistant = settings.assistant(value.config.assistantId)
    val bubbleWidth = LocalConfiguration.current.screenWidthDp.dp * settings.bubbleWidthFraction
    val bottomPadding = 16.dp
    val context = LocalContext.current
    val copyResult = rememberCopyToClipboard()
    var input by rememberSaveable(id) { mutableStateOf("") }
    var actionError by remember(id) { mutableStateOf("") }
    var submitting by remember(id) { mutableStateOf(false) }
    val continuing by remember(id) { Core.engine.continuingIdsFlow.map { id in it }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = remember(id) { Core.engine.isSubagentContinuing(id) })
    val busy = submitting || continuing
    val latestIsActive by rememberUpdatedState(isActive)
    val latestBusy by rememberUpdatedState(busy)
    val latestInput by rememberUpdatedState(input)
    val launchContinuation = remember(chatId, id, context) {
        { followUp: String? ->
            if (!latestBusy && !Core.engine.isSubagentContinuing(id)) {
                submitting = true
                actionError = ""
                if (followUp != null) {
                    input = ""
                    followLatest = true
                }
                val parentTitle = parentTitleFor(chatId)
                val appContext = context.applicationContext
                Core.appScope.launch(Dispatchers.Main.immediate) {
                    try {
                        Core.engine.continueSubagent(
                            parentChatId = chatId,
                            parentTitle = parentTitle,
                            childId = id,
                            followUpText = followUp,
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
                        if (followUp != null && input.isBlank()) {
                            input = followUp
                        }
                        val message = failure.message ?: if (followUp == null) "重试子任务失败" else "继续执行子任务失败"
                        actionError = message
                        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                    } finally {
                        submitting = false
                    }
                }
            }
        }
    }
    val submitInput = remember(chatId, id, launchContinuation) {
        {
            val trimmed = latestInput.trim()
            if (trimmed.isNotEmpty() && !latestBusy) {
                actionError = ""
                if (latestIsActive) {
                    if (Core.engine.steerSubagent(chatId, id, trimmed)) {
                        input = ""
                        followLatest = true
                    } else {
                        actionError = "当前无法补充指令，子任务可能已接近结束。"
                    }
                } else {
                    launchContinuation(trimmed)
                }
            }
        }
    }
    val onInputChange = remember(id) {
        { next: String ->
            input = next
            if (actionError.isNotBlank()) actionError = ""
        }
    }
    val onKeyboardActions = remember(submitInput) { KeyboardActions(onSend = { submitInput() }) }
    val onRetryClick = remember(launchContinuation) { { launchContinuation(null) } }
    val latestResult by rememberUpdatedState(value.result)
    val onCopyClick = remember(copyResult) { { copyResult(latestResult) } }
    LaunchedEffect(listState) {
        // The initial unmeasured list reports canScrollForward=false. It must not overwrite
        // a restored child's saved reading mode before the first layout.
        var scrolled = false
        snapshotFlow { listState.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
            if (scrolling) {
                scrolled = true
                followLatest = false
            } else if (scrolled) {
                followLatest = !listState.canScrollForward
                scrolled = false
            }
        }
    }
    LaunchedEffect(position) {
        snapshotFlow { Triple(followLatest, pressed, listState.isScrollInProgress) }
            .collect { position.interactionChanged() }
    }
    val rootModifier = remember(modifier) { modifier.fillMaxSize() }
    val listContentPadding = remember(topPadding, bottomPadding) {
        PaddingValues(start = 16.dp, top = topPadding + 16.dp, end = 16.dp, bottom = bottomPadding)
    }
    Column(rootModifier) {
        CompositionLocalProvider(LocalChatReadOnly provides true, LocalTranscriptPosition provides position) {
            val listModifier = remember(this, id, position) {
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .preferredFrameRate(FrameRateCategory.High)
                    .transcriptPosition(position)
                    .pointerInput(id) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            pressed = true
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                } while (anyPointerPressed(event.changes))
                            } finally { pressed = false }
                        }
                    }
            }
            LazyColumn(
                modifier = listModifier,
                state = listState,
                cacheWindow = SubagentCacheWindow,
                contentPadding = listContentPadding,
                verticalArrangement = SubagentListArrangement,
            ) {
                itemsIndexed(rows, key = { index, row ->
                    if (row.message.role == Roles.USER || row.message.role == Roles.SYSTEM) row.message.id else "$id:reply:$index"
                }, contentType = { _, row ->
                    when (row.message.role) {
                        Roles.USER -> "user"
                        Roles.SYSTEM -> "system"
                        else -> "reply"
                    }
                }) { index, row ->
                    val reply = row.message.role == Roles.ASSISTANT || row.message.role == Roles.TOOL
                    val streaming = reply && index == rows.lastIndex && value.status.isActive()
                    val rowAnimModifier = remember(this) {
                        Modifier.animateItem(
                            fadeInSpec = SubagentRowFadeInSpec,
                            placementSpec = SubagentRowPlacementSpec,
                            fadeOutSpec = SubagentRowFadeOutSpec,
                        )
                    }
                    CompositionLocalProvider(LocalReadingRowKey provides "$id:$index") {
                        Column(rowAnimModifier) {
                            if (settings.showTimestamps && row.showTimeLabel) {
                                TimeLabel(row.message.timestamp)
                                Spacer(SubagentTimeSpacerModifier)
                            }
                            if (reply) {
                                val parts = remember(IdentityKey(row.parts), settings.showReasoning) {
                                    if (settings.showReasoning) row.parts else row.parts.filterNot { it is Part.Thinking }
                                }
                                SelectableWhenArmed(enabled = !streaming && !expansion.completionDeferred(id)) {
                                AssistantRow(
                                    parts = parts, streaming = streaming, name = value.config.assistantName,
                                    face = assistant?.face.orEmpty(), avatarPath = assistant?.avatarPath.orEmpty(),
                                    runningTool = value.currentTool.takeIf { streaming && it.isNotBlank() },
                                    message = row.message, runId = id, usage = row.usage,
                                    runningElapsed = runElapsed, runElapsedMs = finishedElapsed,
                                    engineLabel = value.config.model, expandTools = settings.expandTools,
                                    expandReasoning = settings.expandReasoning, reasoningMaxHeight = settings.reasoningHeight.dp,
                                    followReasoning = settings.followReasoning, bubbleMaxWidth = bubbleWidth,
                                    reasoningExpansion = expansion, card = settings.assistantCard,
                                    flatPad = settings.flatPaddingDp.dp, fileActivities = row.fileActivities,
                                )
                                }
                            } else MessageRow(
                                row = row, assistantName = value.config.assistantName,
                                showReasoning = settings.showReasoning, expandTools = settings.expandTools,
                                reasoningMaxHeight = settings.reasoningHeight.dp, bubbleMaxWidth = bubbleWidth,
                                contextWindow = 0, reasoningExpansion = expansion,
                                onBranch = SubagentNoOpBranch, onRegenerate = SubagentNoOpUnit, onEdit = SubagentNoOpEdit,
                            )
                        }
                    }
                }
            }
        }
        Column(SubagentFooterModifier) {
            if (value.saveError.isNotBlank()) {
                Text(value.saveError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (actionError.isNotBlank()) {
                Text(actionError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (value.statusLine.isNotBlank()) {
                Text(
                    value.statusLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (value.status == SubagentStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!isActive && (value.status == SubagentStatus.FAILED || value.status == SubagentStatus.CANCELLED) &&
                value.result.isNotBlank() && value.result != value.statusLine) {
                SelectionContainer {
                    Text(
                        value.result,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (value.status == SubagentStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            approval?.let { request ->
                val allowApproval = remember(id, request.id) {
                    { Core.gate.resolve(id, true, expectedRequestId = request.id) }
                }
                val denyApproval = remember(id, request.id) {
                    { Core.gate.resolve(id, false, expectedRequestId = request.id) }
                }
                Text("等待审批：${request.toolName}", style = MaterialTheme.typography.bodyMedium)
                val argsPreview = request.args.trim()
                if (argsPreview.isNotEmpty() && argsPreview != "{}") {
                    Text(
                        argsPreview,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row {
                    SuixingTextButton(onClick = allowApproval) { Text("允许一次") }
                    SuixingTextButton(onClick = denyApproval) { Text("拒绝") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    subagentStatusLabel(value.status),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!atBottom) {
                    val jumpToLatest = remember(scope, listState, position) {
                        {
                            followLatest = true
                            position.requestLatest()
                            scope.launch {
                                listState.pinToBottom()
                                position.rebaseAfterNavigation()
                            }
                            Unit
                        }
                    }
                    SuixingTextButton(onClick = jumpToLatest) { Text("最新") }
                }
                if (!isActive && value.result.isNotBlank()) {
                    SuixingTextButton(onClick = onCopyClick) {
                        Text(if (value.status == SubagentStatus.COMPLETED) "复制结论" else "复制错误")
                    }
                }
                if (value.status == SubagentStatus.FAILED || value.status == SubagentStatus.CANCELLED) {
                    SuixingTextButton(enabled = !busy, onClick = onRetryClick) {
                        Text(if (busy) "启动中…" else "重试")
                    }
                }
                if (isActive) {
                    val cancelSubagent = remember(chatId, id) {
                        { Core.engine.cancelSubagent(chatId, id); Unit }
                    }
                    SuixingTextButton(onClick = cancelSubagent) { Text("停止") }
                }
            }
            Spacer(SubagentFooterSpacerModifier)
            val canSend = !busy && input.isNotBlank()
            Row(
                modifier = SubagentInputRowModifier,
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = SubagentInputRowArrangement,
            ) {
                CompactOutlinedTextField(
                    value = input,
                    onValueChange = onInputChange,
                    enabled = !busy,
                    placeholder = {
                        Text(if (isActive) "向子任务补充或纠正指令…" else "继续追问或追加子任务要求…")
                    },
                    minLines = 1,
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = onKeyboardActions,
                    modifier = Modifier.weight(1f),
                )
                SuixingIconButton(
                    onClick = submitInput,
                    enabled = canSend,
                    colors = IconButtonDefaults.filledIconButtonColors(),
                ) {
                    Icon(
                        imageVector = suixingVector(R.drawable.ic_arrow_up, MiuixExtraIcons.Send),
                        contentDescription = if (isActive) "发送补充指令" else "继续子任务",
                        modifier = SubagentSendIconModifier,
                    )
                }
            }
        }
    }
    if (details) {
        val detailsScroll = rememberScrollState()
        val detailsColumnModifier = remember(detailsScroll) {
            SubagentDetailsHeightModifier.verticalScroll(detailsScroll)
        }
        val totalTokens = remember(value.messages) {
            value.messages.sumOf { msg ->
                if (msg.role == Roles.ASSISTANT) (msg.promptTokens + msg.completionTokens).coerceAtLeast(0) else 0
            }
        }
        val elapsedMs = if (isActive) runElapsed.value else finishedElapsed
        val runtimeSummary = remember(elapsedMs, totalTokens) {
            buildList {
                if (elapsedMs > 0L) add("耗时 ${formatRunElapsed(elapsedMs)}")
                if (totalTokens > 0) add("Token $totalTokens")
            }.joinToString(" · ")
        }
        SuixingDialog(
            onDismissRequest = onDismissDetails, title = { Text("对话详情") },
            text = {
                Column(detailsColumnModifier) {
                    Text(subagentStatusLabel(value.status), style = MaterialTheme.typography.titleMedium)
                    if (runtimeSummary.isNotBlank()) {
                        Text(runtimeSummary, style = SettingsStyle.description)
                    }
                    if ((value.status == SubagentStatus.FAILED || value.status == SubagentStatus.CANCELLED) && value.result.isNotBlank()) {
                        SelectionContainer { Text(value.result, style = MaterialTheme.typography.bodySmall,
                            color = if (value.status == SubagentStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    SubagentEffectiveConfig(value.config)
                    if (value.context.isNotBlank()) {
                        Text("主代理提供的上下文", style = MaterialTheme.typography.titleSmall)
                        SelectionContainer { Text(value.context, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen(onDismissDetails) }) { Text("关闭") } },
        )
    }
}

@Composable
internal fun SubagentEffectiveConfig(config: ChildRunConfig) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val onToggleExpanded = remember { { expanded = !expanded } }
    val allowedSummary = remember(config.allowedTools) {
        config.allowedTools.joinToString("、").ifBlank { "没有获准的工具" }
    }
    Text("模板：${config.profileName}", style = SettingsStyle.description)
    Text("助手：${config.assistantName}", style = SettingsStyle.description)
    Text("模型：${config.model}", style = SettingsStyle.description)
    Text("审批：${subagentApprovalLabel(config.approvalMode)} · 工具 ${config.allowedTools.size} 个", style = SettingsStyle.description)
    Text("预算：${if (config.maxToolRounds == 0) "不限轮数" else "${config.maxToolRounds} 轮"}，${if (config.timeoutSeconds == 0) "不限时" else "${config.timeoutSeconds} 秒"}",
        style = SettingsStyle.description)
    if (config.extraInstructions.isNotBlank()) {
        Text("补充要求：${config.extraInstructions}", style = SettingsStyle.description)
    }
    SuixingTextButton(onClick = onToggleExpanded) { Text(if (expanded) "收起工具范围" else "查看工具范围") }
    if (expanded) SelectionContainer {
        Column {
            Text(allowedSummary, style = SettingsStyle.description)
            config.allowedActions.forEach { (tool, actions) ->
                Text("$tool：${actions.joinToString("、")}", style = SettingsStyle.description)
            }
        }
    }
}

internal fun subagentStatusLabel(status: SubagentStatus): String = when (status) {
    SubagentStatus.QUEUED -> "排队中"
    SubagentStatus.RUNNING -> "执行中"
    SubagentStatus.COMPLETED -> "已完成"
    SubagentStatus.FAILED -> "失败"
    SubagentStatus.CANCELLED -> "已取消"
}
internal fun subagentApprovalLabel(mode: ApprovalMode): String = when (mode) {
    ApprovalMode.ASK -> "每次询问"
    ApprovalMode.AUTO -> "自动"
    ApprovalMode.DENY -> "拒绝"
}

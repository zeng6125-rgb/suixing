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
import com.suixing.agent.agent.ChildRunRecord
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.ChildRunConfig
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.DefaultListCacheWindow
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.MiuixExtraIcons
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.imePaddingBottom
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.suixingVector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val ExpansionSaver = mapSaver<androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>>(
    save = { it.toMap() },
    restore = { values -> mutableStateMapOf<String, Boolean>().apply {
        values.forEach { (key, value) -> put(key, value as Boolean) }
    } },
)

private val SubagentListArrangement = Arrangement.spacedBy(16.dp)
private val SubagentTimeSpacerModifier = Modifier.height(12.dp)
private val SubagentFooterPaddingModifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
private val SubagentInputRowModifier = Modifier.fillMaxWidth()
private val SubagentInputRowArrangement = Arrangement.spacedBy(8.dp)
private val SubagentSendIconModifier = Modifier.size(18.dp)
private val SubagentSendKeyboardOptions = KeyboardOptions(imeAction = ImeAction.Send)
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
private val SubagentNoOpEdit: (StoredMessage) -> Unit = {}

@Immutable
internal data class SubagentViewerSettings(
    val autoFollow: Boolean,
    val bubbleWidthFraction: Float,
    val showTimestamps: Boolean,
    val showReasoning: Boolean,
    val expandTools: Boolean,
    val expandReasoning: Boolean,
    val reasoningHeight: Int,
    val followReasoning: Boolean,
    val assistantCard: Boolean,
    val flatPaddingDp: Int,
    val assistantFace: String,
    val assistantAvatarPath: String,
)

internal fun AppSettings.toSubagentViewerSettings(assistantId: String): SubagentViewerSettings {
    val resolved = assistant(assistantId)
    return SubagentViewerSettings(
        autoFollow = autoFollow,
        bubbleWidthFraction = bubbleWidthFraction,
        showTimestamps = showTimestamps,
        showReasoning = showReasoning,
        expandTools = expandTools,
        expandReasoning = expandReasoning,
        reasoningHeight = reasoningHeight,
        followReasoning = followReasoning,
        assistantCard = assistantCard,
        flatPaddingDp = flatPaddingDp,
        assistantFace = resolved?.face.orEmpty(),
        assistantAvatarPath = resolved?.avatarPath.orEmpty(),
    )
}

@Immutable
internal data class SubagentFooterState(
    val status: SubagentStatus,
    val saveError: String,
    val statusLine: String,
    val result: String,
)

internal fun ChildRunRecord.toSubagentFooterState(): SubagentFooterState = SubagentFooterState(
    status = status,
    saveError = saveError,
    statusLine = statusLine,
    result = result,
)

@Immutable
internal data class SubagentDetailsState(
    val status: SubagentStatus,
    val createdAt: Long,
    val finishedAt: Long?,
    val result: String,
    val config: ChildRunConfig,
    val context: String,
    val messages: List<StoredMessage>,
)

internal fun ChildRunRecord.toSubagentDetailsState(): SubagentDetailsState = SubagentDetailsState(
    status = status,
    createdAt = createdAt,
    finishedAt = finishedAt,
    result = result,
    config = config,
    context = context,
    messages = messages,
)

private fun sameDetailsState(a: SubagentDetailsState?, b: SubagentDetailsState?): Boolean {
    if (a === b) return true
    if (a == null || b == null) return false
    return a.status == b.status &&
        a.createdAt == b.createdAt &&
        a.finishedAt == b.finishedAt &&
        a.result == b.result &&
        a.config == b.config &&
        a.context == b.context &&
        (a.messages === b.messages || a.messages == b.messages)
}

private fun anyPointerPressed(changes: List<PointerInputChange>): Boolean {
    for (index in changes.indices) {
        if (changes[index].pressed) return true
    }
    return false
}

/** Only the selected child subscribes to token updates; reading state belongs to that child. */
@Composable
internal fun SubagentConversation(
    chatId: String,
    id: String,
    details: Boolean,
    onDismissDetails: () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    topPadding: Dp = 0.dp,
    applyImePadding: Boolean = false,
) {
    val recordFlow = remember(id) { SubagentRecords.record(id) }
    val loaded by remember(recordFlow) {
        recordFlow.map { it != null }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember(recordFlow) { recordFlow.value != null })
    if (!loaded) {
        Text("正在读取对话…", modifier.padding(top = topPadding).padding(SettingsStyle.PageMargin))
        return
    }
    val followLatestState = rememberSaveable(id) { mutableStateOf(true) }
    val position = remember(listState) { TranscriptPosition(listState) }
    val rootModifier = remember(modifier) { modifier.fillMaxSize() }
    Column(rootModifier) {
        SubagentTranscriptList(
            id = id,
            recordFlow = recordFlow,
            listState = listState,
            topPadding = topPadding,
            followLatestState = followLatestState,
            position = position,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        SubagentFooter(
            chatId = chatId,
            id = id,
            recordFlow = recordFlow,
            listState = listState,
            position = position,
            followLatestState = followLatestState,
            applyImePadding = applyImePadding,
        )
    }
    if (details) {
        SubagentDetailsDialog(
            id = id,
            recordFlow = recordFlow,
            onDismissDetails = onDismissDetails,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SubagentTranscriptList(
    id: String,
    recordFlow: StateFlow<ChildRunRecord?>,
    listState: LazyListState,
    topPadding: Dp,
    followLatestState: MutableState<Boolean>,
    position: TranscriptPosition,
    modifier: Modifier,
) {
    val record by recordFlow.collectAsStateWithLifecycle()
    val value = record ?: return
    val assistantId = value.config.assistantId
    val viewerSettings by remember(assistantId) {
        Core.settings.flow
            .map { it.toSubagentViewerSettings(assistantId) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = remember(assistantId) {
            Core.settings.peekOrDefault().toSubagentViewerSettings(assistantId)
        },
    )
    val isActive = value.status.isActive()
    val runElapsed = rememberRunElapsed(value.createdAt, isActive, id)
    val finishedElapsed = value.finishedAt?.let { (it - value.createdAt).coerceAtLeast(0L) } ?: 0L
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
    val expanded = rememberSaveable(id, saver = ExpansionSaver) { mutableStateMapOf<String, Boolean>() }
    val expansion = remember(id) { ReasoningExpansion(id, expanded) }
    val pressedState = remember { mutableStateOf(false) }
    val followNow = rememberUpdatedState {
        followLatestState.value && viewerSettings.autoFollow && !pressedState.value && !listState.isScrollInProgress
    }
    SideEffect {
        position.following = { followNow.value() }
        position.reading = { !followLatestState.value && !pressedState.value && !listState.isScrollInProgress }
    }
    val bubbleWidth = LocalConfiguration.current.screenWidthDp.dp * viewerSettings.bubbleWidthFraction
    val bottomPadding = 16.dp
    LaunchedEffect(listState) {
        // The initial unmeasured list reports canScrollForward=false. It must not overwrite
        // a restored child's saved reading mode before the first layout.
        var scrolled = false
        snapshotFlow { listState.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
            if (scrolling) {
                scrolled = true
                followLatestState.value = false
            } else if (scrolled) {
                followLatestState.value = !listState.canScrollForward
                scrolled = false
            }
        }
    }
    LaunchedEffect(position) {
        snapshotFlow {
            (if (followLatestState.value) 1 else 0) or
                (if (pressedState.value) 2 else 0) or
                (if (listState.isScrollInProgress) 4 else 0)
        }.distinctUntilChanged().collect { position.interactionChanged() }
    }
    val listContentPadding = remember(topPadding, bottomPadding) {
        PaddingValues(start = 16.dp, top = topPadding + 16.dp, end = 16.dp, bottom = bottomPadding)
    }
    val listModifier = remember(modifier, id, position) {
        modifier
            .preferredFrameRate(FrameRateCategory.High)
            .transcriptPosition(position)
            .pointerInput(id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    pressedState.value = true
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                        } while (anyPointerPressed(event.changes))
                    } finally {
                        pressedState.value = false
                    }
                }
            }
    }
    val runningTool = value.currentTool.takeIf { isActive && it.isNotBlank() }
    CompositionLocalProvider(LocalChatReadOnly provides true, LocalTranscriptPosition provides position) {
        LazyColumn(
            modifier = listModifier,
            state = listState,
            cacheWindow = DefaultListCacheWindow,
            contentPadding = listContentPadding,
            verticalArrangement = SubagentListArrangement,
        ) {
            itemsIndexed(
                rows,
                key = { index, row ->
                    if (row.message.role == Roles.USER || row.message.role == Roles.SYSTEM) row.message.id else "$id:reply:$index"
                },
                contentType = { _, row ->
                    when (row.message.role) {
                        Roles.USER -> "user"
                        Roles.SYSTEM -> "system"
                        else -> "reply"
                    }
                },
            ) { index, row ->
                val reply = row.message.role == Roles.ASSISTANT || row.message.role == Roles.TOOL
                val streaming = reply && index == rows.lastIndex && isActive
                val rowAnimModifier = remember(this) {
                    Modifier.animateItem(
                        fadeInSpec = SubagentRowFadeInSpec,
                        placementSpec = SubagentRowPlacementSpec,
                        fadeOutSpec = SubagentRowFadeOutSpec,
                    )
                }
                SubagentTranscriptRow(
                    row = row,
                    rowKey = "$id:$index",
                    reply = reply,
                    streaming = streaming,
                    assistantName = value.config.assistantName,
                    runningTool = if (streaming) runningTool else null,
                    runId = id,
                    runElapsed = runElapsed,
                    finishedElapsed = finishedElapsed,
                    engineLabel = value.config.model,
                    viewerSettings = viewerSettings,
                    bubbleWidth = bubbleWidth,
                    expansion = expansion,
                    modifier = rowAnimModifier,
                )
            }
        }
    }
}

@Composable
private fun SubagentTranscriptRow(
    row: ChatRow,
    rowKey: String,
    reply: Boolean,
    streaming: Boolean,
    assistantName: String,
    runningTool: String?,
    runId: String,
    runElapsed: State<Long>,
    finishedElapsed: Long,
    engineLabel: String,
    viewerSettings: SubagentViewerSettings,
    bubbleWidth: Dp,
    expansion: ReasoningExpansion,
    modifier: Modifier,
) {
    CompositionLocalProvider(LocalReadingRowKey provides rowKey) {
        Column(modifier) {
            if (viewerSettings.showTimestamps && row.showTimeLabel) {
                TimeLabel(row.message.timestamp)
                Spacer(SubagentTimeSpacerModifier)
            }
            if (reply) {
                val parts = remember(IdentityKey(row.parts), viewerSettings.showReasoning) {
                    if (viewerSettings.showReasoning) row.parts else row.parts.filterNot { it is Part.Thinking }
                }
                SelectableWhenArmed(enabled = !streaming && !expansion.completionDeferred(runId)) {
                    AssistantRow(
                        parts = parts,
                        streaming = streaming,
                        name = assistantName,
                        face = viewerSettings.assistantFace,
                        avatarPath = viewerSettings.assistantAvatarPath,
                        runningTool = runningTool,
                        message = row.message,
                        runId = runId,
                        usage = row.usage,
                        runningElapsed = runElapsed,
                        runElapsedMs = finishedElapsed,
                        engineLabel = engineLabel,
                        expandTools = viewerSettings.expandTools,
                        expandReasoning = viewerSettings.expandReasoning,
                        reasoningMaxHeight = viewerSettings.reasoningHeight.dp,
                        followReasoning = viewerSettings.followReasoning,
                        bubbleMaxWidth = bubbleWidth,
                        reasoningExpansion = expansion,
                        card = viewerSettings.assistantCard,
                        flatPad = viewerSettings.flatPaddingDp.dp,
                        fileActivities = row.fileActivities,
                    )
                }
            } else {
                MessageRow(
                    row = row,
                    assistantName = assistantName,
                    showReasoning = viewerSettings.showReasoning,
                    expandTools = viewerSettings.expandTools,
                    reasoningMaxHeight = viewerSettings.reasoningHeight.dp,
                    bubbleMaxWidth = bubbleWidth,
                    contextWindow = 0,
                    reasoningExpansion = expansion,
                    onBranch = SubagentNoOpBranch,
                    onRegenerate = SubagentNoOpUnit,
                    onEdit = SubagentNoOpEdit,
                )
            }
        }
    }
}

@Composable
private fun SubagentFooter(
    chatId: String,
    id: String,
    recordFlow: StateFlow<ChildRunRecord?>,
    listState: LazyListState,
    position: TranscriptPosition,
    followLatestState: MutableState<Boolean>,
    applyImePadding: Boolean,
) {
    val footerState by remember(recordFlow) {
        recordFlow.map { it?.toSubagentFooterState() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember(recordFlow) { recordFlow.value?.toSubagentFooterState() })
    val value = footerState ?: return
    val approval by remember(id) { Core.gate.pending.map { it[id] }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = remember(id) { Core.gate.pending.value[id] })
    val continuing by remember(id) { Core.engine.continuingIdsFlow.map { id in it }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = remember(id) { Core.engine.isSubagentContinuing(id) })
    val isActive = value.status.isActive()
    val context = LocalContext.current
    val copyResult = rememberCopyToClipboard()
    val inputState = rememberSaveable(id) { mutableStateOf("") }
    var actionError by remember(id) { mutableStateOf("") }
    var submitting by remember(id) { mutableStateOf(false) }
    val busy = submitting || continuing
    val latestIsActive by rememberUpdatedState(isActive)
    val latestBusy by rememberUpdatedState(busy)
    val launchContinuation = remember(chatId, id, context, inputState, followLatestState) {
        { followUp: String? ->
            if (!latestBusy && !Core.engine.isSubagentContinuing(id)) {
                submitting = true
                actionError = ""
                if (followUp != null) {
                    inputState.value = ""
                    followLatestState.value = true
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
                        if (followUp != null && inputState.value.isBlank()) {
                            inputState.value = followUp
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
    val submitInput = remember(chatId, id, launchContinuation, inputState, followLatestState) {
        {
            val trimmed = inputState.value.trim()
            if (trimmed.isNotEmpty() && !latestBusy) {
                actionError = ""
                if (latestIsActive) {
                    if (Core.engine.steerSubagent(chatId, id, trimmed)) {
                        inputState.value = ""
                        followLatestState.value = true
                    } else {
                        actionError = "当前无法补充指令，子任务可能已接近结束。"
                    }
                } else {
                    launchContinuation(trimmed)
                }
            }
        }
    }
    val onInputChange = remember(id, inputState) {
        { next: String ->
            inputState.value = next
            if (actionError.isNotBlank()) actionError = ""
        }
    }
    val onRetryClick = remember(launchContinuation) { { launchContinuation(null) } }
    val latestResult by rememberUpdatedState(value.result)
    val onCopyClick = remember(copyResult) { { copyResult(latestResult) } }
    val heldImePx = LocalHeldImePx.current
    val footerBaseModifier = remember(applyImePadding, heldImePx) {
        Modifier
            .fillMaxWidth()
            .then(if (applyImePadding) Modifier.imePaddingBottom(heldImePx) else Modifier)
    }
    Column(footerBaseModifier.navBarPaddingExcludingIme(heldImePx).then(SubagentFooterPaddingModifier)) {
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
            value.result.isNotBlank() && value.result != value.statusLine
        ) {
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
                val baseBodySmall = MaterialTheme.typography.bodySmall
                val monoBodySmall = remember(baseBodySmall) { baseBodySmall.copy(fontFamily = FontFamily.Monospace) }
                Text(
                    argsPreview,
                    style = monoBodySmall,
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
            SubagentJumpToLatestButton(
                listState = listState,
                position = position,
                followLatestState = followLatestState,
            )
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
        SubagentInputBar(
            inputState = inputState,
            isActive = isActive,
            busy = busy,
            onInputChange = onInputChange,
            onSubmit = submitInput,
        )
    }
}

@Composable
private fun SubagentJumpToLatestButton(
    listState: LazyListState,
    position: TranscriptPosition,
    followLatestState: MutableState<Boolean>,
) {
    val atBottom by remember(listState) { derivedStateOf { !listState.canScrollForward } }
    if (atBottom) return
    val scope = rememberCoroutineScope()
    val jumpToLatest = remember(scope, listState, position, followLatestState) {
        {
            followLatestState.value = true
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

@Composable
private fun SubagentInputBar(
    inputState: State<String>,
    isActive: Boolean,
    busy: Boolean,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val input = inputState.value
    val canSend = !busy && input.isNotBlank()
    val onKeyboardActions = remember(onSubmit) { KeyboardActions(onSend = { onSubmit() }) }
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
            keyboardOptions = SubagentSendKeyboardOptions,
            keyboardActions = onKeyboardActions,
            modifier = Modifier.weight(1f),
        )
        SuixingIconButton(
            onClick = onSubmit,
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

@Composable
private fun SubagentDetailsDialog(
    id: String,
    recordFlow: StateFlow<ChildRunRecord?>,
    onDismissDetails: () -> Unit,
) {
    val detailsState by remember(recordFlow) {
        recordFlow
            .map { it?.toSubagentDetailsState() }
            .distinctUntilChanged(::sameDetailsState)
    }.collectAsStateWithLifecycle(initialValue = remember(recordFlow) { recordFlow.value?.toSubagentDetailsState() })
    val value = detailsState ?: return
    val isActive = value.status.isActive()
    val runElapsed = rememberRunElapsed(value.createdAt, isActive, id)
    val finishedElapsed = value.finishedAt?.let { (it - value.createdAt).coerceAtLeast(0L) } ?: 0L
    val detailsScroll = rememberScrollState()
    val detailsColumnModifier = remember(detailsScroll) {
        SubagentDetailsHeightModifier.verticalScroll(detailsScroll)
    }
    val totalTokens = remember(IdentityKey(value.messages)) {
        value.messages.sumOf { msg ->
            if (msg.role == Roles.ASSISTANT) (msg.promptTokens + msg.completionTokens).coerceAtLeast(0) else 0
        }
    }
    SuixingDialog(
        onDismissRequest = onDismissDetails,
        title = { Text("对话详情") },
        text = {
            Column(detailsColumnModifier) {
                Text(subagentStatusLabel(value.status), style = MaterialTheme.typography.titleMedium)
                SubagentRuntimeSummaryText(
                    isActive = isActive,
                    runElapsed = runElapsed,
                    finishedElapsed = finishedElapsed,
                    totalTokens = totalTokens,
                )
                if ((value.status == SubagentStatus.FAILED || value.status == SubagentStatus.CANCELLED) && value.result.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            value.result,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (value.status == SubagentStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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

@Composable
private fun SubagentRuntimeSummaryText(
    isActive: Boolean,
    runElapsed: State<Long>,
    finishedElapsed: Long,
    totalTokens: Int,
) {
    val elapsedMs = if (isActive) runElapsed.value else finishedElapsed
    val runtimeSummary = remember(elapsedMs, totalTokens) {
        buildList {
            if (elapsedMs > 0L) add("耗时 ${formatRunElapsed(elapsedMs)}")
            if (totalTokens > 0) add("Token $totalTokens")
        }.joinToString(" · ")
    }
    if (runtimeSummary.isNotBlank()) {
        Text(runtimeSummary, style = SettingsStyle.description)
    }
}

@Composable
internal fun SubagentEffectiveConfig(config: ChildRunConfig) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val onToggleExpanded = remember { { expanded = !expanded } }
    val allowedSummary = remember(config.allowedTools) {
        config.allowedTools.joinToString("、").ifBlank { "没有获准的工具" }
    }
    val actionLines = remember(config.allowedActions) {
        config.allowedActions.entries.map { (tool, actions) -> "$tool：${actions.joinToString("、")}" }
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
            for (line in actionLines) {
                Text(line, style = SettingsStyle.description)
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

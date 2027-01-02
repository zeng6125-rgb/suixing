package com.suixing.agent.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.data.AppSettings
import com.suixing.agent.ui.components.LocalComposerImeReservePx
import com.suixing.agent.ui.components.MiuixGlassFloatingCircleButton
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import com.suixing.agent.ui.theme.LocalMiuixGlass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Composer subscriptions and event adapters have their own recomposition boundary. */
@Composable
internal fun BoxScope.ChatComposerPanel(
    state: ChatUiState,
    settings: AppSettings,
    actions: ChatScreenActions,
    inputBindings: ChatInputBindings,
    dialogs: ChatDialogState,
    contextReadout: ChatContextReadout,
    subagentUi: SubagentUiState,
    slashTools: List<Pair<String, String>>,
    latestUserAt: Long,
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
    scroll: ChatScroll,
    itemCount: Int,
    navBarPx: Int,
    imePxState: State<Int>,
    onOpenSettings: () -> Unit,
    jumpToLatest: () -> Unit,
    onHeightChanged: (Dp) -> Unit,
) {
    val overhead = contextReadout.overhead
    val contextUsed = contextReadout.contextUsed
    val assistant = contextReadout.assistant
    val contextWindow = contextReadout.contextWindow
    val reading = contextReadout.reading
    val draft = state.draft
    val attachments = inputBindings.controller.attachments
    val imeReserve = LocalComposerImeReservePx.current
    val setSelectionActive = com.suixing.agent.ui.components.LocalSetSelectionActive.current
    fun currentInput(): String = inputBindings.controller.currentInput()
    fun setDraft(
        text: String = currentInput(),
        uri: String? = draft.attachmentUri,
        name: String? = draft.attachmentName,
        imageNames: List<String> = draft.imageNames,
    ) = inputBindings.controller.setDraft(text, uri, name, imageNames)
    suspend fun restoreQueuedSteer(steer: PendingSteer): Int? = inputBindings.controller.restoreQueuedSteer(steer)
    val composerContextBreak = remember(overhead, contextUsed) {
        overhead?.let { (system, tools) ->
            val history = (contextUsed - system - tools).coerceAtLeast(0)
            if (contextUsed > 0) Triple(system, tools, history) else Triple(0, 0, 0)
        }
    }
    val composerViewportModifier = remember(navBarPx, imeReserve, imePxState) {
        Modifier
            .preferredFrameRate(FrameRateCategory.High)
            .layout { measurable, constraints ->
                measureComposerImeViewport(measurable, constraints, navBarPx, imeReserve.value) {
                    imePxState.value
                }
            }
    }
    val overlayState = remember(state.conversationId) { ComposerOverlayState() }
    ComposerOverlayScrimHost(overlayState, rememberStableCallback0 { actions.prefetchWindows() })
    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .then(composerViewportModifier),
    ) {
        val onShowSubagent = remember(subagentUi) { { id: String -> subagentUi.show(id) } }
        val onManageSubagents = remember(subagentUi) { { subagentUi.show(null) } }
        val subagentQueue: @Composable () -> Unit = remember(
            state.conversationId,
            state.liveRunId,
            state.runningHere,
            onShowSubagent,
            onManageSubagents,
        ) {
            {
                SubagentInlineQueue(
                    state.conversationId,
                    state.liveRunId,
                    state.runningHere,
                    onShowSubagent,
                    onOpenList = onManageSubagents,
                )
            }
        }
        val goal by actions.goal.collectAsStateWithLifecycle()
        val canResume = !state.loading && !state.runningHere &&
            remember(state.conversationId, state.messagesRevision, state.activeRuns) {
                canResumeInterrupted(state.messages, state.activeRuns)
            }
        Composer(
            subagentQueue = subagentQueue,
            fieldState = rememberComposerFieldState(actions, state.conversationId),
            overlayState = overlayState,
            slashTools = slashTools,
            goal = goal?.takeIf { it.showInComposer(state.conversationId, latestUserAt) },
            onClearGoal = rememberStableCallback0 { actions.clearGoal() },
            onResumeGoal = rememberStableCallback0 { actions.resumeGoal() },
            onInput = rememberStableCallback1<String> { setDraft(text = it) },
            onRestoreSteer = rememberStableCallback2<PendingSteer, Boolean, Unit> { steer, nextTurn ->
                scope.launch {
                    val missing = try {
                        restoreQueuedSteer(steer)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // The row stays in its queue: the user can try again.
                        snackbarHostState.showSnackbar(
                            "恢复失败，队列里的这条还在：${failure.message ?: "未知错误"}",
                        )
                        return@launch
                    }
                    if (missing == null) {
                        snackbarHostState.showSnackbar("会话已切换，这条仍留在队列里")
                        return@launch
                    }
                    // Commit first, retract second (issue #76 F-01): the queue entry is
                    // what the user falls back to when the restore did not land.
                    if (nextTurn) actions.retractTurn(state.conversationId, steer.id) else actions.retractSteer(steer.id)
                    if (missing > 0) {
                        snackbarHostState.showSnackbar(
                            "有 $missing 张图片未能恢复，文字已放回输入框",
                        )
                    }
                }
            },
            running = state.runningHere,
            canResume = canResume,
            settings = settings,
            assistantName = assistant?.label ?: "JAgent",
            contextWindow = contextWindow,
            contextUsed = reading?.tokens,
            contextEstimated = reading?.estimated == true,
            contextBreak = composerContextBreak,
            onContextPanelOpen = rememberStableCallback0 { actions.refreshContextOverhead() },
            conversationProviderId = state.providerId,
            conversationModel = state.model,
            conversationReasoningEffort = state.reasoningEffort,
            onChooseReasoning = rememberStableCallback1 { actions.chooseReasoning(it) },
            // The pick belongs to the conversation, not to the settings: it is
            // written onto this chat alone, so choosing an endpoint here cannot
            // change what any other conversation — or the app-wide default — runs.
            onPickModel = rememberStableCallback2 { provider, model ->
                actions.chooseModel(provider.id, model)
            },
            queueChatId = state.conversationId,
            onSwapQueued = actions.swapQueued,
            pendingSteers = state.pendingSteers,
            pendingTurns = state.pendingTurns,
            onPromoteTurn = rememberStableCallback1 { id ->
                actions.promoteTurn(state.conversationId, id)
            },
            onRetractTurn = rememberStableCallback1 { id ->
                actions.retractTurn(state.conversationId, id)
            },
            todos = state.todos,
            onOpenTodos = rememberStableCallback0 { dialogs.todoSheetOpen = true },
            onPromoteSteer = rememberStableCallback1 { actions.promoteSteer(it) },
            onRetractSteer = rememberStableCallback1 { actions.retractSteer(it) },
            attachments = attachments,
            onRemoveAttachment = rememberStableCallback1 { index ->
                actions.removeAttachmentAt(state.conversationId, index)
                setDraft(imageNames = draft.imageNames.toMutableList().apply { removeAt(index) })
            },

            onPickImage = rememberStableCallback0 { inputBindings.pickImage() },
            onTakePhoto = rememberStableCallback0 { inputBindings.takePhoto() },
            onPickFile = rememberStableCallback0 { inputBindings.pickFile() },
            onSend = rememberStableCallback0 {
                // The view model clears this conversation's draft on success;
                // a refused send keeps the text where the user left it.
                val (body, images) = withAttachment(attachments, currentInput())
                val accepted = if (canResume && body.isBlank() && attachments.isEmpty()) {
                    actions.send("接续上次中断的任务，先核对已有结果，再从未完成的步骤继续。")
                } else actions.send(body, images)
                // 斜杠指令也创建消息与工具卡；只有发送被接受才回到最新。
                if (shouldJumpToLatest(accepted)) {
                    // 发送 = 明确要回到最新：先放行追底再跳，并清掉阅读位置记忆。
                    scroll.allowBottomResume = true
                    scroll.stickToBottom = true
                    jumpToLatest()
                }
            },
            onStop = rememberStableCallback0 { actions.stop() },
            onSteer = rememberStableCallback2 { text, images -> actions.steer(text, images) },
            onRequestCompress = rememberStableCallback0 {
                // run 中：请引擎在轮次边界折。**空闲时不在这里压** —— 菜单会改走
                // onCompressNow（两条路径分开，压缩过程才画得出状态行）。
                actions.requestCompress()
            },
            onCompressNow = rememberStableCallback0 { actions.compressNow() },
            onFocused = rememberStableCallback0 {
                setSelectionActive?.invoke(false)
                // Only nudge to bottom when following and actually off-bottom; avoiding a no-op
                // scrollToItem prevents a spurious isScrollInProgress=true pulse during IME open.
                if (scroll.stickToBottom && itemCount > 0 && scroll.listState.canScrollForward) {
                    scope.launch { scroll.toBottom() }
                }
            },
            onMic = rememberStableCallback0 { inputBindings.openMic() },
            voiceInput = settings.voiceInput,
            approvalMode = state.approvalMode ?: settings.approvalMode,
            // Written through the same repository the settings page writes, so the two
            // entries cannot drift: the page re-reads the flow this update feeds.
            onPickApproval = rememberStableCallback1 { mode ->
                actions.chooseApproval(mode)
            },
            onOpenSettings = onOpenSettings,
            jumpToLatest = rememberStableCallback0 { jumpToLatest() },
            // The floating button is hosted directly by ChatScreen's viewport.
            showJump = false,
            onHeightChanged = rememberStableCallback1(onHeightChanged),
            // 底锚：键盘起落改的是列表底 padding，index0 就在底边上 ⇒ 一个滚动都不需要。
        )
    }
}
/**
 * 「回到最新」浮钮。
 *
 * **自己订阅 `atBottom`**（性能审计 A2）：原来是在 ChatScreen 的组合体里读它 ——
 * 到/离底那一下会重组**整页**（约 1959 行、含 60 参数的 Composer），而这个浮钮只是页角
 * 一枚按钮。抽成独立组合后，`atBottom` 翻转的失效范围只剩它自己。
 */
private val JumpButtonShadowColor = Color.Black.copy(alpha = 0.18f)
// The visibility transition composites within its measured bounds during the fade.
private val JumpButtonShadowInset = 18.dp

internal fun jumpToLatestBottomSpacePx(
    imePx: Int,
    navBarPx: Int,
    composerOuterHeightPx: Int,
    shadowInsetPx: Int,
    gapAboveComposerPx: Int,
): Int {
    val navigationPad = (navBarPx - imePx).coerceAtLeast(0)
    return (imePx + navigationPad + composerOuterHeightPx + gapAboveComposerPx - shadowInsetPx)
        .coerceAtLeast(0)
}

@Composable
internal fun BoxScope.JumpToLatestButton(
    scroll: ChatScroll,
    loading: Boolean,
    composerHeight: () -> Dp,
    imePxState: State<Int>,
    navBarPx: Int,
    onClick: () -> Unit,
) {
    // Keep AnimatedVisibility's LayoutNode aligned with its visual bounds so hit-testing
    // is never clipped when positioned above the composer and IME.
    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .zIndex(1f)
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                if (placeable.width == 0 || placeable.height == 0) {
                    return@layout layout(0, 0) {}
                }
                // onHeightChanged is inside Composer's padding: its reported height
                // excludes both the 6dp top and COMPOSER_BOTTOM_PAD below the pill.
                val composerOuterHeight = composerHeight().roundToPx() +
                    6.dp.roundToPx() + COMPOSER_BOTTOM_PAD.roundToPx()
                val bottomSpace = jumpToLatestBottomSpacePx(
                    imePx = imePxState.value,
                    navBarPx = navBarPx,
                    composerOuterHeightPx = composerOuterHeight,
                    shadowInsetPx = JumpButtonShadowInset.roundToPx(),
                    gapAboveComposerPx = 8.dp.roundToPx(),
                )
                val height = (placeable.height + bottomSpace).coerceAtMost(constraints.maxHeight)
                layout(placeable.width, height) {
                    placeable.placeRelative(0, 0)
                }
            }
            .padding(end = 24.dp - JumpButtonShadowInset),
    ) {
        AnimatedVisibility(
            visible = !scroll.atBottom && !loading,
            enter = SuixingMotion.FloatingEnter,
            exit = SuixingMotion.FloatingExit,
            label = "jumpToLatest",
        ) {
        if (LocalMiuixGlass.current) {
            MiuixGlassFloatingCircleButton(
                painter = com.suixing.agent.ui.components.suixingIconPainter(R.drawable.ic_arrow_down),
                contentDescription = "回到最新",
                onClick = onClick,
                modifier = Modifier.padding(JumpButtonShadowInset),
                size = 44.dp,
                touchSize = 48.dp,
                glyphSize = 22.dp,
                tint = MaterialTheme.colorScheme.onSurface,
            )
            return@AnimatedVisibility
        }
        val interaction = remember { MutableInteractionSource() }
        val drawerState = LocalDrawerGestureState.current
        val claimTapFromDrawer = if (drawerState != null) {
            Modifier.pointerInput(drawerState) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    drawerState.priorityPointerId = down.id
                    drawerState.priorityCanScroll = null
                    try {
                        while (currentEvent.changes.any { it.pressed }) {
                            awaitPointerEvent(PointerEventPass.Final)
                        }
                    } finally {
                        if (drawerState.priorityPointerId == down.id) {
                            drawerState.priorityPointerId = null
                            drawerState.priorityCanScroll = null
                        }
                    }
                }
            }
        } else {
            Modifier
        }
        // A direct child of the chat viewport, above the composer and rail. This is a
        // real 48dp button; its painted disc is a separate, non-interactive sibling.
        Box(
            Modifier.padding(JumpButtonShadowInset).size(48.dp).then(claimTapFromDrawer),
            contentAlignment = Alignment.Center,
        ) {
            val onSurfaceShadow = JumpButtonShadowColor
            Box(
                Modifier
                    .size(44.dp)
                    .suixingPressScale(interaction, pressedScale = 0.90f)
                    .shadow(10.dp, CircleShape, ambientColor = onSurfaceShadow,
                        spotColor = onSurfaceShadow)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface),
            )
            SuixingIconButton(
                onClick = onClick,
                modifier = Modifier.fillMaxSize(),
                interactionSource = interaction,
            ) {
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_arrow_down),
                    contentDescription = "回到最新",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
    }
}

package com.suixing.agent.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.components.LocalImeLayoutPx
import com.suixing.agent.ui.components.bottomInsetPadding
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import kotlin.math.roundToInt

private val ViewportFullSizeModifier = Modifier.fillMaxSize()
private val TranscriptVerticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Top)

/** The existing transcript layout, with gestures and data preparation supplied separately. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTranscriptViewport(
    state: ChatUiState,
    settings: AppSettings,
    transcript: ChatTranscriptProjection,
    contextReadout: ChatContextReadout,
    presentation: ChatRunPresentation,
    actions: ChatScreenActions,
    input: ChatInputBindings,
    transcriptPosition: TranscriptPosition,
    revealGuardSpec: BringIntoViewSpec,
    gesture: ChatReadingGesture,
    scroll: ChatScroll,
    selectionTracker: SelectionFocusTracker,
    viewConfig: ViewConfiguration,
    selectionFocus: FocusManager,
    setSelectionActive: ((Boolean) -> Unit)?,
    composerH: Dp,
    navBarPx: Int,
    imePxState: State<Int>,
    heldFootprint: () -> Dp?,
    stackFootprint: Dp,
    bubbleMaxWidth: Dp,
    live: Boolean,
    loadingEarlier: Boolean,
    loadEarlier: () -> Unit,
    onEdit: (StoredMessage) -> Unit,
    onOpenSettings: () -> Unit,
    onEarlierItemsComposed: (ChatTranscriptProjection) -> Unit = {},
) {
    val visible = transcript.visible
    val rowKeys = transcript.rowKeys
    val viewport = transcript.viewport
    val errorLine = transcript.errorLine
    val listState = transcript.listState
    val rowDocuments = transcript.rowDocuments
    val checkpointsByRow = transcript.checkpointsByRow
    val messagePositions = transcript.messagePositions
    val runElapsed = transcript.runElapsed
    val page = transcript.page
    val navigationJob = transcript.navigationJob
    val assistant = contextReadout.assistant
    val activeChoice = contextReadout.activeChoice
    val providerOfModel = contextReadout.providerOfModel
    val contextWindow = contextReadout.contextWindow
    val reasoningExpansion = presentation.reasoningExpansion
    val liveStatusText = presentation.liveStatusText
    val runStartedAt = presentation.runStartedAt
    val runKey = presentation.runKey
    val runElapsedClock = presentation.runElapsedClock
    val switchEntrance = viewport.entrance
    val imeLayoutPxState = LocalImeLayoutPx.current ?: imePxState
    val onPickPrompt = remember(input) { { text: String -> input.controller.setDraft(text = text) } }
    Column(ViewportFullSizeModifier) {
        if (state.loading || !viewport.prepared) {
            // Nothing of the conversation is known yet, so none of it is drawn —
            // least of all the empty state, which is what made a cold start look
            // like it had opened a new chat and then jumped to the real one.
            ConversationLoading()
        } else if (visible.isEmpty() && !live && !state.runningHere) {
            // Outside the list on purpose: an empty conversation recentres in
            // whatever space the keyboard leaves, instead of the list's top
            // padding shoving the hero off the top of the screen.
            //
            // **新会话页有它自己的底部让位**（用户：「新会话页为什么要和聊天页重复」）：
            // 聊天页的 `stackFootprint` 里带着 12/16dp 的"转录与输入框之间的空气"，
            // 那是转录需要的，空状态不需要 —— 照搬它就会在输入框上方多出一段空白。
            // 这里只保留输入框的**真实占位**：内容高度 + 它自己的下内边距（手势条那一截
            // 由下面的修饰符在布局期让出来，见 [keyboardAwareImePad]）。
            val heroBottom = composerH + COMPOSER_BOTTOM_PAD
            val emptyTopPad = with(LocalDensity.current) {
                WindowInsets.statusBars.getTop(this).toDp()
            } + 60.dp
            val emptyHeroModifier = remember(navBarPx, imeLayoutPxState, imePxState, switchEntrance, emptyTopPad, heroBottom) {
                Modifier
                    .preferredFrameRate(FrameRateCategory.High)
                    // 键盘抬起/收回时，仅在稳定终态改变高度约束；动画帧全程在绘制阶段位移，不逐帧重测。
                    .keyboardAwareImePad(navBarPx, imeLayoutPxState)
                    .fillMaxSize()
                    .drawWithContent {
                        val clipBottom = transcriptImeClipBottomPx(size.height, navBarPx, imePxState.value, imeLayoutPxState.value)
                        if (clipBottom == null) {
                            drawContent()
                        } else {
                            clipRect(bottom = clipBottom) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    }
                    .graphicsLayer {
                        val progress = switchEntrance.value
                        alpha = ConversationEntrance.alpha(progress)
                        translationY = ConversationEntrance.offsetYDp(progress).dp.toPx() +
                            emptyHeroImeTranslationPx(navBarPx, imePxState.value, imeLayoutPxState.value)
                    }
                    .padding(top = emptyTopPad, bottom = heroBottom)
            }
            Box(
                modifier = emptyHeroModifier,
                contentAlignment = Alignment.Center,
            ) {
                EmptyHero(
                    onPick = onPickPrompt, assistant = assistant,
                    modelConfigured = activeChoice.model.isNotBlank() && activeChoice.baseUrl.isNotBlank(),
                    onOpenSettings = onOpenSettings,
                )
            }
        } else {
            val syncSettledMarkdown = remember(viewport) {
                { androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { viewport.pagingEarlier } }
            }
            val sharedCopyToClipboard = rememberCopyToClipboard()
            val sharedCopyAction = rememberCopyAction()
            CompositionLocalProvider(
                LocalTypewriter provides settings.typewriter,
                // 不在底部时展开要"向下展开"（块顶边钉住），需要摸到主列表状态。
                LocalChatListState provides listState,
                LocalTranscriptPosition provides transcriptPosition,
                // 按下期间拦住「把选中内容滚进视口」的请求（issue #14 的修法，见上面的说明）。
                LocalBringIntoViewSpec provides revealGuardSpec,
                LocalSelectionFocusTracker provides selectionTracker,
                LocalCopyToClipboard provides sharedCopyToClipboard,
                LocalCopyAction provides sharedCopyAction,
                com.suixing.agent.ui.chat.markdown.LocalSyncSettledMarkdown provides syncSettledMarkdown,
            ) {
            val statusBarTop = with(LocalDensity.current) {
                WindowInsets.statusBars.getTop(this).toDp()
            }
            // Key by resolved bottomPadding so stackFootprint updates while heldFootprint is frozen never reallocate PaddingValues.
            val bottomPadding = heldFootprint() ?: stackFootprint
            val listContentPadding = remember(statusBarTop, bottomPadding) {
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = statusBarTop + 76.dp,
                    bottom = bottomPadding,
                )
            }
            val transcriptOverscroll = rememberOverscrollEffect()
            val drawerGestureState = LocalDrawerGestureState.current
            val imeMotion = remember(listState) { TranscriptImeMotionState() }
            val transcriptListModifier = remember(
                transcriptPosition,
                navBarPx,
                imeLayoutPxState,
                imePxState,
                imeMotion,
                switchEntrance,
                listState,
                scroll,
                state.conversationId,
                gesture,
                navigationJob,
                selectionTracker,
                viewConfig,
                selectionFocus,
                setSelectionActive,
                drawerGestureState,
            ) {
                Modifier
                    .preferredFrameRate(FrameRateCategory.High)
                    .transcriptPosition(transcriptPosition)
                    // Constrain viewport height only at settled IME endpoints, committing any active
                    // push-up scroll atomically before measuring and recording close expand shiftBackPx.
                    .transcriptImePadAndHandoff(
                        navBarPx = navBarPx,
                        imeLayoutPxState = imeLayoutPxState,
                        listState = listState,
                        scroll = scroll,
                        transcriptPosition = transcriptPosition,
                        motion = imeMotion,
                    )
                    .fillMaxSize()
                    .drawWithContent {
                        val clipBottom = transcriptImeClipBottomPx(size.height, navBarPx, imePxState.value, imeLayoutPxState.value)
                        if (clipBottom == null) {
                            drawContent()
                        } else {
                            clipRect(bottom = clipBottom) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    }
                    // Keep graphicsLayer permanently mounted so switch/fold transitions never rebuild the LazyColumn modifier chain.
                    .graphicsLayer {
                        val progress = switchEntrance.value
                        alpha = ConversationEntrance.alpha(progress)
                        val maxShift = transcriptImeExtraPadPx(navBarPx, imePxState.value, imeLayoutPxState.value)
                        val imeShiftY = if (maxShift > 0) {
                            val layout = listState.layoutInfo
                            val last = layout.visibleItemsInfo.lastOrNull()
                            val contentBottom = if (last == null) {
                                0
                            } else {
                                layout.beforeContentPadding + last.offset + last.size + layout.afterContentPadding
                            }
                            imeMotion.computeTranslationY(
                                viewportHeightPx = layout.viewportSize.height,
                                contentBottomPx = contentBottom,
                                maxShiftPx = maxShift,
                                stickToBottom = scroll.stickToBottom,
                                canScrollForward = listState.canScrollForward,
                                hasVisibleItems = last != null,
                                isLastItemVisible = last != null && last.index == layout.totalItemsCount - 1,
                                latestRequestGeneration = scroll.latestRequestGeneration,
                            )
                        } else {
                            imeMotion.onAnimationIdle()
                            0f
                        }
                        // 阅读位置恢复完才淡入；位移与键盘跟手均只在绘制层，列表项布局在动画帧不动。
                        translationY = ConversationEntrance.offsetYDp(progress).dp.toPx() + imeShiftY
                    }
                    // 手指按下只干两件事：通知外壳冻结 IME clamp（选择期间键盘别收）；
                    .chatTranscriptGesture(
                        state.conversationId, gesture, navigationJob, scroll,
                        selectionTracker, viewConfig, selectionFocus, setSelectionActive, drawerGestureState,
                    )
            }
            CompositionLocalProvider(LocalOverscrollFactory provides null) {
                LazyColumn(
                    state = listState,
                    overscrollEffect = transcriptOverscroll,
                    cacheWindow = TranscriptCacheWindow,
                    userScrollEnabled = viewport.presented,
                    reverseLayout = false,
                    modifier = transcriptListModifier,
                    contentPadding = listContentPadding,
                    // Short chats begin at the top. Growing text extends below existing
                    // text; only the explicit latest-follow policy scrolls toward the end.
                    verticalArrangement = TranscriptVerticalArrangement,
                ) {
                chatTranscriptItems(
                    state = state,
                    settings = settings,
                    assistant = assistant,
                    visible = visible,
                    rowKeys = rowKeys,
                    runElapsed = runElapsed,
                    providerOfModel = providerOfModel,
                    reasoningExpansion = reasoningExpansion,
                    rowDocuments = rowDocuments,
                    actions = actions,
                    onEdit = onEdit,
                    checkpointsByRow = checkpointsByRow,
                    messagePositions = messagePositions,
                    bubbleMaxWidth = bubbleMaxWidth,
                    contextWindow = contextWindow,
                    hasEarlier = page.hasEarlier,
                    earlierCount = page.earlier,
                    loadingEarlier = loadingEarlier,
                    presented = viewport.presented,
                    prepared = viewport.prepared,
                    onLoadEarlier = loadEarlier,
                    errorLine = errorLine,
                    live = live,
                    liveStatusText = liveStatusText,
                    runStartedAt = runStartedAt[runKey] ?: 0L,
                    runElapsedClock = runElapsedClock,
                )

            }
            SideEffect { onEarlierItemsComposed(transcript) }
            }
            }
        }
    }

}
/**
 * 聊天页整棵不再按 IME 缩高之后，列表要自己把键盘占的那一截让出来。
 *
 * **只让键盘超出导航条的那一截**，导航条本身已挪进 `stackFootprint`（contentPadding）：
 * 视口在键盘收起时铺到屏幕底（内容从手势条下穿过），键盘弹起时只再缩 `max(IME − N, 0)`。
 * 底部净空 = contentPadding 的 N + 这里的 max(IME − N, 0) = **max(IME, N)** ——
 * 与改前的 `max(N − IME, 0) + IME` 完全相等，不会重复让位，也不会多空一截。
 * 仍走 `bottomInsetPadding`（布局期），键盘动画只让这两个节点重测，不重组整页。
 */
internal fun Modifier.keyboardAwareImePad(
    navBarPx: Int,
    ime: androidx.compose.runtime.State<Int>,
): Modifier = bottomInsetPadding { (ime.value - navBarPx).coerceAtLeast(0) }

internal fun emptyHeroImeTranslationPx(
    navBarPx: Int,
    liveImePx: Int,
    layoutImePx: Int,
): Float {
    val maxShift = transcriptImeExtraPadPx(navBarPx, liveImePx, layoutImePx)
    return if (maxShift <= 0) 0f else -(maxShift / 2f)
}

internal fun transcriptImeExtraPadPx(
    navBarPx: Int,
    liveImePx: Int,
    layoutImePx: Int,
): Int = ((liveImePx - navBarPx).coerceAtLeast(0) - (layoutImePx - navBarPx).coerceAtLeast(0)).coerceAtLeast(0)

internal const val TRANSCRIPT_BOTTOM_TOLERANCE_PX = 8

internal fun isTranscriptVisuallyAtBottom(
    viewportHeightPx: Int,
    contentBottomPx: Int,
    canScrollForward: Boolean,
    hasVisibleItems: Boolean,
    isLastItemVisible: Boolean = !canScrollForward,
    tolerancePx: Int = TRANSCRIPT_BOTTOM_TOLERANCE_PX,
): Boolean {
    if (!hasVisibleItems) return false
    if (!canScrollForward) return true
    if (!isLastItemVisible) return false
    return contentBottomPx - viewportHeightPx <= tolerancePx
}

internal fun transcriptImeTranslationPx(
    viewportHeightPx: Int,
    contentBottomPx: Int,
    maxShiftPx: Int,
    stickToBottom: Boolean,
    canScrollForward: Boolean,
    hasVisibleItems: Boolean,
    isLastItemVisible: Boolean = !canScrollForward,
): Float {
    val eligible = stickToBottom || isTranscriptVisuallyAtBottom(
        viewportHeightPx = viewportHeightPx,
        contentBottomPx = contentBottomPx,
        canScrollForward = canScrollForward,
        hasVisibleItems = hasVisibleItems,
        isLastItemVisible = isLastItemVisible,
    )
    if (maxShiftPx <= 0 || !eligible || !hasVisibleItems) return 0f
    val effectiveBottom = if (canScrollForward) viewportHeightPx else contentBottomPx.coerceIn(0, viewportHeightPx)
    val shiftUp = (effectiveBottom - (viewportHeightPx - maxShiftPx)).coerceIn(0, maxShiftPx)
    return if (shiftUp <= 0) 0f else -shiftUp.toFloat()
}

internal fun transcriptImeClipBottomPx(
    sizeHeightPx: Float,
    navBarPx: Int,
    liveImePx: Int,
    layoutImePx: Int,
): Float? {
    if (liveImePx <= layoutImePx || liveImePx <= navBarPx) return null
    val layoutPadPx = (layoutImePx - navBarPx).coerceAtLeast(0)
    return (sizeHeightPx + layoutPadPx - liveImePx).coerceIn(0f, sizeHeightPx)
}

internal enum class TranscriptImeShiftMode {
    Idle,
    StayPinned,
    PushFromBottom,
    CompensateExpand,
}

internal sealed interface TranscriptImeShrinkCommit {
    data object None : TranscriptImeShrinkCommit
    data object ScrollToBottom : TranscriptImeShrinkCommit
    data class ScrollForwardBy(val deltaPx: Int) : TranscriptImeShrinkCommit
}

/**
 * Coordinates IME GPU translation with settled `LazyColumn` viewport shrink/expand so both
 * IME open and IME close stay visually C0-continuous (0px jump) across short, medium, long,
 * bottom, near-bottom, mid-history, streaming, and `autoFollow = false` transcripts.
 */
@Stable
internal class TranscriptImeMotionState {
    var lastLayoutPadPx: Int = 0
        private set
    var mode: TranscriptImeShiftMode = TranscriptImeShiftMode.Idle
        private set
    var expandShiftCapPx: Int = 0
        private set
    var lastAppliedShiftUpPx: Int = 0
        private set
    private var latchedLatestGeneration: Long = 0L
    private var expandStartedAtBottom: Boolean = false

    fun onAnimationIdle() {
        mode = TranscriptImeShiftMode.Idle
        expandShiftCapPx = 0
        lastAppliedShiftUpPx = 0
        expandStartedAtBottom = false
    }

    fun computeTranslationY(
        viewportHeightPx: Int,
        contentBottomPx: Int,
        maxShiftPx: Int,
        stickToBottom: Boolean,
        canScrollForward: Boolean,
        hasVisibleItems: Boolean,
        isLastItemVisible: Boolean = !canScrollForward,
        latestRequestGeneration: Long = 0L,
    ): Float {
        if (maxShiftPx <= 0) {
            onAnimationIdle()
            return 0f
        }
        if (mode == TranscriptImeShiftMode.Idle) {
            latchedLatestGeneration = latestRequestGeneration
            val eligible = stickToBottom || isTranscriptVisuallyAtBottom(
                viewportHeightPx = viewportHeightPx,
                contentBottomPx = contentBottomPx,
                canScrollForward = canScrollForward,
                hasVisibleItems = hasVisibleItems,
                isLastItemVisible = isLastItemVisible,
            )
            mode = if (eligible) TranscriptImeShiftMode.PushFromBottom else TranscriptImeShiftMode.StayPinned
        } else if (mode == TranscriptImeShiftMode.StayPinned &&
            stickToBottom &&
            latestRequestGeneration != latchedLatestGeneration
        ) {
            latchedLatestGeneration = latestRequestGeneration
            if (!canScrollForward) {
                mode = TranscriptImeShiftMode.PushFromBottom
            }
        }

        val shiftUp = when (mode) {
            TranscriptImeShiftMode.Idle,
            TranscriptImeShiftMode.StayPinned,
            -> 0f

            TranscriptImeShiftMode.PushFromBottom -> {
                if (!hasVisibleItems) {
                    0f
                } else {
                    val effectiveBottom = if (canScrollForward) {
                        viewportHeightPx
                    } else {
                        contentBottomPx.coerceIn(0, viewportHeightPx)
                    }
                    (effectiveBottom - (viewportHeightPx - maxShiftPx)).coerceIn(0, maxShiftPx).toFloat()
                }
            }

            TranscriptImeShiftMode.CompensateExpand -> {
                if (!hasVisibleItems) {
                    0f
                } else {
                    val effectiveBottom = if (canScrollForward) {
                        viewportHeightPx
                    } else {
                        contentBottomPx.coerceIn(0, viewportHeightPx)
                    }
                    val overlap = (effectiveBottom - (viewportHeightPx - maxShiftPx)).coerceIn(0, maxShiftPx)
                    // When following from the very bottom (e.g. send + dismissKeyboard or streaming during close),
                    // allow full overlap so newly appended rows stay right above the descending composer.
                    // When close started mid-history and a glide-to-bottom arrives mid-close, keep expandShiftCapPx
                    // so translationY never teleports upward in one frame.
                    val cap = if (expandStartedAtBottom && stickToBottom && !canScrollForward) {
                        maxShiftPx
                    } else {
                        expandShiftCapPx
                    }
                    minOf(cap, overlap).coerceAtLeast(0).toFloat()
                }
            }
        }

        lastAppliedShiftUpPx = shiftUp.roundToInt()
        return if (shiftUp <= 0f) 0f else -shiftUp
    }

    fun planShrinkCommit(
        nextPadPx: Int,
        viewportHeightPx: Int,
        contentBottomPx: Int,
        stickToBottom: Boolean,
        canScrollForward: Boolean,
        hasVisibleItems: Boolean,
        isLastItemVisible: Boolean = !canScrollForward,
    ): TranscriptImeShrinkCommit {
        val deltaPadPx = (nextPadPx - lastLayoutPadPx).coerceAtLeast(0)
        val commit = if (deltaPadPx <= 0 || !hasVisibleItems) {
            TranscriptImeShrinkCommit.None
        } else {
            val effectiveBottom = if (canScrollForward) {
                viewportHeightPx
            } else {
                contentBottomPx.coerceIn(0, viewportHeightPx)
            }
            val needsScrollForShrink = effectiveBottom > (viewportHeightPx - deltaPadPx)
            when (mode) {
                TranscriptImeShiftMode.PushFromBottom -> {
                    if (needsScrollForShrink) TranscriptImeShrinkCommit.ScrollToBottom
                    else TranscriptImeShrinkCommit.None
                }

                TranscriptImeShiftMode.CompensateExpand -> {
                    if (lastAppliedShiftUpPx > 0) {
                        if (stickToBottom && !canScrollForward && needsScrollForShrink) {
                            TranscriptImeShrinkCommit.ScrollToBottom
                        } else {
                            TranscriptImeShrinkCommit.ScrollForwardBy(lastAppliedShiftUpPx)
                        }
                    } else {
                        TranscriptImeShrinkCommit.None
                    }
                }

                TranscriptImeShiftMode.StayPinned -> TranscriptImeShrinkCommit.None

                TranscriptImeShiftMode.Idle -> {
                    // Non-animated IME height increase (e.g. keyboard toolbar toggle while settled open).
                    val eligible = stickToBottom || isTranscriptVisuallyAtBottom(
                        viewportHeightPx = viewportHeightPx,
                        contentBottomPx = contentBottomPx,
                        canScrollForward = canScrollForward,
                        hasVisibleItems = hasVisibleItems,
                        isLastItemVisible = isLastItemVisible,
                    )
                    if (eligible && needsScrollForShrink) TranscriptImeShrinkCommit.ScrollToBottom
                    else TranscriptImeShrinkCommit.None
                }
            }
        }
        lastLayoutPadPx = nextPadPx
        mode = TranscriptImeShiftMode.Idle
        expandShiftCapPx = 0
        lastAppliedShiftUpPx = 0
        expandStartedAtBottom = false
        return commit
    }

    fun onLayoutExpanded(
        nextPadPx: Int,
        shiftBackPx: Int,
        latestRequestGeneration: Long = 0L,
        startedAtBottom: Boolean = true,
    ) {
        lastLayoutPadPx = nextPadPx
        latchedLatestGeneration = latestRequestGeneration
        expandStartedAtBottom = startedAtBottom
        mode = TranscriptImeShiftMode.CompensateExpand
        expandShiftCapPx = shiftBackPx.coerceAtLeast(0)
        lastAppliedShiftUpPx = expandShiftCapPx
    }
}

internal fun computeExpandShiftBackPx(
    preLayout: LazyListLayoutInfo,
    postLayout: LazyListLayoutInfo,
): Int {
    val preVisible = preLayout.visibleItemsInfo
    val postVisible = postLayout.visibleItemsInfo
    if (preVisible.isEmpty() || postVisible.isEmpty()) return 0
    for (i in preVisible.indices) {
        val preItem = preVisible[i]
        val preKey = preItem.key
        for (j in postVisible.indices) {
            val postItem = postVisible[j]
            if (postItem.key == preKey) {
                val preY = preLayout.beforeContentPadding + preItem.offset
                val postY = postLayout.beforeContentPadding + postItem.offset
                return (postY - preY).coerceAtLeast(0)
            }
        }
    }
    return 0
}

internal fun findForwardScrollTarget(
    layout: LazyListLayoutInfo,
    deltaPx: Int,
): Pair<Int, Int>? {
    if (deltaPx <= 0) return null
    val visible = layout.visibleItemsInfo
    if (visible.isEmpty()) return null
    val spacing = layout.mainAxisItemSpacing.coerceAtLeast(0)
    for (i in visible.indices) {
        val item = visible[i]
        val itemEnd = item.offset + item.size + if (i < visible.lastIndex) spacing else 0
        if (deltaPx < itemEnd || i == visible.lastIndex) {
            return item.index to (deltaPx - item.offset).coerceAtLeast(0)
        }
    }
    return null
}

private fun Modifier.transcriptImePadAndHandoff(
    navBarPx: Int,
    imeLayoutPxState: State<Int>,
    listState: LazyListState,
    scroll: ChatScroll,
    transcriptPosition: TranscriptPosition,
    motion: TranscriptImeMotionState,
): Modifier = this.layout { measurable, constraints ->
    val nextPadPx = (imeLayoutPxState.value - navBarPx).coerceAtLeast(0)
    val prevPadPx = motion.lastLayoutPadPx
    when {
        nextPadPx > prevPadPx -> {
            val preLayout = listState.layoutInfo
            val last = preLayout.visibleItemsInfo.lastOrNull()
            val totalItems = preLayout.totalItemsCount
            val contentBottom = if (last == null) {
                0
            } else {
                preLayout.beforeContentPadding + last.offset + last.size + preLayout.afterContentPadding
            }
            val commit = motion.planShrinkCommit(
                nextPadPx = nextPadPx,
                viewportHeightPx = preLayout.viewportSize.height,
                contentBottomPx = contentBottom,
                stickToBottom = scroll.stickToBottom,
                canScrollForward = listState.canScrollForward,
                hasVisibleItems = last != null,
                isLastItemVisible = last != null && last.index == totalItems - 1,
            )
            when (commit) {
                TranscriptImeShrinkCommit.None -> Unit
                TranscriptImeShrinkCommit.ScrollToBottom -> {
                    if (totalItems > 0) {
                        listState.requestScrollToItem(totalItems - 1, TRANSCRIPT_END_OFFSET)
                        if (!scroll.stickToBottom) transcriptPosition.rebaseAfterNavigation()
                    }
                }
                is TranscriptImeShrinkCommit.ScrollForwardBy -> {
                    val target = findForwardScrollTarget(preLayout, commit.deltaPx)
                    if (target != null) {
                        listState.requestScrollToItem(target.first, target.second)
                        if (!scroll.stickToBottom) transcriptPosition.rebaseAfterNavigation()
                    }
                }
            }
            val placeable = measurable.measure(constraints.offset(vertical = -nextPadPx))
            val height = constraints.constrainHeight(
                (placeable.height.toLong() + nextPadPx).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
            layout(placeable.width, height) { placeable.place(0, 0) }
        }

        nextPadPx < prevPadPx -> {
            val preLayout = listState.layoutInfo
            val preCanScrollForward = listState.canScrollForward

            val placeable = measurable.measure(constraints.offset(vertical = -nextPadPx))
            val height = constraints.constrainHeight(
                (placeable.height.toLong() + nextPadPx).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )

            val postLayout = listState.layoutInfo
            val shiftBackPx = computeExpandShiftBackPx(preLayout, postLayout)
            motion.onLayoutExpanded(
                nextPadPx = nextPadPx,
                shiftBackPx = shiftBackPx,
                latestRequestGeneration = scroll.latestRequestGeneration,
                startedAtBottom = !preCanScrollForward,
            )
            if (shiftBackPx > 0 && !scroll.stickToBottom) {
                transcriptPosition.rebaseAfterNavigation()
            }
            layout(placeable.width, height) { placeable.place(0, 0) }
        }

        else -> {
            val placeable = measurable.measure(constraints.offset(vertical = -nextPadPx))
            val height = constraints.constrainHeight(
                (placeable.height.toLong() + nextPadPx).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
            layout(placeable.width, height) { placeable.place(0, 0) }
        }
    }
}

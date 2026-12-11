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
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.components.LocalImeLayoutPx
import com.suixing.agent.ui.components.bottomInsetPadding
import com.suixing.agent.ui.drawer.LocalDrawerGestureState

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
                        val maxShift = transcriptImeExtraPadPx(navBarPx, imePxState.value, imeLayoutPxState.value)
                        alpha = ConversationEntrance.alpha(progress)
                        translationY = ConversationEntrance.offsetYDp(progress).dp.toPx() - (maxShift / 2f)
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
            val transcriptListModifier = remember(
                transcriptPosition,
                navBarPx,
                imeLayoutPxState,
                imePxState,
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
                    .transcriptPosition(transcriptPosition)
                    // Constrain viewport height only at settled IME endpoints; frame-by-frame IME translation happens in graphicsLayer.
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
                    // Keep graphicsLayer permanently mounted so switch/fold transitions never rebuild the LazyColumn modifier chain.
                    .graphicsLayer {
                        val progress = switchEntrance.value
                        alpha = ConversationEntrance.alpha(progress)
                        val maxShift = transcriptImeExtraPadPx(navBarPx, imePxState.value, imeLayoutPxState.value)
                        val imeShiftY = if (maxShift > 0) {
                            val layout = listState.layoutInfo
                            val last = layout.visibleItemsInfo.lastOrNull()
                            val contentBottom = if (last == null) 0 else layout.beforeContentPadding + last.offset + last.size + layout.afterContentPadding
                            transcriptImeTranslationPx(
                                viewportHeightPx = layout.viewportSize.height,
                                contentBottomPx = contentBottom,
                                maxShiftPx = maxShift,
                                stickToBottom = scroll.stickToBottom,
                                canScrollForward = listState.canScrollForward,
                                hasVisibleItems = last != null,
                            )
                        } else {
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

internal fun transcriptImeExtraPadPx(
    navBarPx: Int,
    liveImePx: Int,
    layoutImePx: Int,
): Int = ((liveImePx - navBarPx).coerceAtLeast(0) - (layoutImePx - navBarPx).coerceAtLeast(0)).coerceAtLeast(0)

internal fun transcriptImeTranslationPx(
    viewportHeightPx: Int,
    contentBottomPx: Int,
    maxShiftPx: Int,
    stickToBottom: Boolean,
    canScrollForward: Boolean,
    hasVisibleItems: Boolean,
): Float {
    if (maxShiftPx <= 0 || !stickToBottom || !hasVisibleItems) return 0f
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

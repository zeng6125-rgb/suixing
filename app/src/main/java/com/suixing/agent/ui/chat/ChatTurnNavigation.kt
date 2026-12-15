package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Turn rail navigation resolves stable row identity again after every suspension. */
@Composable
internal fun BoxScope.ChatTurnNavigation(
    state: ChatUiState,
    transcript: ChatTranscriptProjection,
    live: Boolean,
    actions: ChatScreenActions,
    scope: CoroutineScope,
    scroll: ChatScroll,
    transcriptPosition: TranscriptPosition,
    prepareRows: suspend (List<ChatRow>) -> Unit,
    imePxState: State<Int>,
) {
    val viewport = transcript.viewport
    val listState = transcript.listState
    val rowKeys = transcript.rowKeys
    val rowKeyIndices = transcript.rowKeyIndices
    val rowOffset = transcript.rowOffset
    val itemCount = transcript.itemCount
    val page = transcript.page
    val visible = transcript.visible
    val turnIndices = transcript.turnIndices
    val currentReadingTurn = transcript.currentReadingTurn
    val navigationToken = transcript.navigationToken
    val navigationJob = transcript.navigationJob
    val switchEntrance = viewport.entrance
    // The jump-to-latest button lives inside the composer stack (first row of
    // its column): 12dp above whatever the stack's top row is, clear of the
    // pill — anchored to the reading area's bottom it hid behind the capsule.
    // One line per turn on the right edge; the old ◀ i/N ▶ row lived in the
    // composer and fought the status line for width.
    // **窗口第一轮的全局轮号**：`page.earlier` = 上面还有几轮没加载 ⇒ 窗口从
    // `earlier + 1` 开始（`TurnPage.earlier = turns - drawn`）。
    // **不要用 `turnIndices.size` 反推**（这里原来就是）：流式期间最新那一轮的行被
    // `runId != liveRunId` 过滤掉，`turnIndices` 比 `page.drawn` 少一项 ⇒ 反推出来的
    // 起点偏一轮 ⇒ 标签念错一句、点最新那条还会越界（`getOrNull` 拿到 null，
    // 于是一下都不动 —— 用户说的「点不中 / 对应不上」）。全局轮号才是真坐标。
    val firstDrawnTurn = page.earlier + 1
    // **点击后立刻高亮目标轮**：导航按距离播放动画，若等滚动经过再更新高亮，
    // 观感就是"点了没反应"。这里先乐观置位，导航结束时清掉（用户要求实时响应）。
    var pendingTurn by remember(state.conversationId) { mutableStateOf<Pair<Int, Int>?>(null) }
    val navigationTargetNow = rememberUpdatedState { targetKey: String ->
        navigationTargetIndex(
            targetKey, rowKeyIndices, rowOffset,
            if (live || state.runningHere) liveRowKey(state.conversationId, state.liveRunId) else null,
            itemCount - 1,
        )?.let { index -> index to visible.getOrNull(index - rowOffset) }
    }
    val prepareForNavigation = rememberUpdatedState<suspend (List<ChatRow>) -> Unit>(prepareRows)
    val scrubberSettling by remember(viewport, scroll) {
        derivedStateOf {
            scrubberHighlightSettling(
                // A rail jump pauses reading-anchor repair, but should retain
                // the tick's own animation. Only restoration/entrance snaps it.
                restoring = scroll.restoring && pendingTurn == null,
                presented = viewport.presented,
                entrance = viewport.entrance.value,
            )
        }
    }
    ScrubberPresentation(state.conversationId,
        presented = { viewport.presented },
        entrance = { switchEntrance.value }) { entranceModifier ->
        TurnScrubber(
            conversationId = state.conversationId,
            totalTurns = page.turns,
            drawnTurns = page.drawn,
            current = { pendingTurn?.second ?: currentReadingTurn.value },
            settling = scrubberSettling,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .then(entranceModifier)
                // Shift by -ime/2 in placement so the rail stays centered above the keyboard without relayout.
                .offset { androidx.compose.ui.unit.IntOffset(0, -(imePxState.value / 2)) }
                .padding(end = 4.dp),
            labelOf = { turn ->
                val inWindow = turn - firstDrawnTurn
                val raw = visible.getOrNull(
                    turnIndices.getOrElse(inWindow) { -1 } - rowOffset,
                )?.message?.text.orEmpty()
                val opening = firstTurnHeadline(raw)
                if (opening.isEmpty()) "第 $turn 轮" else "第 $turn 轮 · $opening"
            },
            onJumpTo = jump@{ turn ->
                val inWindow = turn - firstDrawnTurn
                val index = turnIndices.getOrNull(inWindow)
                val targetKey = index?.let { rowKeys.getOrNull(it - rowOffset) }
                    ?: if (turn == page.turns && (live || state.runningHere)) {
                        liveRowKey(state.conversationId, state.liveRunId)
                    } else null
                if (targetKey == null) return@jump
                val token = ++navigationToken[0]
                val previousNavigation = navigationJob[0]
                previousNavigation?.cancel()
                val jumpingToOldestDrawn = inWindow == 0
                navigationJob[0] = scope.launch {
                    pendingTurn = token to turn
                    try {
                        if (withTimeoutOrNull(NAVIGATION_PRESENT_TIMEOUT_MS) {
                                snapshotFlow { viewport.presented }.first { it }
                            } == null) return@launch
                        if (token != navigationToken[0] || actions.state.value.conversationId != state.conversationId) return@launch
                        scroll.allowBottomResume = false
                        scroll.stickToBottom = false
                        scroll.restoring = true
                        transcriptPosition.rebaseAfterNavigation()
                        var target = navigationTargetNow.value(targetKey) ?: return@launch
                        target.second?.let { prepareForNavigation.value(listOf(it)) }
                        if (token != navigationToken[0] || actions.state.value.conversationId != state.conversationId) return@launch
                        target = navigationTargetNow.value(targetKey) ?: return@launch
                        if (target.second != null) {
                            val layout = listState.layoutInfo
                            viewport.navigation.navigate(listState, target.first,
                                TurnMarks.navigationScrollOffset(layout.viewportStartOffset, layout.viewportEndOffset))
                            if (jumpingToOldestDrawn &&
                                token == navigationToken[0] &&
                                listState.firstVisibleItemIndex == 0 &&
                                listState.firstVisibleItemScrollOffset in 1..12
                            ) {
                                listState.scrollToItem(0, 0)
                            }
                        } else {
                            viewport.navigation.navigate(listState, target.first, TRANSCRIPT_END_OFFSET)
                        }
                    } finally {
                        // Jump-to-latest also advances navigationToken, without starting a new rail jump.
                        if (pendingTurn?.first == token) pendingTurn = null
                        if (token == navigationToken[0] && scroll.conversationId == state.conversationId) {
                            scroll.restoring = false
                            transcriptPosition.rebaseAfterNavigation()
                        }
                    }
                }
            },
        )
    }

}

internal fun firstTurnHeadline(text: String, maxChars: Int = 8): String {
    val len = text.length
    var i = 0
    while (i < len) {
        var lineEnd = i
        while (lineEnd < len && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
        var start = i
        while (start < lineEnd && text[start].isWhitespace()) start++
        if (start < lineEnd) {
            var end = lineEnd
            while (end > start && text[end - 1].isWhitespace()) end--
            return text.substring(start, minOf(end, start + maxChars))
        }
        i = lineEnd + 1
    }
    return ""
}

/** Timeout waiting for viewport restoration before cancelling a pending scrubber jump. */
private const val NAVIGATION_PRESENT_TIMEOUT_MS = 10_000L

internal enum class LatestNavigationMode {
    ImmediatePin,
    SmoothGlide,
}

internal fun chooseLatestNavigationMode(
    presented: Boolean,
    entranceProgress: Float,
    canScrollForward: Boolean,
    totalItemsCount: Int,
): LatestNavigationMode = if (
    presented &&
    entranceProgress >= 1f &&
    canScrollForward &&
    totalItemsCount > 0
) {
    LatestNavigationMode.SmoothGlide
} else {
    LatestNavigationMode.ImmediatePin
}

/**
 * Smoothly glides to the transcript's newest item while concurrently warming tail markdown blocks.
 * Re-targets automatically if streaming or a newly accepted send appends items mid-travel.
 */
internal suspend fun navigateTranscriptToLatest(
    listState: LazyListState,
    navigation: NavigationMotion,
    tailRows: List<ChatRow>,
    prepareRows: suspend (List<ChatRow>) -> Unit,
    shouldContinue: () -> Boolean,
    prepScope: CoroutineScope? = null,
) {
    suspend fun driveNavigation() {
        var lastMissingCount = -1
        while (shouldContinue()) {
            val count = listState.layoutInfo.totalItemsCount
            if (count <= 0 || !listState.canScrollForward) break
            val targetIndex = count - 1
            when (navigation.navigate(listState, targetIndex, TRANSCRIPT_END_OFFSET)) {
                NavigationMotionResult.Arrived -> {
                    val updatedCount = listState.layoutInfo.totalItemsCount
                    if (!listState.canScrollForward || updatedCount <= count) break
                }
                NavigationMotionResult.TargetUnavailable -> {
                    val refreshedCount = listState.layoutInfo.totalItemsCount
                    if (refreshedCount <= 0 || refreshedCount == count && count == lastMissingCount) break
                    lastMissingCount = count
                }
                NavigationMotionResult.ScrollClamped -> {
                    val updatedCount = listState.layoutInfo.totalItemsCount
                    if (!listState.canScrollForward || updatedCount <= count) break
                }
                NavigationMotionResult.TimedOut -> break
            }
        }
    }

    if (prepScope != null) {
        val prepJob = if (tailRows.isNotEmpty()) {
            prepScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    prepareRows(tailRows)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                }
            }
        } else null
        try {
            driveNavigation()
        } finally {
            prepJob?.cancel()
        }
        return
    }

    coroutineScope {
        val prepJob = if (tailRows.isNotEmpty()) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    prepareRows(tailRows)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                }
            }
        } else null
        try {
            driveNavigation()
        } finally {
            prepJob?.cancel()
        }
    }
}

package com.suixing.agent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class ChatEarlierPaging(val loading: State<Boolean>, val onLoad: () -> Unit)

private class EarlierPageSettleRequest(
    val token: Int,
    val target: EarlierPageTarget,
    val rowsToPrepare: List<ChatRow>,
)

/** Disk page results wait for the drag/fling to end and preserve the visible message at insertion. */
@Composable
internal fun rememberChatEarlierPaging(
    state: ChatUiState,
    transcript: ChatTranscriptProjection,
    actions: ChatScreenActions,
    scope: CoroutineScope,
    scroll: ChatScroll,
    gesture: ChatReadingGesture,
    live: Boolean,
    transcriptPosition: TranscriptPosition,
    prepareRows: suspend (List<ChatRow>) -> Unit,
    contentReadiness: ViewportContentReadiness,
    overscrollActiveNow: () -> Boolean,
): ChatEarlierPaging = with(gesture) {
    val shownTurns = transcript.shownTurns
    val displayedChat = transcript.displayedChat
    val page = transcript.page
    val visible = transcript.visible
    val itemCount = transcript.itemCount
    val rowKeyIndices = transcript.rowKeyIndices
    val rowOffset = transcript.rowOffset
    val listState = transcript.listState
    var shownTurnsByConversation by transcript.windowState
    var heldEarlierHead by transcript.heldEarlierHead
    // A successful page publishes a larger turn window, even if grouping/filtering keeps the
    // same row count. Never release restoration merely because the read was accepted.
    val loadingState = remember(state.conversationId) { mutableStateOf(false) }
    var loadingEarlier by loadingState
    val earlierRequestToken = remember(state.conversationId) { intArrayOf(0) }
    var earlierReveal by remember(state.conversationId) { mutableStateOf<EarlierPageReveal?>(null) }
    var pendingSettle by remember(state.conversationId) { mutableStateOf<EarlierPageSettleRequest?>(null) }
    val latestRowKeyIndices = rememberUpdatedState(rowKeyIndices)
    val latestRowOffset = rememberUpdatedState(rowOffset)
    val latestItemCount = rememberUpdatedState(itemCount)
    val latestLive = rememberUpdatedState(live)
    val latestState = rememberUpdatedState(state)

    fun incomingIndex(key: Any): Int? {
        latestRowKeyIndices.value[key]?.let { return latestRowOffset.value + it }
        val cur = latestState.value
        return if ((latestLive.value || cur.runningHere) && key == liveRowKey(cur.conversationId, cur.liveRunId)) {
            latestItemCount.value - 1
        } else null
    }

    fun viewportIdle(): Boolean = !pressed && !pressGuardOn && !listState.isScrollInProgress &&
        !overscrollActiveNow() && !transcriptPosition.nestedScrolling && !scroll.restoring

    SideEffect {
        val reveal = earlierReveal
        if (reveal != null && reveal.isReady(shownTurns, state.messages.firstOrNull())) {
            earlierReveal = null
            val target = if (viewportIdle() && !scroll.stickToBottom) {
                earlierPageTarget(listState.layoutInfo.visibleItemsInfo, ::incomingIndex)
            } else null
            if (target != null) {
                transcriptPosition.placeEarlierPage(target, ::incomingIndex)
                pendingSettle = EarlierPageSettleRequest(
                    token = earlierRequestToken[0],
                    target = target,
                    rowsToPrepare = openingViewportRows(visible, target.index - rowOffset),
                )
            } else {
                loadingEarlier = false
            }
        }
    }

    LaunchedEffect(pendingSettle) {
        val req = pendingSettle ?: return@LaunchedEffect
        try {
            withTimeoutOrNull(1_200L) {
                if (req.rowsToPrepare.isNotEmpty()) prepareRows(req.rowsToPrepare)
                withFrameNanos { }
                contentReadiness.awaitReady()
            }
        } finally {
            transcriptPosition.finishEarlierPage(req.target)
            if (earlierRequestToken[0] == req.token) {
                pendingSettle = null
                loadingEarlier = false
            }
        }
    }

    val loadEarlier = rememberStableCallback0 {
        // Loading history is an explicit reading action, like
        // navigating to an older turn. A short tail must not
        // re-arm latest-follow while its disk page is pending.
        scroll.allowBottomResume = false
        scroll.stickToBottom = false
        val chatId = state.conversationId
        val token = ++earlierRequestToken[0]
        val needsDiskPage = page.from == 0
        val previousHead = state.messages.firstOrNull().takeIf { needsDiskPage }
        val reveal = EarlierPageReveal(shownTurns + PAGE_TURNS, previousHead)
        heldEarlierHead = previousHead
        loadingEarlier = true
        fun finish(added: Boolean) {
            if (actions.state.value.conversationId != chatId || earlierRequestToken[0] != token) return
            if (added) {
                scope.launch {
                    // requestScrollToItem cancels an active scroll.
                    // Keep drawing the old suffix until the current
                    // drag/fling ends, then insert the page in one pass.
                    snapshotFlow {
                        displayedChat.value != chatId ||
                            (viewportIdle() && reveal.hasLoadedPrefix(latestState.value.messages.firstOrNull()))
                    }.first { it }
                    if (displayedChat.value != chatId ||
                        actions.state.value.conversationId != chatId ||
                        earlierRequestToken[0] != token) return@launch
                    earlierReveal = reveal
                    shownTurnsByConversation = shownTurnsByConversation + (chatId to reveal.shownTurns)
                    heldEarlierHead = null
                }
            } else {
                heldEarlierHead = null
                loadingEarlier = false
            }
        }
        if (!needsDiskPage) finish(true)
        else if (!actions.loadEarlier(onComplete = ::finish)) finish(false)
    }

    remember(loadingState, loadEarlier) { ChatEarlierPaging(loadingState, loadEarlier) }
}

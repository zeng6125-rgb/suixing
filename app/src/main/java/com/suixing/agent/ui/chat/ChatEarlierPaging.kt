package com.suixing.agent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import com.suixing.agent.ui.chat.markdown.NativeMarkdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val preRevealTimeLabels = remember(state.conversationId) { arrayOf<Set<String>>(emptySet()) }
    val latestRowKeyIndices = rememberUpdatedState(rowKeyIndices)
    val latestRowOffset = rememberUpdatedState(rowOffset)
    val latestItemCount = rememberUpdatedState(itemCount)
    val latestLive = rememberUpdatedState(live)
    val latestState = rememberUpdatedState(state)
    val latestVisible = rememberUpdatedState(visible)
    val latestPrepareRows = rememberUpdatedState(prepareRows)

    fun setPagingEarlier(active: Boolean) {
        transcript.viewport.pagingEarlier = active
        transcript.rowDocuments.retentionPaused = active
    }

    suspend fun warmInlineForRows(rows: List<ChatRow>) {
        if (!NativeMarkdown.runtimeAvailable || rows.isEmpty()) return
        val docsToWarm = rows.mapNotNull { transcript.rowDocuments.peek(it.message.id) }
        if (docsToWarm.isEmpty()) return
        withContext(Dispatchers.Default) {
            for (docMap in docsToWarm) {
                for (blocks in docMap.values) NativeMarkdown.warmInline(blocks)
            }
        }
    }

    DisposableEffect(transcript.viewport, transcript.rowDocuments, state.conversationId) {
        onDispose { setPagingEarlier(false) }
    }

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
            val previousTimeLabeled = preRevealTimeLabels[0]
            preRevealTimeLabels[0] = emptySet()
            val target = if (!scroll.stickToBottom) {
                earlierPageTarget(
                    visibleItems = listState.layoutInfo.visibleItemsInfo,
                    incomingIndex = ::incomingIndex,
                    removedTopInset = { key, itemOffset ->
                        val rowIdx = rowKeyIndices[key]
                        val hadTimeLabel = key is String && key in previousTimeLabeled
                        val hasTimeLabel = rowIdx != null && visible.getOrNull(rowIdx)?.showTimeLabel == true
                        if (hadTimeLabel && !hasTimeLabel) {
                            transcriptPosition.rowTopInsetPx(key, itemOffset)
                        } else {
                            0
                        }
                    },
                )
            } else null
            if (target != null) {
                transcriptPosition.placeEarlierPage(target, ::incomingIndex)
                pendingSettle = EarlierPageSettleRequest(
                    token = earlierRequestToken[0],
                    target = target,
                    rowsToPrepare = earlierPageWarmOrder(visible, target.index - rowOffset),
                )
            } else {
                loadingEarlier = false
                setPagingEarlier(false)
            }
        }
    }

    LaunchedEffect(pendingSettle) {
        val req = pendingSettle ?: return@LaunchedEffect
        try {
            withTimeoutOrNull(1_200L) {
                if (req.rowsToPrepare.isNotEmpty()) latestPrepareRows.value(req.rowsToPrepare)
                withFrameNanos { }
                contentReadiness.awaitReady()
                // Hold the earlier-page placement guard through one additional post-readiness frame
                // so any 2nd-frame height settle above the anchor is repaired before releasing.
                withFrameNanos { }
            }
        } finally {
            transcriptPosition.finishEarlierPage(req.target)
            if (earlierRequestToken[0] == req.token) {
                pendingSettle = null
                loadingEarlier = false
                setPagingEarlier(false)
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
        setPagingEarlier(true)
        heldEarlierHead = previousHead
        loadingEarlier = true
        fun finish(added: Boolean) {
            if (actions.state.value.conversationId != chatId || earlierRequestToken[0] != token) return
            if (added) {
                scope.launch {
                    var committed = false
                    try {
                        // Wait until the loaded prefix (when disk-paged) and its messagesRevision have
                        // reached composition while heldEarlierHead keeps the old viewport frozen.
                        snapshotFlow {
                            displayedChat.value != chatId || (
                                reveal.hasLoadedPrefix(latestState.value.messages.firstOrNull()) &&
                                    latestState.value.messagesRevision == actions.screenState.value.messagesRevision
                                )
                        }.first { it }
                        if (displayedChat.value != chatId ||
                            actions.state.value.conversationId != chatId ||
                            earlierRequestToken[0] != token
                        ) return@launch

                        // Pre-project the incoming page off-Main and warm markdown blocks + inline runs
                        // for rows around (especially above) the current anchor BEFORE exposing them,
                        // preventing cold empty-height rows above the anchor from expanding on frame 2.
                        val warmState = latestState.value
                        val incomingPage = turnPage(warmState.messages, reveal.shownTurns)
                        val incomingProjection = withContext(Dispatchers.Default) {
                            ViewportTranscriptRows(warmState, incomingPage.from)
                        }
                        if (displayedChat.value != chatId ||
                            actions.state.value.conversationId != chatId ||
                            earlierRequestToken[0] != token
                        ) return@launch

                        val incomingHasEarlier = maxOf(warmState.turnCount, incomingPage.turns) > incomingPage.drawn
                        val incomingRowOffset = if (incomingHasEarlier) 1 else 0
                        val preWarmTarget = earlierPageTarget(listState.layoutInfo.visibleItemsInfo) { key ->
                            incomingProjection.keyIndices[key]?.let { incomingRowOffset + it }
                        }
                        val anchorRowIndex = preWarmTarget?.let { it.index - incomingRowOffset }
                            ?: (incomingProjection.rows.size - latestVisible.value.size).coerceAtLeast(0)
                        val rowsToWarm = earlierPageWarmOrder(incomingProjection.rows, anchorRowIndex)
                        if (rowsToWarm.isNotEmpty()) {
                            withTimeoutOrNull(1_200L) {
                                latestPrepareRows.value(rowsToWarm)
                                warmInlineForRows(rowsToWarm)
                            }
                        }

                        // requestScrollToItem cancels an active scroll. Keep drawing the old suffix
                        // until any drag/fling/overscroll ends, then reveal the pre-warmed page in one pass.
                        snapshotFlow {
                            displayedChat.value != chatId ||
                                (viewportIdle() && reveal.hasLoadedPrefix(latestState.value.messages.firstOrNull()))
                        }.first { it }
                        if (displayedChat.value != chatId ||
                            actions.state.value.conversationId != chatId ||
                            earlierRequestToken[0] != token
                        ) return@launch

                        // Verify every row in the reveal window still has prepared documents (including
                        // checking against emptyMap() placeholders left by earlier cache eviction).
                        if (rowsToWarm.any { !transcript.rowDocuments.isRowPrepared(it) }) {
                            withTimeoutOrNull(600L) {
                                latestPrepareRows.value(rowsToWarm)
                                warmInlineForRows(rowsToWarm)
                            }
                            if (displayedChat.value != chatId ||
                                actions.state.value.conversationId != chatId ||
                                earlierRequestToken[0] != token
                            ) return@launch
                        }

                        val finalState = latestState.value
                        val finalPage = turnPage(finalState.messages, reveal.shownTurns)
                        val finalMatches = incomingProjection.matches(finalState, finalPage.from)
                        if (finalMatches) {
                            transcript.viewport.transcriptRows = incomingProjection
                        }
                        val timeLabeled = HashSet<String>(4)
                        val oldKeyIndices = latestRowKeyIndices.value
                        val oldRows = latestVisible.value
                        val currentVisibleItems = listState.layoutInfo.visibleItemsInfo
                        for (item in currentVisibleItems) {
                            val key = item.key as? String ?: continue
                            val idx = oldKeyIndices[key] ?: continue
                            if (oldRows.getOrNull(idx)?.showTimeLabel == true) {
                                timeLabeled.add(key)
                            }
                        }
                        val finalHasEarlier = maxOf(finalState.turnCount, finalPage.turns) > finalPage.drawn
                        val finalRowOffset = if (finalHasEarlier) 1 else 0
                        val atomicTarget = if (finalMatches && !scroll.stickToBottom) {
                            earlierPageTarget(
                                visibleItems = currentVisibleItems,
                                incomingIndex = { key ->
                                    incomingProjection.keyIndices[key]?.let { finalRowOffset + it }
                                },
                                removedTopInset = { key, itemOffset ->
                                    val rowIdx = incomingProjection.keyIndices[key]
                                    val hadTimeLabel = key is String && key in timeLabeled
                                    val hasTimeLabel = rowIdx != null &&
                                        incomingProjection.rows.getOrNull(rowIdx)?.showTimeLabel == true
                                    if (hadTimeLabel && !hasTimeLabel) {
                                        transcriptPosition.rowTopInsetPx(key, itemOffset)
                                    } else {
                                        0
                                    }
                                },
                            )
                        } else null
                        val canCommitAtomically = finalMatches && (
                            scroll.stickToBottom ||
                                atomicTarget != null ||
                                (!latestLive.value && !finalState.runningHere)
                            )
                        committed = true
                        if (canCommitAtomically) {
                            // Commit scrollPosition, pendingSettle, and the expanded window in one
                            // snapshot so LazyList recomposes directly against the target index/offset.
                            Snapshot.withMutableSnapshot {
                                shownTurnsByConversation = shownTurnsByConversation + (chatId to reveal.shownTurns)
                                heldEarlierHead = null
                                if (atomicTarget != null) {
                                    transcriptPosition.placeEarlierPage(atomicTarget, ::incomingIndex)
                                    pendingSettle = EarlierPageSettleRequest(
                                        token = token,
                                        target = atomicTarget,
                                        rowsToPrepare = earlierPageWarmOrder(
                                            incomingProjection.rows,
                                            atomicTarget.index - finalRowOffset,
                                        ),
                                    )
                                } else {
                                    loadingEarlier = false
                                    setPagingEarlier(false)
                                }
                            }
                        } else {
                            preRevealTimeLabels[0] = timeLabeled
                            Snapshot.withMutableSnapshot {
                                earlierReveal = reveal
                                shownTurnsByConversation = shownTurnsByConversation + (chatId to reveal.shownTurns)
                                heldEarlierHead = null
                            }
                        }
                    } finally {
                        if (!committed && earlierRequestToken[0] == token) {
                            heldEarlierHead = null
                            loadingEarlier = false
                            setPagingEarlier(false)
                        }
                    }
                }
            } else {
                heldEarlierHead = null
                loadingEarlier = false
                setPagingEarlier(false)
            }
        }
        if (!needsDiskPage) finish(true)
        else if (!actions.loadEarlier(onComplete = ::finish)) finish(false)
    }

    remember(loadingState, loadEarlier) { ChatEarlierPaging(loadingState, loadEarlier) }
}

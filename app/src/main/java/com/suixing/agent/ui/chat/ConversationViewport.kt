package com.suixing.agent.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.suixing.agent.core.Core
import com.suixing.agent.data.Roles
import com.suixing.agent.data.ViewportBookmark
import com.suixing.agent.ui.components.LocalDrawerBusy
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Keep the live bubble's identity when its grouped, settled answer replaces it. */
internal fun liveRowKey(chatId: String, runId: String) = "run:$chatId:$runId"

internal fun presentationKeys(chatId: String, rows: List<ChatRow>): List<String> {
    // Legacy transcripts may contain repeated message IDs. Count from the newest end so
    // prepending an older page cannot rename an already-mounted occurrence.
    val keys = MutableList(rows.size) { "" }
    val assistantRuns = HashSet<String>()
    val occurrences = HashMap<String, Int>(rows.size)
    val messagePrefix = "message:$chatId:"
    val newestFirst = rows.listIterator(rows.size)
    while (newestFirst.hasPrevious()) {
        val index = newestFirst.previousIndex()
        val row = newestFirst.previous()
        val run = row.message.runId
        val base = if (row.message.role == Roles.ASSISTANT && !run.isNullOrEmpty() && assistantRuns.add(run)) {
            liveRowKey(chatId, run)
        } else {
            messagePrefix + (row.rounds.firstOrNull()?.id ?: row.message.id)
        }
        val occurrence = occurrences.putIfAbsent(base, 1)
        keys[index] = if (occurrence == null) base else {
            occurrences[base] = occurrence + 1
            "duplicate:$occurrence:$base"
        }
    }
    return keys
}

internal fun bookmarkRow(bookmark: ViewportBookmark?, keys: List<String>, rows: List<ChatRow>): Int {
    if (bookmark == null || bookmark.followLatest) return -1
    keys.indexOf(bookmark.rowKey).takeIf { it >= 0 }?.let { return it }
    val matching = rows.indexOfLast { row ->
        bookmark.messageId != null && (row.message.id == bookmark.messageId || row.rounds.any { it.id == bookmark.messageId }) ||
            bookmark.runId != null && row.message.runId == bookmark.runId
    }
    if (matching >= 0) return matching
    for (id in bookmark.nearbyMessageIds) {
        rows.indexOfFirst { row -> row.message.id == id || row.rounds.any { it.id == id } }
            .takeIf { it >= 0 }?.let { return it }
    }
    return -1
}

@OptIn(ExperimentalFoundationApi::class)
internal val TranscriptCacheWindow = LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 0.5f)

/**
 * Per-conversation scroll, entrance, and prepared-row state.
 * Composition only observes snapshot/stable fields; `bookmark` is read inside effects and
 * `transcriptRows` is an internal memo slot read only within `remember(visibleShape)`.
 */
@Stable
internal class ConversationViewport(val conversationId: String, var bookmark: ViewportBookmark?) {
    val listState = LazyListState()
    // The restored transcript and rail share one short, stationary reveal.
    val entrance = Animatable(0f)
    val navigation = NavigationMotion()
    val rowDocuments = RowMarkdownCache()
    var prepared by mutableStateOf(false)
    var presented by mutableStateOf(false)
    var followOverride by mutableStateOf(false)
    var pagingEarlier by mutableStateOf(false)

    var transcriptRows: ViewportTranscriptRows? = null

    fun projectRows(state: ChatUiState, from: Int): ViewportTranscriptRows =
        transcriptRows?.takeIf { it.matches(state, from) }
            ?: ViewportTranscriptRows(state, from)
}

/** Keeps the grouped rows with the viewport that displays this immutable message snapshot. */
internal class ViewportTranscriptRows(state: ChatUiState, private val from: Int) {
    private val chatId = state.conversationId
    private val messages = state.messages
    private val runs = state.activeRuns
    private val running = state.runningHere
    private val liveRun = state.liveRunId

    val rows = groupRows(messages.subList(from, messages.size), runs, running, liveRun.ifEmpty { null })
    val keys = presentationKeys(chatId, rows)
    val keyIndices = HashMap<String, Int>(maxOf(keys.size * 2, 16)).also { map ->
        for (i in 0 until keys.size) map[keys[i]] = i
    }

    fun matches(state: ChatUiState, start: Int): Boolean =
        chatId == state.conversationId && messages === state.messages && from == start &&
            runs == state.activeRuns && running == state.runningHere && liveRun == state.liveRunId
}

/** Restore the reading position before a brief fade, with no additional vertical travel. */
internal object ConversationEntrance {
    const val DURATION_MS = 160
    val EASING = CubicBezierEasing(0.25f, 0f, 0.25f, 1f)
    val SPEC = tween<Float>(DURATION_MS, easing = EASING)
    const val RISE_DP = 0f

    fun alpha(progress: Float): Float = progress.coerceIn(0f, 1f)
    /** Transcript and rail remain at the restored reading position throughout the fade. */
    fun offsetYDp(progress: Float): Float = (1f - progress.coerceIn(0f, 1f)) * RISE_DP
}

/** A new row projection matters even when a streamed/edited row keeps its list index. */
private class NearbyPreparation(
    val rows: List<ChatRow>,
    val revision: Long,
    val prefix: Int,
    val first: Int,
    val last: Int,
) {
    override fun equals(other: Any?): Boolean = other is NearbyPreparation &&
        rows === other.rows && revision == other.revision && prefix == other.prefix &&
        first == other.first && last == other.last

    override fun hashCode(): Int = 31 * (31 * (31 * (31 * System.identityHashCode(rows) +
        revision.hashCode()) + prefix) + first) + last
}

@Composable
internal fun <T> rememberViewportInput(newValue: T): State<T> =
    remember { mutableStateOf(newValue, referentialEqualityPolicy()) }.apply { value = newValue }

/** Bound under key(conversationId): disposal cannot read the next chat's providers. */
@Composable
internal fun BindConversationViewport(
    viewport: ConversationViewport,
    actions: ChatScreenActions,
    scroll: ChatScroll,
    rows: List<ChatRow>,
    keys: List<String>,
    keyIndices: Map<String, Int>,
    feedPrefix: Int,
    itemCount: Int,
    shownTurns: Int,
    totalTurns: Int,
    fontScale: Float,
    storageReady: Boolean,
    messagesRevision: Long,
    prepare: suspend (List<ChatRow>) -> Unit,
    contentReadiness: ViewportContentReadiness,
    hasTranscript: Boolean,
) {
    val rowsNow = rememberViewportInput(rows)
    val keysNow = rememberViewportInput(keys)
    val keyIndicesNow = rememberViewportInput(keyIndices)
    val prefixNow = rememberUpdatedState(feedPrefix)
    val countNow = rememberUpdatedState(itemCount)
    val hasTranscriptNow = rememberUpdatedState(hasTranscript)
    val turnsNow = rememberUpdatedState(shownTurns)
    val totalNow = rememberUpdatedState(totalTurns)
    val fontNow = rememberUpdatedState(fontScale)
    val prepareNow = rememberUpdatedState(prepare)
    val revisionNow = rememberUpdatedState(messagesRevision)
    val expectedWidth = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.roundToPx() }
    val owner = LocalLifecycleOwner.current
    val drawerBusy = LocalDrawerBusy.current
    val drawer = LocalDrawerGestureState.current
    val drawerSwitch = remember(viewport) { drawerBusy.value }
    val mountingPosition = remember(contentReadiness) {
        viewport.listState.firstVisibleItemIndex to viewport.listState.firstVisibleItemScrollOffset
    }
    suspend fun awaitLayoutAfter(previous: LazyListLayoutInfo) {
        snapshotFlow {
            !hasTranscriptNow.value || viewport.listState.layoutInfo.let {
                it !== previous && it.visibleItemsInfo.isNotEmpty()
            }
        }.first { it }
    }

    val capture = remember(viewport, scroll) {
        {
            if (viewport.presented && !scroll.restoring && viewport.conversationId.isNotBlank()) {
                val list = viewport.listState
                val first = list.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.key in keyIndicesNow.value ||
                        (it.key as? String)?.startsWith("run:${viewport.conversationId}:") == true
                }
                if (first != null) {
                    val key = first.key as? String
                    val rowIndex = keyIndicesNow.value[key] ?: -1
                    val row = rowsNow.value.getOrNull(rowIndex)
                    val nearby = if (rowIndex >= 0) listOfNotNull(rowsNow.value.getOrNull(rowIndex - 1)?.message?.id,
                        rowsNow.value.getOrNull(rowIndex + 1)?.message?.id)
                        else rowsNow.value.takeLast(2).map { it.message.id }
                    val liveRun = key?.takeIf { it.startsWith("run:${viewport.conversationId}:") }
                        ?.removePrefix("run:${viewport.conversationId}:")
                    Core.conversationViewports.save(ViewportBookmark(
                        conversationId = viewport.conversationId,
                        rowKey = key,
                        messageId = row?.message?.id,
                        runId = row?.message?.runId?.takeIf { it.isNotBlank() } ?: liveRun,
                        nearbyMessageIds = nearby,
                        offset = if (first.index == list.firstVisibleItemIndex)
                            list.firstVisibleItemScrollOffset else -first.offset,
                        followLatest = scroll.stickToBottom,
                        shownTurns = turnsNow.value,
                        totalTurns = totalNow.value,
                        width = list.layoutInfo.viewportSize.width,
                        fontScale = fontNow.value,
                        topAnchored = true,
                    ))
                }
            }
        }
    }
    DisposableEffect(viewport, owner, actions) {
        actions.bindViewport(viewport.conversationId, capture)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                // A covering page may change IME geometry while the reader is away.
                if (!scroll.stickToBottom) scroll.allowBottomResume = false
                capture()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            capture()
            owner.lifecycle.removeObserver(observer)
            actions.unbindViewport(capture)
        }
    }

    LaunchedEffect(viewport, storageReady, contentReadiness) {
        if (!storageReady || viewport.conversationId.isBlank()) return@LaunchedEffect
        if (viewport.presented) {
            scroll.restoring = true
            if (hasTranscriptNow.value) {
                val initialLayout = viewport.listState.layoutInfo
                viewport.listState.requestScrollToItem(mountingPosition.first, 0)
                awaitLayoutAfter(initialLayout)
                contentReadiness.awaitReady()
                val beforeLayout = viewport.listState.layoutInfo
                viewport.listState.requestScrollToItem(mountingPosition.first, mountingPosition.second)
                awaitLayoutAfter(beforeLayout)
            }
            viewport.entrance.snapTo(1f)
            scroll.restoring = false
            actions.presentViewport(viewport.conversationId)
            return@LaunchedEffect
        }
        scroll.restoring = true
        actions.state.first { !it.loading && it.conversationId == viewport.conversationId }
        val bookmark = viewport.bookmark
        // A cold tail may not include a saved historical message. Read earlier pages without
        // ever displaying an intermediate/default position. Existing repository guards apply.
        if (bookmark != null && !bookmark.followLatest) {
            while (true) {
                if (viewport.followOverride) break
                val state = actions.state.value
                if (state.conversationId != viewport.conversationId) return@LaunchedEffect
                val found = state.messages.any { it.id == bookmark.messageId ||
                    bookmark.runId != null && it.runId == bookmark.runId || it.id in bookmark.nearbyMessageIds }
                if (found || bookmark.messageId == null && bookmark.runId == null ||
                    bookmark.runId == state.liveRunId || state.messages.isEmpty() ||
                    state.messageCount in 1..state.messages.size) break
                val added = suspendCancellableCoroutine { continuation ->
                    val accepted = actions.loadEarlier(onComplete = { result ->
                        if (continuation.isActive) continuation.resume(result)
                    })
                    if (!accepted && continuation.isActive) continuation.resume(false)
                }
                if (!added) break
            }
        }
        // The derived row projection commits with the screen; wait for that exact source revision.
        snapshotFlow { revisionNow.value }.first { it == actions.screenState.value.messagesRevision }
        var target = bookmarkRow(bookmark, keysNow.value, rowsNow.value)
        val center = if (target >= 0) target else rowsNow.value.lastIndex
        prepareNow.value(openingViewportRows(rowsNow.value, center))
        // Parsing suspends: structural rows or a live/status prefix may have changed meanwhile.
        snapshotFlow { revisionNow.value }.first { it == actions.screenState.value.messagesRevision }
        target = bookmarkRow(bookmark, keysNow.value, rowsNow.value)
        val liveKey = bookmark?.rowKey?.takeIf { it == liveRowKey(viewport.conversationId, actions.state.value.liveRunId) }
        val following = viewport.followOverride || bookmark == null || bookmark.followLatest ||
            target < 0 && liveKey == null
        val index = when {
            following || liveKey != null -> (countNow.value - 1).coerceAtLeast(0)
            target >= 0 -> prefixNow.value + target
            else -> prefixNow.value
        }
        val compatible = bookmark == null || (bookmark.width == 0 || abs(bookmark.width - expectedWidth) <= 2) &&
            abs(bookmark.fontScale - fontNow.value) < 0.01f
        val offset = if (following) TRANSCRIPT_END_OFFSET
            else if (compatible && bookmark.topAnchored && (target >= 0 || liveKey != null)) bookmark.offset
            else 0
        scroll.stickToBottom = following
        val beforeLayout = viewport.listState.layoutInfo
        viewport.listState.requestScrollToItem(index)
        viewport.prepared = true
        if (hasTranscriptNow.value) {
            awaitLayoutAfter(beforeLayout)
            contentReadiness.awaitReady()
            val preparedLayout = viewport.listState.layoutInfo
            viewport.listState.requestScrollToItem(index, offset)
            awaitLayoutAfter(preparedLayout)
            val targetKey = if (viewport.followOverride) null else if (target >= 0) keysNow.value.getOrNull(target) else liveKey
            if (targetKey != null && viewport.listState.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) {
                // Edited/shortened rows may invalidate a pixel offset. Retry the same stable
                // row at its boundary while still hidden; never repair a visible transcript.
                val at = keysNow.value.indexOf(targetKey)
                val retry = if (at >= 0) prefixNow.value + at else (countNow.value - 1).coerceAtLeast(0)
                val previous = viewport.listState.layoutInfo
                viewport.listState.requestScrollToItem(retry)
                withTimeoutOrNull(2_000) {
                    awaitLayoutAfter(previous)
                }
                contentReadiness.awaitReady()
                val preparedRetryLayout = viewport.listState.layoutInfo
                viewport.listState.requestScrollToItem(retry)
                awaitLayoutAfter(preparedRetryLayout)
            }
            // Old bookmarks measured an item's bottom against the bottom reading edge.
            // Convert only after its height is known and while the list is still hidden.
            if (!following && compatible && !bookmark.topAnchored && targetKey != null) {
                val layout = viewport.listState.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull { it.key == targetKey }
                if (item != null) {
                    val readingHeight = (layout.viewportSize.height - layout.beforeContentPadding - layout.afterContentPadding)
                        .coerceAtLeast(0)
                    val converted = if (viewport.listState.canScrollBackward || viewport.listState.canScrollForward)
                        legacyReadingOffset(bookmark.offset, item.size, readingHeight) else 0
                    viewport.listState.requestScrollToItem(item.index, converted)
                    withTimeoutOrNull(2_000) {
                        awaitLayoutAfter(layout)
                    }
                }
            }
        }
        // Snap immediately when preparing a target before the drawer starts closing (warm/new
        // chat fast path); when revealing after the drawer has already visually landed (cold
        // parallel switch), fade the transcript in smoothly under the real TopBar & Composer.
        scroll.restoring = false
        viewport.presented = true
        val drawerStillOpen = drawerSwitch &&
            drawer?.visualProgress?.value?.let { it > com.suixing.agent.ui.DRAWER_WAKE_PROGRESS } == true
        if (drawerStillOpen) {
            viewport.entrance.snapTo(1f)
            actions.presentViewport(viewport.conversationId)
            Core.startup.contentPresented()
            return@LaunchedEffect
        }
        var acknowledged = false
        viewport.entrance.animateTo(1f, ConversationEntrance.SPEC) {
            if (!acknowledged && value > 0f) {
                actions.presentViewport(viewport.conversationId)
                acknowledged = true
            }
        }
        Core.startup.contentPresented()
    }

    LaunchedEffect(viewport, scroll) {
        snapshotFlow {
            // While a gesture/fling owns the list, a bookmark cannot be final. Avoid
            // allocating/emitting a tuple and starting a collector on every scroll pixel.
            if (viewport.listState.isScrollInProgress) null else
                viewport.listState.firstVisibleItemIndex to viewport.listState.firstVisibleItemScrollOffset
        }.collect { idlePosition ->
            if (idlePosition != null) capture()
        }
    }
    LaunchedEffect(viewport, drawer) {
        snapshotFlow {
            // Start nearby preparation from the settled viewport. A gesture cancels work
            // already in flight and stops subscribing to per-frame list geometry.
            if (!viewport.presented || viewport.pagingEarlier || drawer?.homeShieldActive == true ||
                viewport.listState.isScrollInProgress
            ) {
                null
            } else {
                val items = viewport.listState.layoutInfo.visibleItemsInfo
                if (items.isEmpty()) null else NearbyPreparation(
                    rowsNow.value, revisionNow.value, prefixNow.value, items.first().index, items.last().index,
                )
            }
        }.collectLatest { request ->
            if (request == null || request.rows !== rowsNow.value || request.revision != revisionNow.value ||
                request.prefix != prefixNow.value) return@collectLatest
            prepareNow.value(nearbyViewportRows(request.rows, request.prefix, request.first, request.last,
                reverseLayout = false))
        }
    }
}

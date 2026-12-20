package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.ViewportBookmark
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Immutable projection identities, per-chat window state, and the shared markdown/navigation cache. */
@androidx.compose.runtime.Stable
internal class ChatTranscriptProjection(
    val displayedChat: State<String>,
    val windowState: MutableState<Map<String, Int>>,
    val heldEarlierHead: MutableState<StoredMessage?>,
    val messagePositions: Map<String, Int>,
    val shownTurns: Int,
    val rowsKey: Triple<String, Int, String?>,
    val page: TurnPage,
    val visibleShape: Any,
    val visible: List<ChatRow>,
    val rowKeys: List<String>,
    val rowKeyIndices: Map<String, Int>,
    val viewport: ConversationViewport,
    val rowDocuments: RowMarkdownCache,
    val navigationToken: IntArray,
    val navigationJob: Array<Job?>,
    val errorLine: Boolean,
    val rowOffset: Int,
    val slots: ListSlots,
    val turnIndices: List<Int>,
    val currentReadingTurn: State<Int>,
    val checkpointsByRow: Map<String, List<ContextCheckpoint>>,
    val runElapsed: Map<String, Long>,
) {
    val listState get() = viewport.listState
    val itemCount get() = slots.total
}

@Composable
internal fun rememberChatTranscriptProjection(
    state: ChatUiState,
    positionStorageReady: Boolean,
    openingBookmark: ViewportBookmark?,
    live: Boolean,
): ChatTranscriptProjection {
    // How much of the conversation is drawn. A long chat used to be grouped, measured and
    // turned into rows in full on every state change, however far back the reader was —
    // the whole transcript priced on every streamed round. What is drawn instead is a
    // suffix, in whole turns: always the newest ones, so a streaming answer keeps its place
    // in it, and 加载更早 only ever grows it. The window is a property of the chat being read,
    // so the count is kept **per conversation** (issue #16): `rememberSaveable(key)` did not
    // keep one per chat, it re-initialised on every switch — coming back to A collapsed it to
    // the newest page, the saved scroll index then pointed past the end of a much shorter
    // transcript, and LazyColumn clamped it to the top. Kept saveable for the same reason as
    // before: the composition can be rebuilt (activity recreation) and the reader's 加载更早
    // taps must survive it.
    val displayedChat = rememberUpdatedState(state.conversationId)
    val windowState = rememberSaveable(
        stateSaver = androidx.compose.runtime.saveable.mapSaver<Map<String, Int>>(
            // Other chats retain their in-process window; only the displayed one enters Bundle.
            save = { windows -> windows.filterKeys { it == displayedChat.value } },
            restore = { saved -> saved.mapValues { (_, turns) -> turns as Int } },
        ),
    ) { mutableStateOf(emptyMap<String, Int>()) }
    var shownTurnsByConversation by windowState
    val heldEarlierHead = remember(state.conversationId) {
        mutableStateOf<StoredMessage?>(null, referentialEqualityPolicy())
    }
    val messagePositions = remember(
        state.conversationId, state.messagesRevision, IdentityKey(state.checkpoints), openingBookmark,
    ) {
        state.messages.readingPositions(state.checkpoints, openingBookmark)
    }
    val bookmarkWindow = openingBookmark?.let { bookmark ->
        val added = if (bookmark.followLatest) 0L else (state.turnCount.toLong() - bookmark.totalTurns).coerceAtLeast(0)
        (bookmark.shownTurns.toLong() + added).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    } ?: PAGE_TURNS
    val anchorWindow = remember(state.conversationId, state.messagesRevision, openingBookmark) {
        if (openingBookmark == null || openingBookmark.followLatest) PAGE_TURNS else {
            // issue #53 B-2：用一次建表替换「每落一条消息扫一遍全表」的线性查找。
            // 语义保持 indexOfFirst：各自最早命中取最小 ⇒ 与「第一个满足任一条件的下标」等价。
            val positions = messagePositions
            var at = positions[openingBookmark.messageId] ?: state.messages.size
            for (id in openingBookmark.nearbyMessageIds) {
                positions[id]?.let { at = minOf(at, it) }
            }
            val run = openingBookmark.runId
            if (run != null) {
                val messages = state.messages.listIterator()
                while (messages.nextIndex() < at) {
                    val index = messages.nextIndex()
                    if (messages.next().runId == run) {
                        at = index
                        break
                    }
                }
            }
            if (at == state.messages.size) PAGE_TURNS else {
                var turns = 1
                val messages = state.messages
                for (i in at until messages.size) {
                    val m = messages[i]
                    if (m.role == Roles.USER && !m.steer) turns++
                }
                turns
            }
        }
    }
    val shownTurns = maxOf(shownTurnsByConversation[state.conversationId] ?: PAGE_TURNS, bookmarkWindow, anchorWindow)
    // row is last.
    //
    // Not the list itself. `remember` compares its keys with `equals`, and a message carries its
    // screenshot as base64 — one picture made each comparison a string compare of hundreds of
    // kilobytes, on every recomposition, which is once per publish (twelve a second) while an
    // answer streams. These walks only move when a row lands, the last one is replaced, or the
    // screen switches conversation; the id is in the key because two conversations can otherwise
    // agree on a shape (two empty ones always do).
    val lastMessageId = state.messages.lastOrNull()?.id
    val rowsKey = remember(state.conversationId, state.messages.size, lastMessageId) {
        Triple(state.conversationId, state.messages.size, lastMessageId)
    }
    // [turnPage] reads nothing but each message's role and steer flag, so this key says everything
    // its answer can depend on.
    // **轮数总数要按磁盘上的真实值报**（#30）：`state.messages` 现在只是"最近 N 轮"这个窗口，
    // 用它算出来的 `turns` 就等于窗口里的轮数 ⇒ `earlier` 恒为 0 ⇒ 「加载更早」不出现、
    // 而且「第 N 轮」永远显示成第 1 轮（用户能直接看见的错）。
    // 总数来自落盘 meta 的 `turnCount`（由 ChatStore 维护，**是轮数不是条数**）。
    val heldHead = heldEarlierHead.value
    val page = remember(rowsKey, shownTurns, state.turnCount, heldHead) {
        // A restored window can ask for more turns than are currently loaded. Keep
        // the on-disk prepend outside the displayed suffix until paging commits it.
        val messages = state.messages
        var heldFrom = 0
        if (heldHead != null && messages.firstOrNull() !== heldHead) {
            for (index in messages.indices) {
                if (messages[index] === heldHead) {
                    heldFrom = index
                    break
                }
            }
        }
        val drawn = if (heldFrom == 0) turnPage(messages, shownTurns) else {
            val suffix = turnPage(messages.subList(heldFrom, messages.size), shownTurns)
            suffix.copy(from = heldFrom + suffix.from)
        }
        if (state.turnCount > drawn.turns) drawn.withTotal(state.turnCount) else drawn
    }
    // Tool-only assistant turns carry no text of their own, so their tool calls are
    // folded into the bubble above them instead of standing alone in the transcript.
    // Only the branch the user picked is drawn; the other answers stay on disk.
    // liveRunId is a key AND a grouping exclusion: the rounds of the run still streaming are
    // already in `messages` (every event is appended there as it lands), so without
    // this exclusion groupRows drew them as their own settled bubble beside the live one.
    // Their payload is built only by the live row. The exclusion makes the settle frame atomic: the
    // rounds leave the stored list in the same state update that empties liveParts.
    // The transcript itself is keyed by [ChatUiState.messagesRevision], not by the list: `remember`
    // compares keys with `equals`, and a message carries its screenshot as base64 — keyed on the
    // list, every recomposition walked the whole conversation (twelve times a second while an
    // answer streams). The revision is stamped by the view model at the one point every publish
    // goes through, so an edit to a message in the middle of the transcript still lands here.
    // **转录形状 token**：`visible` 每到这些输入变化就重建一次，下游派生只需要知道
    // 「重建过没有」。原来它们直接拿 `visible` 当 `remember` 的键 —— 而 `remember` 比较键用
    // `equals`，即每次重组都要把**每一行的正文、思考、工具输出、图片 base64 深比较一遍**
    // （`StoredMessage`/`Part` 都是 data class，行也是每拍新建的，引用短路的便宜都吃不到）。
    // 流式期每秒几十拍、一页十几轮 ⇒ 主线程上白跑的字符比较。换成这个 token：键仍是原来那几项
    // （标量 + 小 Map），比较是引用相等，真实重建才换新实例。
    val visibleShape = remember(
        state.conversationId,
        state.messagesRevision,
        page,
        state.activeRuns,
        state.runningHere,
        state.liveRunId,
    ) { Any() }
    val viewportCache = remember { ConversationViewportCache() }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val fontScale = LocalDensity.current.fontScale
    val bodyFontSize = MaterialTheme.typography.bodyMedium.fontSize.value
    val geometry = remember(screenWidthDp, fontScale, bodyFontSize) {
        Triple(screenWidthDp, fontScale, bodyFontSize)
    }
    val viewport = viewportCache.get(state, openingBookmark, shownTurns, geometry, positionStorageReady)
    val listState = viewport.listState
    val projected = remember(visibleShape) {
        viewport.projectRows(state, page.from.coerceIn(0, state.messages.size))
    }
    val visible = projected.rows
    val rowKeys = projected.keys
    val rowKeyIndices = projected.keyIndices

    // Markdown preparation is cached by message; navigation reads LazyList's own layout.
    // Per-row state publishes preparation without invalidating unrelated messages.
    val rowDocuments = viewport.rowDocuments
    val visibleIds = remember(visibleShape) {
        val ids = HashSet<String>(maxOf((visible.size * 4 + 2) / 3, 4))
        for (i in 0 until visible.size) ids.add(visible[i].message.id)
        ids
    }
    val lastSyncedProjected = remember(viewport) { arrayOfNulls<ViewportTranscriptRows>(1) }
    SideEffect {
        if (lastSyncedProjected[0] !== projected) {
            lastSyncedProjected[0] = projected
            viewport.transcriptRows = projected
            rowDocuments.retainRows(visibleIds)
        }
    }
    val navigationToken = remember(state.conversationId) { intArrayOf(0) }
    val navigationJob = remember(state.conversationId) { arrayOfNulls<Job>(1) }
    DisposableEffect(navigationJob) {
        onDispose { navigationJob[0]?.cancel() }
    }
    // 回执（落盘的 system 消息）**内联画在它那一轮后面**（用户：「一轮错误就跟在一轮后面」）——
    // MessageRow 的分发里画（Roles.SYSTEM → FailureReceiptRow）。这里只取一遍供去重：同文案的
    // 实时行不再画，一次失败只通知一次（用户报的「两个提醒」）。
    val receipts = remember(state.conversationId, state.messagesRevision, page) {
        val messages = state.messages
        val start = page.from.coerceIn(0, messages.size)
        var list: ArrayList<StoredMessage>? = null
        for (i in start until messages.size) {
            val message = messages[i]
            if (message.role == Roles.SYSTEM) {
                if (list == null) list = ArrayList(2)
                list.add(message)
            }
        }
        list ?: emptyList()
    }
    // 没有回执的失败（发送阶段错误等）的实时行，画在最后一轮下面。去重见 [isSameFailure]：
    // 只按完全相等比会漏，同一次失败被两条路径各写一遍时屏幕上是两张提示。
    val errorLine = remember(state.error, receipts) {
        val err = state.error ?: return@remember false
        for (index in receipts.indices) {
            if (isSameFailure(receipts[index].text, err)) return@remember false
        }
        true
    }
    // The 「加载更早」 line sits above the transcript as an item of its own, so every row
    // below it is one item further down than its place in [visible].
    val rowOffset = if (page.hasEarlier) 1 else 0
    // The live card (with its progress caption inside) is one item; the error line and the
    // 「加载更早」 line are items of their own. 底锚下这个数只用于「有没有内容」与插入回底。
    // 槽位账本走纯函数（`ListSlots`，带单测）：这两个数原来是**各写一遍**的，而且已经数得不一致
    // —— `feedPrefix` 数了「压缩中」那一行、`itemCount` 没数。今天少一项只影响 `<= 0` 这类判据，
    // 但列表以后再加一行，另一处必然漏（这条链路已经出过三次同类事故）。
    val slots = ListSlots.of(
        hasLiveCard = live || state.runningHere,
        runningHere = state.runningHere,
        compressing = state.compressingSince > 0L,
        hasErrorLine = errorLine,
        visibleRows = visible.size,
        hasLoadEarlier = page.hasEarlier,
    )
    val itemCount = slots.total

    // The user's own messages are the landmarks of a conversation, so the status line can
    // say "turn 2 of 5" and jump between them without the engine knowing anything about it.
    // Steered lines ride inside the turn they steer, so counting them would draw one
    // landmark per interjection — a question plus two steers is still one turn.
    // The indices are visible coordinates with [rowOffset] included; [fedIndexOf] turns them
    // into the bottom-anchored list's feed indices when the strip jumps. The drawn turns are
    // the tail of the conversation, which is why the labels that name them are numbered from
    // [TurnPage.earlier] rather than from one.
    // Keyed on the drawn rows' shape rather than on the rows: this walk reads each row's role and
    // steer flag and nothing else, while `remember(visible, …)` would compare every row — and a
    // row carries its message, screenshot and all. The two ids catch a list that was rebuilt with
    // the same length but different ends (a branch switch, a paged window that moved).
    val turnIndices = remember(
        visible.size,
        visible.firstOrNull()?.message?.id,
        visible.lastOrNull()?.message?.id,
        rowOffset,
    ) {
        val starts = ArrayList<Int>(visible.size / 2 + 1)
        for (i in 0 until visible.size) {
            val message = visible[i].message
            if (message.role == Roles.USER && !message.steer) {
                starts.add(i + rowOffset)
            }
        }
        // **一行用户消息都没认出来时不能留空**：`TurnMarks.current` 见到空表就直接
        // `return newest` ⇒ "当前轮"恒等于最新那一轮 ⇒ 条数永远 5、高亮永远在最下面、
        // 点条也全错位（三种反馈同因）。宁可退化成一"行"一轮，也不能让整条导航条失效。
        if (starts.isEmpty()) List(visible.size) { it + rowOffset } else starts
    }
    // Keep the scrubber's legacy reverse coordinate, while physical rows are chronological.
    // Temporary rows are now at the end; only load-earlier precedes stored messages.
    val feedPrefix = slots.feedPrefix

    // **不在 ChatScreen 组合体里读 `.value`**（issue #26 原因一）：`firstVisibleItemIndex` 滚动时
    // 每跨一个 item 就变一次，一旦在这里读，整个 ChatScreen（1600 行、几十个 Composable 调用）
    // 就要重跑一遍。把读取推迟到 `TurnScrubber` 内部（见下面 `current = { … }`），
    // 跨边界时只有导航条自己重组。用 `remember` 持有 State 对象而不是 `by` —— `by` 一取就立刻读了。
    // Derive the turn itself: crossing assistant/tool rows within a turn should not
    // invalidate the rail. All changing window inputs are keys, never scroll values.
    val currentReadingTurn = remember(
        listState, turnIndices, rowOffset, visible.size, page.drawn, page.turns, live,
    ) {
        derivedStateOf(structuralEqualityPolicy()) {
            TurnMarks.readingTurn(listState, page, turnIndices, if (live) rowOffset + visible.size else null)
        }
    }

    // Which compression records belong under which row. A record names the first and last
    // message it folded away, so it is drawn under the row that holds that last message —
    // the place in the transcript where the model stopped seeing the conversation verbatim.
    // Placement reads each message ID and every folded round ID. visibleShape changes
    // whenever those rows are rebuilt; checkpoint inputs are replaced as a whole.
    val checkpointsByRow =
        if (state.checkpoints.isEmpty()) emptyMap() else remember(IdentityKey(state.checkpoints), visibleShape) {
            placeCheckpoints(visible, state.checkpoints)
        }
    val runElapsed = remember(state.conversationId, state.messagesRevision, page) {
        runElapsedById(state.messages.subList(page.from.coerceIn(0, state.messages.size), state.messages.size))
    }

    return remember(
        displayedChat,
        windowState,
        heldEarlierHead,
        IdentityKey(messagePositions),
        shownTurns,
        rowsKey,
        page,
        visibleShape,
        viewport,
        rowDocuments,
        navigationToken,
        navigationJob,
        errorLine,
        rowOffset,
        slots,
        IdentityKey(turnIndices),
        currentReadingTurn,
        IdentityKey(checkpointsByRow),
        IdentityKey(runElapsed),
    ) {
        ChatTranscriptProjection(
            displayedChat = displayedChat,
            windowState = windowState,
            heldEarlierHead = heldEarlierHead,
            messagePositions = messagePositions,
            shownTurns = shownTurns,
            rowsKey = rowsKey,
            page = page,
            visibleShape = visibleShape,
            visible = visible,
            rowKeys = rowKeys,
            rowKeyIndices = rowKeyIndices,
            viewport = viewport,
            rowDocuments = rowDocuments,
            navigationToken = navigationToken,
            navigationJob = navigationJob,
            errorLine = errorLine,
            rowOffset = rowOffset,
            slots = slots,
            turnIndices = turnIndices,
            currentReadingTurn = currentReadingTurn,
            checkpointsByRow = checkpointsByRow,
            runElapsed = runElapsed,
        )
    }
}

package com.suixing.agent.ui.chat

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest

/** One scroll policy for one conversation. Durable positions belong to ConversationViewport. */
@androidx.compose.runtime.Stable
class ChatScroll internal constructor(
    internal val listState: LazyListState,
    val conversationId: String,
    initialFollowing: Boolean,
) {
    var stickToBottom by mutableStateOf(initialFollowing)
    internal var allowBottomResume by mutableStateOf(true)
    internal var restoring by mutableStateOf(true)
    /** 导航请求编号与目标轮号，旧请求结束时只能清除自己的高亮。 */
    internal var pendingTurn by mutableStateOf<Pair<Int, Int>?>(null)
    internal var nestedScrolling by mutableStateOf<() -> Boolean>({ false })
    /** Event identity for late selection cleanup; not observed by composition. */
    internal var latestRequestGeneration = 0L
    val atBottom by derivedStateOf { !listState.canScrollForward }
    internal suspend fun toBottom() = listState.pinToBottom()

    internal fun beginLatestGlide(token: Int, latest: Int, reading: Int) {
        // 末轮轮首到回复末尾只移动正文，保留已亮起的刻度。跨轮时仍跟随列表。
        pendingTurn = if ((pendingTurn?.second ?: reading) == latest) token to latest else null
        allowBottomResume = true
        stickToBottom = true
        restoring = true
    }

    internal fun finishTurnNavigation(token: Int) {
        if (pendingTurn?.first == token) pendingTurn = null
    }
}

/** A normal transcript anchors readers at its top; only explicit following seeks the end. */
internal const val TRANSCRIPT_END_OFFSET = Int.MAX_VALUE / 2
internal suspend fun LazyListState.pinToBottom() {
    val last = layoutInfo.totalItemsCount - 1
    if (last >= 0) scrollToItem(last, TRANSCRIPT_END_OFFSET)
}

/**
 * Forces the transcript to its newest item under [MutatePriority.UserInput], preempting any
 * in-flight fling or default scroll, and drives [scrollBy] if [canScrollForward] remains true.
 */
internal suspend fun LazyListState.pinToBottomForced(
    expectedItemCount: Int = layoutInfo.totalItemsCount,
) {
    scroll(MutatePriority.UserInput) {
        val last = maxOf(layoutInfo.totalItemsCount, expectedItemCount) - 1
        if (last >= 0) {
            LazyLayoutScrollScope(this@pinToBottomForced, this).snapToItem(last, TRANSCRIPT_END_OFFSET)
        }
        var attempts = 0
        while (canScrollForward && attempts < 8) {
            attempts++
            val consumed = scrollBy(100_000f)
            if (consumed <= 0f) break
        }
    }
}

@Composable
fun rememberChatScroll(
    listState: LazyListState,
    autoFollow: Boolean,
    pressedNow: () -> Boolean,
    guardNow: () -> Boolean,
    conversationId: Any? = Unit,
    trace: (String) -> Unit = {},
    initialFollowing: Boolean = true,
    overscrollActiveNow: () -> Boolean = { false },
): ChatScroll {
    val scroll = remember(listState) { ChatScroll(listState, conversationId.toString(), initialFollowing) }
    val drawer = LocalDrawerGestureState.current
    val drawerGenerationAtMount = remember(scroll, drawer) { drawer?.gestureGeneration }
    LaunchedEffect(scroll, drawer) {
        if (drawer == null) return@LaunchedEffect
        snapshotFlow {
            val readingBehind = drawer.homeShieldActive && !scroll.stickToBottom
            (drawer.gestureGeneration shl 1) or if (readingBehind) 1L else 0L
        }.collect { packed ->
            val generation = packed ushr 1
            val readingBehindDrawer = (packed and 1L) != 0L
            // Drawer/IME geometry cannot turn reading into following. The next vertical
            // transcript gesture or explicit latest request re-enables bottom resume.
            // The generation retains an open/close that finishes before the next frame.
            if (!scroll.stickToBottom && (readingBehindDrawer || generation != drawerGenerationAtMount)) {
                scroll.allowBottomResume = false
            }
        }
    }
    LaunchedEffect(listState, drawer) {
        snapshotFlow {
            !scroll.stickToBottom && drawer?.homeShieldActive != true && scroll.allowBottomResume &&
                !listState.canScrollForward && !listState.isScrollInProgress && !overscrollActiveNow() &&
                !scroll.nestedScrolling() && !scroll.restoring && !pressedNow() && !guardNow()
        }.collectLatest { reachedBottom ->
            if (!reachedBottom) return@collectLatest
            val index = listState.firstVisibleItemIndex
            val drawerGeneration = drawer?.gestureGeneration
            // Keep the existing overscroll/selection settling interval.
            delay(420)
            if (!scroll.stickToBottom && drawer?.gestureGeneration == drawerGeneration && scroll.allowBottomResume &&
                !listState.canScrollForward && !listState.isScrollInProgress && !overscrollActiveNow() &&
                !scroll.nestedScrolling() && !scroll.restoring && !pressedNow() && !guardNow() &&
                listState.firstVisibleItemIndex == index) {
                scroll.stickToBottom = true
                trace("stick=true reason=reached-bottom")
            }
        }
    }
    return scroll
}

package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState

/**
 * 导航条「当前是第几轮」的换算。
 *
 * 坐标两层：`visible[i]` 是存储行正序；喂序下标 = `feedPrefix + (size - 1 - i)`；
 * `turnIndices` 用"可见坐标 + rowOffset"。比较前必须先把 `firstVisible` 倒回可见坐标再补
 * `rowOffset` —— 漏前者跳到下一轮，漏后者偏一行，都不报错。
 */

internal object TurnMarks {

    fun readingTurn(list: LazyListState, page: TurnPage, starts: List<Int>, liveStart: Int?): Int {
        // At the end several short turns can share the viewport above the latest reply.
        if (!list.canScrollForward) return page.turns.coerceAtLeast(1)
        val layout = list.layoutInfo
        val items = layout.visibleItemsInfo
        if (!list.canScrollBackward && items.isNotEmpty()) return page.earlier + 1
        // Match the transcript's visual bottom, including the space reserved for the composer.
        val last = items.lastOrNull()
        if (last != null && last.index == layout.totalItemsCount - 1 &&
            navigationEndAlignmentError(last.offset, last.size, layout.afterContentPadding, layout.viewportEndOffset) <=
                TRANSCRIPT_BOTTOM_TOLERANCE_PX
        ) return page.turns.coerceAtLeast(1)
        val row = rowAtProbe(items, probeOffset(layout.viewportStartOffset, layout.viewportEndOffset))
        if (liveStart != null && row >= liveStart) return page.turns.coerceAtLeast(1)
        return currentAtRow(row, starts, page.drawn, page.turns)
    }

    fun probeOffset(viewportStart: Int, viewportEnd: Int): Float =
        viewportStart + (viewportEnd - viewportStart) * PROBE_FRACTION

    /** Visible items in the chronological chat list are ordered by vertical offset. */
    fun rowAtProbe(items: List<LazyListItemInfo>, probe: Float): Int {
        if (items.isEmpty()) return 0
        var low = 0
        var high = items.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (items[middle].offset <= probe) low = middle + 1 else high = middle
        }
        return items[(low - 1).coerceAtLeast(0)].index
    }

    /** Native normal-list offsets: a negative scroll offset places the item below its start. */
    fun navigationScrollOffset(viewportStart: Int, viewportEnd: Int): Int =
        -kotlin.math.floor(probeOffset(viewportStart, viewportEnd).toDouble()).toInt()

    /** Main list indices are chronological and include the load-earlier row. */
    fun currentAtRow(
        physicalIndex: Int,
        turnIndices: List<Int>,
        drawnTurns: Int,
        totalTurns: Int,
    ): Int {
        val newest = totalTurns.coerceAtLeast(1)
        if (turnIndices.isEmpty() || drawnTurns <= 0) return newest
        // Starts are chronological. Upper-bound search avoids walking every loaded
        // turn when the reader is near the oldest end of a long conversation.
        var low = 0
        var high = turnIndices.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (turnIndices[middle] <= physicalIndex) low = middle + 1 else high = middle
        }
        val inWindow = (low - 1).coerceAtLeast(0)
        val oldest = (totalTurns - drawnTurns + 1).coerceAtLeast(1)
        return (oldest + inWindow).coerceIn(1, newest)
    }

    /**
     * @param firstVisibleFed `/…/` 喂序里的首可见项下标（0 = 最底 = 最新）
     * @param feedPrefix 喂序前缀（临时行数）
     * @param visibleSize 存储行数
     * @param rowOffset 「加载更早」行存在时 1，否则 0
     * @param turnIndices 轮首下标（**已含 rowOffset**）
     * @return 1-based 的轮次；空会话返回 1
     */
    fun current(
        firstVisibleFed: Int,
        feedPrefix: Int,
        visibleSize: Int,
        rowOffset: Int,
        turnIndices: List<Int>,
        /**
         * **已加载的轮数**（`page.drawn`）与**会话总轮数**（`page.turns`）。
         *
         * 导航条统一用**全局轮号**（1 基，最新那轮 = totalTurns）。加载的是最后 [drawnTurns] 轮，
         * 所以「窗口内第 k 轮」的全局号 = `totalTurns - drawnTurns + k`。
         */
        drawnTurns: Int,
        totalTurns: Int,
    ): Int {
        val newest = totalTurns.coerceAtLeast(1)
        if (visibleSize <= 0 || turnIndices.isEmpty()) return newest
        val lastVisible = visibleSize - 1
        // 喂序 → 可见：反置。钳到合法范围（首可见项也可能是我们的临时行）。
        val visible = (lastVisible - (firstVisibleFed - feedPrefix)).coerceIn(0, lastVisible)
        val withOffset = visible + rowOffset
        // 窗口内第几轮（1 基）
        val inWindow = turnIndices.indexOfLast { it <= withOffset }.coerceAtLeast(0) + 1
        // 窗口内 → 全局：加载的是最后 drawnTurns 轮，最旧那轮是 totalTurns - drawnTurns + 1。
        val oldestLoaded = (totalTurns - drawnTurns + 1).coerceAtLeast(1)
        return (oldestLoaded + inWindow - 1).coerceIn(1, newest)
    }

    /**
     * Fed-order row index at [PROBE_FRACTION] from top when driving a bottom-anchored single-item viewport.
     * Two passes are intentional: [total] detects short content that doesn't reach the probe line (returning 0 = newest).
     */
    fun probeFedIndex(
        offsetFromBottom: Int,
        viewport: Int,
        heightsOldestFirst: IntArray,
    ): Int {
        val n = heightsOldestFirst.size
        if (n <= 0) return 0
        val target = offsetFromBottom + (viewport * (1f - PROBE_FRACTION)).toInt()
        var total = 0
        for (i in 0 until n) {
            val h = heightsOldestFirst[i]
            if (h > 0) total += h
        }
        if (target >= total) return 0
        var acc = 0
        for (r in 0 until n) {
            val h = heightsOldestFirst[n - 1 - r]
            if (h <= 0) return r
            if (acc + h > target) return r
            acc += h
        }
        return n - 1
    }

    /** 视口内取多靠上的位置算"当前轮"（Aether 用 0.28）。 */
    const val PROBE_FRACTION = 0.28f
}

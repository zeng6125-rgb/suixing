package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [TurnMarks] 的坐标换算。
 *
 * 守两件事（两种错都只表现成"高亮位置不对"，不报错）：
 *  - **喂序 → 可见要倒置**（漏了会跳到下一轮）；
 *  - **比较时要补 rowOffset**（漏了会在一屏内偏一行）。
 */
class TurnMarksTest {

    // 4 轮：可见下标 0、3、6、9 是轮首；turnIndices 已含 rowOffset（这里 rowOffset = 0）。
    private val marks = listOf(0, 3, 6, 9)

    @Test fun `last visible reply within bottom tolerance lands on tick twelve and scrolling away releases it`() {
        val page = TurnPage(from = 0, turns = 40, drawn = 12)
        val starts = List(12) { it + 1 }
        val remaining = mutableIntStateOf(9)
        val rowCount = mutableIntStateOf(13)
        val lastTop = 900 - 80 - 46 // viewport end minus composer padding and last row height
        val items = (5..12).map { row ->
            mockk<LazyListItemInfo> {
                every { index } returns row
                every { offset } answers { lastTop - (12 - row) * 140 + remaining.intValue }
                every { size } returns if (row == 12) 46 else 140
            }
        }
        val layout = mockk<LazyListLayoutInfo> {
            every { visibleItemsInfo } returns items
            every { viewportStartOffset } returns -100
            every { viewportEndOffset } returns 900
            every { afterContentPadding } returns 80
            every { totalItemsCount } answers { rowCount.intValue }
        }
        val list = mockk<LazyListState> {
            every { layoutInfo } returns layout
            every { canScrollBackward } returns true
            every { canScrollForward } returns true
        }
        val reading = derivedStateOf { TurnMarks.readingTurn(list, page, starts, liveStart = null) }
        fun tick() = reading.value - scrubberWindow(page.turns, reading.value, page.drawn).first + 1
        assertEquals(7, tick())
        remaining.intValue = 6
        assertEquals(12, tick())
        remaining.intValue = 8
        assertEquals(12, tick())
        remaining.intValue = 9
        assertEquals(7, tick())
        remaining.intValue = 6
        assertEquals(12, tick())
        rowCount.intValue = 14
        assertEquals(7, tick())
    }

    @Test fun `manual scroll to bottom selects last tick even when probe still hits an older turn`() {
        val page = TurnPage(from = 0, turns = 40, drawn = 12)
        val starts = List(12) { it + 1 }
        val items = (7..12).map { row ->
            mockk<LazyListItemInfo> {
                every { index } returns row
                every { offset } returns 200 + (row - 7) * 120
            }
        }
        val layout = mockk<LazyListLayoutInfo> {
            every { visibleItemsInfo } returns items
            every { viewportStartOffset } returns 0
            every { viewportEndOffset } returns 1000
            every { totalItemsCount } returns 14
        }
        val list = mockk<LazyListState> {
            every { layoutInfo } returns layout
            every { canScrollBackward } returns true
            every { canScrollForward } returns true
        }
        fun tick(): Int {
            val turn = TurnMarks.readingTurn(list, page, starts, liveStart = null)
            return turn - scrubberWindow(page.turns, turn, page.drawn).first + 1
        }
        assertEquals(7, tick())
        every { list.canScrollForward } returns false
        assertEquals(12, tick())
        every { list.canScrollForward } returns true
        assertEquals(7, tick())
        every { list.canScrollForward } returns false
        every { list.canScrollBackward } returns false
        assertEquals(12, tick())
        every { list.canScrollForward } returns true
        assertEquals(1, tick())
    }

    @Test
    fun `the bottom of the feed is the newest turn`() {
        // 喂序 0 = 视觉最底。visible.size=10 ⇒ 可见下标 9 = 最后一轮。
        assertEquals(4, TurnMarks.current(0, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `scrolling up walks back through the turns`() {
        // 轮首：0→第1轮、3→第2轮、6→第3轮、9→第4轮；每轮**向后**延伸到下一个轮首之前。
        // 换算：可见 = 9 - 喂序（size=10）。
        assertEquals("喂序 0 ⇒ 可见 9 ⇒ 第 4 轮", 4, TurnMarks.current(0, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals("喂序 1 ⇒ 可见 8 ⇒ 落在第 3 轮（6..8 区间）", 3, TurnMarks.current(1, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals("喂序 2 ⇒ 可见 7 ⇒ 第 3 轮", 3, TurnMarks.current(2, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals("喂序 3 ⇒ 可见 6 ⇒ 正好第 3 轮的开头", 3, TurnMarks.current(3, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals("喂序 6 ⇒ 可见 3 ⇒ 第 2 轮", 2, TurnMarks.current(6, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals("喂序 9 ⇒ 可见 0 ⇒ 第 1 轮", 1, TurnMarks.current(9, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `the feed prefix is subtracted before the mirror`() {
        // 有 2 条临时行时，喂序 2 才是"最新那一行"。
        assertEquals(4, TurnMarks.current(2, 2, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals(3, TurnMarks.current(5, 2, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `rowOffset is added on both sides so the comparison stays aligned`() {
        // turnIndices 已含 rowOffset=1 ⇒ [1,4,7,10]；比较值也要 +1。
        val withEarlier = marks.map { it + 1 }
        assertEquals(4, TurnMarks.current(0, 0, 10, 1, withEarlier, drawnTurns = 4, totalTurns = 4))
        // 若实现漏掉 +rowOffset，喂序 3（可见 6，+1=7）会算成 4 而不是 3 —— 这条会抓到。
        assertEquals(3, TurnMarks.current(3, 0, 10, 1, withEarlier, drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `an out of range first visible is clamped`() {
        assertEquals(4, TurnMarks.current(-5, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
        assertEquals(1, TurnMarks.current(999, 0, 10, 0, marks, drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `empty conversations report the newest turn`() {
        // 没有轮首可数 ⇒ 退回最后一轮（全局号 = drawnTurns）。
        assertEquals(4, TurnMarks.current(0, 0, 0, 0, emptyList(), drawnTurns = 4, totalTurns = 4))
        assertEquals(4, TurnMarks.current(0, 0, 5, 0, emptyList(), drawnTurns = 4, totalTurns = 4))
    }

    @Test
    fun `the window's turns are numbered globally`() {
        // 会话 40 轮、窗口里只加载了最后 **4** 轮（全局 37~40）。
        // 窗口内 4 段的起点：0、3、6、9（10 行可见）。
        val window = listOf(0, 3, 6, 9)
        // 底部（喂序 0 = 最新那行）落在窗口内第 4 轮 ⇒ 全局第 40 轮。
        assertEquals(40, TurnMarks.current(0, 0, 10, 0, window, drawnTurns = 4, totalTurns = 40))
        // 顶部（喂序 9）落在窗口内第 1 轮 ⇒ 全局第 37 轮（已加载的最旧那一轮）。
        assertEquals(37, TurnMarks.current(9, 0, 10, 0, window, drawnTurns = 4, totalTurns = 40))
        // 中间两轮依次是 39、38。
        assertEquals(39, TurnMarks.current(3, 0, 10, 0, window, drawnTurns = 4, totalTurns = 40))
        assertEquals(38, TurnMarks.current(6, 0, 10, 0, window, drawnTurns = 4, totalTurns = 40))
    }
}

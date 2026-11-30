package com.suixing.agent.ui.drawer

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerRowTapTest {
    @Test fun `default long press is shorter and custom longer delays are kept`() {
        assertEquals(400L, drawerRowLongPressMillis(500L))
        assertEquals(350L, drawerRowLongPressMillis(350L))
        assertEquals(1000L, drawerRowLongPressMillis(1000L))
    }

    @Test fun `long press menu starts at the finger when there is room`() {
        val position = DrawerMenuPositionProvider(16, 4).calculatePosition(
            IntRect(84, 130, 85, 131), IntSize(400, 800), LayoutDirection.Ltr, IntSize(200, 280),
        )
        assertEquals(IntOffset(84, 135), position)
    }

    @Test fun `trailing button menu uses its right edge and flips above near the bottom`() {
        val position = DrawerMenuPositionProvider(16, 4).calculatePosition(
            IntRect(265, 530, 313, 578), IntSize(400, 800), LayoutDirection.Ltr, IntSize(200, 280),
        )
        assertEquals(IntOffset(113, 246), position)
    }

    @Test fun `menu stays inside the window when neither side fits`() {
        val position = DrawerMenuPositionProvider(16, 4).calculatePosition(
            IntRect(2, 140, 3, 141), IntSize(240, 300), LayoutDirection.Ltr, IntSize(200, 264),
        )
        assertEquals(IntOffset(16, 20), position)
    }

    @Test fun `a normal row tap can open its conversation`() {
        assertTrue(drawerRowTapCanContinue(consumed = false, travel = 0f, touchSlop = 8f))
    }

    @Test fun `menu button consumed down cannot start a row tap`() {
        assertFalse(drawerRowTapCanContinue(consumed = true, travel = 0f, touchSlop = 8f))
    }

    @Test fun `child consuming the release cancels the pending row click`() {
        assertTrue(drawerRowTapCanContinue(consumed = false, travel = 0f, touchSlop = 8f))
        assertFalse(drawerRowTapCanContinue(consumed = true, travel = 0f, touchSlop = 8f))
    }

    @Test fun `child taking over movement cancels the row even below touch slop`() {
        assertFalse(drawerRowTapCanContinue(consumed = true, travel = 2f, touchSlop = 8f))
    }

    @Test fun `small unconsumed finger movement remains a tap`() {
        assertTrue(drawerRowTapCanContinue(consumed = false, travel = 2f, touchSlop = 8f))
        assertTrue(drawerRowTapCanContinue(consumed = false, travel = 8f, touchSlop = 8f))
    }

    @Test fun `dragging beyond touch slop stays with the list or drawer`() {
        assertFalse(drawerRowTapCanContinue(consumed = false, travel = 9f, touchSlop = 8f))
    }
}

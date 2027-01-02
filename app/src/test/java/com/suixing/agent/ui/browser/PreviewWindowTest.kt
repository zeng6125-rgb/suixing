package com.suixing.agent.ui.browser

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewWindowTest {
    private val available = IntSize(560, 900)
    private val window = IntSize(420, 410)

    @Test fun `preview starts at the top right and a drag cannot bury its controls`() {
        assertEquals(IntOffset(140, 0), previewPosition(available, window, Offset.Zero))
        assertEquals(IntOffset(60, 200), previewPosition(available, window, Offset(-80f, 200f)))
        assertEquals(IntOffset(0, 490), previewPosition(available, window, Offset(-800f, 800f)))
        assertEquals(IntOffset(140, 0), previewPosition(available, window, Offset(300f, -100f)))
    }

    @Test fun `keyboard and composer changes clamp the window and preserve the requested position`() {
        val drag = Offset(-40f, 380f)
        assertEquals(IntOffset(100, 60), previewPosition(IntSize(560, 470), window, drag))
        assertEquals(IntOffset(100, 380), previewPosition(available, window, drag))
        assertEquals(IntOffset(340, 380), previewPosition(available, IntSize(180, 78), drag))
    }
}

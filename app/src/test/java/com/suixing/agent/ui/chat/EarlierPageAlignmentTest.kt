package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EarlierPageAlignmentTest {
    private fun fakeItem(key: Any, index: Int, offset: Int): LazyListItemInfo =
        object : LazyListItemInfo {
            override val index: Int = index
            override val key: Any = key
            override val offset: Int = offset
            override val size: Int = 100
        }

    @Test fun `page placement keeps the same key and offset when the earliest visible row was regrouped`() {
        val visible = listOf(
            fakeItem("load-earlier", index = 0, offset = -18),
            fakeItem("msg-10", index = 1, offset = 126),
            fakeItem("msg-11", index = 2, offset = 240),
        )
        val incoming = mapOf<Any, Int>("msg-11" to 25)
        assertEquals(EarlierPageTarget(25, -240, "msg-11"), earlierPageTarget(visible, incoming::get))
    }

    @Test fun `capture returns null when only header is visible`() {
        val visible = listOf(fakeItem("load-earlier", index = 0, offset = 0))
        assertNull(earlierPageTarget(visible) { null })
    }
}

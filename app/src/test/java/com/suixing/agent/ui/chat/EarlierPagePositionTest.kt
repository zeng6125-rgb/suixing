package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EarlierPagePositionTest {
    private data class Item(
        override val key: Any,
        override val offset: Int,
        override val index: Int = 0,
        override val size: Int = 100,
        override val contentType: Any? = null,
    ) : LazyListItemInfo

    @Test fun `paging header is not the reading anchor`() {
        val visible = listOf(Item("load-earlier", 0), Item("message", 60, 1))
        assertEquals(EarlierPageTarget(25, -60, "message"),
            earlierPageTarget(visible, mapOf<Any, Int>("message" to 25)::get))
    }

    @Test fun `partly clipped message keeps its scroll offset sign`() {
        assertEquals(EarlierPageTarget(17, 84, "message"),
            earlierPageTarget(listOf(Item("message", -84, 3)), mapOf<Any, Int>("message" to 17)::get))
    }

    @Test fun `a message entirely under the top padding cannot anchor the visible transcript`() {
        val visible = listOf(Item("hidden", -104), Item("reading", 12))
        val incoming = mapOf<Any, Int>("hidden" to 26, "reading" to 27)
        assertEquals(EarlierPageTarget(27, -12, "reading"), earlierPageTarget(visible, incoming::get))
    }

    @Test fun `last page header removal need not increase total item count`() {
        val visible = listOf(Item("load-earlier", -15), Item("message", 45, 1))
        // One added row replaces the header, so the total count is unchanged.
        assertEquals(EarlierPageTarget(1, -45, "message"),
            earlierPageTarget(visible, mapOf<Any, Int>("message" to 1)::get))
    }

    @Test fun `tail status changes cannot shift the message target`() {
        val visible = listOf(Item("message", -32, 1), Item("error", 200, 2))
        assertEquals(EarlierPageTarget(9, 32, "message"),
            earlierPageTarget(visible, mapOf<Any, Int>("message" to 9)::get))
    }

    @Test fun `current viewport at commit wins over where reading started`() {
        val incoming = mapOf<Any, Int>("first" to 8, "later" to 9)
        assertEquals(EarlierPageTarget(8, 12, "first"), earlierPageTarget(listOf(Item("first", -12)), incoming::get))
        assertEquals(EarlierPageTarget(9, 40, "later"), earlierPageTarget(listOf(Item("later", -40)), incoming::get))
    }

    @Test fun `a removed row falls back to the next surviving visible message`() {
        assertEquals(EarlierPageTarget(4, -90, "kept"), earlierPageTarget(
            listOf(Item("removed", -10), Item("kept", 90)), mapOf<Any, Int>("kept" to 4)::get))
        assertNull(earlierPageTarget(listOf(Item("load-earlier", 0))) { null })
    }

    @Test fun `disk page waits for both state projection and expanded window`() {
        val head = StoredMessage(id = "same", role = Roles.USER, text = "newer")
        val older = head.copy(text = "older") // Repeated legacy IDs are valid.
        val reveal = EarlierPageReveal(24, head)
        assertFalse(reveal.isReady(12, older))
        assertFalse(reveal.isReady(24, head))
        assertFalse(reveal.isReady(24, null))
        assertTrue(reveal.isReady(24, older))
    }

    @Test fun `memory page needs no disk publication`() {
        val reveal = EarlierPageReveal(24, null)
        assertFalse(reveal.isReady(12, null))
        assertTrue(reveal.isReady(24, null))
    }

    @Test fun `removed boundary time label shifts target scroll offset on frame 1`() {
        val visible = listOf(Item("load-earlier", 0, 0), Item("message", 180, 1))
        val target = earlierPageTarget(
            visibleItems = visible,
            incomingIndex = mapOf<Any, Int>("message" to 25)::get,
            removedTopInset = { key, _ -> if (key == "message") 84 else 0 },
        )
        assertEquals(EarlierPageTarget(25, -264, "message"), target)
        assertEquals(-264, earlierPageScrollOffset(180, oldShowTimeLabel = true, newShowTimeLabel = false, topInsetPx = 84))
        assertEquals(-180, earlierPageScrollOffset(180, oldShowTimeLabel = true, newShowTimeLabel = true, topInsetPx = 84))
        assertEquals(-180, earlierPageScrollOffset(180, oldShowTimeLabel = false, newShowTimeLabel = false, topInsetPx = 84))
    }

    @Test fun `earlierPageWarmRows warms ten rows above and three rows below anchor`() {
        val rows = (0 until 30).toList()
        assertEquals((10..23).toList(), earlierPageWarmRows(rows, 20))
        assertEquals((0..5).toList(), earlierPageWarmRows(rows, 2))
        assertEquals((18..29).toList(), earlierPageWarmRows(rows, 28))
        assertEquals(emptyList<Int>(), earlierPageWarmRows(emptyList<Int>(), 0))
    }

    @Test fun `earlierPageWarmOrder puts rows immediately above anchor last for LRU recency`() {
        val rows = (0 until 30).toList()
        val ordered = earlierPageWarmOrder(rows, 20)
        assertEquals(earlierPageWarmRows(rows, 20).toSet(), ordered.toSet())
        assertEquals(earlierPageWarmRows(rows, 20).size, ordered.size)
        // Below-anchor rows first (furthest to anchor), then above-anchor rows ending at anchor - 1.
        assertEquals(listOf(23, 22, 21, 20, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19), ordered)
        assertEquals(listOf(3, 2, 1, 0), earlierPageWarmOrder(rows, 0))
        assertEquals(emptyList<Int>(), earlierPageWarmOrder(emptyList<Int>(), 0))
    }

    @Test fun `RowMarkdownCache isRowPrepared detects documents evicted to emptyMap`() {
        val longText = "a".repeat(500)
        val row = ChatRow(
            message = StoredMessage(id = "earlier-1", role = Roles.ASSISTANT, text = longText),
            showTimeLabel = false,
            parts = listOf(Part.Text(longText)),
        )
        val cache = RowMarkdownCache()
        assertFalse(cache.isRowPrepared(row))
        cache.publish(row.message.id, mapOf(longText to listOf(com.suixing.agent.ui.chat.markdown.MdBlock.Paragraph(longText))))
        assertTrue(cache.isRowPrepared(row))
        // retainDocuments resets excluded entries to emptyMap() rather than null; isRowPrepared must catch it.
        cache.retainDocuments(setOf("other-visible-row"))
        assertEquals(emptyMap<String, List<com.suixing.agent.ui.chat.markdown.MdBlock>>(), cache.peek(row.message.id))
        assertFalse(cache.isRowPrepared(row))
    }

    @Test fun `RowMarkdownCache retentionPaused protects pre-warmed earlier rows until resumed`() {
        val longText = "b".repeat(500)
        val row = ChatRow(
            message = StoredMessage(id = "earlier-paused", role = Roles.ASSISTANT, text = longText),
            showTimeLabel = false,
            parts = listOf(Part.Text(longText)),
        )
        val cache = RowMarkdownCache()
        val blocks = listOf(com.suixing.agent.ui.chat.markdown.MdBlock.Paragraph(longText))
        cache.retentionPaused = true
        cache.publish(row.message.id, mapOf(longText to blocks))
        cache.retainDocuments(setOf("old-visible-row"))
        cache.retainRows(setOf("old-visible-row"))
        assertTrue(cache.isRowPrepared(row))
        assertEquals(blocks, cache.peek(row.message.id)?.get(longText))

        cache.retentionPaused = false
        cache.retainDocuments(setOf("old-visible-row"))
        assertFalse(cache.isRowPrepared(row))
    }
}

package com.suixing.agent.ui.chat

import com.suixing.agent.ui.chat.markdown.SettledBlocks
import com.suixing.agent.ui.chat.markdown.MessageSegment
import com.suixing.agent.ui.chat.markdown.parseMarkdown
import com.suixing.agent.ui.chat.markdown.prepareMarkdownTexts
import com.suixing.agent.ui.chat.markdown.splitImageSegments
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportPreparationTest {
    @Test fun `image prose preparation uses the exact text segments rendered around the image`() = runBlocking {
        val before = "viewport image before\n\n".repeat(100)
        val after = "viewport image after\n\n".repeat(100)
        val text = before + "![preview](https://example.com/image.png)" + after
        val rendered = splitImageSegments(text).filterIsInstance<MessageSegment.Text>().map { it.text }
        val requested = markdownTextsToPrepare(listOf(Part.Text(text)), null)!!
        val prepared = prepareMarkdownTexts(requested)
        assertEquals("full-source keys cannot satisfy the two rendered MarkdownText children", rendered.toSet(), prepared.keys)
        for (segment in rendered) assertEquals(parseMarkdown(segment), prepared[segment])
        assertEquals(null, markdownTextsToPrepare(listOf(Part.Text(text)), prepared))
        assertEquals(rendered, markdownTextsToPrepare(listOf(Part.Text(text)), mapOf(text to Unit)))
    }

    @Test fun `top anchored windows only read nearby chronological rows`() {
        val rows = CountingRows(1_000_000)
        assertEquals((499_995..500_005).toList(), nearbyViewportRows(rows, 1, 500_000, 500_002,
            reverseLayout = false).toList())
        assertEquals(11, rows.reads)
        assertEquals((0..3).toList(), nearbyViewportRows((0..9).toList(), 1, 0, 0,
            reverseLayout = false))
    }

    @Test fun `legacy bottom offsets convert to the same physical row top`() {
        val height = 2_000
        val readingHeight = 600
        for (oldOffset in listOf(0, 100, 700, 1_800)) {
            val topOffset = legacyReadingOffset(oldOffset, height, readingHeight)
            assertEquals(readingHeight + oldOffset - height, -topOffset)
        }
        assertEquals(-500, legacyReadingOffset(0, 100, 600))
    }

    @Test fun `old bookmarks decode with a legacy offset and new bookmarks keep their orientation`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString<com.suixing.agent.data.ViewportBookmark>(
            """{"conversationId":"chat","offset":700,"followLatest":false}""")
        assertEquals(false, old.topAnchored)
        val current = old.copy(topAnchored = true, offset = 123)
        assertEquals(current, json.decodeFromString<com.suixing.agent.data.ViewportBookmark>(
            json.encodeToString(com.suixing.agent.data.ViewportBookmark.serializer(), current)))
    }

    @Test fun `opening at newest only reads the four adjacent rows`() {
        val rows = CountingRows(1_000_000)
        assertEquals(listOf(999_996, 999_997, 999_998, 999_999),
            openingViewportRows(rows, rows.lastIndex).toList())
        assertEquals(4, rows.reads)
    }

    @Test fun `historical opening preserves order and a seven row bound`() {
        val rows = CountingRows(1_000_000)
        assertEquals((499_997..500_003).toList(), openingViewportRows(rows, 500_000).toList())
        assertEquals(7, rows.reads)
        assertEquals(listOf(0, 1, 2, 3), openingViewportRows(rows, 0))
    }

    @Test fun `reverse feed translates prefix and margin to ascending transcript order`() {
        val rows = CountingRows(100)
        assertEquals((85..95).toList(), nearbyViewportRows(rows, feedPrefix = 2,
            firstVisible = 10, lastVisible = 12).toList())
        assertEquals(11, rows.reads)
    }

    @Test fun `live prefix and earlier footer clamp at transcript boundaries`() {
        val rows = (0 until 100).toList()
        assertEquals((94..99).toList(), nearbyViewportRows(rows, 3, 0, 4))
        assertEquals((0..2).toList(), nearbyViewportRows(rows, 3, 104, 105))
        assertTrue(nearbyViewportRows(rows, 3, 200, 201).isEmpty())
        assertTrue(nearbyViewportRows(rows, 3, 20, 10).isEmpty())
    }

    @Test fun `empty conversation and obsolete historical anchor stay bounded`() {
        assertTrue(openingViewportRows(emptyList<Int>(), 0).isEmpty())
        assertTrue(nearbyViewportRows(emptyList<Int>(), 0, 0, 0).isEmpty())
        assertEquals(listOf(0, 1, 2, 3), openingViewportRows((0..9).toList(), -1))
        assertEquals(listOf(6, 7, 8, 9), openingViewportRows((0..9).toList(), 100))
    }

    @Test fun `a missing row cache submits every text part including short text`() {
        val longText = "x".repeat(SettledBlocks.MIN_CHARS)
        val parts = listOf(
            Part.Thinking("thinking", 0, 0),
            Part.Text("short"),
            Part.Text(longText),
            Part.Trace("retry"),
        )

        assertEquals(listOf("short", longText), markdownTextsToPrepare(parts, current = null))
        assertEquals(emptyList<String>(), markdownTextsToPrepare(parts.filterNot { it is Part.Text }, current = null))
    }

    @Test fun `cached settled text avoids collection and short uncached text does not invalidate it`() {
        val settledText = "x".repeat(SettledBlocks.MIN_CHARS)
        val shortText = "short"
        val parts = listOf(Part.Text(shortText), Part.Thinking("thinking", 0, 0), Part.Text(settledText))

        assertEquals(null, markdownTextsToPrepare(parts, mapOf(settledText to Unit)))
        assertEquals(
            null,
            markdownTextsToPrepare(
                listOf(Part.Text("x".repeat(SettledBlocks.MIN_CHARS - 1))),
                emptyMap<String, Unit>(),
            ),
        )
    }

    @Test fun `a cache miss collects all row text including cached and short parts`() {
        val missingText = "x".repeat(SettledBlocks.MIN_CHARS)
        val cachedText = "y".repeat(SettledBlocks.MIN_CHARS)
        val shortText = "short"
        val parts = listOf(
            Part.Text(shortText),
            Part.Text(cachedText),
            Part.Trace("retry"),
            Part.Text(missingText),
        )

        assertEquals(
            listOf(shortText, cachedText, missingText),
            markdownTextsToPrepare(parts, mapOf(cachedText to Unit)),
        )
    }

    @Test fun `imageSegmentsToPrepare preserves cached map identity when markers match and detects duplicates or removals`() {
        val first = "prefix ![one](https://example.com/1.png) suffix"
        val second = "prefix ![two](https://example.com/2.png) suffix"
        val cachedFirst = mapOf(first to splitImageSegments(first))
        assertSame(cachedFirst, imageSegmentsToPrepare(listOf(Part.Text(first)), cachedFirst))
        assertEquals(emptyMap<String, List<MessageSegment>>(), imageSegmentsToPrepare(listOf(Part.Text("plain")), cachedFirst))

        val cachedBoth = mapOf(first to splitImageSegments(first), second to splitImageSegments(second))
        assertSame(cachedBoth, imageSegmentsToPrepare(listOf(Part.Text(first), Part.Text(second)), cachedBoth))
        assertEquals(
            setOf(first),
            imageSegmentsToPrepare(listOf(Part.Text(first), Part.Text(first)), cachedBoth).keys,
        )
    }

    @Test fun `planRowMarkdown separates cached, settled-ready, short-ready, and cold rows`() {
        val longA = "settled paragraph ".repeat(40)
        val longB = "cold paragraph ".repeat(40)
        val blocksA = parseMarkdown(longA)
        val cachedDocs = mapOf(longA to blocksA)

        assertSame(
            RowMarkdownPlan.Cached,
            planRowMarkdown(listOf(Part.Text("short"), Part.Text(longA)), cachedDocs, emptyMap()) {
                error("cached row must not query settled cache")
            },
        )

        val shortReady = planRowMarkdown(listOf(Part.Text("short")), null, emptyMap()) {
            error("short row must not query settled cache")
        } as RowMarkdownPlan.Ready
        assertTrue(shortReady.documents.isEmpty())

        val settledReady = planRowMarkdown(listOf(Part.Text(longA)), null, emptyMap()) { text ->
            if (text == longA) blocksA else null
        } as RowMarkdownPlan.Ready
        assertSame(blocksA, settledReady.documents[longA])

        assertSame(
            RowMarkdownPlan.NeedsBackground,
            planRowMarkdown(listOf(Part.Text(longB)), null, emptyMap()) { null },
        )
        assertSame(
            RowMarkdownPlan.NeedsBackground,
            planRowMarkdown(listOf(Part.Text("![img](https://example.com/a.png)")), cachedDocs, emptyMap()) { null },
        )
    }

    @Test fun `partial preparation sends only missing long text and keeps cached blocks`() {
        val existing = "already prepared ".repeat(40)
        val added = "new paragraph ".repeat(40)
        val removed = "removed paragraph ".repeat(40)
        val existingBlocks = parseMarkdown(existing)
        val cached = mapOf(existing to existingBlocks, removed to parseMarkdown(removed))
        val parts = listOf(Part.Text(existing), Part.Text("short"), Part.Text(added))
        val texts = requireNotNull(markdownTextsToPrepare(parts, cached))
        val row = PendingRowMarkdown("row", texts, cached, emptyMap())
        val missing = buildList { row.collectMissingTexts(this) }

        assertEquals(listOf(added), missing)
        val addedBlocks = parseMarkdown(added)
        val documents = row.documentsFrom(mapOf(added to addedBlocks))
        assertEquals(setOf(existing, added), documents.keys)
        assertSame(existingBlocks, documents[existing])
        assertSame(addedBlocks, documents[added])
    }

    private class CountingRows(override val size: Int) : AbstractList<Int>() {
        var reads = 0
        override fun get(index: Int): Int {
            check(index in 0 until size)
            reads++
            return index
        }
    }
}

package com.suixing.agent.ui.chat.markdown

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRenderPerfTest {
    @Test
    fun `CaretLayoutHolder caches caret geometry per TextLayoutResult identity`() {
        val inputLtr = mockk<TextLayoutInput> {
            every { layoutDirection } returns LayoutDirection.Ltr
        }
        val layout1 = mockk<TextLayoutResult> {
            every { lineCount } returns 2
            every { getLineEnd(1, false) } returns 12
            every { getLineForOffset(11) } returns 1
            every { getBoundingBox(11) } returns Rect(42f, 20f, 42f, 44f)
            every { getLineTop(1) } returns 20f
            every { getLineBottom(1) } returns 44f
            every { layoutInput } returns inputLtr
        }
        val inputRtl = mockk<TextLayoutInput> {
            every { layoutDirection } returns LayoutDirection.Rtl
        }
        val layout2 = mockk<TextLayoutResult> {
            every { lineCount } returns 1
            every { getLineEnd(0, false) } returns 5
            every { getLineForOffset(4) } returns 0
            every { getBoundingBox(4) } returns Rect(100f, 0f, 100f, 22f)
            every { getLineTop(0) } returns 0f
            every { getLineBottom(0) } returns 22f
            every { layoutInput } returns inputRtl
        }

        val holder = CaretLayoutHolder()
        assertEquals(null, holder())
        holder.onTextLayout(layout1)
        assertSame(layout1, holder())

        repeat(20) {
            assertTrue(holder.resolveCaret(layout1))
            assertEquals(42f, holder.caretX, 0.001f)
            assertEquals(20f, holder.caretTop, 0.001f)
            assertEquals(24f, holder.caretHeight, 0.001f)
        }
        verify(exactly = 1) { layout1.getBoundingBox(11) }

        holder.onTextLayout(layout2)
        assertTrue(holder.resolveCaret(layout2))
        assertEquals(96f, holder.caretX, 0.001f)
        assertEquals(0f, holder.caretTop, 0.001f)
        assertEquals(22f, holder.caretHeight, 0.001f)
        verify(exactly = 1) { layout2.getBoundingBox(4) }
    }

    @Test
    fun `orderedMarker caches common indices and formats larger indices`() {
        val block = MdBlock.Bullet(items = listOf("a", "b"), ordered = true, start = 1)
        assertSame(orderedMarker(block, 0), orderedMarker(block, 0))
        assertEquals("1.", orderedMarker(block, 0))
        assertEquals("2.", orderedMarker(block, 1))

        val high = MdBlock.Bullet(items = listOf("x"), ordered = true, start = 120)
        assertEquals("120.", orderedMarker(high, 0))
    }

    @Test
    fun `shared link listeners dispatch distinct urls and file paths accurately`() {
        val clickedUrls = mutableListOf<String>()
        val clickedPaths = mutableListOf<String>()
        val result = scanInlineMarkdown(
            text = "Check [first](https://a.test) and https://b.test plus /sdcard/one.txt and [two](/data/local/tmp/two.log)",
            linkColor = Color.Blue,
            onUrlClick = { clickedUrls += it },
            onPathClick = { clickedPaths += it },
        )
        val links = result.getLinkAnnotations(0, result.length).map { it.item }
        val urls = links.filterIsInstance<LinkAnnotation.Url>()
        val paths = links.filterIsInstance<LinkAnnotation.Clickable>()
        assertEquals(2, urls.size)
        assertEquals(2, paths.size)
        assertSame(urls[0].linkInteractionListener, urls[1].linkInteractionListener)
        assertSame(paths[0].linkInteractionListener, paths[1].linkInteractionListener)

        urls.forEach { it.linkInteractionListener!!.onClick(it) }
        paths.forEach { it.linkInteractionListener!!.onClick(it) }
        assertEquals(listOf("https://a.test", "https://b.test"), clickedUrls)
        assertEquals(listOf("/sdcard/one.txt", "/data/local/tmp/two.log"), clickedPaths)
    }

    @Test fun `reply links dispatch inline folders project paths and decoded file URIs`() {
        val clicked = mutableListOf<String>()
        val output = scanInlineMarkdown(
            text = "打开 `/sdcard/工作 区`、`~/reports`、[目录](./src) 或 ~/网页。./docs/ " +
                "[本地](file:///sdcard/a+b%20c) file:///sdcard/D%20E 和 [报告](reports/day.md) " +
                "`ls /sdcard/工作` `x/y` https://example.org/./src",
            onPathClick = clicked::add,
        )
        output.getLinkAnnotations(0, output.length).map { it.item }.filterIsInstance<LinkAnnotation.Clickable>()
            .forEach { it.linkInteractionListener!!.onClick(it) }
        assertEquals(listOf("/sdcard/工作 区", "~/reports", "./src", "~/网页", "./docs",
            "/sdcard/a+b c", "/sdcard/D E", "reports/day.md"), clicked)
    }

    @Test fun `project roots and explicit relative filenames work without mistaking arithmetic for paths`() {
        val clicked = mutableListOf<String>()
        val output = scanInlineMarkdown(
            text = "目录 ~/ 和 ./，见 [说明](README.md) [附件](./文档/a%20b+c.txt) 或 `out/demo.html`，`a/b`",
            onPathClick = clicked::add,
        )
        output.getLinkAnnotations(0, output.length).map { it.item }.filterIsInstance<LinkAnnotation.Clickable>()
            .forEach { it.linkInteractionListener!!.onClick(it) }
        assertEquals(listOf("~/", "./", "README.md", "./文档/a b+c.txt", "out/demo.html"), clicked)
    }

    @Test
    fun `ImageMarkerScanCache tracks incremental appends and split image markers`() {
        val cache = ImageMarkerScanCache()
        val chunk1 = "hello world!"
        assertFalse(cache.hasImageMarker(chunk1, sourceVersion = 1, sourceId = 7))
        cache.record(chunk1, sourceVersion = 1, sourceId = 7, foundMarker = false)

        // Exact identity short-circuit.
        assertFalse(cache.hasImageMarker(chunk1, sourceVersion = 1, sourceId = 7))

        // Split boundary: chunk1 ended with '!', chunk2 begins with '[' right after it.
        val chunk2 = chunk1 + "[alt](https://example.test/a.png)"
        assertTrue(cache.hasImageMarker(chunk2, sourceVersion = 2, sourceId = 7))
        cache.record(chunk2, sourceVersion = 2, sourceId = 7, foundMarker = true)

        // Monotonic append once marker is known stays true.
        val chunk3 = chunk2 + " trailing text"
        assertTrue(cache.hasImageMarker(chunk3, sourceVersion = 3, sourceId = 7))
        cache.record(chunk3, sourceVersion = 3, sourceId = 7, foundMarker = true)

        // Switching source or replacing text re-scans accurately.
        val replacement = "plain text without images"
        assertFalse(cache.hasImageMarker(replacement, sourceVersion = 1, sourceId = 8))
    }

    @Test
    fun `MeasuredTable skips unchanged earlier rows when a new streaming row is appended`() = runBlocking {
        withTimeout(10_000) {
            val header = listOf("ColA", "ColB")
            val row1 = listOf("r1a", "r1b")
            val row2 = listOf("r2a", "r2b")
            val row3 = listOf("r3a", "r3b")
            val rowsState = mutableStateOf(listOf(header, row1, row2))
            val cursorRowState = mutableIntStateOf(2)
            val growingRowState = mutableIntStateOf(2)
            val rowComposeCounts = IntArray(4)
            val observedCursor = BooleanArray(4)
            val observedGrowing = BooleanArray(4)

            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(AnyApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            var nanos = 0L
            val viewConfiguration = mockk<androidx.compose.ui.platform.ViewConfiguration>(relaxed = true)
            try {
                composition.setContent {
                    val rowContent: @Composable (Int, List<String>, Boolean, Boolean) -> Unit = remember {
                        { row, _, isCursor, isGrowing ->
                            rowComposeCounts[row]++
                            observedCursor[row] = isCursor
                            observedGrowing[row] = isGrowing
                        }
                    }
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f),
                        LocalLayoutDirection provides LayoutDirection.Ltr,
                        LocalViewConfiguration provides viewConfiguration,
                    ) {
                        MeasuredTable(
                            rows = rowsState.value,
                            headerColor = Color.LightGray,
                            dividerColor = Color.Gray,
                            cursorRow = cursorRowState.intValue,
                            growingRow = growingRowState.intValue,
                            rowContent = rowContent,
                        )
                    }
                }
                assertEquals(listOf(1, 1, 1, 0), rowComposeCounts.toList())
                assertEquals(listOf(false, false, true, false), observedCursor.toList())
                assertEquals(listOf(false, false, true, false), observedGrowing.toList())

                // Append a new streaming row: header (0) and completed row1 (1) must NOT recompose!
                rowsState.value = listOf(header, row1, row2, row3)
                cursorRowState.intValue = 3
                growingRowState.intValue = 3
                Snapshot.sendApplyNotifications()
                repeat(4) { yield() }
                nanos += 16_000_000L
                clock.sendFrame(nanos)
                Snapshot.sendApplyNotifications()
                repeat(4) { yield() }

                assertEquals(
                    "Header and completed earlier rows must skip recomposition when a new row is appended",
                    listOf(1, 1, 2, 1),
                    rowComposeCounts.toList(),
                )
                assertEquals(listOf(false, false, false, true), observedCursor.toList())
                assertEquals(listOf(false, false, false, true), observedGrowing.toList())
            } finally {
                composition.dispose()
                recomposer.close()
                runner.cancelAndJoin()
            }
        }
    }

    private class AnyApplier : AbstractApplier<Any?>(Unit) {
        override fun insertTopDown(index: Int, instance: Any?) = Unit
        override fun insertBottomUp(index: Int, instance: Any?) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}

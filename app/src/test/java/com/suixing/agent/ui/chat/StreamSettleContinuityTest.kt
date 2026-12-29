package com.suixing.agent.ui.chat

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.chat.markdown.InlineMarkdownSource
import com.suixing.agent.ui.chat.markdown.LiveBlocks
import com.suixing.agent.ui.chat.markdown.LocalRetainedLiveMarkdown
import com.suixing.agent.ui.chat.markdown.MdBlock
import com.suixing.agent.ui.chat.markdown.NativeMarkdown
import com.suixing.agent.ui.chat.markdown.SettledBlocks
import com.suixing.agent.ui.chat.markdown.parseMarkdown
import com.suixing.agent.ui.chat.markdown.rememberGrowingMarkdown
import com.suixing.agent.ui.chat.markdown.rememberInlineMarkdown
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic continuity tests for streaming and live-to-settled completion handover. */
class StreamSettleContinuityTest {

    @Test
    fun `projectLiveContent retains rendered live parts across post-endSession empty emission`() = runBlocking {
        withTimeout(5_000) {
            val liveParts = listOf<LivePart>(
                LivePart.Thinking("reasoning"),
                LivePart.Text("already generated answer"),
            )
            val firstRender = CompletableDeferred<Unit>()
            val source = flow {
                emit(LiveContent("chat-1", "run-1", liveParts))
                firstRender.await()
                // Mirrors endSession clearing liveRunId/liveParts before screenState unmounts LiveTranscriptRow.
                emit(LiveContent("chat-1", "", emptyList()))
            }
            val emissions = projectLiveContent(
                source = source,
                projection = LivePartProjection("run-1"),
                chatId = "chat-1",
                runId = "run-1",
                showReasoning = true,
            ).onEach { firstRender.complete(Unit) }.toList()

            assertEquals("mismatched post-endSession empty snapshot must not wipe live parts", 1, emissions.size)
            assertEquals("run-1", emissions.single().first.runId)
            assertEquals(2, emissions.single().second.size)
            assertEquals("already generated answer", (emissions.single().second[1] as Part.Text).text)
        }
    }

    @Test
    fun `chatStateStore active and screen stay synchronized on live to settled completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = ChatStateStore(scope)
            val liveParts = listOf<LivePart>(LivePart.Text("streaming reply"))
            store.mutable.value = ChatUiState(
                conversationId = "chat-1",
                runningHere = true,
                liveRunId = "run-1",
                liveParts = liveParts,
            )
            yield()
            assertTrue(store.active.value)
            assertTrue(store.screen.value.runningHere)
            assertEquals("run-1", store.screen.value.liveRunId)

            val settledMsg = StoredMessage("m-1", Roles.ASSISTANT, "streaming reply", runId = "run-1")
            store.mutable.value = store.mutable.value.copy(
                messages = listOf(settledMsg),
                runningHere = false,
                liveRunId = "",
                liveParts = emptyList(),
                reasoningRevision = 0,
            )
            yield()
            assertFalse(store.active.value)
            assertFalse(store.screen.value.runningHere)
            assertEquals("", store.screen.value.liveRunId)
            assertEquals(listOf(settledMsg), store.screen.value.messages)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `processTextSlots preserves prose keys across live compress, blank parts, and showReasoning changes`() {
        val checkpoint = ContextCheckpoint(
            id = "cp-1",
            at = 1L,
            fromMessageId = "u-1",
            toMessageId = "a-1",
            messages = 4,
            promptTokens = 1000,
            summary = "summary",
        )
        val liveWithExtras = listOf(
            Part.Thinking("first think", 10, 20, "run-1"),
            Part.Text("   "),
            Part.Text("mid prose"),
            Part.Tools(listOf(ToolLine("read_file", "{}", true, true, 5))),
            Part.Compress(checkpoint),
            Part.Thinking("second think", 10, 20, "run-1"),
            Part.Text("final answer"),
        )
        val settledWithoutLiveExtras = listOf(
            Part.Thinking("first think", 10, 20, "run-1"),
            Part.Text("mid prose"),
            Part.Tools(listOf(ToolLine("read_file", "{}", true, true, 5))),
            Part.Thinking("second think", 10, 20, "run-1"),
            Part.Text("final answer"),
        )
        val settledHiddenReasoning = settledWithoutLiveExtras.filterNot { it is Part.Thinking }

        val liveSlots = processTextSlots(liveWithExtras, "run-1")
        val settledSlots = processTextSlots(settledWithoutLiveExtras, "run-1")
        val hiddenSlots = processTextSlots(settledHiddenReasoning, "run-1")

        assertEquals("run-1:text:0", liveSlots[2])
        assertEquals("run-1:text:1", liveSlots[6])
        assertEquals("run-1:text:0", settledSlots[1])
        assertEquals("run-1:text:1", settledSlots[4])
        assertEquals("run-1:text:0", hiddenSlots[0])
        assertEquals("run-1:text:1", hiddenSlots[2])
    }

    @Test
    fun `settled inline handover never mounts blank on cache miss or cursor removal`() = runBlocking {
        withTimeout(10_000) {
            mockkObject(NativeMarkdown)
            every { NativeMarkdown.inlineRuns(any()) } returns null
            val parser = LiveBlocks()
            val formattedLong = "**重点结论** " + "这是一段已经生成的带格式长回答。".repeat(35)
            assertTrue(formattedLong.length >= SettledBlocks.MIN_CHARS)
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(UnitApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            var nanos = 0L
            suspend fun frames() {
                repeat(3) {
                    Snapshot.sendApplyNotifications()
                    repeat(8) { yield() }
                    nanos += 16_000_000L
                    clock.sendFrame(nanos)
                    Snapshot.sendApplyNotifications()
                    repeat(8) { yield() }
                }
            }
            try {
                // 1) Cold-miss formatted block on settled handover with retained parser must render on frame 1.
                var firstMissOutput: AnnotatedString? = null
                composition.setContent {
                    CompositionLocalProvider(
                        LocalRetainedLiveMarkdown provides parser,
                        LocalReadingTextKey provides "run-1:text:0:block:0",
                    ) {
                        val rendered = rememberInlineMarkdown(
                            InlineMarkdownSource(formattedLong, cursor = false),
                            settled = true,
                        )
                        SideEffect { if (firstMissOutput == null) firstMissOutput = rendered }
                    }
                }
                val first = checkNotNull(firstMissOutput)
                assertTrue("settled handover must not render blank on frame 1", first.text.startsWith("重点结论 "))
                assertEquals(FontWeight.SemiBold, first.spanStyles.first().item.fontWeight)

                // 2) Cursor removal (true -> false) during handover preserves prefix without blanking.
                val cursorSource = mutableStateOf(InlineMarkdownSource("**live** body", cursor = true))
                val settledFlag = mutableStateOf(false)
                val owner = mutableStateOf(0)
                val publications = mutableListOf<AnnotatedString>()
                var current = AnnotatedString("")
                composition.setContent {
                    CompositionLocalProvider(
                        LocalRetainedLiveMarkdown provides parser,
                        LocalReadingTextKey provides "run-1:text:0:block:1",
                    ) {
                        key(owner.value) {
                            val rendered = rememberInlineMarkdown(cursorSource.value, settled = settledFlag.value)
                            SideEffect {
                                current = rendered
                                publications += rendered
                            }
                        }
                    }
                }
                while (!current.text.startsWith("live body")) frames()
                publications.clear()
                cursorSource.value = InlineMarkdownSource("**live** body tail", cursor = false)
                settledFlag.value = true
                owner.value++
                while (current.text != "live body tail") frames()
                assertTrue("cursor removal handover must never publish blank text", publications.none { it.text.isEmpty() })
                assertTrue("frame 1 must retain displayed text", publications.first().text.startsWith("live body"))
            } finally {
                withContext(NonCancellable) {
                    composition.dispose()
                    recomposer.cancel()
                    recomposer.join()
                    runner.cancelAndJoin()
                    unmockkObject(NativeMarkdown)
                }
            }
        }
    }

    @Test
    fun `retained parser stays alive until final tail parse lands then releases cleanly`() = runBlocking {
        withTimeout(10_000) {
            val viewport = ReasoningViewport()
            val parser = viewport.growingMarkdown()
            val prefix = "第一段\n\n**正在生成** 的内容"
            val finalText = "$prefix 收尾补齐\n\n第二段"
            val text = mutableStateOf(prefix)
            val settled = mutableStateOf(false)
            val owner = mutableStateOf(0)
            val publications = mutableListOf<List<MdBlock>>()
            var output: List<MdBlock> = emptyList()
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(UnitApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            var nanos = 0L
            suspend fun frames() {
                repeat(3) {
                    Snapshot.sendApplyNotifications()
                    repeat(8) { yield() }
                    nanos += 16_000_000L
                    clock.sendFrame(nanos)
                    Snapshot.sendApplyNotifications()
                    repeat(8) { yield() }
                }
            }
            try {
                composition.setContent {
                    val activeParser = if (!settled.value) viewport.growingMarkdown() else viewport.retainedMarkdown()
                    if (settled.value && activeParser != null) {
                        ReleaseRetainedMarkdownAfterSettle(viewport, activeParser, text.value)
                    }
                    CompositionLocalProvider(LocalRetainedLiveMarkdown provides activeParser) {
                        key(owner.value) {
                            val blocks = rememberGrowingMarkdown(text.value, settled = settled.value)
                            SideEffect {
                                output = blocks
                                publications += blocks
                            }
                        }
                    }
                }
                while (output != parseMarkdown(prefix)) frames()
                val displayedPrefix = output
                publications.clear()

                // Handover with trailing flushed text: frame 1 must keep displayed prefix AND parser must remain retained.
                text.value = finalText
                settled.value = true
                owner.value++
                Snapshot.sendApplyNotifications()
                repeat(4) { yield() }
                nanos += 16_000_000L
                clock.sendFrame(nanos)
                assertSame("frame 1 keeps displayed prefix", displayedPrefix, publications.first())
                assertSame("parser must not be released before final tail parse lands", parser, viewport.retainedMarkdown())

                while (output != parseMarkdown(finalText)) frames()
                frames()
                assertTrue("no blank document published during handover", publications.none { it.isEmpty() })
                assertNull("parser releases once final settled frame has drawn", viewport.retainedMarkdown())
            } finally {
                withContext(NonCancellable) {
                    composition.dispose()
                    recomposer.cancel()
                    recomposer.join()
                    runner.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun `retained parser with empty prefix falls back synchronously on settled handover`() = runBlocking {
        withTimeout(5_000) {
            val parser = LiveBlocks()
            val text = "## 总结\n\n" + "短段落正文内容。".repeat(4)
            var firstBlocks: List<MdBlock>? = null
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(UnitApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            try {
                composition.setContent {
                    CompositionLocalProvider(LocalRetainedLiveMarkdown provides parser) {
                        val blocks = rememberGrowingMarkdown(text, settled = true)
                        SideEffect { if (firstBlocks == null) firstBlocks = blocks }
                    }
                }
                val mounted = checkNotNull(firstBlocks)
                assertEquals(parseMarkdown(text), mounted)
                assertNotNull(parser.cachedBlocksFor(text))
            } finally {
                withContext(NonCancellable) {
                    composition.dispose()
                    recomposer.cancel()
                    recomposer.join()
                    runner.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun `transcript position preserves anchor across transient empty text and repairs negative boundary collapse`() {
        mockkStatic(SystemClock::class)
        every { SystemClock.uptimeMillis() } returns 1000L
        try {
            val list = mockk<LazyListState>(relaxed = true)
            val layout = mockk<LazyListLayoutInfo>()
            val item = mockk<LazyListItemInfo>()
            every { item.key } returns "run:chat:run-1"
            every { item.index } returns 1
            every { item.offset } returns -100
            every { layout.visibleItemsInfo } returns listOf(item)
            every { layout.beforeContentPadding } returns 200
            every { layout.afterContentPadding } returns 0
            every { layout.viewportSize } returns IntSize(1000, 1000)
            every { layout.totalItemsCount } returns 2
            every { list.layoutInfo } returns layout
            every { list.firstVisibleItemIndex } returns 1
            every { list.firstVisibleItemScrollOffset } returns 100
            every { list.requestScrollToItem(any(), any()) } just Runs

            val viewport = mockk<LayoutCoordinates>()
            every { viewport.isAttached } returns true

            var textY = 240f
            var currentText = "reading already generated paragraph"
            val coords = mockCoordinates(viewport, { textY })
            val textLayout = mockTextLayout { currentText }

            val owner = TranscriptPosition(list).apply {
                reading = { true }
                following = { false }
            }
            owner.viewportPlaced(viewport)
            owner.textPlaced("run-1:text:0:block:0", "run:chat:run-1", coords) { textLayout }
            owner.interactionChanged()
            clearMocks(list, answers = false)

            // Frame 1: transient empty inline text + TurnSummary collapses by 500px above reading line.
            currentText = ""
            textY = -260f
            owner.contentPlaced()
            verify(exactly = 0) { list.requestScrollToItem(any(), any()) }

            // Frame 2: text restores; preserved anchor MUST repair across item boundary (100 - 500 = -400).
            currentText = "reading already generated paragraph"
            owner.contentPlaced()
            verify(exactly = 1) { list.requestScrollToItem(1, -400) }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }

    @Test
    fun `transcript position relocates anchor when streaming splits a block into a later ordinal`() {
        mockkStatic(SystemClock::class)
        every { SystemClock.uptimeMillis() } returns 1000L
        try {
            val list = mockk<LazyListState>(relaxed = true)
            val layout = mockk<LazyListLayoutInfo>()
            val item = mockk<LazyListItemInfo>()
            every { item.key } returns "run:chat:run-1"
            every { item.index } returns 2
            every { item.offset } returns -200
            every { layout.visibleItemsInfo } returns listOf(item)
            every { layout.beforeContentPadding } returns 0
            every { layout.afterContentPadding } returns 0
            every { layout.viewportSize } returns IntSize(1000, 1000)
            every { layout.totalItemsCount } returns 3
            every { list.layoutInfo } returns layout
            every { list.firstVisibleItemIndex } returns 2
            every { list.firstVisibleItemScrollOffset } returns 200
            every { list.requestScrollToItem(any(), any()) } just Runs

            val viewport = mockk<LayoutCoordinates>()
            every { viewport.isAttached } returns true

            var block1Text = "the exact paragraph user is reading now"
            var block1Y = 120f
            val block1Coords = mockCoordinates(viewport, { block1Y })
            val block1Layout = mockTextLayout { block1Text }

            val owner = TranscriptPosition(list).apply {
                reading = { true }
                following = { false }
            }
            owner.viewportPlaced(viewport)
            owner.textPlaced("run-1:text:0:block:1", "run:chat:run-1", block1Coords) { block1Layout }
            owner.interactionChanged()
            clearMocks(list, answers = false)

            // Streaming closes an earlier block: block:1 becomes unrelated heading, reader's paragraph moves to block:2 shifted +48px.
            block1Text = "newly split earlier block"
            val block2Y = 168f
            val block2Coords = mockCoordinates(viewport, { block2Y })
            val block2Layout = mockTextLayout { "the exact paragraph user is reading now" }
            owner.textPlaced("run-1:text:0:block:2", "run:chat:run-1", block2Coords) { block2Layout }

            owner.contentPlaced()
            verify(exactly = 1) { list.requestScrollToItem(2, 248) }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }

    @Test
    fun `capture skips empty text regions and anchors on visible non-empty text`() {
        mockkStatic(SystemClock::class)
        every { SystemClock.uptimeMillis() } returns 1000L
        try {
            val list = mockk<LazyListState>(relaxed = true)
            val layout = mockk<LazyListLayoutInfo>()
            val item = mockk<LazyListItemInfo>()
            every { item.key } returns "run:chat:run-1"
            every { item.index } returns 1
            every { item.offset } returns -150
            every { layout.visibleItemsInfo } returns listOf(item)
            every { layout.beforeContentPadding } returns 0
            every { layout.afterContentPadding } returns 0
            every { layout.viewportSize } returns IntSize(1000, 1000)
            every { layout.totalItemsCount } returns 2
            every { list.layoutInfo } returns layout
            every { list.firstVisibleItemIndex } returns 1
            every { list.firstVisibleItemScrollOffset } returns 150
            every { list.requestScrollToItem(any(), any()) } just Runs

            val viewport = mockk<LayoutCoordinates>()
            every { viewport.isAttached } returns true

            val emptyCoords = mockCoordinates(viewport, { 10f })
            val emptyLayout = mockTextLayout { "" }
            var realY = 80f
            val realCoords = mockCoordinates(viewport, { realY })
            val realLayout = mockTextLayout { "real visible paragraph" }

            val owner = TranscriptPosition(list).apply {
                reading = { true }
                following = { false }
            }
            owner.viewportPlaced(viewport)
            owner.textPlaced("run-1:text:0:block:0", "run:chat:run-1", emptyCoords) { emptyLayout }
            owner.textPlaced("run-1:text:0:block:1", "run:chat:run-1", realCoords) { realLayout }
            owner.interactionChanged()
            clearMocks(list, answers = false)

            realY = 120f
            owner.contentPlaced()
            verify(exactly = 1) { list.requestScrollToItem(1, 190) }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }

    private fun mockCoordinates(viewport: LayoutCoordinates, yProvider: () -> Float): LayoutCoordinates {
        val coords = mockk<LayoutCoordinates>()
        every { coords.isAttached } returns true
        every { coords.size } returns IntSize(200, 100)
        every { viewport.localPositionOf(coords, any()) } answers {
            val pt = Offset(secondArg<Long>())
            Offset(pt.x, yProvider() + pt.y)
        }
        every { coords.localPositionOf(viewport, any()) } answers {
            val pt = Offset(secondArg<Long>())
            Offset(pt.x, pt.y - yProvider())
        }
        every { viewport.localBoundingBoxOf(coords, any()) } answers {
            val y = yProvider()
            Rect(0f, y, 200f, y + 100f)
        }
        return coords
    }

    private fun mockTextLayout(textProvider: () -> String): TextLayoutResult {
        val textLayout = mockk<TextLayoutResult>()
        val input = mockk<TextLayoutInput>()
        every { input.text } answers { AnnotatedString(textProvider()) }
        every { textLayout.layoutInput } returns input
        every { textLayout.lineCount } returns 1
        every { textLayout.getLineForVerticalPosition(any()) } returns 0
        every { textLayout.getLineStart(0) } returns 0
        every { textLayout.getLineTop(0) } returns 0f
        every { textLayout.getLineForOffset(any()) } returns 0
        return textLayout
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}

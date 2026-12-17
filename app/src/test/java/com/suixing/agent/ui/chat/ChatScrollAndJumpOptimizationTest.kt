package com.suixing.agent.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Applier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.chat.markdown.MarkdownBlocks
import com.suixing.agent.ui.chat.markdown.MdBlock
import com.suixing.agent.ui.chat.markdown.SettledBlocks
import com.suixing.agent.ui.chat.markdown.parseMarkdown
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollAndJumpOptimizationTest {
    @Test
    fun `chooseLatestNavigationMode smoothly glides only when presented and off bottom`() {
        assertEquals(
            LatestNavigationMode.SmoothGlide,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 1f,
                canScrollForward = true,
                totalItemsCount = 12,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = false,
                entranceProgress = 1f,
                canScrollForward = true,
                totalItemsCount = 12,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 0.7f,
                canScrollForward = true,
                totalItemsCount = 12,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 1f,
                canScrollForward = false,
                totalItemsCount = 12,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 1f,
                canScrollForward = true,
                totalItemsCount = 0,
            ),
        )
    }

    @Test
    fun `navigateTranscriptToLatest warms tail rows concurrently and retargets when send or stream grows`(): Unit = runBlocking {
        val tailRow = ChatRow(
            message = StoredMessage(id = "m-tail", role = Roles.ASSISTANT, text = "tail"),
            showTimeLabel = true,
            parts = listOf(Part.Text("tail")),
        )
        val visitedTargets = mutableListOf<Int>()
        var totalItems = 10
        var canForward = true

        val layout = mockk<LazyListLayoutInfo> {
            every { totalItemsCount } answers { totalItems }
            every { viewportSize } returns IntSize(400, 800)
            every { visibleItemsInfo } returns emptyList()
            every { beforeContentPadding } returns 0
            every { afterContentPadding } returns 0
        }
        val listState = mockk<LazyListState>(relaxed = true) {
            every { layoutInfo } returns layout
            every { canScrollForward } answers { canForward }
        }
        val navigation = mockk<NavigationMotion>()
        io.mockk.coEvery { navigation.navigate(listState, any(), TRANSCRIPT_END_OFFSET) } answers {
            val target = secondArg<Int>()
            visitedTargets += target
            if (target == 9) {
                // Simulate newly accepted send (user + live card) arriving on next frame during glide.
                totalItems = 12
                canForward = true
            } else {
                canForward = false
            }
            NavigationMotionResult.Arrived
        }

        val prepareStarted = CompletableDeferred<Unit>()
        val prepareRelease = CompletableDeferred<Unit>()
        var preparedInput: List<ChatRow>? = null

        withTimeout(5_000L) {
            navigateTranscriptToLatest(
                listState = listState,
                navigation = navigation,
                tailRows = listOf(tailRow),
                prepareRows = { rows ->
                    preparedInput = rows
                    prepareStarted.complete(Unit)
                    prepareRelease.await()
                },
                shouldContinue = { true },
            )
            // Navigation did not stall waiting for prepareRelease before starting or retargeting.
            assertEquals(listOf(9, 11), visitedTargets)
            assertTrue(prepareStarted.isCompleted)
            assertEquals(listOf(tailRow), preparedInput)
            prepareRelease.complete(Unit)
        }
    }

    @Test
    fun `navigateTranscriptToLatest stops safely if canScrollForward stays true on unchanged count`() = runBlocking {
        val calls = AtomicInteger(0)
        val layout = mockk<LazyListLayoutInfo> {
            every { totalItemsCount } returns 5
            every { visibleItemsInfo } returns emptyList()
        }
        val listState = mockk<LazyListState>(relaxed = true) {
            every { layoutInfo } returns layout
            every { canScrollForward } returns true
        }
        val navigation = mockk<NavigationMotion>()
        io.mockk.coEvery { navigation.navigate(listState, any(), TRANSCRIPT_END_OFFSET) } answers {
            calls.incrementAndGet()
            NavigationMotionResult.Arrived
        }

        withTimeout(5_000L) {
            navigateTranscriptToLatest(
                listState = listState,
                navigation = navigation,
                tailRows = emptyList(),
                prepareRows = {},
                shouldContinue = { true },
            )
        }
        assertEquals("unchanged count must not spin indefinitely after arrival", 1, calls.get())
    }

    @Test
    fun `navigateTranscriptToLatest tolerates prepareRows error and propagates cancellation cleanly`() = runBlocking {
        var canForward = true
        val layout = mockk<LazyListLayoutInfo> {
            every { totalItemsCount } returns 4
        }
        val listState = mockk<LazyListState>(relaxed = true) {
            every { layoutInfo } returns layout
            every { canScrollForward } answers { canForward }
        }
        val navigation = mockk<NavigationMotion>()
        io.mockk.coEvery { navigation.navigate(listState, 3, TRANSCRIPT_END_OFFSET) } answers {
            canForward = false
            NavigationMotionResult.Arrived
        }
        val tailRow = ChatRow(StoredMessage("m1", Roles.USER, "hi"), true, listOf(Part.Text("hi")))

        withTimeout(5_000L) {
            navigateTranscriptToLatest(
                listState = listState,
                navigation = navigation,
                tailRows = listOf(tailRow),
                prepareRows = { throw IllegalStateException("transient prep error") },
                shouldContinue = { true },
            )
        }
        assertFalse(canForward)

        // Cancellation stops concurrent preparation as well.
        val prepCancelled = AtomicBoolean(false)
        val navStarted = CompletableDeferred<Unit>()
        canForward = true
        val navHanging = mockk<NavigationMotion>()
        io.mockk.coEvery { navHanging.navigate(listState, 3, TRANSCRIPT_END_OFFSET) } coAnswers {
            navStarted.complete(Unit)
            awaitCancellation()
        }
        val job = launch {
            navigateTranscriptToLatest(
                listState = listState,
                navigation = navHanging,
                tailRows = listOf(tailRow),
                prepareRows = {
                    try {
                        awaitCancellation()
                    } finally {
                        prepCancelled.set(true)
                    }
                },
                shouldContinue = { true },
            )
        }
        navStarted.await()
        job.cancel()
        job.join()
        assertTrue(prepCancelled.get())
    }

    @Test
    fun `settled blocks hasSameBlocks matches identity without false positives`() {
        SettledBlocks.clearForTest()
        val text = "paragraph ".repeat(50) // >= MIN_CHARS (400)
        val blocks = parseMarkdown(text)
        assertFalse(SettledBlocks.hasSameBlocks(text, blocks))

        SettledBlocks.put(text, blocks)
        assertTrue(SettledBlocks.hasSameBlocks(text, blocks))

        val duplicateEqualList = ArrayList(blocks)
        assertFalse(SettledBlocks.hasSameBlocks(text, duplicateEqualList))
        SettledBlocks.clearForTest()
    }

    @Test
    fun `release resolves the final pull before the next frame`() {
        val shown = scrubberWindow(500, 320, 500)
        for (pull in 0..8) {
            for (row in 0 until 12) {
                assertEquals(
                    shown.first + row - pull,
                    resolveScrubberReleaseTarget(shown, row, true, pull, 500, 320, 500),
                )
            }
        }
    }

    @Test
    fun `readingText and readingRowContent nodes register on place, clean up on rebind, and detach cleanly`() {
        val listState = mockk<LazyListState>(relaxed = true)
        val owner = io.mockk.spyk(TranscriptPosition(listState))
        val textLayout = mockk<TextLayoutResult>(relaxed = true)
        val layoutReader = { textLayout }
        val coords1 = mockk<LayoutCoordinates>(relaxed = true)
        val coords2 = mockk<LayoutCoordinates>(relaxed = true)

        val rowElement1 = ReadingRowContentElement(owner, "row-1")
        val rowElement1Copy = ReadingRowContentElement(owner, "row-1")
        val rowElement2 = ReadingRowContentElement(owner, "row-2")
        assertEquals(rowElement1, rowElement1Copy)
        assertEquals(rowElement1.hashCode(), rowElement1Copy.hashCode())
        assertFalse(rowElement1 == rowElement2)

        val rowNode = rowElement1.create()
        rowNode.onPlaced(coords1)
        rowElement2.update(rowNode)
        verify(exactly = 1) { owner.removeRowContent("row-1") }
        rowNode.onPlaced(coords2)
        rowNode.onDetach()
        verify(exactly = 1) { owner.removeRowContent("row-2") }

        val textElement1 = ReadingTextElement(owner, "row-1", "key-1", layoutReader)
        val textElement1Copy = ReadingTextElement(owner, "row-1", "key-1", layoutReader)
        val textElement2 = ReadingTextElement(owner, "row-2", "key-2", layoutReader)
        assertEquals(textElement1, textElement1Copy)
        assertEquals(textElement1.hashCode(), textElement1Copy.hashCode())
        assertFalse(textElement1 == textElement2)

        val textNode = textElement1.create()
        textNode.onPlaced(coords1)
        verify(exactly = 1) { owner.textPlaced("key-1", "row-1", coords1, layoutReader) }
        textElement2.update(textNode)
        verify(exactly = 1) { owner.remove("key-1") }
        textNode.onPlaced(coords2)
        verify(exactly = 1) { owner.textPlaced("key-2", "row-2", coords2, layoutReader) }
        textNode.onDetach()
        verify(exactly = 1) { owner.remove("key-2") }
    }

    @Test
    fun `TurnScrubber composes and steps across turns using UiApplier without crash`(): Unit = runBlocking {
        var currentTurn by mutableIntStateOf(10)
        var observedTurn = 0
        val viewConfiguration = object : ViewConfiguration {
            override val longPressTimeoutMillis = 500L
            override val doubleTapTimeoutMillis = 300L
            override val doubleTapMinTimeMillis = 40L
            override val touchSlop = 8f
        }
        val nodeClass = Class.forName("androidx.compose.ui.node.LayoutNode")
        val root = nodeClass.getDeclaredConstructor().newInstance()
        @Suppress("UNCHECKED_CAST")
        val applier = Class.forName("androidx.compose.ui.node.UiApplier")
            .getDeclaredConstructor(nodeClass).newInstance(root) as Applier<Any>
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext)
        val composition = Composition(applier, recomposer)
        val runner = launch(clock, CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        var nanos = 0L
        suspend fun frames() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                repeat(6) { yield() }
                nanos += 16_000_000L
                clock.sendFrame(nanos)
                repeat(6) { yield() }
            }
        }
        try {
            withTimeout(5_000L) {
                composition.setContent {
                    CompositionLocalProvider(
                        LocalConfiguration provides Configuration().apply { screenWidthDp = 400; screenHeightDp = 800 },
                        LocalDensity provides Density(1f),
                        LocalLayoutDirection provides LayoutDirection.Ltr,
                        LocalViewConfiguration provides viewConfiguration,
                        detachedGraphicsResourceCache(),
                    ) {
                        TurnScrubber(
                            conversationId = "chat-perf",
                            totalTurns = 24,
                            drawnTurns = 24,
                            current = { currentTurn.also { observedTurn = it } },
                            labelOf = { "第 $it 轮" },
                            onJumpTo = {},
                            settling = true,
                        )
                    }
                }
                for (turn in listOf(10, 11, 12, 24)) {
                    currentTurn = turn
                    frames()
                    assertEquals(turn, observedTurn)
                }
            }
        } finally {
            withContext(NonCancellable) {
                composition.dispose()
                recomposer.close()
                runner.cancelAndJoin()
            }
        }
    }

    @Test
    fun `MarkdownBlocks propagates direct reading keys across nested blocks without provider wrappers`(): Unit = runBlocking {
        val blocks = listOf(
            MdBlock.Heading(2, "Heading"),
            MdBlock.Bullet(
                items = listOf("First item"),
                ordered = true,
                depth = 0,
                start = 1,
                children = mapOf(0 to listOf(MdBlock.Bullet(listOf("Nested item"), ordered = false, depth = 1))),
            ),
            MdBlock.Quote("Quoted line"),
            MdBlock.Code("kt", "val a = 1"),
            MdBlock.Table(listOf("ColA"), listOf(listOf("ValA"))),
        )
        val capturedKeys = mutableListOf<Any?>()
        val nodeClass = Class.forName("androidx.compose.ui.node.LayoutNode")
        val root = nodeClass.getDeclaredConstructor().newInstance()
        @Suppress("UNCHECKED_CAST")
        val applier = Class.forName("androidx.compose.ui.node.UiApplier")
            .getDeclaredConstructor(nodeClass).newInstance(root) as Applier<Any>
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext)
        val composition = Composition(applier, recomposer)
        val runner = launch(clock, CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val textOwner = "androidx.compose.material3.TextKt"
        val positionOwner = "com.suixing.agent.ui.chat.TranscriptPositionKt"
        val vectorOwner = "androidx.compose.ui.res.VectorResources_androidKt"
        val icon = ImageVector.Builder("fixture", 16.dp, 16.dp, 16f, 16f).build()
        io.mockk.mockkStatic(textOwner, positionOwner, vectorOwner)
        var nanos = 0L
        try {
            val vectorResource = Class.forName(vectorOwner).methods.single {
                it.name == "vectorResource" && Composer::class.java in it.parameterTypes
            }
            every { vectorResource.invoke(null, ImageVector, any<Int>(), any<Composer>(), any<Int>()) } returns icon
            for (method in Class.forName(textOwner).methods.filter {
                !it.isSynthetic && it.name.startsWith("Text-") &&
                    Composer::class.java in it.parameterTypes
            }) {
                every {
                    method.invoke(null, *method.parameterTypes.map {
                        any(it.kotlin)
                    }.toTypedArray())
                } answers { Unit }
            }
            for (method in Class.forName(positionOwner).methods.filter {
                !it.isSynthetic && it.name == "readingText" &&
                    Composer::class.java in it.parameterTypes
            }) {
                every {
                    method.invoke(null, *method.parameterTypes.map {
                        any(it.kotlin)
                    }.toTypedArray())
                } answers {
                    capturedKeys += invocation.args[2]
                    invocation.args.first() as Modifier
                }
            }
            val listState = mockk<LazyListState>(relaxed = true)
            val owner = TranscriptPosition(listState)
            withTimeout(5_000L) {
                composition.setContent {
                    CompositionLocalProvider(
                        LocalContext provides mockk<Context>(relaxed = true),
                        LocalConfiguration provides Configuration().apply { screenWidthDp = 400; screenHeightDp = 800 },
                        LocalDensity provides Density(1f),
                        LocalLayoutDirection provides LayoutDirection.Ltr,
                        LocalViewConfiguration provides mockk<ViewConfiguration>(relaxed = true),
                        LocalClipboard provides mockk<Clipboard>(relaxed = true),
                        detachedGraphicsResourceCache(),
                        LocalTranscriptPosition provides owner,
                        LocalReadingRowKey provides "row-md",
                        LocalReadingTextKey provides "row-md:text:0",
                    ) {
                        MarkdownBlocks(blocks = blocks)
                    }
                }
                repeat(2) {
                    Snapshot.sendApplyNotifications()
                    repeat(6) { yield() }
                    nanos += 16_000_000L
                    clock.sendFrame(nanos)
                    repeat(6) { yield() }
                }
            }
            assertTrue(
                "expected direct heading key in $capturedKeys",
                "row-md:text:0:block:0" in capturedKeys,
            )
            assertTrue(
                "expected direct bullet item key in $capturedKeys",
                "row-md:text:0:block:1:item:0" in capturedKeys,
            )
            assertTrue(
                "expected direct nested bullet key in $capturedKeys",
                "row-md:text:0:block:1:item:0:child:0:item:0" in capturedKeys,
            )
            assertTrue(
                "expected direct quote key in $capturedKeys",
                "row-md:text:0:block:2" in capturedKeys,
            )
            assertTrue(
                "expected direct code key in $capturedKeys",
                "row-md:text:0:block:3" in capturedKeys,
            )
            assertTrue(
                "expected direct table header cell key in $capturedKeys",
                "row-md:text:0:block:4:header:cell:0" in capturedKeys,
            )
            assertTrue(
                "expected direct table body cell key in $capturedKeys",
                "row-md:text:0:block:4:row:0:cell:0" in capturedKeys,
            )
        } finally {
            withContext(NonCancellable) {
                composition.dispose()
                recomposer.close()
                runner.cancelAndJoin()
                io.mockk.unmockkStatic(vectorOwner, positionOwner, textOwner)
            }
        }
    }

    @Test
    fun `transcriptRowContentType separates user, user media, plain assistant, and rich assistant rows`() {
        val plainUser = ChatRow(
            message = StoredMessage(id = "u1", role = Roles.USER, text = "hi"),
            showTimeLabel = true,
        )
        val mediaUser = ChatRow(
            message = StoredMessage(id = "u2", role = Roles.USER, text = "look", imageBase64 = "abc"),
            showTimeLabel = false,
        )
        val plainAssistant = ChatRow(
            message = StoredMessage(id = "a1", role = Roles.ASSISTANT, text = "hello"),
            showTimeLabel = false,
            parts = listOf(Part.Text("hello")),
        )
        val thinkingAssistant = ChatRow(
            message = StoredMessage(id = "a2", role = Roles.ASSISTANT, text = "done"),
            showTimeLabel = false,
            parts = listOf(Part.Thinking("thought", tokens = 10, elapsedMs = 5), Part.Text("done")),
        )
        val mediaAssistant = ChatRow(
            message = StoredMessage(id = "a3", role = Roles.ASSISTANT, text = "img", imagesBase64 = listOf("xyz")),
            showTimeLabel = false,
            parts = listOf(Part.Text("img")),
        )

        assertEquals("user", transcriptRowContentType(plainUser))
        assertEquals("user-media", transcriptRowContentType(mediaUser))
        assertEquals("assistant-plain", transcriptRowContentType(plainAssistant))
        assertEquals("assistant-rich", transcriptRowContentType(thinkingAssistant))
        assertEquals("assistant-rich", transcriptRowContentType(mediaAssistant))
        assertFalse(isHeavyTranscriptRow(plainAssistant))
        assertTrue(isHeavyTranscriptRow(thinkingAssistant))
        assertTrue(isHeavyTranscriptRow(mediaAssistant))
    }

    @Test
    fun `drawerHomeCornerShape reuses preallocated shapes and hits exact boundaries`() {
        assertTrue(com.suixing.agent.ui.drawerHomeCornerShape(0f) === androidx.compose.ui.graphics.RectangleShape)
        assertTrue(com.suixing.agent.ui.drawerHomeCornerShape(-0.2f) === androidx.compose.ui.graphics.RectangleShape)
        val fullOpen = com.suixing.agent.ui.drawerHomeCornerShape(1f)
        assertTrue(com.suixing.agent.ui.drawerHomeCornerShape(0.10f) === fullOpen)
        assertTrue(com.suixing.agent.ui.drawerHomeCornerShape(0.55f) === fullOpen)
        val midFirst = com.suixing.agent.ui.drawerHomeCornerShape(0.05f)
        val midSecond = com.suixing.agent.ui.drawerHomeCornerShape(0.05f)
        assertTrue(midFirst === midSecond)
        assertFalse(midFirst === androidx.compose.ui.graphics.RectangleShape)
        assertFalse(midFirst === fullOpen)
    }

    @Test
    fun `firstTurnHeadline matches trimmed first non-blank line up to 8 chars without sequence allocation`() {
        val cases = listOf(
            "",
            "   \n\t\r\n  ",
            "hello",
            "  \n\r\n   第一行超过八个字符的内容   \n第二行",
            "\r\n  abc  \r\ndef",
            "12345678",
            "123456789",
        )
        for (input in cases) {
            val expected = input.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(8).orEmpty()
            assertEquals("mismatch for <$input>", expected, firstTurnHeadline(input))
        }
    }
}

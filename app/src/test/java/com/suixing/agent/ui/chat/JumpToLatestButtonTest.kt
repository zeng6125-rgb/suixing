package com.suixing.agent.ui.chat

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutScrollScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JumpToLatestButtonTest {
    @Test
    fun `latest glide keeps the last rail selection when its original jump is cancelled`() {
        val scroll = ChatScroll(LazyListState(), "chat", initialFollowing = false)
        scroll.pendingTurn = 1 to 24
        scroll.beginLatestGlide(token = 2, latest = 24, reading = 17)
        scroll.finishTurnNavigation(1)

        assertEquals(24, scroll.pendingTurn?.second)
        assertTrue(scroll.stickToBottom)
        scroll.finishTurnNavigation(2)
        assertNull(scroll.pendingTurn)
    }

    @Test
    fun `latest glide holds an already reached last turn but leaves earlier turns tracking the list`() {
        val scroll = ChatScroll(LazyListState(), "chat", initialFollowing = false)
        scroll.beginLatestGlide(token = 1, latest = 24, reading = 24)
        assertEquals(24, scroll.pendingTurn?.second)
        scroll.finishTurnNavigation(1)

        scroll.beginLatestGlide(token = 2, latest = 24, reading = 11)
        assertNull(scroll.pendingTurn)
    }

    @Test
    fun `interrupted glide cannot clear a subsequent rail tap`() {
        val scroll = ChatScroll(LazyListState(), "chat", initialFollowing = false)
        scroll.beginLatestGlide(token = 1, latest = 24, reading = 24)
        scroll.pendingTurn = 2 to 11
        scroll.finishTurnNavigation(1)
        assertEquals(11, scroll.pendingTurn?.second)

        scroll.beginLatestGlide(token = 3, latest = 24, reading = 24)
        assertNull(scroll.pendingTurn)
    }

    @Test
    fun `jumpToLatestBottomSpacePx matches composer and IME bottom inset math`() {
        // IME closed: navigation bar inset + composer height + 8dp gap - 18dp shadow inset.
        assertEquals(
            396,
            jumpToLatestBottomSpacePx(
                imePx = 0,
                navBarPx = 126,
                composerOuterHeightPx = 300,
                shadowInsetPx = 54,
                gapAboveComposerPx = 24,
            ),
        )
        // IME open above navigation bar: navBarPx is absorbed cleanly without double counting.
        assertEquals(
            1170,
            jumpToLatestBottomSpacePx(
                imePx = 900,
                navBarPx = 126,
                composerOuterHeightPx = 300,
                shadowInsetPx = 54,
                gapAboveComposerPx = 24,
            ),
        )
        // Partial IME transition below navBarPx still retains remaining navigation bar space.
        assertEquals(
            396,
            jumpToLatestBottomSpacePx(
                imePx = 60,
                navBarPx = 126,
                composerOuterHeightPx = 300,
                shadowInsetPx = 54,
                gapAboveComposerPx = 24,
            ),
        )
        // Negative space is clamped to 0.
        assertEquals(
            0,
            jumpToLatestBottomSpacePx(
                imePx = 0,
                navBarPx = 0,
                composerOuterHeightPx = 20,
                shadowInsetPx = 54,
                gapAboveComposerPx = 10,
            ),
        )
    }

    @Test
    fun `chooseLatestNavigationMode selects SmoothGlide only when presented and off bottom`() {
        assertEquals(
            LatestNavigationMode.SmoothGlide,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 1f,
                canScrollForward = true,
                totalItemsCount = 5,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = false,
                entranceProgress = 1f,
                canScrollForward = true,
                totalItemsCount = 5,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 0.99f,
                canScrollForward = true,
                totalItemsCount = 5,
            ),
        )
        assertEquals(
            LatestNavigationMode.ImmediatePin,
            chooseLatestNavigationMode(
                presented = true,
                entranceProgress = 1f,
                canScrollForward = false,
                totalItemsCount = 5,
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
    fun `navigationEndAlignmentError reports zero when bottom aligned and signed delta otherwise`() {
        // itemOffset(360) + itemSize(500) + afterContentPadding(140) - viewportEndOffset(1000) == 0
        assertEquals(0, navigationEndAlignmentError(360, 500, 140, 1000))
        // Scrolled up (bottom edge is below viewport end): positive scroll forward error.
        assertEquals(240, navigationEndAlignmentError(600, 500, 140, 1000))
        // Overshot past end: negative correction error.
        assertEquals(-60, navigationEndAlignmentError(300, 500, 140, 1000))
    }

    @Test
    fun `navigateTranscriptToLatest uses UserInput priority and exits when arrived or cancelled`() = runBlocking {
        val lastItem = mockk<LazyListItemInfo>(relaxed = true) {
            every { index } returns 4
            every { offset } returns 360
            every { size } returns 500
        }
        val layoutInfo = mockk<LazyListLayoutInfo>(relaxed = true) {
            every { totalItemsCount } returns 5
            every { visibleItemsInfo } returns listOf(lastItem)
            every { afterContentPadding } returns 140
            every { viewportEndOffset } returns 1000
        }
        val scrollPriorities = mutableListOf<MutatePriority>()
        var canForward = true
        val listState = mockk<LazyListState>(relaxed = true) {
            every { this@mockk.layoutInfo } returns layoutInfo
            every { canScrollForward } answers { canForward }
            coEvery { scroll(any(), any()) } coAnswers {
                scrollPriorities += firstArg<MutatePriority>()
                val block = secondArg<suspend ScrollScope.() -> Unit>()
                val scrollScope = object : ScrollScope {
                    override fun scrollBy(pixels: Float): Float = pixels
                }
                canForward = false
                scrollScope.block()
            }
        }
        val navigation = NavigationMotion()
        var prepared = false
        navigateTranscriptToLatest(
            listState = listState,
            navigation = navigation,
            tailRows = emptyList(),
            prepareRows = { prepared = true },
            shouldContinue = { true },
        )

        assertEquals(listOf(MutatePriority.UserInput), scrollPriorities)
        assertTrue(!prepared)

        // Cancelled before start: should not touch list.scroll.
        canForward = true
        scrollPriorities.clear()
        navigateTranscriptToLatest(
            listState = listState,
            navigation = navigation,
            tailRows = emptyList(),
            prepareRows = {},
            shouldContinue = { false },
        )
        assertTrue(scrollPriorities.isEmpty())
    }

    @Test
    fun `NavigationLandingController recovers when offscreen estimate has wrong sign`() {
        fun testCase(
            targetIndex: Int,
            firstVisible: Int,
            lastVisible: Int,
            reportedDistance: Int,
            expectPositive: Boolean,
        ) {
            var lastRequested = 0f
            val scope = object : LazyLayoutScrollScope {
                override val firstVisibleItemIndex: Int = firstVisible
                override val firstVisibleItemScrollOffset: Int = 0
                override val lastVisibleItemIndex: Int = lastVisible
                override val itemCount: Int = 11
                override fun snapToItem(index: Int, offset: Int) = Unit
                override fun calculateDistanceTo(targetIndex: Int, targetOffset: Int): Int = reportedDistance
                override fun scrollBy(pixels: Float): Float {
                    lastRequested = pixels
                    return pixels
                }
            }
            val controller = NavigationLandingController(targetIndex = targetIndex, targetOffset = 0)
            val result = controller.scrollFrame(scope, frameDeltaNanos = 16_666_667L, viewportHeight = 1_000)
            assertEquals(NavigationFrameResult.Continue, result)
            if (expectPositive) {
                assertTrue("Expected positive scroll for downward target, got $lastRequested", lastRequested > 0f)
            } else {
                assertTrue("Expected negative scroll for upward target, got $lastRequested", lastRequested < 0f)
            }
        }

        // Target below viewport reporting 0 or negative estimate must still scroll down.
        testCase(targetIndex = 10, firstVisible = 0, lastVisible = 3, reportedDistance = 0, expectPositive = true)
        testCase(targetIndex = 10, firstVisible = 0, lastVisible = 3, reportedDistance = -100, expectPositive = true)

        // Target above viewport reporting 0 or positive estimate must still scroll up.
        testCase(targetIndex = 0, firstVisible = 5, lastVisible = 8, reportedDistance = 0, expectPositive = false)
        testCase(targetIndex = 0, firstVisible = 5, lastVisible = 8, reportedDistance = 100, expectPositive = false)
    }

    @Test
    fun `NavigationLandingController returns ScrollClamped immediately when scrollBy consumes zero on tiny delta`() {
        var lastRequested = 0f
        val scope = object : LazyLayoutScrollScope {
            override val firstVisibleItemIndex: Int = 8
            override val firstVisibleItemScrollOffset: Int = 0
            override val lastVisibleItemIndex: Int = 10
            override val itemCount: Int = 11
            override fun snapToItem(index: Int, offset: Int) = Unit
            override fun calculateDistanceTo(targetIndex: Int, targetOffset: Int): Int = 1
            override fun scrollBy(pixels: Float): Float {
                lastRequested = pixels
                return 0f
            }
        }
        val controller = NavigationLandingController(targetIndex = 10, targetOffset = 0)
        // Small frame delta yields 0f < requested <= 0.5f; consuming 0f must still report ScrollClamped.
        val result = controller.scrollFrame(scope, frameDeltaNanos = 1_000_000L, viewportHeight = 1_000)
        assertTrue("Expected tiny positive request <= 0.5px, got $lastRequested", lastRequested > 0f && lastRequested <= 0.5f)
        assertEquals(NavigationFrameResult.ScrollClamped, result)
    }

    @Test
    fun `NavigationLandingController reports ScrollClamped when distance is non-positive but canScrollForward is true`() {
        val scope = object : LazyLayoutScrollScope {
            override val firstVisibleItemIndex: Int = 8
            override val firstVisibleItemScrollOffset: Int = 0
            override val lastVisibleItemIndex: Int = 10
            override val itemCount: Int = 11
            override fun snapToItem(index: Int, offset: Int) = Unit
            override fun calculateDistanceTo(targetIndex: Int, targetOffset: Int): Int = 0
            override fun scrollBy(pixels: Float): Float = pixels
        }
        val controller = NavigationLandingController(
            targetIndex = 10,
            targetOffset = 0,
            measuredDistance = { 0 },
            canScrollForward = { true },
        )
        assertEquals(
            NavigationFrameResult.ScrollClamped,
            controller.scrollFrame(scope, frameDeltaNanos = 0L, viewportHeight = 1_000),
        )
    }

    @Test
    fun `navigateTranscriptToLatest returns promptly when prepScope decouples blocking prepareRows`() = runBlocking {
        val lastItem = mockk<LazyListItemInfo>(relaxed = true) {
            every { index } returns 4
            every { offset } returns 360
            every { size } returns 500
        }
        val layoutInfo = mockk<LazyListLayoutInfo>(relaxed = true) {
            every { totalItemsCount } returns 5
            every { visibleItemsInfo } returns listOf(lastItem)
            every { afterContentPadding } returns 140
            every { viewportEndOffset } returns 1000
        }
        var canForward = true
        val listState = mockk<LazyListState>(relaxed = true) {
            every { this@mockk.layoutInfo } returns layoutInfo
            every { canScrollForward } answers { canForward }
            coEvery { scroll(any(), any()) } coAnswers {
                val block = secondArg<suspend ScrollScope.() -> Unit>()
                val scrollScope = object : ScrollScope {
                    override fun scrollBy(pixels: Float): Float = pixels
                }
                canForward = false
                scrollScope.block()
            }
        }
        val prepStarted = CompletableDeferred<Unit>()
        val neverFinishes = CompletableDeferred<Unit>()
        val prepScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val row = mockk<ChatRow>(relaxed = true)
            navigateTranscriptToLatest(
                listState = listState,
                navigation = NavigationMotion(),
                tailRows = listOf(row),
                prepareRows = {
                    prepStarted.complete(Unit)
                    neverFinishes.await()
                },
                shouldContinue = { true },
                prepScope = prepScope,
            )
            assertTrue(prepStarted.isCompleted)
        } finally {
            prepScope.cancel()
        }
    }

    @Test
    fun `pinToBottomForced uses UserInput priority and drives scrollBy fallback until bottom`() = runBlocking {
        val layoutInfo = mockk<LazyListLayoutInfo>(relaxed = true) {
            every { totalItemsCount } returns 12
        }
        val scrollPriorities = mutableListOf<MutatePriority>()
        val scrollByDeltas = mutableListOf<Float>()
        var remainingForwardCalls = 2
        val listState = mockk<LazyListState>(relaxed = true) {
            every { this@mockk.layoutInfo } returns layoutInfo
            every { canScrollForward } answers { remainingForwardCalls > 0 }
            coEvery { scroll(any(), any()) } coAnswers {
                scrollPriorities += firstArg<MutatePriority>()
                val block = secondArg<suspend ScrollScope.() -> Unit>()
                val scrollScope = object : ScrollScope {
                    override fun scrollBy(pixels: Float): Float {
                        scrollByDeltas += pixels
                        remainingForwardCalls--
                        return pixels
                    }
                }
                scrollScope.block()
            }
        }

        listState.pinToBottomForced(expectedItemCount = 12)

        assertEquals(listOf(MutatePriority.UserInput), scrollPriorities)
        assertEquals(listOf(100_000f, 100_000f), scrollByDeltas)
    }
}

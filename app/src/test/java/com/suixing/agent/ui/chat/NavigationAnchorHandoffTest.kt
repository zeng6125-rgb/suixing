package com.suixing.agent.ui.chat

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.Runs
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Exercise the real position owner with measurement ahead of child coordinate placement. */
class NavigationAnchorHandoffTest {
    private lateinit var list: LazyListState
    private lateinit var layout: LazyListLayoutInfo
    private lateinit var owner: TranscriptPosition
    private var textY = 100f
    private var reading = true
    private var following = false
    private var rowIndex = 8
    private var rowOffset = 90
    private var homeY = 0f
    private var homeScale = 1f
    private lateinit var viewport: LayoutCoordinates

    @Before fun setUp() {
        mockkStatic(SystemClock::class)
        every { SystemClock.uptimeMillis() } returns 1000L
        mockkStatic("androidx.compose.ui.layout.LayoutCoordinatesKt")
        list = mockk(relaxed = true)
        layout = mockk<LazyListLayoutInfo>()
        val item = mockk<LazyListItemInfo>()
        every { item.key } returns "row"
        every { item.index } answers { rowIndex }
        every { item.offset } answers { rowOffset }
        every { layout.visibleItemsInfo } returns listOf(item)
        every { layout.beforeContentPadding } returns 0
        every { layout.afterContentPadding } returns 0
        every { layout.viewportSize } returns IntSize(1000, 1000)
        every { layout.totalItemsCount } returns 0
        every { list.layoutInfo } returns layout
        every { list.firstVisibleItemIndex } returns 2
        every { list.firstVisibleItemScrollOffset } returns 100
        every { list.requestScrollToItem(any(), any()) } just Runs
        val root = mockk<LayoutCoordinates>().also { viewport = it }
        every { root.isAttached } returns true
        every { root.positionInRoot() } answers { Offset(0f, homeY) }
        val coordinates = mockk<LayoutCoordinates>()
        every { coordinates.isAttached } returns true
        every { coordinates.size } returns IntSize(200, 500)
        every { coordinates.positionInRoot() } answers { Offset(0f, homeY + textY * homeScale) }
        every { coordinates.boundsInRoot() } answers {
            Rect(0f, homeY + textY * homeScale, 200f * homeScale, homeY + (textY + 500f) * homeScale)
        }
        every { root.localPositionOf(coordinates, any()) } answers {
            val point = Offset(secondArg<Long>())
            Offset(point.x, textY + point.y)
        }
        every { coordinates.localPositionOf(root, any()) } answers {
            val point = Offset(secondArg<Long>())
            Offset(point.x, point.y - textY)
        }
        every { root.localBoundingBoxOf(coordinates, any()) } answers { Rect(0f, textY, 200f, textY + 500f) }
        val text = mockk<TextLayoutResult>()
        val input = mockk<TextLayoutInput>()
        every { input.text } returns AnnotatedString("the text being read")
        every { text.layoutInput } returns input
        every { text.lineCount } returns 1
        every { text.getLineForVerticalPosition(any()) } returns 0
        every { text.getLineStart(0) } returns 0
        every { text.getLineTop(0) } returns 0f
        every { text.getLineForOffset(any()) } returns 0
        owner = TranscriptPosition(list).also {
            it.reading = { reading }
            it.following = { following }
        }
        owner.viewportPlaced(root)
        owner.textPlaced("text", "row", coordinates) { text }
        owner.interactionChanged()
        clearMocks(list, answers = false)
    }

    @After fun tearDown() {
        unmockkStatic(SystemClock::class)
        unmockkStatic("androidx.compose.ui.layout.LayoutCoordinatesKt")
    }

    @Test fun `paging repairs a taller prepended row during placement and releases at the settled position`() {
        owner.remove("text") // A non-text row still preserves its item offset.
        var remeasures = 0
        owner.attach { remeasures++ }
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        verify(exactly = 1) { list.requestScrollToItem(8, -90) }
        clearMocks(list, answers = false)
        remeasures = 0

        rowOffset = 240
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -90) }
        assertEquals(1, remeasures)
        owner.contentPlaced() // A clamp must not enqueue the same measure indefinitely.
        verify(exactly = 1) { list.requestScrollToItem(8, -90) }

        rowOffset = 90
        owner.finishEarlierPage(target)
        owner.contentPlaced()
        rowOffset = 200
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -90) }
    }

    @Test fun `a gesture during page preparation prevents later pullback to the old offset`() {
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        clearMocks(list, answers = false)

        reading = false
        owner.interactionChanged()
        rowOffset = -140
        owner.contentPlaced()
        reading = true
        owner.interactionChanged()
        owner.finishEarlierPage(target)
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `paging keeps the visible line when text reflows inside a stationary row`() {
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        clearMocks(list, answers = false)

        textY += 7
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -83) }
    }

    @Test fun `a replaced text block falls back to the last corrected offset`() {
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        textY += 7
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -83) }
        clearMocks(list, answers = false)

        owner.remove("text")
        rowOffset = 83
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `paging resolves the current index if growth pushes the anchor out of view`() {
        var incomingIndex = 8
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { incomingIndex }
        clearMocks(list, answers = false)

        incomingIndex = 12
        every { layout.visibleItemsInfo } returns emptyList()
        owner.finishEarlierPage(target)
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(12, -90) }
        verify(exactly = 0) { list.requestScrollToItem(8, -90) }
    }

    @Test fun `paging keeps non-text row content aligned when header above it is removed`() {
        owner.remove("text")
        var contentY = 120f
        val body = mockk<LayoutCoordinates>()
        every { body.isAttached } returns true
        every { viewport.localPositionOf(body, Offset.Zero) } answers { Offset(0f, contentY) }
        owner.rowContentPlaced("row", body)

        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        clearMocks(list, answers = false)

        contentY = 90f
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -120) }

        rowOffset = 120
        contentY = 120f
        owner.finishEarlierPage(target)
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -120) }
    }

    @Test fun `clamped last page stops repairing and re-captures after release`() {
        var remeasures = 0
        owner.attach { remeasures++ }
        val target = EarlierPageTarget(8, -90, "row")
        owner.placeEarlierPage(target) { 8 }
        clearMocks(list, answers = false)
        remeasures = 0

        textY = 46f
        every { list.firstVisibleItemIndex } returns 0
        every { list.firstVisibleItemScrollOffset } returns 0
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -144) }
        assertEquals(1, remeasures)

        // List stays clamped at the top; repeat placement does not keep invalidating.
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -144) }
        assertEquals(1, remeasures)

        owner.finishEarlierPage(target)
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -144) }

        // Next idle frame establishes a fresh anchor at the clamped position without pullback.
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(8, -144) }
    }

    @Test fun `paging defers scroll until lazy list reflects the expanded item count`() {
        owner.remove("text")
        var remeasures = 0
        owner.attach { remeasures++ }
        var totalItems = 26
        rowIndex = 1
        rowOffset = 156
        every { layout.totalItemsCount } answers { totalItems }
        every { list.firstVisibleItemIndex } returns 0
        every { list.firstVisibleItemScrollOffset } returns 0

        val target = EarlierPageTarget(25, -231, "row")
        owner.placeEarlierPage(target, expectedItemCount = 50) { 25 }
        // Must not scroll to index 25 while LazyColumn still has only 26 old items.
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
        assertEquals(true, owner.isWaitingForEarlierList(target))

        // Old-list measure pass keeps the pre-insert viewport completely stationary.
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
        assertEquals(true, owner.isWaitingForEarlierList(target))

        // The moment LazyColumn measures the expanded 50-item list, repair fires synchronously
        // in the same measure/layout pass before draw.
        totalItems = 50
        every { layout.visibleItemsInfo } returns emptyList()
        remeasures = 0
        owner.contentPlaced()
        assertEquals(false, owner.isWaitingForEarlierList(target))
        verify(exactly = 1) { list.requestScrollToItem(25, -231) }
        assertEquals(1, remeasures)

        // Second in-frame pass lands directly on the target anchor with zero extra scrolls.
        val landed = mockk<LazyListItemInfo>()
        every { landed.key } returns "row"
        every { landed.index } returns 25
        every { landed.offset } returns 231
        every { layout.visibleItemsInfo } returns listOf(landed)
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(25, -231) }
    }

    @Test fun `navigation and delayed interaction notification cannot capture before placement`() {
        owner.rebaseAfterNavigation()
        owner.interactionChanged() // The delayed snapshotFlow callback also arrives before placement.
        textY = 140f // The child now receives the position already described by lazy layoutInfo.
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }

        textY = 155f // Later genuine content growth must still be anchored normally.
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(2, 115) }
    }

    @Test fun `cancelled navigation waits for a readable placement instead of restoring its old point`() {
        reading = false
        owner.rebaseAfterNavigation()
        textY = 140f
        owner.contentPlaced()
        reading = true
        owner.interactionChanged()
        textY = 170f
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `normal reading interaction still captures immediately`() {
        owner.interactionChanged()
        textY = 120f
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(2, 120) }
    }

    @Test fun `active scrolling places the viewport without observing lazy list geometry`() {
        reading = false
        owner.viewportPlaced(viewport)
        owner.contentPlaced()

        verify(exactly = 0) { list.layoutInfo }
    }

    @Test fun `drawer layer translation and scale do not repair an unchanged reading position`() {
        homeY = 180f
        homeScale = .95f
        owner.viewportPlaced(viewport)
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }

        homeY = 0f
        homeScale = 1f
        owner.viewportPlaced(viewport)
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `real text growth while home is scaled repairs in viewport pixels`() {
        homeY = 180f
        homeScale = .95f
        owner.viewportPlaced(viewport)
        owner.rebaseAfterNavigation()
        owner.contentPlaced()
        textY += 20f
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(2, 120) }
    }

    @Test fun `an unreadable press window keeps the point so a settled row is repaired`() {
        // Finger down: reading becomes unavailable. The old behaviour dropped the point
        // here, so a live→settled height change in that window went uncompensated.
        reading = false
        owner.interactionChanged()
        // The run settles while the finger is still down: content grows above the reader.
        textY = 170f
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }

        // On release the SAME pre-settle point must repair the jump exactly once.
        reading = true
        owner.interactionChanged()
        owner.contentPlaced()
        verify(exactly = 1) { list.requestScrollToItem(2, 170) }
    }

    @Test fun `a real scroll during the unreadable window drops the stale point`() {
        reading = false
        owner.interactionChanged()
        // The user genuinely scrolls: the old Y no longer describes what they read.
        every { list.firstVisibleItemIndex } returns 5
        every { list.firstVisibleItemScrollOffset } returns 40
        textY = 170f
        owner.contentPlaced()
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }

        reading = true
        owner.interactionChanged()
        owner.contentPlaced()
        // A fresh point is captured from the post-scroll geometry; no pull-back repair.
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `following pins to the tail even when the reader is far from the last item`() {
        // 流式输出把 firstVisibleItemIndex 推得离末尾很远；追底必须仍然发生，
        // 不能被任何「末尾附近才 pin」的守卫挡掉（那会破坏流式追底）。
        following = true
        every { layout.totalItemsCount } returns 40
        every { list.canScrollForward } returns true
        every { list.firstVisibleItemIndex } returns 2
        val root = mockk<LayoutCoordinates>()
        every { root.positionInRoot() } returns Offset.Zero
        owner.viewportPlaced(root)
        verify(exactly = 1) { list.requestScrollToItem(39, TRANSCRIPT_END_OFFSET) }
    }

    @Test fun `following does not pin when the list cannot scroll forward`() {
        following = true
        every { layout.totalItemsCount } returns 40
        every { list.canScrollForward } returns false
        val root = mockk<LayoutCoordinates>()
        every { root.positionInRoot() } returns Offset.Zero
        owner.viewportPlaced(root)
        verify(exactly = 0) { list.requestScrollToItem(any(), any()) }
    }

    @Test fun `rowTopInsetPx measures leading header height above row content`() {
        every { layout.beforeContentPadding } returns 200
        val contentCoords = mockk<LayoutCoordinates>()
        every { contentCoords.isAttached } returns true
        every { viewport.localPositionOf(contentCoords, Offset.Zero) } returns Offset(0f, 464f)
        owner.rowContentPlaced("row", contentCoords)
        // Item top in viewport is beforeContentPadding(200) + itemOffset(180) = 380; content starts at 464 -> 84px header.
        assertEquals(84, owner.rowTopInsetPx("row", itemOffset = 180))
        assertEquals(0, owner.rowTopInsetPx("missing", itemOffset = 180))
    }
}

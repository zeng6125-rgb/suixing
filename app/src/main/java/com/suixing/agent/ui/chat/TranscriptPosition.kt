package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LocalTranscriptPosition = compositionLocalOf<TranscriptPosition?> { null }
internal val LocalReadingTextKey = compositionLocalOf<String?> { null }
internal val LocalReadingRowKey = compositionLocalOf<String?> { null }

/** Layout owns positioning. No coroutine observes a drawn frame and then pulls it back. */
@androidx.compose.runtime.Stable
internal class TranscriptPosition(private val list: LazyListState) {
    var following: () -> Boolean = { false }
    var reading: () -> Boolean = { false }
    var latestStillWanted: () -> Boolean = { true }
    private var latestRequested = false
    private var invalidate: (() -> Unit)? = null
    private var viewportCoordinates: LayoutCoordinates? = null
    private val regions = LinkedHashMap<Any, TextRegion>()
    private val contentRegions = LinkedHashMap<Any, LayoutCoordinates>()
    private val visibleRows = HashSet<Any>()
    private var anchor: ReadingPoint? = null
    private var hasLastRepair = false
    private var lastRepairIndex = 0
    private var lastRepairOffset = 0
    private var lastRepairTarget = 0
    private var userChangeUntil = 0L
    private var userTransitions = 0
    private var captureAfterPlacement = false
    private var earlierPage: EarlierPagePlacement? = null
    /** List position at the moment reading became unavailable (press / fling). */
    private var hasUnreadableAt = false
    private var unreadableIndex = 0
    private var unreadableOffset = 0
    private var nestedScrolls by mutableStateOf<Set<LazyListState>>(emptySet())
    val nestedScrolling: Boolean get() = nestedScrolls.isNotEmpty() && nestedScrolls.any { it.isScrollInProgress }

    private fun clearLastRepair() {
        hasLastRepair = false
    }

    private fun matchesLastRepair(index: Int, offset: Int, target: Int): Boolean =
        hasLastRepair && lastRepairIndex == index && lastRepairOffset == offset && lastRepairTarget == target

    private fun recordLastRepair(index: Int, offset: Int, target: Int) {
        hasLastRepair = true
        lastRepairIndex = index
        lastRepairOffset = offset
        lastRepairTarget = target
    }

    private fun containsRowKey(items: List<LazyListItemInfo>, key: Any): Boolean {
        for (i in 0 until items.size) {
            if (items[i].key == key) return true
        }
        return false
    }

    fun registerNestedScroll(state: LazyListState) {
        nestedScrolls = nestedScrolls + state
        interactionChanged()
    }

    fun unregisterNestedScroll(state: LazyListState) {
        nestedScrolls = nestedScrolls - state
        interactionChanged()
    }

    fun pauseForUserChange() {
        earlierPage = null
        userChangeUntil = android.os.SystemClock.uptimeMillis() + PROCESS_EXPAND_MS + 48L
        anchor = null
        clearLastRepair()
    }

    fun beginRevealTransition(): Boolean {
        if (android.os.SystemClock.uptimeMillis() >= userChangeUntil && userTransitions == 0) return false
        userTransitions++
        return true
    }

    fun endRevealTransition() {
        userTransitions = (userTransitions - 1).coerceAtLeast(0)
        if (userTransitions == 0) userChangeUntil = android.os.SystemClock.uptimeMillis() + 32L
        anchor = null
        clearLastRepair()
    }

    private fun canRead(): Boolean = reading() && !nestedScrolling && userTransitions == 0 &&
        android.os.SystemClock.uptimeMillis() >= userChangeUntil

    fun attach(invalidate: () -> Unit) { this.invalidate = invalidate }
    /** Explicit clicks survive scroll cancellation and a tail that has not been measured yet. */
    fun requestLatest() {
        earlierPage = null
        latestRequested = true
        anchor = null
        clearLastRepair()
        captureAfterPlacement = false
        val count = list.layoutInfo.totalItemsCount
        if (count > 0) list.requestScrollToItem(count - 1, TRANSCRIPT_END_OFFSET)
        invalidate?.invoke()
    }

    fun detach() {
        invalidate = null
        viewportCoordinates = null
        regions.clear()
        contentRegions.clear()
        visibleRows.clear()
        anchor = null
        clearLastRepair()
        hasUnreadableAt = false
        captureAfterPlacement = false
        earlierPage = null
        latestRequested = false
    }

    fun viewportPlaced(coordinates: LayoutCoordinates) {
        viewportCoordinates = coordinates
        if (latestRequested && !latestStillWanted()) latestRequested = false
        if (latestRequested || (following() && !nestedScrolling)) {
            anchor = null
            clearLastRepair()
            val canScrollForward = list.canScrollForward
            val count = if (latestRequested || canScrollForward) list.layoutInfo.totalItemsCount else 0
            if (latestRequested && count > 0 && !canScrollForward) {
                latestRequested = false
            }
            if (canScrollForward && count > 0) {
                list.requestScrollToItem(count - 1, TRANSCRIPT_END_OFFSET)
                // requestScrollToItem's snapshot notification alone may be delivered
                // later. Explicitly enqueue a new measure during placement, which the
                // owner's measure/layout pass drains before drawing this frame.
                invalidate?.invoke()
            }
        }
        // Do NOT drop the point merely because reading is temporarily unavailable
        // (finger down / fling). A run may settle in that window; keeping the point
        // is what lets contentPlaced() repair the live→settled height change once
        // the reader is idle, instead of latching the jumped geometry.
    }

    /**
     * An interaction (press / scroll / follow switch) changed the readable state.
     *
     * Navigation deliberately clears the point ([rebaseAfterNavigation]) and a normal
     * idle interaction re-captures it right away. But when reading becomes *unavailable*
     * because a finger is down or a fling is in progress, a run can finish in exactly that
     * window: the live card's height changes under the same item key, and clearing the point
     * here would leave that delta uncompensated — the next idle pass would capture a fresh
     * point from the already-jumped geometry, a permanent one-shot jump. So we freeze the
     * point across that window, but only while the LIST POSITION IS UNCHANGED: if the user
     * actually scrolled, the old point no longer describes what they are reading and must
     * be dropped — compensating a still-visible region against a pre-scroll Y would pull
     * the reader back against their own gesture.
     */
    fun interactionChanged() {
        if (earlierPage != null && (!reading() || nestedScrolling)) earlierPage = null
        if (!canRead()) {
            val currentIndex = list.firstVisibleItemIndex
            val currentOffset = list.firstVisibleItemScrollOffset
            if (!hasUnreadableAt) {
                hasUnreadableAt = true
                unreadableIndex = currentIndex
                unreadableOffset = currentOffset
            } else if (unreadableIndex != currentIndex || unreadableOffset != currentOffset) {
                // A real scroll during the unreadable window: the old anchor is stale.
                anchor = null
                clearLastRepair()
                captureAfterPlacement = true
                hasUnreadableAt = false
            }
            // While a press/fling owns scrolling there is no anchor repair to perform.
            // Reading's next idle transition requests the required placement once.
            // A follow-only idle transition still needs one pass if text grew meanwhile.
            if (following() && !nestedScrolling && list.canScrollForward) invalidate?.invoke()
            return
        }
        // Reading resumed. Repair only if the list never moved; otherwise re-capture fresh.
        val moved = hasUnreadableAt && (
            unreadableIndex != list.firstVisibleItemIndex ||
                unreadableOffset != list.firstVisibleItemScrollOffset
            )
        hasUnreadableAt = false
        if (moved) {
            anchor = null
            clearLastRepair()
            // A child's remaining fling can update the parent offset before its text is placed.
            captureAfterPlacement = true
        }
        if (anchor == null && !captureAfterPlacement) anchor = capture()
        invalidate?.invoke()
    }

    /** Navigation handoff; coordinates must belong to the final child placement. */
    fun rebaseAfterNavigation() {
        earlierPage = null
        anchor = null
        clearLastRepair()
        // LazyList's placement-only scroll fast path updates layoutInfo before text
        // LayoutCoordinates move. Neither this callback nor a delayed interaction
        // observer may capture that mixed-generation geometry as a reading point.
        captureAfterPlacement = true
        invalidate?.invoke()
    }

    fun placeEarlierPage(
        target: EarlierPageTarget,
        expectedItemCount: Int? = null,
        incomingIndex: (Any) -> Int?,
    ) {
        // ChatEarlierPaging already waited for viewportIdle(). Capture the pre-insert text line
        // and bubble Y unconditionally while the viewport is attached so a recent scroll-to-top
        // gesture cannot leave point/contentY null and disable sub-pixel anchor repair.
        val attached = viewportCoordinates?.isAttached == true
        val point = if (attached) capture() else null
        val contentY = if (attached) captureRowContentY(target.key) else null
        val currentLayout = list.layoutInfo
        val preInsertTotal = currentLayout.totalItemsCount
        val preInsertAnchorIndex = currentLayout.visibleItemsInfo.firstOrNull { it.key == target.key }?.index
        val deferUntilListGrows = expectedItemCount != null &&
            expectedItemCount != preInsertTotal &&
            (preInsertAnchorIndex == null || preInsertAnchorIndex != target.index)
        rebaseAfterNavigation()
        earlierPage = EarlierPagePlacement(
            target = target,
            incomingIndex = incomingIndex,
            point = point,
            targetContentY = contentY,
            preInsertTotalItems = preInsertTotal,
            preInsertAnchorIndex = preInsertAnchorIndex,
            waitingForNewList = deferUntilListGrows,
        )
        if (!deferUntilListGrows) {
            list.requestScrollToItem(target.index, target.scrollOffset)
        }
        invalidate?.invoke()
    }

    internal fun isWaitingForEarlierList(target: EarlierPageTarget): Boolean {
        val page = earlierPage ?: return false
        return page.target === target && page.waitingForNewList
    }

    /** Measured height above a row's bubble content (e.g. a leading time label + spacer). */
    fun rowTopInsetPx(rowKey: Any, itemOffset: Int): Int {
        val contentY = captureRowContentY(rowKey) ?: return 0
        val itemTopY = list.layoutInfo.beforeContentPadding + itemOffset
        return (contentY - itemTopY).roundToInt().coerceAtLeast(0)
    }

    fun finishEarlierPage(target: EarlierPageTarget) {
        val page = earlierPage ?: return
        if (page.target !== target) return
        page.releaseAfterPlacement = true
        invalidate?.invoke()
    }

    private fun capture(): ReadingPoint? {
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return null
        // Only an idle reading capture needs the transcript geometry. Reading it from
        // viewportPlaced would subscribe that placement to every lazy scroll offset.
        val layout = list.layoutInfo
        val top = layout.beforeContentPadding.toFloat()
        val bottom = (layout.viewportSize.height - layout.afterContentPadding).toFloat()
        val probe = top + 24f
        visibleRows.clear()
        for (item in layout.visibleItemsInfo) visibleRows.add(item.key)
        var nearest: TextRegion? = null
        var nearestResult: TextLayoutResult? = null
        var nearestDistance = Float.POSITIVE_INFINITY
        for (candidate in regions.values) {
            if (candidate.rowKey !in visibleRows || !candidate.coordinates.isAttached) continue
            val bounds = viewport.localBoundingBoxOf(candidate.coordinates, clipBounds = true)
            if (bounds.height <= 0f || bounds.top >= bottom || bounds.bottom <= top) continue
            val candidateResult = candidate.layout() ?: continue
            if (candidateResult.lineCount == 0 || candidateResult.layoutInput.text.text.isEmpty()) continue
            val distance = if (probe >= bounds.top && probe <= bounds.bottom) 0f else abs(bounds.top - probe)
            if (distance < nearestDistance) {
                nearest = candidate
                nearestResult = candidateResult
                nearestDistance = distance
                if (distance == 0f) break
            }
        }
        val region = nearest ?: return null
        val result = nearestResult ?: return null
        val textProbe = region.coordinates.localPositionOf(viewport, Offset(0f, probe))
        val line = result.getLineForVerticalPosition(textProbe.y.coerceAtLeast(0f))
        val offset = result.getLineStart(line)
        val text = result.layoutInput.text.text
        return ReadingPoint(
            key = region.key,
            rowKey = region.rowKey,
            offset = offset,
            sample = text.substring(offset, (offset + 32).coerceAtMost(text.length)),
            y = viewport.localPositionOf(region.coordinates, Offset(0f, result.getLineTop(line))).y,
        )
    }

    fun rowContentPlaced(rowKey: Any, coordinates: LayoutCoordinates) {
        contentRegions[rowKey] = coordinates
    }

    fun removeRowContent(rowKey: Any) {
        contentRegions.remove(rowKey)
    }

    private fun captureRowContentY(rowKey: Any): Float? {
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return null
        val coordinates = contentRegions[rowKey]?.takeIf { it.isAttached } ?: return null
        return viewport.localPositionOf(coordinates, Offset.Zero).y
    }

    private fun rowContentDelta(rowKey: Any, expectedY: Float, items: List<LazyListItemInfo>): Int? {
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return null
        val coordinates = contentRegions[rowKey]?.takeIf { it.isAttached } ?: return null
        if (!containsRowKey(items, rowKey)) return null
        return (viewport.localPositionOf(coordinates, Offset.Zero).y - expectedY).roundToInt()
    }

    fun textPlaced(key: Any, rowKey: String, coordinates: LayoutCoordinates, layout: () -> TextLayoutResult?) {
        // Placement runs again during scrolling even when the text is unchanged.
        // Retain its record rather than allocate one for every cell on every pass.
        val region = regions[key]
        if (region == null) {
            regions[key] = TextRegion(key, rowKey, coordinates, layout)
        } else {
            region.rowKey = rowKey
            region.coordinates = coordinates
            region.layout = layout
        }
    }

    /** Resolve a single anchor only after every descendant has its final position. */
    fun contentPlaced() {
        if (preserveEarlierPage()) return
        if (!canRead()) return
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return
        if (captureAfterPlacement) {
            // The owner calls here only after child.place() has placed all descendants.
            // Establish the new point without repairing against a pre-navigation Y.
            captureAfterPlacement = false
            anchor = capture()
            clearLastRepair()
            return
        }
        val point = anchor ?: capture()?.also { anchor = it } ?: return
        val visibleItems = list.layoutInfo.visibleItemsInfo
        var activePoint = point
        var region = regions[point.key]
        if (region == null) {
            if (!containsRowKey(visibleItems, point.rowKey)) return
            val relocated = relocateReadingPoint(viewport, point) ?: return
            activePoint = relocated.first
            region = relocated.second
            anchor = activePoint
        }
        val coordinates = region.coordinates
        if (!coordinates.isAttached || !containsRowKey(visibleItems, region.rowKey)) return
        val textLayout = region.layout() ?: return
        if (textLayout.lineCount == 0) return
        val text = textLayout.layoutInput.text.text
        // Transient empty text while inline spans finish preparing must not discard the reader's anchor.
        if (text.isEmpty() && activePoint.sample.isNotEmpty()) return
        var resolvedLayout = textLayout
        var resolvedCoordinates = coordinates
        var offset = activePoint.offsetIn(text)
        if (offset == null) {
            val relocated = relocateReadingPoint(viewport, activePoint)
            if (relocated != null) {
                activePoint = relocated.first
                region = relocated.second
                anchor = activePoint
                resolvedCoordinates = region.coordinates
                resolvedLayout = region.layout() ?: return
                offset = activePoint.offsetIn(resolvedLayout.layoutInput.text.text)
            }
        }
        if (offset == null) {
            // Parsing may replace/repartition this block under the same ordinal.
            // Its old character offset no longer identifies the reader's text.
            // Drop that point instead of pulling unrelated content to the old Y.
            anchor = null
            clearLastRepair()
            return
        }
        val delta = activePoint.delta(viewport, resolvedCoordinates, resolvedLayout, offset)
        if (delta == 0) { clearLastRepair(); return }
        // The first lazy item may change after prepend. Use this pass's current
        // index/offset, rather than retaining an obsolete index with the text point.
        val firstIndex = list.firstVisibleItemIndex
        val firstOffset = list.firstVisibleItemScrollOffset
        val target = readingScrollOffset(firstOffset, delta)
        // A changed/shortened document can make the old point physically unreachable.
        // Never keep invalidating at an end clamp when another pass cannot improve it.
        if (target == firstOffset || matchesLastRepair(firstIndex, firstOffset, target)) return
        recordLastRepair(firstIndex, firstOffset, target)
        list.requestScrollToItem(firstIndex, target)
        invalidate?.invoke()
    }

    private fun preserveEarlierPage(): Boolean {
        val page = earlierPage ?: return false
        if (reading() && !nestedScrolling) {
            val target = page.target
            val items = list.layoutInfo.visibleItemsInfo
            if (page.waitingForNewList) {
                val currentTotal = list.layoutInfo.totalItemsCount
                val stillOldList = currentTotal == page.preInsertTotalItems &&
                    (page.preInsertAnchorIndex == null ||
                        items.any { it.key == target.key && it.index == page.preInsertAnchorIndex })
                if (stillOldList) {
                    if (!page.releaseAfterPlacement) return true
                    earlierPage = null
                    return false
                }
                page.waitingForNewList = false
            }
            val item = items.firstOrNull { it.key == target.key }
            val measuredOffset = item?.let { -it.offset }
            val lineDelta = page.point?.let { readingLineDelta(it, items) }
            if (lineDelta != null) page.lineResolved = true
            val delta = lineDelta ?: if (!page.lineResolved && item != null) {
                page.targetContentY?.let { rowContentDelta(target.key, it, items) }
            } else null
            if (delta == 0) {
                if (measuredOffset != null) page.fallbackOffset = measuredOffset
                page.lastRepair = null
            } else if (delta == null && measuredOffset == page.fallbackOffset) {
                page.lastRepair = null
            } else {
                val index = item?.index ?: if (delta != null) list.firstVisibleItemIndex else page.incomingIndex(target.key)
                val offset = if (delta != null) {
                    readingScrollOffset(measuredOffset ?: list.firstVisibleItemScrollOffset, delta)
                } else page.fallbackOffset
                val repair = index?.let {
                    EarlierPageRepair(it, offset, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, item?.offset)
                }
                if (repair != null && repair != page.lastRepair) {
                    page.lastRepair = repair
                    if (delta != null && item != null) page.fallbackOffset = offset
                    // Drain the correction before this layout is drawn.
                    list.requestScrollToItem(repair.targetIndex, offset)
                    invalidate?.invoke()
                    return true
                }
            }
            if (!page.releaseAfterPlacement) return true
            if (lineDelta == 0) {
                anchor = page.point
                captureAfterPlacement = false
            }
        }
        earlierPage = null
        return false
    }

    private fun readingLineDelta(point: ReadingPoint, items: List<LazyListItemInfo>): Int? {
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return null
        val region = regions[point.key] ?: return null
        if (!region.coordinates.isAttached || !containsRowKey(items, region.rowKey)) return null
        val layout = region.layout()?.takeIf { it.lineCount > 0 } ?: return null
        val offset = point.offsetIn(layout.layoutInput.text.text) ?: return null
        return point.delta(viewport, region.coordinates, layout, offset)
    }

    fun remove(key: Any) {
        regions.remove(key)
        // Keep the semantic point through a live/stored or process/tail remount.
        // The replacement region uses the same run/part/block key.
    }

    private fun relocateReadingPoint(
        viewport: LayoutCoordinates,
        point: ReadingPoint,
    ): Pair<ReadingPoint, TextRegion>? {
        val sample = point.sample
        if (sample.isEmpty()) return null
        var bestRegion: TextRegion? = null
        var bestOffset = -1
        var bestDistance = Float.POSITIVE_INFINITY
        var matchCount = 0
        for (candidate in regions.values) {
            if (candidate.rowKey != point.rowKey || candidate.key == point.key || !candidate.coordinates.isAttached) continue
            val layout = candidate.layout()?.takeIf { it.lineCount > 0 } ?: continue
            val text = layout.layoutInput.text.text
            if (text.isEmpty()) continue
            val found = text.indexOf(sample)
            if (found < 0) continue
            matchCount++
            val lineTop = layout.getLineTop(layout.getLineForOffset(found))
            val y = viewport.localPositionOf(candidate.coordinates, Offset(0f, lineTop)).y
            val distance = abs(y - point.y)
            if (distance < bestDistance) {
                bestDistance = distance
                bestRegion = candidate
                bestOffset = found
            }
        }
        // Short samples (< 6 chars) are only trusted when they uniquely identify one block in the row.
        if (bestRegion == null || (sample.length < 6 && matchCount > 1)) return null
        return ReadingPoint(bestRegion.key, bestRegion.rowKey, bestOffset, sample, point.y) to bestRegion
    }

    private class TextRegion(val key: Any, var rowKey: String, var coordinates: LayoutCoordinates, var layout: () -> TextLayoutResult?)
    private class ReadingPoint(val key: Any, val rowKey: String, val offset: Int, val sample: String, val y: Float) {
        fun offsetIn(text: String): Int? {
            val resolved = readingCharacterOffset(text, offset, sample)
            return resolved.takeIf { sample.isEmpty() || text.regionMatches(it, sample, 0, sample.length) }
        }

        fun delta(
            viewport: LayoutCoordinates,
            coordinates: LayoutCoordinates,
            layout: TextLayoutResult,
            resolvedOffset: Int,
        ): Int {
            val lineTop = layout.getLineTop(layout.getLineForOffset(resolvedOffset))
            return (viewport.localPositionOf(coordinates, Offset(0f, lineTop)).y - y).roundToInt()
        }
    }
    private class EarlierPagePlacement(
        val target: EarlierPageTarget,
        val incomingIndex: (Any) -> Int?,
        val point: ReadingPoint?,
        val targetContentY: Float?,
        val preInsertTotalItems: Int,
        val preInsertAnchorIndex: Int?,
        var waitingForNewList: Boolean,
    ) {
        var releaseAfterPlacement = false
        var lastRepair: EarlierPageRepair? = null
        var fallbackOffset = target.scrollOffset
        var lineResolved = false
    }
    private data class EarlierPageRepair(
        val targetIndex: Int,
        val targetOffset: Int,
        val firstIndex: Int,
        val firstScrollOffset: Int,
        val rowOffset: Int?,
    )
}

/** Formatting can remove literal markup before a previously selected character. */
internal fun readingCharacterOffset(text: String, offset: Int, sample: String): Int {
    if (sample.isNotEmpty()) {
        if (offset >= 0 && text.regionMatches(offset, sample, 0, sample.length)) return offset
        val from = (offset - 256).coerceAtLeast(0).coerceAtMost(text.length)
        val lastStart = minOf(offset + 256, text.length - sample.length)
        if (from <= lastStart) {
            val center = offset.coerceIn(from, lastStart)
            val first = sample[0]
            if (center != offset && text[center] == first &&
                text.regionMatches(center, sample, 0, sample.length)) return center
            // The closest match wins. Check the earlier occurrence first on ties.
            for (distance in 1..maxOf(center - from, lastStart - center)) {
                val left = center - distance
                if (left >= from && text[left] == first &&
                    text.regionMatches(left, sample, 0, sample.length)) return left
                val right = center + distance
                if (right <= lastStart && text[right] == first &&
                    text.regionMatches(right, sample, 0, sample.length)) return right
            }
        }
    }
    return offset.coerceIn(0, text.length)
}

internal fun readingScrollOffset(offset: Int, delta: Int): Int =
    (offset.toLong() + delta).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

internal fun Modifier.transcriptPosition(owner: TranscriptPosition): Modifier = this then TranscriptElement(owner)

@Composable
internal fun Modifier.readingRowContent(): Modifier {
    val owner = LocalTranscriptPosition.current ?: return this
    val rowKey = LocalReadingRowKey.current ?: return this
    return this then ReadingRowContentElement(owner, rowKey)
}

@Composable
internal fun Modifier.readingText(
    layout: () -> TextLayoutResult?,
    key: Any? = LocalReadingTextKey.current,
): Modifier {
    val owner = LocalTranscriptPosition.current ?: return this
    if (key == null) return this
    val rowKey = LocalReadingRowKey.current ?: return this
    return this then ReadingTextElement(owner, rowKey, key, layout)
}

internal class ReadingRowContentElement(
    private val owner: TranscriptPosition,
    private val rowKey: Any,
) : ModifierNodeElement<ReadingRowContentNode>() {
    override fun create() = ReadingRowContentNode(owner, rowKey)
    override fun update(node: ReadingRowContentNode) {
        node.bind(owner, rowKey)
    }
    override fun InspectorInfo.inspectableProperties() { name = "readingRowContent" }
    override fun equals(other: Any?): Boolean = other is ReadingRowContentElement &&
        owner === other.owner && rowKey == other.rowKey
    override fun hashCode(): Int = 31 * System.identityHashCode(owner) + rowKey.hashCode()
}

internal class ReadingRowContentNode(
    private var owner: TranscriptPosition,
    private var rowKey: Any,
) : Modifier.Node(), LayoutAwareModifierNode {
    private var lastCoordinates: LayoutCoordinates? = null
    private var placedOwner: TranscriptPosition? = null
    private var placedRowKey: Any? = null

    fun bind(nextOwner: TranscriptPosition, nextRowKey: Any) {
        val changed = owner !== nextOwner || rowKey != nextRowKey
        if (changed) {
            placedRowKey?.let { oldKey -> placedOwner?.removeRowContent(oldKey) }
            placedOwner = null
            placedRowKey = null
        }
        owner = nextOwner
        rowKey = nextRowKey
        if (changed && isAttached) {
            lastCoordinates?.takeIf { it.isAttached }?.let { coords ->
                owner.rowContentPlaced(rowKey, coords)
                placedOwner = owner
                placedRowKey = rowKey
            }
        }
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        lastCoordinates = coordinates
        placedOwner = owner
        placedRowKey = rowKey
        owner.rowContentPlaced(rowKey, coordinates)
    }

    override fun onDetach() {
        placedRowKey?.let { oldKey -> placedOwner?.removeRowContent(oldKey) }
        placedOwner = null
        placedRowKey = null
        lastCoordinates = null
    }
}

internal class ReadingTextElement(
    private val owner: TranscriptPosition,
    private val rowKey: String,
    private val key: Any,
    private val layout: () -> TextLayoutResult?,
) : ModifierNodeElement<ReadingTextNode>() {
    override fun create() = ReadingTextNode(owner, rowKey, key, layout)
    override fun update(node: ReadingTextNode) {
        node.bind(owner, rowKey, key, layout)
    }
    override fun InspectorInfo.inspectableProperties() { name = "readingText" }
    override fun equals(other: Any?): Boolean = other is ReadingTextElement &&
        owner === other.owner && rowKey == other.rowKey && key == other.key && layout == other.layout
    override fun hashCode(): Int {
        var result = System.identityHashCode(owner)
        result = 31 * result + rowKey.hashCode()
        result = 31 * result + key.hashCode()
        result = 31 * result + layout.hashCode()
        return result
    }
}

internal class ReadingTextNode(
    private var owner: TranscriptPosition,
    private var rowKey: String,
    private var key: Any,
    private var layout: () -> TextLayoutResult?,
) : Modifier.Node(), LayoutAwareModifierNode {
    private var lastCoordinates: LayoutCoordinates? = null
    private var placedOwner: TranscriptPosition? = null
    private var placedKey: Any? = null

    fun bind(nextOwner: TranscriptPosition, nextRowKey: String, nextKey: Any, nextLayout: () -> TextLayoutResult?) {
        val identityChanged = owner !== nextOwner || key != nextKey
        val metadataChanged = identityChanged || rowKey != nextRowKey || layout != nextLayout
        if (identityChanged) {
            placedKey?.let { oldKey -> placedOwner?.remove(oldKey) }
            placedOwner = null
            placedKey = null
        }
        owner = nextOwner
        rowKey = nextRowKey
        key = nextKey
        layout = nextLayout
        if (metadataChanged && isAttached) {
            lastCoordinates?.takeIf { it.isAttached }?.let { coords ->
                owner.textPlaced(key, rowKey, coords, layout)
                placedOwner = owner
                placedKey = key
            }
        }
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        lastCoordinates = coordinates
        placedOwner = owner
        placedKey = key
        owner.textPlaced(key, rowKey, coordinates, layout)
    }

    override fun onDetach() {
        placedKey?.let { oldKey -> placedOwner?.remove(oldKey) }
        placedOwner = null
        placedKey = null
        lastCoordinates = null
    }
}

private data class TranscriptElement(val owner: TranscriptPosition) : ModifierNodeElement<TranscriptNode>() {
    override fun create() = TranscriptNode(owner)
    override fun update(node: TranscriptNode) { node.bind(owner) }
    override fun InspectorInfo.inspectableProperties() { name = "transcriptPosition" }
}

private class TranscriptNode(var owner: TranscriptPosition) : Modifier.Node(), LayoutModifierNode, LayoutAwareModifierNode {
    fun bind(next: TranscriptPosition) {
        if (owner === next) return
        if (isAttached) owner.detach()
        owner = next
        if (isAttached) owner.attach { invalidateMeasurement() }
    }
    override fun onAttach() { owner.attach { invalidateMeasurement() } }
    override fun onDetach() { owner.detach() }
    override fun onPlaced(coordinates: LayoutCoordinates) { owner.viewportPlaced(coordinates) }
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val child = measurable.measure(constraints)
        return layout(child.width, child.height) {
            child.place(0, 0)
            owner.contentPlaced()
        }
    }
}

package com.suixing.agent.ui.drawer

import kotlin.math.abs

/** The final progress for one drag; a later begin invalidates this release. */
internal data class DrawerDragRelease(val generation: Long, val progress: Float, val openByDistance: Boolean)

/** Pointer samples retained between frames, in chronological order. */
internal class DrawerDragSamples {
    private var times = LongArray(16)
    private var positions = FloatArray(times.size)
    private var first = 0
    private var end = 0
    val hasPendingFrames: Boolean get() = end - first > 1

    fun add(timeNanos: Long, progress: Float, discardEarlier: Boolean) {
        val time = maxOf(timeNanos, if (first < end) times[end - 1] else 0L)
        if (discardEarlier) clear()
        if (first < end && times[end - 1] == time) {
            positions[end - 1] = progress
            return
        }
        if (end == times.size) {
            if (first == 0) {
                times = times.copyOf(end * 2)
                positions = positions.copyOf(end * 2)
            } else {
                times.copyInto(times, startIndex = first, endIndex = end)
                positions.copyInto(positions, startIndex = first, endIndex = end)
                end -= first
                first = 0
            }
        }
        times[end] = time
        positions[end++] = progress
    }

    fun positionAt(drawTime: Long): Float {
        while (hasPendingFrames && times[first + 1] <= drawTime) first++
        val start = positions[first]
        if (!hasPendingFrames || drawTime <= times[first]) return start
        val fraction = (drawTime - times[first]).toFloat() / (times[first + 1] - times[first])
        return start + (positions[first + 1] - start) * fraction
    }

    fun clear() {
        first = 0
        end = 0
    }
}

/**
 * Accumulates pointer deltas from the progress captured when a gesture takes ownership.
 * The release animation never supplies the next pointer position.
 */
internal class DrawerDragAccumulator {
    private var generation = 0L
    private var active = false
    private var startProgress = 0f
    private var panelWidthPx = 1f
    private var minOffsetPx = 0f
    private var maxOffsetPx = 1f
    private var accumulatedPx = 0f
    private var strokeStartPx = 0f
    private var furthestTravelPx = 0f
    private var latestProgress = 0f

    fun begin(progress: Float, widthPx: Float): Long {
        require(widthPx > 0f)
        generation++
        active = true
        latestProgress = progress.coerceIn(0f, 1f)
        startProgress = latestProgress
        panelWidthPx = widthPx
        minOffsetPx = -startProgress * panelWidthPx
        maxOffsetPx = (1f - startProgress) * panelWidthPx
        accumulatedPx = 0f
        strokeStartPx = 0f
        furthestTravelPx = 0f
        return generation
    }

    /**
     * A callback may outlive its gesture while another detector already owns the accumulator.
     * Returns NaN for a stale generation without changing the active drag.
     */
    fun dragBy(dragGeneration: Long, deltaPx: Float): Float {
        if (!active || generation != dragGeneration) return Float.NaN
        if (deltaPx == 0f) return latestProgress
        accumulatedPx = (accumulatedPx + deltaPx).coerceIn(minOffsetPx, maxOffsetPx)
        if (accumulatedPx == minOffsetPx || accumulatedPx == maxOffsetPx) {
            strokeStartPx = accumulatedPx
            furthestTravelPx = 0f
        } else {
            furthestTravelPx = maxOf(furthestTravelPx, abs(accumulatedPx - strokeStartPx))
        }
        latestProgress = startProgress + accumulatedPx / panelWidthPx
        return latestProgress
    }

    fun canSettle(release: DrawerDragRelease): Boolean =
        !active && release.generation == generation

    /** Cancels only the drag that owns [dragGeneration], leaving any newer drag untouched. */
    fun cancel(dragGeneration: Long): Boolean {
        if (!active || generation != dragGeneration) return false
        active = false
        generation++
        return true
    }

    /**
     * A stale pointer's finish must not deactivate a newer drag.
     */
    fun finish(dragGeneration: Long): DrawerDragRelease? {
        if (!active || generation != dragGeneration) return null
        active = false
        generation++
        return DrawerDragRelease(generation, latestProgress, opensByDistance())
    }

    private fun opensByDistance(): Boolean {
        val travel = abs(accumulatedPx - strokeStartPx)
        val quarterWidth = panelWidthPx * 0.25f
        // A short stroke can leave an endpoint. A deliberate pullback restores midpoint settling.
        val shortSwipe = travel > quarterWidth && furthestTravelPx - travel < quarterWidth
        return when {
            shortSwipe && strokeStartPx == minOffsetPx -> true
            shortSwipe && strokeStartPx == maxOffsetPx -> false
            else -> latestProgress > 0.5f
        }
    }
}

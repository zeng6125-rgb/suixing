package com.suixing.agent.ui.chat

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutScrollScope as LazyLayoutScrollSession
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext

/** Scroll toward a stable target identity, using measured geometry for the final approach. */
internal class NavigationMotion {
    suspend fun navigate(list: LazyListState, index: Int, offset: Int): NavigationMotionResult {
        if (index !in 0 until list.layoutInfo.totalItemsCount) return NavigationMotionResult.TargetUnavailable

        val durationScale = currentCoroutineContext()[MotionDurationScale]?.scaleFactor ?: 1f
        if (durationScale == 0f) {
            // Compose animations finish on the next frame when motion is disabled. Preserve that
            // accessibility setting with the list's immediate scroll API and no spring frames.
            list.scrollToItem(index, offset)
            return NavigationMotionResult.Arrived
        }
        val effectiveScale = durationScale.takeIf { it.isFinite() && it > 0f } ?: 1f

        val alignTargetBottom = offset == TRANSCRIPT_END_OFFSET
        // The end sentinel is a placement request, not a pixel distance. Use a normal item-top
        // estimate while the target is offscreen, then track measured bottom error once visible.
        val targetOffset = navigationEstimateOffset(offset)
        val measuredDistanceForIndex: ((LazyLayoutScrollSession, Int) -> Int)? = if (alignTargetBottom) {
            { scrollScope, liveIndex ->
                val layout = list.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull { it.index == liveIndex }
                if (item == null) scrollScope.calculateDistanceTo(liveIndex, targetOffset)
                else navigationEndAlignmentError(
                    item.offset,
                    item.size,
                    layout.afterContentPadding,
                    layout.viewportEndOffset,
                )
            }
        } else null
        val canForward: (() -> Boolean)? = if (alignTargetBottom) ({ list.canScrollForward }) else null

        var terminalResult = NavigationMotionResult.TimedOut
        val completed = withTimeoutOrNull(MAX_NAVIGATION_WALL_MILLIS) {
            list.scroll(MutatePriority.UserInput) {
                val scope = LazyLayoutScrollScope(list, this)
                val landing = NavigationLandingController(
                    targetIndex = index,
                    targetOffset = targetOffset,
                    canScrollForward = canForward,
                    trackListEnd = alignTargetBottom,
                    measuredDistanceForIndex = measuredDistanceForIndex,
                )
                var previousFrameNanos: Long? = null
                var frameDeltaNanos = 0L
                var stalledFrames = 0

                while (true) {
                    val beforeIndex = list.firstVisibleItemIndex
                    val beforeOffset = list.firstVisibleItemScrollOffset
                    // A zero-delta first pass still returns an already-aligned target at once.
                    // Later frames calculate geometry once, rather than repeating the same
                    // estimate in a zero-delta preflight and again after the frame clock.
                    val frame = landing.scrollFrame(
                        scope,
                        frameDeltaNanos = frameDeltaNanos,
                        viewportHeight = list.layoutInfo.viewportSize.height.coerceAtLeast(1),
                    )
                    when (frame) {
                        NavigationFrameResult.Arrived -> {
                            terminalResult = NavigationMotionResult.Arrived
                            return@scroll
                        }
                        NavigationFrameResult.ScrollClamped -> {
                            terminalResult = NavigationMotionResult.ScrollClamped
                            return@scroll
                        }
                        NavigationFrameResult.TargetUnavailable -> {
                            terminalResult = NavigationMotionResult.TargetUnavailable
                            return@scroll
                        }
                        NavigationFrameResult.Continue -> {
                            if (frameDeltaNanos > 0L) {
                                val moved = list.firstVisibleItemIndex != beforeIndex ||
                                    list.firstVisibleItemScrollOffset != beforeOffset
                                if (moved) {
                                    stalledFrames = 0
                                } else if (++stalledFrames >= MAX_STALLED_FRAMES) {
                                    terminalResult = NavigationMotionResult.ScrollClamped
                                    return@scroll
                                }
                            }
                        }
                    }

                    val frameNanos = withFrameNanos { it }
                    val rawDeltaNanos = previousFrameNanos?.let { frameNanos - it }
                        ?: DEFAULT_FRAME_DELTA_NANOS
                    previousFrameNanos = frameNanos
                    frameDeltaNanos = navigationScaledFrameDelta(rawDeltaNanos, effectiveScale)
                }
            }
            true
        } ?: false

        return if (completed) terminalResult else NavigationMotionResult.TimedOut
    }

    private companion object {
        const val DEFAULT_FRAME_DELTA_NANOS = 16_666_667L
        const val MAX_NAVIGATION_WALL_MILLIS = 4_000L
        const val MAX_STALLED_FRAMES = 5
    }
}

internal enum class NavigationMotionResult {
    Arrived,
    ScrollClamped,
    TargetUnavailable,
    TimedOut,
}

internal enum class NavigationFrameResult {
    Continue,
    Arrived,
    ScrollClamped,
    TargetUnavailable,
}

/**
 * One continuously-running landing controller. Its velocity survives the transition from an
 * offscreen average-height estimate to measured item geometry, so measuring the target does not
 * stop and restart the motion.
 */
internal class NavigationLandingController(
    private val targetIndex: Int,
    private val targetOffset: Int,
    private val canScrollForward: (() -> Boolean)? = null,
    private val trackListEnd: Boolean = false,
    private val measuredDistanceForIndex: ((LazyLayoutScrollSession, Int) -> Int)? = null,
    private val measuredDistance: ((LazyLayoutScrollSession) -> Int)? = null,
) {
    private var velocityPxPerSecond = 0f

    private fun activeTargetIndex(scope: LazyLayoutScrollSession): Int =
        if (trackListEnd) scope.itemCount - 1 else targetIndex

    fun targetIsVisible(scope: LazyLayoutScrollSession): Boolean {
        val activeIndex = activeTargetIndex(scope)
        return activeIndex in scope.firstVisibleItemIndex..scope.lastVisibleItemIndex
    }

    fun distanceToTarget(scope: LazyLayoutScrollSession): Int {
        val activeIndex = activeTargetIndex(scope)
        return if (activeIndex in scope.firstVisibleItemIndex..scope.lastVisibleItemIndex) {
            measuredDistanceForIndex?.invoke(scope, activeIndex)
                ?: measuredDistance?.invoke(scope)
                ?: scope.calculateDistanceTo(activeIndex, targetOffset)
        } else {
            scope.calculateDistanceTo(activeIndex, targetOffset)
        }
    }

    fun scrollFrame(
        scope: LazyLayoutScrollSession,
        frameDeltaNanos: Long,
        viewportHeight: Int,
    ): NavigationFrameResult {
        val activeIndex = activeTargetIndex(scope)
        if (activeIndex !in 0 until scope.itemCount) return NavigationFrameResult.TargetUnavailable

        val targetVisible = activeIndex in scope.firstVisibleItemIndex..scope.lastVisibleItemIndex
        val distance = distanceToTarget(scope)
        if (targetVisible && distance <= 0) {
            if (canScrollForward?.invoke() == true) {
                if (!trackListEnd) return NavigationFrameResult.ScrollClamped
            } else if (trackListEnd || distance == 0) {
                return NavigationFrameResult.Arrived
            }
        }

        // LazyLayoutScrollScope only approximates the position of offscreen items. A degenerate
        // layout (for example, an empty or zero-sized viewport during a resize) can report zero
        // or a wrong-sign estimate before the target is visible. Keep moving in the known item
        // direction at the normal speed limit until placement gives us measured geometry.
        var effectiveDistance = when {
            !targetVisible && activeIndex > scope.lastVisibleItemIndex && distance <= 0 ->
                viewportHeight.coerceAtLeast(1)
            !targetVisible && activeIndex < scope.firstVisibleItemIndex && distance >= 0 ->
                -viewportHeight.coerceAtLeast(1)
            trackListEnd && targetVisible && distance <= 0 && canScrollForward?.invoke() == true ->
                1
            else -> distance
        }

        if (effectiveDistance < 0 && scope.firstVisibleItemIndex == 0) {
            // At the physical top, only the current first-item scroll offset is reachable. Ease
            // toward that boundary instead of driving into an impossible negative offset.
            effectiveDistance = maxOf(effectiveDistance, -scope.firstVisibleItemScrollOffset)
            if (effectiveDistance == 0) return NavigationFrameResult.ScrollClamped
        }

        val requested = nextScrollDelta(effectiveDistance.toFloat(), frameDeltaNanos, viewportHeight)
        if (requested == 0f) return NavigationFrameResult.Continue

        val consumed = scope.scrollBy(requested)
        val updatedActiveIndex = activeTargetIndex(scope)
        if (updatedActiveIndex !in 0 until scope.itemCount) return NavigationFrameResult.TargetUnavailable
        if (trackListEnd && canScrollForward?.invoke() == false) return NavigationFrameResult.Arrived
        if (consumed == 0f || abs(consumed - requested) > SCROLL_TOLERANCE_PX) return NavigationFrameResult.ScrollClamped

        if (targetIsVisible(scope)) {
            val remaining = distanceToTarget(scope)
            if (remaining == 0 || (trackListEnd && remaining <= 0 && canScrollForward?.invoke() != true)) {
                return NavigationFrameResult.Arrived
            }
        }
        return NavigationFrameResult.Continue
    }

    private fun nextScrollDelta(distancePx: Float, frameDeltaNanos: Long, viewportHeight: Int): Float {
        if (distancePx == 0f) return 0f
        val elapsedSeconds = frameDeltaNanos.coerceIn(0L, MAX_FRAME_DELTA_NANOS) / NANOS_PER_SECOND
        if (elapsedSeconds <= 0f) return 0f

        val direction = sign(distancePx)
        // Geometry can change while scrolling. If it moves the target across the viewport, do not
        // carry momentum away from its new position; otherwise preserve the current velocity.
        if (velocityPxPerSecond * direction < 0f) velocityPxPerSecond = 0f

        val maxSpeed = maximumSpeed(distancePx, viewportHeight)
        val omega = SPRING_ANGULAR_FREQUENCY
        val errorSpeedLimit = min(maxSpeed, omega * abs(distancePx))
        // An estimate-to-measure handoff can shrink the remaining error while velocity still
        // reflects the larger estimate. Project momentum to the critically damped envelope before
        // integration so the next step cannot consume the whole short residual.
        velocityPxPerSecond = velocityPxPerSecond.coerceIn(-errorSpeedLimit, errorSpeedLimit)
        val velocityTerm = omega * distancePx - velocityPxPerSecond
        val decay = exp((-omega * elapsedSeconds).toDouble()).toFloat()
        val nextError = (distancePx + velocityTerm * elapsedSeconds) * decay
        val analyticDelta = distancePx - nextError
        if (!analyticDelta.isFinite() || analyticDelta * direction <= 0f) {
            velocityPxPerSecond = 0f
            return 0f
        }

        val frameBudget = maxSpeed * elapsedSeconds
        val remaining = abs(distancePx)
        val deltaMagnitude = min(min(abs(analyticDelta), frameBudget), remaining)
        val requested = direction * deltaMagnitude

        val nextVelocity = (velocityPxPerSecond + omega * velocityTerm * elapsedSeconds) * decay
        val remainingAfterStep = (remaining - deltaMagnitude).coerceAtLeast(0f)
        val nextMaxSpeed = maximumSpeed(direction * remainingAfterStep, viewportHeight)
        val remainingErrorSpeedLimit = min(nextMaxSpeed, omega * remainingAfterStep)
        velocityPxPerSecond = when {
            deltaMagnitude >= remaining -> 0f
            nextVelocity * direction < 0f -> 0f
            else -> nextVelocity.coerceIn(-remainingErrorSpeedLimit, remainingErrorSpeedLimit)
        }
        return requested
    }

    private fun maximumSpeed(distancePx: Float, viewportHeight: Int): Float {
        val viewport = viewportHeight.coerceAtLeast(1).toFloat()
        val distanceInViewports = abs(distancePx) / viewport
        val viewportsPerSecond = when {
            distanceInViewports <= MAX_SPEED_PROFILE_VIEWPORTS -> {
                val progress = ((distanceInViewports - MIN_SPEED_PROFILE_VIEWPORTS) /
                    (MAX_SPEED_PROFILE_VIEWPORTS - MIN_SPEED_PROFILE_VIEWPORTS)).coerceIn(0f, 1f)
                val smoothstep = progress * progress * (3f - 2f * progress)
                MIN_VIEWPORTS_PER_SECOND +
                    (MAX_VIEWPORTS_PER_SECOND - MIN_VIEWPORTS_PER_SECOND) * smoothstep
            }
            else -> {
                // Keep the 12 vp/s final-2-viewport braking envelope intact while scaling cruise
                // speed proportionally with remaining distance beyond 10 viewports so total travel
                // time grows logarithmically (staying crisp ~1.0–1.8s even for 100–300 viewports).
                val extra = distanceInViewports - MAX_SPEED_PROFILE_VIEWPORTS
                (MAX_VIEWPORTS_PER_SECOND + extra * FAR_DISTANCE_SPEED_SLOPE)
                    .coerceAtMost(MAX_FAR_VIEWPORTS_PER_SECOND)
            }
        }
        return viewport * viewportsPerSecond
    }

    private companion object {
        const val MAX_FRAME_DELTA_NANOS = 32_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000f
        const val MIN_VIEWPORTS_PER_SECOND = 12f
        const val MAX_VIEWPORTS_PER_SECOND = 36f
        const val MIN_SPEED_PROFILE_VIEWPORTS = 2f
        const val MAX_SPEED_PROFILE_VIEWPORTS = 10f
        const val FAR_DISTANCE_SPEED_SLOPE = 7.5f
        const val SPRING_ANGULAR_FREQUENCY = 14f
        const val MAX_FAR_VIEWPORTS_PER_SECOND = 600f
        const val SCROLL_TOLERANCE_PX = 0.5f
    }
}

internal fun navigationScaledFrameDelta(frameDeltaNanos: Long, durationScale: Float): Long {
    val safeScale = durationScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val nonNegativeDelta = frameDeltaNanos.coerceAtLeast(0L)
    return (nonNegativeDelta / safeScale).toLong().coerceAtMost(32_000_000L)
}

internal fun navigationEndAlignmentError(
    itemOffset: Int,
    itemSize: Int,
    afterContentPadding: Int,
    viewportEndOffset: Int,
): Int = (itemOffset.toLong() + itemSize + afterContentPadding - viewportEndOffset)
    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

internal fun navigationEstimateOffset(offset: Int): Int =
    if (offset == TRANSCRIPT_END_OFFSET) 0 else offset

/** Resolve again after asynchronous work; a saved list index is not a message identity. */
internal fun navigationTargetIndex(
    key: String,
    rowIndices: Map<String, Int>,
    rowOffset: Int,
    liveKey: String?,
    lastIndex: Int,
): Int? = rowIndices[key]?.let { rowOffset + it }
    ?: lastIndex.takeIf { key == liveKey && it >= 0 }

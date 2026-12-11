package com.suixing.agent.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

private val RevealFullWidthModifier = Modifier.fillMaxWidth()
private val RevealClipModifier = Modifier.fillMaxWidth().clipToBounds()

/** 展开/收起的实测高度驱动：测量、动画规格与滚动补偿。 */

@Composable
internal fun RevealHeight(
    visible: Boolean,
    // Scales the dp-based collapse schedule and preserves the established caller contract.
    durationMs: Int,
    content: @Composable () -> Unit,
) {
    val initialVisible = remember { visible }
    var activated by remember { mutableStateOf(false) }
    if (!activated && visible != initialVisible) {
        activated = true
    }
    // Collapsed blocks during scroll mount zero animations, coroutines, or graphicsLayers.
    if (!activated && !visible) return

    // Plain primitive holders avoid cross-phase snapshot writes during Measure when idle/settled.
    val measuredHeight = remember { intArrayOf(-1) }
    val openMeasured = remember { booleanArrayOf(initialVisible) }

    val fraction: Animatable<Float, *>?
    val mounted: Boolean
    val layoutModifier: Modifier
    val boxModifier: Modifier
    val durationHeightState: MutableIntState?

    if (!activated) {
        fraction = null
        mounted = true
        layoutModifier = RevealFullWidthModifier
        boxModifier = Modifier
        durationHeightState = null
    } else {
        val animFraction = remember { Animatable(if (initialVisible) 1f else 0f) }
        // Direction and alpha floor are written only when the target changes. The animated fraction
        // remains a draw-phase read, so frames do not recompose the content.
        var expanding by remember { mutableStateOf(initialVisible) }
        val alphaFloorState = remember { mutableFloatStateOf(0f) }
        val position = LocalTranscriptPosition.current
        val density = LocalDensity.current
        val latestVisible = rememberUpdatedState(visible)
        val latestPosition = rememberUpdatedState(position)
        val latestDensity = rememberUpdatedState(density.density)
        // Animatable resets its own velocity when its coroutine is cancelled. Keep the last sampled
        // velocity outside snapshot state so the reversal policy can project it onto the new target.
        val lastVelocity = remember { floatArrayOf(0f) }
        /**
         * 用来算时长的**粗粒度**高度（issue #59 B1），-1 表示当前展开尚未测量。
         *
         * 高度仅在首次测量或变化超过 max(48px, 1/8) 时更新。它不再是动画 effect 的 key，
         * 本次 toggle 启动时捕获一次时长，流式期间不会重启动画。
         */
        val coarseDurationHeight = remember { mutableIntStateOf(measuredHeight[0]) }
        LaunchedEffect(durationMs) {
            snapshotFlow { latestVisible.value }.collectLatest { targetVisible ->
                val targetFraction = if (targetVisible) 1f else 0f
                if (animFraction.value == targetFraction) return@collectLatest

                val wasExpanding = expanding
                val currentFraction = animFraction.value
                val startingVelocity = lastVelocity[0]
                val needsFreshMeasurement = revealNeedsFreshMeasurement(
                    visible = targetVisible,
                    wasExpanding = wasExpanding,
                    currentFraction = currentFraction,
                )
                alphaFloorState.floatValue = revealAlphaFloorAfterDirectionChange(
                    wasExpanding = wasExpanding,
                    willExpand = targetVisible,
                    currentFraction = currentFraction,
                    alphaFloor = alphaFloorState.floatValue,
                )
                expanding = targetVisible
                val currentPosition = latestPosition.value
                val currentDensity = latestDensity.value
                val tracked = currentPosition?.beginRevealTransition() == true
                try {
                    if (needsFreshMeasurement && !openMeasured[0]) {
                        coarseDurationHeight.intValue = -1
                    }
                    val heightForDuration = snapshotFlow { coarseDurationHeight.intValue }.first { it >= 0 }
                    val heightDp = revealHeightDpForDuration(heightForDuration, currentDensity)
                    val fullDuration = if (targetVisible) revealDurationMsForHeight(heightDp)
                    else scaledCollapseDurationMs(durationMs, heightDp)
                    val transitionDuration = revealTransitionDurationMs(
                        fullDurationMs = fullDuration,
                        currentFraction = animFraction.value,
                        targetFraction = targetFraction,
                    )
                    val interruption = revealInterruptionPolicy(
                        velocity = startingVelocity,
                        currentFraction = animFraction.value,
                        targetFraction = targetFraction,
                        transitionDurationMs = transitionDuration,
                        heightPx = measuredHeight[0].coerceAtLeast(0),
                    )
                    val animationSpec: AnimationSpec<Float> = interruption?.let { policy ->
                        spring<Float>(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = policy.stiffness,
                            visibilityThreshold = policy.visibilityThreshold,
                        )
                    } ?: tween(
                        transitionDuration,
                        easing = revealEasingForHeight(heightDp),
                    )
                    animFraction.animateTo(
                        targetValue = targetFraction,
                        animationSpec = animationSpec,
                        initialVelocity = interruption?.initialVelocity ?: 0f,
                    ) {
                        lastVelocity[0] = velocity
                    }
                    lastVelocity[0] = 0f
                    if (!targetVisible) {
                        openMeasured[0] = false
                        coarseDurationHeight.intValue = -1
                    }
                } finally {
                    if (tracked) currentPosition.endRevealTransition()
                }
            }
        }
        fraction = animFraction
        mounted = remember(visible, animFraction) {
            derivedStateOf { visible || animFraction.value > 0f }
        }.value
        layoutModifier = RevealClipModifier
        boxModifier = remember(animFraction, alphaFloorState) {
            Modifier.graphicsLayer {
                alpha = revealAlphaForFraction(animFraction.value, alphaFloorState.floatValue)
            }
        }
        durationHeightState = coarseDurationHeight
    }

    // Keep Layout -> Box -> content() in one stable slot position across !activated -> activated
    // so collapsing an initially-expanded block never disposes or remounts its subtree.
    if (mounted) Layout(
        // Fresh expansion fades in by 40%. A reversal carries its current alpha across the
        // direction switch, so changing the target cannot jump between the ramp and full opacity.
        content = {
            Box(boxModifier) { content() }
        },
        modifier = layoutModifier,
    ) { measurables, constraints ->
        val child = measurables.first().measure(constraints.copy(minHeight = 0))
        measuredHeight[0] = child.height
        openMeasured[0] = true
        if (fraction == null) {
            layout(child.width, child.height) { child.place(0, 0) }
        } else {
            val coarse = durationHeightState!!
            val currentDurationHeight = coarse.intValue
            // 时长用的那份只在显著变化时更新：差得少就沿用当前时长，别把动画重启成"换挡"。
            val delta = abs(child.height - currentDurationHeight)
            if (currentDurationHeight < 0 || delta > max(48, currentDurationHeight / 8)) {
                coarse.intValue = child.height
            }
            val height = (child.height * fraction.value).roundToInt().coerceIn(0, child.height)
            layout(child.width, height) { child.place(0, 0) }
        }
    }
}

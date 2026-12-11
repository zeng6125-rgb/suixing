
package com.suixing.agent.ui.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

/**
 * Which line a finger at [y] is on. Rows are found by their centre rather than by their box,
 * so the air between two lines belongs to whichever is nearer — that is what allows the strip
 * to be packed tighter than a fingertip is wide.
 */
internal fun scrubberRowFor(y: Float, rowPx: Float, pitchPx: Float, rows: Int): Int {
    if (rows <= 1) return 0
    return ((y - rowPx / 2f) / pitchPx).roundToInt().coerceIn(0, rows - 1)
}

/**
 * The rail has up to twelve slots, each representing one real, consecutive loaded turn.
 * Short conversations have no placeholders. A full window slides around the turn being read.
 */

/** The rail's width, and so every row's hit width: the longest line the rail draws. */
internal val SCRUBBER_RAIL = 24.dp

/** A longer rhythm with the same twelve slots and shared drawing/hit geometry. */
internal val SCRUBBER_ROW = 8.dp

/** Twelve slots occupy 129dp; spacing also drives drag selection and the floating label. */
internal val SCRUBBER_GAP = 3.dp

/** Whether a window-slide nudge should fire: a real change, and no rail gesture in flight. */
internal fun scrubberNudgeNeeded(previous: Int, current: Int, pressRow: Int, shown: Boolean): Boolean =
    previous != current && pressRow < 0 && !shown

/**
 * Initial pixel offset for the sliding tick ruler when the reading window shifts.
 * Scrolling down to newer turns (`current > previous`) moves ticks upward, so the ruler enters
 * from `+step * pitchPx` and glides up to `0`; scrolling up to older turns (`current < previous`)
 * enters from `-step * pitchPx` and glides down to `0`. Clamped to 2 rows so big jumps stay crisp.
 */
internal fun scrubberWindowNudgeShift(
    previous: Int,
    current: Int,
    pitchPx: Float,
    pressRow: Int,
    shown: Boolean,
): Float? {
    if (!scrubberNudgeNeeded(previous, current, pressRow, shown)) return null
    val step = (current - previous).coerceIn(-2, 2)
    return step * pitchPx
}

/**
 * Combine an incoming window shift with any in-flight nudge offset so continuous multi-turn
 * scrolling glides monotonically in one direction instead of sawtoothing backward on each turn.
 */
internal fun combineScrubberNudge(current: Float, shift: Float, maxExtent: Float): Float =
    (current + shift).coerceIn(-maxExtent, maxExtent)

/**
 * Compute the coupled (newNudge, indicatorDeltaRows) update when the middle reading window shifts.
 * Shifting `nudge` by `actualDeltaPx` while shifting `indicatorRow` by `-actualDeltaPx / pitchPx`
 * preserves exact C0 screen-Y continuity (`indicatorRow * pitchPx + nudge == const`) at `t = 0`:
 * the faster indicator spring then visibly dips/lifts in the scroll direction to meet the incoming
 * turn while the slower ruler spring carries both smoothly back to center.
 */
internal fun scrubberCoupledShift(
    currentNudgePx: Float,
    currentIndicatorRow: Float,
    shiftPx: Float,
    pitchPx: Float,
    maxExtentPx: Float,
    maxRowIndex: Int,
): Pair<Float, Float> {
    val newNudge = combineScrubberNudge(currentNudgePx, shiftPx, maxExtentPx)
    val actualDeltaRows = if (pitchPx > 0f) (newNudge - currentNudgePx) / pitchPx else 0f
    val newIndicator = (currentIndicatorRow - actualDeltaRows).coerceIn(0f, maxRowIndex.coerceAtLeast(0).toFloat())
    return newNudge to newIndicator
}

/** Enter a reading window smoothly without changing layout or hit geometry. */
internal suspend fun animateScrubberNudge(
    nudge: Animatable<Float, AnimationVector1D>,
    shift: Float?,
    maxExtent: Float,
    nudgeVelocity: FloatArray,
) {
    if (shift != null) {
        nudge.snapTo(combineScrubberNudge(nudge.value, shift, maxExtent))
    }
    if (nudge.value != 0f) {
        nudge.animateTo(
            0f,
            ScrubberNudgeSettleSpec,
            initialVelocity = nudgeVelocity[0],
        ) { nudgeVelocity[0] = velocity }
    }
    nudgeVelocity[0] = 0f
}

/**
 * Keep the active capsule stationary in the rail's screen coordinate frame when the tick ruler
 * slides across turns in the middle zone (avoiding a backwards jump that fights the ruler's
 * [nudge] motion). Only when the same turn is recentered (e.g. after loading earlier history)
 * do we snap the capsule onto that turn's new slot.
 */
internal fun scrubberIndicatorSnapRow(
    previousTurn: Int,
    previousRows: List<Int>,
    currentTurn: Int,
    currentRows: List<Int>,
    currentAnimatedRow: Float,
): Float? {
    if (currentRows.isEmpty() || previousRows == currentRows) return null
    if (currentTurn == previousTurn) {
        val sameTurnIndex = currentRows.indexOf(currentTurn)
        if (sameTurnIndex >= 0) return sameTurnIndex.toFloat()
    }
    return null
}

/** How far the finger travels before a press turns into a drag. Aether's own threshold. */
internal val SCRUBBER_DRAG_THRESHOLD = 18.dp

/** Drifting this far left of the rail drops the jump. Aether's own exit tolerance. */
internal val SCRUBBER_EXIT_TOLERANCE = 28.dp

/**
 * How long a still finger waits before the label appears. Shorter than the platform's long
 * press because a scrubber has to answer at once, but long enough that a plain tap on a line
 * never flashes a label on its way to jumping.
 */
internal const val SCRUBBER_LONG_PRESS_MS = 220L

/** The label's fade in, and its fade out once the finger lifts. Aether's own pair. */
internal const val SCRUBBER_LABEL_IN_MS = 90
internal const val SCRUBBER_LABEL_OUT_MS = 100

/** Air between the rail and the label. */
internal val SCRUBBER_LABEL_GAP = 6.dp

/** The label's longest line, so it never covers the bubble it floats over. */
internal val SCRUBBER_LABEL_MAX = 180.dp

/**
 * The label bubble's own cap: [SCRUBBER_LABEL_MAX], or what is left of the window once the rail it
 * sits beside, its gap and the two margins are taken out.
 *
 * The bubble is drawn to the rail's left and the rail hugs the right edge, so a flat 180dp ran off
 * the left of a narrow window — the split-screen case, where the window is not the display.
 */
internal fun scrubberLabelMax(windowWidth: Dp): Dp = minOf(
    SCRUBBER_LABEL_MAX,
    windowWidth - POPUP_EDGE * 2 - SCRUBBER_RAIL - SCRUBBER_LABEL_GAP,
)

/** How far a line grows once its label is out, and while it is merely touched. */
internal const val SCRUBBER_PRESS_SCALE = 1.4f
internal const val SCRUBBER_TOUCH_SCALE = 1.12f

/** Aether's motion curve, borrowed for the row scale and the label's entry and exit. */
internal val SCRUBBER_EASING = CubicBezierEasing(0.22f, 0.84f, 0.18f, 1f)

internal data class ScrubberLabelPayload(
    val text: String,
    val offsetPx: Float,
)

@Composable
internal fun scrubberLabelPayload(
    conversationId: String,
    visibility: MutableTransitionState<Boolean>,
    incoming: ScrubberLabelPayload,
): ScrubberLabelPayload {
    val lastVisible = remember(conversationId) { arrayOf(incoming) }
    val shown = visibility.targetState
    if (shown) SideEffect { lastVisible[0] = incoming }
    return if (!shown && !visibility.isIdle) lastVisible[0] else incoming
}

/** One tick's target look: the values the rail draws when it is not animating. */
internal data class ScrubberTickStyle(
    val width: Float,
    val height: Float,
    val color: Color,
)

/** Tick values are read by drawing, so they do not invalidate layout or composition. */
internal class ScrubberTickAnimation(
    val width: State<Float>,
    val height: State<Float>,
    val color: State<Color>,
)

/** Settling discards the old animations; normal reading starts from the current target. */
@Composable
internal fun scrubberTickStyle(
    conversationId: String,
    target: ScrubberTickStyle,
    settling: Boolean,
): ScrubberTickAnimation = key(conversationId) {
    if (settling) {
        val width = rememberUpdatedState(target.width)
        val height = rememberUpdatedState(target.height)
        val color = rememberUpdatedState(target.color)
        remember(width, height, color) { ScrubberTickAnimation(width, height, color) }
    } else {
        val animatedWidth = animateFloatAsState(
            target.width, ScrubberTickWidthSpec, label = "turn_width")
        val animatedHeight = animateFloatAsState(
            target.height, ScrubberTickHeightSpec, label = "turn_height")
        val animatedColor = animateColorAsState(
            target.color, ScrubberTickColorSpec, label = "turn_color")
        remember(animatedWidth, animatedHeight, animatedColor) {
            ScrubberTickAnimation(animatedWidth, animatedHeight, animatedColor)
        }
    }
}

internal const val SCRUBBER_TICK_HEIGHT = 2f

internal fun scrubberPullSlots(
    totalTurns: Int,
    currentTurn: Int,
    drawnTurns: Int,
    pull: Int,
): List<Int> = scrubberSlots(
    scrubberWindow(
        totalTurns = totalTurns,
        currentTurn = currentTurn,
        drawnTurns = drawnTurns,
        unlocked = pull,
    ),
)

/**
 * Resolves the target turn when lifting a finger off the rail. Plain taps jump directly to the
 * visually tapped row from [railRows], while dragged/pulled gestures evaluate against the latest
 * [totalTurns] and [drawnTurns] anchored at gesture start so >12-turn windows never read stale state.
 */
internal fun resolveScrubberReleaseTarget(
    railRows: List<Int>,
    destinationRow: Int,
    dragged: Boolean,
    pull: Int,
    totalTurns: Int,
    anchorTurn: Int,
    drawnTurns: Int,
): Int? {
    if (!dragged && pull == 0) {
        railRows.getOrNull(destinationRow)?.takeIf { it > 0 }?.let { return it }
    }
    return scrubberPullSlots(
        totalTurns = totalTurns,
        currentTurn = anchorTurn,
        drawnTurns = drawnTurns,
        pull = pull,
    ).getOrNull(destinationRow)?.takeIf { it > 0 }
}

@Composable
private fun TurnScrubberTick(
    conversationId: String,
    turn: Int,
    slotIndex: Int,
    pitchPx: Float,
    railHeightPx: Float,
    nudge: Animatable<Float, AnimationVector1D>,
    targetWidth: Float,
    targetColor: Color,
    rowScales: ScrubberScales,
    settling: Boolean,
    modifier: Modifier,
) = key(conversationId) {
    val widthState: State<Float>
    val colorState: State<Color>
    if (settling) {
        widthState = rememberUpdatedState(targetWidth)
        colorState = rememberUpdatedState(targetColor)
    } else {
        widthState = animateFloatAsState(
            targetWidth,
            ScrubberTickWidthSpec,
            label = "turn_width",
        )
        colorState = animateColorAsState(
            targetColor,
            ScrubberTickColorSpec,
            label = "turn_color",
        )
    }
    Box(
        modifier.drawBehind {
            val scale = rowScales.value(turn)
            val width = (widthState.value * scale * this.density).coerceIn(0f, size.width)
            val height = (SCRUBBER_TICK_HEIGHT * scale * this.density).coerceAtLeast(0f)
            // Softly fade ticks that slide past the clipped top/bottom window edges (0 GPU layers).
            val halfRow = size.height / 2f
            val visualCenterY = slotIndex * pitchPx + halfRow + if (settling) 0f else nudge.value
            val edgeMargin = halfRow.coerceAtLeast(1f)
            val edgeAlpha = when {
                visualCenterY < edgeMargin -> (visualCenterY / edgeMargin).coerceIn(0f, 1f)
                visualCenterY > railHeightPx - edgeMargin ->
                    ((railHeightPx - visualCenterY) / edgeMargin).coerceIn(0f, 1f)
                else -> 1f
            }
            if (edgeAlpha <= 0.01f) return@drawBehind
            val baseColor = colorState.value
            // Keep the centred slot and the proportions of the previous scaled corners.
            drawRoundRect(
                color = if (edgeAlpha >= 0.99f) baseColor else baseColor.copy(alpha = baseColor.alpha * edgeAlpha),
                topLeft = Offset((size.width - width) / 2f, (size.height - height) / 2f),
                size = Size(width, height),
                cornerRadius = CornerRadius(width / 20f, height / 3f),
            )
        },
    )
}

/** 滚动条标签卡圆角。 */
private val ScrubLabelShape = RoundedCornerShape(8.dp)

/** Only touched/chosen rows and rows still shrinking own animation state. */
@androidx.compose.runtime.Stable
private class ScrubberScales(private val scope: CoroutineScope) {
    private class Entry {
        val animation: Animatable<Float, AnimationVector1D> = Animatable(1f)
        var target = 1f
        var job: Job? = null
    }

    private val entries = mutableStateMapOf<Int, Entry>()

    /**
     * 遍历用的可复用表（审计 5.50）：`update` 挂在 `SideEffect` 上，每次重组都跑一遍，
     * 原来 `entries.keys.toList()` 每次都分配一个新 List，正好落在跨轮滚动那几帧上。
     * 只复用这张表，窗口/命中/动画逻辑一律不动（高亮与滚动联动是已验收行为）。
     */
    private val scratch = ArrayList<Int>(16)

    /** Read from drawing so selection and animation frames do not invalidate composition. */
    fun value(turn: Int): Float = entries[turn]?.animation?.value ?: 1f

    fun update(visible: IntRange, chosen: Int?, pressed: Int?) {
        // 边遍历边改 `entries` 会并发修改，所以先拷下标再改。
        scratch.clear()
        scratch.addAll(entries.keys)
        for (i in scratch.indices) {
            val turn = scratch[i]
            if (turn !in visible) {
                entries.remove(turn)?.job?.cancel()
            } else if (turn != chosen && turn != pressed) {
                target(turn, 1f)
            }
        }
        pressed?.takeIf { it != chosen && it in visible }?.let { target(it, SCRUBBER_TOUCH_SCALE) }
        chosen?.takeIf { it in visible }?.let { target(it, SCRUBBER_PRESS_SCALE) }
    }

    private fun target(turn: Int, scale: Float) {
        val entry = entries[turn] ?: if (scale == 1f) return else Entry().also { entries[turn] = it }
        if (entry.target == scale) return
        entry.target = scale
        entry.job?.cancel()
        entry.job = scope.launch {
            entry.animation.animateTo(scale, ScrubberRowScaleSpec)
            // A newer target can have replaced this job; only a completed return to rest
            // releases the row. Leaving a row never snaps its scale back in the same frame.
            if (scale == 1f && entry.target == 1f && entries[turn] === entry) {
                entries.remove(turn)
            }
        }
    }

    fun clear() {
        entries.values.forEach { it.job?.cancel() }
        entries.clear()
    }
}

/**
 * One horizontal line per turn, stacked on the list's right edge: the user asked for
 * 「一条一条横线」 in place of the old ◀ i/N ▶ arrows, which also fought the status
 * line for width inside the composer.
 *
 * Only the newest few turns are drawn, one line each — no sampling, so every line is a real
 * turn and a tap lands where the eye aims — and the window slides up when the user is
 * reading something older than it, so "where am I" is always on screen. The current turn
 * is strongest; width and tint fall away symmetrically on either side of it.
 *
 * Dragging to the top line unlocks what is above it: the window slides up for as long as the
 * finger keeps pushing past the rail's top edge, one turn per row of travel, so a long
 * conversation is reachable in a single drag without the strip ever changing size. The unlocked
 * amount belongs to the conversation it was pulled in and is dropped when another is opened.
 *
 * Holding the strip brings up a label naming the turn under the finger, and dragging then
 * walks that label along the lines; lifting commits the jump. The whole rail is one gesture
 * handler rather than a tap target per row, which is what lets the rows sit close together:
 * the finger is matched to the nearest line, so it never has to land inside one.
 * (Interaction and the drag/exit thresholds are borrowed from Aether's ConversationTimeline;
 * the code here is our own.)
 */
@Composable
internal fun TurnScrubber(
    /** The conversation whose window this is: opening another one resets it. */
    conversationId: String,
    /**
     * **会话总轮数**（全局 1 基，最新那轮 = 这个数）。
     *
     * 旧参数名叫 `turns`、装的是"窗口里画了几轮"（≤8），而标签按全局轮号算、条数也按全局算 ——
     * 同一个下标被当两种坐标用，于是条数涨不上去、标签与行错位（用户：导航条对应轮次不对）。
     * 现在统一：这里给总轮数，窗口由 [scrubberWindow] 从总轮数 + 当前轮推出。
     */
    totalTurns: Int,
    /**
     * **已经加载出来的轮数**（窗口之外的还在盘上，没加载就不能跳过去）。
     */
    drawnTurns: Int,
    // **延迟读**（issue #26 原因一）：值随滚动每跨一个 item 就变；若由调用方在组合体里算好再传，
    // 每次变化都会让整个聊天页重组。改成 lambda 后只有本组件自己读、自己重组。
    current: () -> Int,
    modifier: Modifier = Modifier,
    labelOf: (Int) -> String,
    onJumpTo: (Int) -> Unit,
    /** 正在恢复位置（切会话/回书签）：视觉直接取目标值，不做补间，避免高亮从上往下扫。 */
    settling: Boolean = false,
) {
    // Draw only existing loaded turns, up to twelve.
    if (totalTurns <= 0) return
    val scheme = MaterialTheme.colorScheme
    // How far above the window the finger has pulled the strip — the turns it has unlocked in
    // this conversation. Kept for as long as the chat is open, dropped the moment another is
    // opened: a deep conversation unlocked in one chat must not decide what the next one shows.
    var unlocked by remember(conversationId) { mutableIntStateOf(0) }
    // A hold jumps immediately, which can change currentTurn while this pointer gesture is still
    // active. Keep its window centred on the turn it started from; unlocked still slides it up.
    var pinnedCurrentTurn by remember(conversationId) { mutableStateOf<Int?>(null) }
    // Keep consecutive real turns around the current one; every enabled line has one target.
    //
    // **current() 现在返回全局轮号**（1 基），与 [scrubberWindow] 的坐标一致。
    val currentTurn = current()
    val windowCurrentTurn = pinnedCurrentTurn ?: currentTurn
    val window = remember(totalTurns, drawnTurns, windowCurrentTurn, unlocked) {
        scrubberWindow(
            totalTurns = totalTurns,
            currentTurn = windowCurrentTurn,
            drawnTurns = drawnTurns,
            unlocked = unlocked,
        )
    }
    val rows = remember(window) { scrubberSlots(window) }
    if (rows.isEmpty()) return
    val rowCount = rows.size
    // >12 轮时窗口在中间滑动，高亮胶囊稳在居中槽位，刻度尺按实际滚动方向平滑滑过对应格数
    // （向下看新内容时刻度从下方 +pitchPx 向上滑入 0，向上看历史时从上方 -pitchPx 向下滑入 0）。
    val nudge = remember(conversationId) { Animatable(0f) }
    // Cancellation resets Animatable's velocity; retain the sampled velocity for a continuous
    // handoff when another window change arrives before the previous entry has settled.
    val nudgeVelocity = remember(conversationId) { floatArrayOf(0f) }
    // 信号用「阅读窗口」的起点：同一个纯函数，但不带 unlocked / pinnedCurrentTurn。
    //  · 中间滑动时它随 currentTurn 变 → 触发；
    //  · 快到顶/到底窗口被夹住、起点不变 → 不触发（正是用户说「除非快到顶或者到底」）；
    //  · ≤12 轮恒为 oldest → 不触发；
    //  · 拖动内部的 unlocked/pin 完全不进这个式子 ⇒ 松手 recenter 不会补一次假动效，
    //    取消的拖动也不会抖；currentTurn 也不必当信号（它还掺着 pendingTurn）。
    val readingWindowStart = remember(totalTurns, currentTurn, drawnTurns) {
        scrubberWindow(
            totalTurns = totalTurns,
            currentTurn = currentTurn,
            drawnTurns = drawnTurns,
        ).first
    }
    // A gesture outlives the recomposition it started in, so it reads the turns and the
    // jump through these instead of closing over values a new message has replaced.
    val latestRows by rememberUpdatedState(rows)
    val latestJump by rememberUpdatedState(onJumpTo)
    val latestCurrentTurn by rememberUpdatedState(currentTurn)
    val latestTotalTurns by rememberUpdatedState(totalTurns)
    val latestDrawnTurns by rememberUpdatedState(drawnTurns)
    val latestDrawerState by rememberUpdatedState(LocalDrawerGestureState.current)
    // Which row the finger is on, which row the label names, and whether the label is out.
    // All three are cleared when the finger lifts, so no frame can leave the rail stuck open.
    var pressRow by remember(conversationId, rowCount) { mutableIntStateOf(-1) }
    var selectionRow by remember(conversationId, rowCount) { mutableIntStateOf(0) }
    val labelVisibility = remember(conversationId, rowCount) { MutableTransitionState(false) }
    val shown = labelVisibility.targetState
    val selected = selectionRow.coerceIn(0, rowCount - 1)
    // Gestures advance the reading baseline too, so releasing cannot replay a window change
    // already observed while the finger was down.
    val lastReadingStart = remember(conversationId) { intArrayOf(readingWindowStart) }
    val railInteracting = pressRow >= 0 || shown
    val activeTurn = (if (shown) rows.getOrNull(selected) else null) ?: currentTurn
    val activeRowIndex = rows.indexOf(activeTurn).coerceIn(0, (rowCount - 1).coerceAtLeast(0))
    val indicatorRow = remember(conversationId) { Animatable(activeRowIndex.toFloat()) }
    val lastIndicatorTurn = remember(conversationId) { intArrayOf(activeTurn) }
    val lastIndicatorRows = remember(conversationId) { arrayOf(rows) }
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val labelMaxWidth = remember(screenWidthDp) { scrubberLabelMax(screenWidthDp.dp) }
    val rowPx = remember(density) { with(density) { SCRUBBER_ROW.toPx() } }
    val gapPx = remember(density) { with(density) { SCRUBBER_GAP.toPx() } }
    val pitchPx = rowPx + gapPx
    val halfRowPx = rowPx / 2f
    val railPx = remember(density) { with(density) { SCRUBBER_RAIL.toPx() } }
    val labelGapPx = remember(density) { with(density) { SCRUBBER_LABEL_GAP.toPx() } }
    val railHeightPx = rowPx * rowCount + gapPx * (rowCount - 1)
    LaunchedEffect(conversationId, activeTurn, rows, readingWindowStart, settling, railInteracting) {
        val prevTurn = lastIndicatorTurn[0]
        val prevRows = lastIndicatorRows[0]
        val prevStart = lastReadingStart[0]
        lastIndicatorTurn[0] = activeTurn
        lastIndicatorRows[0] = rows
        lastReadingStart[0] = readingWindowStart
        val targetRow = activeRowIndex.toFloat()
        if (settling || currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f) {
            indicatorRow.snapTo(targetRow)
            nudge.snapTo(0f)
            nudgeVelocity[0] = 0f
            return@LaunchedEffect
        }
        val sameTurnRecentered = activeTurn == prevTurn && prevRows != rows
        val shift = if (sameTurnRecentered) {
            null
        } else {
            scrubberWindowNudgeShift(prevStart, readingWindowStart, pitchPx, pressRow, shown)
        }
        if (sameTurnRecentered) {
            scrubberIndicatorSnapRow(prevTurn, prevRows, activeTurn, rows, indicatorRow.value)?.let { snap ->
                indicatorRow.snapTo(snap)
            }
            nudge.snapTo(0f)
            nudgeVelocity[0] = 0f
        } else if (shift != null) {
            val (newNudge, newIndicator) = scrubberCoupledShift(
                currentNudgePx = nudge.value,
                currentIndicatorRow = indicatorRow.value,
                shiftPx = shift,
                pitchPx = pitchPx,
                maxExtentPx = pitchPx * 1.5f,
                maxRowIndex = rowCount - 1,
            )
            nudge.snapTo(newNudge)
            indicatorRow.snapTo(newIndicator)
        }
        kotlinx.coroutines.coroutineScope {
            if (nudge.value != 0f) {
                launch {
                    nudge.animateTo(
                        0f,
                        ScrubberNudgeSettleSpec,
                        initialVelocity = nudgeVelocity[0],
                    ) { nudgeVelocity[0] = velocity }
                    nudgeVelocity[0] = 0f
                }
            } else {
                nudgeVelocity[0] = 0f
            }
            if (indicatorRow.value != targetRow) {
                launch {
                    val spec = when {
                        railInteracting -> ScrubberIndicatorDragSpec
                        shift != null -> ScrubberIndicatorWindowLeadSpec
                        else -> ScrubberIndicatorIdleSpec
                    }
                    indicatorRow.animateTo(targetRow, spec)
                }
            }
        }
    }
    val animationScope = rememberCoroutineScope()
    val rowScales = remember(conversationId, animationScope) { ScrubberScales(animationScope) }
    DisposableEffect(rowScales) {
        onDispose { rowScales.clear() }
    }
    SideEffect {
        rowScales.update(
            visible = window,
            chosen = if (shown) rows.getOrNull(selected) else null,
            pressed = rows.getOrNull(pressRow),
        )
    }
    val missingTickColor = remember(scheme.outlineVariant) { scheme.outlineVariant.copy(alpha = 0.35f) }
    val activeTickColor = remember(scheme.primary) { scheme.primary.copy(alpha = 0.28f) }
    val nearTickColor = remember(scheme.primary) { scheme.primary.copy(alpha = 0.44f) }
    val midTickColor = remember(scheme.primary) { scheme.primary.copy(alpha = 0.30f) }
    val nearFarTickColor = remember(scheme.primary) { scheme.primary.copy(alpha = 0.25f) }
    val farTickColor = remember(scheme.primary) { scheme.primary.copy(alpha = 0.20f) }
    val labelOffsetPx = selected * pitchPx + halfRowPx - railHeightPx / 2f
    val incomingPayload = if (shown) {
        ScrubberLabelPayload(
            text = latestRows.getOrNull(selected)?.takeIf { it > 0 }?.let(labelOf).orEmpty(),
            offsetPx = labelOffsetPx,
        )
    } else {
        remember(labelOffsetPx) { ScrubberLabelPayload(text = "", offsetPx = labelOffsetPx) }
    }
    val labelPayload = scrubberLabelPayload(conversationId, labelVisibility, incomingPayload)
    val labelDyPx = animateFloatAsState(
        targetValue = labelPayload.offsetPx,
        animationSpec = ScrubberLabelDySpec,
        label = "scrubber_label_dy",
    )

    // Full width for label measurement only; touch input is restricted to the 24dp rail column.
    val rootModifier = remember(modifier) { modifier.fillMaxWidth() }
    Box(modifier = rootModifier) {
        val oldestLoaded = (totalTurns - drawnTurns + 1).coerceAtLeast(1)
        val accessibilityActions = remember(conversationId, oldestLoaded, totalTurns) {
            listOf(
                CustomAccessibilityAction("上一轮") {
                    val cur = latestCurrentTurn
                    if (cur <= oldestLoaded) false else { latestJump(cur - 1); true }
                },
                CustomAccessibilityAction("下一轮") {
                    val cur = latestCurrentTurn
                    if (cur >= totalTurns) false else { latestJump(cur + 1); true }
                },
            )
        }
        val railHeightDp = SCRUBBER_ROW * rowCount + SCRUBBER_GAP * (rowCount - 1)
        Box(
            modifier = Modifier
                // The touch area is the rail and nothing else: exactly the width of the longest
                // line drawn, and the height of the rows plus their gaps.
                .width(SCRUBBER_RAIL)
                .height(railHeightDp)
                .drawWithContent {
                    drawContent()
                    val scale = rowScales.value(activeTurn)
                    val currentSlot = if (settling) activeRowIndex.toFloat() else indicatorRow.value
                    val rulerOffset = if (settling) 0f else nudge.value
                    // Subtle elastic breathing while gliding between turns, settling back to 20x3dp.
                    val motionProgress = if (settling) 0f else (
                        abs(activeRowIndex - currentSlot) + abs(rulerOffset) / pitchPx.coerceAtLeast(1f)
                        ).coerceIn(0f, 1f)
                    val width = ((20f - motionProgress * 1.2f) * scale * this.density).coerceIn(0f, size.width)
                    val height = ((3f + motionProgress * 0.4f) * scale * this.density).coerceAtLeast(0f)
                    val centerY = (currentSlot * pitchPx + halfRowPx + rulerOffset)
                        .coerceIn(halfRowPx, (size.height - halfRowPx).coerceAtLeast(halfRowPx))
                    drawRoundRect(
                        color = scheme.primary,
                        topLeft = Offset((size.width - width) / 2f, centerY - height / 2f),
                        size = Size(width, height),
                        cornerRadius = CornerRadius(height / 2f, height / 2f),
                    )
                }
                .align(Alignment.CenterEnd)
                .semantics {
                    contentDescription = "对话轮次导航"
                    stateDescription = "第 $currentTurn 轮，共 $totalTurns 轮"
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        currentTurn.coerceIn(oldestLoaded, totalTurns).toFloat(),
                        oldestLoaded.toFloat()..totalTurns.toFloat(),
                    )
                    setProgress("跳转轮次") { requested ->
                        if (!requested.isFinite()) false else {
                            latestJump(requested.roundToInt().coerceIn(oldestLoaded, totalTurns))
                            true
                        }
                    }
                    customActions = accessibilityActions
                }
                // One handler for the whole rail instead of a clickable per row: the finger
                // is matched to the nearest line, so a press between two lines still lands
                // on one of them and a drag can cross rows without dropping the gesture.
                .pointerInput(conversationId, rowCount) {
                    val hitRowPx = SCRUBBER_ROW.toPx()
                    val hitGapPx = SCRUBBER_GAP.toPx()
                    val hitPitchPx = SCRUBBER_ROW.toPx() + SCRUBBER_GAP.toPx()
                    val railWidthPx = SCRUBBER_RAIL.toPx()
                    val dragPx = SCRUBBER_DRAG_THRESHOLD.toPx()
                    val exitPx = SCRUBBER_EXIT_TOLERANCE.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val railRows = latestRows
                        if (railRows.isEmpty()) return@awaitEachGesture
                        val startRow =
                            scrubberRowFor(down.position.y, hitRowPx, hitPitchPx, railRows.size)
                        if (railRows[startRow] <= 0) return@awaitEachGesture
                        down.consume()
                        val claimedDrawer = latestDrawerState
                        claimedDrawer?.priorityPointerId = down.id
                        claimedDrawer?.priorityCanScroll = null
                        val gestureAnchorTurn = latestCurrentTurn
                        try {
                            pinnedCurrentTurn = gestureAnchorTurn
                            pressRow = startRow
                            selectionRow = startRow
                            labelVisibility.targetState = false
                            var travel = 0f
                            // Only a gesture that really moved is eligible for the off-rail cancel
                            // below; a tap and a still hold always jump.
                            var dragged = false
                            var pointer = down.position
                            // True only until the hold has run out; after that the pointer is
                            // awaited without a deadline, so a slow drag is never cut short.
                            var waiting = true
                            var pressed = true
                            // 长按已经跳过的轮次：抬手时若目标没变就不再跳第二次（避免滚动被重置）。
                            var holdJumped: Int? = null
                            while (pressed) {
                                val event = if (waiting) {
                                    withTimeoutOrNull(SCRUBBER_LONG_PRESS_MS) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                    }
                                } else {
                                    awaitPointerEvent(PointerEventPass.Initial)
                                }
                                if (event == null) {
                                    // 长按到底：标签亮起，并且**当场定位**到手指所在的这一轮
                                    // （用户要求"长按导航条时显示高亮并定位到对应位置"；
                                    // 原来只亮标签、非要等抬手才跳，长按像没反应）。
                                    waiting = false
                                    labelVisibility.targetState = true
                                    val target = latestRows.getOrNull(selectionRow)?.takeIf { it > 0 }
                                    if (target != null) {
                                        holdJumped = target
                                        latestJump(target)
                                    }
                                    continue
                                }
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null) {
                                    pressed = false
                                    continue
                                }
                                // Both axes, but only the dominant one per event: summing them
                                // doubled the jitter during a still hold and could pop the label
                                // before the 220ms hold, while counting Y alone let a purely
                                // horizontal drag off the rail slip through as a jump.
                                travel += max(
                                    abs(change.position.y - pointer.y),
                                    abs(change.position.x - pointer.x),
                                )
                                pointer = change.position
                                if (travel >= dragPx) {
                                    // Dragging is an answer in itself, so it skips the rest of the
                                    // hold and starts previewing turns at once.
                                    waiting = false
                                    dragged = true
                                    labelVisibility.targetState = true
                                    selectionRow = scrubberRowFor(
                                        change.position.y,
                                        hitRowPx,
                                        hitPitchPx,
                                        railRows.size,
                                    ).coerceAtLeast(railRows.indexOfFirst { it > 0 }.coerceAtLeast(0))
                                    // On the top line the strip gives ground: a finger that keeps
                                    // pushing up unlocks the turns above the window, one row of
                                    // travel at a time, so the whole conversation is reachable in
                                    // one drag. The window slides rather than grows, so the rows
                                    // never move under the hand and the line the finger is on stays
                                    // the line it is on.
                                    unlocked = scrubberPull(
                                        y = change.position.y,
                                        rowPx = hitRowPx,
                                        pitchPx = hitPitchPx,
                                        pull = unlocked,
                                    )
                                }
                                pressed = change.pressed
                                // Consumed here so the transcript under the rail never scrolls
                                // along: dragging the strip previews turns, it does not move the
                                // conversation. The jump happens once, on the lift.
                                change.consume()
                            }
                            val destinationRow = selectionRow
                            // A finger that has really dragged and then wanders off the strip was
                            // after the transcript rather than a turn, so the jump is dropped and the
                            // strip springs back. Tested on the two sides and the bottom of the rail —
                            // not the top. Pushing up past the first line is precisely how the turns
                            // above the window are unlocked (see [scrubberPull]), and cancelling there
                            // made the user's own gesture work against itself: one turn of unlock is
                            // about 17dp of travel, and this tolerance killed the whole gesture at
                            // 28dp — so the harder they pulled for more history, the more certainly
                            // the lift did nothing at all. Which is what "导航条条数没增加" is: the
                            // strip had unlocked a line or two and then thrown the jump away.
                            //
                            // The handler restarts if the slot count changes; a sliding full window
                            // keeps its gesture. Exit bounds use the same rows as the initial hit test.
                            val railBottomPx =
                                hitRowPx * railRows.size + hitGapPx * (railRows.size - 1)
                            val cancelled = dragged && (
                                pointer.x < -exitPx ||
                                    pointer.x > railWidthPx + exitPx ||
                                    pointer.y > railBottomPx + exitPx
                                )
                            // Resolve against the latest window inputs and this pointer's final
                            // pull amount, even if the new rows have not reached composition yet.
                            if (!cancelled) {
                                // Resolve the actual turn before releasing the pin; comparing a
                                // turn number also avoids a duplicate jump after a held preview.
                                val target = resolveScrubberReleaseTarget(
                                    railRows = railRows,
                                    destinationRow = destinationRow,
                                    dragged = dragged,
                                    pull = unlocked,
                                    totalTurns = latestTotalTurns,
                                    anchorTurn = gestureAnchorTurn,
                                    drawnTurns = latestDrawnTurns,
                                )
                                if (target != null && target != holdJumped) latestJump(target)
                            }
                        } finally {
                            if (claimedDrawer?.priorityPointerId == down.id) {
                                claimedDrawer.priorityPointerId = null
                                claimedDrawer.priorityCanScroll = null
                            }
                            // Also runs when pointerInput is cancelled (including a slot-count
                            // change), so a hold cannot leave its window pinned or rail highlighted.
                            pressRow = -1
                            labelVisibility.targetState = false
                            // Recenter on the resulting current turn and forget this pull.
                            unlocked = 0
                            pinnedCurrentTurn = null
                        }
                    }
                },
        ) {
            Column(
                modifier = Modifier
                    .matchParentSize()
                    .clipToBounds()
                    // 窗口切换的刻度尺入位动画只在绘制期读，并裁切在固定轨道高度内，避免整条外轮廓跳动。
                    .graphicsLayer { translationY = nudge.value },
                verticalArrangement = Arrangement.spacedBy(SCRUBBER_GAP),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                for (index in rows.indices) {
                    val turn = rows[index]
                    val exists = turn > 0
                    val active = exists && turn == activeTurn
                    val distance = abs(turn.toLong() - activeTurn)
                    val targetWidth = when {
                        active -> 14f
                        exists && distance == 1L -> 15f
                        exists && distance == 2L -> 12f
                        exists && distance == 3L -> 9.5f
                        else -> 8f
                    }
                    val targetColor = when {
                        !exists -> missingTickColor
                        active -> activeTickColor
                        distance == 1L -> nearTickColor
                        distance == 2L -> midTickColor
                        distance == 3L -> nearFarTickColor
                        else -> farTickColor
                    }
                    TurnScrubberTick(
                        conversationId = conversationId,
                        turn = turn,
                        slotIndex = index,
                        pitchPx = pitchPx,
                        railHeightPx = railHeightPx,
                        nudge = nudge,
                        targetWidth = targetWidth,
                        targetColor = targetColor,
                        rowScales = rowScales,
                        settling = settling,
                        modifier = ScrubberTickBoxSizeModifier,
                    )
                }
            }
        }
        val labelTextModifier = remember(labelMaxWidth, scheme.inverseSurface) {
            Modifier
                .widthIn(max = labelMaxWidth)
                .clip(ScrubLabelShape)
                .background(scheme.inverseSurface)
                .padding(horizontal = 10.dp, vertical = 6.dp)
        }
        AnimatedVisibility(
            visibleState = labelVisibility,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .graphicsLayer {
                    translationX = -(railPx + labelGapPx)
                    translationY = labelDyPx.value
                },
            enter = ScrubberLabelEnter,
            exit = ScrubberLabelExit,
        ) {
            Text(
                text = labelPayload.text,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.inverseOnSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = labelTextModifier,
            )
        }
    }
}

private val ScrubberTickBoxSizeModifier = Modifier.width(SCRUBBER_RAIL).height(SCRUBBER_ROW)
private val ScrubberNudgeSettleSpec = spring<Float>(dampingRatio = 1f, stiffness = 360f)
private val ScrubberTickWidthSpec = spring<Float>(dampingRatio = 0.86f, stiffness = 800f)
private val ScrubberTickHeightSpec = spring<Float>(dampingRatio = 0.9f, stiffness = 900f)
private val ScrubberTickColorSpec = tween<Color>(120, easing = SCRUBBER_EASING)
private val ScrubberRowScaleSpec = spring<Float>(dampingRatio = 0.82f, stiffness = 850f)
private val ScrubberIndicatorDragSpec = spring<Float>(dampingRatio = 0.85f, stiffness = 900f)
private val ScrubberIndicatorWindowLeadSpec = spring<Float>(dampingRatio = 0.94f, stiffness = 920f)
private val ScrubberIndicatorIdleSpec = spring<Float>(dampingRatio = 0.82f, stiffness = 500f)
private val ScrubberLabelDySpec = spring<Float>(dampingRatio = 0.9f, stiffness = 900f)
private val ScrubberLabelEnter = fadeIn(tween(SCRUBBER_LABEL_IN_MS)) + scaleIn(
    initialScale = 0.94f,
    transformOrigin = TransformOrigin(1f, 0.5f),
    animationSpec = ScrubberTickWidthSpec,
)
private val ScrubberLabelExit = fadeOut(tween(SCRUBBER_LABEL_OUT_MS)) + scaleOut(
    targetScale = 0.97f,
    transformOrigin = TransformOrigin(1f, 0.5f),
    animationSpec = tween(100, easing = SCRUBBER_EASING),
)

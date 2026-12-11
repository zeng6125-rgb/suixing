package com.suixing.agent.ui.drawer

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.dp
import kotlin.math.exp
import kotlin.math.roundToInt

internal const val HOME_CORNER_STEPS = 32
internal const val MAX_SHADOW_DRAW_RECTS = 8
private const val SHADOW_STOP_COUNT = 49
private val HOME_SHADOW_SPREAD_DP = 76.dp
private const val LIGHT_SHADOW_RGB = 0x0E141F
private const val DARK_SHADOW_RGB = 0x000000
private const val LIGHT_PEAK_ALPHA = 0.054f
private const val DARK_PEAK_ALPHA = 0.22f
private val DARK_HOME_CARD_RIM_COLOR = Color.White.copy(alpha = 0.04f)

// Precompute center, inner half-size, and 1/spread on CPU (2 uniform writes/frame) and use exp2
// (single hardware SFU instruction on mobile GPUs) for exact dual-exponential penumbra falloff.
private const val HOME_CARD_SHADOW_AGSL = """
uniform float4 uBox;
uniform float4 uParams;
uniform float3 uColor;

half4 main(float2 fragCoord) {
    float2 q = abs(fragCoord - uBox.xy) - uBox.zw;
    float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - uParams.x;
    float t = d * uParams.y;
    if (d < -2.0 || t >= 1.0) {
        return half4(0.0);
    }
    if (d <= 0.0) {
        return half4(uColor * uParams.z, uParams.z);
    }
    float u = 1.0 - t;
    float falloff = (0.30 * exp2(-12.9842554 * t) + 0.70 * exp2(-4.9051631 * t)) * u * u;
    float a = uParams.z * falloff;
    float ign = fract(52.9829189 * fract(dot(fragCoord, float2(0.06711056, 0.00583715))));
    a = clamp(a + (ign - 0.5) * (1.0 / 255.0), 0.0, 1.0);
    return half4(uColor * a, a);
}
"""

internal data class DrawerHomeCardBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerRadiusPx: Float,
    val spreadPx: Float,
)

internal fun drawerHomeShadowStrength(progress: Float): Float =
    progress.coerceIn(0f, 1f)

/**
 * Strictly convex dual-exponential penumbra over [HOME_SHADOW_SPREAD_DP]:
 * - 30% ambient occlusion contact decay `exp(-9.0 * t) * (1 - t)^2`
 * - 70% feather-soft atmospheric veil `exp(-3.4 * t) * (1 - t)^2`
 * Both terms have positive second derivatives on [0, 1), eliminating any inflection shelf.
 */
internal fun drawerHomeShadowFalloff(t: Float): Float {
    val clamped = t.coerceIn(0f, 1f).toDouble()
    val u = 1.0 - clamped
    if (u <= 0.0) return 0f
    val core = exp(-9.0 * clamped)
    val veil = exp(-3.4 * clamped)
    return ((0.30 * core + 0.70 * veil) * u * u).toFloat()
}

internal fun drawerHomeCornerStep(progress: Float): Int {
    val rounding = drawerHomeCornerFraction(progress)
    return (rounding * HOME_CORNER_STEPS + 0.5f).toInt().coerceIn(0, HOME_CORNER_STEPS)
}

private fun appendRect(
    out: FloatArray,
    count: Int,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
): Int {
    if (left >= right || top >= bottom) return count
    val base = count * 4
    out[base] = left
    out[base + 1] = top
    out[base + 2] = right
    out[base + 3] = bottom
    return count + 1
}

/**
 * Partitions the visible shadow region `[drawLeft, drawTop, drawRight, drawBottom]` into up to
 * [MAX_SHADOW_DRAW_RECTS] strictly disjoint strips, carving out both straight-edge opaque interior
 * boxes of the rounded home card (`[left+1, right-1] x [innerTop, innerBottom]` and
 * `[innerLeft, innerRight] x [top+1, bottom-1]`). Cuts AGSL fragment shading by ~34%-68% per frame
 * without omitting any visible shadow pixel.
 */
private fun fillShadowDrawRects(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    cornerRadiusPx: Float,
    spreadPx: Float,
    viewportW: Float,
    viewportH: Float,
    out: FloatArray,
): Int {
    val drawLeft = (left - spreadPx).coerceAtLeast(0f)
    val drawTop = (top - spreadPx).coerceAtLeast(0f)
    val drawRight = (right + spreadPx).coerceAtMost(viewportW)
    val drawBottom = (bottom + spreadPx).coerceAtMost(viewportH)
    if (drawLeft >= drawRight || drawTop >= drawBottom) return 0

    val safeLeft = (left + 1f).coerceIn(drawLeft, drawRight)
    val safeRight = (right - 1f).coerceIn(safeLeft, drawRight)
    val safeTop = (top + 1f).coerceIn(drawTop, drawBottom)
    val safeBottom = (bottom - 1f).coerceIn(safeTop, drawBottom)
    val innerLeft = (left + cornerRadiusPx + 1f).coerceIn(drawLeft, drawRight)
    val innerRight = (right - cornerRadiusPx - 1f).coerceIn(innerLeft, drawRight)
    val innerTop = (top + cornerRadiusPx + 1f).coerceIn(drawTop, drawBottom)
    val innerBottom = (bottom - cornerRadiusPx - 1f).coerceIn(innerTop, drawBottom)

    var count = 0
    if (innerTop >= innerBottom) {
        if (innerLeft >= innerRight) {
            return appendRect(out, 0, drawLeft, drawTop, drawRight, drawBottom)
        }
        count = appendRect(out, count, drawLeft, drawTop, innerLeft, drawBottom)
        count = appendRect(out, count, innerRight, drawTop, drawRight, drawBottom)
        count = appendRect(out, count, innerLeft, drawTop, innerRight, safeTop)
        count = appendRect(out, count, innerLeft, safeBottom, innerRight, drawBottom)
        return count
    }

    // 1. Top Y-band [drawTop, innerTop]
    if (drawTop < innerTop) {
        if (innerLeft < innerRight) {
            count = appendRect(out, count, drawLeft, drawTop, innerLeft, innerTop)
            count = appendRect(out, count, innerLeft, drawTop, innerRight, minOf(safeTop, innerTop))
            count = appendRect(out, count, innerRight, drawTop, drawRight, innerTop)
        } else {
            count = appendRect(out, count, drawLeft, drawTop, drawRight, innerTop)
        }
    }

    // 2. Middle Y-band [innerTop, innerBottom]: skip [safeLeft, safeRight] behind straight edges.
    count = appendRect(out, count, drawLeft, innerTop, safeLeft, innerBottom)
    count = appendRect(out, count, safeRight, innerTop, drawRight, innerBottom)

    // 3. Bottom Y-band [innerBottom, drawBottom]
    if (innerBottom < drawBottom) {
        if (innerLeft < innerRight) {
            count = appendRect(out, count, drawLeft, innerBottom, innerLeft, drawBottom)
            count = appendRect(out, count, innerLeft, maxOf(safeBottom, innerBottom), innerRight, drawBottom)
            count = appendRect(out, count, innerRight, innerBottom, drawRight, drawBottom)
        } else {
            count = appendRect(out, count, drawLeft, innerBottom, drawRight, drawBottom)
        }
    }
    return count
}

internal fun drawerHomeShadowDrawRects(
    bounds: DrawerHomeCardBounds,
    viewportW: Float,
    viewportH: Float,
    out: FloatArray,
): Int = fillShadowDrawRects(
    bounds.left, bounds.top, bounds.right, bounds.bottom,
    bounds.cornerRadiusPx, bounds.spreadPx, viewportW, viewportH, out,
)

private class ScratchCardBounds {
    var left = 0f
    var top = 0f
    var right = 0f
    var bottom = 0f
    var cornerRadiusPx = 0f
    var spreadPx = 0f
    var cornerStep = 0
}

private fun fillCardBounds(
    out: ScratchCardBounds,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    panelWidthPx: Float,
    cornerMaxPx: Float,
    spreadBasePx: Float,
    progress: Float,
) {
    val p = progress.coerceIn(0f, 1f)
    val scale = 1f - 0.05f * p
    val halfW = viewportWidthPx * 0.5f * scale
    val halfH = viewportHeightPx * 0.5f * scale
    val tx = panelWidthPx * p
    val step = drawerHomeCornerStep(p)
    val maxCorner = minOf(halfW, halfH).coerceAtLeast(0f)
    out.left = viewportWidthPx * 0.5f - halfW + tx
    out.top = viewportHeightPx * 0.5f - halfH
    out.right = viewportWidthPx * 0.5f + halfW + tx
    out.bottom = viewportHeightPx * 0.5f + halfH
    out.cornerRadiusPx = (cornerMaxPx * (step.toFloat() / HOME_CORNER_STEPS) * scale).coerceIn(0f, maxCorner)
    out.spreadPx = (spreadBasePx * scale).coerceAtLeast(1f)
    out.cornerStep = step
}

private fun drawerHomeShadowDrawRects(
    bounds: ScratchCardBounds,
    viewportW: Float,
    viewportH: Float,
    out: FloatArray,
): Int = fillShadowDrawRects(
    bounds.left, bounds.top, bounds.right, bounds.bottom,
    bounds.cornerRadiusPx, bounds.spreadPx, viewportW, viewportH, out,
)

internal fun drawerHomeCardBounds(
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    panelWidthPx: Float,
    cornerMaxPx: Float,
    spreadBasePx: Float,
    progress: Float,
): DrawerHomeCardBounds {
    val scratch = ScratchCardBounds()
    fillCardBounds(scratch, viewportWidthPx, viewportHeightPx, panelWidthPx, cornerMaxPx, spreadBasePx, progress)
    return DrawerHomeCardBounds(
        left = scratch.left,
        top = scratch.top,
        right = scratch.right,
        bottom = scratch.bottom,
        cornerRadiusPx = scratch.cornerRadiusPx,
        spreadPx = scratch.spreadPx,
    )
}

internal fun buildLinearShadowStops(shadowRgb: Int = DARK_SHADOW_RGB): Pair<IntArray, FloatArray> {
    val rgb = shadowRgb and 0x00FFFFFF
    val colors = IntArray(SHADOW_STOP_COUNT)
    val stops = FloatArray(SHADOW_STOP_COUNT)
    for (i in 0 until SHADOW_STOP_COUNT) {
        val t = i.toFloat() / (SHADOW_STOP_COUNT - 1)
        val alpha = (drawerHomeShadowFalloff(t) * 255f).roundToInt().coerceIn(0, 255)
        colors[i] = (alpha shl 24) or rgb
        stops[i] = t
    }
    return colors to stops
}

internal fun buildRadialShadowStops(innerRatio: Float, baseColors: IntArray): Pair<IntArray, FloatArray> {
    val clampedInner = innerRatio.coerceIn(0f, 0.999f)
    if (clampedInner <= 0f) {
        val stops = FloatArray(SHADOW_STOP_COUNT) { i -> i.toFloat() / (SHADOW_STOP_COUNT - 1) }
        return baseColors.copyOf() to stops
    }
    val colors = IntArray(SHADOW_STOP_COUNT + 1)
    val stops = FloatArray(SHADOW_STOP_COUNT + 1)
    colors[0] = baseColors[0]
    stops[0] = 0f
    val span = 1f - clampedInner
    for (i in 0 until SHADOW_STOP_COUNT) {
        val t = i.toFloat() / (SHADOW_STOP_COUNT - 1)
        colors[i + 1] = baseColors[i]
        stops[i + 1] = (clampedInner + t * span).coerceIn(0f, 1f)
    }
    return colors to stops
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class HomeCardShadowRuntimeRenderer(shadowRgb: Int) {
    private val runtimeShader = RuntimeShader(HOME_CARD_SHADOW_AGSL)
    private var currentColorRgb = Int.MIN_VALUE
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = runtimeShader
    }
    private val stripRects = FloatArray(MAX_SHADOW_DRAW_RECTS * 4)

    init {
        setColor(shadowRgb)
    }

    fun setColor(shadowRgb: Int) {
        if (currentColorRgb == shadowRgb) return
        currentColorRgb = shadowRgb
        val rF = ((shadowRgb shr 16) and 0xFF) / 255f
        val gF = ((shadowRgb shr 8) and 0xFF) / 255f
        val bF = (shadowRgb and 0xFF) / 255f
        runtimeShader.setFloatUniform("uColor", rF, gF, bF)
    }

    fun draw(
        nc: Canvas,
        bounds: ScratchCardBounds,
        viewportW: Float,
        viewportH: Float,
        alpha: Float,
    ) {
        val count = drawerHomeShadowDrawRects(bounds, viewportW, viewportH, stripRects)
        if (count == 0) return

        val centerX = 0.5f * (bounds.left + bounds.right)
        val centerY = 0.5f * (bounds.top + bounds.bottom)
        val innerHalfX = 0.5f * (bounds.right - bounds.left) - bounds.cornerRadiusPx
        val innerHalfY = 0.5f * (bounds.bottom - bounds.top) - bounds.cornerRadiusPx
        runtimeShader.setFloatUniform("uBox", centerX, centerY, innerHalfX, innerHalfY)
        runtimeShader.setFloatUniform("uParams", bounds.cornerRadiusPx, 1f / bounds.spreadPx, alpha, 0f)
        for (i in 0 until count) {
            val base = i * 4
            nc.drawRect(
                stripRects[base],
                stripRects[base + 1],
                stripRects[base + 2],
                stripRects[base + 3],
                paint,
            )
        }
    }
}

private class HomeCardShadowFallbackRenderer(
    val shadowRgb: Int,
    val cornerMaxPx: Float,
    val spreadBasePx: Float,
) {
    private val leftShader: LinearGradient
    private val topShader: LinearGradient
    private val bottomShader: LinearGradient
    private val radialShaders: Array<RadialGradient>
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }

    init {
        val (linearColors, linearStops) = buildLinearShadowStops(shadowRgb)
        leftShader = LinearGradient(0f, 0f, -1f, 0f, linearColors, linearStops, Shader.TileMode.CLAMP)
        topShader = LinearGradient(0f, 0f, 0f, -1f, linearColors, linearStops, Shader.TileMode.CLAMP)
        bottomShader = LinearGradient(0f, 0f, 0f, 1f, linearColors, linearStops, Shader.TileMode.CLAMP)
        radialShaders = Array(HOME_CORNER_STEPS + 1) { step ->
            val rUnscaled = cornerMaxPx * (step.toFloat() / HOME_CORNER_STEPS)
            val ratio = rUnscaled / (rUnscaled + spreadBasePx).coerceAtLeast(1f)
            val (rColors, rStops) = buildRadialShadowStops(ratio, linearColors)
            RadialGradient(0f, 0f, 1f, rColors, rStops, Shader.TileMode.CLAMP)
        }
    }

    fun draw(
        nc: Canvas,
        bounds: ScratchCardBounds,
        w: Float,
        h: Float,
        alphaByte: Int,
    ) {
        val left = bounds.left
        val top = bounds.top
        val right = minOf(bounds.right, w)
        val bottom = bounds.bottom
        val r = bounds.cornerRadiusPx
        val spread = bounds.spreadPx
        val cxLeft = left + r
        val cyTop = top + r
        val cyBottom = bottom - r
        val cornerShader = radialShaders[bounds.cornerStep]
        val outerR = r + spread

        paint.alpha = alphaByte
        val drawLeft = (left - spread).coerceAtLeast(0f)

        // 1. Left straight band
        if (drawLeft < left && cyTop < cyBottom) {
            matrix.setScale(spread, 1f)
            matrix.postTranslate(left, 0f)
            leftShader.setLocalMatrix(matrix)
            paint.shader = leftShader
            nc.drawRect(drawLeft, cyTop, left, cyBottom, paint)
        }

        // 2. Top-left corner quadrant
        val drawTop = (top - spread).coerceAtLeast(0f)
        if (drawLeft < cxLeft && drawTop < cyTop) {
            matrix.setScale(outerR, outerR)
            matrix.postTranslate(cxLeft, cyTop)
            cornerShader.setLocalMatrix(matrix)
            paint.shader = cornerShader
            nc.drawRect(drawLeft, drawTop, minOf(cxLeft, w), cyTop, paint)
        }

        // 3. Bottom-left corner quadrant
        val drawBottom = (bottom + spread).coerceAtMost(h)
        if (drawLeft < cxLeft && cyBottom < drawBottom) {
            matrix.setScale(outerR, outerR)
            matrix.postTranslate(cxLeft, cyBottom)
            cornerShader.setLocalMatrix(matrix)
            paint.shader = cornerShader
            nc.drawRect(drawLeft, cyBottom, minOf(cxLeft, w), drawBottom, paint)
        }

        // 4. Top straight band
        if (cxLeft < right && drawTop < top) {
            matrix.setScale(1f, spread)
            matrix.postTranslate(0f, top)
            topShader.setLocalMatrix(matrix)
            paint.shader = topShader
            nc.drawRect(cxLeft, drawTop, right, top, paint)
        }

        // 5. Bottom straight band
        if (cxLeft < right && bottom < drawBottom) {
            matrix.setScale(1f, spread)
            matrix.postTranslate(0f, bottom)
            bottomShader.setLocalMatrix(matrix)
            paint.shader = bottomShader
            nc.drawRect(cxLeft, bottom, right, drawBottom, paint)
        }
    }
}

private data class HomeCardShadowElement(
    val progressState: State<Float>,
    val panelWidthPx: Float,
    val cornerMaxDp: Float,
    val darkTheme: Boolean,
) : ModifierNodeElement<HomeCardShadowNode>() {
    override fun create(): HomeCardShadowNode = HomeCardShadowNode(
        progressState = progressState,
        panelWidthPx = panelWidthPx,
        cornerMaxDp = cornerMaxDp,
        darkTheme = darkTheme,
    )

    override fun update(node: HomeCardShadowNode) {
        node.progressState = progressState
        node.panelWidthPx = panelWidthPx
        node.cornerMaxDp = cornerMaxDp
        node.darkTheme = darkTheme
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "drawHomeCardShadow"
        properties["panelWidthPx"] = panelWidthPx
        properties["cornerMaxDp"] = cornerMaxDp
        properties["darkTheme"] = darkTheme
    }
}

private class HomeCardShadowNode(
    var progressState: State<Float>,
    var panelWidthPx: Float,
    var cornerMaxDp: Float,
    var darkTheme: Boolean,
) : Modifier.Node(), DrawModifierNode {
    private val bounds = ScratchCardBounds()
    private var runtimeRenderer: HomeCardShadowRuntimeRenderer? = null
    private var fallbackRenderer: HomeCardShadowFallbackRenderer? = null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun ensureRuntimeRenderer(shadowRgb: Int): HomeCardShadowRuntimeRenderer {
        val existing = runtimeRenderer
        if (existing != null) {
            existing.setColor(shadowRgb)
            return existing
        }
        return HomeCardShadowRuntimeRenderer(shadowRgb).also { runtimeRenderer = it }
    }

    private fun ensureFallbackRenderer(
        shadowRgb: Int,
        cornerMaxPx: Float,
        spreadBasePx: Float,
    ): HomeCardShadowFallbackRenderer {
        val existing = fallbackRenderer
        if (existing != null &&
            existing.shadowRgb == shadowRgb &&
            existing.cornerMaxPx == cornerMaxPx &&
            existing.spreadBasePx == spreadBasePx
        ) {
            return existing
        }
        return HomeCardShadowFallbackRenderer(shadowRgb, cornerMaxPx, spreadBasePx).also {
            fallbackRenderer = it
        }
    }

    override fun ContentDrawScope.draw() {
        val progress = progressState.value
        val shadowRgb = if (darkTheme) DARK_SHADOW_RGB else LIGHT_SHADOW_RGB
        if (progress > 0f) {
            val cornerMaxPx = cornerMaxDp.dp.toPx()
            val spreadBasePx = HOME_SHADOW_SPREAD_DP.toPx()
            val peakAlpha = if (darkTheme) DARK_PEAK_ALPHA else LIGHT_PEAK_ALPHA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val alpha = peakAlpha * drawerHomeShadowStrength(progress)
                if (alpha > 0f) {
                    val renderer = ensureRuntimeRenderer(shadowRgb)
                    val w = size.width
                    val h = size.height
                    fillCardBounds(bounds, w, h, panelWidthPx, cornerMaxPx, spreadBasePx, progress)
                    renderer.draw(drawContext.canvas.nativeCanvas, bounds, w, h, alpha)
                }
            } else {
                val strength = drawerHomeShadowStrength(progress)
                val alphaByte = (peakAlpha * strength * 255f).roundToInt().coerceIn(0, 255)
                if (alphaByte > 0) {
                    val renderer = ensureFallbackRenderer(shadowRgb, cornerMaxPx, spreadBasePx)
                    val w = size.width
                    val h = size.height
                    fillCardBounds(bounds, w, h, panelWidthPx, cornerMaxPx, spreadBasePx, progress)
                    renderer.draw(drawContext.canvas.nativeCanvas, bounds, w, h, alphaByte)
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runtimeRenderer == null) {
            // Pre-warm the AGSL shader once so the first drawer open never pays compilation latency.
            ensureRuntimeRenderer(shadowRgb)
        }
        drawContent()
    }
}

/**
 * Draws a 2D analytical SDF drop shadow around the exposed edges and rounded corners of the scaled
 * home card. On API 33+, uses a single-pass AGSL RuntimeShader with screen-space IGN dithering to
 * eliminate 8-bit quantization banding; older APIs fall back to cached Linear/Radial gradients.
 * Backed by a [ModifierNodeElement] so shell recompositions never invalidate or recompile shaders.
 */
internal fun Modifier.drawHomeCardShadow(
    progressState: State<Float>,
    panelWidthPx: Float,
    cornerMaxDp: Float,
    darkTheme: Boolean,
): Modifier = this then HomeCardShadowElement(
    progressState = progressState,
    panelWidthPx = panelWidthPx,
    cornerMaxDp = cornerMaxDp,
    darkTheme = darkTheme,
)

/**
 * Dark-mode 0.5dp micro-rim drawn as an isolated sibling overlay inside the clipped home card.
 * Uses [CompositingStrategy.ModulateAlpha] (zero offscreen FBO) and observes only discrete
 * [SuixingDrawerState.homeCornerStep] / [SuixingDrawerState.isHomeExposed] in draw, so 90% of
 * drawer travel (`progress >= 0.10`) updates only RenderNode alpha without DisplayList re-recording.
 */
@Composable
internal fun DrawerHomeCardRim(
    state: SuixingDrawerState,
    cornerMaxDp: Float,
) {
    val modifier = remember(state, cornerMaxDp) {
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = state.visualProgress.value
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .drawWithCache {
                val rimStroke = Stroke(width = 1.dp.toPx())
                val maxCornerPx = cornerMaxDp.dp.toPx()
                onDrawBehind {
                    if (!state.isHomeExposed) return@onDrawBehind
                    val cornerPx = maxCornerPx * (state.homeCornerStep.toFloat() / HOME_CORNER_STEPS)
                    drawRoundRect(
                        color = DARK_HOME_CARD_RIM_COLOR,
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                        style = rimStroke,
                    )
                }
            }
    }
    Spacer(modifier)
}

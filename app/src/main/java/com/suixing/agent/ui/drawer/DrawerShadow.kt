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
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import kotlin.math.exp
import kotlin.math.roundToInt

internal const val HOME_CORNER_STEPS = 32
private const val SHADOW_STOP_COUNT = 49
private val HOME_SHADOW_SPREAD_DP = 76.dp
private const val LIGHT_SHADOW_RGB = 0x0E141F
private const val DARK_SHADOW_RGB = 0x000000
private const val LIGHT_PEAK_ALPHA = 0.054f
private const val DARK_PEAK_ALPHA = 0.22f

private const val HOME_CARD_SHADOW_AGSL = """
uniform float4 uRect;
uniform float uRadius;
uniform float uSpread;
uniform float uAlpha;
uniform float3 uColor;

half4 main(float2 fragCoord) {
    float2 center = 0.5 * (uRect.xy + uRect.zw);
    float2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    float2 q = abs(fragCoord - center) - (halfSize - float2(uRadius));
    float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - uRadius;
    if (d < -2.0 || d >= uSpread) {
        return half4(0.0);
    }
    if (d <= 0.0) {
        return half4(uColor * uAlpha, uAlpha);
    }
    float t = d / uSpread;
    float u = 1.0 - t;
    float falloff = (0.30 * exp(-9.0 * t) + 0.70 * exp(-3.4 * t)) * u * u;
    float a = uAlpha * falloff;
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

    val innerLeft = (left + cornerRadiusPx + 1f).coerceIn(drawLeft, drawRight)
    val innerRight = (right - cornerRadiusPx - 1f).coerceIn(innerLeft, drawRight)
    val innerTop = (top + cornerRadiusPx + 1f).coerceIn(drawTop, drawBottom)
    val innerBottom = (bottom - cornerRadiusPx - 1f).coerceIn(innerTop, drawBottom)
    if (innerLeft >= innerRight || innerTop >= innerBottom) {
        out[0] = drawLeft
        out[1] = drawTop
        out[2] = drawRight
        out[3] = drawBottom
        return 1
    }

    var count = 0
    if (drawLeft < innerLeft) {
        out[0] = drawLeft
        out[1] = drawTop
        out[2] = innerLeft
        out[3] = drawBottom
        count = 1
    }
    if (innerRight < drawRight) {
        val base = count * 4
        out[base] = innerRight
        out[base + 1] = drawTop
        out[base + 2] = drawRight
        out[base + 3] = drawBottom
        count++
    }
    if (innerLeft < innerRight && drawTop < innerTop) {
        val base = count * 4
        out[base] = innerLeft
        out[base + 1] = drawTop
        out[base + 2] = innerRight
        out[base + 3] = innerTop
        count++
    }
    if (innerLeft < innerRight && innerBottom < drawBottom) {
        val base = count * 4
        out[base] = innerLeft
        out[base + 1] = innerBottom
        out[base + 2] = innerRight
        out[base + 3] = drawBottom
        count++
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
    private val runtimeShader = RuntimeShader(HOME_CARD_SHADOW_AGSL).apply {
        val rF = ((shadowRgb shr 16) and 0xFF) / 255f
        val gF = ((shadowRgb shr 8) and 0xFF) / 255f
        val bF = (shadowRgb and 0xFF) / 255f
        setFloatUniform("uColor", rF, gF, bF)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = runtimeShader
    }
    private val stripRects = FloatArray(16)

    fun draw(
        nc: Canvas,
        bounds: ScratchCardBounds,
        viewportW: Float,
        viewportH: Float,
        alpha: Float,
    ) {
        val count = drawerHomeShadowDrawRects(bounds, viewportW, viewportH, stripRects)
        if (count == 0) return

        runtimeShader.setFloatUniform("uRect", bounds.left, bounds.top, bounds.right, bounds.bottom)
        runtimeShader.setFloatUniform("uRadius", bounds.cornerRadiusPx)
        runtimeShader.setFloatUniform("uSpread", bounds.spreadPx)
        runtimeShader.setFloatUniform("uAlpha", alpha)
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

/**
 * Draws a 2D analytical SDF drop shadow around the exposed edges and rounded corners of the scaled
 * home card. On API 33+, uses a single-pass AGSL RuntimeShader with screen-space IGN dithering to
 * eliminate 8-bit quantization banding; older APIs fall back to cached Linear/Radial gradients.
 */
internal fun Modifier.drawHomeCardShadow(
    progressState: State<Float>,
    panelWidthPx: Float,
    cornerMaxDp: Float,
    darkTheme: Boolean,
): Modifier = drawWithCache {
    val cornerMaxPx = cornerMaxDp.dp.toPx()
    val spreadBasePx = HOME_SHADOW_SPREAD_DP.toPx()
    val peakAlpha = if (darkTheme) DARK_PEAK_ALPHA else LIGHT_PEAK_ALPHA
    val shadowRgb = if (darkTheme) DARK_SHADOW_RGB else LIGHT_SHADOW_RGB
    val bounds = ScratchCardBounds()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val runtimeRenderer = HomeCardShadowRuntimeRenderer(shadowRgb)
        return@drawWithCache onDrawBehind {
            val progress = progressState.value
            if (progress <= 0f) return@onDrawBehind
            val alpha = peakAlpha * drawerHomeShadowStrength(progress)
            if (alpha <= 0f) return@onDrawBehind

            val w = size.width
            val h = size.height
            fillCardBounds(bounds, w, h, panelWidthPx, cornerMaxPx, spreadBasePx, progress)
            drawIntoCanvas { canvas ->
                runtimeRenderer.draw(canvas.nativeCanvas, bounds, w, h, alpha)
            }
        }
    }
    val (linearColors, linearStops) = buildLinearShadowStops(shadowRgb)
    val leftShader = LinearGradient(0f, 0f, -1f, 0f, linearColors, linearStops, Shader.TileMode.CLAMP)
    val topShader = LinearGradient(0f, 0f, 0f, -1f, linearColors, linearStops, Shader.TileMode.CLAMP)
    val bottomShader = LinearGradient(0f, 0f, 0f, 1f, linearColors, linearStops, Shader.TileMode.CLAMP)
    val radialShaders = Array(HOME_CORNER_STEPS + 1) { step ->
        val rUnscaled = cornerMaxPx * (step.toFloat() / HOME_CORNER_STEPS)
        val ratio = rUnscaled / (rUnscaled + spreadBasePx).coerceAtLeast(1f)
        val (rColors, rStops) = buildRadialShadowStops(ratio, linearColors)
        RadialGradient(0f, 0f, 1f, rColors, rStops, Shader.TileMode.CLAMP)
    }
    val matrix = Matrix()
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }
    onDrawBehind {
        val progress = progressState.value
        if (progress <= 0f) return@onDrawBehind
        val strength = drawerHomeShadowStrength(progress)
        val alphaByte = (peakAlpha * strength * 255f).roundToInt().coerceIn(0, 255)
        if (alphaByte <= 0) return@onDrawBehind

        val w = size.width
        val h = size.height
        fillCardBounds(bounds, w, h, panelWidthPx, cornerMaxPx, spreadBasePx, progress)
        val left = bounds.left
        val top = bounds.top
        val right = minOf(bounds.right, w)
        val bottom = bounds.bottom
        val r = bounds.cornerRadiusPx
        val spread = bounds.spreadPx
        val cxLeft = left + r
        val cyTop = top + r
        val cyBottom = bottom - r
        val step = drawerHomeCornerStep(progress)
        val cornerShader = radialShaders[step]
        val outerR = r + spread

        paint.alpha = alphaByte
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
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
}

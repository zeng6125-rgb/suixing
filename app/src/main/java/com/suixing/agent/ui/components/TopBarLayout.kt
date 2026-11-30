package com.suixing.agent.ui.components

import kotlin.math.max

internal const val MIUIX_TOP_BAR_ACTION_GLYPH_DP = 22
internal const val M3_TOP_BAR_ACTION_GLYPH_DP = 20
internal const val MIUIX_UNIFIED_BUTTON_CORNER_DP = 12

internal fun pageTopBarActionGlyphDp(useMiuix: Boolean): Int =
    if (useMiuix) MIUIX_TOP_BAR_ACTION_GLYPH_DP else M3_TOP_BAR_ACTION_GLYPH_DP

internal const val GLASS_OVERSCROLL_FLOAT_THRESHOLD_PX = -1f

internal fun isVerticalOverscrollFloated(verticalOverscrollOffsetPx: Float): Boolean =
    verticalOverscrollOffsetPx < GLASS_OVERSCROLL_FLOAT_THRESHOLD_PX

internal fun pageBackdropOverlayActive(useMiuixGlass: Boolean): Boolean = useMiuixGlass

internal fun pageBackdropScrolled(
    useMiuixGlass: Boolean,
    canScrollBackward: Boolean,
    verticalOverscrollOffsetPx: Float = 0f,
): Boolean = useMiuixGlass && (
    canScrollBackward || isVerticalOverscrollFloated(verticalOverscrollOffsetPx)
)

internal fun pageBackdropScrolled(
    useMiuixGlass: Boolean,
    canScrollBackward: Boolean,
    verticalOverscrolled: Boolean,
): Boolean = useMiuixGlass && (canScrollBackward || verticalOverscrolled)

internal data class MiuixTopBarVerticalMetrics(
    val centerY: Int,
    val subtitleY: Int,
    val barHeight: Int,
)

/**
 * Computes symmetric, clip-free vertical placement for [MiuixPageTopBar] so larger
 * font scales and spacious bar heights never clip interactive icons or subtitles.
 */
internal fun miuixTopBarVerticalMetrics(
    collapsedHeightPx: Int,
    desiredCenterY: Int,
    navHeight: Int,
    titleHeight: Int,
    actionsHeight: Int,
    subtitleHeight: Int,
    minEdgeInsetPx: Int,
    subtitleGapPx: Int,
    subtitleBottomInsetPx: Int,
): MiuixTopBarVerticalMetrics {
    val maxControlHalf = max(navHeight, max(titleHeight, actionsHeight)) / 2
    val centerY = max(desiredCenterY, maxControlHalf + minEdgeInsetPx)
    val baseHeight = max(collapsedHeightPx, centerY + maxControlHalf + minEdgeInsetPx)
    val subtitleY = centerY + titleHeight / 2 + subtitleGapPx
    val barHeight = if (subtitleHeight > 0) {
        max(baseHeight, subtitleY + subtitleHeight + subtitleBottomInsetPx)
    } else {
        baseHeight
    }
    return MiuixTopBarVerticalMetrics(
        centerY = centerY,
        subtitleY = subtitleY,
        barHeight = barHeight,
    )
}

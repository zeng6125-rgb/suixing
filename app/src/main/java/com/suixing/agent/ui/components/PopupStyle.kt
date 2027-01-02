package com.suixing.agent.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * 小浮层的**唯一**卡片样式。
 *
 * 用户的要求是「全部小浮层动画 + 卡片样式统一」。原来每个浮层各写一份 `shadow + clip +
 * background`：`MenuCard` 是 20dp 圆角，上下文圆环/会话统计却是 16dp —— 并排看就是两种质感。
 *
 * 收敛到一处之后，圆角、投影、底色只有这一个版本；想改样式只改这里。
 */
internal val PopupCardShape = RoundedCornerShape(20.dp)
internal const val PopupShadowElevationDp = 10
internal const val PopupShadowMarginDp = 24
internal val PopupAmbientShadowColor = Color.Transparent
internal val PopupSpotShadowColor = Color.Black.copy(alpha = 0.18f)

/** The chat title and automation capsule share the same native shadow. */
internal const val ChatTitleShadowElevationDp = 8
internal val ChatTitleShadowColor = Color.Black.copy(alpha = 0.12f)

/**
 * 投影：**轻**、**单层**（用户：「阴影我不需要很重的，全部改轻」「阴影不要有偏移」，
 * 后来又报「有分层」「刚出来被截一点」，0.8.553 上又报「没有阴影了」）。
 *
 * 机制（0.8.553 实测踩到的坑）：Android 的 **ambient 阴影还要再乘主题的
 * `ambientShadowAlpha`**，而该主题属性的默认值只有 **0.039**（AOSP：`core/res/res/values/
 * themes.xml:457` 指向 `core/res/res/values/dimens.xml:756` 的 0.039；spot 对应 0.19，
 * 见 dimens.xml:757）。所以只开 ambient 等于没有阴影 —— 哪怕给的是 18% 的黑。
 * 真正看得见的那层一直是 `spotColor`。反过来，ambient+spot 同时开着，
 * 两层模糊半径/偏移不同，叠在一起就是用户说的「分层」。
 *
 * 结论：**只留 spot 一层**。浓度与 elevation 沿用用户认可过的 18% / 10dp；
 * `ambientColor` 置透明，`clip = false` 让阴影画到节点边界之外（给 24dp 余量）。
 */
internal const val MIUIX_MENU_CONTAINER_VERTICAL_PADDING_DP = 8
internal const val MIUIX_MENU_ROW_MIN_HEIGHT_DP = 44

internal fun resolvedPopupCardCornerDp(useMiuix: Boolean, useGlass: Boolean): Dp =
    if (useMiuix && useGlass) 24.dp else 20.dp

internal fun resolvedMenuItemInnerHorizontalDp(totalHorizontal: Dp, pressInset: Dp): Dp =
    (totalHorizontal - pressInset).coerceAtLeast(0.dp)

@androidx.compose.runtime.Immutable
internal sealed interface GlassPopupAnchorMode {
    data object AutoSide : GlassPopupAnchorMode
    data class TriggerLeft(val nudge: Dp = 0.dp) : GlassPopupAnchorMode
    data object ScreenRight : GlassPopupAnchorMode
}

internal data class GlassDropdownAnchorSpec(
    val virtualAnchor: Rect,
    val openAbove: Boolean,
)

/**
 * Resolves a virtual anchor [Rect] whose horizontal center (`<= windowWidthPx / 2`) and vertical
 * bounds control MIUIX [GlassDropdownPopupContent]'s `arcFrame` direction and placement:
 * left-origin (`左下到右上`/`左上到右下`) vs right-origin (`右下到左上`/`右上到左下`).
 */
internal fun resolveGlassDropdownAnchor(
    trigger: Rect,
    windowWidthPx: Float,
    windowHeightPx: Float,
    safeTopPx: Float,
    usableBottomPx: Float,
    safeMarginPx: Float,
    gapPx: Float,
    estimatedMenuWidthPx: Float,
    nudgePx: Float,
    anchorMode: GlassPopupAnchorMode,
    preferAbove: Boolean,
    minAboveSpacePx: Float,
    minBelowSpacePx: Float,
    layoutDirection: LayoutDirection,
): GlassDropdownAnchorSpec {
    if (windowWidthPx <= 0f || windowHeightPx <= 0f || trigger.width <= 0f) {
        return GlassDropdownAnchorSpec(
            virtualAnchor = Rect(
                left = safeMarginPx,
                top = safeTopPx,
                right = (safeMarginPx + 1f).coerceAtMost(windowWidthPx.coerceAtLeast(safeMarginPx + 1f)),
                bottom = safeTopPx + 1f,
            ),
            openAbove = false,
        )
    }
    val safeLeft = safeMarginPx.coerceIn(0f, windowWidthPx)
    val safeRight = (windowWidthPx - safeMarginPx).coerceAtLeast(safeLeft + 2f)
    val windowCenterX = windowWidthPx * 0.5f
    val estWidth = estimatedMenuWidthPx.coerceIn(1f, (safeRight - safeLeft).coerceAtLeast(1f))
    val effectiveBottom = usableBottomPx.coerceAtLeast(safeTopPx + 2f)

    val spaceAbove = ((trigger.top - gapPx) - safeTopPx).coerceAtLeast(0f)
    val spaceBelow = (effectiveBottom - (trigger.bottom + gapPx)).coerceAtLeast(0f)
    val openAbove = if (preferAbove) {
        spaceAbove >= minAboveSpacePx || spaceAbove >= spaceBelow
    } else {
        spaceBelow < minBelowSpacePx && spaceAbove > spaceBelow
    }

    val vTop: Float
    val vBottom: Float
    if (openAbove) {
        vBottom = (trigger.top - gapPx).coerceIn(safeTopPx + 1f, effectiveBottom)
        vTop = (vBottom - 1f).coerceAtLeast(safeTopPx)
    } else {
        vTop = (trigger.bottom + gapPx).coerceIn(safeTopPx, (effectiveBottom - 1f).coerceAtLeast(safeTopPx))
        vBottom = (vTop + 1f).coerceAtMost(effectiveBottom.coerceAtLeast(vTop + 1f))
    }

    val leftPoint: Pair<Float, Float> = run {
        val rawLeft = when (anchorMode) {
            is GlassPopupAnchorMode.TriggerLeft -> trigger.left - nudgePx
            GlassPopupAnchorMode.AutoSide -> trigger.left
            GlassPopupAnchorMode.ScreenRight -> safeLeft
        }
        val maxLeft = (safeRight - estWidth).coerceAtLeast(safeLeft)
        val clamped = rawLeft.coerceIn(safeLeft, maxLeft)
            .coerceAtMost((windowCenterX - 2f).coerceAtLeast(safeLeft))
        clamped to (clamped + 1f).coerceAtMost(windowCenterX - 0.5f)
    }
    val rightPoint: Pair<Float, Float> = run {
        val rawRight = when (anchorMode) {
            GlassPopupAnchorMode.ScreenRight -> safeRight
            is GlassPopupAnchorMode.TriggerLeft -> {
                ((trigger.left - nudgePx) + estWidth).coerceIn(
                    (safeLeft + estWidth).coerceAtMost(safeRight),
                    safeRight,
                )
            }
            GlassPopupAnchorMode.AutoSide -> trigger.right.coerceIn(safeLeft + 2f, safeRight)
        }
        val targetRight = rawRight.coerceAtLeast((windowCenterX + 3f).coerceAtMost(safeRight))
        val targetLeft = (targetRight - 1f).coerceAtLeast(windowCenterX + 1.5f)
        targetLeft to targetRight
    }

    val (vLeft, vRight) = when (anchorMode) {
        GlassPopupAnchorMode.ScreenRight -> rightPoint
        is GlassPopupAnchorMode.TriggerLeft -> {
            val rawLeft = trigger.left - nudgePx
            if (rawLeft <= windowCenterX) leftPoint else rightPoint
        }
        GlassPopupAnchorMode.AutoSide -> {
            val triggerCenterX = (trigger.left + trigger.right) * 0.5f
            val spanWidth = (safeRight - safeLeft).coerceAtLeast(1f)
            val isWideSelector = estWidth >= spanWidth * 0.6f && trigger.left <= safeLeft + spanWidth * 0.2f
            val physicalLeft = isWideSelector || triggerCenterX <= windowCenterX
            if (layoutDirection == LayoutDirection.Ltr) {
                if (physicalLeft) leftPoint else rightPoint
            } else {
                if (isWideSelector || triggerCenterX < windowCenterX) leftPoint else rightPoint
            }
        }
    }

    return GlassDropdownAnchorSpec(
        virtualAnchor = Rect(left = vLeft, top = vTop, right = vRight, bottom = vBottom),
        openAbove = openAbove,
    )
}

/** Height inside the padded MIUIX host after window insets and both popup margins. */
internal fun glassPopupAvailableHeightPx(
    windowHeightPx: Int,
    safeTopPx: Int,
    safeBottomPx: Int,
    bottomClearancePx: Int,
    safeMarginPx: Int,
): Int = (windowHeightPx - safeTopPx - maxOf(safeBottomPx, bottomClearancePx) - 2 * safeMarginPx)
    .coerceAtLeast(0)

internal fun resolveGlassCardScrimOpen(
    useMiuix: Boolean,
    useGlass: Boolean,
    sheetOpen: Boolean,
    menuOpen: Boolean,
    approvalOpen: Boolean,
): Boolean = (!useGlass && sheetOpen) || (!useMiuix && (menuOpen || approvalOpen))

internal fun Modifier.popupCardSurface(
    color: Color,
    /**
     * 卡片描边，默认无。**纯白背景上的浮层需要它**：`BrandLight` 里 `background` 与
     * `surface` 都是 `0xFFFFFFFF`，只靠底色和一圈很淡的阴影根本分不出边界
     * （用户：「边缘看不太清」）。描边是设计系统里最可靠的边界手段，也与下拉按钮自己
     * 那条 `outlineVariant` 描边同款。
     */
    borderColor: Color = Color.Transparent,
    shape: Shape = PopupCardShape,
): Modifier = this
    .shadow(
        elevation = PopupShadowElevationDp.dp,
        shape = shape,
        clip = false,
        ambientColor = PopupAmbientShadowColor,
        spotColor = PopupSpotShadowColor,
    )
    .clip(shape)
    .background(color)
    .then(
        if (borderColor == Color.Transparent) Modifier
        else Modifier.border(1.dp, borderColor, shape),
    )

/** How long a popup card's exit animation runs before the popup is taken down. */
internal const val MENU_EXIT_MS = 140L

/** Menus leave faster than they enter; the outer touch shield outlives this exit. */
internal const val POPUP_ANIM_MS = 110

internal val PopupShadowMargin = PopupShadowMarginDp.dp
internal val PopupContentInset = 16.dp
internal val PopupIconModifier = Modifier.size(18.dp)
internal val PopupIconGap = Modifier.width(10.dp)

/** Default content padding for detail and slider popup cards. */
internal val PopupCardPadding = androidx.compose.foundation.layout.PaddingValues(
    horizontal = PopupContentInset,
    vertical = 14.dp,
)

/** Tighter vertical content padding for small floating list-item popups. */
internal val PopupListPadding = androidx.compose.foundation.layout.PaddingValues(
    horizontal = PopupContentInset,
    vertical = 6.dp,
)

internal val PopupListIconOffset = Modifier.offset(x = (-4).dp)

/** Read animation frames in the layer, keeping content measurement and popup anchors stable. */
internal fun Modifier.popupMotion(state: PopupMotionState, origin: () -> TransformOrigin = { TransformOrigin.Center }): Modifier =
    graphicsLayer {
        val p = state.progress.value
        // Group opacity composites the card **and its shadow** into one offscreen buffer sized to
        // this node, so the caller must hand this modifier a node that already reserves the
        // shadow margin (MenuCard's [PopupShadowMargin] box). Outsizes cannot rescue a card-sized
        // layer: the shadow is drawn by the node's own shadow modifier, inside this buffer.
        // ModulateAlpha is not an option either — it would show the shadow through the card.
        clip = false
        val rawAlpha = state.opacity.value
        // Above HWUI's NON_ZERO_ALPHA cull threshold (0.001f) yet < 1 LSB (0.002 * 255 = 0.51) so
        // RenderThread pre-rasterizes glyphs, spot shadow, and the group-opacity layer on Frame 2
        // instead of stalling the first visible frame of the 90–100ms enter curve.
        alpha = if (rawAlpha == 0f && state.prewarming) 0.002f else rawAlpha
        scaleX = 0.96f + 0.04f * p
        scaleY = scaleX
        transformOrigin = origin()
        // Grow out of the triggering control: a menu opening upward starts lower, one opening
        // downward starts higher, so the card reads as coming from the button that summoned it.
        translationY = (1f - p) * 6.dp.toPx() * (transformOrigin.pivotFractionY * 2f - 1f)
    }

package com.suixing.agent.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.suixing.agent.R
import kotlin.math.roundToInt

/**
 * The app's one popup card: rounded, shadowed, and animated in and out.
 *
 * Every menu on this screen wears it — the 生成设置 sheet and the 「+」 attachment menu — so
 * they read as one control instead of as two unrelated leftovers. The caller keeps passing
 * [visible]; this keeps the popup composed until the exit animation has played, because a
 * popup taken down the moment it is dismissed has no time to animate out.
 */
private val MenuPopupHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val MenuScrimFillModifier = Modifier.fillMaxSize()
private val MenuScrimPopupProperties = PopupProperties(focusable = false)
private val MenuNoOpClick = {}
private val MenuItemRowBaseModifier = Modifier.fillMaxWidth().heightIn(min = ActionMenuStyle.RowHeight)
private val MenuItemRowEndPadding = Modifier.padding(vertical = 9.dp, horizontal = 4.dp)
private val MenuItemIconBaseModifier = Modifier.size(18.dp)
private val MenuItemCheckIconModifier = Modifier.size(16.dp)
private val MenuItemGapModifier = Modifier.width(10.dp)
private val LevelSliderTrackModifier = Modifier
    .fillMaxWidth()
    .height(32.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val LevelSliderGlideSpring = spring<Float>(dampingRatio = 0.9f, stiffness = 900f)

@Composable
internal fun MenuCard(
    visible: Boolean,
    onDismiss: () -> Unit,
    alignment: Alignment,
    offset: IntOffset,
    modifier: Modifier = Modifier,
    /**
     * Whether the popup's own window takes focus.
     *
     * False by default, and every caller in this file passes it explicitly. That default is the
     * lesson of the 「点圆环把输入法关了」 report: a focusable popup window takes the keyboard away
     * from the field, the shell then drops the whole composer by the keyboard's height, and a card
     * anchored 8dp above a button of that row is left floating a keyboard above it — the card the
     * user photographed as 偏上. Only a card whose own subject *is* the keyboard (a field inside
     * it) should ask for `true`; everything hanging off this screen's bars is focus-less, which
     * means it can see neither a tap outside itself nor BACK, so both live with the caller: see the
     * scrim and BackHandler in [Composer], the ring's card, and the metric card's call site.
     */
    focusable: Boolean = false,
    /** 需要显式定位时传它（与 alignment + offset 二选一）。 */
    popupPositionProvider: androidx.compose.ui.window.PopupPositionProvider? = null,
    /** 是否自带"点外面即关闭"的遮罩（默认带：focus-less 窗口自己看不到外部点击）。 */
    scrim: Boolean = true,
    /** 卡片底色；默认与其它浮层一致（Miuix 模式下走 surfaceContainer）。 */
    containerColor: androidx.compose.ui.graphics.Color =
        if (com.suixing.agent.ui.theme.LocalUseMiuix.current) MaterialTheme.colorScheme.surfaceContainer
        else MaterialTheme.colorScheme.surface,
    /**
     * 卡片描边；默认无（保持既有浮层外观）。
     *
     * 纯白页面上浮上来的卡片需要它才能看清边界 —— 见 [popupCardSurface] 的说明。
     */
    borderColor: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Transparent,
    /**
     * 为阴影预留的窗口余量（每边）。默认 [PopupShadowMargin]（24dp）。
     *
     * **下拉菜单要按可用空间收**：卡片宽度等于锚点宽度时（模型页那两个下拉就是满宽），
     * 卡片 + 两侧余量会超出屏幕 —— Popup 窗口放不下就会被测量压扁，卡片实际宽度比按钮
     * 窄一圈（用户看到的就是「宽度没有对应上下拉按钮宽度」）。调用方按
     * `min(默认, (屏幕宽 − 锚点宽) / 2)` 传进来即可，卡片的**布局宽度**始终是它自己的宽度。
     */
    shadowMargin: Dp = PopupShadowMargin,
    /**
     * 卡片内容的内边距。默认是「浮层卡片」那档（18/14）。
     *
     * 菜单使用原内容留白；满宽涟漪仍由外层独立绘制。
     */
    contentPadding: androidx.compose.foundation.layout.PaddingValues = PopupCardPadding,
    /** Small action menus settle promptly; informational cards retain their existing motion. */
    compactMotion: Boolean = false,
    glassMinWidth: Dp = 200.dp,
    glassMaxWidth: Dp = Dp.Unspecified,
    glassMaxHeight: Dp = Dp.Unspecified,
    glassPreferAbove: Boolean = false,
    glassAnchorMode: GlassPopupAnchorMode = GlassPopupAnchorMode.AutoSide,
    glassAnchorProvider: (() -> androidx.compose.ui.layout.LayoutCoordinates?)? = null,
    glassRemeasureKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (com.suixing.agent.ui.theme.LocalMiuixGlass.current) {
        MiuixGlassStatusPopup(
            visible = visible,
            onDismissRequest = onDismiss,
            minWidth = glassMinWidth,
            maxWidth = glassMaxWidth,
            maxHeight = glassMaxHeight,
            contentPadding = contentPadding,
            preferAbove = glassPreferAbove,
            anchorMode = glassAnchorMode,
            anchorProvider = glassAnchorProvider,
            remeasureKey = glassRemeasureKey,
            content = content,
        )
        return
    }
    val motion = rememberMountedPopupMotion(visible, compactMotion) ?: return
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val onDismissCallback = remember { { latestOnDismiss() } }
    // **原点用 FloatArray，不用 State**（issue #56 R29）：它是在
    // `ShadowPopupPositionProvider.calculatePosition`（布局/定位阶段）里算出来的，
    // 写进 `mutableStateOf` 就是跨阶段回写 —— 键盘升降、内容变高都会触发一轮重组。
    // 与 `TopBar.kt` 修掉的那处同类问题同解：存进普通数组，绘制期读。
    val originXY = remember { FloatArray(2).also { it[0] = 0.5f; it[1] = 1f } }
    val originReader = remember(originXY) { { TransformOrigin(originXY[0], originXY[1]) } }
    val shadowMarginDp = shadowMargin
    val shadowMarginPx = with(LocalDensity.current) { shadowMarginDp.roundToPx() }
    val shadowProvider = remember(popupPositionProvider, alignment, offset, shadowMarginPx) {
        ShadowPopupPositionProvider(shadowMarginPx, popupPositionProvider, alignment, offset) { o ->
            originXY[0] = o.pivotFractionX
            originXY[1] = o.pivotFractionY
        }
    }
    val cardPopupProperties = remember(focusable) {
        PopupProperties(focusable = focusable, clippingEnabled = false)
    }
    // **自带遮罩**：focus-less 的 Popup 窗口看不到外部点击与 BACK，没有这层就"点哪都关不掉"。
    // focusable=true 时系统 Popup 自身已能接收外部点击并回调 onDismissRequest，不再多建第二个窗口。
    // 放在卡片 Popup 之前组合 —— 窗口按组合顺序叠，先组合的在下面。
    if (visible && scrim && !focusable) {
        Popup(properties = MenuScrimPopupProperties) {
            Box(
                MenuScrimFillModifier.pointerInput(Unit) {
                    detectTapGestures { latestOnDismiss() }
                },
            )
        }
    }
    val columnPaddingModifier = remember(contentPadding) { Modifier.padding(contentPadding) }
    val outerInteraction = remember { MutableInteractionSource() }
    val innerInteraction = remember { MutableInteractionSource() }
    val outerBoxModifier = remember(motion, originReader, outerInteraction, onDismissCallback, shadowMarginDp) {
        MenuPopupHighFrameRateModifier
            .popupMotion(motion, originReader)
            // **点阴影余量也要能关闭**（用户：「点到阴影区域好像关不了浮层」）。
            //
            // 卡片窗口是「卡片 + 一圈 PopupShadowMargin（24dp）」，那一圈给阴影留空间、
            // 属于**这个窗口**。而窗口内的触摸不会穿透到下面那层遮罩 ⇒ 余量是一圈死区：
            // 点在卡片边上 24dp 以内什么都不会发生。0.8.554 之前窗口等于卡片本身，所以
            // 那时没有这个问题 —— 是给阴影扩窗口时引入的。
            //
            // `clickable` 必须写在 `padding` **之前**：写在后面只覆盖内容区，正好漏掉余量。
            // 卡片本身（下面的 Column）有自己的 clickable，子节点先消费 ⇒ 点卡片不会误关。
            .clickable(
                interactionSource = outerInteraction,
                indication = null,
                onClick = onDismissCallback,
            )
            .padding(shadowMarginDp)
    }
    val cardBody: @Composable () -> Unit = {
        // The motion layer owns the shadow margin, not just the card: group opacity composites
        // into a buffer sized to this node, and a card-sized buffer sliced the shadow off for
        // the first frames of every fade.
        Box(outerBoxModifier) {
        val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
        val useGlass = com.suixing.agent.ui.theme.LocalMiuixGlass.current
        val cornerScale = com.suixing.agent.ui.theme.LocalMiuixCornerScale.current
        val cardShape = remember(useMiuix, useGlass, cornerScale) {
            if (useMiuix) {
                RoundedCornerShape(
                    com.suixing.agent.ui.theme.miuixScaledCorner(
                        resolvedPopupCardCornerDp(useMiuix = true, useGlass = useGlass),
                        cornerScale,
                    ),
                )
            } else {
                PopupCardShape
            }
        }
        val resolvedBorder = if (useMiuix && useGlass && borderColor == Color.Transparent) {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        } else {
            borderColor
        }
        val surfaceBoxModifier = remember(modifier, containerColor, resolvedBorder, cardShape, innerInteraction) {
            modifier
                .popupCardSurface(containerColor, resolvedBorder, cardShape)
                .clickable(
                    interactionSource = innerInteraction,
                    indication = null,
                    onClick = MenuNoOpClick,
                )
        }
        Box(
            modifier = surfaceBoxModifier,
            propagateMinConstraints = true,
        ) {
            MenuRippleHost {
                Column(columnPaddingModifier, content = content)
            }
        }
        }
    }
    Popup(
        popupPositionProvider = shadowProvider,
        onDismissRequest = onDismissCallback,
        properties = cardPopupProperties,
        content = cardBody,
    )
}

/** Closed lazy rows retain only the lifetime flag, not animation objects or an idle effect. */
@Composable
internal fun rememberMountedPopupMotion(visible: Boolean, compactMotion: Boolean): PopupMotionState? {
    var keepMounted by remember { mutableStateOf(visible) }
    if (!visible && !keepMounted) return null
    val motion = remember(compactMotion) { PopupMotionState(compactMotion) }
    LaunchedEffect(visible, motion) {
        if (visible) {
            keepMounted = true
            // A cold popup needs Frame 1 for WindowManager.addView and Frame 2 for its first
            // ViewRootImpl subcomposition/measure + sub-LSB GPU upload. Waiting two vsyncs keeps
            // those cold spikes out of the 90-100ms enter curve; reversing an active exit skips it.
            if (motion.opacity.value == 0f) {
                try {
                    androidx.compose.runtime.withFrameNanos { }
                    motion.prewarming = true
                    androidx.compose.runtime.withFrameNanos { }
                } finally {
                    motion.prewarming = false
                }
            }
            motion.show()
        } else if (keepMounted) {
            motion.prewarming = false
            motion.hide()
            keepMounted = false
        }
    }
    return motion
}

/** One row of a popup menu: icon, label, and the whole row as the target. */
@Composable
internal fun MenuItemRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    /** Ticked on the right when this row is the one in force; the caller says which. */
    selected: Boolean = false,
    iconModifier: Modifier = Modifier,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixMenuItemRow(
            icon = icon,
            label = label,
            onClick = onClick,
            selected = selected,
            iconModifier = iconModifier,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = MenuItemRowBaseModifier
            .semantics { this.selected = selected }
            .menuRippleClickable(onClick = onClick)
            .then(MenuItemRowEndPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = MenuItemIconBaseModifier.then(iconModifier),
        )
        Spacer(MenuItemGapModifier)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Spacer(MenuItemGapModifier)
            Icon(
                imageVector = suixingIcon(R.drawable.ic_check),
                contentDescription = null,
                tint = scheme.primary,
                modifier = MenuItemCheckIconModifier,
            )
        }
    }
}

/**
 * The thinking-strength slider: a solid track with a round handle, drawn here
 * rather than taken from Material.
 *
 * The stock slider's hairline rail and its flanking icons were the look the user called
 * old-fashioned; this one carries the app's own colours and nothing else. The value is a
 * level index, so a drag snaps to the nearest step as it goes.
 */
internal fun levelSliderStepCount(levels: Int): Int = (levels - 2).coerceAtLeast(0)

internal fun levelSliderIndexFromValue(value: Float, levels: Int): Int {
    val last = (levels - 1).coerceAtLeast(1)
    return value.roundToInt().coerceIn(0, last)
}

@Composable
internal fun LevelSlider(levelIndex: Int, levels: Int, onChange: (Int) -> Unit) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixLevelSlider(
            levelIndex = levelIndex,
            levels = levels,
            onChange = onChange,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    val last = (levels - 1).coerceAtLeast(1)
    val targetFraction = (levelIndex.toFloat() / last).coerceIn(0f, 1f)
    val animatedFraction = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = LevelSliderGlideSpring,
        label = "levelSliderFraction",
    )
    // **手势闭包里的等级必须是"最新值"**（用户实测：从 max 滑到别的档之后滑不回 max，
    // 得重开弹窗）。原因：`pointerInput(levels)` 只在 `levels` 变时重启，它捕获的 `pick`
    // 一直持有**打开弹窗那一刻**的 `levelIndex` —— 于是「滑回原档」时 `index == 旧值`，
    // 被当成"没变"而不派发，滑不回去。
    //
    // 不能改成 `pointerInput(levels, levelIndex)`：等级一变指针输入就重启，**正在进行的拖动
    // 会被取消**，滑一下就断。所以用 `rememberUpdatedState` 取最新值，键仍然是 `levels`。
    val currentLevel by rememberUpdatedState(levelIndex)
    val currentOnChange by rememberUpdatedState(onChange)
    val pick = remember(last) {
        { x: Float, width: Int ->
            if (width > 0) {
                val index = (x / width * last).roundToInt().coerceIn(0, last)
                if (index != currentLevel) currentOnChange(index)
            }
        }
    }
    Box(
        modifier = LevelSliderTrackModifier
            .pointerInput(levels) { detectTapGestures { spot -> pick(spot.x, size.width) } }
            .pointerInput(levels) {
                detectHorizontalDragGestures { change, _ -> pick(change.position.x, size.width) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Spacer(
            LevelSliderTrackModifier.drawWithCache {
                val trackHeight = 8.dp.toPx()
                val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
                val top = (size.height - trackHeight) / 2f
                val trackSize = Size(size.width, trackHeight)
                val handle = 11.dp.toPx()
                val innerHandle = handle - 2.dp.toPx()
                val maxCentreX = (size.width - handle).coerceAtLeast(handle)
                val cy = size.height / 2f
                onDrawBehind {
                    val fraction = animatedFraction.value.coerceIn(0f, 1f)
                    drawRoundRect(
                        color = scheme.surfaceVariant,
                        topLeft = Offset(0f, top),
                        size = trackSize,
                        cornerRadius = radius,
                    )
                    val filled = (size.width * fraction).coerceAtLeast(trackHeight)
                    drawRoundRect(
                        color = scheme.primary,
                        topLeft = Offset(0f, top),
                        size = Size(filled, trackHeight),
                        cornerRadius = radius,
                    )
                    val centre = Offset(
                        x = (size.width * fraction).coerceIn(handle, maxCentreX),
                        y = cy,
                    )
                    // A surface ring inside the handle, so it stays visible where it overlaps the
                    // filled part of the rail.
                    drawCircle(color = scheme.surface, radius = handle, center = centre)
                    drawCircle(color = scheme.primary, radius = innerHandle, center = centre)
                }
            },
        )
    }
}

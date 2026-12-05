package com.suixing.agent.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.indication
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ripple
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.util.lerp as fLerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import com.suixing.agent.R
import kotlin.math.roundToInt
/**
 * 全站唯一的「列表行」：左边标题（可带前置图标、可带副标题），右边控件。
 * 设置页、关于页、文件页的行都从这里出——曾经每页各写一遍，行高、内边距、
 * 副标题字号各不相同。
 *
 * 标准（改这里就是改全站）：
 *  - 纵向 **12dp**：两行行盒 43dp + 24dp = 67dp；单行 25dp + 24dp = 49dp，仍在 48dp 触控下限之上。
 *  - 标题 `bodyLarge`、副标题 `bodySmall`、控件前 12dp。
 *  - **横向留白默认不加**（[contentPadding] 默认 0）：卡内的行由 SuixingCard 的 16dp 给，
 *    页面级的行由调用方用 [modifier] 传 16dp。默认值给 16 会让卡里的行变成 32dp 缩进。
 *    卡片里的可点行要**铺满卡片**（涟漪才碰得到卡片边缘）：由容器（如 [SettingsGroup]、关于页
 *    的链接卡）把 16dp 从自己的内边距挪进 [contentPadding]，并把 [shape] 换成与卡片同形。
 */
private val ZeroRowPadding = PaddingValues(0.dp)
private val RowChevronIconModifier = Modifier.size(18.dp)
private val SegmentedPillFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SwitchTouchMinModifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
private val SwitchTrackSizeModifier = Modifier
    .size(width = 46.dp, height = 28.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val SwitchThumbHaloSizeModifier = Modifier.size(20.dp)

@Composable
fun SettingRow(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    control: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    titleMaxLines: Int = Int.MAX_VALUE,
    /** 行自己的可见形状：涟漪的圆角跟着它走。卡内的行由调用方传卡片形状。 */
    shape: Shape = MaterialTheme.shapes.small,
    /** 内容内边距，落在**点击区之内** ⇒ 涟漪照样铺满整行（横向），内容仍缩进。 */
    contentPadding: PaddingValues = ZeroRowPadding,
    verticalPadding: Dp = SettingsStyle.rowPadding,
    interactiveControl: Boolean = false,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixSettingRow(
            title = title,
            subtitle = subtitle,
            leading = leading,
            control = control,
            onClick = onClick,
            modifier = modifier,
            titleMaxLines = titleMaxLines,
            contentPadding = contentPadding,
            verticalPadding = verticalPadding,
        )
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick == null) {
                    Modifier
                } else {
                    // 行自带圆角点击区：水波纹跟着圆角走，而不是溢成一个方角。
                    // 走共享修饰符：clip → clickable → 上面的 padding，涟漪就等于整行（含 12dp 行高
                    // 内边距），不再只盖住文字那一块。[contentPadding] 在它**之后**，所以横向留白
                    // 也算在点击区里 —— 这正是「涟漪铺满卡片」的关键。
                    Modifier.suixingClickable(shape, role = Role.Button, onClick = onClick)
                        .then(
                            if (interactiveControl) {
                                Modifier.semantics { text = AnnotatedString(title) }
                            } else {
                                Modifier.clearAndSetSemantics {
                                    contentDescription = title
                                    if (!subtitle.isNullOrBlank()) stateDescription = subtitle
                                }
                            },
                        )
                },
            )
            .padding(contentPadding)
            .padding(vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(SettingsStyle.ControlGap))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = SettingsStyle.rowTitle,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = subtitle,
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (control != null) {
            Spacer(Modifier.width(SettingsStyle.ControlGap))
            control()
        }
    }
}

/** 行的「后面还有一页」标记：一个 18dp 的 chevron、一种颜色，全站只有这一份。 */
@Composable
fun RowChevron() {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixRowChevron()
        return
    }
    Icon(
        painter = suixingIconPainter(R.drawable.ic_chevron_right),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = RowChevronIconModifier,
    )
}


/** Confirm the tap before starting Material's ripple; a drag never starts one. */
private data class TapRipple(private val delegate: IndicationNodeFactory) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        TapRippleNode(interactionSource, delegate)
}

private class TapRippleNode(
    private val source: InteractionSource,
    factory: IndicationNodeFactory,
) : DelegatingNode() {
    private val taps = MutableInteractionSource()
    private val presses = PressFeedback<PressInteraction.Press>()

    init { delegate(factory.create(taps)) }

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collect { event ->
                when (event) {
                    is PressInteraction.Press -> presses.press(event)
                    is PressInteraction.Release -> if (presses.release(event.press)) {
                        // Material owns expansion and fade-out even for Press + Release
                        // in the same frame. Never clear its drawing on pointer-up.
                        taps.emit(event.press)
                        taps.emit(event)
                    }
                    is PressInteraction.Cancel -> presses.cancel(event.press)
                    else -> taps.emit(event)
                }
            }
        }
    }

    override fun onReset() { presses.clear() }
    override fun onDetach() { presses.clear() }
}
private val SwitchSettleSpec = spring<Float>(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow)
private val SegmentLabelColorTween = androidx.compose.animation.core.tween<Color>(140)

/** Logical segment position under a pointer; centered on each equal-width option. */
internal fun segmentPositionAt(x: Float, width: Float, count: Int, rtl: Boolean): Float? {
    if (count <= 0 || width <= 0f || !width.isFinite() || !x.isFinite()) return null
    val physical = (x / width * count - 0.5f).coerceIn(0f, (count - 1).toFloat())
    return if (rtl) count - 1f - physical else physical
}

/** Library selection/ripple primitives, with group-level drag-to-select. */
@Composable
fun SegmentedPill(
    options: List<String>,
    /** −1 表示「一项都没选中」。权限档次始终传入当前显示档的下标。 */
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    role: Role = Role.RadioButton,
    /** 这一格是否可用；不可用的只置灰，仍可点（能力页的「未开启档位」就是这种）。 */
    optionEnabled: (Int) -> Boolean = { true },
    /** 点了已经选中的那一格。不传则保持当前选择。 */
    onReselect: (() -> Unit)? = null,
    /**
     * 槽的深浅（0..1，按 onSurface 与页面底色混合）。
     * 默认 0.08 是全站口径；**能力页「执行档次」单独调深一点**——那块四格常带置灰，
     * 0.08 下边界看不清（用户要求只在这一页加深，不要带着全站一起变）。
     */
    trackTint: Float = 0.08f,
) {
    val colors = MaterialTheme.colorScheme
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val useGlass = com.suixing.agent.ui.theme.LocalMiuixGlass.current
    val isDark = com.suixing.agent.ui.theme.LocalDarkTheme.current
    val cornerScale = com.suixing.agent.ui.theme.LocalMiuixCornerScale.current
    val fallbackShape = MaterialTheme.shapes.small
    val outerCornerDp = when {
        useGlass -> 21.dp
        useMiuix -> com.suixing.agent.ui.theme.miuixScaledCorner(12.dp, cornerScale)
        else -> 0.dp
    }
    val innerCornerDp = if (useMiuix) (outerCornerDp - 3.dp).coerceAtLeast(4.dp) else 0.dp
    val shape = remember(useMiuix, useGlass, outerCornerDp, fallbackShape) {
        if (useMiuix) androidx.compose.foundation.shape.RoundedCornerShape(outerCornerDp) else fallbackShape
    }
    val thumbShape = remember(useMiuix, useGlass, innerCornerDp, fallbackShape) {
        if (useMiuix) androidx.compose.foundation.shape.RoundedCornerShape(innerCornerDp) else fallbackShape
    }
    val trackColor = if (useMiuix) {
        if (isDark) {
            lerp(colors.surfaceContainer, androidx.compose.ui.graphics.Color.White, (trackTint * 0.75f).coerceAtLeast(0.07f))
        } else {
            lerp(colors.surfaceContainerHigh, androidx.compose.ui.graphics.Color.Black, trackTint.coerceAtLeast(0.06f))
        }
    } else {
        lerp(colors.surface, colors.onSurface, trackTint)
    }
    val pillColor = if (useMiuix) {
        if (isDark) lerp(colors.surfaceContainerHighest, androidx.compose.ui.graphics.Color.White, 0.12f)
        else lerp(colors.surfaceContainerLowest, androidx.compose.ui.graphics.Color.White, 0.85f)
    } else {
        colors.surface
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val selectNow by rememberUpdatedState(onSelect)
    val miuixFactory = LocalIndication.current as? IndicationNodeFactory
    val rippleIndication = remember(useMiuix, miuixFactory, colors.onSurface) {
        TapRipple(if (useMiuix && miuixFactory != null) miuixFactory else ripple(color = colors.onSurface))
    }
    var dragPosition by remember(options, selectedIndex, rtl) { mutableStateOf<Float?>(null) }
    // 每一格自己的交互源与「当前按下」事件：拖动开始时要把按下取消掉，
    // 否则只有横向拖动、手指没离开的这一格，照样会画一圈点击涟漪（用户报的现象）。
    val interactions = remember(options.size) { List(options.size) { MutableInteractionSource() } }
    val presses = remember(options.size) { arrayOfNulls<androidx.compose.foundation.interaction.PressInteraction.Press>(options.size) }
    // **高亮块改走 Animatable + 绘制期读**（任务4 #5）：原来 animateFloatAsState 的 target
    // 在组合域读 dragPosition ⇒ 拖动每一帧都重组整个控件（含全部 label）。现在：
    //  · 拖动中 graphicsLayer 直接读 dragPosition（绘制期，零重组）；
    //  · 「当前格」用 derivedStateOf —— 只在**跨格**那一帧重组 label；
    //  · 选中变化（点选/外部）→ spring 到位（与开关同一条弹簧参数，手感统一不变）；
    //  · 松手 → highlight 先 snap 到松手位置，dragPosition 才置空（避免 1 帧回跳）。
    val scope = rememberCoroutineScope()
    val highlight = remember(options.size) {
        Animatable(selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0)).toFloat())
    }
    LaunchedEffect(selectedIndex, options.size) {
        if (dragPosition == null) {
            highlight.animateTo(
                selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0)).toFloat(),
                SwitchSettleSpec,
            )
        }
    }
    val visibleIndexState = remember(options, selectedIndex) {
        derivedStateOf { dragPosition?.roundToInt() ?: selectedIndex }
    }
    // `selectedIndex` is a non-State capture. Keep it as a remember key so a transition
    // from "nothing selected" (-1) to a selected option can reveal the highlight immediately;
    // without the key this derived state keeps the first composition's value forever whenever
    // `dragPosition` is null.
    val showHighlight by remember(selectedIndex) {
        derivedStateOf { dragPosition != null || selectedIndex >= 0 }
    }
    Box(
        modifier.fillMaxWidth().selectableGroup()
            .pointerInput(options, selectedIndex, rtl) {
                try {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            // 拖动先取消所有格的按住态：涟漪随 Cancel 立即消失，
                            // 之后由拖动高亮接替反馈。
                            presses.forEachIndexed { index, press ->
                                if (press != null) {
                                    interactions[index].tryEmit(
                                        androidx.compose.foundation.interaction.PressInteraction.Cancel(press),
                                    )
                                    presses[index] = null
                                }
                            }
                            dragPosition = segmentPositionAt(offset.x, size.width.toFloat(), options.size, rtl)
                        },
                        onDragCancel = {
                            scope.launch {
                                dragPosition?.let { highlight.snapTo(it) }
                                dragPosition = null
                                highlight.animateTo(
                                    selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0)).toFloat(),
                                    SwitchSettleSpec,
                                )
                            }
                        },
                        onDragEnd = {
                            scope.launch {
                                val index = dragPosition
                                // 先 snap 到松手位置再清 dragPosition：graphicsLayer 在两态
                                // 之间读的是同一个值，不闪 1 帧旧位置。
                                index?.let { highlight.snapTo(it) }
                                dragPosition = null
                                if (index != null && index.roundToInt() != selectedIndex) {
                                    selectNow(index.roundToInt())
                                } else {
                                    // Returning to the same option does not change the effect key.
                                    // Finish the remaining travel instead of leaving it between cells.
                                    highlight.animateTo(
                                        selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0)).toFloat(),
                                        SwitchSettleSpec,
                                    )
                                }
                            }
                        },
                    ) { change, _ ->
                        change.consume()
                        dragPosition = segmentPositionAt(change.position.x, size.width.toFloat(), options.size, rtl)
                    }
                } finally {
                    dragPosition = null
                }
            },
    ) {
        // M3 uses a 40dp visible track inside a 48dp touch target; MIUIX aligns to 42dp TabRowDefaults inside 50dp touch.
        val minSegmentHeight = if (useMiuix) 50.dp else 48.dp
        val trackBorderModifier = remember(useMiuix, useGlass, colors.outlineVariant, shape) {
            when {
                useGlass -> Modifier.border(0.5.dp, colors.outlineVariant.copy(alpha = 0.45f), shape)
                useMiuix -> Modifier
                else -> Modifier.border(0.5.dp, colors.outlineVariant.copy(alpha = 0.5f), shape)
            }
        }
        val thumbBorderModifier = remember(useMiuix, isDark, colors.outlineVariant, thumbShape) {
            if (useMiuix) {
                Modifier.border(0.5.dp, colors.outlineVariant.copy(alpha = if (isDark) 0.30f else 0.22f), thumbShape)
            } else {
                Modifier.border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), thumbShape)
            }
        }
        Box(
            Modifier.matchParentSize().padding(vertical = 4.dp)
                // 0.06 → 0.08（用户先要更明显，再看整体觉得 0.12 偏深，定为 0.08）：
                // 只把槽提亮一档，不改变选中块的对比；边线另外收到 0.5dp。
                .clip(shape).background(trackColor)
                .then(trackBorderModifier),
        ) {
            if (options.isNotEmpty() && showHighlight) Box(
                Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(1f / options.size)
                    .then(SegmentedPillFrameRateModifier)
                    .graphicsLayer {
                        translationX = (dragPosition ?: highlight.value) * size.width * if (rtl) -1f else 1f
                    }
                    .padding(3.dp)
                    .shadow(if (useMiuix) 0.5.dp else 1.dp, thumbShape)
                    .background(pillColor, thumbShape)
                    .then(thumbBorderModifier),
            )
        }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            options.forEachIndexed { index, label ->
                val interaction = interactions[index]
                androidx.compose.runtime.LaunchedEffect(interaction) {
                    interaction.interactions.collect { event ->
                        when (event) {
                            is androidx.compose.foundation.interaction.PressInteraction.Press ->
                                presses[index] = event
                            is androidx.compose.foundation.interaction.PressInteraction.Release,
                            is androidx.compose.foundation.interaction.PressInteraction.Cancel,
                            -> presses[index] = null
                            else -> Unit
                        }
                    }
                }
                val onClickOption = remember(index, selectedIndex, onSelect, onReselect) {
                    {
                        if (index != selectedIndex) onSelect(index) else onReselect?.invoke()
                        Unit
                    }
                }
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = minSegmentHeight)
                        // Foundation expands this 40dp visual node's touch target to
                        // 48dp. Press coordinates and the ripple now share one origin.
                        .padding(vertical = 4.dp).clip(shape)
                        .selectable(
                            selected = index == selectedIndex,
                            interactionSource = interaction,
                            // Only a confirmed click starts Material's complete ripple.
                            indication = rippleIndication,
                            role = role,
                            onClick = onClickOption,
                        )
                        .clearAndSetSemantics { contentDescription = label },
                ) {
                    SegmentedPillLabel(
                        label = label,
                        index = index,
                        visibleIndexState = visibleIndexState,
                        enabled = optionEnabled(index),
                        useMiuix = useMiuix,
                        onSurface = colors.onSurface,
                        onSurfaceVariant = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private val SegmentLabelPaddingMiuix = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp)
private val SegmentLabelPaddingMaterial = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 7.dp)

/** Isolates label color animation to the draw phase via BasicText ColorProducer so transitions never recompose. */
@Composable
private fun SegmentedPillLabel(
    label: String,
    index: Int,
    visibleIndexState: androidx.compose.runtime.State<Int>,
    enabled: Boolean,
    useMiuix: Boolean,
    onSurface: Color,
    onSurfaceVariant: Color,
) {
    val active = index == visibleIndexState.value
    val targetLabelColor = when {
        active -> onSurface
        !enabled -> remember(onSurfaceVariant) { onSurfaceVariant.copy(alpha = 0.45f) }
        else -> onSurfaceVariant
    }
    val labelColorState = animateColorAsState(
        targetValue = targetLabelColor,
        animationSpec = SegmentLabelColorTween,
        label = "segmentLabelColor",
    )
    val labelStyle = SettingsStyle.controlLabel
    val resolvedStyle = remember(labelStyle, useMiuix, active) {
        if (useMiuix && active) {
            labelStyle.copy(
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
        } else {
            labelStyle.copy(textAlign = TextAlign.Center)
        }
    }
    val colorProducer = remember(labelColorState) {
        androidx.compose.ui.graphics.ColorProducer { labelColorState.value }
    }
    Box(
        if (useMiuix) SegmentLabelPaddingMiuix else SegmentLabelPaddingMaterial,
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.text.BasicText(
            text = label,
            style = resolvedStyle,
            color = colorProducer,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 全站唯一的开关：自绘，进度与手指同步。
 *
 * 为什么不用 M3 `Switch`：它的圆钮由内部弹簧动画驱动，拖动时只要 `checked` 变化就会被接管
 * ——快拖时圆钮来回跳、轨道闪色；而"只在松手时改状态"又会被读成"不能实时拖动"。
 * 所以这里把**进度 0..1** 自己画出来：
 * · 拖动中直接按"按下时的进度 + 手指位移/行程"画（RTL 反向），**不做任何二次动画**；
 * · 松手后先 `snapTo` 到松手位置，再弹簧补到目标 ⇒ 不跳变；
 * · 点击仍走 `toggleable`：**点击有涟漪**，而拖动一开始就把按住态 Cancel 掉（拖动不要涟漪）。
 *
 * 颜色与形态对齐分段控件：关态轨道 = 分段槽的 0.08 灰；圆点 = 页面色 + 0.5dp 细边。
 */
@Composable
fun SettingsSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** 关态轨道深浅：默认 0.08（与分段槽一致）；抽屉里的悬浮控制台单独加深。 */
    offTrackTint: Float = 0.08f,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixSwitchControl(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            enabled = enabled,
        )
        return
    }
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val interactive = onCheckedChange != null && enabled
    val changeNow by rememberUpdatedState(onCheckedChange)
    val scope = rememberCoroutineScope()
    val source = remember { MutableInteractionSource() }

    val anim = remember { Animatable(if (checked) 1f else 0f) }
    var dragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableFloatStateOf(0f) }
    val dragAnchor = remember { FloatArray(2) }
    LaunchedEffect(checked) {
        if (!dragging) anim.animateTo(if (checked) 1f else 0f, SwitchSettleSpec)
    }
    // Track drawing and the thumb feedback layer read animation progress locally.
    val progressNow = remember(anim) { { (if (dragging) dragProgress else anim.value).coerceIn(0f, 1f) } }
    val rippleIndication = remember(colors.onSurface) {
        // Material's state layer is wider than its thumb: keep a 40dp circular halo.
        TapRipple(ripple(bounded = false, radius = 20.dp, color = colors.onSurface))
    }

    // 拖动开始时取消按住态：点击仍有涟漪，拖动不留。
    val press = remember { arrayOfNulls<androidx.compose.foundation.interaction.PressInteraction.Press>(1) }
    LaunchedEffect(source) {
        source.interactions.collect { event ->
            when (event) {
                is androidx.compose.foundation.interaction.PressInteraction.Press -> press[0] = event
                is androidx.compose.foundation.interaction.PressInteraction.Release,
                is androidx.compose.foundation.interaction.PressInteraction.Cancel,
                -> press[0] = null
                else -> Unit
            }
        }
    }

    val interaction = if (onCheckedChange != null) {
        Modifier.toggleable(
            value = checked,
            interactionSource = source,
            // The indication lives on the moving thumb, sharing this interaction source.
            indication = null,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
    } else {
        Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
            if (!enabled) disabled()
        }
    }
    val drag = if (interactive) {
        Modifier.pointerInput(checked, enabled, rtl) {
            detectHorizontalDragGestures(
                onDragStart = {
                    press[0]?.let {
                        source.tryEmit(androidx.compose.foundation.interaction.PressInteraction.Cancel(it))
                        press[0] = null
                    }
                    dragAnchor[0] = it.x
                    dragAnchor[1] = anim.value
                    dragProgress = anim.value
                    dragging = true
                },
                onDragCancel = {
                    val released = dragProgress
                    scope.launch {
                        // Hand the visible drag position to the animation before switching its
                        // source, just as on release; cancellation must not jump to the old value.
                        anim.snapTo(released)
                        dragging = false
                        anim.animateTo(if (checked) 1f else 0f, SwitchSettleSpec)
                    }
                },
                onDragEnd = {
                    val released = dragProgress
                    scope.launch {
                        // 先对齐松手位置，再交回状态：不跳变。
                        anim.snapTo(released)
                        dragging = false
                        val next = released >= 0.5f
                        if (next != checked) changeNow?.invoke(next)
                        else anim.animateTo(if (checked) 1f else 0f, SwitchSettleSpec)
                    }
                },
            ) { change, _ ->
                change.consume()
                // 行程 = 46dp 轨道的可用宽度（左右各 4dp 内缩）⇒ 38dp。
                // 之前误用 `size.width`（外层 48dp 命中区）减 56dp，结果被 coerce 成 1px，
                // 手指一动就跳到底 —— 表现就是「拖动只有两个状态，没有中间态」。
                val travel = (46.dp - 8.dp).toPx().coerceAtLeast(1f)
                val delta = (change.position.x - dragAnchor[0]) / travel * (if (rtl) -1f else 1f)
                dragProgress = (dragAnchor[1] + delta).coerceIn(0f, 1f)
            }
        }
    } else Modifier

    Box(
        modifier = modifier
            .then(SwitchTouchMinModifier)
            .then(drag)
            .then(interaction),
        contentAlignment = Alignment.Center,
    ) {
        val trackOff = remember(colors.surface, colors.onSurface, offTrackTint) {
            lerp(colors.surface, colors.onSurface, offTrackTint)
        }
        val thumbColor = if (com.suixing.agent.ui.theme.LocalDarkTheme.current) Color(0xFFF5F4EF) else colors.surface
        val thumbOutline = remember(colors.outlineVariant) { colors.outlineVariant.copy(alpha = 0.55f) }
        val alpha = if (enabled && onCheckedChange != null) 1f else 0.38f
        val thumbPressed by source.collectIsPressedAsState()
        val thumbExpand = animateFloatAsState(
            targetValue = if (interactive && thumbPressed && !dragging) 1f else 0f,
            animationSpec = SuixingMotion.PressSpring,
            label = "switchThumbExpand",
        )
        Spacer(
            SwitchTrackSizeModifier
                .graphicsLayer { this.alpha = alpha }
                .drawWithCache {
                    val h = size.height
                    val w = size.width
                    val radius = h / 2f
                    val trackCornerRadius = CornerRadius(radius, radius)
                    val inset = 4.dp.toPx()
                    val baseThumbR = radius - inset
                    val expandDelta = 1.25.dp.toPx()
                    val stroke = Stroke(width = 0.5.dp.toPx())
                    val startX = if (rtl) w - baseThumbR - inset else baseThumbR + inset
                    val endX = if (rtl) baseThumbR + inset else w - baseThumbR - inset
                    val cy = h / 2f
                    onDrawBehind {
                        val progress = progressNow()
                        val trackColor = lerp(trackOff, colors.primary, progress)
                        drawRoundRect(color = trackColor, cornerRadius = trackCornerRadius)
                        val thumbR = baseThumbR + expandDelta * thumbExpand.value
                        val center = Offset(fLerp(startX, endX, progress), cy)
                        // 圆点：浅色始终用明亮面色，深色提亮为暖白（避免随近黑 surface 一起沉成黑圆），配 0.5dp 描边。
                        drawCircle(color = thumbColor, radius = thumbR, center = center)
                        drawCircle(
                            color = thumbOutline,
                            radius = thumbR,
                            center = center,
                            style = stroke,
                        )
                    }
                },
        )
        if (interactive) Box(
            SwitchThumbHaloSizeModifier
                .graphicsLayer {
                    translationX = (progressNow() - 0.5f) * 18.dp.toPx() * if (rtl) -1f else 1f
                }
                .indication(source, rippleIndication),
        )
    }
}

@Composable
internal fun SuixingCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixCheckboxControl(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            enabled = enabled,
        )
        return
    }
    Checkbox(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
    )
}

@Composable
internal fun SuixingRadioButton(
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixRadioButtonControl(
            selected = selected,
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
        )
        return
    }
    RadioButton(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
    )
}

@Composable
internal fun SuixingButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape? = null,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    containerColor: Color = Color.Unspecified,
    contentColor: Color = Color.Unspecified,
    content: @Composable RowScope.() -> Unit,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixButtonControl(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            variant = MiuixButtonVariant.Primary,
            cornerRadius = cornerRadius,
            contentPadding = contentPadding,
            containerColor = containerColor,
            contentColor = contentColor,
            content = content,
        )
        return
    }
    val resolvedColors = if (containerColor == Color.Unspecified && contentColor == Color.Unspecified) {
        ButtonDefaults.buttonColors()
    } else {
        ButtonDefaults.buttonColors(
            containerColor = if (containerColor != Color.Unspecified) containerColor else MaterialTheme.colorScheme.primary,
            contentColor = if (contentColor != Color.Unspecified) contentColor else MaterialTheme.colorScheme.onPrimary,
        )
    }
    val buttonInteraction = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        modifier = modifier.suixingPressScale(buttonInteraction, enabled = enabled, pressedScale = 0.96f),
        enabled = enabled,
        shape = shape ?: ButtonDefaults.shape,
        colors = resolvedColors,
        contentPadding = contentPadding,
        interactionSource = buttonInteraction,
        content = content,
    )
}

@Composable
internal fun SuixingOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape? = null,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixButtonControl(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            variant = MiuixButtonVariant.Outlined,
            cornerRadius = cornerRadius,
            contentPadding = contentPadding,
            content = content,
        )
        return
    }
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.suixingPressScale(interaction, enabled = enabled, pressedScale = 0.96f),
        enabled = enabled,
        shape = shape ?: ButtonDefaults.outlinedShape,
        contentPadding = contentPadding,
        interactionSource = interaction,
        content = content,
    )
}

@Composable
internal fun SuixingFilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape? = null,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixButtonControl(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            variant = MiuixButtonVariant.Tonal,
            cornerRadius = cornerRadius,
            contentPadding = contentPadding,
            content = content,
        )
        return
    }
    val interaction = remember { MutableInteractionSource() }
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.suixingPressScale(interaction, enabled = enabled, pressedScale = 0.96f),
        enabled = enabled,
        shape = shape ?: ButtonDefaults.filledTonalShape,
        contentPadding = contentPadding,
        interactionSource = interaction,
        content = content,
    )
}

@Composable
internal fun SuixingFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixFilterChip(
            selected = selected,
            onClick = onClick,
            label = label,
            modifier = modifier,
            enabled = enabled,
        )
        return
    }
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
    )
}

@Composable
internal fun SuixingLinearProgressIndicator(
    progress: (() -> Float)? = null,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    trackColor: Color = Color.Unspecified,
    height: Dp = 4.dp,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixLinearProgressControl(
            progress = progress,
            modifier = modifier,
            color = color,
            trackColor = trackColor,
            height = height,
        )
        return
    }
    val c = if (color != Color.Unspecified) color else ProgressIndicatorDefaults.linearColor
    val tc = if (trackColor != Color.Unspecified) trackColor else ProgressIndicatorDefaults.linearTrackColor
    if (progress != null) {
        LinearProgressIndicator(
            progress = progress,
            modifier = modifier,
            color = c,
            trackColor = tc,
        )
    } else {
        LinearProgressIndicator(
            modifier = modifier,
            color = c,
            trackColor = tc,
        )
    }
}

@Composable
internal fun SuixingCircularProgressIndicator(
    modifier: Modifier = Modifier,
    progress: (() -> Float)? = null,
    color: Color = Color.Unspecified,
    trackColor: Color = Color.Unspecified,
    strokeWidth: Dp = ProgressIndicatorDefaults.CircularStrokeWidth,
    size: Dp = 20.dp,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixCircularProgressControl(
            modifier = modifier,
            progress = progress,
            color = color,
            trackColor = trackColor,
            strokeWidth = strokeWidth,
            size = size,
        )
        return
    }
    val c = if (color != Color.Unspecified) color else ProgressIndicatorDefaults.circularColor
    if (progress != null) {
        val tc = if (trackColor != Color.Unspecified) trackColor else ProgressIndicatorDefaults.circularDeterminateTrackColor
        CircularProgressIndicator(
            progress = progress,
            modifier = modifier.size(size),
            strokeWidth = strokeWidth,
            color = c,
            trackColor = tc,
        )
    } else {
        val tc = if (trackColor != Color.Unspecified) trackColor else ProgressIndicatorDefaults.circularIndeterminateTrackColor
        CircularProgressIndicator(
            modifier = modifier.size(size),
            strokeWidth = strokeWidth,
            color = c,
            trackColor = tc,
        )
    }
}

@Composable
internal fun SuixingHorizontalDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = Dp.Unspecified,
    color: Color = Color.Unspecified,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixHorizontalDivider(
            modifier = modifier,
            thickness = thickness,
            color = color,
        )
        return
    }
    androidx.compose.material3.HorizontalDivider(
        modifier = modifier,
        thickness = if (thickness == Dp.Unspecified) {
            androidx.compose.material3.DividerDefaults.Thickness
        } else {
            thickness
        },
        color = color.takeOrElse { androidx.compose.material3.DividerDefaults.color },
    )
}

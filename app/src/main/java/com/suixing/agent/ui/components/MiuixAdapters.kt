package com.suixing.agent.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Indication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription as semanticsContentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.onClick as semanticsOnClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.max
import kotlin.math.roundToInt
import com.suixing.agent.ui.drawer.LocalDrawerGestureState
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalMiuixGlass
import com.suixing.agent.ui.theme.miuixScaledCorner
import androidx.compose.foundation.LocalIndication
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.takeOrElse
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Checkbox as MiuixCheckbox
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator as MiuixCircularProgressIndicator
import top.yukonga.miuix.kmp.basic.DividerDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider as MiuixHorizontalDividerRaw
import top.yukonga.miuix.kmp.basic.IconButtonDefaults as MiuixIconButtonDefaults
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator as MiuixLinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import top.yukonga.miuix.kmp.basic.PopupPositionProvider as MiuixPopupPositionProvider
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.RadioButton as MiuixRadioButton
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface as MiuixSurface
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TextButton
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import androidx.compose.ui.semantics.disabled
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.glassPress
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.layout.BottomSheetDefaults
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.theme.LocalContentColor as MiuixLocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixIndication
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.window.WindowBottomSheet
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.window.WindowListPopup

/**
 * 同步 Material3 与 Miuix 两套 `LocalContentColor`：
 * 官方 Miuix 容器设置 [MiuixLocalContentColor]，未单独改造的 Material `Text` / `Icon`
 * 读取 Material3 [LocalContentColor]，合并提供才能保证文字/图标在浅色与暗黑 HyperOS 卡片下始终清晰。
 */
@Composable
internal fun ProvideDualContentColor(
    color: Color,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalContentColor provides color,
        MiuixLocalContentColor provides color,
        content = content,
    )
}

private val MiuixSymbolBack: ImageVector by lazy { MiuixIcons.Symbol.Back.toImageVector() }
private val MiuixSymbolArrowRight: ImageVector by lazy { MiuixIcons.Symbol.Next.toImageVector(weight = SymbolWeights.Light) }
private val MiuixSymbolCheck: ImageVector by lazy { MiuixIcons.Symbol.Ok.toImageVector() }

private val MiuixOverlayHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val MiuixMenuContainerPaddingModifier = Modifier.padding(vertical = MIUIX_MENU_CONTAINER_VERTICAL_PADDING_DP.dp)
private val MiuixMenuItemRowArrangement = Arrangement.spacedBy(12.dp)
private val MiuixMenuItemRowBaseModifier = Modifier.fillMaxWidth().heightIn(min = ActionMenuStyle.RowHeight)
private val MiuixMenuItemRowEndPadding = Modifier.padding(vertical = 9.dp, horizontal = 4.dp)
private val MiuixDialogFillWidthModifier = Modifier.fillMaxWidth()
private val MiuixDialogIconBoxModifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
private val MiuixDialogTitleBottom12Modifier = Modifier.padding(bottom = 12.dp)
private val MiuixDialogTitleBottom16Modifier = Modifier.padding(bottom = 16.dp)
private val MiuixDialogTextBottom16Modifier = Modifier.padding(bottom = 16.dp)
private val MiuixDialogActionsHorizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
private val MiuixDialogActionsVerticalArrangement = Arrangement.spacedBy(8.dp)
private val GlassMenuItemPressShape = RoundedCornerShape(GlassPopupDefaults.ItemPressRadius)
private val DefaultMiuixCardPadding = PaddingValues(SettingsStyle.CardPadding)
private val ZeroMiuixPadding = PaddingValues(0.dp)
private val MiuixActionButtonPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
private val MiuixActionButtonIconGap = Modifier.width(6.dp)
private val MiuixActionButtonIconModifier = Modifier.size(16.dp)
private val MiuixFieldLabelPadding = Modifier.padding(start = 4.dp, bottom = 6.dp)
private val MiuixFieldSupportingPadding = Modifier.padding(start = 4.dp, top = 4.dp)
private val MiuixFieldTextVerticalPadding = Modifier.padding(vertical = 12.dp)
private val MiuixFieldRowArrangement = Arrangement.spacedBy(6.dp)
private val MiuixChipCheckEnter = fadeIn(tween(120)) + scaleIn(
    initialScale = 0.6f,
    animationSpec = spring(dampingRatio = 0.7f, stiffness = 800f),
) + expandHorizontally()
private val MiuixChipCheckExit = fadeOut(tween(90)) + scaleOut(targetScale = 0.6f) + shrinkHorizontally()

@Composable
private fun rememberMiuixDefaultSurfaceShape(): Shape {
    val corner = miuixScaledCorner(16.dp, LocalMiuixCornerScale.current)
    return remember(corner) { RoundedCornerShape(corner) }
}

@Composable
internal fun MiuixCardContainer(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = MiuixTheme.colorScheme.surfaceContainer,
    contentPadding: PaddingValues = DefaultMiuixCardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val corner = miuixScaledCorner(CardDefaults.CornerRadius, LocalMiuixCornerScale.current)
    val contentColor = MiuixTheme.colorScheme.onSurfaceContainer
    val colors = CardDefaults.defaultColors(
        color = containerColor,
        contentColor = contentColor,
    )
    if (onClick == null) {
        Card(
            modifier = modifier.fillMaxWidth(),
            cornerRadius = corner,
            insideMargin = contentPadding,
            colors = colors,
        ) {
            ProvideDualContentColor(contentColor) { content() }
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth(),
            cornerRadius = corner,
            insideMargin = contentPadding,
            colors = colors,
            pressFeedbackType = PressFeedbackType.None,
            showIndication = true,
            onClick = onClick,
        ) {
            ProvideDualContentColor(contentColor) { content() }
        }
    }
}

private val LocalGlassTopBarBackdrop = staticCompositionLocalOf<Backdrop?> { null }

@Composable
private fun rememberGlassPressIndication(): MiuixIndication {
    val overlay = GlassTopAppBarDefaults.buttonPressedOverlay()
    return remember(overlay) {
        MiuixIndication(
            color = overlay.copy(alpha = 1f),
            pressAlpha = overlay.alpha,
        )
    }
}

private fun Modifier.observePressInteractions(
    interactionSource: MutableInteractionSource,
    enabled: Boolean,
): Modifier = if (!enabled) {
    this
} else {
    pointerInput(interactionSource) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val press = PressInteraction.Press(down.position)
            interactionSource.tryEmit(press)
            var active = true
            try {
                while (active) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    var primary: PointerInputChange? = null
                    val changes = event.changes
                    for (i in changes.indices) {
                        val candidate = changes[i]
                        if (candidate.id == down.id) {
                            primary = candidate
                            break
                        }
                    }
                    if (primary == null) {
                        interactionSource.tryEmit(PressInteraction.Cancel(press))
                        active = false
                    } else {
                        val inBounds = primary.position.x in 0f..size.width.toFloat() &&
                            primary.position.y in 0f..size.height.toFloat()
                        if (!primary.pressed) {
                            interactionSource.tryEmit(
                                if (inBounds) PressInteraction.Release(press) else PressInteraction.Cancel(press),
                            )
                            active = false
                        } else if (!inBounds || (primary.positionChangedIgnoreConsumed() && primary.isConsumed)) {
                            interactionSource.tryEmit(PressInteraction.Cancel(press))
                            active = false
                        }
                    }
                }
            } finally {
                if (active) interactionSource.tryEmit(PressInteraction.Cancel(press))
            }
        }
    }
}

@Composable
internal fun miuixGlassPressIndication(): Indication = rememberGlassPressIndication()

/**
 * Splits a screen into a captured scrolling/content layer and a sibling overlay layer sharing a
 * local [Backdrop], so floating glass controls refract the content behind them without sampling themselves.
 */
@Composable
internal fun MiuixGlassSceneHost(
    backdropColor: Color,
    backgroundContent: @Composable () -> Unit,
    overlayContent: @Composable BoxScope.() -> Unit,
) {
    val backdrop = if (LocalMiuixGlass.current) rememberLayerBackdrop(backgroundColor = backdropColor) else null
    val base = Modifier.fillMaxSize()
    Box(if (backdrop != null) base.layerBackdrop(backdrop) else base) {
        backgroundContent()
    }
    // The chat already records the full viewport under its floating controls.
    CompositionLocalProvider(LocalGlassTopBarBackdrop provides backdrop, LocalPrewarmedGlassBackdrop provides backdrop) {
        Box(Modifier.fillMaxSize(), content = overlayContent)
    }
}

private val DisabledGlassAlphaModifier = Modifier.graphicsLayer { alpha = 0.5f }

@Composable
internal fun MiuixGlassCircleButton(
    painter: Painter,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = GlassTopAppBarDefaults.ButtonSize,
    glyphSize: Dp = 22.dp,
    tint: Color = MiuixTheme.colorScheme.onSurface,
    backdrop: Backdrop? = LocalGlassTopBarBackdrop.current,
    inheritTopBarMaterial: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    GlassIconButton(
        onClick = { if (enabled) onClick() },
        modifier = modifier
            .then(if (enabled) Modifier else DisabledGlassAlphaModifier)
            .glassPress(interactionSource = interaction, enabled = enabled)
            .observePressInteractions(interaction, enabled = enabled)
            .semantics { if (!enabled) disabled() },
        inheritTopBarMaterial = inheritTopBarMaterial,
        backdrop = if (inheritTopBarMaterial) null else backdrop,
        size = size,
    ) {
        // MIUIX 0.9.5-rc02 does not pass the button's interaction source to its press overlay.
        val feedback = if (enabled) {
            Modifier.clip(CircleShape).indication(interaction, rememberGlassPressIndication())
        } else {
            Modifier
        }
        Box(
            modifier = Modifier.fillMaxSize().then(feedback),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painter,
                contentDescription = contentDescription,
                modifier = Modifier.size(glyphSize),
                tint = tint,
            )
        }
    }
}

@Composable
internal fun MiuixGlassFloatingCircleButton(
    painter: Painter,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = GlassTopAppBarDefaults.ButtonSize,
    touchSize: Dp = 48.dp,
    glyphSize: Dp = 22.dp,
    tint: Color = MiuixTheme.colorScheme.onSurface,
    backdrop: Backdrop? = LocalGlassTopBarBackdrop.current,
) {
    val interaction = remember { MutableInteractionSource() }
    val currentOnClick = rememberUpdatedState(onClick)
    val drawerState = LocalDrawerGestureState.current
    val tapModifier = if (enabled) {
        Modifier.pointerInput(interaction, drawerState) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (drawerState != null) {
                    drawerState.priorityPointerId = down.id
                    drawerState.priorityCanScroll = null
                }
                down.consume()
                val press = PressInteraction.Press(down.position)
                interaction.tryEmit(press)
                var active = true
                val slop = viewConfiguration.touchSlop
                try {
                    while (active) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        var change: PointerInputChange? = null
                        val changes = event.changes
                        for (i in changes.indices) {
                            if (changes[i].id == down.id) {
                                change = changes[i]
                                break
                            }
                        }
                        if (change == null) {
                            interaction.tryEmit(PressInteraction.Cancel(press))
                            active = false
                        } else {
                            val bounds = this@awaitEachGesture.size
                            val inside = change.position.x in -slop..(bounds.width + slop) &&
                                change.position.y in -slop..(bounds.height + slop)
                            change.consume()
                            if (!change.pressed) {
                                interaction.tryEmit(
                                    if (inside) PressInteraction.Release(press) else PressInteraction.Cancel(press),
                                )
                                active = false
                                if (inside) currentOnClick.value()
                            }
                        }
                    }
                } finally {
                    if (active) interaction.tryEmit(PressInteraction.Cancel(press))
                    if (drawerState != null && drawerState.priorityPointerId == down.id) {
                        drawerState.priorityPointerId = null
                        drawerState.priorityCanScroll = null
                    }
                }
            }
        }
    } else {
        Modifier
    }
    val glassShape = remember(size) { GlassShape(size / 2) }
    val material = GlassTopAppBarDefaults.buttonMaterial()
    val fill = GlassTopAppBarDefaults.buttonFill()
    val stroke = GlassTopAppBarDefaults.buttonStroke()
    val fallback = if (backdrop == null || !isRuntimeShaderSupported()) {
        Modifier.clip(glassShape).background(fill)
    } else {
        null
    }
    val feedback = if (enabled) {
        Modifier.clip(CircleShape).indication(interaction, rememberGlassPressIndication())
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .size(touchSize)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (contentDescription != null) semanticsContentDescription = contentDescription
                if (!enabled) {
                    disabled()
                } else {
                    semanticsOnClick(label = contentDescription) {
                        currentOnClick.value()
                        true
                    }
                }
            }
            .then(tapModifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .then(if (enabled) Modifier else DisabledGlassAlphaModifier)
                .glassPress(interactionSource = interaction, enabled = enabled)
                .glassPanel(
                    backdrop = backdrop,
                    shape = glassShape,
                    material = material,
                    stroke = stroke,
                    shadow = GlassShadows.Regular,
                    shading = false,
                    fallback = fallback,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier.fillMaxSize().then(feedback),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painter,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(glyphSize),
                    tint = tint,
                )
            }
        }
    }
}

@Composable
internal fun MiuixGlassToolbarCapsule(
    modifier: Modifier = Modifier,
    height: Dp = GlassTopAppBarDefaults.ButtonSize,
    fillWidth: Boolean = false,
    contentColor: Color = MiuixTheme.colorScheme.onSurface,
    backdrop: Backdrop? = LocalGlassTopBarBackdrop.current,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val capsuleModifier = if (interactionSource != null) {
        modifier
            .glassPress(interactionSource = interactionSource, enabled = true)
            .observePressInteractions(interactionSource, enabled = true)
    } else {
        modifier
    }
    GlassFloatingToolbar(
        modifier = capsuleModifier,
        backdrop = backdrop,
        cornerRadius = height / 2,
        outSidePadding = PaddingValues(0.dp),
        material = GlassTopAppBarDefaults.buttonMaterial(),
        fill = GlassTopAppBarDefaults.buttonFill(),
        stroke = GlassTopAppBarDefaults.buttonStroke(),
        shadow = GlassShadows.Regular,
    ) {
        ProvideDualContentColor(contentColor) {
            Row(
                modifier = Modifier
                    .height(height)
                    .let { if (fillWidth) it.fillMaxWidth() else it },
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

@Composable
internal fun MiuixPageTopBarAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    glyphSize: Dp = 22.dp,
) {
    val scheme = MiuixTheme.colorScheme
    if (LocalMiuixGlass.current) {
        MiuixGlassCircleButton(
            painter = rememberVectorPainter(icon),
            contentDescription = contentDescription,
            onClick = onClick,
            enabled = enabled,
            glyphSize = glyphSize,
            tint = if (enabled) scheme.onSurface else scheme.disabledOnSurface,
            inheritTopBarMaterial = true,
        )
        return
    }
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .defaultMinSize(
                minWidth = MiuixIconButtonDefaults.MinWidth,
                minHeight = MiuixIconButtonDefaults.MinHeight,
            )
            .suixingPressScale(interaction, enabled = enabled, pressedScale = 0.90f)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(glyphSize),
            tint = if (enabled) scheme.onSurface else scheme.disabledOnSurface,
        )
    }
}

@Composable
internal fun MiuixPageTopBarTextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
) {
    val scheme = MiuixTheme.colorScheme
    val ink = when {
        !enabled -> scheme.disabledOnSurface
        primary -> scheme.primary
        else -> scheme.onSurface
    }
    if (LocalMiuixGlass.current) {
        val interaction = remember { MutableInteractionSource() }
        val pressIndication = rememberGlassPressIndication()
        val buttonSize = GlassTopAppBarDefaults.ButtonSize
        MiuixGlassToolbarCapsule(
            modifier = modifier
                .then(if (enabled) Modifier else DisabledGlassAlphaModifier)
                .glassPress(interactionSource = interaction, enabled = enabled),
            height = buttonSize,
        ) {
            Box(
                modifier = Modifier
                    .height(buttonSize)
                    .defaultMinSize(minWidth = buttonSize)
                    .clip(CircleShape)
                    .clickable(
                        enabled = enabled,
                        role = Role.Button,
                        interactionSource = interaction,
                        indication = pressIndication,
                        onClick = onClick,
                    )
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.button,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .height(40.dp)
            .defaultMinSize(minWidth = 48.dp)
            .suixingPressScale(interaction, enabled = enabled, pressedScale = 0.94f)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.button,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun MiuixPageTopBar(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    backdrop: Backdrop? = null,
    isContentScrolled: Boolean = false,
    bottomContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val scheme = MiuixTheme.colorScheme
    val pageColor = MaterialTheme.colorScheme.background
    if (LocalMiuixGlass.current) {
        val band = remember(pageColor) { GlassTopAppBarDefaults.bandBrush(pageColor) }
        val overhang = if (backdrop == null) 0.dp else GlassTopAppBarDefaults.BandOverhang
        CompositionLocalProvider(LocalGlassTopBarBackdrop provides backdrop) {
            GlassTopAppBar(
                title = title,
                isContentScrolled = isContentScrolled,
                expandable = false,
                backdrop = backdrop,
                subtitle = subtitle.orEmpty(),
                bandBrush = band,
                bandOverhang = overhang,
                navigationIcon = {
                    MiuixPageTopBarAction(
                        onClick = onBack,
                        icon = MiuixSymbolBack,
                        contentDescription = "返回",
                        glyphSize = 24.dp,
                    )
                },
                actions = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProvideDualContentColor(scheme.onSurface) {
                            actions()
                        }
                    }
                },
                bottomContent = bottomContent ?: {},
            )
        }
        return
    }
    val styles = MiuixTheme.textStyles
    val titleStyle = remember(styles.title3) {
        styles.title3.copy(
            fontWeight = FontWeight.Medium,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        )
    }
    val hasSubtitle = !subtitle.isNullOrBlank()
    val opticalShift = remember(title, subtitle, titleStyle) { FloatArray(1) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(pageColor)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
            .statusBarsPadding(),
    ) {
        Layout(
            content = {
                Box(Modifier.layoutId("navigationIcon").padding(start = 16.dp)) {
                    MiuixPageTopBarAction(
                        onClick = onBack,
                        icon = MiuixSymbolBack,
                        contentDescription = "返回",
                        glyphSize = 24.dp,
                    )
                }
                Box(Modifier.layoutId("smallTitle")) {
                    Text(
                        text = title,
                        color = scheme.onSurface,
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { layout -> opticalShift[0] = opticalCenterShift(layout) },
                        modifier = Modifier.offset { IntOffset(0, opticalShift[0].roundToInt()) },
                    )
                }
                Row(
                    modifier = Modifier.layoutId("actionIcons").padding(end = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProvideDualContentColor(scheme.onSurface) {
                        actions()
                    }
                }
                if (hasSubtitle) {
                    Box(Modifier.layoutId("smallSubtitle")) {
                        Text(
                            text = subtitle.orEmpty(),
                            color = scheme.onSurfaceVariantSummary,
                            style = styles.body2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val navPlaceable = measurables.first { it.layoutId == "navigationIcon" }.measure(loose)
            val actionsPlaceable = measurables.first { it.layoutId == "actionIcons" }.measure(loose)
            val maxTitleWidth =
                (constraints.maxWidth - navPlaceable.width - actionsPlaceable.width).coerceAtLeast(0)
            val titleConstraints = loose.copy(maxWidth = maxTitleWidth)
            val titlePlaceable = measurables.first { it.layoutId == "smallTitle" }.measure(titleConstraints)
            val subPlaceable = measurables.firstOrNull { it.layoutId == "smallSubtitle" }?.measure(titleConstraints)

            val metrics = miuixTopBarVerticalMetrics(
                collapsedHeightPx = 64.dp.roundToPx(),
                desiredCenterY = if (hasSubtitle) 36.dp.roundToPx() else 32.dp.roundToPx(),
                navHeight = navPlaceable.height,
                titleHeight = titlePlaceable.height,
                actionsHeight = actionsPlaceable.height,
                subtitleHeight = subPlaceable?.height ?: 0,
                minEdgeInsetPx = 4.dp.roundToPx(),
                subtitleGapPx = 2.dp.roundToPx(),
                subtitleBottomInsetPx = 8.dp.roundToPx(),
            )
            val centerY = metrics.centerY
            val subY = metrics.subtitleY
            val barHeight = metrics.barHeight

            fun centeredX(width: Int): Int {
                val maxRight = constraints.maxWidth - actionsPlaceable.width
                val ideal = (constraints.maxWidth - width) / 2
                return when {
                    ideal < navPlaceable.width -> navPlaceable.width
                    ideal + width > maxRight -> (maxRight - width).coerceAtLeast(navPlaceable.width)
                    else -> ideal
                }
            }

            layout(constraints.maxWidth, barHeight) {
                navPlaceable.placeRelative(0, centerY - navPlaceable.height / 2)
                titlePlaceable.placeRelative(centeredX(titlePlaceable.width), centerY - titlePlaceable.height / 2)
                actionsPlaceable.placeRelative(
                    constraints.maxWidth - actionsPlaceable.width,
                    centerY - actionsPlaceable.height / 2,
                )
                subPlaceable?.placeRelative(centeredX(subPlaceable.width), subY)
            }
        }
        Spacer(Modifier.height(8.dp))
        bottomContent?.invoke()
    }
}

@Composable
internal fun MiuixSettingRow(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    control: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    titleMaxLines: Int = Int.MAX_VALUE,
    contentPadding: PaddingValues = ZeroMiuixPadding,
    verticalPadding: Dp = SettingsStyle.rowPadding,
) {
    val scheme = MiuixTheme.colorScheme
    val styles = MiuixTheme.textStyles
    val direction = LocalLayoutDirection.current
    val insideMargin = remember(direction, contentPadding, verticalPadding) {
        PaddingValues(
            start = contentPadding.calculateStartPadding(direction),
            top = verticalPadding,
            end = contentPadding.calculateEndPadding(direction),
            bottom = verticalPadding,
        )
    }
    val titleStyle = remember(styles.headline1) {
        styles.headline1.copy(fontWeight = FontWeight.Medium)
    }
    BasicComponent(
        modifier = modifier.fillMaxWidth(),
        insideMargin = insideMargin,
        startAction = leading,
        endActions = if (control != null) {
            {
                ProvideDualContentColor(scheme.onSurfaceVariantActions) {
                    control()
                }
            }
        } else {
            {}
        },
        onClick = onClick,
    ) {
        Text(
            text = title,
            style = titleStyle,
            color = scheme.onSurface,
            maxLines = titleMaxLines,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Spacer(SettingsStyle.SubtitleSpacerModifier)
            Text(
                text = subtitle,
                style = styles.body2,
                color = scheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
internal fun MiuixRowChevron() {
    Icon(
        imageVector = MiuixSymbolArrowRight,
        contentDescription = null,
        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
        modifier = Modifier.size(18.dp),
    )
}

@Composable
internal fun MiuixSwitchControl(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled && onCheckedChange != null,
    )
}

@Composable
internal fun MiuixDialog(
    onDismissRequest: () -> Unit,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    confirmButton: @Composable (DialogScope) -> Unit = {},
    dismissButton: (@Composable (DialogScope) -> Unit)? = null,
) {
    val useGlassDialog = LocalMiuixGlass.current && properties.dismissOnBackPress == properties.dismissOnClickOutside
    val scheme = MiuixTheme.colorScheme
    val latestDismiss by rememberUpdatedState(onDismissRequest)
    var visible by remember(useGlassDialog) { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var pendingAfter by remember { mutableStateOf<(() -> Unit)?>(null) }
    val scope = remember {
        DialogScope { after ->
            if (!closing) {
                closing = true
                pendingAfter = after
                visible = false
            }
        }
    }
    LaunchedEffect(useGlassDialog) {
        // Defer enter past the trigger/window-setup frame(s):
        // - Glass mode needs 2 vsyncs so Frame 1 attaches LayerBackdropNode and Frame 2 records the scene
        //   before the enter spring + shader begin.
        // - Standard WindowDialog needs 1 vsync to separate tap/closing-menu work from WindowManager.addView.
        withFrameNanos { }
        if (useGlassDialog) withFrameNanos { }
        if (!closing) visible = true
    }
    val corner = miuixScaledCorner(DialogDefaults.CornerRadius, LocalMiuixCornerScale.current)
    val dismiss = remember(scope) { { scope.closeThen { latestDismiss() } } }
    val finish: () -> Unit = remember {
        {
            if (closing) {
                closing = false
                pendingAfter?.invoke()
                pendingAfter = null
            }
        }
    }
    val glassDismissRequest = remember(properties.dismissOnClickOutside, dismiss) {
        { if (properties.dismissOnClickOutside) dismiss() }
    }
    val dialogContent: @Composable () -> Unit = {
        ProvideDualContentColor(scheme.onBackground) {
            Column(MiuixDialogFillWidthModifier) {
                if (icon != null) {
                    Box(
                        modifier = MiuixDialogIconBoxModifier,
                        contentAlignment = Alignment.Center,
                    ) {
                        icon()
                    }
                }
                if (title != null) {
                    val titleBase = MaterialTheme.typography.titleMedium
                    val titleStyle = remember(titleBase, scheme.onBackground) {
                        titleBase.copy(fontWeight = FontWeight.SemiBold, color = scheme.onBackground)
                    }
                    ProvideDualContentColor(scheme.onBackground) {
                        ProvideTextStyle(titleStyle) {
                            Box(if (text != null) MiuixDialogTitleBottom12Modifier else MiuixDialogTitleBottom16Modifier) {
                                title()
                            }
                        }
                    }
                }
                if (text != null) {
                    val bodyInk = scheme.onBackground.copy(alpha = 0.84f)
                    val bodyBase = MaterialTheme.typography.bodyMedium
                    val bodyStyle = remember(bodyBase, bodyInk) {
                        bodyBase.copy(color = bodyInk)
                    }
                    ProvideDualContentColor(bodyInk) {
                        ProvideTextStyle(bodyStyle) {
                            Box(Modifier.weight(1f, fill = false).then(MiuixDialogTextBottom16Modifier)) {
                                text()
                            }
                        }
                    }
                }
                FlowRow(
                    modifier = MiuixDialogFillWidthModifier,
                    horizontalArrangement = MiuixDialogActionsHorizontalArrangement,
                    verticalArrangement = MiuixDialogActionsVerticalArrangement,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dismissButton != null) {
                        CompositionLocalProvider(LocalDialogSecondaryAction provides true) {
                            dismissButton.invoke(scope)
                        }
                    }
                    confirmButton(scope)
                }
            }
        }
    }
    if (useGlassDialog) {
        GlassDialog(
            show = visible,
            backdrop = glassOverlayBackdrop(),
            modifier = MiuixOverlayHighFrameRateModifier,
            insideMargin = DpSize(PopupContentInset, 24.dp),
            cornerRadius = corner,
            onDismissRequest = glassDismissRequest,
            onDismissFinished = finish,
            content = dialogContent,
        )
    } else {
        androidx.activity.compose.BackHandler(enabled = properties.dismissOnBackPress && !closing && !properties.dismissOnClickOutside) {
            dismiss()
        }
        WindowDialog(
            show = visible,
            modifier = MiuixOverlayHighFrameRateModifier,
            insideMargin = DpSize(PopupContentInset, 24.dp),
            onDismissRequest = dismiss.takeIf { properties.dismissOnClickOutside },
            onDismissFinished = finish,
            cornerRadius = corner,
            content = dialogContent,
        )
    }
}

@Composable
internal fun MiuixActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    minWidth: Dp,
    maxHeight: Dp,
    anchorWidth: Dp? = null,
    overlayPaneTitle: String?,
    alignOverlayToAnchorEnd: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val resolvedMinWidth = anchorWidth?.takeIf { it > 0.dp } ?: minWidth
    if (LocalMiuixGlass.current) {
        val panel = if (overlayPaneTitle != null) {
            modifier.semantics { paneTitle = overlayPaneTitle }
        } else modifier
        MiuixGlassActionMenu(expanded, onDismissRequest, resolvedMinWidth, maxHeight, anchorWidth) {
            ProvideDualContentColor(scheme.onSurfaceContainer) {
                val widthMod = if (anchorWidth != null && anchorWidth > 0.dp) {
                    panel.width(anchorWidth)
                } else {
                    panel.fillMaxWidth()
                }
                Column(widthMod, content = content)
            }
        }
        return
    }
    val menuContent: @Composable () -> Unit = {
        ListPopupColumn {
            ProvideDualContentColor(scheme.onSurfaceContainer) {
                val menuModifier = when {
                    overlayPaneTitle != null -> modifier.semantics { paneTitle = overlayPaneTitle }
                    anchorWidth != null && anchorWidth > 0.dp -> modifier.width(anchorWidth)
                    else -> modifier
                }
                val sizedModifier = if (anchorWidth != null && anchorWidth > 0.dp) {
                    menuModifier
                } else {
                    menuModifier.fillMaxWidth()
                }
                Column(
                    sizedModifier.then(MiuixMenuContainerPaddingModifier),
                    content = content,
                )
            }
        }
    }
    var deferredShow by remember(expanded) { mutableStateOf(false) }
    if (expanded) {
        LaunchedEffect(Unit) {
            // Defer cold open by one vsync so trigger-button ripple/rotation and any closing
            // overlay settle before OverlayListPopup/WindowListPopup mounts and starts its spring.
            withFrameNanos { }
            deferredShow = true
        }
    }
    if (overlayPaneTitle != null) {
        OverlayListPopup(
            show = deferredShow,
            popupModifier = MiuixOverlayHighFrameRateModifier,
            onDismissRequest = onDismissRequest,
            popupPositionProvider = MiuixOverlayMenuPositionProvider,
            alignment = if (alignOverlayToAnchorEnd) MiuixPopupPositionProvider.Align.End
                else MiuixPopupPositionProvider.Align.Start,
            maxHeight = maxHeight,
            minWidth = resolvedMinWidth,
            renderInRootScaffold = false,
            content = menuContent,
        )
        return
    }
    WindowListPopup(
        show = deferredShow,
        popupModifier = modifier.then(MiuixOverlayHighFrameRateModifier),
        onDismissRequest = onDismissRequest,
        maxHeight = maxHeight,
        minWidth = resolvedMinWidth,
        content = menuContent,
    )
}

internal val MiuixOverlayMenuPositionProvider = ListPopupDefaults.dropdownPositionProvider(horizontalMargin = 16.dp)
internal val LocalGlassMenu = staticCompositionLocalOf { false }

@Composable
internal fun MiuixActionMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    destructive: Boolean = false,
    contentPadding: PaddingValues,
) {
    val scheme = MiuixTheme.colorScheme
    val labelStyle = MaterialTheme.typography.bodyMedium
    val glass = LocalGlassMenu.current
    val contentColor = when {
        !enabled && glass -> scheme.onSurfaceContainer.copy(alpha = 0.4f)
        !enabled -> scheme.disabledOnSecondaryVariant
        destructive -> scheme.error
        glass && selected -> scheme.primary
        selected -> scheme.onTertiaryContainer
        else -> scheme.onSurfaceContainer
    }
    val layoutDirection = LocalLayoutDirection.current
    val pressInset = if (glass) GlassPopupDefaults.ItemPressInset else 0.dp
    val itemMinHeight = if (glass) GlassPopupDefaults.ItemMinHeight else MIUIX_MENU_ROW_MIN_HEIGHT_DP.dp
    val innerStart = resolvedMenuItemInnerHorizontalDp(contentPadding.calculateStartPadding(layoutDirection), pressInset)
    val innerEnd = resolvedMenuItemInnerHorizontalDp(contentPadding.calculateEndPadding(layoutDirection), pressInset)
    val rowIndication = if (glass) {
        val pressedColor = GlassPopupDefaults.itemPressedColor()
        remember(pressedColor) {
            MiuixIndication(color = pressedColor.copy(alpha = 1f), pressAlpha = pressedColor.alpha)
        }
    } else {
        androidx.compose.foundation.LocalIndication.current
    }
    val glassPressShape = if (glass) GlassMenuItemPressShape else null
    val baseModifier = modifier
        .fillMaxWidth()
        .heightIn(min = itemMinHeight)
        .let {
            if (glassPressShape != null) {
                it
                    .padding(horizontal = pressInset)
                    .clip(glassPressShape)
            } else {
                it
            }
        }
        .then(if (selected && !glass) Modifier.background(scheme.tertiaryContainer) else Modifier)
        .let { if (selected) it.semantics { this.selected = true } else it }
        .clickable(
            interactionSource = null,
            indication = rowIndication,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
        .padding(
            start = innerStart,
            end = innerEnd,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        )
    Row(
        modifier = baseModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = MiuixMenuItemRowArrangement,
    ) {
        if (leadingIcon != null) {
            ProvideDualContentColor(contentColor) {
                leadingIcon()
            }
        }
        val itemTextStyle = remember(labelStyle, contentColor, glass, selected) {
            labelStyle.copy(
                color = contentColor,
                fontWeight = when {
                    glass -> FontWeight.Medium
                    selected -> FontWeight.SemiBold
                    else -> FontWeight.Normal
                },
            )
        }
        Box(Modifier.weight(1f)) {
            ProvideTextStyle(itemTextStyle) {
                text()
            }
        }
        val check: (@Composable () -> Unit)? = trailingIcon ?: if (selected) {
            {
                Icon(
                    imageVector = MiuixSymbolCheck,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = PopupIconModifier,
                )
            }
        } else {
            null
        }
        if (check != null) {
            ProvideDualContentColor(contentColor) {
                check()
            }
        }
    }
}

@Composable
internal fun MiuixBottomSheetHost(
    onDismiss: () -> Unit,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val useGlass = LocalMiuixGlass.current
    val scheme = MiuixTheme.colorScheme
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    var visible by remember(useGlass) { mutableStateOf(false) }
    var hasOpened by remember(useGlass) { mutableStateOf(false) }
    var dismissing by remember { mutableStateOf(false) }
    LaunchedEffect(useGlass) {
        // Glass mode waits 2 vsyncs so LayerBackdropNode attaches (Frame 1) and records the scene (Frame 2)
        // before sliding up; standard WindowBottomSheet waits 1 vsync to keep tap/closing work off addView.
        withFrameNanos { }
        if (useGlass) withFrameNanos { }
        if (!dismissing) {
            hasOpened = true
            visible = true
        }
    }
    val requestDismiss = remember {
        {
            dismissing = true
            visible = false
        }
    }
    val finishDismiss = remember {
        {
            if (hasOpened) latestOnDismiss()
        }
    }
    val corner = miuixScaledCorner(BottomSheetDefaults.cornerRadius, LocalMiuixCornerScale.current)
    val sheetContent: @Composable () -> Unit = {
        ProvideDualContentColor(scheme.onBackground) {
            Column(MiuixDialogFillWidthModifier, content = content)
        }
    }
    if (useGlass) {
        GlassBottomSheet(
            show = visible,
            backdrop = glassOverlayBackdrop(),
            modifier = MiuixOverlayHighFrameRateModifier,
            title = title,
            insideMargin = DpSize.Zero,
            cornerRadius = corner,
            onDismissRequest = requestDismiss,
            onDismissFinished = finishDismiss,
        ) { sheetContent() }
        return
    }
    WindowBottomSheet(
        show = visible,
        modifier = MiuixOverlayHighFrameRateModifier,
        title = title,
        insideMargin = DpSize.Zero,
        backgroundColor = scheme.background,
        cornerRadius = corner,
        onDismissRequest = requestDismiss,
        onDismissFinished = finishDismiss,
    ) { sheetContent() }
}

@Composable
internal fun MiuixSmallSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues,
) {
    SmallTitle(
        text = text,
        modifier = modifier,
        textColor = MiuixTheme.colorScheme.onSurfaceVariantActions,
        insideMargin = contentPadding,
    )
}

@Composable
internal fun MiuixSettingsSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    showKeyPoints: Boolean = steps in 1..10,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        valueRange = range,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        showKeyPoints = showKeyPoints,
    )
}

@Composable
internal fun MiuixActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
    icon: Int? = null,
) {
    val corner = miuixScaledCorner(12.dp, LocalMiuixCornerScale.current)
    val colors = if (primary) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()
    val effectiveEnabled = enabled && !busy
    val interaction = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = SettingsStyle.ControlHeight)
            .suixingPressScale(interaction, enabled = effectiveEnabled, pressedScale = 0.96f),
        enabled = effectiveEnabled,
        cornerRadius = corner,
        minWidth = ButtonDefaults.MinWidth,
        minHeight = SettingsStyle.ControlHeight,
        colors = colors,
        insideMargin = MiuixActionButtonPadding,
        interactionSource = interaction,
    ) {
        ProvideDualContentColor(MiuixLocalContentColor.current) {
            if (busy) {
                MiuixCircularProgressIndicator(
                    size = 14.dp,
                    strokeWidth = 2.dp,
                )
                Spacer(MiuixActionButtonIconGap)
            } else if (icon != null) {
                Icon(
                    painter = suixingIconPainter(icon),
                    contentDescription = null,
                    modifier = MiuixActionButtonIconModifier,
                )
                Spacer(MiuixActionButtonIconGap)
            }
            Text(
                text = text,
                style = SettingsStyle.controlLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun MiuixActionTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val corner = miuixScaledCorner(12.dp, LocalMiuixCornerScale.current)
    val colors = if (primary) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors()
    val interaction = remember { MutableInteractionSource() }
    TextButton(
        text = text,
        onClick = onClick,
        modifier = modifier.suixingPressScale(interaction, enabled = enabled, pressedScale = 0.95f),
        enabled = enabled,
        cornerRadius = corner,
        colors = colors,
        interactionSource = interaction,
    )
}

@Composable
internal fun MiuixCompactTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = SettingsStyle.fieldText,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    prefix: (@Composable () -> Unit)? = null,
    suffix: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    interactionSource: MutableInteractionSource? = null,
) {
    val interactions = interactionSource ?: remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val dark = com.suixing.agent.ui.theme.LocalDarkTheme.current
    val multiline = !singleLine && minLines > 1
    val scheme = MiuixTheme.colorScheme
    val styles = MiuixTheme.textStyles
    val corner = miuixScaledCorner(12.dp, LocalMiuixCornerScale.current)
    val shape = remember(corner) { RoundedCornerShape(corner) }
    val textColor = when {
        !enabled -> scheme.disabledOnSurface
        isError -> scheme.error
        else -> scheme.onSurface
    }
    val containerColor = remember(
        enabled, isError, dark,
        scheme.disabledSecondary, scheme.errorContainer, scheme.secondaryContainer, scheme.onSurface,
    ) {
        when {
            !enabled -> androidx.compose.ui.graphics.lerp(
                scheme.disabledSecondary,
                scheme.onSurface,
                if (dark) 0.05f else 0.04f,
            )
            isError -> scheme.errorContainer
            else -> androidx.compose.ui.graphics.lerp(
                scheme.secondaryContainer,
                scheme.onSurface,
                if (dark) 0.03f else 0.035f,
            )
        }
    }
    val unfocusedBorderColor = remember(enabled, dark, scheme.onSurface) {
        scheme.onSurface.copy(
            alpha = when {
                !enabled -> 0.06f
                dark -> 0.12f
                else -> 0.10f
            },
        )
    }
    val borderColor = when {
        isError -> scheme.error
        focused -> scheme.primary
        else -> unfocusedBorderColor
    }
    val borderWidth = if (focused || isError) 1.dp else 0.5.dp
    val labelColor = when {
        isError -> scheme.error
        focused -> scheme.primary
        else -> scheme.onSurfaceVariantSummary
    }
    val secondaryTextColor = if (isError) scheme.error else scheme.onSurfaceVariantSummary
    val labelStyle = remember(styles.footnote1, labelColor) {
        styles.footnote1.copy(
            color = labelColor,
            fontWeight = FontWeight.Medium,
        )
    }
    val resolvedTextColor = if (textStyle.color == Color.Unspecified) textColor else textStyle.color
    val mergedTextStyle = remember(textStyle, resolvedTextColor) {
        textStyle.merge(TextStyle(color = resolvedTextColor))
    }
    val affixStyle = remember(textStyle, scheme.onSurfaceVariantSummary) {
        textStyle.copy(color = scheme.onSurfaceVariantSummary)
    }
    val placeholderColor = remember(scheme.onSurfaceVariantSummary) {
        scheme.onSurfaceVariantSummary.copy(alpha = 0.72f)
    }
    val placeholderStyle = remember(textStyle, placeholderColor) {
        textStyle.copy(color = placeholderColor)
    }
    val supportingStyle = remember(styles.footnote1, secondaryTextColor) {
        styles.footnote1.copy(color = secondaryTextColor)
    }
    val borderStroke = remember(borderWidth, borderColor) {
        if (borderWidth > 0.dp) BorderStroke(borderWidth, borderColor) else null
    }
    val cursorColor = if (isError) scheme.error else scheme.primary
    val cursorBrush = remember(cursorColor) { SolidColor(cursorColor) }
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            if (isError) error("输入内容有误")
        },
    ) {
        if (label != null) {
            ProvideTextStyle(labelStyle) {
                ProvideDualContentColor(labelColor) {
                    Box(MiuixFieldLabelPadding) {
                        label()
                    }
                }
            }
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SettingsStyle.ControlHeight),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = mergedTextStyle,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            visualTransformation = visualTransformation,
            interactionSource = interactions,
            cursorBrush = cursorBrush,
            decorationBox = { inner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsStyle.ControlHeight)
                        .clip(shape)
                        .background(containerColor, shape)
                        .then(
                            if (borderStroke != null) {
                                Modifier.border(borderStroke, shape)
                            } else {
                                Modifier
                            },
                        )
                        .padding(
                            start = if (leadingIcon != null) 4.dp else 14.dp,
                            end = if (trailingIcon != null) 4.dp else 14.dp,
                        ),
                    verticalAlignment = if (multiline) Alignment.Top else Alignment.CenterVertically,
                    horizontalArrangement = MiuixFieldRowArrangement,
                ) {
                    if (leadingIcon != null) {
                        ProvideDualContentColor(scheme.onSurfaceVariantActions) {
                            leadingIcon()
                        }
                    }
                    if (prefix != null) {
                        ProvideTextStyle(affixStyle) {
                            ProvideDualContentColor(scheme.onSurfaceVariantSummary) {
                                Box(MiuixFieldTextVerticalPadding) {
                                    prefix()
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .then(MiuixFieldTextVerticalPadding),
                        contentAlignment = if (multiline) Alignment.TopStart else Alignment.CenterStart,
                    ) {
                        if (value.isEmpty() && placeholder != null) {
                            ProvideTextStyle(placeholderStyle) {
                                ProvideDualContentColor(placeholderColor) {
                                    placeholder()
                                }
                            }
                        }
                        inner()
                    }
                    if (suffix != null) {
                        ProvideTextStyle(affixStyle) {
                            ProvideDualContentColor(scheme.onSurfaceVariantSummary) {
                                Box(MiuixFieldTextVerticalPadding) {
                                    suffix()
                                }
                            }
                        }
                    }
                    if (trailingIcon != null) {
                        ProvideDualContentColor(scheme.onSurfaceVariantActions) {
                            trailingIcon()
                        }
                    }
                }
            },
        )
        if (supportingText != null) {
            ProvideTextStyle(supportingStyle) {
                ProvideDualContentColor(secondaryTextColor) {
                    Box(MiuixFieldSupportingPadding) {
                        supportingText()
                    }
                }
            }
        }
    }
}

internal enum class MiuixButtonVariant { Primary, Tonal, Outlined }

@Composable
internal fun MiuixCheckboxControl(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    MiuixCheckbox(
        state = ToggleableState(checked),
        onClick = onCheckedChange?.let { cb -> { cb(!checked) } },
        modifier = modifier,
        enabled = enabled && onCheckedChange != null,
    )
}

@Composable
internal fun MiuixRadioButtonControl(
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    MiuixRadioButton(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled && onClick != null,
    )
}

@Composable
internal fun MiuixButtonControl(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    variant: MiuixButtonVariant = MiuixButtonVariant.Primary,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues? = null,
    containerColor: Color = Color.Unspecified,
    contentColor: Color = Color.Unspecified,
    content: @Composable RowScope.() -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val scaledCorner = miuixScaledCorner(cornerRadius, LocalMiuixCornerScale.current)
    val customColors = containerColor != Color.Unspecified || contentColor != Color.Unspecified
    val colors = when (variant) {
        MiuixButtonVariant.Primary -> if (!customColors) {
            ButtonDefaults.buttonColorsPrimary()
        } else {
            ButtonDefaults.buttonColorsPrimary(
                color = if (containerColor != Color.Unspecified) containerColor else scheme.primary,
                contentColor = if (contentColor != Color.Unspecified) contentColor else scheme.onPrimary,
            )
        }
        MiuixButtonVariant.Tonal -> if (!customColors) {
            ButtonDefaults.buttonColors()
        } else {
            ButtonDefaults.buttonColors(
                color = if (containerColor != Color.Unspecified) containerColor else scheme.secondaryVariant,
                contentColor = if (contentColor != Color.Unspecified) contentColor else scheme.onSecondaryVariant,
            )
        }
        MiuixButtonVariant.Outlined -> {
            val defaultOutlinedBg = remember(scheme.surfaceContainer) {
                scheme.surfaceContainer.copy(alpha = 0.45f)
            }
            ButtonDefaults.buttonColors(
                color = if (containerColor != Color.Unspecified) containerColor else defaultOutlinedBg,
                disabledColor = scheme.disabledSecondaryVariant,
                contentColor = if (contentColor != Color.Unspecified) contentColor else scheme.onBackground,
                disabledContentColor = scheme.disabledOnSecondaryVariant,
            )
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val scaledModifier = modifier.suixingPressScale(interaction, enabled = enabled, pressedScale = 0.96f)
    val resolvedModifier = if (variant == MiuixButtonVariant.Outlined) {
        val borderColor = if (enabled) scheme.outline else scheme.dividerLine
        scaledModifier.squircleBorder(1.dp, borderColor, scaledCorner)
    } else {
        scaledModifier
    }
    Button(
        onClick = onClick,
        modifier = resolvedModifier,
        enabled = enabled,
        cornerRadius = scaledCorner,
        minWidth = ButtonDefaults.MinWidth,
        minHeight = 40.dp,
        colors = colors,
        insideMargin = contentPadding ?: ButtonDefaults.InsideMargin,
        interactionSource = interaction,
    ) {
        ProvideDualContentColor(MiuixLocalContentColor.current) {
            ProvideTextStyle(MiuixTheme.textStyles.button) { content() }
        }
    }
}

private val MiuixChipMinHeightModifier = Modifier.defaultMinSize(minHeight = 32.dp)
private val MiuixChipPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
private val MiuixChipRowSpacing = Arrangement.spacedBy(6.dp)
private val MiuixChipIconModifier = Modifier.size(14.dp)

@Composable
internal fun MiuixFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val scheme = MiuixTheme.colorScheme
    val chipCorner = miuixScaledCorner(10.dp, LocalMiuixCornerScale.current)
    val shape = remember(chipCorner) { RoundedCornerShape(chipCorner) }
    val selectedBg = remember(scheme.primary) { scheme.primary.copy(alpha = 0.14f) }
    val bgState = animateColorAsState(
        targetValue = if (selected) selectedBg else scheme.secondaryVariant,
        animationSpec = SuixingMotion.ColorTween,
        label = "miuixChipBg",
    )
    val targetFg = when {
        !enabled -> scheme.disabledOnSecondaryVariant
        selected -> scheme.primary
        else -> scheme.onSecondaryVariant
    }
    val fgState = animateColorAsState(
        targetValue = targetFg,
        animationSpec = SuixingMotion.ColorTween,
        label = "miuixChipFg",
    )
    val targetBorderColor = remember(selected, enabled, scheme.primary) {
        if (selected) scheme.primary.copy(alpha = if (enabled) 0.55f else 0.25f) else Color.Transparent
    }
    val borderColorState = animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = SuixingMotion.ColorTween,
        label = "miuixChipBorder",
    )
    val baseFootnoteStyle = MiuixTheme.textStyles.footnote1
    Row(
        modifier = modifier
            .then(MiuixChipMinHeightModifier)
            .clip(shape)
            .drawWithCache {
                val radiusPx = chipCorner.toPx()
                val cornerRadius = CornerRadius(radiusPx, radiusPx)
                val strokePx = 1.dp.toPx()
                val inset = strokePx * 0.5f
                val strokeSize = Size(
                    (size.width - strokePx).coerceAtLeast(0f),
                    (size.height - strokePx).coerceAtLeast(0f),
                )
                val strokeCorner = CornerRadius((radiusPx - inset).coerceAtLeast(0f))
                val strokeStyle = Stroke(width = strokePx)
                onDrawBehind {
                    drawRoundRect(color = bgState.value, cornerRadius = cornerRadius)
                    val borderCol = borderColorState.value
                    if (borderCol.alpha > 0f) {
                        drawRoundRect(
                            color = borderCol,
                            topLeft = Offset(inset, inset),
                            size = strokeSize,
                            cornerRadius = strokeCorner,
                            style = strokeStyle,
                        )
                    }
                }
            }
            .clickable(
                interactionSource = null,
                indication = androidx.compose.foundation.LocalIndication.current,
                enabled = enabled,
                role = Role.Checkbox,
                onClick = onClick,
            )
            .semantics { this.selected = selected }
            .then(MiuixChipPaddingModifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = MiuixChipRowSpacing,
    ) {
        MiuixFilterChipContent(
            selected = selected,
            fgState = fgState,
            baseStyle = baseFootnoteStyle,
            label = label,
        )
    }
}

@Composable
private fun MiuixFilterChipContent(
    selected: Boolean,
    fgState: androidx.compose.runtime.State<Color>,
    baseStyle: TextStyle,
    label: @Composable () -> Unit,
) {
    val fg = fgState.value
    val labelStyle = remember(baseStyle, fg) {
        baseStyle.merge(TextStyle(color = fg))
    }
    AnimatedVisibility(
        visible = selected,
        enter = MiuixChipCheckEnter,
        exit = MiuixChipCheckExit,
        label = "miuixChipCheck",
    ) {
        Icon(
            imageVector = MiuixSymbolCheck,
            contentDescription = null,
            tint = fg,
            modifier = MiuixChipIconModifier,
        )
    }
    ProvideDualContentColor(fg) {
        ProvideTextStyle(labelStyle) {
            label()
        }
    }
}

@Composable
internal fun MiuixLinearProgressControl(
    progress: (() -> Float)? = null,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    trackColor: Color = Color.Unspecified,
    height: Dp = 6.dp,
) {
    val scheme = MiuixTheme.colorScheme
    val colors = if (color == Color.Unspecified && trackColor == Color.Unspecified) {
        ProgressIndicatorDefaults.progressIndicatorColors()
    } else {
        ProgressIndicatorDefaults.progressIndicatorColors(
            foregroundColor = if (color != Color.Unspecified) color else scheme.primary,
            backgroundColor = if (trackColor != Color.Unspecified) trackColor else scheme.secondaryContainer,
        )
    }
    MiuixLinearProgressIndicator(
        modifier = modifier,
        progress = progress?.invoke()?.coerceIn(0f, 1f),
        colors = colors,
        height = height,
    )
}

@Composable
internal fun MiuixCircularProgressControl(
    modifier: Modifier = Modifier,
    progress: (() -> Float)? = null,
    color: Color = Color.Unspecified,
    trackColor: Color = Color.Unspecified,
    strokeWidth: Dp = 2.dp,
    size: Dp = 20.dp,
) {
    val scheme = MiuixTheme.colorScheme
    val colors = if (color == Color.Unspecified && trackColor == Color.Unspecified) {
        ProgressIndicatorDefaults.progressIndicatorColors()
    } else {
        ProgressIndicatorDefaults.progressIndicatorColors(
            foregroundColor = if (color != Color.Unspecified) color else scheme.primary,
            backgroundColor = if (trackColor != Color.Unspecified) trackColor else scheme.secondaryContainer,
        )
    }
    MiuixCircularProgressIndicator(
        modifier = modifier,
        progress = progress?.invoke()?.coerceIn(0f, 1f),
        colors = colors,
        strokeWidth = strokeWidth,
        size = size,
    )
}

@Composable
internal fun MiuixHorizontalDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = DividerDefaults.Thickness,
    color: Color = Color.Unspecified,
) {
    MiuixHorizontalDividerRaw(
        modifier = modifier,
        thickness = if (thickness == Dp.Unspecified) DividerDefaults.Thickness else thickness,
        color = color.takeOrElse { MiuixTheme.colorScheme.dividerLine },
    )
}

@Composable
internal fun MiuixSurfaceContainer(
    modifier: Modifier = Modifier,
    shape: Shape = rememberMiuixDefaultSurfaceShape(),
    color: Color = Color.Unspecified,
    contentColor: Color = Color.Unspecified,
    border: BorderStroke? = null,
    shadowElevation: Dp = 0.dp,
    onClick: (() -> Unit)? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val resolvedColor = color.takeOrElse { scheme.surfaceContainer }
    val resolvedContent = contentColor.takeOrElse { scheme.onSurface }
    if (onClick == null) {
        MiuixSurface(
            modifier = modifier,
            shape = shape,
            color = resolvedColor,
            contentColor = resolvedContent,
            border = border,
            shadowElevation = shadowElevation,
        ) {
            ProvideDualContentColor(resolvedContent, content)
        }
    } else {
        MiuixSurface(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            color = resolvedColor,
            contentColor = resolvedContent,
            border = border,
            shadowElevation = shadowElevation,
            interactionSource = interactionSource,
        ) {
            ProvideDualContentColor(resolvedContent, content)
        }
    }
}

@Composable
internal fun MiuixLevelSlider(
    levelIndex: Int,
    levels: Int,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val last = (levels - 1).coerceAtLeast(1)
    var dragging by remember { mutableStateOf(false) }
    var localValue by remember(levels) { mutableFloatStateOf(levelIndex.coerceIn(0, last).toFloat()) }
    val currentLevel by rememberUpdatedState(levelIndex.coerceIn(0, last))
    val currentOnChange by rememberUpdatedState(onChange)
    LaunchedEffect(levelIndex, levels) {
        if (!dragging) localValue = currentLevel.toFloat()
    }
    MiuixSettingsSlider(
        value = localValue,
        range = 0f..last.toFloat(),
        steps = levelSliderStepCount(levels),
        onValueChange = { next ->
            dragging = true
            localValue = next
            val picked = levelSliderIndexFromValue(next, levels)
            if (picked != currentLevel) currentOnChange(picked)
        },
        onValueChangeFinished = {
            dragging = false
            localValue = currentLevel.toFloat()
        },
        modifier = modifier.fillMaxWidth(),
        showKeyPoints = levels >= 2,
    )
}

@Composable
internal fun MiuixMenuItemRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    selected: Boolean = false,
    iconModifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = MiuixMenuItemRowBaseModifier
            .semantics { this.selected = selected }
            .menuRippleClickable(onClick = onClick)
            .then(MiuixMenuItemRowEndPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) scheme.primary else scheme.onSurfaceContainerVariant,
            modifier = PopupIconModifier.then(iconModifier),
        )
        Spacer(PopupIconGap)
        val itemBase = MaterialTheme.typography.bodyMedium
        val itemStyle = remember(itemBase, selected) {
            itemBase.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
        Text(
            text = label,
            style = itemStyle,
            color = if (selected) scheme.primary else scheme.onSurfaceContainer,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Spacer(PopupIconGap)
            Icon(
                imageVector = MiuixSymbolCheck,
                contentDescription = "已选中",
                tint = scheme.primary,
                modifier = PopupIconModifier,
            )
        }
    }
}

@Composable
internal fun MiuixMenuRippleTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val corner = miuixScaledCorner(12.dp, LocalMiuixCornerScale.current)
    val shape = remember(corner) { RoundedCornerShape(corner) }
    val feedback = rememberMenuRippleItem(shape)
    val interaction = feedback?.interactionSource ?: remember { MutableInteractionSource() }
    val indication = if (feedback == null) LocalIndication.current else null
    val scheme = MiuixTheme.colorScheme
    val ink = if (enabled) scheme.primary else scheme.disabledOnSurface
    Row(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
            .menuRipplePosition(feedback)
            .let { if (feedback == null) it.clip(shape) else it }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interaction,
                indication = indication,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        ProvideDualContentColor(ink) {
            ProvideTextStyle(MiuixTheme.textStyles.button) {
                content()
            }
        }
    }
}

@Composable
internal fun MiuixMenuRippleSurface(
    onClick: () -> Unit,
    shape: Shape,
    color: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val feedback = rememberMenuRippleItem(shape)
    val resolvedColor = color.takeOrElse { MiuixTheme.colorScheme.surfaceContainer }
    val contentColor = MiuixTheme.colorScheme.onSurface
    if (feedback != null) {
        MiuixSurface(
            onClick = onClick,
            modifier = modifier.menuRipplePosition(feedback),
            shape = shape,
            color = resolvedColor,
            contentColor = contentColor,
            interactionSource = feedback.interactionSource,
            indication = null,
        ) {
            ProvideDualContentColor(contentColor, content)
        }
    } else {
        MiuixSurface(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            color = resolvedColor,
            contentColor = contentColor,
        ) {
            ProvideDualContentColor(contentColor, content)
        }
    }
}

package com.suixing.agent.ui.chat

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.LocalGlassMenu
import com.suixing.agent.ui.components.MIUIX_MENU_CONTAINER_VERTICAL_PADDING_DP
import com.suixing.agent.ui.components.MenuRippleHost
import com.suixing.agent.ui.components.MiuixGlassFloatingCard
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.components.bottomInsetPadding
import com.suixing.agent.ui.components.resolvedPopupCardCornerDp
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalMiuixGlass
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.miuixScaledCorner
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.suixing.agent.R
import com.suixing.agent.agent.StreamStats
import com.suixing.agent.ui.chat.GenerationSheet
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.MENU_EXIT_MS
import com.suixing.agent.ui.components.MenuItemRow
import com.suixing.agent.ui.components.menuRippleClickable
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.Goal
import com.suixing.agent.data.GoalStatus
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.Tps
import com.suixing.agent.data.TODO_IN_PROGRESS
import com.suixing.agent.data.TodoItem
import com.suixing.agent.data.label
import com.suixing.agent.ui.components.CircleActionButton
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.theme.LocalDarkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.util.Locale
import androidx.compose.runtime.mutableFloatStateOf

/**
 * 输入框上方的斜杠命令候选浮层，以及它自己的三条动画规格。
 *
 * 进出场统一使用纯 GPU graphicsLayer 变换（fade + scale anchored at bottom），
 * 避免 expandVertically / shrinkVertically 逐帧改布局高度导致 Popup 窗口每帧触发
 * `WindowManager.updateViewLayout` 跨进程重排掉帧。
 */
internal val SLASH_POPUP_ENTER = fadeIn(tween(180, easing = FastOutSlowInEasing)) +
    scaleIn(
        tween(180, easing = FastOutSlowInEasing),
        initialScale = 0.94f,
        transformOrigin = TransformOrigin(0.5f, 1f),
    )
internal val SLASH_POPUP_EXIT = fadeOut(tween(90, easing = FastOutLinearInEasing)) +
    scaleOut(
        tween(120, easing = FastOutSlowInEasing),
        targetScale = 0.94f,
        transformOrigin = TransformOrigin(0.5f, 1f),
    )
internal val SLASH_POPUP_RESIZE = tween<IntSize>(180, easing = FastOutSlowInEasing)

private val SlashGlassEnter = fadeIn(tween(150, easing = FastOutSlowInEasing)) +
    scaleIn(
        tween(180, easing = FastOutSlowInEasing),
        initialScale = 0.92f,
        transformOrigin = TransformOrigin(0.5f, 1f),
    )
private val SlashGlassExit = fadeOut(tween(100, easing = FastOutLinearInEasing)) +
    scaleOut(
        tween(120, easing = FastOutSlowInEasing),
        targetScale = 0.94f,
        transformOrigin = TransformOrigin(0.5f, 1f),
    )

private val SlashPopupHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SlashPopupProperties = PopupProperties(focusable = false)
private val DefaultSlashLabel: (String) -> String = { "/$it" }

/**
 * Manages the popup window lifetime and cold-open frame deferral:
 * - On cold open, mounts the popup window first and waits two frames before flipping
 *   [MutableTransitionState.targetState] to `true`, so `WindowManager.addView` / root
 *   `LayerBackdrop` attach (Frame 1) and initial measure/upload/scene-record (Frame 2)
 *   do not collide with the first frames of the enter animation.
 * - On rapid reopen during an active exit, reverses immediately without waiting.
 */
@Composable
internal fun rememberSlashPopupTransition(visible: Boolean): Pair<MutableTransitionState<Boolean>, Boolean> {
    val visibility = remember { MutableTransitionState(false) }
    var keepMounted by remember { mutableStateOf(visible) }
    LaunchedEffect(visible) {
        if (visible) {
            val cold = !keepMounted && !visibility.currentState && !visibility.targetState
            keepMounted = true
            if (cold) {
                // Frame 1 mounts the popup window / attaches LayerBackdropNode; Frame 2 finishes
                // initial measure/upload (or backdrop scene record) before the enter curve starts.
                withFrameNanos { }
                withFrameNanos { }
            }
            visibility.targetState = true
        } else {
            visibility.targetState = false
            if (visibility.isIdle && !visibility.currentState) {
                keepMounted = false
            }
        }
    }
    val animationActive = !(visibility.isIdle && !visibility.currentState && !visibility.targetState)
    LaunchedEffect(visible, animationActive) {
        if (!visible && !animationActive && keepMounted) {
            keepMounted = false
        }
    }
    val active = visible || keepMounted || animationActive
    return visibility to active
}

/**
 * The candidate card opens slightly upward from its bottom edge in its own window. Filtering
 * clears the outgoing text early while height settles; the window uses [popupPositionProvider].
 * [lastItems] stays visible while the whole popup exits, with its actions disabled.
 */
@Composable
internal fun SlashSuggestionPopup(
    visible: Boolean,
    items: List<Pair<String, String>>,
    onPick: (String) -> Unit,
    popupPositionProvider: PopupPositionProvider,
    width: Dp,
    labelForItem: (String) -> String = DefaultSlashLabel,
) {
    // Keep the transition state across rapid query changes. AnimatedVisibility retargets from its
    // current values when the user clears and retypes, then removes the popup after exit completes.
    val (visibility, active) = rememberSlashPopupTransition(visible)
    var lastItems by remember { mutableStateOf(items) }
    SideEffect {
        if (items.isNotEmpty()) lastItems = items
    }
    val useGlass = LocalMiuixGlass.current
    val listWidthModifier = remember(width) { Modifier.width(width) }
    val body: @Composable () -> Unit = {
        AnimatedVisibility(
            visibleState = visibility,
            modifier = SlashPopupHighFrameRateModifier,
            enter = if (useGlass) SlashGlassEnter else SLASH_POPUP_ENTER,
            exit = if (useGlass) SlashGlassExit else SLASH_POPUP_EXIT,
        ) {
            SlashSuggestionList(
                items = if (visible) items else lastItems,
                onPick = onPick,
                interactive = visible,
                modifier = listWidthModifier,
                labelForItem = labelForItem,
            )
        }
    }
    if (useGlass) {
        com.suixing.agent.ui.components.MiuixGlassFloatingPopup(
            active = active,
            popupPositionProvider = popupPositionProvider,
            content = body,
        )
        return
    }
    if (!active) return
    Popup(
        popupPositionProvider = popupPositionProvider,
        properties = SlashPopupProperties,
        content = body,
    )
}

private val SlashContentTransition: AnimatedContentTransitionScope<List<Pair<String, String>>>.() -> ContentTransform = {
    (fadeIn(tween(130, delayMillis = 40, easing = LinearOutSlowInEasing)) togetherWith
        fadeOut(tween(60, easing = FastOutLinearInEasing))).using(
        SizeTransform(clip = true, sizeAnimationSpec = { _, _ -> SLASH_POPUP_RESIZE }),
    )
}

/** One content/size transition inside the Surface, so its border follows the animated height. */
@Composable
internal fun AnimatedSlashSuggestions(
    transition: Transition<List<Pair<String, String>>>,
    interactive: Boolean,
    content: @Composable (List<Pair<String, String>>, Boolean) -> Unit,
) {
    val selectable = rememberUpdatedState(transition.targetState.takeIf { interactive })
    transition.AnimatedContent(
        contentAlignment = Alignment.BottomStart,
        transitionSpec = SlashContentTransition,
    ) { shown ->
        content(shown, shown == selectable.value)
    }
}

private val SlashListShape = RoundedCornerShape(14.dp)
private val DisabledSemanticsModifier = Modifier.clearAndSetSemantics { }
private val SlashListScrollBoundsModifier = Modifier
    .heightIn(max = 280.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val SlashLabelWidthModifier = Modifier.widthIn(max = 140.dp)
private val SlashItemSpacerModifier = Modifier.width(10.dp)
private val SlashMaterialItemBaseModifier = Modifier.fillMaxWidth()
private val SlashMaterialItemPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)

/**
 * The commands matching what has been typed; tapping one fills in `/<name> `.
 *
 * Drawn in a popup window, so it cannot `fillMaxWidth()` — a popup's content measures against the
 * window, not against the field. The caller passes the width it wants.
 */
@Composable
private fun SlashSuggestionList(
    items: List<Pair<String, String>>,
    onPick: (String) -> Unit,
    interactive: Boolean,
    modifier: Modifier = Modifier,
    labelForItem: (String) -> String = DefaultSlashLabel,
) {
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val useGlass = LocalMiuixGlass.current
    val labelStyle = if (useMiuix) MiuixTheme.textStyles.body2 else MaterialTheme.typography.labelLarge
    val descriptionStyle = if (useMiuix) MiuixTheme.textStyles.footnote1 else MaterialTheme.typography.bodySmall
    val labelColor = if (useMiuix) MiuixTheme.colorScheme.primary else scheme.primary
    val descriptionColor = if (useMiuix) MiuixTheme.colorScheme.onSurfaceVariantSummary else scheme.onSurfaceVariant
    val verticalPadding = when {
        useGlass -> GlassPopupDefaults.ContentPaddingVertical
        useMiuix -> MIUIX_MENU_CONTAINER_VERTICAL_PADDING_DP.dp
        else -> 4.dp
    }
    val listPaddingModifier = remember(verticalPadding) { Modifier.padding(vertical = verticalPadding) }
    val listContent: @Composable () -> Unit = {
        val transition = updateTransition(items, label = "slash-suggestions")
        AnimatedSlashSuggestions(transition, interactive) { shown, enabled ->
            val scrollState = rememberScrollState()
            val columnModifier = remember(enabled, scrollState, listPaddingModifier) {
                (if (enabled) SlashListScrollBoundsModifier else DisabledSemanticsModifier.then(SlashListScrollBoundsModifier))
                    .verticalScroll(scrollState, enabled = enabled)
                    .then(listPaddingModifier)
            }
            Column(columnModifier) {
                for (index in shown.indices) {
                    val (name, description) = shown[index]
                    key(name) {
                        SlashSuggestionRow(
                            name = name,
                            description = description,
                            enabled = enabled,
                            useMiuix = useMiuix,
                            onPick = onPick,
                            labelForItem = labelForItem,
                            labelStyle = labelStyle,
                            descriptionStyle = descriptionStyle,
                            labelColor = labelColor,
                            descriptionColor = descriptionColor,
                        )
                    }
                }
            }
        }
    }
    val panelModifier = remember(modifier, interactive) {
        if (interactive) modifier else modifier.then(DisabledSemanticsModifier)
    }
    when {
        useGlass -> {
            val corner = miuixScaledCorner(resolvedPopupCardCornerDp(useMiuix, useGlass), LocalMiuixCornerScale.current)
            MiuixGlassFloatingCard(cornerRadius = corner, modifier = panelModifier) {
                CompositionLocalProvider(LocalGlassMenu provides true, content = listContent)
            }
        }
        useMiuix -> {
            val corner = miuixScaledCorner(resolvedPopupCardCornerDp(useMiuix, useGlass), LocalMiuixCornerScale.current)
            MiuixSurfaceContainer(
                modifier = panelModifier,
                shape = remember(corner) { RoundedCornerShape(corner) },
                content = listContent,
            )
        }
        else -> Surface(
            modifier = panelModifier,
            shape = SlashListShape,
            color = scheme.surfaceContainer,
            border = remember(scheme.outlineVariant) { BorderStroke(1.dp, scheme.outlineVariant) },
        ) {
            MenuRippleHost(content = listContent)
        }
    }
}

@Composable
private fun SlashSuggestionRow(
    name: String,
    description: String,
    enabled: Boolean,
    useMiuix: Boolean,
    onPick: (String) -> Unit,
    labelForItem: (String) -> String,
    labelStyle: TextStyle,
    descriptionStyle: TextStyle,
    labelColor: Color,
    descriptionColor: Color,
) {
    val onPickItem = remember(name, onPick) { { onPick(name) } }
    val text: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = labelForItem(name),
                style = labelStyle,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = SlashLabelWidthModifier,
            )
            Spacer(SlashItemSpacerModifier)
            Text(
                text = description,
                style = descriptionStyle,
                color = descriptionColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (useMiuix) {
        ActionMenuItem(text = text, enabled = enabled, onClick = onPickItem)
    } else {
        Box(
            SlashMaterialItemBaseModifier
                .menuRippleClickable(enabled = enabled, onClick = onPickItem)
                .then(SlashMaterialItemPaddingModifier),
        ) { text() }
    }
}

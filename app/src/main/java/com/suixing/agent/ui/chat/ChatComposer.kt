package com.suixing.agent.ui.chat

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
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
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.PopupListIconOffset
import com.suixing.agent.ui.components.PopupListPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.drawer.drawerScrollPriority
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.layout.Layout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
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
import com.suixing.agent.ui.components.CircleActionContentButton
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.theme.LocalDarkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.util.Locale
import androidx.compose.runtime.mutableFloatStateOf

/** The composer's status line: plain 13sp text with no container of its own. */
@Composable
internal fun statusLineStyle(): TextStyle = MaterialTheme.typography.labelMedium

/** The margin a popup keeps from the window's own edges. */
internal val POPUP_EDGE = 8.dp

/** Minimum upward finger travel (px) that cancels auto-follow. */
internal const val CANCEL_FOLLOW_PX = 4f

/** Maximum single-frame drift (px) treated as content growth rather than user scroll. */
internal const val USER_SCROLL_PX = 200

/** Breathing margin between popups and window edges. */
internal val POPUP_EDGE_AIR = 16.dp

/** Right-edge inset for the context ring popup. */
internal val RING_POPUP_EDGE = 12.dp

/**
 * A popup's width cap: the width it wants, never wider than the window it opens in.
 *
 * [windowWidth] is `screenWidthDp`, the window's own width — in split screen the display's width
 * would hand a card a size the window does not have. A card wider than its window is a card whose
 * right half is off the screen: the model sheet's 340dp needs a 356dp window to fit.
 */
internal fun popupCap(nominal: Dp, windowWidth: Dp): Dp = minOf(nominal, windowWidth - POPUP_EDGE_AIR * 2)

/**
 * How far a popup anchored at [anchorLeft] has to move to stay inside the window.
 *
 * The card is [width] wide and opens to the right of its anchor, so only its left edge can be
 * moved; [edgePx] of air is kept on both sides. The same rule the model sheet's own nudge uses,
 * shared here so the card hung off the row's left end obeys it too.
 */
internal fun popupNudge(anchorLeft: Float, width: Int, windowPx: Float, edgePx: Float): Float {
    if (width <= 0 || anchorLeft == 0f) return 0f
    val left = anchorLeft.coerceIn(edgePx, (windowPx - edgePx - width).coerceAtLeast(edgePx))
    return left - anchorLeft
}

/** Position action menus from current layout bounds without publishing coordinates to composition. */
@Immutable
internal class ComposerMenuPositionProvider(
    private val edgePx: Float,
    private val offsetYPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val nudge = popupNudge(anchorBounds.left.toFloat(), popupContentSize.width,
            windowSize.width.toFloat(), edgePx).roundToInt()
        return anchorBounds.topLeft +
            Alignment.BottomStart.align(IntSize.Zero, anchorBounds.size, layoutDirection) -
            Alignment.BottomStart.align(IntSize.Zero, popupContentSize, layoutDirection) +
            IntOffset(if (layoutDirection == LayoutDirection.Ltr) nudge else -nudge, offsetYPx)
    }
}

/**
 * Where the slash-command candidates hang, in window coordinates: [gapPx] above the field's own
 * top edge, inset [insetPx] inside that field so the card reads as belonging to it (the same inset
 * the queue rows use).
 *
 * The field is the anchor, so its width is already inside the window; the two clamps only matter
 * for the vertical one — a tall field (five lines, attachments, queued rows) can leave less room
 * above it than the card needs, and a card that runs off the top of the screen is a card whose
 * first rows cannot be read. It then covers the field instead, which is still usable.
 */
internal fun slashPopupOffset(
    anchor: IntRect,
    windowWidth: Int,
    popupSize: IntSize,
    insetPx: Int,
    gapPx: Int,
): IntOffset {
    val x = (anchor.left + insetPx).coerceIn(
        insetPx,
        (windowWidth - insetPx - popupSize.width).coerceAtLeast(insetPx),
    )
    val y = (anchor.top - popupSize.height - gapPx).coerceAtLeast(insetPx)
    return IntOffset(x, y)
}

/** 附件与正文的合流（用户：「文件的注入不生效，随对话发出就消失了」）。 */
internal fun withAttachment(attachments: List<Attachment>, text: String): Pair<String, List<String>> {
    if (attachments.isEmpty()) return text to emptyList()
    var bodyBuilder: StringBuilder? = null
    var hasPath = false
    var images: ArrayList<String>? = null
    for (index in attachments.indices) {
        val item = attachments[index]
        val filePath = item.filePath
        if (filePath != null) {
            val sb = bodyBuilder ?: StringBuilder().also {
                if (text.isNotBlank()) it.append(text.trimEnd()).append("\n\n")
                bodyBuilder = it
            }
            if (hasPath) sb.append('\n') else hasPath = true
            sb.append("［附件文件］").append(filePath)
        }
        if (item.base64.isNotEmpty()) {
            val target = images ?: ArrayList<String>(attachments.size).also { images = it }
            target.add(item.base64)
        }
    }
    return (bodyBuilder?.toString() ?: text) to (images ?: emptyList())
}



@Composable
internal fun BlinkingCursor() {
    // Step between 2 alpha levels every 480ms (~2 redraws/s) instead of 120Hz infinite tween.
    val cursorAlpha = remember { mutableFloatStateOf(1f) }
    var visible by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, visible) {
        if (!visible) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(480)
                cursorAlpha.floatValue = if (cursorAlpha.floatValue > 0.5f) 0.15f else 1f
            }
        }
    }
    val body = MaterialTheme.typography.bodyMedium
    val density = LocalDensity.current
    val primary = MaterialTheme.colorScheme.primary
    val onVisibility = remember { { isVisible: Boolean -> visible = isVisible } }
    val cursorModifier = remember(density, body, primary, cursorAlpha) {
        val lineHeight = with(density) { (body.fontSize.value * 1.4f).sp.toDp() }
        Modifier
            .width(1.5.dp)
            .height(lineHeight)
            .onVisibilityChanged(minFractionVisible = 0f, callback = onVisibility)
            .graphicsLayer { alpha = cursorAlpha.floatValue }
            .background(
                color = primary,
                shape = BlinkingCursorShape,
            )
    }
    Box(modifier = cursorModifier)
}

private val BlinkingCursorShape = RoundedCornerShape(1.dp)
private val ComposerShadowBlack25 = Color.Black.copy(alpha = 0.25f)

/**
 * The live run's progress line: the engine's own sentence, plus how long the run has been
 * going. The clock lives in here — one tick a second re-composes this caption and nothing
 * else, and the elapsed time is read off the wall clock on each tick, so a line that is
 * re-created (a switch away and back) still shows the true time rather than restarting.
 */
/**
 * 把内容上移 [amount] 吃进列表间距（spacedBy 的 16dp）里，布局高度同步减掉这一段 ——
 * 「无气泡时状态行的上间隙」要从 16 压到 10 的那 6dp 就从这里来。
 *
 * 不用负 padding：`Modifier.padding` 收负值不可靠（supervisor 指出会抛异常）。这里只依赖两件
 * 官方且极常见的行为：子节点可以放在负坐标（`Modifier.offset` 同源的 place），以及布局尺寸非负
 * （[amount] 与高度差都 coerce 到 ≥0，不会量出负尺寸）。
 */
internal fun Modifier.liftIntoGap(amount: Dp): Modifier = layout { measurable, constraints ->
    val lift = amount.roundToPx().coerceAtLeast(0)
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - lift).coerceAtLeast(0)) {
        placeable.place(0, -lift)
    }
}

@Composable
internal fun RunStatusLine(
    text: String,
    /** When the run began, or 0 while the effect that records it has yet to run. */
    startedAt: Long,
    /** False for the compression note: that is a fact, not a progress bar. */
    timed: Boolean,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    elapsed: androidx.compose.runtime.State<Long>? = null,
) {
    val clock = elapsed ?: rememberRunElapsed(startedAt, timed)
    val caption = if (!timed) text else "$text，用时 ${formatRunElapsed(clock.value)}"
    Text(
        text = caption,
        style = statusLineStyle(),
        color = color,
        // 不截断（用户：「错误的提示要显示全」）。重试/失败那行是这条状态线写的（VM 的
        // Retrying/Failed 分支），一行省略号会把「服务器限流（429），用…」的后半句吃掉，
        // 而那一半正是用户要读的原因。允许换行；它本来就短，只有失败原因会长。
        modifier = modifier,
    )
}

@Composable
internal fun TimeLabel(timestamp: Long) {
    // The string only changes when the clock crosses the 24h boundary, not on every
    // recomposition of a history row. The formatter's Date/buffer still allocates.
    val text = remember(timestamp) { formatTime(timestamp) }
    val labelSmall = MaterialTheme.typography.labelSmall
    val timeStyle = remember(labelSmall) { labelSmall.copy(lineHeight = 12.sp) }
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        // The label's distance from its bubble is decided by the caller (3dp inside the
        // item's Column); this only tightens the text's own line box, so the glyphs sit
        // closer to the top of their slot than labelSmall's 16sp box would put them.
        style = timeStyle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

private val ComposerPillShape = RoundedCornerShape(24.dp)
private val ComposerFieldPlatformStyle = PlatformTextStyle(includeFontPadding = false)
private val ComposerFieldLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
    mode = LineHeightStyle.Mode.Fixed,
)
private val FileReferenceLabelProvider: (String) -> String = ::fileReferenceLabel

@Stable
private class ComposerOverlayState {
    var menuOpen by mutableStateOf(false)
    var sheetOpen by mutableStateOf(false)
    var approvalOpen by mutableStateOf(false)

    val openMenu: () -> Unit = {
        sheetOpen = false
        approvalOpen = false
        menuOpen = true
    }
    val closeMenu: () -> Unit = { menuOpen = false }
    val openApproval: () -> Unit = {
        menuOpen = false
        sheetOpen = false
        approvalOpen = true
    }
    val closeApproval: () -> Unit = { approvalOpen = false }
    val openSheet: () -> Unit = {
        menuOpen = false
        approvalOpen = false
        sheetOpen = true
    }
    val closeSheet: () -> Unit = { sheetOpen = false }
    val closeAll: () -> Unit = {
        menuOpen = false
        sheetOpen = false
        approvalOpen = false
    }
}

@Stable
private class ComposerFieldState(initial: TextFieldValue) {
    var value by mutableStateOf(initial)
    val lines = mutableIntStateOf(1)
}

@Composable
private fun ComposerOverlayScrimHost(
    overlayState: ComposerOverlayState,
    useMiuix: Boolean,
    useGlass: Boolean,
    onPrefetchWindows: () -> Unit,
) {
    val menuOpen = overlayState.menuOpen
    val sheetOpen = overlayState.sheetOpen
    val approvalOpen = overlayState.approvalOpen
    if (sheetOpen) {
        LaunchedEffect(onPrefetchWindows) {
            withFrameNanos { }
            onPrefetchWindows()
        }
    }
    // Focus-less popups preserve IME height; outside taps and BACK are caught by this non-focusable scrim + BackHandler.
    val anyCardOpen = menuOpen || sheetOpen || approvalOpen
    val menuCardScrimOpen = com.suixing.agent.ui.components.resolveGlassCardScrimOpen(
        useMiuix = useMiuix,
        useGlass = useGlass,
        sheetOpen = sheetOpen,
        menuOpen = menuOpen,
        approvalOpen = approvalOpen,
    )
    var keepCardScrim by remember { mutableStateOf(false) }
    LaunchedEffect(menuCardScrimOpen) {
        if (menuCardScrimOpen) keepCardScrim = true else {
            delay(MENU_EXIT_MS)
            keepCardScrim = false
        }
    }
    if (menuCardScrimOpen || keepCardScrim) {
        val scrimModifier = remember(overlayState) {
            FullSizeModifier.clickable(
                interactionSource = null,
                indication = null,
                onClick = overlayState.closeAll,
            )
        }
        Popup(properties = ComposerScrimPopupProperties) {
            Box(scrimModifier)
        }
    }
    // Focus-less popups do not receive BACK either: without this the press falls through to
    // the activity and finishes it.
    BackHandler(enabled = anyCardOpen || keepCardScrim, onBack = overlayState.closeAll)
}

private val ComposerScrimPopupProperties = PopupProperties(focusable = false)

@Composable
private fun ComposerSuggestionPopups(
    ctx: android.content.Context,
    fieldState: ComposerFieldState,
    slashTools: List<Pair<String, String>>,
    onInput: (String) -> Unit,
    goalFocus: FocusRequester,
    slashPopup: PopupPositionProvider,
    pillWidthPxState: IntState,
    slashInsetPx: Int,
) {
    val density = LocalDensity.current
    val field = fieldState.value
    val suggestions = remember(slashTools, field.text) {
        slashSuggestions(slashTools, field.text)
    }
    val referenceQuery = remember(field.text, field.selection) {
        if (field.selection.collapsed) activeFileReference(field.text, field.selection.start) else null
    }
    var referenceResults by remember {
        mutableStateOf<Pair<FileReferenceQuery, List<FileReferenceSuggestion>>?>(null)
    }
    val referenceSuggestions = referenceResults?.takeIf { it.first == referenceQuery }?.second.orEmpty()
    LaunchedEffect(ctx, referenceQuery) {
        referenceResults = null
        val query = referenceQuery ?: return@LaunchedEffect
        val suggestionsList = withContext(Dispatchers.IO) {
            fileReferenceSuggestions(com.suixing.agent.tools.workspaceDir(ctx), query.query)
        }
        referenceResults = query to suggestionsList
    }
    val referenceItems = remember(referenceSuggestions) {
        if (referenceSuggestions.isEmpty()) emptyList() else referenceSuggestions.map {
            (it.path + if (it.directory) "/" else "") to
                (if (it.directory) "文件夹 · 点击进入" else it.path)
        }
    }
    val hasSlash = suggestions.isNotEmpty()
    val hasReference = referenceItems.isNotEmpty() && referenceQuery != null
    val pillWidthPx = pillWidthPxState.intValue
    val slashWidth = remember(density, pillWidthPx, slashInsetPx) {
        with(density) { (pillWidthPx - slashInsetPx * 2).coerceAtLeast(0).toDp() }
    }
    val onPickSlash: (String) -> Unit = remember(onInput, goalFocus) {
        { name ->
            onInput("/$name ")
            goalFocus.requestFocus()
        }
    }
    // 候选浮层：独立窗口，画在会话上面，不占布局 —— 敲 `/` 时输入框和转录都不动。
    // focus-less 与这里其它浮层一致：可获焦的窗口会把键盘从输入框手里抢走。
    SlashSuggestionPopup(
        visible = hasSlash,
        items = suggestions,
        onPick = onPickSlash,
        popupPositionProvider = slashPopup,
        width = slashWidth,
    )
    val latestReferenceQuery = rememberUpdatedState(referenceQuery)
    val latestReferenceSuggestions = rememberUpdatedState(referenceSuggestions)
    val onPickReference: (String) -> Unit = remember(fieldState, onInput, goalFocus) {
        { path ->
            val query = latestReferenceQuery.value
            val suggestion = latestReferenceSuggestions.value.firstOrNull {
                it.path + (if (it.directory) "/" else "") == path
            }
            if (query != null && suggestion != null) {
                val (text, cursor) = replaceFileReference(fieldState.value.text, query, suggestion)
                fieldState.value = TextFieldValue(text, TextRange(cursor))
                onInput(text)
                goalFocus.requestFocus()
            }
        }
    }
    SlashSuggestionPopup(
        visible = hasReference,
        items = referenceItems,
        onPick = onPickReference,
        popupPositionProvider = slashPopup,
        width = slashWidth,
        labelForItem = FileReferenceLabelProvider,
    )
}

@Composable
private fun ComposerTextField(
    fieldState: ComposerFieldState,
    latestInput: State<String>,
    onInput: (String) -> Unit,
    fieldTextStyle: TextStyle,
    goalFocus: FocusRequester,
    enterKeySends: Boolean,
    keyboardActions: KeyboardActions,
    onFocused: () -> Unit,
    pendingSteerCount: Int,
    running: Boolean,
    assistantName: String,
) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val field = fieldState.value
    val commandEnd = remember(field.text) { slashTokenEnd(field.text) }
    val commandTint = remember(commandEnd, scheme.primary) {
        FileReferenceTransformation(scheme.primary, commandEnd)
    }
    val fieldStyle = remember(fieldTextStyle, scheme.onSurface) {
        fieldTextStyle.copy(color = scheme.onSurface)
    }
    val placeholderStyle = remember(fieldTextStyle, scheme.onSurfaceVariant) {
        fieldTextStyle.copy(color = scheme.onSurfaceVariant)
    }
    val fieldLineHeightPx = remember(density, fieldTextStyle) {
        with(density) { fieldTextStyle.lineHeight.toPx() }
    }
    val fieldTextMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
    val fieldBaselinePx = remember(fieldTextMeasurer, fieldTextStyle) {
        fieldTextMeasurer.measure("Ag国", style = fieldTextStyle, maxLines = 1).firstBaseline
    }
    val cursorBrush = remember(scheme.primary) { SolidColor(scheme.primary) }
    val keyboardOptions = remember(enterKeySends) {
        KeyboardOptions(
            imeAction = if (enterKeySends) {
                ImeAction.Send
            } else {
                ImeAction.Default
            },
        )
    }
    val fieldModifier = remember(goalFocus, fieldLineHeightPx, fieldBaselinePx, fieldState, onFocused) {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clipToBounds()
            .focusRequester(goalFocus)
            .padding(start = 20.dp, top = 14.dp, end = 20.dp, bottom = 4.dp)
            .composerFieldHeight(fieldLineHeightPx, fieldBaselinePx) { fieldState.lines.intValue }
            // Accessible label is independent of the changing placeholder.
            .semantics { contentDescription = "消息输入框" }
            .onFocusChanged { focus ->
                if (focus.isFocused) onFocused()
            }
    }
    val onFieldChange: (TextFieldValue) -> Unit = remember(fieldState, onInput, latestInput) {
        { next ->
            fieldState.value = next
            if (next.text != latestInput.value) onInput(next.text)
        }
    }
    val onTextLayout: (androidx.compose.ui.text.TextLayoutResult) -> Unit = remember(fieldState) {
        { fieldState.lines.intValue = it.lineCount.coerceIn(1, 5) }
    }
    val showPlaceholder = field.text.isEmpty()
    BasicTextField(
        value = field,
        onValueChange = onFieldChange,
        visualTransformation = commandTint,
        modifier = fieldModifier,
        textStyle = fieldStyle,
        onTextLayout = onTextLayout,
        cursorBrush = cursorBrush,
        maxLines = 5,
        // Enter sends — and while a run is live it sends the line to that
        // run instead of starting a second one. 「回车键发送」 turned off makes
        // the key a newline instead: the field is already multi-line, and the
        // action button under it is then the only way to submit.
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        decorationBox = { inner ->
            Box {
                if (showPlaceholder) {
                    ComposerFieldPlaceholder(
                        pendingSteerCount = pendingSteerCount,
                        running = running,
                        assistantName = assistantName,
                        style = placeholderStyle,
                    )
                }
                inner()
            }
        },
    )
}

@Composable
private fun ComposerFieldPlaceholder(
    pendingSteerCount: Int,
    running: Boolean,
    assistantName: String,
    style: TextStyle,
) {
    Text(
        text = when {
            pendingSteerCount > 0 -> "还有 $pendingSteerCount 条排队中…"
            running -> "插一句话…"
            else -> "让${assistantName.ifBlank { "助手" }}做点什么…"
        },
        style = style,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun Composer(
    input: String,
    /** Slash commands to suggest while the user is typing one: name to one-line description. */
    slashTools: List<Pair<String, String>> = emptyList(),
    /** The goal and execution state owned by this conversation. */
    goal: Goal? = null,
    onClearGoal: () -> Unit = {},
    onResumeGoal: () -> Unit = {},
    onInput: (String) -> Unit,
    /**
     * Takes a queued line back out of the queue and into the composer — its text **and its
     * picture**. A callback of its own rather than `onInput(text)`: the attachment lives in the
     * view model's cache, not in this composable, so only the caller can put both halves back.
     *
     * [nextTurn] says which queue owns [PendingSteer]: a waiting turn or a steer for the run
     * in flight. The caller retracts the matching queue entry **only after** the restore has
     * committed; doing it here in the same click would drop the row if the decode failed
     * (issue #76 F-01).
     */
    onRestoreSteer: (PendingSteer, Boolean) -> Unit,
    running: Boolean,
    settings: AppSettings,
    /** The persona this conversation runs with, not the app-wide active one. */
    /** That persona's display name; the empty-field placeholder follows it. */
    assistantName: String,
    /** The window the context ring divides by; 0 hides the ring (no denominator). */
    contextWindow: Int,
    /** Tokens the newest round filled of that window, and how many of them were cached. */
    contextUsed: Int?,
    /** True when [contextUsed] is this app's own estimate rather than the endpoint's count. */
    contextEstimated: Boolean = false,
    /**
     * 圆环面板三行（系统提示词 / 工具定义 / 对话消息）的当前窗口读数，不依赖 run：空闲时由
     * [onContextPanelOpen] 触发上层计算后从这里进来。
     */
    contextBreak: Triple<Int, Int, Int>? = null,
    /** 面板打开时回调：上层按当前上下文算一次三行。 */
    onContextPanelOpen: () -> Unit = {},
    /** This conversation's own model pick, or null while it follows persona/defaults. */
    conversationProviderId: String?,
    conversationModel: String?,
    /** This conversation's own thinking level, or null while it follows the defaults. */
    conversationReasoningEffort: String?,
    onPickModel: (ProviderConfig, String) -> Unit,
    /** Asks the endpoint once what context windows its models advertise; see prefetchWindows. */
    onPrefetchWindows: () -> Unit,
    /** Writes a thinking level onto this conversation alone. */
    onChooseReasoning: (String) -> Unit,
    attachments: List<Attachment>,
    /** 删附件列里第几个；多附件后「清空」就是逐个删到空。 */
    onRemoveAttachment: (Int) -> Unit,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    /** Queues a line for the running model; false means it was dropped. */
    onSteer: (String, List<String>) -> Boolean,
    /** Asks the live run to fold the conversation at its next turn boundary. */
    onRequestCompress: () -> Boolean,
    /**
     * **没有 run 时**直接压一次（按已落盘历史）。菜单项在 [onRequestCompress] 返回 false
     * 时改走这条 —— 以前这条根本没接，于是"点了没反应"（用户报的正是这个）。
     */
    onCompressNow: () -> Unit,
    /** Lines queued for the run that is going, oldest first. */
    pendingSteers: List<PendingSteer>,
    /**
     * Lines typed in 排队 mode, waiting to be the next turn. Drawn in the same stack as
     * [pendingSteers] and through the same row — same three actions — but the row is told these are
     * next turns, so it says 「下一轮发送」 instead of calling them interruptions.
     */
    pendingTurns: List<PendingTurn>,
    /** 「立即插入」 on a waiting turn: hand it to the run in flight as a steer. */
    onPromoteTurn: (String) -> Unit,
    /** Drops one waiting turn. */
    onRetractTurn: (String) -> Unit,
    /**
     * The agent's own task board, as its last `todo_write` left it. Drawn above the queue, and
     * only while this run is going: the board is the run's plan, not a second transcript.
     */
    todos: List<TodoItem> = emptyList(),
    /** 点「任务 2/5」那一行：完整清单在 ChatScreen 里画（这个 composable 拿不到那个状态）。 */
    onOpenTodos: () -> Unit,
    /** Sends a queued line now, cutting the round in flight. */
    onPromoteSteer: (String) -> Unit,
    /** Drops a queued line before the model reads it; 「修改」 uses it too. */
    onRetractSteer: (String) -> Unit,
    onFocused: () -> Unit,
    onMic: () -> Unit,
    /** 设置里的「语音输入」：关着的时候这一排里连麦克风都不画。 */
    voiceInput: Boolean,
    /** 工具审批 mode in force, and the picker that changes it; see [ApprovalMode]. */
    approvalMode: ApprovalMode,
    onPickApproval: (ApprovalMode) -> Unit,
    /** The empty provider list's way out: straight into the model settings page. */
    onOpenSettings: () -> Unit,
    /** Scrolls the transcript to its newest line; the stack's own corner button. */
    jumpToLatest: () -> Unit,
    /** Shown while the transcript is scrolled away from its end. */
    showJump: Boolean,
    /**
     * The stack's own measured height, so the list can pad by the room it truly takes out of the
     * transcript (the caller adds the strip under it and its own 12dp of air).
     */
    onHeightChanged: (Dp) -> Unit,
    subagentQueue: @Composable () -> Unit = {},
    /** Called once the stack has been placed for this frame: the caller's follow pin rides it. */
) {
    // 每 120ms 重组的只有这一个环（含时间读数），不拖别人。
    val scheme = MaterialTheme.colorScheme
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    // 输入正文与占位字共用这一份：字体、行高、字重全部一致，只有颜色不同。
    val baseFieldTextStyle = MaterialTheme.typography.bodyLarge
    // 16/17 reduces the default 17sp body to 16sp and 28sp leading to about 26sp.
    // Scale the current theme values proportionally so app font tiers and system fontScale remain active.
    val fieldTextStyle = remember(baseFieldTextStyle) {
        baseFieldTextStyle.copy(
            fontSize = baseFieldTextStyle.fontSize * (16f / 17f),
            lineHeight = baseFieldTextStyle.lineHeight * (26f / 28f),
            platformStyle = ComposerFieldPlatformStyle,
            // 保留首尾行的完整行高，英文输入切到中文 fallback 时不再按字形盒撑高。
            lineHeightStyle = ComposerFieldLineHeightStyle,
        )
    }
    // 发送后键盘退避（用户：「抬起输入法发送时，对话框也会挡住」）：不收键盘的话 composer 悬在
    // 键盘上方、把列表尾的状态行盖在后面。发送＝这句话说完了，收键盘让整条栈落回去；「停止」
    // 不收（那一下没有发送任何文字，用户的手还在输入上）。
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val goalFocus = remember { FocusRequester() }
    val latestInput = rememberUpdatedState(input)
    val latestAttachments = rememberUpdatedState(attachments)
    // The field keeps its own selection so an external write (the goal prefix, a restored
    // queued line) can land the caret at the end instead of leaving it before the text.
    val fieldState = remember { ComposerFieldState(TextFieldValue(input, TextRange(input.length))) }
    LaunchedEffect(input) {
        if (input != fieldState.value.text) fieldState.value = TextFieldValue(input, TextRange(input.length))
    }
    val ctx = LocalContext.current
    // The goal command lives in the add menu, not as a permanent icon: it is occasional
    // configuration and the row's space belongs to typing and sending. Existing text becomes
    // the goal verbatim; an empty field gets the prefix.
    val startGoal: () -> Unit = remember(onInput, goalFocus, latestInput) {
        {
            val trimmed = latestInput.value.trim()
            if (trimmed.isEmpty()) {
                onInput("/goal ")
            } else if (!trimmed.startsWith("/goal")) {
                onInput("/goal " + trimmed)
            }
            goalFocus.requestFocus()
        }
    }
    val dismissKeyboard: () -> Unit = remember(keyboardController, focusManager) {
        {
            keyboardController?.hide()
            focusManager.clearFocus()
        }
    }
    val editGoal: (String) -> Unit = remember(onInput, goalFocus) {
        { text ->
            onInput("/goal $text")
            goalFocus.requestFocus()
        }
    }
    val density = LocalDensity.current
    // The window's own width, which is what a popup has to fit inside. `screenWidthDp` is the
    // window's, not the display's, so a card that fits here also fits a split-screen window.
    val windowWidth = LocalConfiguration.current.screenWidthDp.dp
    val menuPopup = remember(density) {
        with(density) {
            ComposerMenuPositionProvider(edgePx = POPUP_EDGE_AIR.toPx(), offsetYPx = -44.dp.roundToPx())
        }
    }
    val overlayState = remember { ComposerOverlayState() }
    val useGlass = com.suixing.agent.ui.theme.LocalMiuixGlass.current
    ComposerOverlayScrimHost(
        overlayState = overlayState,
        useMiuix = useMiuix,
        useGlass = useGlass,
        onPrefetchWindows = onPrefetchWindows,
    )
    // Nothing here paints a background: the transcript scrolls right down to the gesture
    // bar behind the pill, so the composer reads as something floating over the
    // conversation rather than an opaque strip that cuts it off.
    val composerOuterModifier = remember(density, onHeightChanged) {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            // The air under the pill, named: the list's own padding is this plus the strip
            // above, and it is measured here, inside the padding (see COMPOSER_BOTTOM_PAD).
            .padding(top = 6.dp, bottom = COMPOSER_BOTTOM_PAD)
            .onSizeChanged { size -> onHeightChanged(with(density) { size.height.toDp() }) }
    }
    Box(
        modifier = composerOuterModifier,
    ) {
        Layout(content = {
            ComposerPendingPanels(
                goal = goal,
                running = running,
                onEditGoal = editGoal,
                onResumeGoal = onResumeGoal,
                onClearGoal = onClearGoal,
                attachments = attachments,
                onRemoveAttachment = onRemoveAttachment,
                todos = todos,
                onOpenTodos = onOpenTodos,
                subagentQueue = subagentQueue,
                pendingTurns = pendingTurns,
                onPromoteTurn = onPromoteTurn,
                onRetractTurn = onRetractTurn,
                pendingSteers = pendingSteers,
                onPromoteSteer = onPromoteSteer,
                onRetractSteer = onRetractSteer,
                onRestoreSteer = onRestoreSteer,
            )
            // 窗口里的内容没有父布局可量，卡片宽度只能取 pill 量到的宽度：左右各缩一个
            // STEER_QUEUE_INSET，与排队行同一个内缩。
            val pillWidthPxState = remember { mutableIntStateOf(0) }
            val slashInsetPx = remember(density) { with(density) { STEER_QUEUE_INSET.roundToPx() } }
            val slashGapPx = remember(density) { with(density) { 6.dp.roundToPx() } }
            val slashPopup = remember(slashInsetPx, slashGapPx) {
                object : PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: IntRect,
                        windowSize: IntSize,
                        layoutDirection: LayoutDirection,
                        popupContentSize: IntSize,
                    ): IntOffset {
                        // 底边压在 pill 顶上 6dp：排在列里时的那道缝，位置不变。
                        return slashPopupOffset(
                            anchor = anchorBounds,
                            windowWidth = windowSize.width,
                            popupSize = popupContentSize,
                            insetPx = slashInsetPx,
                            gapPx = slashGapPx,
                        )
                    }
                }
            }
            // Keep the capsule shadow on the outer box, outside the surface clip.
            val pillOuterModifier = remember(pillWidthPxState) {
                Modifier
                    .fillMaxWidth()
                    // 候选卡片的宽度和锚点都来自这里：窗口量不到父布局，只能量 pill。
                    .onSizeChanged { pillWidthPxState.intValue = it.width }
                    .shadow(
                        elevation = 8.dp,
                        shape = ComposerPillShape,
                        ambientColor = ComposerShadowBlack25,
                        spotColor = ComposerShadowBlack25,
                    )
            }
            Box(
                modifier = pillOuterModifier,
            ) {
            ComposerSuggestionPopups(
                ctx = ctx,
                fieldState = fieldState,
                slashTools = slashTools,
                onInput = onInput,
                goalFocus = goalFocus,
                slashPopup = slashPopup,
                pillWidthPxState = pillWidthPxState,
                slashInsetPx = slashInsetPx,
            )
            val dark = LocalDarkTheme.current
            val sameAsBackground = scheme.surface == scheme.background
            val pillColor = when {
                dark -> if (sameAsBackground) scheme.surfaceContainerHigh else scheme.surfaceContainer
                sameAsBackground -> scheme.surfaceContainer
                else -> scheme.surface
            }
            val pillBorder = remember(sameAsBackground, scheme.outlineVariant) {
                if (sameAsBackground) BorderStroke(1.dp, scheme.outlineVariant) else null
            }
            Surface(
                modifier = FullWidthModifier,
                shape = ComposerPillShape,
                color = pillColor,
                border = pillBorder,
                shadowElevation = 0.dp,
            ) {
                val compactControls = windowWidth < 360.dp || density.fontScale >= 1.3f || settings.fontScale >= 3
                val hasText = input.isNotBlank()
                val hasAttachments = attachments.isNotEmpty()
                val keyboardActions = remember(
                    running,
                    latestInput,
                    latestAttachments,
                    onSteer,
                    onSend,
                    dismissKeyboard,
                ) {
                    KeyboardActions(
                        onSend = {
                            val text = latestInput.value.trim()
                            val currentAttachments = latestAttachments.value
                            val primaryAction = primaryChatAction(
                                running,
                                text.isNotEmpty(),
                                currentAttachments.isNotEmpty(),
                            )
                            // A picture with no caption is still something to send: only an
                            // entirely empty composer does nothing here.
                            if (primaryAction == PrimaryChatAction.DISABLED || primaryAction == PrimaryChatAction.STOP) return@KeyboardActions
                            if (primaryAction == PrimaryChatAction.STEER) {
                                withAttachment(currentAttachments, text)
                                    .let { (body, images) -> if (!onSteer(body, images)) onSend() }
                            } else {
                                onSend()
                            }
                            dismissKeyboard()
                        },
                    )
                }
                Layout(content = {
                    // Row 1: the field itself, transparent on the capsule — no border,
                    // no container, just text with room to breathe above the controls.
                    ComposerTextField(
                        fieldState = fieldState,
                        latestInput = latestInput,
                        onInput = onInput,
                        fieldTextStyle = fieldTextStyle,
                        goalFocus = goalFocus,
                        enterKeySends = settings.enterKeySends,
                        keyboardActions = keyboardActions,
                        onFocused = onFocused,
                        pendingSteerCount = pendingSteers.size,
                        running = running,
                        assistantName = assistantName,
                    )
                    // Row 2: attach, the two flat selectors, mic, action — the controls
                    // live under the text now. 48dp of content, not 44: the buttons carry
                    // a 48dp minimum touch target, and a shorter row squeezed them into
                    // ellipses with the circle clipped to a 40x36 box.
                    ComposerControlsArea(
                        ctx = ctx,
                        running = running,
                        hasText = hasText,
                        hasAttachments = hasAttachments,
                        latestInput = latestInput,
                        latestAttachments = latestAttachments,
                        settings = settings,
                        contextWindow = contextWindow,
                        contextUsed = contextUsed,
                        contextEstimated = contextEstimated,
                        contextBreak = contextBreak,
                        onContextPanelOpen = onContextPanelOpen,
                        conversationProviderId = conversationProviderId,
                        conversationModel = conversationModel,
                        conversationReasoningEffort = conversationReasoningEffort,
                        onPickModel = onPickModel,
                        onChooseReasoning = onChooseReasoning,
                        onPickImage = onPickImage,
                        onTakePhoto = onTakePhoto,
                        onPickFile = onPickFile,
                        onSend = onSend,
                        onStop = onStop,
                        onSteer = onSteer,
                        onRequestCompress = onRequestCompress,
                        onCompressNow = onCompressNow,
                        onMic = onMic,
                        voiceInput = voiceInput,
                        approvalMode = approvalMode,
                        onPickApproval = onPickApproval,
                        onOpenSettings = onOpenSettings,
                        menuPopup = menuPopup,
                        windowWidth = windowWidth,
                        compactControls = compactControls,
                        overlayState = overlayState,
                        startGoal = startGoal,
                        dismissKeyboard = dismissKeyboard,
                    )
                }, measurePolicy = ComposerStackMeasurePolicy)
            }
            }
        }, measurePolicy = ComposerStackMeasurePolicy)
    }
}

@Composable
private fun ComposerPendingPanels(
    goal: Goal?,
    running: Boolean,
    onEditGoal: (String) -> Unit,
    onResumeGoal: () -> Unit,
    onClearGoal: () -> Unit,
    attachments: List<Attachment>,
    onRemoveAttachment: (Int) -> Unit,
    todos: List<TodoItem>,
    onOpenTodos: () -> Unit,
    subagentQueue: @Composable () -> Unit,
    pendingTurns: List<PendingTurn>,
    onPromoteTurn: (String) -> Unit,
    onRetractTurn: (String) -> Unit,
    pendingSteers: List<PendingSteer>,
    onPromoteSteer: (String) -> Unit,
    onRetractSteer: (String) -> Unit,
    onRestoreSteer: (PendingSteer, Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var lastGoal by remember { mutableStateOf<Goal?>(null) }
    if (goal != null && lastGoal != goal) lastGoal = goal
    AnimatedVisibility(
        visible = goal != null,
        enter = SuixingMotion.PanelEnter,
        exit = SuixingMotion.PanelExit,
        label = "goalChipPanel",
    ) {
        lastGoal?.let { activeGoal ->
            val onEditActiveGoal = remember(onEditGoal, activeGoal.text) { { onEditGoal(activeGoal.text) } }
            val onResumeActiveGoal = remember(onResumeGoal, running, activeGoal.status) {
                onResumeGoal.takeIf {
                    !running && (activeGoal.status == GoalStatus.PAUSED || activeGoal.status == GoalStatus.BLOCKED)
                }
            }
            Column(FullWidthModifier) {
                GoalChip(
                    goal = activeGoal,
                    running = running,
                    onEdit = onEditActiveGoal,
                    onResume = onResumeActiveGoal,
                    onClear = onClearGoal,
                    modifier = GoalChipInsetModifier,
                )
                Spacer(PanelSmallGapModifier)
            }
        }
    }
    val mountedState = remember { mutableStateOf<List<MountedAttachment>>(emptyList()) }
    val lastSyncedAttachments = remember { arrayOfNulls<List<Attachment>>(1) }
    val nextAttachmentKey = remember { IntArray(1) }
    if (attachments !== lastSyncedAttachments[0]) {
        lastSyncedAttachments[0] = attachments
        if (attachments.isNotEmpty()) {
            mountedState.value = reconcileMountedAttachments(
                current = mountedState.value,
                incoming = attachments,
                nextKey = { ++nextAttachmentKey[0] },
            )
        }
    }
    val mountedAttachments = mountedState.value
    val exitingCount = mountedAttachments.count { !it.visible }
    val latestAttachments = rememberUpdatedState(attachments)
    LaunchedEffect(attachments.isEmpty(), exitingCount) {
        if (attachments.isEmpty()) {
            if (mountedState.value.isNotEmpty()) {
                delay(ATTACHMENT_PANEL_CLEAR_MS)
                if (latestAttachments.value.isEmpty()) mountedState.value = emptyList()
            }
        } else if (exitingCount > 0) {
            delay(ATTACHMENT_CHIP_EXIT_MS)
            mountedState.value = mountedState.value.filter { it.visible }
        }
    }
    AnimatedVisibility(
        visible = attachments.isNotEmpty(),
        enter = SuixingMotion.PanelEnter,
        exit = SuixingMotion.PanelExit,
        label = "attachmentsPanel",
    ) {
        val attachmentScroll = rememberScrollState()
        val canScrollAttachments = remember(attachmentScroll) {
            { delta: Float ->
                if (delta < 0f) attachmentScroll.canScrollForward else attachmentScroll.canScrollBackward
            }
        }
        val scrollAndFadeModifier = remember(attachmentScroll) {
            Modifier
                .horizontalScrollEdgeFade(attachmentScroll, fadeWidth = 18.dp)
                .horizontalScroll(attachmentScroll)
                .then(AttachmentsRowContentPaddingModifier)
        }
        Column(FullWidthModifier) {
            Row(
                modifier = AttachmentStripBleedModifier
                    .drawerScrollPriority(canScrollAttachments)
                    .then(scrollAndFadeModifier),
            ) {
                for (i in mountedAttachments.indices) {
                    val entry = mountedAttachments[i]
                    key(entry.key) {
                        val onRemoveEntry = remember(onRemoveAttachment, entry.key, entry.attachment) {
                            {
                                val liveList = latestAttachments.value
                                val liveIdx = liveList.indexOfFirst { it === entry.attachment }
                                    .takeIf { it >= 0 } ?: liveList.indexOf(entry.attachment)
                                if (liveIdx >= 0) onRemoveAttachment(liveIdx)
                            }
                        }
                        AnimatedVisibility(
                            visible = entry.visible,
                            enter = AttachmentChipEnter,
                            exit = AttachmentChipExit,
                            label = "attachmentChip",
                        ) {
                            Box(AttachmentChipTrailingGapModifier) {
                                AttachmentChip(
                                    attachment = entry.attachment,
                                    onRemove = onRemoveEntry,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(AttachmentsGapModifier)
        }
    }
    if (todos.isNotEmpty()) {
        val board = remember(todos) { todoBoard(todos) }
        val rows = board.first
        val done = board.second
        val current = rows.firstOrNull { it.status == TODO_IN_PROGRESS } ?: rows.firstOrNull()
        if (current != null) {
            Box(TodoQueueInsetModifier) {
                TodoQueueRow(
                    item = current,
                    tally = "$done/${todos.size}",
                    onClick = onOpenTodos,
                )
            }
        }
        Spacer(PanelSmallGapModifier)
    }
    subagentQueue()
    if (pendingTurns.isNotEmpty()) {
        Column(
            modifier = SteerQueueColumnModifier,
            verticalArrangement = QueueColumnArrangement,
        ) {
            val shownTurnCount = minOf(pendingTurns.size, STEER_ROWS_SHOWN)
            for (index in 0 until shownTurnCount) {
                val queued = pendingTurns[index]
                key(queued.id) {
                    val asSteer = remember(queued) { PendingSteer(queued.id, queued.text, queued.imagesBase64) }
                    val onPromote = remember(onPromoteTurn, queued.id) { { onPromoteTurn(queued.id) } }
                    val onEdit = remember(onRestoreSteer, asSteer) { { onRestoreSteer(asSteer, true) } }
                    val onDelete = remember(onRetractTurn, queued.id) { { onRetractTurn(queued.id) } }
                    SteerQueueRow(
                        steer = asSteer,
                        undelivered = false,
                        nextTurn = true,
                        onPromote = onPromote,
                        onEdit = onEdit,
                        onDelete = onDelete,
                    )
                }
            }
            if (pendingTurns.size > STEER_ROWS_SHOWN) {
                Text(
                    text = "还有 ${pendingTurns.size - STEER_ROWS_SHOWN} 条待发送",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = QueueOverflowTextModifier,
                )
            }
        }
        Spacer(PanelSmallGapModifier)
    }
    if (pendingSteers.isNotEmpty()) {
        Column(
            modifier = SteerQueueColumnModifier,
            verticalArrangement = QueueColumnArrangement,
        ) {
            val shownSteerCount = minOf(pendingSteers.size, STEER_ROWS_SHOWN)
            for (index in 0 until shownSteerCount) {
                val queued = pendingSteers[index]
                key(queued.id) {
                    val onPromote = remember(onPromoteSteer, queued.id) { { onPromoteSteer(queued.id) } }
                    val onEdit = remember(onRestoreSteer, queued) { { onRestoreSteer(queued, false) } }
                    val onDelete = remember(onRetractSteer, queued.id) { { onRetractSteer(queued.id) } }
                    SteerQueueRow(
                        steer = queued,
                        undelivered = !running,
                        onPromote = onPromote,
                        onEdit = onEdit,
                        onDelete = onDelete,
                    )
                }
            }
            if (pendingSteers.size > STEER_ROWS_SHOWN) {
                Text(
                    text = "还有 ${pendingSteers.size - STEER_ROWS_SHOWN} 条排队中",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = QueueOverflowTextModifier,
                )
            }
        }
        Spacer(PanelSmallGapModifier)
    }
}

@Composable
private fun ComposerControlsArea(
    ctx: android.content.Context,
    running: Boolean,
    hasText: Boolean,
    hasAttachments: Boolean,
    latestInput: State<String>,
    latestAttachments: State<List<Attachment>>,
    settings: AppSettings,
    contextWindow: Int,
    contextUsed: Int?,
    contextEstimated: Boolean,
    contextBreak: Triple<Int, Int, Int>?,
    onContextPanelOpen: () -> Unit,
    conversationProviderId: String?,
    conversationModel: String?,
    conversationReasoningEffort: String?,
    onPickModel: (ProviderConfig, String) -> Unit,
    onChooseReasoning: (String) -> Unit,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSteer: (String, List<String>) -> Boolean,
    onRequestCompress: () -> Boolean,
    onCompressNow: () -> Unit,
    onMic: () -> Unit,
    voiceInput: Boolean,
    approvalMode: ApprovalMode,
    onPickApproval: (ApprovalMode) -> Unit,
    onOpenSettings: () -> Unit,
    menuPopup: ComposerMenuPositionProvider,
    windowWidth: Dp,
    compactControls: Boolean,
    overlayState: ComposerOverlayState,
    startGoal: () -> Unit,
    dismissKeyboard: () -> Unit,
) {
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    if (compactControls) {
        Row(
            CompactControlsRowModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ComposerLeadingControls(
                ctx = ctx,
                useMiuix = useMiuix,
                overlayState = overlayState,
                menuPopup = menuPopup,
                windowWidth = windowWidth,
                onPickImage = onPickImage,
                onTakePhoto = onTakePhoto,
                onPickFile = onPickFile,
                startGoal = startGoal,
                onRequestCompress = onRequestCompress,
                onCompressNow = onCompressNow,
                approvalMode = approvalMode,
                onPickApproval = onPickApproval,
            )
        }
    }
    Row(
        modifier = BottomControlsRowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (!compactControls) {
            ComposerLeadingControls(
                ctx = ctx,
                useMiuix = useMiuix,
                overlayState = overlayState,
                menuPopup = menuPopup,
                windowWidth = windowWidth,
                onPickImage = onPickImage,
                onTakePhoto = onTakePhoto,
                onPickFile = onPickFile,
                startGoal = startGoal,
                onRequestCompress = onRequestCompress,
                onCompressNow = onCompressNow,
                approvalMode = approvalMode,
                onPickApproval = onPickApproval,
            )
        }
        Box(Modifier.weight(1f)) {
            ComposerModelSelector(
                overlayState = overlayState,
                settings = settings,
                conversationProviderId = conversationProviderId,
                conversationModel = conversationModel,
                conversationReasoningEffort = conversationReasoningEffort,
                onChooseReasoning = onChooseReasoning,
                onPickModel = onPickModel,
                onOpenSettings = onOpenSettings,
            )
        }
        ContextRing(
            used = contextUsed,
            estimated = contextEstimated,
            window = contextWindow,
            breakSplit = contextBreak,
            onPanelOpen = onContextPanelOpen,
        )
        Spacer(MicGapModifier)
        if (voiceInput) {
            ComposerMicButton(
                running = running,
                useMiuix = useMiuix,
                onMic = onMic,
            )
        }
        ComposerPrimaryActionButton(
            running = running,
            hasText = hasText,
            hasAttachments = hasAttachments,
            latestInput = latestInput,
            latestAttachments = latestAttachments,
            useMiuix = useMiuix,
            onSend = onSend,
            onStop = onStop,
            onSteer = onSteer,
            dismissKeyboard = dismissKeyboard,
        )
    }
}

@Composable
private fun ComposerModelSelector(
    overlayState: ComposerOverlayState,
    settings: AppSettings,
    conversationProviderId: String?,
    conversationModel: String?,
    conversationReasoningEffort: String?,
    onChooseReasoning: (String) -> Unit,
    onPickModel: (ProviderConfig, String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    Box(FullWidthModifier, contentAlignment = Alignment.CenterEnd) {
        Box {
            GenerationSheet(
                settings = settings,
                conversationProviderId = conversationProviderId,
                conversationModel = conversationModel,
                conversationReasoningEffort = conversationReasoningEffort,
                onChooseReasoning = onChooseReasoning,
                visible = overlayState.sheetOpen,
                scrim = false,
                onPickModel = onPickModel,
                onOpenSettings = onOpenSettings,
                onDismiss = overlayState.closeSheet,
            )
            UnifiedSelector(
                settings = settings,
                conversationProviderId = conversationProviderId,
                conversationModel = conversationModel,
                conversationReasoningEffort = conversationReasoningEffort,
                onClick = overlayState.openSheet,
            )
        }
    }
}

@Composable
private fun ComposerMicButton(
    running: Boolean,
    useMiuix: Boolean,
    onMic: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SuixingIconButton(
        onClick = onMic,
        enabled = !running,
        modifier = MicButtonBaseModifier,
    ) {
        Icon(
            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_mic),
            contentDescription = if (running) "语音输入，正在生成时不可录音" else "语音输入",
            tint = scheme.onSurfaceVariant,
            modifier = if (useMiuix) ActionStopMiuixIconModifier else ActionStopMaterialIconModifier,
        )
    }
}

@Composable
private fun ComposerPrimaryActionButton(
    running: Boolean,
    hasText: Boolean,
    hasAttachments: Boolean,
    latestInput: State<String>,
    latestAttachments: State<List<Attachment>>,
    useMiuix: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSteer: (String, List<String>) -> Boolean,
    dismissKeyboard: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val primaryAction = primaryChatAction(running, hasText, hasAttachments)
    val hasSomething = hasText || hasAttachments
    val steers = primaryAction == PrimaryChatAction.STEER
    val stopping = primaryAction == PrimaryChatAction.STOP
    val sendable = primaryAction != PrimaryChatAction.DISABLED
    val primaryClick = remember(
        primaryAction,
        latestInput,
        latestAttachments,
        onSteer,
        onSend,
        onStop,
        dismissKeyboard,
    ) {
        {
            when (primaryAction) {
                PrimaryChatAction.STEER -> {
                    withAttachment(latestAttachments.value, latestInput.value.trim())
                        .let { (body, images) -> if (!onSteer(body, images)) onSend() }
                    dismissKeyboard()
                }
                PrimaryChatAction.STOP -> onStop()
                PrimaryChatAction.DISABLED -> Unit
                PrimaryChatAction.SEND -> {
                    onSend()
                    dismissKeyboard()
                }
            }
        }
    }
    CircleActionContentButton(
        contentDescription = when {
            steers -> "插话发送"
            running -> "停止"
            else -> "发送"
        },
        onClick = primaryClick,
        enabled = sendable,
        size = 40.dp,
        containerColor = if (running || hasSomething) {
            scheme.primary
        } else {
            scheme.surfaceVariant
        },
        contentColor = if (running || hasSomething) {
            scheme.onPrimary
        } else {
            scheme.onSurfaceVariant
        },
        shadowElevation = 0.dp,
    ) { resolvedContentColor ->
        AnimatedContent(
            targetState = stopping,
            transitionSpec = PrimaryActionIconSwapSpec,
            contentAlignment = Alignment.Center,
            label = "primaryChatActionIcon",
        ) { isStopping ->
            Icon(
                imageVector = if (isStopping) {
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_stop_filled)
                } else {
                    com.suixing.agent.ui.components.suixingVector(
                        R.drawable.ic_arrow_up,
                        com.suixing.agent.ui.components.MiuixExtraIcons.Send,
                    )
                },
                contentDescription = null,
                tint = resolvedContentColor,
                modifier = if (isStopping) {
                    if (useMiuix) ActionStopMiuixIconModifier else ActionStopMaterialIconModifier
                } else {
                    ActionSendIconModifier
                },
            )
        }
    }
}

@Composable
private fun ComposerLeadingControls(
    ctx: android.content.Context,
    useMiuix: Boolean,
    overlayState: ComposerOverlayState,
    menuPopup: ComposerMenuPositionProvider,
    windowWidth: Dp,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    startGoal: () -> Unit,
    onRequestCompress: () -> Boolean,
    onCompressNow: () -> Unit,
    approvalMode: ApprovalMode,
    onPickApproval: (ApprovalMode) -> Unit,
) {
    ComposerAddMenuButton(
        ctx = ctx,
        useMiuix = useMiuix,
        overlayState = overlayState,
        menuPopup = menuPopup,
        windowWidth = windowWidth,
        onPickImage = onPickImage,
        onTakePhoto = onTakePhoto,
        onPickFile = onPickFile,
        startGoal = startGoal,
        onRequestCompress = onRequestCompress,
        onCompressNow = onCompressNow,
    )
    ComposerApprovalButton(
        useMiuix = useMiuix,
        overlayState = overlayState,
        menuPopup = menuPopup,
        windowWidth = windowWidth,
        approvalMode = approvalMode,
        onPickApproval = onPickApproval,
    )
}

@Composable
private fun ComposerAddMenuButton(
    ctx: android.content.Context,
    useMiuix: Boolean,
    overlayState: ComposerOverlayState,
    menuPopup: ComposerMenuPositionProvider,
    windowWidth: Dp,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    startGoal: () -> Unit,
    onRequestCompress: () -> Boolean,
    onCompressNow: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val menuOpen = overlayState.menuOpen
    val onDismissMenu = overlayState.closeMenu
    Box {
        val plusRotation = animateFloatAsState(
            targetValue = if (menuOpen) 45f else 0f,
            animationSpec = SuixingMotion.ToggleSpring,
            label = "composerPlusRotate",
        )
        val plusIconModifier = remember(useMiuix, plusRotation) {
            Modifier
                .size(if (useMiuix) 20.dp else 22.dp)
                .graphicsLayer { rotationZ = plusRotation.value }
        }
        SuixingIconButton(
            onClick = overlayState.openMenu,
            modifier = LeadingActionButtonModifier,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_plus),
                contentDescription = "添加图片或文件",
                tint = scheme.onSurfaceVariant,
                modifier = plusIconModifier,
            )
        }
        val pickImageAction = remember(onDismissMenu, onPickImage) {
            { onDismissMenu(); onPickImage() }
        }
        val takePhotoAction = remember(onDismissMenu, onTakePhoto) {
            { onDismissMenu(); onTakePhoto() }
        }
        val pickFileAction = remember(onDismissMenu, onPickFile) {
            { onDismissMenu(); onPickFile() }
        }
        val startGoalAction = remember(onDismissMenu, startGoal) {
            { onDismissMenu(); startGoal() }
        }
        val compressAction = remember(onDismissMenu, onRequestCompress, onCompressNow, ctx) {
            {
                onDismissMenu()
                val asked = onRequestCompress()
                if (asked) {
                    Toast.makeText(ctx, "已请求压缩，本轮结束后生效", Toast.LENGTH_SHORT).show()
                } else {
                    onCompressNow()
                    Toast.makeText(ctx, "正在压缩上下文…", Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (useMiuix) {
            ActionMenu(
                expanded = menuOpen,
                onDismissRequest = onDismissMenu,
                anchorWidth = popupCap(204.dp, windowWidth),
                overlayPaneTitle = "添加与操作",
            ) {
                ActionMenuItem(
                    leadingIcon = {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_image), null, LeadingMenuIconModifier)
                    },
                    text = { Text("图片") },
                    onClick = pickImageAction,
                )
                ActionMenuItem(
                    leadingIcon = {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_camera), null, LeadingMenuIconModifier)
                    },
                    text = { Text("拍照") },
                    onClick = takePhotoAction,
                )
                ActionMenuItem(
                    leadingIcon = {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file), null, LeadingMenuIconModifier)
                    },
                    text = { Text("文件") },
                    onClick = pickFileAction,
                )
                ActionMenuItem(
                    leadingIcon = {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_compass), null, LeadingMenuIconModifier)
                    },
                    text = { Text("目标指令") },
                    onClick = startGoalAction,
                )
                ActionMenuItem(
                    leadingIcon = {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_minimize_2), null, LeadingMenuIconModifier)
                    },
                    text = { Text("压缩上下文") },
                    onClick = compressAction,
                )
            }
        } else {
            MenuCard(
                visible = menuOpen,
                scrim = false,
                onDismiss = onDismissMenu,
                alignment = Alignment.BottomStart,
                offset = IntOffset.Zero,
                popupPositionProvider = menuPopup,
                focusable = false,
                modifier = remember(windowWidth) { Modifier.widthIn(max = popupCap(200.dp, windowWidth)) },
                contentPadding = PopupListPadding,
                compactMotion = true,
            ) {
                MenuItemRow(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_image),
                    label = "图片",
                    iconModifier = PopupListIconOffset,
                    onClick = pickImageAction,
                )
                MenuItemRow(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_camera),
                    label = "拍照",
                    iconModifier = PopupListIconOffset,
                    onClick = takePhotoAction,
                )
                MenuItemRow(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file),
                    label = "文件",
                    iconModifier = PopupListIconOffset,
                    onClick = pickFileAction,
                )
                MenuItemRow(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_compass),
                    label = "目标指令",
                    iconModifier = PopupListIconOffset,
                    onClick = startGoalAction,
                )
                MenuItemRow(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_minimize_2),
                    label = "压缩上下文",
                    iconModifier = PopupListIconOffset,
                    onClick = compressAction,
                )
            }
        }
    }
}

@Composable
private fun ComposerApprovalButton(
    useMiuix: Boolean,
    overlayState: ComposerOverlayState,
    menuPopup: ComposerMenuPositionProvider,
    windowWidth: Dp,
    approvalMode: ApprovalMode,
    onPickApproval: (ApprovalMode) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val approvalOpen = overlayState.approvalOpen
    val onDismissApproval = overlayState.closeApproval
    Box {
        SuixingIconButton(
            onClick = overlayState.openApproval,
            modifier = LeadingActionButtonModifier,
        ) {
            ApprovalModeIcon(approvalMode)
        }
        if (useMiuix) {
            ActionMenu(
                expanded = approvalOpen,
                onDismissRequest = onDismissApproval,
                anchorWidth = popupCap(228.dp, windowWidth),
                overlayPaneTitle = "工具审批模式",
            ) {
                for (mode in ApprovalMode.entries) {
                    val onPickMode = remember(mode, onDismissApproval, onPickApproval) {
                        { onDismissApproval(); onPickApproval(mode) }
                    }
                    ActionMenuItem(
                        leadingIcon = {
                            Icon(com.suixing.agent.ui.components.suixingIcon(approvalIcon(mode)), null, LeadingMenuIconModifier)
                        },
                        text = { Text(mode.label) },
                        selected = mode == approvalMode,
                        onClick = onPickMode,
                    )
                }
                Text(
                    text = "仅当前会话 · 下一次任务生效",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = ApprovalMiuixFootnoteModifier,
                )
            }
        } else {
            MenuCard(
                visible = approvalOpen,
                scrim = false,
                onDismiss = onDismissApproval,
                alignment = Alignment.BottomStart,
                offset = IntOffset.Zero,
                popupPositionProvider = menuPopup,
                focusable = false,
                modifier = remember(windowWidth) { Modifier.widthIn(max = popupCap(220.dp, windowWidth)) },
                contentPadding = PopupListPadding,
                compactMotion = true,
            ) {
                for (mode in ApprovalMode.entries) {
                    val onPickMode = remember(mode, onDismissApproval, onPickApproval) {
                        { onDismissApproval(); onPickApproval(mode) }
                    }
                    MenuItemRow(
                        icon = com.suixing.agent.ui.components.suixingIcon(approvalIcon(mode)),
                        label = mode.label,
                        selected = mode == approvalMode,
                        iconModifier = PopupListIconOffset,
                        onClick = onPickMode,
                    )
                }
                Text(
                    text = "仅当前会话 · 下一次任务生效",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = ApprovalMaterialFootnoteModifier,
                )
            }
        }
    }
}

private val FullWidthModifier = Modifier.fillMaxWidth()
private val FullSizeModifier = Modifier.fillMaxSize()
// Row spans full screen width via bleedHorizontal(16.dp); each chip carries 8.dp trailing padding
// so 16.dp start + (8.dp + 8.dp) end keeps both resting ends aligned cleanly with the composer pill.
private val AttachmentStripBleedModifier = FullWidthModifier.bleedHorizontal(16.dp)
private val AttachmentsRowContentPaddingModifier = Modifier.padding(start = 16.dp, end = 8.dp)
private val AttachmentChipTrailingGapModifier = Modifier.padding(end = 8.dp)
private const val ATTACHMENT_CHIP_EXIT_MS = 175L
private const val ATTACHMENT_PANEL_CLEAR_MS = 220L
private val AttachmentChipEnter = fadeIn(tween(140, easing = FastOutSlowInEasing)) +
    scaleIn(tween(160, easing = FastOutSlowInEasing), initialScale = 0.88f) +
    expandHorizontally(tween(160, easing = FastOutSlowInEasing))
private val AttachmentChipExit = fadeOut(tween(120, easing = FastOutLinearInEasing)) +
    scaleOut(tween(150, easing = FastOutSlowInEasing), targetScale = 0.84f) +
    shrinkHorizontally(tween(165, easing = FastOutSlowInEasing))
private val AttachmentEdgeFadeLeftColors = listOf(Color.Transparent, Color.Black)
private val AttachmentEdgeFadeRightColors = listOf(Color.Black, Color.Transparent)
private val AttachmentOffscreenLayerModifier = Modifier.graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}

@Immutable
internal data class MountedAttachment(
    val key: Int,
    val attachment: Attachment,
    val visible: Boolean,
)

/** Reconciles animated attachment strip entries so removed chips stay mounted until their exit settles. */
internal fun reconcileMountedAttachments(
    current: List<MountedAttachment>,
    incoming: List<Attachment>,
    nextKey: () -> Int,
): List<MountedAttachment> {
    val activeCurrent = current.filter { it.visible }
    val matchedIncoming = BooleanArray(incoming.size)
    val matchedCurrent = IntArray(activeCurrent.size) { -1 }

    // Pass 1: reference identity matches preserve exact chip keys even for duplicate labels/images.
    for (ci in activeCurrent.indices) {
        val target = activeCurrent[ci].attachment
        for (ii in incoming.indices) {
            if (!matchedIncoming[ii] && incoming[ii] === target) {
                matchedIncoming[ii] = true
                matchedCurrent[ci] = ii
                break
            }
        }
    }
    // Pass 2: structural equality matches for copied instances.
    for (ci in activeCurrent.indices) {
        if (matchedCurrent[ci] >= 0) continue
        val target = activeCurrent[ci].attachment
        for (ii in incoming.indices) {
            if (!matchedIncoming[ii] && incoming[ii] == target) {
                matchedIncoming[ii] = true
                matchedCurrent[ci] = ii
                break
            }
        }
    }

    val result = ArrayList<MountedAttachment>(current.size + incoming.size)
    var activeCursor = 0
    for (entry in current) {
        if (!entry.visible) {
            result.add(entry)
            continue
        }
        val mappedIncoming = matchedCurrent[activeCursor++]
        if (mappedIncoming >= 0) {
            result.add(entry.copy(attachment = incoming[mappedIncoming], visible = true))
        } else {
            result.add(entry.copy(visible = false))
        }
    }
    for (ii in incoming.indices) {
        if (!matchedIncoming[ii]) {
            result.add(MountedAttachment(key = nextKey(), attachment = incoming[ii], visible = true))
        }
    }
    return result
}

/** Expands a child's horizontal bounds beyond its padded parent so edge-to-edge scrollers reclaim side margins. */
private fun Modifier.bleedHorizontal(bleed: Dp): Modifier = this.layout { measurable, constraints ->
    val bleedPx = bleed.roundToPx()
    val expandedMax = if (constraints.hasBoundedWidth) {
        (constraints.maxWidth.toLong() + bleedPx * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    } else {
        constraints.maxWidth
    }
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = expandedMax))
    val reportedWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
    layout(reportedWidth, placeable.height) {
        placeable.placeRelative(x = -bleedPx, y = 0)
    }
}

/** Dynamic left/right edge fade strengths in [0f, 1f] based on horizontal scroll headroom. */
internal fun horizontalEdgeFadeStrengths(
    scrollValue: Int,
    maxValue: Int,
    fadePx: Float,
    isRtl: Boolean = false,
): Pair<Float, Float> {
    if (maxValue <= 0 || fadePx <= 0f) return 0f to 0f
    val clamped = scrollValue.coerceIn(0, maxValue)
    val startStrength = (clamped / fadePx).coerceIn(0f, 1f)
    val endStrength = ((maxValue - clamped) / fadePx).coerceIn(0f, 1f)
    return if (isRtl) endStrength to startStrength else startStrength to endStrength
}

private fun Modifier.horizontalScrollEdgeFade(
    scrollState: ScrollState,
    fadeWidth: Dp = 20.dp,
): Modifier = this
    .then(AttachmentOffscreenLayerModifier)
    .drawWithCache {
        val fadePx = minOf(fadeWidth.toPx(), size.width / 2f)
        val leftBrush = if (fadePx > 0f) {
            Brush.horizontalGradient(
                colors = AttachmentEdgeFadeLeftColors,
                startX = 0f,
                endX = fadePx,
            )
        } else null
        val rightBrush = if (fadePx > 0f) {
            Brush.horizontalGradient(
                colors = AttachmentEdgeFadeRightColors,
                startX = 0f,
                endX = fadePx,
            )
        } else null
        onDrawWithContent {
            drawContent()
            if (fadePx <= 0f || leftBrush == null || rightBrush == null) return@onDrawWithContent
            val (leftStrength, rightStrength) = horizontalEdgeFadeStrengths(
                scrollValue = scrollState.value,
                maxValue = scrollState.maxValue,
                fadePx = fadePx,
                isRtl = layoutDirection == LayoutDirection.Rtl,
            )
            if (leftStrength > 0f) {
                val leftWidth = leftStrength * fadePx
                val offset = fadePx - leftWidth
                translate(left = -offset) {
                    drawRect(
                        brush = leftBrush,
                        topLeft = Offset(offset, 0f),
                        size = Size(leftWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
            if (rightStrength > 0f) {
                val rightWidth = rightStrength * fadePx
                translate(left = size.width - rightWidth) {
                    drawRect(
                        brush = rightBrush,
                        topLeft = Offset.Zero,
                        size = Size(rightWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
        }
    }
private val QueueColumnArrangement = Arrangement.spacedBy(4.dp)
private val PrimaryActionIconSwapSpec: AnimatedContentTransitionScope<Boolean>.() -> ContentTransform = {
    SuixingMotion.IconSwapTransition
}
private val MicButtonBaseModifier = Modifier.size(30.dp)
private val SteerQueueColumnModifier = Modifier.fillMaxWidth().padding(horizontal = STEER_QUEUE_INSET)
private val QueueOverflowTextModifier = Modifier.padding(start = 4.dp)
private val TodoQueueInsetModifier = Modifier.padding(horizontal = STEER_QUEUE_INSET)
private val CompactControlsRowModifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp).height(48.dp)
private val BottomControlsRowModifier = Modifier.padding(start = 10.dp, end = 12.dp, bottom = 8.dp).height(48.dp)
private val MicGapModifier = Modifier.width(4.dp)
private val LeadingActionButtonModifier = Modifier.size(36.dp)
private val LeadingMenuIconModifier = Modifier.size(18.dp)
private val ApprovalBadgeIconModifier = Modifier.size(20.dp)
private val ApprovalMiuixFootnoteModifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 4.dp)
private val ApprovalMaterialFootnoteModifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp)
private val ActionSendIconModifier = Modifier.size(22.dp)
private val ActionStopMiuixIconModifier = Modifier.size(20.dp)
private val ActionStopMaterialIconModifier = Modifier.size(18.dp)
@Composable
private fun ApprovalModeIcon(approvalMode: ApprovalMode) {
    val scheme = MaterialTheme.colorScheme
    val approvalTint = animateColorAsState(
        targetValue = when (approvalMode) {
            ApprovalMode.DENY -> scheme.error
            ApprovalMode.AUTO -> scheme.primary
            else -> scheme.onSurfaceVariant
        },
        animationSpec = SuixingMotion.ColorTween,
        label = "approvalIconTint",
    )
    val painter = com.suixing.agent.ui.components.suixingIconPainter(approvalIcon(approvalMode))
    val label = remember(approvalMode) { "当前会话工具审批：${approvalMode.label}" }
    val iconModifier = remember(painter, approvalTint, label) {
        ApprovalBadgeIconModifier
            .semantics {
                contentDescription = label
                role = Role.Image
            }
            .drawWithCache {
                var lastColor = Color.Unspecified
                var cachedFilter: ColorFilter? = null
                onDrawBehind {
                    val tint = approvalTint.value
                    val filter = if (tint == lastColor && cachedFilter != null) {
                        cachedFilter
                    } else {
                        lastColor = tint
                        ColorFilter.tint(tint).also { cachedFilter = it }
                    }
                    with(painter) {
                        draw(
                            size = size,
                            colorFilter = filter,
                        )
                    }
                }
            }
    }
    Box(modifier = iconModifier)
}

private val GoalChipShape = RoundedCornerShape(14.dp)
private val GoalChipInsetModifier = Modifier.padding(horizontal = STEER_QUEUE_INSET)
private val PanelSmallGapModifier = Modifier.height(3.dp)
private val AttachmentsGapModifier = Modifier.height(8.dp)
private val GoalChipRowModifier = Modifier.fillMaxSize().padding(start = 10.dp, end = 2.dp)
private val GoalChipIconModifier = Modifier.size(15.dp)
private val GoalChipGapModifier = Modifier.width(8.dp)

/** A compact control strip; the assistant reply carries the goal's outcome. */
@Composable
private fun GoalChip(
    goal: Goal,
    running: Boolean,
    onEdit: () -> Unit,
    onResume: (() -> Unit)?,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val status = when (goal.status) {
        GoalStatus.ACTIVE -> if (goal.wakeAt > 0L) "等待继续" else "进行中"
        GoalStatus.PAUSED -> "已暂停"
        GoalStatus.BLOCKED -> "待处理"
        GoalStatus.COMPLETED -> if (running) "正在总结" else "已完成"
    }
    val chipModifier = remember(modifier) { modifier.fillMaxWidth().height(36.dp) }
    Surface(
        modifier = chipModifier,
        shape = GoalChipShape,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurfaceVariant,
    ) {
        Row(
            modifier = GoalChipRowModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_compass),
                contentDescription = null,
                modifier = GoalChipIconModifier,
            )
            Spacer(GoalChipGapModifier)
            Text(
                text = "$status · ${goal.text}",
                style = MaterialTheme.typography.labelMedium,
                color = if (goal.status == GoalStatus.ACTIVE) scheme.primary else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onResume != null) {
                val resumeModifier = remember(onResume) {
                    Modifier.clickable(onClick = onResume).padding(horizontal = 8.dp, vertical = 10.dp)
                }
                Text("继续", color = scheme.primary, style = MaterialTheme.typography.labelMedium,
                    modifier = resumeModifier)
            }
            QueueAction(icon = R.drawable.ic_square_pen, label = "编辑目标", onClick = onEdit)
            QueueAction(icon = R.drawable.ic_x, label = "清除目标", onClick = onClear)
        }
    }
}

// The card opens from its bottom anchor without scaling text or moving the composer.

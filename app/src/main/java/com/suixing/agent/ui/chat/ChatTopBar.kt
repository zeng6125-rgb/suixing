
package com.suixing.agent.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.suixing.agent.ui.components.PopupListIconOffset
import com.suixing.agent.ui.components.PopupListPadding
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.R
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingIconPainter
import com.suixing.agent.ui.components.suixingPainter
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.FlatPainterButton
import com.suixing.agent.ui.components.LocalOpenSidebar
import com.suixing.agent.ui.components.MIUIX_TOP_BAR_ACTION_GLYPH_DP
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.MenuItemRow
import com.suixing.agent.ui.components.MiuixGlassCircleButton
import com.suixing.agent.ui.components.MiuixGlassToolbarCapsule
import com.suixing.agent.ui.components.PressPill
import com.suixing.agent.ui.components.miuixGlassPressIndication
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.theme.LocalMiuixGlass
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class ChatOverflow { Open, Dismissed, Navigating }

private val TopBarRowModifier = Modifier
    .fillMaxWidth()
    .statusBarsPadding()
    .padding(top = 4.dp)
    .height(56.dp)
    .padding(horizontal = 16.dp)
private val TopBarRowArrangement = Arrangement.spacedBy(8.dp)
private val OverflowMenuWidthModifier = Modifier.width(180.dp)
private val OverflowMenuIconModifier = Modifier.size(18.dp)
private val GlassCapsuleActionsRowModifier = Modifier.padding(horizontal = 2.dp)
private val CapsuleActionSizeModifier = Modifier.size(40.dp)
private val TopBarCapsuleShape = RoundedCornerShape(50)
private val TopBarShadowColor = Color.Black.copy(alpha = 0.12f)
private val ComposerTitlePlatformStyle = PlatformTextStyle(includeFontPadding = false)
private val TopBarCapsuleModifier = Modifier
    .height(40.dp)
    .shadow(
        elevation = 8.dp,
        shape = TopBarCapsuleShape,
        ambientColor = TopBarShadowColor,
        spotColor = TopBarShadowColor,
    )

/**
 * The chat header: drawer handle on the left, the conversation's name in the middle,
 * and one capsule on the right holding both the new-conversation and overflow actions.
 * The overflow card is anchored to that capsule, so opening it cannot shift the row.
 */
@Composable
internal fun ChatTopBar(
    title: String,
    onNew: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenTerminal: () -> Unit,
    onViewSubagents: (() -> Unit)? = null,
    /** 标题胶囊右侧的入口；null 不画。 */
    contextEntry: (@Composable RowScope.() -> Unit)? = null,
) {
    val openDrawer = LocalOpenSidebar.current
    val openDrawerClick = remember<() -> Unit>(openDrawer) { { openDrawer?.invoke() } }
    val useMiuix = LocalUseMiuix.current
    val useGlass = LocalMiuixGlass.current
    val barControlHeight = if (useGlass) 44.dp else 40.dp
    val miuixToolbarColor = if (useMiuix && !useGlass) MiuixTheme.colorScheme.surfaceContainer else null
    Row(
        modifier = TopBarRowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = TopBarRowArrangement,
    ) {
        if (useGlass) {
            MiuixGlassCircleButton(
                painter = suixingIconPainter(R.drawable.ic_menu_soft),
                contentDescription = "打开侧边栏",
                onClick = openDrawerClick,
                size = barControlHeight,
                glyphSize = MIUIX_TOP_BAR_ACTION_GLYPH_DP.dp,
            )
        } else {
            FlatPainterButton(
                painter = suixingIconPainter(R.drawable.ic_menu_soft),
                contentDescription = "打开侧边栏",
                onClick = openDrawerClick,
                iconSize = if (useMiuix) MIUIX_TOP_BAR_ACTION_GLYPH_DP.dp else 20.dp,
            )
        }
        PressPill(
            modifier = Modifier
                .weight(1f)
                .height(barControlHeight),
            color = miuixToolbarColor ?: MaterialTheme.colorScheme.surface,
        ) {
            val baseStyle = titleBarStyle()
            val barTextStyle = remember(baseStyle) {
                baseStyle.copy(
                    lineHeight = baseStyle.fontSize,
                    platformStyle = ComposerTitlePlatformStyle,
                )
            }
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = barTextStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (contextEntry != null) {
                contextEntry.invoke(this)
            }
        }
        // One capsule for both right-hand actions. The overflow card is a child of this
        // Box, not of the Row: the Row keeps exactly three children whether the card is
        // open or closed, so the buttons cannot move when the menu appears.
        ChatTopBarRightCapsule(
            onNew = onNew,
            onOpenBrowser = onOpenBrowser,
            onOpenTerminal = onOpenTerminal,
            onViewSubagents = onViewSubagents,
            useMiuix = useMiuix,
            useGlass = useGlass,
            barControlHeight = barControlHeight,
            miuixToolbarColor = miuixToolbarColor,
        )
    }
}

@Composable
private fun ChatTopBarRightCapsule(
    onNew: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenTerminal: () -> Unit,
    onViewSubagents: (() -> Unit)?,
    useMiuix: Boolean,
    useGlass: Boolean,
    barControlHeight: Dp,
    miuixToolbarColor: Color?,
) {
    var overflow by remember { mutableStateOf(ChatOverflow.Dismissed) }
    val openOverflow = remember { { overflow = ChatOverflow.Open } }
    val dismissOverflow = remember { { overflow = ChatOverflow.Dismissed } }
    Box {
        if (useGlass) {
            val capsuleInteraction = remember { MutableInteractionSource() }
            MiuixGlassToolbarCapsule(
                height = barControlHeight,
                interactionSource = capsuleInteraction,
            ) {
                ChatTopBarCapsuleActions(
                    onNew = onNew,
                    onMore = openOverflow,
                    useMiuix = useMiuix,
                    useGlass = true,
                )
            }
        } else {
            val capsuleModifier = TopBarCapsuleModifier
            if (miuixToolbarColor != null) {
                com.suixing.agent.ui.components.MiuixSurfaceContainer(
                    modifier = capsuleModifier,
                    shape = TopBarCapsuleShape,
                    color = miuixToolbarColor,
                ) {
                    ChatTopBarCapsuleActions(
                        onNew = onNew,
                        onMore = openOverflow,
                        useMiuix = true,
                        useGlass = false,
                    )
                }
            } else {
                Surface(
                    modifier = capsuleModifier,
                    shape = TopBarCapsuleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    ChatTopBarCapsuleActions(
                        onNew = onNew,
                        onMore = openOverflow,
                        useMiuix = false,
                        useGlass = false,
                    )
                }
            }
        }
        // Navigation covers a chat that stays composed. Remove its popup window on that frame.
        if (overflow == ChatOverflow.Navigating) return@Box
        val density = LocalDensity.current
        // Remembered: a fresh provider on every recomposition would re-run the popup's
        // positioning while the card is open (see ChatContext.kt's ringProvider).
        // Right-aligned, directly below the capsule, 8dp gap, 12dp screen margin.
        val belowCapsule = remember(density) {
            val gap = with(density) { 8.dp.roundToPx() }
            val edge = with(density) { 12.dp.roundToPx() }
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize,
                ): IntOffset {
                    val maxLeft = (windowSize.width - edge - popupContentSize.width).coerceAtLeast(edge)
                    val x = (anchorBounds.right - popupContentSize.width).coerceIn(edge, maxLeft)
                    val maxTop = (windowSize.height - edge - popupContentSize.height).coerceAtLeast(edge)
                    val y = (anchorBounds.bottom + gap).coerceAtMost(maxTop)
                    return IntOffset(x, y)
                }
            }
        }
        val openBrowserAction = remember(onOpenBrowser) {
            {
                overflow = ChatOverflow.Navigating
                onOpenBrowser()
            }
        }
        val viewSubagentsAction = remember(onViewSubagents) {
            onViewSubagents?.let { view ->
                {
                    overflow = ChatOverflow.Navigating
                    view()
                }
            }
        }
        val openTerminalAction = remember(onOpenTerminal) {
            {
                overflow = ChatOverflow.Navigating
                onOpenTerminal()
            }
        }
        BackHandler(enabled = useMiuix && overflow == ChatOverflow.Open, onBack = dismissOverflow)
        if (useMiuix) {
            ActionMenu(
                expanded = overflow == ChatOverflow.Open,
                onDismissRequest = dismissOverflow,
                anchorWidth = 188.dp,
                overlayPaneTitle = "更多操作",
            ) {
                ActionMenuItem(
                    leadingIcon = {
                        Icon(suixingIcon(R.drawable.ic_globe), null, modifier = OverflowMenuIconModifier)
                    },
                    text = { Text("内置浏览器") },
                    onClick = openBrowserAction,
                )
                viewSubagentsAction?.let { action ->
                    ActionMenuItem(
                        leadingIcon = {
                            Icon(suixingIcon(R.drawable.ic_bot), null, modifier = OverflowMenuIconModifier)
                        },
                        text = { Text("查看子智能体") },
                        onClick = action,
                    )
                }
                ActionMenuItem(
                    leadingIcon = {
                        Icon(suixingIcon(R.drawable.ic_terminal), null, modifier = OverflowMenuIconModifier)
                    },
                    text = { Text("打开终端") },
                    onClick = openTerminalAction,
                )
            }
        } else {
            MenuCard(
                visible = overflow == ChatOverflow.Open,
                onDismiss = dismissOverflow,
                alignment = Alignment.TopEnd,
                offset = IntOffset.Zero,
                popupPositionProvider = belowCapsule,
                // Narrow, fixed width: MenuItemRow uses fillMaxWidth(), so without this the
                // card stretches to the popup window's full width.
                modifier = OverflowMenuWidthModifier,
                focusable = false,
                contentPadding = PopupListPadding,
                compactMotion = true,
            ) {
                MenuItemRow(
                    icon = suixingIcon(R.drawable.ic_globe),
                    label = "内置浏览器",
                    iconModifier = PopupListIconOffset,
                    onClick = openBrowserAction,
                )
                viewSubagentsAction?.let { action ->
                    MenuItemRow(
                        icon = suixingIcon(R.drawable.ic_bot),
                        label = "查看子智能体",
                        iconModifier = PopupListIconOffset,
                        onClick = action,
                    )
                }
                MenuItemRow(
                    icon = suixingIcon(R.drawable.ic_terminal),
                    label = "打开终端",
                    iconModifier = PopupListIconOffset,
                    onClick = openTerminalAction,
                )
            }
        }
    }
}

/** The bar's title: 15sp medium, scaled off titleMedium so 字号 still applies. */
@Composable
internal fun titleBarStyle(): TextStyle {
    val title = MaterialTheme.typography.titleMedium
    return remember(title) { title.copy(fontSize = title.fontSize * (15f / 17f)) }
}

@Composable
private fun ChatTopBarCapsuleActions(
    onNew: () -> Unit,
    onMore: () -> Unit,
    useMiuix: Boolean,
    useGlass: Boolean,
) {
    Row(
        modifier = if (useGlass) GlassCapsuleActionsRowModifier else Modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CapsuleAction(
            painter = suixingPainter(
                R.drawable.ic_square_pen,
                com.suixing.agent.ui.components.MiuixExtraIcons.Create,
            ),
            description = "新对话",
            onClick = onNew,
            glyphSize = if (useMiuix) MIUIX_TOP_BAR_ACTION_GLYPH_DP.dp else 18.dp,
        )
        CapsuleAction(
            painter = suixingIconPainter(R.drawable.ic_more_vertical),
            description = "更多",
            onClick = onMore,
            glyphSize = if (useMiuix) MIUIX_TOP_BAR_ACTION_GLYPH_DP.dp else 22.dp,
        )
    }
}

/** One 40×40 slot inside the right-hand capsule; no M3 minimum-size inflation. */
@Composable
private fun CapsuleAction(
    painter: Painter,
    description: String,
    onClick: () -> Unit,
    glyphSize: Dp = 22.dp,
) {
    val useMiuix = LocalUseMiuix.current
    val useGlass = LocalMiuixGlass.current
    val interaction = remember { MutableInteractionSource() }
    val pressIndication = when {
        useGlass -> miuixGlassPressIndication()
        useMiuix -> LocalIndication.current
        else -> remember { ripple(bounded = false, radius = 20.dp) }
    }
    val base = CapsuleActionSizeModifier
        .let { if (useGlass) it else it.suixingPressScale(interaction, pressedScale = 0.90f) }
        .let { if (useMiuix || useGlass) it.clip(CircleShape) else it }
    val iconModifier = remember(glyphSize) { Modifier.size(glyphSize) }
    Box(
        modifier = base
            .semantics { contentDescription = description }
            .clickable(
                interactionSource = interaction,
                indication = pressIndication,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painter,
            contentDescription = null,
            tint = if (useMiuix) MiuixTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = iconModifier,
        )
    }
}

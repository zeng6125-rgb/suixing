package com.suixing.agent.ui.drawer

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.R
import com.suixing.agent.data.Conversation
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.PopupListPadding
import com.suixing.agent.ui.components.CompletionDot
import com.suixing.agent.ui.components.suixingIconPainter
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal val LocalDrawerRippleScope = staticCompositionLocalOf<CoroutineScope?> { null }
private val NoOpDrawerClick: () -> Unit = {}

/** Isolates [SuixingDrawerState.homeShieldActive] read so settle never recomposes the app shell. */
@Composable
internal fun DrawerBackHandler(
    drawerState: SuixingDrawerState,
    route: String,
    onClose: () -> Unit,
) {
    BackHandler(enabled = drawerState.homeShieldActive && route == "empty") { onClose() }
}

/** A child button or drag owns its gesture; it must not also open the conversation. */
internal fun drawerRowTapCanContinue(consumed: Boolean, travel: Float, touchSlop: Float): Boolean =
    !consumed && travel <= touchSlop

internal fun drawerRowLongPressMillis(systemMillis: Long): Long =
    if (systemMillis <= 500L) minOf(systemMillis, 400L) else systemMillis

/**
 * Travel-based tap/long-press detector so taps on a still-sliding drawer row are not cancelled
 * by local-bounds drift (unlike `combinedClickable`).
 */
@Composable
private fun Modifier.drawerRowTap(
    enabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: ((Offset?) -> Unit)?,
): Modifier {
    // **水波纹照旧**：press/release 的发射不能写在 `AwaitPointerEventScope` 里（那个作用域是
    // 受限的，调用 `emit` 编译不过 —— 上一版就是因此丢了涟漪）。这里拿一个普通的
    // `rememberCoroutineScope()`，把手势里的事件通过它转手发出去：视觉与以前一致。
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val indication = androidx.compose.foundation.LocalIndication.current
    val rippleScope = LocalDrawerRippleScope.current ?: rememberCoroutineScope()
    val latestClick by androidx.compose.runtime.rememberUpdatedState(onClick)
    val latestLongClick by androidx.compose.runtime.rememberUpdatedState(onLongClick)
    return this
        .indication(interaction, indication)
        .semantics(mergeDescendants = true) {
            role = Role.Button
            if (enabled) {
                onClick {
                    latestClick()
                    true
                }
                if (latestLongClick != null) {
                    onLongClick {
                        latestLongClick?.invoke(null)
                        true
                    }
                }
            }
        }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            val slop = viewConfiguration.touchSlop
            val longMs = drawerRowLongPressMillis(viewConfiguration.longPressTimeoutMillis)
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!drawerRowTapCanContinue(down.isConsumed, 0f, slop)) return@awaitEachGesture
                val deadline = down.uptimeMillis + longMs
                val press = androidx.compose.foundation.interaction.PressInteraction.Press(down.position)
                rippleScope.launch { interaction.emit(press) }
                var travel = 0f
                var longFired = false
                var tapped = false
                var cancelled = false
                while (true) {
                    val event = if (longFired || latestLongClick == null) {
                        awaitPointerEvent()
                    } else {
                        withTimeoutOrNull((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)) {
                            awaitPointerEvent()
                        }
                    }
                    if (event == null) {
                        // 按住到点：长按生效，并继续保持跟手（抬手后不再触发点击）。
                        longFired = true
                        latestLongClick?.invoke(down.position)
                        continue
                    }
                    val changes = event.changes
                    var change: androidx.compose.ui.input.pointer.PointerInputChange? = null
                    for (i in 0 until changes.size) {
                        val candidate = changes[i]
                        if (candidate.id == down.id) {
                            change = candidate
                            break
                        }
                    }
                    if (change == null) break
                    travel += (change.position - change.previousPosition).getDistance()
                    if (!drawerRowTapCanContinue(change.isConsumed, travel, slop)) {
                        // Let child controls or list/drawer dragging own the rest of this gesture.
                        cancelled = true
                        break
                    }
                    if (!change.pressed) {
                        tapped = true
                        break
                    }
                }
                rippleScope.launch {
                    interaction.emit(
                        androidx.compose.foundation.interaction.PressInteraction.Release(press),
                    )
                }
                if (!cancelled && tapped && !longFired) latestClick()
            }
        }
}

private val ConversationSpinnerModifier = Modifier.size(14.dp)
private val ConversationRowOuterPadding = Modifier.padding(vertical = 2.dp)
private val ConversationRowSurfaceBaseModifier = Modifier.fillMaxWidth()
private val ConversationRowInnerModifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(start = 14.dp, end = 2.dp)
private val DrawerStatusGapModifier = Modifier.width(2.dp)
private val ConversationPinIconModifier = Modifier.size(14.dp)
private val DrawerPinGapModifier = Modifier.width(4.dp)
private val ConversationTrailingSlotModifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).size(36.dp)
private val ConversationGripModifier = Modifier.size(18.dp)
private val ConversationMoreIconModifier = Modifier.size(18.dp)
private val ConversationMiuixMoreClipModifier = Modifier.size(36.dp).clip(CircleShape)
private data class ConversationMenuAnchor(val bounds: Rect, val alignToEnd: Boolean = false)

@Composable
private fun ConversationRunningSpinner(runningAnimationActive: () -> Boolean) {
    RunningSpinner(ConversationSpinnerModifier, animated = runningAnimationActive())
}

@Composable
internal fun ConversationRow(
    conversation: Conversation,
    selected: Boolean,
    running: Boolean,
    completedUnread: Boolean,
    menuOpen: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMenuDismiss: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleArchive: () -> Unit,
    onCopyTitle: () -> Unit,
    onExport: () -> Unit,
    /** 排序模式：行尾显示拖拽把手；普通模式只有选中行显示菜单按钮。 */
    sortMode: Boolean = false,
    /** 正在被拖动的那一行：给一层浅底，让「拖住了」看得见。 */
    dragging: Boolean = false,
    dragHandleModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
    runningAnimationActive: () -> Boolean = { true },
) {
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val coordinates = remember { arrayOfNulls<LayoutCoordinates>(2) }
    val onRowPlaced = remember(coordinates) { { it: LayoutCoordinates -> coordinates[0] = it } }
    var menuAnchor by remember { mutableStateOf<ConversationMenuAnchor?>(null) }
    val openMenuAt = remember(onLongClick) {
        { point: Offset? ->
            val row = coordinates[0]
            val position = point ?: row?.size?.let { Offset(it.width * 0.5f, it.height * 0.5f) } ?: Offset.Zero
            menuAnchor = ConversationMenuAnchor(Rect(position.x, position.y, position.x + 1f, position.y + 1f))
            onLongClick()
        }
    }
    val selectedBg = remember(scheme.primary) { scheme.primary.copy(alpha = 0.16f) }
    val rowShape = MaterialTheme.shapes.medium
    val rowBackground = when {
        selected -> selectedBg
        dragging -> scheme.surfaceContainerHighest
        else -> Color.Transparent
    }
    Box(
        modifier = modifier.then(ConversationRowOuterPadding).onPlaced(onRowPlaced),
    ) {
        Row(
            modifier = ConversationRowSurfaceBaseModifier
                .clip(rowShape)
                .let { base -> if (rowBackground == Color.Transparent) base else base.background(rowBackground) }
                // 排序模式下这一行没有长按：把手上的拖动和行上的长按是同一只手指上的两个
                // handler，按住把手超过 500ms 会先被判成长按（用户：「拖把手容易误触菜单」）。
                // 见 `drawerRowTap` 的说明：不能用 `combinedClickable`（抬手时会因节点位移
                // 把这一指判成取消，抽屉动画期间的第一指就是这么丢的）。
                .drawerRowTap(
                    onClick = onClick,
                    onLongClick = if (sortMode) null else openMenuAt,
                )
                .let { row ->
                    if (!sortMode && !selected) row.clearAndSetSemantics { contentDescription = conversation.title }
                    else row.semantics(mergeDescendants = true) { contentDescription = conversation.title }
                }
                .then(ConversationRowInnerModifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
                if (running) {
                    // 运行中的会话可能在用户看不见的那一屏里跑，抽屉里得有个标记，
                    // 否则「谁在占着那个 run」只能靠猜。标记本身在转：静止的点看不出
                    // 「它正在动」，而这一行要回答的正是「现在有没有人在跑」。
                    // 14dp 的环比原来的 7dp 点宽，间距收窄到 2dp，标题的左缘不动。
                    ConversationRunningSpinner(runningAnimationActive)
                    Spacer(DrawerStatusGapModifier)
                } else if (completedUnread) {
                    CompletionDot()
                    Spacer(DrawerStatusGapModifier)
                }
                // 置顶标记：仓库里**没有** ic_pin，按约定复用既有的 ic_star（不新造 drawable）。
                // 放标题左边，与行尾的菜单/排序把手区分开。
                if (conversation.pinned) {
                    Icon(
                        painter = com.suixing.agent.ui.components.suixingPainter(
                            R.drawable.ic_star,
                            com.suixing.agent.ui.components.MiuixExtraIcons.Pin,
                        ),
                        contentDescription = "已置顶",
                        tint = scheme.primary,
                        modifier = ConversationPinIconModifier,
                    )
                    Spacer(DrawerPinGapModifier)
                }
                Text(
                    text = conversation.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (selected) scheme.primary else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // 只有排序模式显示把手；所有行的最小高度由共同的 Row 保证。
                if (sortMode) {
                    Box(
                        modifier = ConversationTrailingSlotModifier
                            // 把手上的短按不打开会话：它是拖动的起手处，轻轻一点不该跳进会话。
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = NoOpDrawerClick,
                            )
                            .then(dragHandleModifier),
                        contentAlignment = Alignment.Center,
                    ) {
                        DrawerGripIcon(
                            tint = scheme.onSurfaceVariant,
                            modifier = ConversationGripModifier,
                        )
                    }
                } else if (selected) {
                    val interaction = remember { MutableInteractionSource() }
                    val onButtonPlaced = remember(coordinates) { { it: LayoutCoordinates -> coordinates[1] = it } }
                    val onMoreClick = remember(onLongClick) {
                        {
                            val row = coordinates[0]?.takeIf { it.isAttached }
                            val button = coordinates[1]?.takeIf { it.isAttached }
                            if (row != null && button != null) {
                                menuAnchor = ConversationMenuAnchor(
                                    row.localBoundingBoxOf(button, clipBounds = false), alignToEnd = true,
                                )
                                onLongClick()
                            } else openMenuAt(null)
                        }
                    }
                    Box(
                        modifier = ConversationTrailingSlotModifier
                            .onPlaced(onButtonPlaced)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = onMoreClick,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val iconModifier = if (useMiuix) {
                            ConversationMiuixMoreClipModifier
                                .indication(interaction, LocalIndication.current)
                                .padding(9.dp)
                        } else {
                            ConversationMoreIconModifier
                        }
                        DrawerMoreIcon(tint = scheme.onSurfaceVariant, modifier = iconModifier)
                }
            }
        }
        if (menuOpen) BackHandler(onBack = onMenuDismiss)
        if (!menuOpen && menuAnchor != null) {
            // Unmount the popup anchor after its exit animation finishes so MIUIX Glass's
            // onGloballyPositioned observer does not fire at 120Hz during subsequent drawer slides.
            LaunchedEffect(Unit) {
                delay(DRAWER_MENU_EXIT_CLEANUP_MS)
                menuAnchor = null
            }
        }
        val trigger = menuAnchor ?: return@Box
        val density = LocalDensity.current
        val anchor = trigger.bounds
        val anchorModifier = Modifier.align(AbsoluteAlignment.TopLeft)
            .absoluteOffset { IntOffset(anchor.left.roundToInt(), anchor.top.roundToInt()) }
            .size(with(density) { anchor.width.toDp() }, with(density) { anchor.height.toDp() })
        if (useMiuix) Box(anchorModifier) {
            ActionMenu(
                expanded = menuOpen,
                onDismissRequest = onMenuDismiss,
                anchorWidth = DrawerMenuWidth,
                overlayPaneTitle = "会话操作",
                alignOverlayToAnchorEnd = trigger.alignToEnd,
            ) {
                @Composable
                fun MiuixDrawerAction(
                    label: String,
                    iconRes: Int,
                    miuixIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
                    destructive: Boolean = false,
                    action: () -> Unit,
                ) {
                    ActionMenuItem(
                        leadingIcon = {
                            val painter = if (miuixIcon != null) {
                                androidx.compose.ui.graphics.vector.rememberVectorPainter(miuixIcon)
                            } else {
                                suixingIconPainter(iconRes)
                            }
                            Icon(
                                painter = painter,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        text = { Text(label) },
                        destructive = destructive,
                        onClick = action,
                    )
                }
                MiuixDrawerAction("改名", iconRes = R.drawable.ic_square_pen, action = onRename)
                MiuixDrawerAction(
                    label = if (conversation.pinned) "取消置顶" else "置顶",
                    iconRes = R.drawable.ic_star,
                    miuixIcon = if (conversation.pinned) {
                        com.suixing.agent.ui.components.MiuixExtraIcons.Unpin
                    } else {
                        com.suixing.agent.ui.components.MiuixExtraIcons.Pin
                    },
                    action = onTogglePin,
                )
                MiuixDrawerAction(
                    label = if (conversation.archived) "取消归档" else "归档",
                    iconRes = R.drawable.ic_file_archive,
                    action = onToggleArchive,
                )
                MiuixDrawerAction("复制标题", iconRes = R.drawable.ic_copy, action = onCopyTitle)
                MiuixDrawerAction("导出", iconRes = R.drawable.ic_download, action = onExport)
                MiuixDrawerAction("删除", iconRes = R.drawable.ic_trash, destructive = true, action = onDelete)
            }
        } else Box(anchorModifier) {
            val positionProvider = remember(density) {
                with(density) { DrawerMenuPositionProvider(16.dp.roundToPx(), 4.dp.roundToPx()) }
            }
            MenuCard(
                visible = menuOpen,
                onDismiss = onMenuDismiss,
                alignment = Alignment.TopStart,
                offset = IntOffset.Zero,
                popupPositionProvider = positionProvider,
                modifier = Modifier.width(DrawerMenuWidth),
                focusable = false,
                // 与模型选择浮层同一底色（用户：把会话列表改成和模型列表一致）。
                containerColor = MaterialTheme.colorScheme.surface,
                contentPadding = PopupListPadding,
                compactMotion = true,
            ) {
                DrawerMenuAction("改名", iconRes = R.drawable.ic_square_pen, onClick = onRename)
                DrawerMenuAction(
                    if (conversation.pinned) "取消置顶" else "置顶",
                    iconRes = R.drawable.ic_star,
                    miuixIcon = if (conversation.pinned) {
                        com.suixing.agent.ui.components.MiuixExtraIcons.Unpin
                    } else {
                        com.suixing.agent.ui.components.MiuixExtraIcons.Pin
                    },
                    onClick = onTogglePin,
                )
                // 归档：从抽屉列表里收起来，数据留着；取消归档在「设置 → 会话管理」那一页。
                DrawerMenuAction(
                    if (conversation.archived) "取消归档" else "归档",
                    iconRes = R.drawable.ic_file_archive,
                    onClick = onToggleArchive,
                )
                DrawerMenuAction("复制标题", iconRes = R.drawable.ic_copy, onClick = onCopyTitle)
                DrawerMenuAction("导出", iconRes = R.drawable.ic_download, onClick = onExport)
                DrawerMenuAction("删除", destructive = true, iconRes = R.drawable.ic_trash, onClick = onDelete)
            }
        }
    }
}

private val DrawerMenuWidth = 200.dp
private const val DRAWER_MENU_EXIT_CLEANUP_MS = 500L

internal class DrawerMenuPositionProvider(
    private val edgePx: Int,
    private val gapPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = if (anchorBounds.center.x <= windowSize.width / 2) anchorBounds.left
            else anchorBounds.right - popupContentSize.width
        val below = anchorBounds.bottom + gapPx
        val above = anchorBounds.top - gapPx
        val availableBelow = windowSize.height - edgePx - below
        val availableAbove = above - edgePx
        val y = if (availableBelow < popupContentSize.height && availableAbove > availableBelow) {
            above - popupContentSize.height
        } else below
        return IntOffset(
            x.coerceIn(edgePx, (windowSize.width - popupContentSize.width - edgePx).coerceAtLeast(edgePx)),
            y.coerceIn(edgePx, (windowSize.height - popupContentSize.height - edgePx).coerceAtLeast(edgePx)),
        )
    }
}

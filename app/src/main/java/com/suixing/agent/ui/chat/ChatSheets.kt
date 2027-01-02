package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import com.suixing.agent.ui.components.CircleIconAction
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.TODO_COMPLETED
import com.suixing.agent.data.TODO_IN_PROGRESS
import com.suixing.agent.data.TodoItem
import com.suixing.agent.data.label
import com.suixing.agent.ui.components.MenuItemRow
import com.suixing.agent.ui.components.PopupContentInset
import com.suixing.agent.ui.components.PopupIconGap
import com.suixing.agent.ui.components.PopupIconModifier
import com.suixing.agent.ui.components.SuixingDialog
import kotlin.math.max
import com.suixing.agent.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
private val SheetHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SheetColumnModifier = Modifier
    .fillMaxWidth()
    .padding(horizontal = PopupContentInset)
    .padding(bottom = 16.dp)
private val SheetListTopGapModifier = Modifier.height(10.dp)
private val TodoSheetListModifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
private val TodoSheetListArrangement = Arrangement.spacedBy(2.dp)
private val TodoContentType: (TodoItem) -> Any = { "todo" }
private val PathSheetGapModifier = Modifier.height(12.dp)
private val EditDialogFieldModifier = Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 300.dp)
private val EditDialogNoteGapModifier = Modifier.height(8.dp)
private val EditDialogButtonArrangement = Arrangement.spacedBy(4.dp)

/** 完整任务清单：输入框上方那一行点开就是它。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TodoSheet(todos: List<TodoItem>, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val done = remember(todos) {
        var count = 0
        for (i in todos.indices) {
            if (todos[i].status == TODO_COMPLETED) count++
        }
        count
    }
    val sheetContent: @Composable () -> Unit = {
        Column(modifier = SheetColumnModifier) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("任务清单", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "已完成 $done/${todos.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Spacer(SheetListTopGapModifier)
            LazyColumn(
                modifier = TodoSheetListModifier,
                verticalArrangement = TodoSheetListArrangement,
                cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
            ) {
                // 清单由 `todo_write` 整体重写，可能中途插删：按稳定 id 作 key，
                // 否则后续行按位置错位、行内 remember 状态串到邻行（审计 5.51）。
                items(todos, key = { it.id }, contentType = TodoContentType) { item -> TodoSheetRow(item) }
            }
        }
    }
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        com.suixing.agent.ui.components.MiuixBottomSheetHost(onDismiss = onDismiss) {
            sheetContent()
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            modifier = SheetHighFrameRateModifier,
            containerColor = scheme.surface,
        ) {
            sheetContent()
        }
    }
}

/**
 * 文件路径菜单（LINK-CLICK-SPEC §3.2 一期）：点消息里的文件路径弹出来。
 *
 * 一期只有两项，且都是「永远可用」的：复制路径、让JAgent读取。二期才加 FileProvider 的
 * 「文件管理器打开 / 分享」——spec 说得很明白，ACTION_VIEW 对 mime 与已装 app 依赖太大
 * （`.md` 多半没有对应 app），所以把复制与让模型读这两个不会断的放前面。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PathActionSheet(
    path: String,
    onDismiss: () -> Unit,
    onPreview: () -> Unit,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onAskModel: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val labelSmall = MaterialTheme.typography.labelSmall
    val pathStyle = remember(labelSmall) { labelSmall.copy(fontFamily = FontFamily.Monospace) }
    val sheetContent: @Composable () -> Unit = {
        Column(modifier = SheetColumnModifier) {
            // 路径本体：等宽、可换行、不截断——用户要核对的就是这串。
            Text(
                text = path,
                style = pathStyle,
                color = scheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(PathSheetGapModifier)
            MenuItemRow(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file_text),
                label = "预览文件",
                onClick = onPreview,
            )
            MenuItemRow(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file),
                label = "用其他应用打开",
                onClick = onOpen,
            )
            MenuItemRow(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy),
                label = "复制路径",
                onClick = onCopy,
            )
            MenuItemRow(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_bot),
                label = "让JAgent读取并总结",
                onClick = onAskModel,
            )
        }
    }
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        com.suixing.agent.ui.components.MiuixBottomSheetHost(onDismiss = onDismiss) {
            sheetContent()
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            modifier = SheetHighFrameRateModifier,
            containerColor = scheme.surface,
        ) {
            sheetContent()
        }
    }
}

private val TodoSheetRowModifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)

/** 清单里的一行：状态标记 + 事项；完成的划掉一点、进行中的用品牌色。 */
@Composable
internal fun TodoSheetRow(item: TodoItem) {
    val scheme = MaterialTheme.colorScheme
    val done = item.status == TODO_COMPLETED
    val active = item.status == TODO_IN_PROGRESS
    val doneColor = remember(scheme.onSurfaceVariant) { scheme.onSurfaceVariant.copy(alpha = 0.6f) }
    val ink = when {
        active -> scheme.primary
        done -> doneColor
        else -> scheme.onSurface
    }
    Row(
        modifier = TodoSheetRowModifier,
        verticalAlignment = Alignment.Top,
    ) {
        val firstLine = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
        Box(Modifier.height(firstLine), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(
                    when {
                        done -> R.drawable.ic_circle_check
                        active -> R.drawable.ic_chevron_right
                        else -> R.drawable.ic_list_checks
                    },
                ),
                contentDescription = null,
                tint = if (active || done) ink else scheme.onSurfaceVariant,
                modifier = PopupIconModifier,
            )
        }
        Spacer(PopupIconGap)
        Text(
            text = item.subject,
            style = MaterialTheme.typography.bodyMedium,
            color = ink,
            textDecoration = if (done) TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * The board rows worth drawing: the items still open, in the order the model wrote them, and —
 * once everything is done — the last few that finished.
 *
 * Finished items leave the row as they finish, which is what "创建、完成、消失" describes: the
 * plan on screen is what is *left*, and the tally is what says how far along the whole board is.
 * Showing the whole list instead would push the one item being worked on off the bottom of a
 * three-row strip as soon as a plan grew past it.
 */

/**
 * One icon action of a queued row.
 *
 * Each action occupies one 32dp cell; glyphs remain 16dp. Do not reserve the
 * standalone control's 48dp layout slot inside this compact bar.
 * [label] is the accessibility name.
 */
@Composable
internal fun QueueAction(icon: Int, label: String, onClick: () -> Unit) =
    CircleIconAction(
        com.suixing.agent.ui.components.suixingIconPainter(icon),
        label,
        onClick,
        size = 32.dp,
        enforceTouchTarget = false,
    )

/**
 * Rewrites a message. A question can also be re-asked from the edited text, which
 * throws away everything the model said afterwards — those answers were written for
 * a prompt that no longer exists.
 */
@Composable
internal fun EditDialog(
    message: StoredMessage,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onResend: ((String) -> Unit)?,
) {
    var draft by remember(message.id) { mutableStateOf(message.text) }
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (message.role == Roles.USER) "修改这条消息" else "修改这条回复") },
        text = {
            Column {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("输入消息内容") },
                    minLines = 3,
                    modifier = EditDialogFieldModifier,
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
                if (message.role == Roles.USER) {
                    Spacer(EditDialogNoteGapModifier)
                    Text(
                        text = "「重新发送」会丢掉这条之后的所有内容，让模型重新回答。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { scope ->
            if (onResend != null) {
                SuixingTextButton(
                    onClick = { scope.closeThen { onResend(draft) } },
                    enabled = draft.isNotBlank(),
                ) { Text("重新发送") }
            } else {
                SuixingTextButton(onClick = { scope.closeThen { onSave(draft) } }, enabled = draft.isNotBlank()) { Text("保存") }
            }
        },
        dismissButton = { scope ->
            Row(horizontalArrangement = EditDialogButtonArrangement) {
                if (onResend != null) {
                    SuixingTextButton(onClick = { scope.closeThen { onSave(draft) } }, enabled = draft.isNotBlank()) {
                        Text("只保存")
                    }
                }
                SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("取消") }
            }
        },
    )
}

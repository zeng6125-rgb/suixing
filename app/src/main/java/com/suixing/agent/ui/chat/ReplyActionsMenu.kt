package com.suixing.agent.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.Roles
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.PopupListPadding
import com.suixing.agent.ui.components.MenuRippleTextButton
import com.suixing.agent.ui.theme.LocalUseMiuix

private val ReplyMoreActionsModifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
private val ReplyMenuCardModifier = Modifier.width(220.dp)
private val ReplyMenuActionModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)

/** A non-overlapping alternative to squeezing every reply action into a narrow row. */
@Composable
internal fun ReplyActionsMenu(
    message: StoredMessage,
    branch: Branch?,
    onEdit: (StoredMessage) -> Unit,
    onRegenerate: () -> Unit,
    onBranch: (String, String) -> Unit,
) {
    var open by remember(message.id) { mutableStateOf(false) }
    val openMenu = remember(message.id) { { open = true } }
    val closeMenu = remember(message.id) { { open = false } }
    val copy = rememberCopyToClipboard()
    val cap = (LocalConfiguration.current.screenHeightDp.dp * 0.6f).coerceAtLeast(48.dp)
    BackHandler(open, onBack = closeMenu)
    val subject = if (message.role == Roles.USER) "消息" else "回复"
    val readOnly = LocalChatReadOnly.current
    val useMiuix = LocalUseMiuix.current
    Box {
        SuixingTextButton(onClick = openMenu, modifier = ReplyMoreActionsModifier) {
            Text("更多操作")
        }
        if (useMiuix) {
            ActionMenu(
                expanded = open,
                onDismissRequest = closeMenu,
                anchorWidth = 220.dp,
                overlayPaneTitle = "回复操作",
            ) {
                @Composable
                fun MiuixAction(label: String, action: () -> Unit) {
                    ActionMenuItem(
                        text = { Text(label) },
                        onClick = { open = false; action() },
                    )
                }
                MiuixAction("复制$subject") { copy(message.text) }
                if (!readOnly) MiuixAction("修改$subject") { onEdit(message) }
                if (!readOnly && branch?.canRegenerate == true) MiuixAction("重新回答", onRegenerate)
                if (!readOnly && branch != null && branch.index > 0) MiuixAction("上一个回答") {
                    onBranch(branch.turnId, branch.runs[branch.index - 1])
                }
                if (!readOnly && branch != null && branch.index < branch.runs.lastIndex) MiuixAction("下一个回答") {
                    onBranch(branch.turnId, branch.runs[branch.index + 1])
                }
            }
        } else {
            MenuCard(
                visible = open,
                onDismiss = closeMenu,
                alignment = Alignment.TopStart,
                offset = IntOffset.Zero,
                modifier = ReplyMenuCardModifier,
                contentPadding = PopupListPadding,
            ) {
                Column(Modifier.heightIn(max = cap).verticalScroll(rememberScrollState())) {
                    @Composable fun Action(label: String, action: () -> Unit) {
                        MenuRippleTextButton(onClick = { open = false; action() }, modifier = ReplyMenuActionModifier) {
                            Text(label)
                        }
                    }
                    Action("复制$subject") { copy(message.text) }
                    if (!readOnly) Action("修改$subject") { onEdit(message) }
                    if (!readOnly && branch?.canRegenerate == true) Action("重新回答", onRegenerate)
                    if (!readOnly && branch != null && branch.index > 0) Action("上一个回答") {
                        onBranch(branch.turnId, branch.runs[branch.index - 1])
                    }
                    if (!readOnly && branch != null && branch.index < branch.runs.lastIndex) Action("下一个回答") {
                        onBranch(branch.turnId, branch.runs[branch.index + 1])
                    }
                }
            }
        }
    }
}

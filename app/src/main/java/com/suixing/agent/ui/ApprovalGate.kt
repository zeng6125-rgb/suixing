package com.suixing.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.CompactOutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.agent.ApprovalGate
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.data.Conversation
import kotlinx.coroutines.flow.StateFlow
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.PopupIconModifier
import com.suixing.agent.ui.components.suixingIcon

/** Subscribe at the approval gate so new prompts do not recompose the whole app shell. */
@Composable
internal fun PendingApprovals(conversations: StateFlow<List<Conversation>>) {
    val pending by Core.gate.pending.collectAsStateWithLifecycle()
    val first = Core.gate.oldestPending(pending) ?: return
    val chats by conversations.collectAsStateWithLifecycle()
    key(first.value.id) {
        val request = first.value
        val sourceTitle = request.sourceTitle ?: chats.firstOrNull { it.id == first.key }?.title
        val question = request.question
        if (question != null) {
            UserQuestionDialog(question, sourceTitle) { answer ->
                Core.gate.answerQuestion(first.key, request.id, answer)
            }
        } else {
            ApprovalDialog(
                chatId = first.key,
                toolName = request.toolName,
                args = request.args,
                sourceTitle = sourceTitle,
                otherWaiting = pending.size - 1,
                rememberDecisions = request.rememberDecisions,
                requestId = request.id,
            )
        }
    }
}

@Composable
private fun UserQuestionDialog(question: ApprovalGate.Question, sourceTitle: String?, onAnswer: (String?) -> Unit) {
    var choice by rememberSaveable { mutableStateOf<String?>(null) }
    var custom by rememberSaveable { mutableStateOf("") }
    val answer = choice ?: custom
    val hasOptions = question.options.isNotEmpty()
    SuixingDialog(
        onDismissRequest = { onAnswer(null) },
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("助手向你提问", style = MaterialTheme.typography.titleSmall)
                sourceTitle?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.weight(1f))
                    Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp))
                }
            }
        },
        text = {
            val focus = LocalFocusManager.current
            val colors = MaterialTheme.colorScheme
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    question.text,
                    modifier = Modifier.heightIn(max = if (hasOptions) 108.dp else 240.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurface,
                )
                if (hasOptions) {
                    Text("单选 · ${question.options.size} 个选项", style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant)
                    Column(
                        modifier = Modifier.weight(1f, fill = false).heightIn(max = 296.dp)
                            .clip(MaterialTheme.shapes.large).background(colors.surface)
                            .verticalScroll(rememberScrollState()).selectableGroup(),
                    ) {
                        question.options.forEachIndexed { index, option ->
                            val selected = choice == option
                            if (index > 0) SuixingHorizontalDivider(
                                modifier = Modifier.padding(start = 42.dp, end = 12.dp),
                                color = colors.outlineVariant.copy(alpha = 0.5f),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .background(if (selected) colors.primary.copy(alpha = 0.08f) else Color.Transparent)
                                    .selectable(selected = selected, role = Role.RadioButton) {
                                        focus.clearFocus()
                                        choice = option
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier.size(20.dp).background(
                                        if (selected) colors.primary else colors.onSurface.copy(alpha = 0.06f),
                                        RoundedCornerShape(6.dp),
                                    ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (selected) {
                                        Icon(suixingIcon(R.drawable.ic_check), null, PopupIconModifier, tint = colors.onPrimary)
                                    } else {
                                        Text(('A' + index).toString(), style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant)
                                    }
                                }
                                Text(option, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurface)
                            }
                        }
                    }
                }
                CompactOutlinedTextField(
                    value = if (choice == null) custom else "",
                    onValueChange = { choice = null; custom = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall,
                    placeholder = { Text(if (hasOptions) "或输入自己的回答" else "输入回答", style = MaterialTheme.typography.bodySmall) },
                    maxLines = 3,
                )
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(enabled = answer.isNotBlank(), onClick = {
                val submitted = answer
                scope.closeThen { onAnswer(submitted) }
            }) { Text("回答", style = MaterialTheme.typography.labelLarge) }
        },
        dismissButton = { scope ->
            SuixingTextButton(onClick = { scope.closeThen { onAnswer(null) } }) { Text("跳过", style = MaterialTheme.typography.labelLarge) }
        },
    )
}

@Composable
internal fun ApprovalDialog(
    chatId: String,
    toolName: String,
    args: String,
    /** Title of the conversation whose run is asking; null once it is gone from the list. */
    sourceTitle: String?,
    /** How many other conversations are blocked on their own prompt right now. */
    otherWaiting: Int,
    rememberDecisions: Boolean = true,
    requestId: String? = null,
) {
    // A deleted or untitled conversation still has to be named: a blank line would leave
    // the user unable to tell the card apart from the chat they are looking at.
    val from = sourceTitle?.takeIf { it.isNotBlank() } ?: "另一个会话"
    fun resolve(approved: Boolean, always: Boolean = false) {
        if (requestId == null || Core.gate.pending.value[chatId]?.id == requestId) {
            Core.gate.resolve(chatId, approved, always = rememberDecisions && always, expectedRequestId = requestId)
        }
    }
    SuixingDialog(
        onDismissRequest = { resolve(false) },
        icon = { Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_shield_alert), contentDescription = null) },
        title = {
            Column {
                Text("需要你确认")
                Spacer(com.suixing.agent.ui.components.SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = "来自会话：$from",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Only worth a line when it is true: one blocked chat is the normal case.
                if (otherWaiting > 0) {
                    Text(
                        text = "还有 $otherWaiting 项工具请求在等待",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column {
                Text("JAgent想调用工具：$toolName")
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    if (toolName == "terminal_write") SelectionContainer {
                        Text(
                            text = args,
                            modifier = Modifier.padding(12.dp).heightIn(max = 240.dp)
                                .verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    } else Text(
                        text = args,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 12,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "拒绝后模型会收到失败结果，可以换个方式继续。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { scope -> SuixingTextButton(onClick = { scope.closeThen { resolve(true) } }) { Text("允许一次") } },
        dismissButton = { scope ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (rememberDecisions) SuixingTextButton(onClick = { scope.closeThen { resolve(true, always = true) } }) { Text("总是允许") }
                SuixingTextButton(onClick = { scope.closeThen { resolve(false) } }) { Text("拒绝") }
            }
        },
    )
}

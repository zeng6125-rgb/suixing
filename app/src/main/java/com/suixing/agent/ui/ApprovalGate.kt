package com.suixing.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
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
    var answer by rememberSaveable { mutableStateOf("") }
    SuixingDialog(
        onDismissRequest = { onAnswer(null) },
        title = { Text("助手向你提问") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                sourceTitle?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(Modifier.heightIn(max = 232.dp).verticalScroll(rememberScrollState())) {
                    Text(question.text)
                    for (option in question.options) {
                        SuixingTextButton(onClick = { answer = option }) { Text(option) }
                    }
                }
                CompactOutlinedTextField(
                    value = answer,
                    onValueChange = { answer = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("输入回答") },
                    maxLines = 3,
                )
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(enabled = answer.isNotBlank(), onClick = {
                val submitted = answer
                scope.closeThen { onAnswer(submitted) }
            }) { Text("回答") }
        },
        dismissButton = { scope ->
            SuixingTextButton(onClick = { scope.closeThen { onAnswer(null) } }) { Text("跳过") }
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
                Spacer(Modifier.height(2.dp))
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

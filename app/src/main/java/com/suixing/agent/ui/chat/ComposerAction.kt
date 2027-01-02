package com.suixing.agent.ui.chat

import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage

internal enum class PrimaryChatAction { DISABLED, SEND, STEER, STOP, RESUME }

internal fun primaryChatAction(
    running: Boolean, textPresent: Boolean, attachmentPresent: Boolean, canResume: Boolean = false,
): PrimaryChatAction =
    when {
        running && (textPresent || attachmentPresent) -> PrimaryChatAction.STEER
        running -> PrimaryChatAction.STOP
        textPresent || attachmentPresent -> PrimaryChatAction.SEND
        canResume -> PrimaryChatAction.RESUME
        else -> PrimaryChatAction.DISABLED
    }

internal fun canResumeInterrupted(messages: List<StoredMessage>, activeRuns: Map<String, String>): Boolean {
    val turn = messages.indexOfLast { it.role == Roles.USER && !it.steer }
    if (turn < 0) return false
    val selected = activeRuns[messages[turn].id]
    for (i in messages.lastIndex downTo turn + 1) {
        val message = messages[i]
        if (selected != null && message.runId != selected) continue
        if (message.role != Roles.ASSISTANT || message.runId.isNullOrBlank()) return false
        return message.id == "interrupted-${message.runId}" ||
            message.text.endsWith("（由「任务被停止」原因，对话中断）") ||
            message.traceNote?.endsWith("连接中断，这一轮的回答可能不完整") == true
    }
    return false
}

package com.suixing.agent.ui.chat

import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerActionTest {
    @Test fun resumeOnlyReplacesAnIdleEmptyAction() {
        assertEquals(PrimaryChatAction.RESUME, primaryChatAction(false, false, false, true))
        assertEquals(PrimaryChatAction.SEND, primaryChatAction(false, false, true, true))
        assertEquals(PrimaryChatAction.SEND, primaryChatAction(false, true, false, true))
        assertEquals(PrimaryChatAction.STOP, primaryChatAction(true, false, false, true))
        assertEquals(PrimaryChatAction.STEER, primaryChatAction(true, true, false, true))
    }

    @Test fun resumeTracksTheLatestSelectedAnswerAndClearsOnANewTurn() {
        val question = StoredMessage("q", Roles.USER, "do it")
        val recovered = StoredMessage("interrupted-a", Roles.ASSISTANT, "中断", runId = "a")
        val finished = StoredMessage("done", Roles.ASSISTANT, "完成", runId = "b")
        val messages = listOf(question, recovered, finished)
        assertEquals(true, canResumeInterrupted(messages, mapOf("q" to "a")))
        assertEquals(false, canResumeInterrupted(messages, mapOf("q" to "b")))
        assertEquals(false, canResumeInterrupted(messages + question.copy(id = "next"), mapOf("q" to "a")))
        assertEquals(false, canResumeInterrupted(listOf(question, finished.copy(text = "示例：对话中断")), emptyMap()))
        assertEquals(true, canResumeInterrupted(listOf(question, finished.copy(text = "半截\n\n（由「任务被停止」原因，对话中断）")), emptyMap()))
    }

    @Test fun allEightInputStatesPreserveSendingAndStopContracts() {
        for (running in listOf(false, true)) for (text in listOf(false, true)) for (attachment in listOf(false, true)) {
            val expected = if (!text && !attachment) {
                if (running) PrimaryChatAction.STOP else PrimaryChatAction.DISABLED
            } else if (running) PrimaryChatAction.STEER else PrimaryChatAction.SEND
            assertEquals("running=$running text=$text attachment=$attachment", expected,
                primaryChatAction(running, text, attachment))
        }
    }
}

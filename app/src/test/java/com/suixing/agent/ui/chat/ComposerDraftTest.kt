package com.suixing.agent.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ComposerDraftTest {
    @Test fun deletingBeforeTheNextFramePublishesTheEmptyDraft() {
        val field = ComposerFieldState("")
        val edits = mutableListOf<String>()
        field.edit(TextFieldValue("a"), edits::add)
        field.edit(TextFieldValue(""), edits::add)
        assertEquals(listOf("a", ""), edits)
        assertEquals("", field.text.value)
    }

    @Test fun draftEchoPreservesImeCompositionAndCursorWhileExternalChangesMoveToTheEnd() {
        val field = ComposerFieldState("输入")
        val composing = TextFieldValue("输入", selection = TextRange(1), composition = TextRange(0, 2))
        field.edit(composing) { error("Selection alone must not publish a new draft") }
        field.syncDraft("输入")
        assertSame(composing, field.value)
        field.syncDraft("来自建议的文字")
        assertEquals(TextFieldValue("来自建议的文字", TextRange(7)), field.value)
        field.syncDraft("")
        assertEquals(TextFieldValue(""), field.value)
    }
}

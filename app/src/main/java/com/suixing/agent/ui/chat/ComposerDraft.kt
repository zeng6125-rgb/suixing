package com.suixing.agent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

@Stable
internal class ComposerFieldState(initial: String) {
    var value by mutableStateOf(TextFieldValue(initial, TextRange(initial.length)))
        private set
    val lines = mutableIntStateOf(1)
    val text = derivedStateOf { value.text }
    val hasText by derivedStateOf { value.text.isNotBlank() }

    fun edit(next: TextFieldValue, onInput: (String) -> Unit) {
        val changed = next.text != value.text
        value = next
        if (changed) onInput(next.text)
    }

    // An echo of a local edit must keep the selection and the IME composing range.
    fun syncDraft(draft: String) {
        if (draft != value.text) value = TextFieldValue(draft, TextRange(draft.length))
    }
}

@Composable
internal fun rememberComposerFieldState(
    actions: ChatScreenActions,
    conversationId: String,
): ComposerFieldState {
    val field = remember(actions, conversationId) { ComposerFieldState(actions.draftFor(conversationId).text) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Apply the latest draft on Main directly. A per-text effect can replay an older
    // value after the next keystroke has already reached the editor.
    LaunchedEffect(field, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            actions.drafts.collect { field.syncDraft(it[conversationId]?.text.orEmpty()) }
        }
    }
    return field
}

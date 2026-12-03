package com.suixing.agent.ui.chat.markdown

/** Every supported inline construct requires one of these ASCII characters (URLs/paths include '/'). */
internal fun literalInlineSource(text: String, from: Int = 0): Boolean {
    for (index in from until text.length) {
        val c = text[index]
        if (c <= '~' && (c == '\\' || c == '`' || c == '*' || c == '_' || c == '~' || c == '[' || c == '/')) {
            return false
        }
    }
    return true
}

/** Keep only the current source. Rewrites are checked in full; appends inspect their suffix. */
internal class InlineLiteralSource {
    private var previous = ""
    private var literal = true
    var lastWasAppend: Boolean = false
        private set

    fun accepts(text: String): Boolean {
        val appending = text.length >= previous.length && text.startsWith(previous)
        lastWasAppend = appending
        literal = if (appending) literal && literalInlineSource(text, previous.length) else literalInlineSource(text)
        previous = text
        return literal
    }
}

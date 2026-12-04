package com.suixing.agent.ui.chat.markdown

import androidx.compose.ui.text.AnnotatedString

/** Owned by one table and one palette/callback scope; never retains a screen globally. */
@androidx.compose.runtime.Stable
internal class TableInlineCache(
    private val maxEntries: Int = 192,
    private val maxChars: Int = 32 * 1024,
    private val maxEstimatedBytes: Long = 256 * 1024,
) {
    private data class Entry(val result: AnnotatedString, val estimatedBytes: Long)
    private val entries = LinkedHashMap<String, Entry>(16, .75f, true)
    private var chars = 0
    private var bytes = 0L

    init { require(maxEntries > 0 && maxChars > 0 && maxEstimatedBytes > 0) }

    fun getOrParse(
        source: String,
        caret: Boolean,
        cacheable: Boolean = true,
        parse: () -> AnnotatedString,
    ): AnnotatedString {
        // The active final cell already remembers its exact result at the call site. Its growing
        // prefixes are never revisited; retaining them would churn this cache and evict old cells.
        if (caret || !cacheable) return parse()
        entries[source]?.let { return it.result }
        val result = parse()
        val linksWeight = if (result.length > 0 && result.hasLinkAnnotations(0, result.length)) {
            result.getLinkAnnotations(0, result.length).size * 96L
        } else {
            0L
        }
        val weight = 96L + source.length * 2L + result.length * 2L +
            result.spanStyles.size * 64L + result.paragraphStyles.size * 64L +
            linksWeight
        if (source.length > maxChars || weight > maxEstimatedBytes) return result
        entries[source] = Entry(result, weight)
        chars += source.length
        bytes += weight
        while (entries.size > maxEntries || chars > maxChars || bytes > maxEstimatedBytes) {
            val oldest = entries.entries.iterator()
            val entry = oldest.next()
            chars -= entry.key.length
            bytes -= entry.value.estimatedBytes
            oldest.remove()
        }
        return result
    }
}

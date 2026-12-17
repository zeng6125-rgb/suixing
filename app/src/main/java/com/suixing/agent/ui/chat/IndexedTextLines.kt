package com.suixing.agent.ui.chat

/** Index line starts once. Only requested rows allocate a substring. */
internal class IndexedTextLines(
    private val source: String,
    private val universalNewlines: Boolean,
) : AbstractList<String>() {
    // The first row always starts at zero; a one-line result needs no table.
    private val starts: IntArray?
    override val size: Int

    init {
        var offsets: IntArray? = null
        var lineCount = 1
        // A long first line is common in expanded tool output (for example, minified JSON).
        // Skip its plain characters with a string search; dense output keeps the single scan.
        var index = if (source.length >= 1024) firstBreak() else 0
        while (index < source.length) {
            val character = source[index++]
            if (character != '\n' && !(universalNewlines && character == '\r')) continue
            if (character == '\r' && index < source.length && source[index] == '\n') index++

            val table = offsets ?: IntArray(16)
            offsets = if (lineCount == table.size) table.copyOf(table.size * 2) else table
            offsets[lineCount++] = index
        }
        starts = offsets
        size = lineCount
    }

    private fun firstBreak(): Int {
        val lf = source.indexOf('\n')
        if (!universalNewlines) return if (lf < 0) source.length else lf
        if (lf in 0..63) return 0
        val cr = source.indexOf('\r')
        val lfOrEnd = if (lf < 0) source.length else lf
        val crOrEnd = if (cr < 0) source.length else cr
        return minOf(lfOrEnd, crOrEnd)
    }

    override fun get(index: Int): String {
        if (index !in indices) throw IndexOutOfBoundsException("index=$index, size=$size")
        val offsets = starts ?: return source
        val start = offsets[index]
        if (index == lastIndex) return source.substring(start)
        var end = offsets[index + 1] - 1
        if (universalNewlines && source[end] == '\n' && end > start && source[end - 1] == '\r') end--
        return source.substring(start, end)
    }
}

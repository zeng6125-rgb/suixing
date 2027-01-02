package com.suixing.agent.ui.chat.markdown

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import com.suixing.agent.ui.drawer.drawerScrollPriority
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.chat.IdentityKey
import com.suixing.agent.R
import com.suixing.agent.ui.chat.LocalReadingTextKey
import com.suixing.agent.ui.chat.readingText
import com.suixing.agent.ui.components.LocalDecorationMotion
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------
// Block model + parser. Pure Kotlin: no Android or Compose types are involved,
// so the whole thing is exercised by plain JUnit tests.
// ---------------------------------------------------------------------------

@androidx.compose.runtime.Immutable
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    /**
     * **@Immutable 是性能关键**：`Bullet` 带 `List`/`Map` 字段，不标注时编译器判它 unstable
     * ⇒ `BulletBlock` 永远不可跳过，流式期每一拍都要把整份列表重新组合一遍。
     * 承诺成立：解析器每次新建这些集合，从不原地改。
     */
    @Immutable
    data class Bullet(
        val items: List<String>,
        val ordered: Boolean,
        /** Absolute nesting level, 0 = top level. */
        val depth: Int = 0,
        /**
         * The number the source's *first* item carried, for an ordered list; 1 for bullets.
         *
         * The literal number has to survive parsing, because the renderer cannot always count:
         * a caller that draws one line at a time (the thinking block does exactly that) hands the
         * parser a single `7. foo` line, and the only place that 7 exists is the source. Numbering
         * such a block from 1 is what made every item of a 51-item chain of thought read "1.".
         */
        val start: Int = 1,
        /** Nested lists belonging to each item, in source order. */
        val children: Map<Int, List<Bullet>> = emptyMap(),
    ) : MdBlock
    data class Code(val language: String, val code: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data object Rule : MdBlock
    /** 同 [Bullet]：表格是正文里最重的块之一，标注后 `TableBlock`/`TableRow` 才能被跳过。 */
    @Immutable
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
}

// Every pattern is compiled once, here. Building a Regex per line leaks native
// ICU buffers and has aborted the process before, so never move these inward.

internal const val MAX_LIST_DEPTH = 4

/**
 * The largest marker a list may start at.
 *
 * A number past this is a formatting accident, not a list position: the marker column is 22dp,
 * and a wider number would push the item text off its own row. It also keeps `start + index`
 * inside an Int for a source that wrote an absurd number.
 */
internal const val MAX_LIST_START = 9999

/**
 * The literal number a list marker carried, ready to be a [MdBlock.Bullet.start].
 *
 * Anything that cannot be a sensible start degrades to 1: a run of digits too long for an Int, or
 * one past [MAX_LIST_START].
 */
internal fun listStart(digits: String): Int = (digits.toIntOrNull() ?: 1).coerceIn(0, MAX_LIST_START)

fun parseMarkdown(source: String): List<MdBlock> {
    if (source.length < SettledBlocks.MIN_CHARS && '\n' !in source && '\r' !in source) {
        val line = source.trim()
        if (line.isEmpty()) return emptyList()
        if (ordinaryParagraphLine(line)) return listOf(MdBlock.Paragraph(line))
    }
    return parseMarkdown(source, null)
}

internal fun parseMarkdown(source: String, checkpoint: (() -> Unit)?): List<MdBlock> =
    parseMarkdownBlocks(source, checkpoint)

private fun parseMarkdownBlocks(
    source: String,
    checkpoint: (() -> Unit)?,
    fromIndex: Int = 0,
    onAppendableTail: ((AppendableMarkdownTail) -> Unit)? = null,
    sourceIsNormalized: Boolean = false,
    onStableBoundary: ((offset: Int, blockCount: Int) -> Unit)? = null,
): List<MdBlock> {
    checkpoint?.invoke()
    // **没有 CR 就不做两次全串 replace**：绝大多数文本只有 \n，原来无条件复制两遍整串。
    val normalized = if (sourceIsNormalized || source.indexOf('\r') < 0) source
        else source.replace("\r\n", "\n").replace('\r', '\n')
    require(fromIndex in 0..normalized.length)
    // Build only the tail's lines; don't first copy the complete suffix of an
    // ever-growing source. Each line is already the parser's owned String.
    val lines = ArrayList<String>(((normalized.length - fromIndex) / 48).coerceIn(16, 1024))
    var lineStart = fromIndex
    while (true) {
        val lineEnd = normalized.indexOf('\n', lineStart)
        if (lineEnd < 0) {
            lines += normalized.substring(lineStart)
            break
        }
        lines += normalized.substring(lineStart, lineEnd)
        lineStart = lineEnd + 1
    }
    val lineStarts = if (onStableBoundary != null || onAppendableTail != null) {
        var offset = 0
        IntArray(lines.size) { index -> offset.also { offset += lines[index].length + 1 } }
    } else null
    val blocks = ArrayList<MdBlock>(8)
    // **每行的"块首判定"只算一次**（优化清单 ui-P0）：原来一行正文要在 opensBlock 里重跑
    // 6 条正则，其中 4 条在派发阶段已对同一行跑过，边界行还要再跑一遍。
    val lineInfo = arrayOfNulls<LineInfo>(lines.size)
    fun info(i: Int, knownTrimmed: String? = null): LineInfo = lineInfo[i] ?: run {
        val rawLine = lines[i]
        val rawTrimmed = knownTrimmed ?: rawLine.trim()
        // Reject impossible block openers by their first non-whitespace character before scanning.
        val marker = rawTrimmed.firstOrNull()
        val empty = marker == null
        val fenceLang = if (marker == '`') parseFenceOpen(rawTrimmed) else null
        val headingLevel = if (marker == '#' && fenceLang == null) headingLevelOf(rawTrimmed) else 0
        val headingText = if (headingLevel > 0) headingTextOf(rawTrimmed, headingLevel) else null
        val rule = (marker == '-' || marker == '*' || marker == '_') && isRuleLine(rawTrimmed)
        val quote = marker == '>'
        val table = !empty && fenceLang == null && headingLevel == 0 && !rule && !quote && isTableStart(lines, i)
        val listCandidate = !empty && fenceLang == null && headingLevel == 0 && !rule && !quote && !table
        var listKind = LIST_NONE
        var listDepth = 0
        var listStart = 1
        var listContent: String? = null
        if (listCandidate) {
            var lead = 0
            var spaces = 0
            val n = rawLine.length
            while (lead < n && isMdSpace(rawLine[lead])) {
                spaces += if (rawLine[lead] == '\t') 2 else 1
                lead++
            }
            if ((marker == '-' || marker == '*' || marker == '+') &&
                lead < n && rawLine[lead] == marker && lead + 1 < n && isMdSpace(rawLine[lead + 1])
            ) {
                listKind = LIST_BULLET
                listDepth = (spaces / 2).coerceIn(0, MAX_LIST_DEPTH)
                var contentStart = lead + 2
                while (contentStart < n && isMdSpace(rawLine[contentStart])) contentStart++
                listContent = if (contentStart == n) "" else rawLine.substring(contentStart)
            } else if (marker in '0'..'9' && lead < n && rawLine[lead] in '0'..'9') {
                var d = lead
                var value = 0L
                var overflow = false
                while (d < n && rawLine[d] in '0'..'9') {
                    if (!overflow) {
                        value = value * 10L + (rawLine[d] - '0')
                        if (value > Int.MAX_VALUE) overflow = true
                    }
                    d++
                }
                if (d + 1 < n && (rawLine[d] == '.' || rawLine[d] == ')') && isMdSpace(rawLine[d + 1])) {
                    listKind = LIST_ORDERED
                    listDepth = (spaces / 2).coerceIn(0, MAX_LIST_DEPTH)
                    listStart = if (overflow) 1 else value.toInt().coerceIn(0, MAX_LIST_START)
                    var contentStart = d + 2
                    while (contentStart < n && isMdSpace(rawLine[contentStart])) contentStart++
                    listContent = if (contentStart == n) "" else rawLine.substring(contentStart)
                }
            }
        }
        LineInfo(
            trimmed = rawTrimmed,
            empty = empty,
            fenceLang = fenceLang,
            headingLevel = headingLevel,
            headingText = headingText,
            rule = rule,
            quote = quote,
            table = table,
            listKind = listKind,
            listDepth = listDepth,
            listStart = listStart,
            listContent = listContent,
        ).also { lineInfo[i] = it }
    }
    fun opensBlockAt(i: Int): Boolean {
        val c = info(i)
        return c.empty || c.fenceLang != null || c.headingLevel > 0 || c.rule || c.quote ||
            c.table || c.listKind != LIST_NONE
    }
    var index = 0
    fun listAtCurrentLine(depth: Int, isOrdered: Boolean): MdBlock.Bullet {
        val first = info(index)
        val start = if (isOrdered) first.listStart else 1
        val items = ArrayList<String>(4)
        var children: MutableMap<Int, MutableList<MdBlock.Bullet>>? = null
        while (index < lines.size) {
            checkpoint?.invoke()
            val item = info(index)
            if (item.listKind == LIST_NONE) break
            val itemOrdered = item.listKind == LIST_ORDERED
            val itemDepth = item.listDepth
            if (itemDepth < depth) break
            if (itemDepth > depth && items.isNotEmpty()) {
                val map = children ?: HashMap<Int, MutableList<MdBlock.Bullet>>(4).also { children = it }
                map.getOrPut(items.lastIndex) { ArrayList(2) } +=
                    listAtCurrentLine(itemDepth, itemOrdered)
                continue
            }
            if (itemDepth != depth || itemOrdered != isOrdered) break
            items += item.listContent.orEmpty()
            index++
        }
        return MdBlock.Bullet(items, isOrdered, depth, start, children ?: emptyMap())
    }
    while (index < lines.size) {
        checkpoint?.invoke()
        val line = lines[index]
        val trimmed = lineInfo[index]?.trimmed ?: line.trim()
        // **空行先返回，四条正则一次都不跑**（原实现把四条 matchEntire 全算完才进 when，
        // 而 when 的第一支就是 `trimmed.isEmpty()` —— 空行白跑 4 次匹配，流式期间每 40ms
        // 一次全量解析时这就是纯浪费）。顺序与原来完全一致，只是把空行提前。
        if (trimmed.isEmpty()) {
            // Only the parser's outer loop knows this blank line is outside a code
            // block/table/list. Never infer these boundaries from backtick counts.
            if (line.isEmpty() && lineStarts != null && index > 0 && lineStarts[index] < normalized.length - fromIndex) {
                onStableBoundary?.invoke(lineStarts[index] + 1, blocks.size)
            }
            index++
            continue
        }
        val cached = info(index, trimmed)
        val fenceLang = cached.fenceLang
        when {
            fenceLang != null -> {
                val openingIndex = index
                val body = StringBuilder()
                index++
                while (index < lines.size && !isFenceClose(lines[index])) {
                    checkpoint?.invoke()
                    if (index > openingIndex + 1) body.append('\n')
                    body.append(lines[index])
                    index++
                }
                // A missing closing fence means the answer is still streaming in.
                val closed = index < lines.size
                if (closed) index++
                // An empty body never becomes a box: a stray fence line (or a pair of
                // them) used to paint a grey slab with a copy button and nothing in it.
                // A fence written on the same line as its content never reaches this
                // branch at all — the opening test is matchEntire-strict — so it stays
                // prose and nothing leaks into a code block.
                val code = body.toString()
                if (code.isNotBlank()) {
                    blocks += MdBlock.Code(fenceLang, code)
                    if (!closed && onAppendableTail != null && lineStarts != null) {
                        val last = lines.last().trim()
                        onAppendableTail(AppendableMarkdownTail.Code(
                            language = fenceLang,
                            bodyStart = fromIndex + lineStarts[openingIndex] + line.length + 1,
                            lastLineStart = fromIndex + lineStarts.last(),
                            lastLineIsBody = hasNonBacktick(last),
                        ))
                    }
                }
            }
            cached.headingLevel > 0 -> {
                blocks += MdBlock.Heading(cached.headingLevel, cached.headingText.orEmpty())
                index++
            }
            cached.rule -> {
                blocks += MdBlock.Rule
                index++
            }
            cached.quote -> {
                val quoted = StringBuilder()
                var firstQuoteLine = true
                while (index < lines.size) {
                    val raw = lines[index]
                    var ws = 0
                    while (ws < raw.length && raw[ws].isWhitespace()) ws++
                    if (ws >= raw.length || raw[ws] != '>') break
                    checkpoint?.invoke()
                    var bodyStart = ws + 1
                    if (bodyStart < raw.length && raw[bodyStart] == ' ') bodyStart++
                    if (firstQuoteLine) firstQuoteLine = false else quoted.append('\n')
                    quoted.append(raw, bodyStart, raw.length)
                    index++
                }
                blocks += MdBlock.Quote(quoted.toString())
            }
            cached.table -> {
                val header = splitTableRow(trimmed)
                val rows = ArrayList<List<String>>(4)
                index += 2
                while (index < lines.size) {
                    checkpoint?.invoke()
                    val row = lines[index].trim()
                    if (row.isEmpty() || !row.contains('|')) break
                    rows += splitTableRow(row, header.size)
                    index++
                }
                blocks += MdBlock.Table(header, rows)
                if (index == lines.size && rows.isNotEmpty() && onAppendableTail != null && lineStarts != null) {
                    onAppendableTail(AppendableMarkdownTail.Table(
                        header, rows.dropLast(1), fromIndex + lineStarts.last(), rows.last(),
                    ))
                } else if (index == lines.lastIndex && lines[index].isBlank() &&
                    onAppendableTail != null && lineStarts != null
                ) {
                    onAppendableTail(AppendableMarkdownTail.Table(
                        header, rows, fromIndex + lineStarts.last(), null,
                    ))
                }
            }
            cached.listKind != LIST_NONE -> {
                blocks += listAtCurrentLine(cached.listDepth, isOrdered = cached.listKind == LIST_ORDERED)
            }
            else -> {
                val firstLine = info(index).trimmed
                index++
                val text: String
                var completedPrefixEnd = 0
                if (index >= lines.size || opensBlockAt(index)) {
                    text = firstLine
                } else {
                    val paragraph = StringBuilder(firstLine.length + 64).append(firstLine)
                    while (index < lines.size && !opensBlockAt(index)) {
                        checkpoint?.invoke()
                        paragraph.append('\n')
                        completedPrefixEnd = paragraph.length
                        paragraph.append(info(index).trimmed)
                        index++
                    }
                    text = paragraph.toString()
                }
                blocks += MdBlock.Paragraph(text)
                if (index == lines.size && onAppendableTail != null && lineStarts != null &&
                    ordinaryParagraphLine(lines.last())
                ) {
                    val completedLines = if (completedPrefixEnd == 0) "" else text.substring(0, completedPrefixEnd)
                    onAppendableTail(AppendableMarkdownTail.Paragraph(
                        fromIndex + lineStarts.last(), completedLines,
                    ))
                }
            }
        }
    }
    return blocks
}

private const val LIST_NONE = 0
private const val LIST_BULLET = 1
private const val LIST_ORDERED = 2

private fun hasNonBacktick(text: String): Boolean {
    for (index in 0 until text.length) if (text[index] != '`') return true
    return false
}

private fun isMdSpace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'

private fun parseFenceOpen(trimmed: String): String? {
    val n = trimmed.length
    var p = 0
    while (p < n && trimmed[p] == '`') p++
    if (p < 3) return null
    while (p < n && isMdSpace(trimmed[p])) p++
    val langStart = p
    while (p < n) {
        val ch = trimmed[p]
        if (ch == '`' || isMdSpace(ch)) return null
        p++
    }
    return if (langStart == n) "" else trimmed.substring(langStart)
}

private fun isFenceClose(rawLine: String): Boolean {
    var start = 0
    var end = rawLine.length
    while (start < end && rawLine[start] <= ' ') start++
    while (end > start && rawLine[end - 1] <= ' ') end--
    if (end - start < 3) return false
    for (i in start until end) if (rawLine[i] != '`') return false
    return true
}

private fun headingLevelOf(trimmed: String): Int {
    var level = 0
    val n = trimmed.length
    while (level < n && level < 6 && trimmed[level] == '#') level++
    return if (level == 0 || level >= n || !isMdSpace(trimmed[level])) 0 else level
}

private fun headingTextOf(trimmed: String, level: Int): String {
    var start = level + 1
    val n = trimmed.length
    while (start < n && isMdSpace(trimmed[start])) start++
    return if (start >= n) "" else trimmed.substring(start)
}

private fun isRuleLine(trimmed: String): Boolean {
    val marker = trimmed[0]
    var count = 0
    for (i in 0 until trimmed.length) {
        val ch = trimmed[i]
        if (ch == marker) count++ else if (!isMdSpace(ch)) return false
    }
    return count >= 3
}

private fun isTableCellDelimiterRange(line: String, start: Int, end: Int): Boolean {
    var s = start
    var e = end
    while (s < e && line[s].isWhitespace()) s++
    while (e > s && line[e - 1].isWhitespace()) e--
    if (e <= s) return false
    if (line[s] == ':') s++
    if (e > s && line[e - 1] == ':') e--
    if (e <= s) return false
    for (i in s until e) if (line[i] != '-') return false
    return true
}

/** Count table cells without allocating substrings; optionally require every cell to be a delimiter. */
private fun countTableRowCells(line: String, requireDelimiter: Boolean): Int {
    var start = 0
    var end = line.length
    while (start < end && line[start].isWhitespace()) start++
    while (end > start && line[end - 1].isWhitespace()) end--
    if (start < end && line[start] == '|') start++
    if (start < end && line[end - 1] == '|' && (end - start < 2 || line[end - 2] != '\\')) end--
    var count = 0
    while (true) {
        var pipe = line.indexOf('|', start)
        while (pipe > start && pipe < end && line[pipe - 1] == '\\') {
            pipe = line.indexOf('|', pipe + 1)
        }
        val cellEnd = if (pipe >= 0 && pipe < end) pipe else end
        if (requireDelimiter && !isTableCellDelimiterRange(line, start, cellEnd)) return -1
        count++
        if (cellEnd == end) return count
        start = cellEnd + 1
    }
}

/** 一行在"是不是块首"上的全部判定结果（解析期按行缓存，见 [parseMarkdown]）。 */
private class LineInfo(
    val trimmed: String,
    val empty: Boolean,
    val fenceLang: String?,
    val headingLevel: Int,
    val headingText: String?,
    val rule: Boolean,
    val quote: Boolean,
    val table: Boolean,
    val listKind: Int,
    val listDepth: Int,
    val listStart: Int,
    val listContent: String?,
)

private fun isTableStart(lines: List<String>, index: Int): Boolean {
    val headerLine = lines[index]
    if (!headerLine.contains('|')) return false
    val separator = lines.getOrNull(index + 1) ?: return false
    // GFM permits optional outer pipes. What must match is the number of header
    // and delimiter cells; otherwise an ordinary pipe-containing line is prose.
    if (!separator.contains('-') || !separator.contains('|')) return false
    val delimiterCells = countTableRowCells(separator, requireDelimiter = true)
    return delimiterCells > 0 && countTableRowCells(headerLine, requireDelimiter = false) == delimiterCells
}

/** Trim optional outer pipes and cells without copying the whole row or an intermediate split list. */
internal fun splitTableRow(line: String, columnCount: Int? = null): List<String> {
    var start = 0
    var end = line.length
    while (start < end && line[start].isWhitespace()) start++
    while (end > start && line[end - 1].isWhitespace()) end--
    if (start < end && line[start] == '|') start++
    if (start < end && line[end - 1] == '|' && (end - start < 2 || line[end - 2] != '\\')) end--
    val cells = ArrayList<String>(columnCount ?: 8)
    while (true) {
        var pipe = line.indexOf('|', start)
        var cellEscapedPipe = false
        while (pipe > start && pipe < end && line[pipe - 1] == '\\') {
            cellEscapedPipe = true
            pipe = line.indexOf('|', pipe + 1)
        }
        val cellEnd = if (pipe >= 0 && pipe < end) pipe else end
        var cellStart = start
        var trimmedEnd = cellEnd
        while (cellStart < trimmedEnd && line[cellStart].isWhitespace()) cellStart++
        while (trimmedEnd > cellStart && line[trimmedEnd - 1].isWhitespace()) trimmedEnd--
        val cell = line.substring(cellStart, trimmedEnd)
        cells.add(if (cellEscapedPipe) cell.replace("\\|", "|") else cell)
        if (cellEnd == end) {
            if (columnCount == null || cells.size == columnCount) return cells
            return List(columnCount) { cells.getOrElse(it) { "" } }
        }
        start = cellEnd + 1
    }
}

// ---------------------------------------------------------------------------
// Inline scanner. One left-to-right pass with recursive descent for nesting;
// an unmatched marker is written back out as literal text, which is what
// half-streamed answers look like.
// ---------------------------------------------------------------------------

private val EMPTY_SPAN = SpanStyle()

/**
 * 文件路径的点击回调（LINK-CLICK-SPEC §3.2）。宿主（ChatScreen）在会话页顶层 provide 一次，
 * 所有 [InlineText] 叶子就地读取 —— 四个 MarkdownText 调用点与中间各层 block composable 都
 * **不用加参数**。null（默认）时路径只是带色文本、不可点。
 */
val LocalPathClick = compositionLocalOf<((String) -> Unit)?> { null }
private val BOLD_SPAN = SpanStyle(fontWeight = FontWeight.SemiBold)
private val ITALIC_SPAN = SpanStyle(fontStyle = FontStyle.Italic)
private val STRIKE_SPAN = SpanStyle(textDecoration = TextDecoration.LineThrough)
private const val URL_HTTPS = "https://"
private const val URL_HTTP = "http://"
private const val URL_STOP = "<>\"`"
private const val URL_TRAILING = ".,;:!?*_~'\""
private const val ESCAPABLE = "*_`~[]()\\"

// Bare paths require a recognizable root. Markdown targets may also be project-relative.
private val PATH_ROOTS = arrayOf(
    "~/", "./", "file://",
    "/sdcard/", "/storage/emulated/", "/storage/self/primary/",
    "/data/data/", "/data/local/tmp/", "/data/user/",
)

private fun pathTag(path: String) = if (path.startsWith("file:")) path else "file:$path"

private fun isFilePath(s: String): Boolean =
    PATH_ROOTS.any { s.startsWith(it) } ||
        (!s.startsWith('/') && !s.startsWith('#') && ':' !in s.substringBefore('/') &&
            ('/' in s || s.lastIndexOf('.') in 1 until s.lastIndex))

private fun localPath(tag: String): String? {
    val path = tag.removePrefix("file:")
    if (!path.startsWith("//") && '%' !in path) return path
    val uri = runCatching { java.net.URI(path) }.getOrNull() ?: return path.takeUnless { it.startsWith("//") }
    if (uri.rawAuthority != null && uri.rawAuthority != "localhost") return null
    return buildString {
        append(uri.path)
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }
}

fun inlineMarkdown(
    text: String,
    codeBackground: Color = Color.Unspecified,
    codeColor: Color = Color.Unspecified,
    linkColor: Color = Color.Unspecified,
    baseWeight: FontWeight? = null,
): AnnotatedString = if (baseWeight == null && literalInlineSource(text)) AnnotatedString(text) else InlineScanner(
    text = text,
    codeBackground = codeBackground,
    codeColor = codeColor,
    linkColor = linkColor,
    baseWeight = baseWeight,
    onUrlClick = null,
).scan()

/** Linkifies literal source with the same URL/path boundaries and click handling as Markdown. */
internal fun plainTextLinks(
    text: String,
    linkColor: Color = Color.Unspecified,
    onPathClick: ((String) -> Unit)? = null,
): AnnotatedString = if ('/' !in text) AnnotatedString(text) else InlineScanner(
    text = text,
    codeBackground = Color.Unspecified,
    codeColor = Color.Unspecified,
    linkColor = linkColor,
    baseWeight = null,
    onUrlClick = null,
    onPathClick = onPathClick,
    parseMarkup = false,
).scan()

/** Construct the complete inline result for row caches and streaming tests. */
internal fun scanInlineMarkdown(
    text: String,
    codeBackground: Color = Color.Unspecified,
    codeColor: Color = Color.Unspecified,
    linkColor: Color = Color.Unspecified,
    baseWeight: FontWeight? = null,
    onUrlClick: ((String) -> Unit)? = null,
    onPathClick: ((String) -> Unit)? = null,
    codeFontSize: TextUnit = TextUnit.Unspecified,
    appendCaret: Boolean = false,
    searchState: InlineSearchState? = null,
    appendOnly: Boolean = false,
): AnnotatedString = buildInlineMarkdown(
    text = text,
    codeBackground = codeBackground,
    codeColor = codeColor,
    linkColor = linkColor,
    baseWeight = baseWeight,
    onUrlClick = onUrlClick,
    onPathClick = onPathClick,
    codeFontSize = codeFontSize,
    appendCaret = appendCaret,
    searchState = searchState,
    appendOnly = appendOnly,
    cacheNative = true,
)

private fun buildInlineMarkdown(
    text: String,
    codeBackground: Color,
    codeColor: Color,
    linkColor: Color,
    baseWeight: FontWeight? = null,
    onUrlClick: ((String) -> Unit)?,
    onPathClick: ((String) -> Unit)?,
    codeFontSize: TextUnit,
    appendCaret: Boolean,
    searchState: InlineSearchState?,
    appendOnly: Boolean,
    cacheNative: Boolean,
    prebuiltLinkStyle: SpanStyle? = null,
    prebuiltPathStyle: SpanStyle? = null,
    prebuiltCodeStyle: SpanStyle? = null,
): AnnotatedString {
    if (baseWeight == null && literalInlineSource(text)) {
        searchState?.update(text, appendOnly)
        return codeBlockAnnotatedText(text, appendCaret)
    }
    val prepared = NativeMarkdown.inlineRuns(text)
        ?: if (cacheNative) NativeMarkdown.parseInline(text) else NativeMarkdown.parseInlineUnretained(text)
    if (prepared != null && prepared.size == 1 && baseWeight == null) {
        val single = prepared[0]
        if (single.style == 0 && single.link == null) return codeBlockAnnotatedText(single.text, appendCaret)
    }
    if (prepared == null) searchState?.update(text, appendOnly)
    return InlineScanner(
        text = text,
        codeBackground = codeBackground,
        codeColor = codeColor,
        linkColor = linkColor,
        baseWeight = baseWeight,
        onUrlClick = onUrlClick,
        onPathClick = onPathClick,
        codeFontSize = codeFontSize,
        searchState = searchState,
        prebuiltLinkStyle = prebuiltLinkStyle,
        prebuiltPathStyle = prebuiltPathStyle,
        prebuiltCodeStyle = prebuiltCodeStyle,
    ).scan(appendCaret, prepared)
}

/** Pure entry for checking that scanned text and annotations survive the final caret append. */
internal fun inlineMarkdownWithCaret(
    text: String,
    codeBackground: Color = Color.Unspecified,
    codeColor: Color = Color.Unspecified,
    linkColor: Color = Color.Unspecified,
    baseWeight: FontWeight? = null,
): AnnotatedString = scanInlineMarkdown(
    text = text,
    codeBackground = codeBackground,
    codeColor = codeColor,
    linkColor = linkColor,
    baseWeight = baseWeight,
    appendCaret = true,
)

private data class LinkTarget(val labelStart: Int, val labelEnd: Int, val url: String, val end: Int)

private class InlineScanner(
    private val text: String,
    private val codeBackground: Color,
    private val codeColor: Color,
    private val linkColor: Color,
    private val baseWeight: FontWeight?,
    private val onUrlClick: ((String) -> Unit)?,
    // 文件路径由调用方分发，URL 由 onUrlClick / LocalUriHandler 处理。
    // null 时路径只是带色文本、不可点。
    private val onPathClick: ((String) -> Unit)? = null,
    // Inline code's size. Unspecified inherits the text around it, which is what the pure
    // entry point wants; the renderer passes the 13sp body slot instead.
    private val codeFontSize: TextUnit = TextUnit.Unspecified,
    // The weight of **bold**. MarkdownTest pins the pure entry point to Bold, and the
    // renderer draws the app's own ruling (semibold), so the two travel as a parameter
    // rather than one of them silently winning.
    // One current streaming tail retains only failure frontiers between adjacent prefixes.
    private val searchState: InlineSearchState? = null,
    private val parseMarkup: Boolean = true,
    prebuiltLinkStyle: SpanStyle? = null,
    prebuiltPathStyle: SpanStyle? = null,
    prebuiltCodeStyle: SpanStyle? = null,
) {
    private lateinit var out: AnnotatedString.Builder
    private val delimiters by lazy(LazyThreadSafetyMode.NONE) {
        searchState?.delimiters ?: InlineDelimiterSearch(text)
    }
    private val links by lazy(LazyThreadSafetyMode.NONE) {
        searchState?.links ?: InlineLinkSearch(text)
    }
    private var _linkStyle: SpanStyle? = prebuiltLinkStyle
    private val linkStyle: SpanStyle
        get() = _linkStyle ?: SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline).also { _linkStyle = it }
    // 文件路径：主色但**无下划线**（LINK-CLICK-SPEC §2.1）——与 URL 区分，符合「链接才带下划线」的直觉。
    private var _pathStyle: SpanStyle? = prebuiltPathStyle
    private val pathStyle: SpanStyle
        get() = _pathStyle ?: SpanStyle(color = linkColor).also { _pathStyle = it }
    private var _codeStyle: SpanStyle? = prebuiltCodeStyle
    private val codeStyle: SpanStyle
        get() = _codeStyle ?: SpanStyle(
            background = codeBackground,
            color = codeColor,
            fontFamily = FontFamily.Monospace,
            fontSize = codeFontSize,
        ).also { _codeStyle = it }
    private var _urlListener: LinkInteractionListener? = null
    private val urlListener: LinkInteractionListener?
        get() = onUrlClick?.let { cb ->
            _urlListener ?: LinkInteractionListener { annotation ->
                (annotation as? LinkAnnotation.Url)?.let { cb(it.url) }
            }.also { _urlListener = it }
        }
    private var _pathListener: LinkInteractionListener? = null
    private val pathListener: LinkInteractionListener?
        get() = onPathClick?.let { cb ->
            _pathListener ?: LinkInteractionListener { annotation ->
                (annotation as? LinkAnnotation.Clickable)?.let { localPath(it.tag)?.let(cb) }
            }.also { _pathListener = it }
        }

    fun scan(
        appendCaret: Boolean = false,
        prepared: List<NativeInlineRun>? = if (parseMarkup) NativeMarkdown.inlineRuns(text) else null,
    ): AnnotatedString {
        if (prepared != null && prepared.size == 1 && baseWeight == null) {
            val single = prepared[0]
            if (single.style == 0 && single.link == null) return codeBlockAnnotatedText(single.text, appendCaret)
        }
        out = AnnotatedString.Builder(text.length + if (appendCaret) 1 else 0)
        val base = if (baseWeight == null) EMPTY_SPAN else SpanStyle(fontWeight = baseWeight)
        // Only consume exact-text runs prepared by the cold-document worker here.
        // Streaming searchState still updates upstream before a later append resumes it.
        if (prepared == null) {
            emit(0, text.length, base, null)
        } else {
            for (index in 0 until prepared.size) {
                val run = prepared[index]
                val style = styleForNativeRun(base, baseWeight == null, run.style)
                val tag = when {
                    run.link != null -> run.link
                    run.style and 8 != 0 -> codePath(run.text, 1, run.text.lastIndex)
                    else -> null
                }
                addRun(run.text, if (tag != null && run.link == null) mergeSpan(style, pathStyle) else style, tag)
            }
        }
        if (appendCaret) out.append(CARET_PLACEHOLDER)
        return out.toAnnotatedString()
    }

    private fun mergeSpan(base: SpanStyle, extra: SpanStyle): SpanStyle =
        if (base === EMPTY_SPAN) extra else base.merge(extra)

    private fun styleForNativeRun(base: SpanStyle, noBaseWeight: Boolean, bits: Int): SpanStyle {
        if (noBaseWeight) {
            when (bits) {
                0 -> return EMPTY_SPAN
                1 -> return BOLD_SPAN
                2 -> return ITALIC_SPAN
                4 -> return STRIKE_SPAN
                8 -> return codeStyle
                16 -> return UNDERLINE_SPAN
                32 -> return pathStyle
            }
        } else if (bits == 0) {
            return base
        }
        var style = base
        if (bits and 1 != 0) style = mergeSpan(style, BOLD_SPAN)
        if (bits and 2 != 0) style = mergeSpan(style, ITALIC_SPAN)
        if (bits and 4 != 0) style = mergeSpan(style, STRIKE_SPAN)
        if (bits and 16 != 0) style = mergeSpan(style, UNDERLINE_SPAN)
        if (bits and 32 != 0) style = mergeSpan(style, pathStyle)
        if (bits and 8 != 0) style = mergeSpan(style, codeStyle)
        return style
    }

    private fun flushSegment(
        escapedBuffer: StringBuilder?,
        literalStart: Int,
        end: Int,
        style: SpanStyle,
        link: String?,
    ) {
        if (escapedBuffer == null) {
            addRun(text, literalStart, end, style, link)
        } else {
            escapedBuffer.append(text, literalStart, end)
            addRun(escapedBuffer, 0, escapedBuffer.length, style, link)
        }
    }

    private fun emit(from: Int, to: Int, style: SpanStyle, link: String?) {
        var escapedBuffer: StringBuilder? = null
        var literalStart = from
        var i = from
        while (i < to) {
            val c = text[i]
            when {
                parseMarkup && c == '\\' && i + 1 < to && ESCAPABLE.indexOf(text[i + 1]) >= 0 -> {
                    val buffer = escapedBuffer ?: StringBuilder().also { escapedBuffer = it }
                    buffer.append(text, literalStart, i)
                    buffer.append(text[i + 1])
                    i += 2
                    literalStart = i
                }
                parseMarkup && c == '`' -> {
                    val close = delimiters.findClosing('`', 1, i + 1, to)
                    if (close < 0) {
                        i++
                    } else {
                        flushSegment(escapedBuffer, literalStart, i, style, link)
                        escapedBuffer = null
                        // Thin spaces either side of the code. A SpanStyle background has no
                        // padding and no corner radius — Compose inline spans cannot express
                        // either — so the breathing room has to be characters. They are real
                        // characters in the output, which the tests assert.
                        addCodeRun(i + 1, close, mergeSpan(style, codeStyle), link)
                        i = close + 1
                        literalStart = i
                    }
                }
                parseMarkup && (c == '*' || c == '_') -> {
                    // Only single versus double matters; repeatedly counting the
                    // remainder of one unmatched run would itself be quadratic.
                    val len = if (i + 1 < to && text[i + 1] == c) 2 else 1
                    val close = delimiters.findClosing(c, len, i + len, to)
                    if (close < 0) {
                        i += len
                    } else {
                        flushSegment(escapedBuffer, literalStart, i, style, link)
                        escapedBuffer = null
                        val inner = mergeSpan(style, if (len == 2) BOLD_SPAN else ITALIC_SPAN)
                        emit(i + len, close, inner, link)
                        i = close + len
                        literalStart = i
                    }
                }
                parseMarkup && c == '~' && i + 1 < to && text[i + 1] == '~' -> {
                    val close = delimiters.findClosing('~', 2, i + 2, to)
                    if (close < 0) {
                        i += 2
                    } else {
                        flushSegment(escapedBuffer, literalStart, i, style, link)
                        escapedBuffer = null
                        emit(i + 2, close, mergeSpan(style, STRIKE_SPAN), link)
                        i = close + 2
                        literalStart = i
                    }
                }
                parseMarkup && c == '[' -> {
                    val target = parseLink(i, to)
                    if (target == null) {
                        i++
                    } else {
                        flushSegment(escapedBuffer, literalStart, i, style, link)
                        escapedBuffer = null
                        // 目标可能是 URL 或文件路径（spec §1.1 两种都允许）。路径用 pathStyle（无
                        // 下划线）并加 `file:` 前缀，addRun 据此挂 Clickable 而非 Url。
                        val isPath = isFilePath(target.url)
                        val resolvedLink = when {
                            !isPath -> target.url
                            onPathClick != null -> pathTag(target.url)
                            else -> null
                        }
                        emit(
                            target.labelStart, target.labelEnd,
                            mergeSpan(style, if (isPath) pathStyle else linkStyle),
                            resolvedLink,
                        )
                        i = target.end
                        literalStart = i
                    }
                }
                // Bare urls are only auto-linked outside a label, so a link never nests.
                link == null && c == 'h' && startsUrl(i, to) -> {
                    val end = urlEnd(i, to)
                    flushSegment(escapedBuffer, literalStart, i, style, link)
                    escapedBuffer = null
                    val url = text.substring(i, end)
                    addRun(url, mergeSpan(style, linkStyle), url)
                    i = end
                    literalStart = i
                }
                link == null && (c == '/' || c == '~' || c == '.' || c == 'f') && startsPath(i, to) -> {
                    val end = pathEnd(i, to)
                    if (end <= i) {
                        i++
                    } else {
                        flushSegment(escapedBuffer, literalStart, i, style, link)
                        escapedBuffer = null
                        val listener = pathListener
                        if (listener == null) {
                            addRun(text, i, end, mergeSpan(style, pathStyle), null)
                        } else {
                            addPathRun(text.substring(i, end), mergeSpan(style, pathStyle), listener)
                        }
                        i = end
                        literalStart = i
                    }
                }
                else -> {
                    i++
                }
            }
        }
        flushSegment(escapedBuffer, literalStart, to, style, link)
    }

    private fun codePath(source: String, start: Int, end: Int): String? {
        if (onPathClick == null || end <= start) return null
        if (PATH_ROOTS.any { start + it.length <= end && source.startsWith(it, start) }) {
            return pathTag(source.substring(start, end))
        }
        var slash = -1
        var dot = -1
        for (i in start until end) when (val c = source[i]) {
            '/' -> slash = i
            '.' -> dot = i
            else -> if (c.isWhitespace() || c in ":()=|") return null
        }
        if (slash <= start || (slash != end - 1 && dot <= slash)) return null
        return pathTag(source.substring(start, end))
    }

    private fun addCodeRun(runStart: Int, runEnd: Int, style: SpanStyle, link: String?) {
        val outputStart = out.length
        out.append(THIN)
        out.append(text, runStart, runEnd)
        out.append(THIN)
        val path = if (link == null) codePath(text, runStart, runEnd) else null
        applyRunAnnotations(outputStart, out.length, if (path == null) style else mergeSpan(style, pathStyle), link ?: path)
    }

    private fun addRun(run: String, style: SpanStyle, link: String?) {
        addRun(run, 0, run.length, style, link)
    }

    private fun addRun(run: CharSequence, runStart: Int, runEnd: Int, style: SpanStyle, link: String?) {
        if (runStart == runEnd) return
        val outputStart = out.length
        out.append(run, runStart, runEnd)
        applyRunAnnotations(outputStart, out.length, style, link)
    }

    private fun addPathRun(path: String, style: SpanStyle, listener: LinkInteractionListener) {
        if (path.isEmpty()) return
        val outputStart = out.length
        out.append(path)
        val outputEnd = out.length
        if (style !== EMPTY_SPAN && style != EMPTY_SPAN) out.addStyle(style, outputStart, outputEnd)
        out.addLink(
            LinkAnnotation.Clickable(
                tag = pathTag(path),
                linkInteractionListener = listener,
            ),
            outputStart,
            outputEnd,
        )
    }

    private fun applyRunAnnotations(outputStart: Int, outputEnd: Int, style: SpanStyle, link: String?) {
        if (style !== EMPTY_SPAN && style != EMPTY_SPAN) out.addStyle(style, outputStart, outputEnd)
        // LinkAnnotation.Url is stable in ui-text 1.7.x and Text itself wires the
        // click handling, so no ClickableText and no pointerInput hit testing.
        if (link == null) return
        if (link.startsWith("file:")) {
            // 文件路径（LINK-CLICK-SPEC §1.3/§3.2）：只在有 onPathClick 回调时才可点 —— 没有回调的
            // Clickable 会「看着能点、点了没反应」，比不加更糟。回调解掉 `file:` 前缀后拿到路径，
            // 调用方分发网页文件或文件菜单。URL 由 onUrlClick / LocalUriHandler 处理。
            val listener = pathListener
            if (listener != null) {
                out.addLink(
                    LinkAnnotation.Clickable(
                        tag = link,
                        linkInteractionListener = listener,
                    ),
                    outputStart,
                    outputEnd,
                )
            }
        } else {
            // URL **恒挂** annotation：有回调用回调，没回调时 listener=null，Compose 的 Text 用
            // LocalUriHandler 分发，软件内由内置浏览器接管网页链接。
            // 旧代码只在有回调时才挂，而四个调用点都没传回调 ⇒ URL 有下划线却点不动，这是 bug。
            out.addLink(
                LinkAnnotation.Url(
                    url = link,
                    linkInteractionListener = urlListener,
                ),
                outputStart,
                outputEnd,
            )
        }
    }

    private fun startsUrl(index: Int, to: Int): Boolean {
        if (index > 0) {
            val before = text[index - 1]
            if (before in 'a'..'z' || before in 'A'..'Z' || before in '0'..'9' || before == '_') return false
        }
        if (index + URL_HTTPS.length <= to && text.startsWith(URL_HTTPS, index)) return true
        return index + URL_HTTP.length <= to && text.startsWith(URL_HTTP, index)
    }

    // CJK prose can touch an absolute path. ASCII word/path continuations cannot:
    // this also avoids picking an embedded /sdcard out of a larger path or URL.
    private fun startsPath(index: Int, to: Int): Boolean {
        if (index + 2 > to) return false
        if (index > 0) {
            val before = text[index - 1]
            if (before in 'a'..'z' || before in 'A'..'Z' || before in '0'..'9' || before == '_' || before == '/' || before == '.') return false
        }
        for (root in PATH_ROOTS) {
            if (index + root.length <= to && text.regionMatches(index, root, 0, root.length)) return true
        }
        return false
    }

    // 路径末尾：吃到空白/引号/尖括号/反引号为止，再剥掉句末标点与尾斜杠（§1.3：末尾 / 视为目录，
    // 但这里不识别目录，只保证不把 '.' 或 '，' 这种吃进路径）。与 urlEnd 同构，但用路径的停止集。
    private fun pathEnd(from: Int, to: Int): Int {
        var end = from
        var opens = 0
        var closes = 0
        while (end < to) {
            val c = text[end]
            if (c.isWhitespace() || c == '"' || c == '<' || c == '>' || c == '`' ||
                c == '，' || c == '。' || c == '；' || c == '：' || c == '、' ||
                c == '）' || c == '》' || c == '】' || c == '」'
            ) break
            if (c == '(') opens++
            if (c == ')') closes++
            end++
        }
        val minimum = if (text[from] == '~' || text[from] == '.') from + 2 else from
        while (end > minimum) {
            val c = text[end - 1]
            if (c in URL_TRAILING || c == '/') { end--; continue }
            if (c == ')' && closes > opens) { closes--; end--; continue }
            break
        }
        return end
    }

    private fun urlEnd(from: Int, to: Int): Int {
        var end = from
        var opens = 0
        var closes = 0
        while (end < to) {
            val c = text[end]
            if (c.isWhitespace() || URL_STOP.indexOf(c) >= 0) break
            if (c == '(') opens++
            if (c == ')') closes++
            end++
        }
        while (end > from) {
            val c = text[end - 1]
            if (URL_TRAILING.indexOf(c) >= 0) {
                end--
                continue
            }
            // A trailing ")" only belongs to the url when it is balanced.
            if (c == ')' && opens < closes) {
                closes--
                end--
                continue
            }
            break
        }
        return end
    }

    private fun parseLink(start: Int, to: Int): LinkTarget? {
        val cursor = links.findLabelClose(start, to)
        if (cursor < 0 || cursor == start + 1) return null
        if (cursor + 1 >= to || text[cursor + 1] != '(') return null
        val urlEnd = links.findUrlClose(start, cursor + 2, to)
        if (urlEnd >= to) return null
        if (urlEnd < 0) return null
        var uStart = cursor + 2
        var uEnd = urlEnd
        while (uStart < uEnd && text[uStart].isWhitespace()) uStart++
        while (uEnd > uStart && text[uEnd - 1].isWhitespace()) uEnd--
        if (uStart == uEnd) return null
        val url = text.substring(uStart, uEnd)
        return LinkTarget(start + 1, cursor, url, urlEnd + 1)
    }
}

// ---------------------------------------------------------------------------
// Composable
// ---------------------------------------------------------------------------

private val UNDERLINE_SPAN = SpanStyle(textDecoration = TextDecoration.Underline)
private val BlockGap = 8.dp
private val HeadingGapAbove = 12.dp
private val HeadingGapBelow = 6.dp
private val ListGap = 6.dp
private val ListItemGap = 4.dp
private val BulletDot = 4.dp
private val ListIndent = 16.dp
private val MarkerWidth = 22.dp
private val RuleGap = 12.dp
private val BlockGapModifier = Modifier.padding(top = BlockGap)
private val HeadingGapAboveModifier = Modifier.padding(top = HeadingGapAbove)
private val HeadingGapBelowModifier = Modifier.padding(top = HeadingGapBelow)
private val ListGapModifier = Modifier.padding(top = ListGap)
private val RuleGapModifier = Modifier.padding(top = RuleGap)
private val CodeBlockHeaderModifier = Modifier.fillMaxWidth()
private val FillMaxWidthModifier = Modifier.fillMaxWidth()
private val CodeCopyButtonBaseModifier = Modifier.size(20.dp).clip(CircleShape)
private val CodeCopyIconModifier = Modifier.size(16.dp)
private val QuoteRuleWidth = 3.dp
private val QuoteRuleGap = 12.dp
private val QuoteRuleCorner = 2.dp
private val ListIndentModifiers = Array(MAX_LIST_DEPTH + 1) { depth ->
    if (depth == 0) FillMaxWidthModifier else Modifier.fillMaxWidth().padding(start = ListIndent * depth)
}
private val CACHED_ORDERED_MARKERS = Array(100) { "$it." }

/**
 * The renderer's own body metrics: 15sp on a 24sp leading.
 *
 * Because the theme scales every slot, the app's 字号 setting
 * still applies to the transcript.
 */
@Composable
internal fun markdownBody(): TextStyle = MaterialTheme.typography.bodyMedium

/** [this] with both sizes times [ratio] and updated [weight] in one copy. */
private fun TextStyle.scaled(ratio: Float, weight: FontWeight): TextStyle =
    copy(fontSize = fontSize * ratio, lineHeight = lineHeight * ratio, fontWeight = weight)

// A data class so the inline-scan cache key compares by value, not identity.
// Theme-derived block colors, typography styles, and inline SpanStyles are resolved once
// per theme in rememberMarkdownPalette() so individual blocks never re-read MaterialTheme
// or allocate TextStyle/SpanStyle copies during scrolling and streaming.
@Immutable
private data class MarkdownPalette(
    val codeBackground: Color,
    val codeColor: Color,
    val linkColor: Color,
    val codeFontSize: TextUnit,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val primary: Color,
    val surfaceContainerHigh: Color,
    val surfaceContainerHighest: Color,
    val outlineVariant: Color,
    val quoteLineColor: Color,
    val codeStyle: TextStyle,
    val codeLabelStyle: TextStyle,
    val tableCellStyle: TextStyle,
    val tableHeaderStyle: TextStyle,
    val heading1Style: TextStyle,
    val heading2Style: TextStyle,
    val heading3Style: TextStyle,
    val heading4Style: TextStyle,
) {
    val linkStyle: SpanStyle = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
    val pathStyle: SpanStyle = SpanStyle(color = linkColor)
    val codeSpanStyle: SpanStyle = SpanStyle(
        background = codeBackground,
        color = codeColor,
        fontFamily = FontFamily.Monospace,
        fontSize = codeFontSize,
    )

    fun headingStyle(level: Int): TextStyle = when (level) {
        1 -> heading1Style
        2 -> heading2Style
        3 -> heading3Style
        else -> heading4Style
    }
}

/** Keeps a visible prose block's incremental parse across the live-to-stored row handover. */
internal val LocalRetainedLiveMarkdown = compositionLocalOf<LiveBlocks?> { null }

@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = markdownBody(),
    color: Color = Color.Unspecified,
    onUrlClick: ((String) -> Unit)? = null,
    /**
     * 在**最后一个字符之后**画一个闪烁光标（流式输出用）。
     *
     * 文本块由末尾占位符定位，分隔线由下一行的空文本承载；嵌套列表转交最后一个叶子。
     * 闪烁只在绘制阶段读取，不随闪烁重新解析、重排文本。
     */
    cursor: Boolean = false,
    /**
     * 文本是否已定稿（可以进进程级缓存）。
     *
     * **不能拿 [cursor] 顶替**（第四轮评审确证）：live 正文本身**不传** `cursor`
     * （光标由调用点另画的 `BlinkingCursor()` 负责），所以 `!cursor` 会把流式正文当成定稿 ——
     * 打字机 25 Hz 每拍一个新前缀，全部塞进 LRU ⇒ 缓存被同一条答案的 16 个连续前缀占满，
     * 流式期间命中率恒为 0、定稿消息反而被挤掉（最坏 6~10MB 纯浪费）。
     * 调用点要显式传：`settled = !streaming`。
     */
    settled: Boolean = !cursor,
    /**
     * 产出这段文本的来源缓冲版本（`LivePart.Text.version`）。
     *
     * 传了它、且版本**单调递增**时，`LiveBlocks` 才能确定这次是"旧文本 + 新尾巴"，
     * 从而跳过一次 O(稳定前缀) 的前缀比较（issue #59 A1）。不传 = 老行为。
     */
    appendFrom: Int = -1,
    /** 来源缓冲的实例标识；与 [appendFrom] 一起构成可信游标（见 [LiveBlocks]）。 */
    sourceId: Int = 0,
) {
    val blocks = rememberGrowingMarkdown(text, settled, appendFrom, sourceId)
    MarkdownBlocks(blocks, modifier, style, color, onUrlClick, cursor, growing = !settled)
}

/**
 * [parseMarkdown], but only for the part of [text] that is new.
 *
 * A streamed answer grows by a few characters at a time, and the render cache is keyed by the
 * whole string, so every publish re-parsed the whole document: for a long answer at a dozen
 * publishes a second that is a dozen full parses of a growing text, and the frames that lose
 * that race are the ghosting the user reported.
 *
 * The trick is that a finished block never changes. Everything before the last blank line is
 * therefore stable once parsed, so this keeps that prefix and its blocks, and a publish that
 * only extends the current block parses just the tail. The prefix is recomputed only when a new
 * blank line lands — a few times per answer, not a dozen times a second.
 */
@Composable
internal fun rememberGrowingMarkdown(
    text: String,
    settled: Boolean = false,
    /** 来源缓冲的版本号；>=0 且单调递增时，说明这次文本是**纯追加**（见 LiveBlocks）。 */
    appendFrom: Int = -1,
    sourceId: Int = 0,
): List<MdBlock> {
    val retained = LocalRetainedLiveMarkdown.current
    val owned = remember { retained?.let(::lazyOf) ?: lazy(LazyThreadSafetyMode.NONE) { LiveBlocks() } }
    val live = retained ?: owned.takeIf { it.isInitialized() }?.value
    if (settled) {
        val ready = live?.cachedBlocksFor(text) ?: LocalPreparedMarkdown.current[text] ?: peekPreparedMarkdown(text)
        if (ready != null) {
            // Only mounted documents enter the settled cache. Size the immutable
            // blocks off Main, once per result, without delaying their display.
            if (text.length in SettledBlocks.MIN_CHARS..SettledBlocks.MAX_CHARS &&
                !SettledBlocks.hasSameBlocks(text, ready)
            ) {
                val knownBytes = preparedMarkdownEstimatedBytes(text, ready)
                if (knownBytes != null) {
                    SideEffect { SettledBlocks.putIfSettled(true, text, ready, knownBytes) }
                } else {
                    LaunchedEffect(text, IdentityKey(ready)) {
                        withContext(Dispatchers.Default) { SettledBlocks.put(text, ready) }
                    }
                }
            }
            return ready
        }
        SettledBlocks.get(text)?.let { return it }
        if (text.length < SettledBlocks.MIN_CHARS &&
            (retained == null || live?.cachedPrefixBlocksFor(text).isNullOrEmpty())
        ) {
            return remember(text) {
                parseMarkdown(text).also { parsed -> retained?.recordCompleted(text, parsed) }
            }
        }
    }
    // Parser-confirmed completed blocks are shared. An ordinary paragraph line,
    // open code body or current table row can continue without parsing old lines;
    // ambiguous block transitions fall back to the normal parser. Text measurement
    // and inline syntax in a formatted tail still have a growing-input cost.
    val parser = live ?: owned.value
    val source = androidx.compose.runtime.rememberUpdatedState(GrowingMarkdownSource(text, appendFrom, sourceId))
    val syncSettled = LocalSyncSettledMarkdown.current
    val initialSync = remember(parser, settled, if (settled) text else null, sourceId) {
        if (settled && ((retained == null && syncSettled()) ||
                (retained != null && parser.cachedPrefixBlocksFor(text).isNullOrEmpty()))
        ) {
            parseMarkdown(text).also { parsed ->
                SettledBlocks.put(text, parsed)
                retained?.recordCompleted(text, parsed)
            }
        } else {
            null
        }
    }
    if (initialSync != null) {
        com.suixing.agent.ui.chat.InitialViewportContentReady(true)
        return initialSync
    }
    val blocks = remember(parser, settled, if (settled) text else null, sourceId) {
        mutableStateOf(parser.cachedPrefixBlocksFor(text).orEmpty(), referentialEqualityPolicy())
    }
    if (settled) {
        com.suixing.agent.ui.chat.InitialViewportContentReady(blocks.value.isNotEmpty() || text.isBlank())
    }
    LaunchedEffect(parser, blocks) {
        // One parser owns its mutable prefix. Cold settled rows use the same background path.
        snapshotFlow { source.value }.conflate().collect { requested ->
            val parsed = withContext(Dispatchers.Default) {
                parser.blocksFor(requested.text, requested.version, requested.id).also {
                    if (settled) SettledBlocks.put(requested.text, it)
                }
            }
            val current = source.value
            if (current == requested || requested.id != 0 && current.id == requested.id &&
                current.version >= requested.version && current.text.length >= requested.text.length
            ) {
                blocks.value = parsed
                if (settled) parser.settledVersion.intValue++
            }
        }
    }
    return blocks.value
}

private data class GrowingMarkdownSource(val text: String, val version: Int, val id: Int)
private class CompletedMarkdownParse(val source: String, val blocks: List<MdBlock>)

/**
 * 流式文本的**块级复用**解析器（issue #44）。
 *
 * The parser identifies completed boundaries outside fences/tables/lists. Those blocks
 * retain their identities; the unfinished tail is either extended or parsed again.
 *
 * 策略：
 *  · 记住上一次的文本、它的"稳定前缀"（最后一个空行之前的部分）以及该前缀的解析结果；
 *  · 新文本以旧稳定前缀开头 ⇒ 前缀块直接复用；可续接尾块只处理变化行；
 *  · 新出现了空行 ⇒ 只解析新完成的部分，复用此前前缀的块；
 *  · 不是前缀（换块、重放、变短）⇒ 整体重建。
 *
 * Uncertain transitions use the regular parser, with per-prefix equivalence tests.
 */
internal class LiveBlocks {
    // One normalized source reference; the stable prefix is a range into it, never a copy.
    private var text = ""
    /**
     * 上一次见到的来源版本号（`LivePart.Text.version`）。
     *
     * **受信任游标**（issue #59 A1）：来源缓冲只追加、追加即版本 +1，所以当版本**严格递增**
     * 时，`next` 一定是"旧文本 + 新尾巴"，前缀不可能被改过 —— 这次就不必再做
     * `regionMatches(0, …, stableEnd)` 的 O(稳定前缀) 全量校验。
     *
     * 同版本也可继续揭示同一缓冲的更长前缀。版本倒退、文本变短或换来源时检查原始前缀。
     */
    private var lastVersion = -1

    /** 上一次的来源实例；与 [lastVersion] 一起判"还是同一份文本在长"。 */
    private var lastSourceId = 0
    private var stableEnd = 0
    private var prefixBlocks = CompletedMarkdownPrefix()
    private var result: List<MdBlock> = emptyList()
    @Volatile private var completed = CompletedMarkdownParse("", result)
    internal val settledVersion = androidx.compose.runtime.mutableIntStateOf(0)
    private var appendableTail: AppendableMarkdownTail? = null
    private var appendPrefix: List<MdBlock> = emptyList()
    private val inlineStates = HashMap<String, InlineMarkdownState>()

    // Whether the previous raw source needed newline normalization.
    private var sawCarriageReturn = false

    fun cachedBlocksFor(source: String): List<MdBlock>? = completed.let { if (source == it.source) it.blocks else null }

    fun cachedPrefixBlocksFor(source: String): List<MdBlock>? = completed.let {
        if (source.startsWith(it.source)) it.blocks else null
    }

    fun recordCompleted(source: String, blocks: List<MdBlock>) {
        completed = CompletedMarkdownParse(source, blocks)
    }

    fun inlineStateFor(
        key: String,
        source: InlineMarkdownSource,
        allowSyncFallback: Boolean = false,
    ): InlineMarkdownState {
        val previous = inlineStates[key]
        if (previous != null && source.samePresentation(previous.source) &&
            source.text.startsWith(previous.source.text)
        ) return previous
        if (previous != null && !source.cursor && previous.source.cursor &&
            source.samePresentation(previous.source.copy(cursor = false)) &&
            source.text.startsWith(previous.source.text)
        ) {
            val prior = previous.annotated.value
            if (prior != null) {
                return InlineMarkdownState(source, allowSyncFallback).also { next ->
                    if (next.annotated.value == null) {
                        next.source = previous.source.copy(cursor = false)
                        next.annotated.value = stripTrailingCaret(prior)
                    }
                    inlineStates[key] = next
                }
            }
        }
        return InlineMarkdownState(source, allowSyncFallback).also { inlineStates[key] = it }
    }

    fun releaseInline() { inlineStates.clear() }

    @Synchronized
    fun blocksFor(
        next: String,
        appendFrom: Int = -1,
        sourceId: Int = 0,
        checkpoint: (() -> Unit)? = null,
    ): List<MdBlock> {
        checkpoint?.invoke()
        val previous = completed.source
        val sameSource = sourceId != 0 && sourceId == lastSourceId
        val trustedAppend = sameSource && appendFrom >= 0 && appendFrom >= lastVersion
        val keepsPrefix = next.length >= previous.length && (trustedAppend || next.startsWith(previous))
        val from = if (keepsPrefix) previous.length else 0
        val hasCarriageReturn = keepsPrefix && sawCarriageReturn || next.indexOf('\r', from) >= 0
        val normalized = when {
            !hasCarriageReturn -> next
            !keepsPrefix -> normalizeLineEndings(next)
            else -> {
                // A trailing CR has already become LF. Skip its partner if it arrived in this batch.
                val start = if (previous.endsWith('\r') && next.getOrNull(from) == '\n') from + 1 else from
                if (start == next.length) {
                    text
                } else {
                    StringBuilder(text.length + next.length - start).apply {
                        append(text)
                        appendNormalizedLf(this, next, start)
                    }.toString()
                }
            }
        }
        if (normalized != text) {
            val tail = appendableTail
            val extended = if (tail != null && keepsPrefix)
                tail.append(normalized, text.length, checkpoint) else null
            result = if (extended != null) JoinedMarkdownBlocks(appendPrefix, listOf(extended)) else
                parseWithPrefix(normalized, keepsPrefix, checkpoint)
            text = normalized
        }
        sawCarriageReturn = hasCarriageReturn
        completed = CompletedMarkdownParse(next, result)
        lastVersion = appendFrom
        lastSourceId = sourceId
        return result
    }

    private fun parseWithPrefix(
        normalized: String,
        keepsPreviousPrefix: Boolean = false,
        checkpoint: (() -> Unit)? = null,
    ): List<MdBlock> {
        // Verify the actual prefix, not only length/hash: both can collide after edits.
        // A trusted source or the full-prefix comparison above already proves the stable range.
        if (normalized.length < stableEnd ||
            (!keepsPreviousPrefix && !normalized.regionMatches(0, text, 0, stableEnd))
        ) {
            stableEnd = 0
            prefixBlocks = CompletedMarkdownPrefix()
        }
        // The parser itself reports completed blocks, so fence-looking table rows
        // and blank lines inside code cannot incorrectly freeze a partial result.
        appendableTail = null
        appendPrefix = emptyList()
        if (stableEnd == normalized.length) return prefixBlocks
        var completed = 0
        var completedBlocks = 0
        val native = NativeMarkdown.tail(normalized, stableEnd)
        val parsed = if (native != null) {
            completed = native.stableEnd; completedBlocks = native.stableCount
            appendableTail = native.continuation
            native.blocks
        } else parseMarkdownBlocks(
            normalized, checkpoint, stableEnd,
            onAppendableTail = { appendableTail = it }, sourceIsNormalized = true,
        ) { offset, count ->
            completed = offset
            completedBlocks = count
        }
        val previousPrefix = prefixBlocks
        val result = if (previousPrefix.isEmpty()) parsed else JoinedMarkdownBlocks(previousPrefix, parsed)
        if (completed > 0) {
            if (completedBlocks > 0) prefixBlocks = previousPrefix.append(parsed, completedBlocks)
            stableEnd += completed
        }
        if (appendableTail != null) {
            appendPrefix = when {
                parsed.size == 1 -> previousPrefix
                completed > 0 && completedBlocks == parsed.lastIndex -> prefixBlocks
                else -> JoinedMarkdownBlocks(previousPrefix, parsed.dropLast(1))
            }
        }
        return result
    }
}

private fun normalizeLineEndings(source: String): String {
    val firstCr = source.indexOf('\r')
    if (firstCr < 0) return source
    return StringBuilder(source.length).apply {
        append(source, 0, firstCr)
        appendNormalizedLf(this, source, firstCr)
    }.toString()
}

private fun appendNormalizedLf(dst: StringBuilder, src: String, start: Int) {
    var i = start
    var segment = start
    val len = src.length
    while (i < len) {
        if (src[i] == '\r') {
            dst.append(src, segment, i)
            dst.append('\n')
            i += if (i + 1 < len && src[i + 1] == '\n') 2 else 1
            segment = i
        } else {
            i++
        }
    }
    if (segment < len) dst.append(src, segment, len)
}

/** Each published prefix exposes only the slots written before that snapshot was created. */
internal class CompletedMarkdownPrefix(
    private val blocks: Array<MdBlock?> = emptyArray(),
    override val size: Int = 0,
) : AbstractList<MdBlock>() {
    fun append(parsed: List<MdBlock>, count: Int): CompletedMarkdownPrefix {
        val nextSize = size + count
        val next = if (nextSize <= blocks.size) blocks else blocks.copyOf(maxOf(nextSize, blocks.size * 2))
        // Only LiveBlocks' current prefix can append. Readers of an older snapshot
        // never access these new slots, and resetting the parser starts a fresh array.
        for (index in 0 until count) next[size + index] = parsed[index]
        return CompletedMarkdownPrefix(next, nextSize)
    }

    fun sharedSize(other: CompletedMarkdownPrefix): Int =
        if (blocks === other.blocks) minOf(size, other.size) else 0

    override fun get(index: Int): MdBlock {
        if (index !in 0 until size) throw IndexOutOfBoundsException("index=$index, size=$size")
        return blocks[index]!!
    }
}

/** Both lists are immutable snapshots; appending a tail needn't copy settled references. */
internal class JoinedMarkdownBlocks(
    val prefix: List<MdBlock>,
    private val tail: List<MdBlock>,
) : AbstractList<MdBlock>() {
    override val size: Int get() = prefix.size + tail.size
    override fun get(index: Int): MdBlock {
        if (index !in 0 until size) throw IndexOutOfBoundsException("index=$index, size=$size")
        return if (index < prefix.size) prefix[index] else tail[index - prefix.size]
    }
}

/**
 * 已**定稿**文本的解析结果缓存（进程级 LRU）。
 *
 * 为什么需要：`MarkdownCache` 是**每一项各自的 `remember`**，滚出视口就被丢掉 ——
 * 快速滑动时每一行重新进入都要把整段答案 `parseMarkdown` 一遍（长答案 2~10ms），
 * 而滚动期每帧可能要进两三行 ⇒ 直接表现为「滑过一段长答案就卡一下」。
 *
 * 只缓存定稿文本：流式中的文本随增量发布变化，缓存它没有意义（也会把内存撑爆）。
 *
 * 同时限制条目数和原文字符总量，避免少量超长消息让缓存常驻数十 MB。
 */
/** Approximate retained size, including the exact source key and owned strings/collections in the parsed tree. */
private fun estimateStringBytes(value: String): Long = 24L + value.length * 2L

private fun estimateBulletBytes(bullet: MdBlock.Bullet): Long {
    var bytes = 72L + bullet.items.size * 8L
    for (i in 0 until bullet.items.size) {
        bytes += estimateStringBytes(bullet.items[i])
    }
    for (nested in bullet.children.values) {
        bytes += 32L + nested.size * 8L
        for (j in 0 until nested.size) {
            bytes += estimateBulletBytes(nested[j])
        }
    }
    return bytes
}

internal fun estimateMarkdownCacheBytes(text: String, blocks: List<MdBlock>): Long {
    var bytes = 48L + text.length * 2L + 24L + blocks.size * 8L
    for (i in 0 until blocks.size) {
        bytes += 56L
        when (val block = blocks[i]) {
            is MdBlock.Heading -> bytes += estimateStringBytes(block.text)
            is MdBlock.Paragraph -> bytes += estimateStringBytes(block.text)
            is MdBlock.Bullet -> bytes += estimateBulletBytes(block)
            is MdBlock.Code -> {
                bytes += estimateStringBytes(block.language)
                bytes += estimateStringBytes(block.code)
            }
            is MdBlock.Quote -> bytes += estimateStringBytes(block.text)
            MdBlock.Rule -> Unit
            is MdBlock.Table -> {
                val header = block.header
                bytes += 24L + header.size * 8L
                for (h in 0 until header.size) bytes += estimateStringBytes(header[h])
                val rows = block.rows
                bytes += 24L + rows.size * 8L
                for (r in 0 until rows.size) {
                    val row = rows[r]
                    bytes += 24L + row.size * 8L
                    for (c in 0 until row.size) bytes += estimateStringBytes(row[c])
                }
            }
        }
    }
    return bytes
}

internal object SettledBlocks {
    // **64**（原 16，真机实测卡顿的根因）：一张重卡（思考链逐行 + 正文 + 工具参数，
    // 每行一个 MarkdownText）就占 20+ 条 —— 16 条连一张卡都装不下，滚过
    // 「助手→用户→助手」区即冲爆逐出，每遍回来都重解析（每行 2~10ms）= 每一遍都卡。
    private const val MAX_ENTRIES = 64

    private data class Entry(val blocks: List<MdBlock>, val estimatedBytes: Long)

    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)
    internal const val MAX_CHARS = 512 * 1024
    internal const val MAX_ESTIMATED_BYTES = 2L * 1024 * 1024
    private var cachedChars = 0
    private var cachedBytes = 0L

    /** 只对**足够长**的文本生效：短文本本身解析就很快，缓存它只是多占内存。 */
    internal const val MIN_CHARS = 400
    internal const val CAPACITY = MAX_ENTRIES

    internal fun get(text: String): List<MdBlock>? {
        // 与 `put` 对称：短文本从不入缓存，所以查找纯属白做（思考链每行都短）。
        if (text.length < MIN_CHARS || text.length > MAX_CHARS) return null
        return synchronized(map) { map[text]?.blocks }
    }

    internal fun hasSameBlocks(text: String, blocks: List<MdBlock>): Boolean {
        if (text.length < MIN_CHARS || text.length > MAX_CHARS) return false
        return synchronized(map) { map[text]?.blocks === blocks }
    }

    /** 仅供单测断言上界（生产路径不需要读容量）。 */
    internal fun sizeForTest(): Int = synchronized(map) { map.size }

    internal fun estimatedBytesForTest(): Long = synchronized(map) { cachedBytes }

    internal fun clearForTest() = synchronized(map) {
        map.clear()
        cachedChars = 0
        cachedBytes = 0L
    }

    /**
     * 调用侧契约：**只有定稿文本**可以进缓存。
     *
     * 做成函数（而不是只在组合里 `if (settled)`）是因为它能被单测断言 ——
     * 这条契约曾经只写在 KDoc 里，于是实现踩了自己写的规则（流式正文被当成定稿，
     * 打字机 25 Hz 每拍一个新前缀把 16 格占满）。
     */
    internal fun putIfSettled(settled: Boolean, text: String, blocks: List<MdBlock>, knownEstimatedBytes: Long? = null) {
        if (!settled) return
        put(text, blocks, knownEstimatedBytes)
    }

    internal fun put(text: String, blocks: List<MdBlock>, knownEstimatedBytes: Long? = null) {
        if (text.length < MIN_CHARS || text.length > MAX_CHARS) return
        // A prepared row can commit the same result on every successful recomposition. Touch its
        // LRU position without walking the block tree again; the second check handles a concurrent
        // insert while the size estimate below is being calculated outside the lock.
        synchronized(map) {
            if (map[text]?.blocks === blocks) return
        }
        if (knownEstimatedBytes != null && knownEstimatedBytes > MAX_ESTIMATED_BYTES) return
        val estimatedBytes = knownEstimatedBytes ?: estimateMarkdownCacheBytes(text, blocks)
        if (estimatedBytes > MAX_ESTIMATED_BYTES) return
        synchronized(map) {
            if (map[text]?.blocks === blocks) return@synchronized
            map.remove(text)?.let { previous ->
                cachedChars -= text.length
                cachedBytes -= previous.estimatedBytes
            }
            map[text] = Entry(blocks, estimatedBytes)
            cachedChars += text.length
            cachedBytes += estimatedBytes
            while (map.size > MAX_ENTRIES || cachedChars > MAX_CHARS || cachedBytes > MAX_ESTIMATED_BYTES) {
                val oldest = map.entries.iterator()
                val entry = oldest.next()
                cachedChars -= entry.key.length
                cachedBytes -= entry.value.estimatedBytes
                oldest.remove()
            }
        }
    }
}

/** The last complete parse for a mounted, settled document. */
internal class MarkdownCache {
    private var text = ""
    private var blocks: List<MdBlock> = emptyList()

    fun blocksFor(next: String): List<MdBlock> {
        if (next == text) return blocks
        blocks = parseMarkdown(next)
        text = next
        return blocks
    }
}

/**
 * The same rendering, for a caller that already owns the block list.
 *
 * The chat screen parses the model's thinking once and lays the blocks out through
 * its own [androidx.compose.foundation.lazy.LazyColumn], so a chain of thought that
 * grows to thousands of lines never composes more than a screenful at a time.
 */
@Composable
fun MarkdownBlocks(
    blocks: List<MdBlock>,
    modifier: Modifier = Modifier,
    style: TextStyle = markdownBody(),
    color: Color = Color.Unspecified,
    onUrlClick: ((String) -> Unit)? = null,
    /** The cursor belongs to the final block, including a code block or list. */
    cursor: Boolean = false,
    /** Cache policy only: the active tail can grow even when no cursor is displayed. */
    growing: Boolean = false,
) {
    // **必须 remember**：之前这里每帧新建一个 MarkdownPalette，于是下面每个
    // `MarkdownBlock(block, style, color, palette, ...)` 的参数都"变了"，Compose 一块都
    // 跳不过 —— 流式时每来一段文本，整段 Markdown 的所有块全部重组 + 重新测量。
    // 这就是正文流式"一下子蹦出一大段"的根因（思考块每行文本短、块数少，所以看着还行）。
    val palette = rememberMarkdownPalette()
    val cursorAt = if (cursor) blocks.lastIndex else -1
    if (cursor && cursorAt < 0 && blocks.isEmpty()) {
        Column(modifier) {
            InlineText(
                text = "",
                style = style,
                color = color,
                palette = palette,
                onUrlClick = onUrlClick,
                cursor = true,
            )
        }
        return
    }
    val keyCache = remember { MarkdownBlockKeyCache() }
    val keys = remember(IdentityKey(blocks)) { keyCache.keysFor(blocks) }
    val readingKey = LocalReadingTextKey.current
    Column(modifier) {
        for (index in 0 until blocks.size) {
            val block = blocks[index]
            key(keys[index]) {
                val blockModifier = if (index == 0) Modifier else gapModifier(blocks[index - 1], block)
                val blockReadingKey = remember(readingKey, index, block is MdBlock.Rule) {
                    readingKey?.takeUnless { block is MdBlock.Rule }?.let { "$it:block:$index" }
                }
                MarkdownBlock(
                    block = block,
                    style = style,
                    color = color,
                    palette = palette,
                    onUrlClick = onUrlClick,
                    modifier = blockModifier,
                    cursor = index == cursorAt,
                    growing = growing && index == blocks.lastIndex,
                    readingKey = blockReadingKey,
                )
            }
        }
    }
}

@Composable
private fun rememberMarkdownPalette(): MarkdownPalette {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    return remember(scheme, typography) {
        val bodySmall = typography.bodySmall
        val titleLarge = typography.titleLarge
        MarkdownPalette(
            // 60% alpha lets text selection highlight show through inline code spans.
            codeBackground = scheme.surfaceContainerHigh.copy(alpha = 0.6f),
            codeColor = scheme.onSurfaceVariant,
            linkColor = scheme.primary,
            codeFontSize = bodySmall.fontSize,
            onSurface = scheme.onSurface,
            onSurfaceVariant = scheme.onSurfaceVariant,
            primary = scheme.primary,
            surfaceContainerHigh = scheme.surfaceContainerHigh,
            surfaceContainerHighest = scheme.surfaceContainerHighest,
            outlineVariant = scheme.outlineVariant,
            quoteLineColor = scheme.primary.copy(alpha = 0.4f),
            // bodySmall is already 13sp monospace-sized; only the leading differs,
            // and it is scaled off the font size so 字号 still applies.
            codeStyle = bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                lineHeight = bodySmall.fontSize * (20f / 13f),
            ),
            codeLabelStyle = typography.labelSmall,
            tableCellStyle = bodySmall,
            // 12sp semibold, scaled off bodySmall so the header still follows the 字号 setting.
            tableHeaderStyle = bodySmall.copy(
                fontSize = bodySmall.fontSize * (12f / 13f),
                lineHeight = bodySmall.lineHeight * (12f / 13f),
                fontWeight = FontWeight.SemiBold,
            ),
            // One ramp, scaled off titleLarge: 20 / 18 / 16, with 16 medium for anything deeper.
            // Leading scales with the size, so a heading keeps the 22/29 ratio it was drawn with
            // instead of every level inheriting titleLarge's airy 29sp.
            heading1Style = titleLarge.scaled(20f / 22f, FontWeight.Bold),
            heading2Style = titleLarge.scaled(18f / 22f, FontWeight.Bold),
            heading3Style = titleLarge.scaled(16f / 22f, FontWeight.SemiBold),
            heading4Style = titleLarge.scaled(16f / 22f, FontWeight.Medium),
        )
    }
}

/** One parsed block, for a caller that is driving its own virtualised list. */
@Composable
fun MarkdownBlock(
    block: MdBlock,
    style: TextStyle = markdownBody(),
    color: Color = Color.Unspecified,
    onUrlClick: ((String) -> Unit)? = null,
) {
    MarkdownBlock(
        block = block,
        style = style,
        color = color,
        palette = rememberMarkdownPalette(),
        onUrlClick = onUrlClick,
        readingKey = LocalReadingTextKey.current,
    )
}

/** How much air a block gets above it, given what came before. */
fun markdownGap(previous: MdBlock?, current: MdBlock): Dp =
    if (previous == null) 0.dp else gapBetween(previous, current)

@Composable
private fun MarkdownBlock(
    block: MdBlock,
    style: TextStyle,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    cursor: Boolean = false,
    growing: Boolean = false,
    readingKey: String? = LocalReadingTextKey.current,
) {
    when (block) {
        is MdBlock.Heading -> HeadingBlock(block, color, palette, onUrlClick, cursor, modifier, settled = !growing, readingKey = readingKey)
        is MdBlock.Paragraph -> InlineText(block.text, style, color, palette, onUrlClick, modifier, cursor, settled = !growing, readingKey = readingKey)
        is MdBlock.Bullet -> BulletBlock(block, style, color, palette, onUrlClick, cursor, modifier = modifier, settled = !growing, readingKey = readingKey)
        is MdBlock.Code -> CodeBlock(block, palette, cursor, modifier, readingKey = readingKey)
        is MdBlock.Quote -> QuoteBlock(block, style, palette, onUrlClick, cursor, modifier, settled = !growing, readingKey = readingKey)
        // No padding of its own: the 12dp above and below comes from gapBetween, so a
        // caller spacing blocks by markdownGap() gets the same rhythm.
        MdBlock.Rule -> {
            SuixingHorizontalDivider(
                modifier = modifier,
                thickness = 1.dp,
                color = palette.outlineVariant,
            )
            if (cursor) {
                InlineText("", style, color, palette, onUrlClick, cursor = true, readingKey = readingKey)
            }
        }
        is MdBlock.Table -> TableBlock(block, style, color, palette, onUrlClick, cursor, growing, modifier, readingKey = readingKey)
    }
}

private fun gapModifier(previous: MdBlock, current: MdBlock): Modifier = when {
    previous is MdBlock.Rule || current is MdBlock.Rule -> RuleGapModifier
    previous is MdBlock.Heading -> HeadingGapBelowModifier
    current is MdBlock.Heading -> HeadingGapAboveModifier
    previous is MdBlock.Bullet || current is MdBlock.Bullet -> ListGapModifier
    else -> BlockGapModifier
}

private fun gapBetween(previous: MdBlock, current: MdBlock): Dp = when {
    // A rule is a hard break, so it keeps its 12dp even beside a heading or a list.
    previous is MdBlock.Rule || current is MdBlock.Rule -> RuleGap
    // A heading is closer to the text it introduces than to the block above it, which is
    // what makes it read as a title for what follows rather than for what came before.
    previous is MdBlock.Heading -> HeadingGapBelow
    current is MdBlock.Heading -> HeadingGapAbove
    previous is MdBlock.Bullet || current is MdBlock.Bullet -> ListGap
    else -> BlockGap
}

@Composable
private fun InlineText(
    text: String,
    style: TextStyle,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    /**
     * 在**这段文本的最后一个字符后面**追加一个闪烁光标。
     *
     * 追加发生在 `InlineScanner.scan()` **之后**，所以 markdown 的解析边界完全不受影响：
     * `▍` 不会被当成语法的一部分，也不会打断行内代码/链接的配对。
     */
    cursor: Boolean = false,
    settled: Boolean = !cursor,
    readingKey: String? = LocalReadingTextKey.current,
) {
    // 路径回调从 CompositionLocal 就地读（叶子层），调用点与中间层零改动。URL 仍走 onUrlClick。
    val pathClick = LocalPathClick.current
    val retained = LocalRetainedLiveMarkdown.current
    // Releasing the handoff provider must not switch already-displayed inline
    // spans to the cold path and synchronously rescan every short block.
    val mountedWithLiveParser = remember { retained != null }
    val directSettled = settled && !cursor && retained == null && !mountedWithLiveParser
    val annotated = if (directSettled && literalInlineSource(text)) {
        remember(text) { AnnotatedString(text) }
    } else if (directSettled && text.length < SettledBlocks.MIN_CHARS) {
        remember(text, palette, onUrlClick, pathClick) {
            buildInlineMarkdown(
                text = text,
                codeBackground = palette.codeBackground,
                codeColor = palette.codeColor,
                linkColor = palette.linkColor,
                onUrlClick = onUrlClick,
                onPathClick = pathClick,
                codeFontSize = palette.codeFontSize,
                appendCaret = false,
                searchState = null,
                appendOnly = false,
                cacheNative = true,
                prebuiltLinkStyle = palette.linkStyle,
                prebuiltPathStyle = palette.pathStyle,
                prebuiltCodeStyle = palette.codeSpanStyle,
            )
        }
    } else {
        rememberInlineMarkdown(InlineMarkdownSource(
            text = text,
            codeBackground = palette.codeBackground,
            codeColor = palette.codeColor,
            linkColor = palette.linkColor,
            onUrlClick = onUrlClick,
            onPathClick = pathClick,
            codeFontSize = palette.codeFontSize,
            cursor = cursor,
            prebuiltLinkStyle = palette.linkStyle,
            prebuiltPathStyle = palette.pathStyle,
            prebuiltCodeStyle = palette.codeSpanStyle,
        ), settled = settled, readingKey = readingKey)
    }
    CaretText(annotated, style, color, palette.linkColor, modifier, cursor, readingKey = readingKey)
}

@Immutable
internal data class InlineMarkdownSource(
    val text: String,
    val codeBackground: Color = Color.Unspecified,
    val codeColor: Color = Color.Unspecified,
    val linkColor: Color = Color.Unspecified,
    val onUrlClick: ((String) -> Unit)? = null,
    val onPathClick: ((String) -> Unit)? = null,
    val codeFontSize: TextUnit = TextUnit.Unspecified,
    val cursor: Boolean = false,
    val prebuiltLinkStyle: SpanStyle? = null,
    val prebuiltPathStyle: SpanStyle? = null,
    val prebuiltCodeStyle: SpanStyle? = null,
) {
    fun samePresentation(other: InlineMarkdownSource): Boolean =
        codeBackground == other.codeBackground && codeColor == other.codeColor && linkColor == other.linkColor &&
            onUrlClick === other.onUrlClick && onPathClick === other.onPathClick &&
            codeFontSize == other.codeFontSize && cursor == other.cursor
}

private fun preparedInlineMarkdown(
    source: InlineMarkdownSource,
    allowSyncFallback: Boolean = false,
): AnnotatedString? {
    val runs = NativeMarkdown.inlineRuns(source.text)
    if (runs != null) {
        if (runs.size == 1) {
            val single = runs[0]
            if (single.style == 0 && single.link == null) {
                return codeBlockAnnotatedText(single.text, source.cursor)
            }
        }
        return InlineScanner(
            text = source.text,
            codeBackground = source.codeBackground,
            codeColor = source.codeColor,
            linkColor = source.linkColor,
            baseWeight = null,
            onUrlClick = source.onUrlClick,
            onPathClick = source.onPathClick,
            codeFontSize = source.codeFontSize,
            prebuiltLinkStyle = source.prebuiltLinkStyle,
            prebuiltPathStyle = source.prebuiltPathStyle,
            prebuiltCodeStyle = source.prebuiltCodeStyle,
        ).scan(source.cursor, runs)
    }
    if (literalInlineSource(source.text)) {
        return codeBlockAnnotatedText(source.text, source.cursor)
    }
    if (!allowSyncFallback || source.cursor) return null
    return buildInlineMarkdown(
        text = source.text,
        codeBackground = source.codeBackground,
        codeColor = source.codeColor,
        linkColor = source.linkColor,
        onUrlClick = source.onUrlClick,
        onPathClick = source.onPathClick,
        codeFontSize = source.codeFontSize,
        appendCaret = false,
        searchState = null,
        appendOnly = false,
        cacheNative = true,
        prebuiltLinkStyle = source.prebuiltLinkStyle,
        prebuiltPathStyle = source.prebuiltPathStyle,
        prebuiltCodeStyle = source.prebuiltCodeStyle,
    )
}

/** One displayed result per reading block, shared only during the live-to-stored handoff. */
internal class InlineMarkdownState(
    var source: InlineMarkdownSource,
    allowSyncFallback: Boolean = false,
) {
    val annotated = mutableStateOf(
        preparedInlineMarkdown(source, allowSyncFallback),
        referentialEqualityPolicy(),
    )
}

private class InlineMarkdownWorkerStart {
    var started = false
}

@Composable
internal fun rememberInlineMarkdown(
    requestedSource: InlineMarkdownSource,
    settled: Boolean = false,
    readingKey: String? = LocalReadingTextKey.current,
): AnnotatedString {
    val source = androidx.compose.runtime.rememberUpdatedState(requestedSource)
    val isSettled = androidx.compose.runtime.rememberUpdatedState(settled)
    val retained = LocalRetainedLiveMarkdown.current
    val syncSettled = LocalSyncSettledMarkdown.current
    val rendered = remember(readingKey) {
        if (retained != null && readingKey != null) {
            retained.inlineStateFor(
                key = readingKey,
                source = requestedSource,
                allowSyncFallback = settled && !requestedSource.cursor,
            )
        } else InlineMarkdownState(
            requestedSource,
            allowSyncFallback = settled && !requestedSource.cursor && syncSettled(),
        )
    }
    val annotated = rendered.annotated
    val worker = remember(rendered) { InlineMarkdownWorkerStart() }
    val ready = annotated.value
    com.suixing.agent.ui.chat.InitialViewportContentReady(ready != null)
    // Exact settled spans never need to keep an append collector. An edit can
    // restart it from this result without discarding the visible prefix.
    val published = rendered.source
    if ((settled || !worker.started) && ready != null &&
        requestedSource.text == published.text && requestedSource.samePresentation(published)
    ) return ready

    LaunchedEffect(annotated) {
        worker.started = true
        val literalSource = InlineLiteralSource()
        val searchState = InlineSearchState("")
        var preparedSource = rendered.source.takeIf { annotated.value != null }
        val callerInterceptor = kotlin.coroutines.coroutineContext[kotlin.coroutines.ContinuationInterceptor]
        snapshotFlow { source.value }.conflate().collect { requested ->
            val prepared = preparedSource
            if (prepared != null && requested.text == prepared.text && requested.samePresentation(prepared)) {
                return@collect
            }
            preparedSource = null
            val completed = withContext(Dispatchers.Default) {
                // Settled, cached text may leave the viewport without ever changing.
                // Initialize the incremental scanner only when there is a new request.
                if (prepared != null) {
                    literalSource.accepts(prepared.text)
                    searchState.update(prepared.text, appendOnly = false)
                }
                val literal = literalSource.accepts(requested.text)
                val appendOnly = literalSource.lastWasAppend
                if (!appendOnly && callerInterceptor != null) {
                    withContext(callerInterceptor) {
                        if (source.value === requested) annotated.value = null
                    }
                }
                val renderedText = if (literal) {
                    searchState.update(requested.text, appendOnly)
                    codeBlockAnnotatedText(requested.text, requested.cursor)
                } else {
                    buildInlineMarkdown(
                        text = requested.text,
                        codeBackground = requested.codeBackground,
                        codeColor = requested.codeColor,
                        linkColor = requested.linkColor,
                        // The block style already carries the base weight; spans only add to it.
                        onUrlClick = requested.onUrlClick,
                        onPathClick = requested.onPathClick,
                        codeFontSize = requested.codeFontSize,
                        appendCaret = requested.cursor,
                        searchState = searchState,
                        appendOnly = appendOnly,
                        cacheNative = isSettled.value,
                        prebuiltLinkStyle = requested.prebuiltLinkStyle,
                        prebuiltPathStyle = requested.prebuiltPathStyle,
                        prebuiltCodeStyle = requested.prebuiltCodeStyle,
                    )
                }
                val current = source.value
                if (current === requested || current.samePresentation(requested) &&
                    current.text.length >= requested.text.length && current.text.startsWith(requested.text)
                ) current to renderedText else null
            }
            // Prefix checks and annotation construction stay on the worker; Main only checks ownership.
            if (completed != null && source.value === completed.first) {
                rendered.source = requested
                annotated.value = completed.second
            }
        }
    }
    return annotated.value ?: AnnotatedString("")
}

/**
 * Single remembered holder per [CaretText] implementing both the reading-position layout reader
 * and `onTextLayout` callback, plus caching the resolved caret geometry per [TextLayoutResult]
 * so blinking redraws never call `getBoundingBox` or allocate a `Rect`.
 */
internal class CaretLayoutHolder : () -> TextLayoutResult? {
    var layout: TextLayoutResult? = null
        private set
    private var caretLayout: TextLayoutResult? = null
    private var caretValid: Boolean = false
    var caretX: Float = 0f
        private set
    var caretTop: Float = 0f
        private set
    var caretHeight: Float = 0f
        private set

    override fun invoke(): TextLayoutResult? = layout

    val onTextLayout: (TextLayoutResult) -> Unit = { result -> layout = result }

    fun resolveCaret(current: TextLayoutResult): Boolean {
        if (caretLayout === current) return caretValid
        caretLayout = current
        val lineCount = current.lineCount
        if (lineCount == 0) {
            caretValid = false
            return false
        }
        val caretOffset = current.getLineEnd(lineCount - 1, false) - 1
        if (caretOffset < 0) {
            caretValid = false
            return false
        }
        val lineIndex = current.getLineForOffset(caretOffset)
        val box = current.getBoundingBox(caretOffset)
        val top = current.getLineTop(lineIndex)
        val h = current.getLineBottom(lineIndex) - top
        val rtl = current.layoutInput.layoutDirection == LayoutDirection.Rtl
        caretX = if (rtl) box.left - CURSOR_WIDTH_PX else box.left
        caretTop = top
        caretHeight = h
        caretValid = true
        return true
    }
}

@Composable
private fun CaretText(
    annotated: AnnotatedString,
    style: TextStyle,
    color: Color,
    caretColor: Color,
    modifier: Modifier = Modifier,
    cursor: Boolean = false,
    readingKey: String? = LocalReadingTextKey.current,
) {
    val tracksReading = readingKey != null &&
        com.suixing.agent.ui.chat.LocalTranscriptPosition.current != null &&
        com.suixing.agent.ui.chat.LocalReadingRowKey.current != null
    if (!cursor && !tracksReading) {
        Text(
            text = annotated,
            modifier = modifier,
            style = style,
            color = color,
        )
        return
    }
    val holder = remember { CaretLayoutHolder() }
    val readingModifier = modifier.readingText(holder, readingKey)
    val caretAlpha = if (cursor) blinkingCursorAlphaState() else null
    val textModifier = if (caretAlpha == null) {
        readingModifier
    } else {
        remember(readingModifier, caretColor, caretAlpha, holder) {
            readingModifier.drawBehind {
                val layout = holder.layout ?: return@drawBehind
                if (!holder.resolveCaret(layout)) return@drawBehind
                drawRect(
                    color = caretColor.copy(alpha = caretAlpha.floatValue),
                    topLeft = Offset(holder.caretX, holder.caretTop),
                    size = Size(CURSOR_WIDTH_PX, holder.caretHeight),
                )
            }
        }
    }
    Text(
        text = annotated,
        modifier = textModifier,
        style = style,
        color = color,
        onTextLayout = holder.onTextLayout,
    )
}

/** 光标宽度：绘制阶段用（1.5dp @3x ≈ 4.5px，取 4px 与旧的 ▍ 视觉接近）。 */
private const val CURSOR_WIDTH_PX = 4f

/** 换行符常量（LiveBlocks 里要判空行，直接写转义容易被工具链截断）。 */
private val NL: String = System.lineSeparator()

/** 零宽占位符：接在文本末尾，让排版器提供绘制光标的坐标。 */
private const val CARET_PLACEHOLDER = "​"

/** Build the code text and optional zero-width caret in one pass without Builder list allocations. */
internal fun codeBlockAnnotatedText(code: String, appendCaret: Boolean): AnnotatedString =
    if (!appendCaret) AnnotatedString(code) else AnnotatedString(code + CARET_PLACEHOLDER)

private fun stripTrailingCaret(annotated: AnnotatedString): AnnotatedString =
    if (annotated.text.endsWith(CARET_PLACEHOLDER)) {
        annotated.subSequence(0, annotated.length - CARET_PLACEHOLDER.length)
    } else {
        annotated
    }

/** 诊断用换行（避免字符串模板里的转义被工具截断）。 */
private val CHR_NL = System.lineSeparator()

/**
 * 与 [com.suixing.agent.ui.chat.BlinkingCursor] 同一节奏（480ms 往返）的光标透明度，但**返回 `FloatState`**：
 * 绘制阶段直接读 `.floatValue`（零装箱），不能在组合期解包 —— 那会让整行文本每帧重组并重新排版。
 */
@Composable
private fun blinkingCursorAlphaState(): FloatState {
    // 与 [com.suixing.agent.ui.chat.BlinkingCursor] 同一节奏，但**步进而非补间**：
    // 无限 tween 会让绘制按屏幕刷新率持续失效（真机实测一轮在跑时 ≈213~256 fps、单核 42%）。
    // 闪烁只需要两档 ⇒ 480ms 切一次，重绘从 ~120 次/秒降到 ~2 次/秒。
    val alpha = remember { mutableFloatStateOf(1f) }
    val owner = LocalLifecycleOwner.current
    val decorationMotion = LocalDecorationMotion.current
    LaunchedEffect(owner, decorationMotion) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Observe the discrete motion flag in the effect. Retain the current alpha while
            // the drawer moves, without recomposing text or invalidating the cached home layer.
            snapshotFlow { decorationMotion() }.collectLatest { animate ->
                if (!animate) return@collectLatest
                while (true) {
                    delay(480)
                    alpha.floatValue = if (alpha.floatValue > 0.5f) 0.15f else 1f
                }
            }
        }
    }
    return alpha
}

@Composable
private fun HeadingBlock(
    block: MdBlock.Heading,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    cursor: Boolean = false,
    modifier: Modifier = Modifier,
    settled: Boolean = !cursor,
    readingKey: String? = LocalReadingTextKey.current,
) {
    InlineText(
        text = block.text,
        style = palette.headingStyle(block.level),
        color = color,
        palette = palette,
        onUrlClick = onUrlClick,
        modifier = modifier,
        cursor = cursor,
        settled = settled,
        readingKey = readingKey,
    )
}

private fun orderedMarkerNumber(number: Int): String =
    if (number in CACHED_ORDERED_MARKERS.indices) CACHED_ORDERED_MARKERS[number] else "$number."

/**
 * The marker drawn for item [index] of an ordered list: the source's own start plus the item's
 * place in the block.
 *
 * Counting from 1 instead is what turned a 51-item chain of thought into 51 lines all reading
 * "1.": that caller renders one line at a time, so every block it parses holds exactly one item
 * and `${index + 1}` is always 1. Taken from the source, the number is right however the text was
 * cut up, and a list written `3. a` / `4. b` keeps its 3 and 4 rather than being renumbered.
 */
internal fun orderedMarker(block: MdBlock.Bullet, index: Int): String =
    orderedMarkerNumber(block.start + index)

@Composable
private fun BulletBlock(
    block: MdBlock.Bullet,
    style: TextStyle,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    cursor: Boolean = false,
    parentDepth: Int = 0,
    modifier: Modifier = Modifier,
    settled: Boolean = !cursor,
    readingKey: String? = LocalReadingTextKey.current,
) {
    // The marker sits on the first line's centre, not on the row's top: a 4dp dot level
    // with the top edge reads as floating above the text it belongs to.
    val markerColor = palette.onSurfaceVariant
    val dotModifier = if (block.ordered) {
        Modifier
    } else {
        val density = LocalDensity.current
        remember(style.lineHeight, density, markerColor) {
            val markerOffset = with(density) {
                ((style.lineHeight.takeIf { it.isSp }?.toDp() ?: 20.dp) - BulletDot) / 2
            }
            Modifier
                .padding(top = markerOffset)
                .size(BulletDot)
                .clip(CircleShape)
                .background(markerColor)
        }
    }
    val indentSteps = (block.depth - parentDepth).coerceIn(0, MAX_LIST_DEPTH)
    val columnModifier = if (modifier === Modifier) {
        ListIndentModifiers[indentSteps]
    } else {
        remember(modifier, indentSteps) {
            if (indentSteps == 0) modifier.fillMaxWidth()
            else modifier.fillMaxWidth().padding(start = ListIndent * indentSteps)
        }
    }
    val hasChildren = block.children.isNotEmpty()
    val lastIndex = block.items.lastIndex
    Column(columnModifier) {
        for (index in 0 until block.items.size) {
            val item = block.items[index]
            val children = if (hasChildren) block.children[index] else null
            val itemCursor = cursor && index == lastIndex
            BulletItemRow(
                item = item,
                ordered = block.ordered,
                start = block.start,
                index = index,
                dotModifier = dotModifier,
                style = style,
                color = color,
                markerColor = markerColor,
                palette = palette,
                onUrlClick = onUrlClick,
                cursor = itemCursor && children.isNullOrEmpty(),
                settled = settled || index < lastIndex,
                readingKey = readingKey,
            )
            if (!children.isNullOrEmpty()) {
                val lastChild = children.lastIndex
                for (childIndex in 0 until children.size) {
                    val child = children[childIndex]
                    val childReadingKey = remember(readingKey, index, childIndex) {
                        readingKey?.let { "$it:item:$index:child:$childIndex" }
                    }
                    BulletBlock(
                        block = child,
                        style = style,
                        color = color,
                        palette = palette,
                        onUrlClick = onUrlClick,
                        cursor = itemCursor && childIndex == lastChild,
                        parentDepth = block.depth,
                        settled = settled || index < lastIndex || childIndex < lastChild,
                        readingKey = childReadingKey,
                    )
                }
            }
        }
    }
}

@Composable
private fun BulletItemRow(
    item: String,
    ordered: Boolean,
    start: Int,
    index: Int,
    dotModifier: Modifier,
    style: TextStyle,
    color: Color,
    markerColor: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    cursor: Boolean,
    settled: Boolean,
    readingKey: String?,
) {
    Row(
        modifier = BulletRowPaddingModifier,
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = BulletMarkerColumnModifier,
            contentAlignment = Alignment.TopStart,
        ) {
            if (ordered) {
                // The number is a text line of its own, so it needs no offset: the
                // row's top edge already puts it on the item's first-line baseline.
                Text(
                    text = orderedMarkerNumber(start + index),
                    style = style,
                    color = markerColor,
                )
            } else {
                Box(dotModifier)
            }
        }
        val itemReadingKey = remember(readingKey, index) {
            readingKey?.let { "$it:item:$index" }
        }
        InlineText(
            text = item,
            style = style,
            color = color,
            palette = palette,
            onUrlClick = onUrlClick,
            cursor = cursor,
            modifier = Modifier.weight(1f),
            settled = settled,
            readingKey = itemReadingKey,
        )
    }
}

private val BulletMarkerColumnModifier = Modifier.width(MarkerWidth)
private val BulletRowPaddingModifier = Modifier.fillMaxWidth().padding(vertical = ListItemGap / 2)
private val CodeBlockGapModifier = Modifier.height(6.dp)
private val CodeBlockShape = RoundedCornerShape(12.dp)
private val TableBlockShape = RoundedCornerShape(10.dp)

@Composable
private fun CodeBlock(
    block: MdBlock.Code,
    palette: MarkdownPalette,
    cursor: Boolean,
    modifier: Modifier,
    readingKey: String? = LocalReadingTextKey.current,
) {
    val copyCode = com.suixing.agent.ui.chat.rememberCopyAction()
    val latestCode = androidx.compose.runtime.rememberUpdatedState(block.code)
    val readCode = remember(latestCode) { { latestCode.value } }
    val containerModifier = remember(modifier, palette.surfaceContainerHighest) {
        (if (modifier === Modifier) FillMaxWidthModifier else modifier.fillMaxWidth())
            .clip(CodeBlockShape)
            .background(palette.surfaceContainerHighest)
            .padding(12.dp)
    }
    Column(containerModifier) {
        CodeBlockHeader(
            language = block.language,
            readCode = readCode,
            copyCode = copyCode,
            palette = palette,
        )
        Spacer(CodeBlockGapModifier)
        val scroll = rememberScrollState()
        val canScrollHorizontal = remember(scroll) {
            { delta: Float ->
                if (delta < 0f) scroll.canScrollForward else scroll.canScrollBackward
            }
        }
        val horizontalScrollModifier = remember(scroll) {
            Modifier
                .horizontalScroll(scroll)
                .preferredFrameRate(FrameRateCategory.High)
        }
        val priorityModifier = Modifier.drawerScrollPriority(canScrollHorizontal)
        val codeScrollModifier = remember(priorityModifier, horizontalScrollModifier) {
            priorityModifier.then(horizontalScrollModifier)
        }
        CaretText(
            annotated = remember(block.code, cursor) { codeBlockAnnotatedText(block.code, cursor) },
            caretColor = palette.linkColor,
            cursor = cursor,
            modifier = codeScrollModifier,
            style = palette.codeStyle,
            color = palette.onSurface,
            readingKey = readingKey,
        )
    }
}

@Composable
private fun CodeBlockHeader(
    language: String,
    readCode: () -> String,
    copyCode: (String) -> Unit,
    palette: MarkdownPalette,
) {
    var copied by remember { mutableStateOf(false) }
    val indication = LocalIndication.current
    val copyModifier = remember(copyCode, readCode, indication) {
        CodeCopyButtonBaseModifier.clickable(
            interactionSource = null,
            indication = indication,
            role = Role.Button,
            onClick = {
                copyCode(readCode())
                copied = true
            },
        )
    }
    Row(CodeBlockHeaderModifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            // A fenced block with no info string — a plain ``` — has an empty language,
            // and the title row is drawn for every block so the copy button always sits
            // in the same place. An empty label left that row blank and the whole block
            // read as if something had failed to render; the user said so. 「代码」 is
            // what a block with no language is, and it keeps the row's height honest.
            text = language.ifBlank { "Markdown" },
            style = palette.codeLabelStyle,
            color = palette.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // Copying a code block is the one thing anyone does with one, and the
        // tick is the only confirmation there is room for.
        Box(
            modifier = copyModifier,
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(if (copied) R.drawable.ic_check else R.drawable.ic_copy),
                contentDescription = if (copied) "已复制" else "复制代码",
                tint = if (copied) palette.primary else palette.onSurfaceVariant,
                modifier = CodeCopyIconModifier,
            )
        }
    }
    if (copied) {
        LaunchedEffect(Unit) {
            delay(1500)
            copied = false
        }
    }
}

@Composable
private fun QuoteBlock(
    block: MdBlock.Quote,
    style: TextStyle,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    cursor: Boolean = false,
    modifier: Modifier = Modifier,
    settled: Boolean = !cursor,
    readingKey: String? = LocalReadingTextKey.current,
) {
    val lineColor = palette.quoteLineColor
    val density = LocalDensity.current
    // Pixel metrics and rule geometry are cached in drawWithCache so redraws never reallocate.
    val quoteModifier = remember(modifier, lineColor, density) {
        val indent = with(density) { (QuoteRuleWidth.roundToPx() + QuoteRuleGap.roundToPx()).toDp() }
        (if (modifier === Modifier) FillMaxWidthModifier else modifier.fillMaxWidth())
            .drawWithCache {
                val ruleWidthPx = QuoteRuleWidth.roundToPx().toFloat()
                val ruleCornerPx = QuoteRuleCorner.toPx()
                val width = ruleWidthPx.coerceAtMost(size.width)
                val topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f, 0f)
                val ruleSize = Size(width, size.height)
                val radius = CornerRadius(minOf(ruleCornerPx, width / 2f, size.height / 2f))
                onDrawBehind {
                    // Use the laid-out text height to draw the start-edge rule.
                    drawRoundRect(
                        color = lineColor,
                        topLeft = topLeft,
                        size = ruleSize,
                        cornerRadius = radius,
                    )
                }
            }
            .padding(start = indent)
    }
    InlineText(
        text = block.text,
        style = style,
        color = palette.onSurfaceVariant,
        palette = palette,
        onUrlClick = onUrlClick,
        cursor = cursor,
        settled = settled,
        modifier = quoteModifier,
        readingKey = readingKey,
    )
}

@Composable
private fun TableBlock(
    block: MdBlock.Table,
    style: TextStyle,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    cursor: Boolean = false,
    growing: Boolean = false,
    modifier: Modifier = Modifier,
    readingKey: String? = LocalReadingTextKey.current,
) {
    // Keep one current row snapshot for this keyed table block. Live parsers may publish a new
    // outer snapshot while most row cell lists are unchanged; reusing those exact references lets
    // Strong Skipping skip the unchanged TableCells calls. SideEffect commits only a composition
    // that was actually applied, and the holder retains no chain of earlier table versions.
    val rowSnapshot = remember { arrayOfNulls<ReusableTableRows>(1) }
    val reusableRows = reuseTableRows(rowSnapshot[0], block.header, block.rows)
    SideEffect { rowSnapshot[0] = reusableRows }
    val pathClick = LocalPathClick.current
    // Annotations can contain callbacks. A changed palette or handler gets a fresh local cache.
    val inlineCache = remember(palette, onUrlClick, pathClick) { TableInlineCache() }
    val tableRows = remember(IdentityKey(reusableRows.header), IdentityKey(reusableRows.rows)) {
        object : AbstractList<List<String>>() {
            override val size: Int get() = reusableRows.rows.size + 1
            override fun get(index: Int): List<String> =
                if (index == 0) reusableRows.header else reusableRows.rows[index - 1]
        }
    }
    // Pass cursorRow/growingRow into MeasuredTable instead of capturing them in rowContent,
    // so appending a new row keeps rowContent identical and skips all unchanged earlier rows.
    val cursorRow = if (cursor) tableRows.lastIndex else -1
    val growingRow = if (growing && reusableRows.rows.isNotEmpty()) tableRows.lastIndex else -1
    val dividerColor = palette.outlineVariant
    val tableModifier = remember(modifier, dividerColor) {
        (if (modifier === Modifier) FillMaxWidthModifier else modifier.fillMaxWidth())
            .clip(TableBlockShape)
            .border(1.dp, dividerColor, TableBlockShape)
            .preferredFrameRate(FrameRateCategory.High)
    }
    val rowContent = remember(readingKey, palette, color, onUrlClick, pathClick, inlineCache) {
        @Composable { row: Int, cells: List<String>, isCursor: Boolean, isGrowing: Boolean ->
            val rowReadingKey = remember(readingKey, row) {
                readingKey?.let { if (row == 0) "$it:header" else "$it:row:${row - 1}" }
            }
            TableCells(
                cells = cells,
                style = if (row == 0) palette.tableHeaderStyle else palette.tableCellStyle,
                color = color,
                palette = palette,
                onUrlClick = onUrlClick,
                onPathClick = pathClick,
                inlineCache = inlineCache,
                cursor = isCursor,
                readingKey = rowReadingKey,
                cacheLastCell = !isGrowing,
            )
        }
    }
    MeasuredTable(
        rows = tableRows,
        headerColor = palette.surfaceContainerHigh,
        dividerColor = dividerColor,
        modifier = tableModifier,
        cursorRow = cursorRow,
        growingRow = growingRow,
        rowContent = rowContent,
    )
}

/** The current rendered cell lists and the parser snapshot they came from. */
internal class ReusableTableRows internal constructor(
    val header: List<String>,
    val rows: List<List<String>>,
    internal val sourceHeader: List<String>,
    internal val sourceRows: List<List<String>>,
)

/**
 * Reuse immutable row cell lists at the same ordinal when their contents are unchanged.
 * Reference checks come first so append-only parser snapshots do not deep-compare old cells.
 * Duplicate rows are deliberately matched by ordinal, never by a content-keyed lookup.
 */
internal fun reuseTableRows(
    previous: ReusableTableRows?,
    header: List<String>,
    rows: List<List<String>>,
): ReusableTableRows {
    if (previous == null) return ReusableTableRows(header, rows, header, rows)
    if (previous.sourceHeader === header && previous.sourceRows === rows) {
        return previous
    }

    val stableHeader = previous.header.takeIf { it === header || it == header } ?: header
    val previousInputRows = previous.sourceRows
    val previousStableRows = previous.rows
    if (previousStableRows === previousInputRows && rows is CompletedTableRows &&
        previousInputRows is CompletedTableRows && rows.preservesRowReferencesFrom(previousInputRows)
    ) {
        return ReusableTableRows(stableHeader, rows, header, rows)
    }
    var stableRows: MutableList<List<String>>? = null

    for (index in 0 until rows.size) {
        val incoming = rows[index]
        val oldCells = previousStableRows.getOrNull(index)
        val oldInputCells = previousInputRows.getOrNull(index)
        val stableCells = when {
            oldCells == null -> incoming
            // This row's parser input is the same immutable list as last time. It may already
            // have been canonicalized to an older equal list, which remains the best UI input.
            oldInputCells === incoming -> oldCells
            oldCells === incoming -> oldCells
            oldCells == incoming -> oldCells
            else -> incoming
        }

        if (stableCells !== incoming && stableRows == null) {
            stableRows = ArrayList(rows.size)
            // Every earlier row matched the incoming reference, so only copy the outer list;
            // those cell lists are already shared with the parser snapshot.
            for (prefix in 0 until index) stableRows.add(rows[prefix])
        }
        stableRows?.add(stableCells)
    }

    return ReusableTableRows(
        header = stableHeader,
        rows = stableRows ?: rows,
        sourceHeader = header,
        sourceRows = rows,
    )
}

@Composable
private fun TableCells(
    cells: List<String>,
    style: TextStyle,
    color: Color,
    palette: MarkdownPalette,
    onUrlClick: ((String) -> Unit)?,
    onPathClick: ((String) -> Unit)?,
    inlineCache: TableInlineCache,
    cursor: Boolean = false,
    readingKey: String? = null,
    cacheLastCell: Boolean = true,
) {
    for (index in cells.indices) {
        val cell = cells[index]
        val caret = cursor && index == cells.lastIndex
        val cacheable = cacheLastCell || index != cells.lastIndex
        val cellReadingKey = remember(readingKey, index) {
            readingKey?.let { "$it:cell:$index" }
        }
        if (caret || !cacheable) {
            InlineText(
                text = cell,
                style = style,
                color = color,
                palette = palette,
                onUrlClick = onUrlClick,
                modifier = TableCellModifier,
                cursor = caret,
                settled = cacheable && !caret,
                readingKey = cellReadingKey,
            )
        } else {
            val annotated = remember(cell, inlineCache) {
                inlineCache.getOrParse(cell, caret = false, cacheable = true) {
                    buildInlineMarkdown(
                        text = cell,
                        codeBackground = palette.codeBackground,
                        codeColor = palette.codeColor,
                        linkColor = palette.linkColor,
                        onUrlClick = onUrlClick,
                        onPathClick = onPathClick,
                        codeFontSize = palette.codeFontSize,
                        appendCaret = false,
                        searchState = null,
                        appendOnly = false,
                        cacheNative = true,
                        prebuiltLinkStyle = palette.linkStyle,
                        prebuiltPathStyle = palette.pathStyle,
                        prebuiltCodeStyle = palette.codeSpanStyle,
                    )
                }
            }
            CaretText(annotated, style, color, palette.linkColor, TableCellModifier, false, readingKey = cellReadingKey)
        }
    }
}

private val TableCellModifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)

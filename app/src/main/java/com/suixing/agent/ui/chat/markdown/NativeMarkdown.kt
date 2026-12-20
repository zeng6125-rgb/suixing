package com.suixing.agent.ui.chat.markdown

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object NativeMarkdownJni {
    external fun nativeCreate(): Long
    external fun nativeCancel(handle: Long)
    external fun nativeRelease(handle: Long)
    external fun nativeParse(handle: Long, request: ByteArray): ByteArray
    external fun nativeInlineBatch(request: ByteArray): ByteArray?
    external fun nativeRuntime(op: Int, source: String, from: Int, parameter: Int, flag: Boolean): ByteArray?
}

internal data class NativeInlineRun(val text: String, val style: Int, val link: String?)
internal data class NativeMarkdownTail(val blocks: List<MdBlock>, val stableEnd: Int, val stableCount: Int, val continuation: AppendableMarkdownTail?)
internal data class NativeTableAppend(val lastLine: Int, val completed: List<List<String>>, val partial: List<String>?)

/** Shared cold and streaming parsers; Kotlin retains presentation objects and completed prefixes. */
internal object NativeMarkdown {
    const val BATCH_SIZE = 16
    private const val MAGIC = 0x314D5853
    private const val MAX_DOCUMENT_BYTES = 512 * 1024
    private const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
    private const val MAX_NODES = 50_000
    private val available: Boolean by lazy {
        try { System.loadLibrary("suixing_search"); true }
        catch (_: UnsatisfiedLinkError) { false }
        catch (_: SecurityException) { false }
    }
    val runtimeAvailable: Boolean get() = available
    private fun runtime(op: Int, source: String, from: Int = 0, parameter: Int = 0, flag: Boolean = false): Reader? {
        if (!available) return null
        val bytes = NativeMarkdownJni.nativeRuntime(op, source, from, parameter, flag) ?: return null
        return Reader(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
    }
    fun tail(source: String, from: Int): NativeMarkdownTail? {
        val reader = runtime(1, source, from) ?: return null
        val stable = reader.integer(); val count = reader.integer(); val blocks = reader.blocks(0)
        val continuation = when (reader.integer()) {
            1 -> AppendableMarkdownTail.Paragraph(from + reader.integer(), reader.string())
            2 -> {
                val body = from + reader.integer(); val last = from + reader.integer(); val bodyLine = reader.integer() != 0
                AppendableMarkdownTail.Code((blocks.last() as MdBlock.Code).language, body, last, bodyLine)
            }
            3 -> {
                val last = from + reader.integer(); val partial = reader.integer() != 0; val table = blocks.last() as MdBlock.Table
                AppendableMarkdownTail.Table(table.header, if (partial) table.rows.dropLast(1) else table.rows, last, if (partial) table.rows.last() else null)
            }
            else -> null
        }
        return NativeMarkdownTail(blocks, stable, count, continuation)
    }
    fun parseInline(source: String): List<NativeInlineRun>? =
        decodeInline(source)?.also { rememberInline(source, it) }

    internal fun parseInlineUnretained(source: String): List<NativeInlineRun>? =
        decodeInline(source)

    private fun decodeInline(source: String): List<NativeInlineRun>? {
        val reader = runtime(2, source) ?: return null
        return List(reader.count()) { NativeInlineRun(reader.string(), reader.integer(), reader.optionalString()) }
    }

    /** Pre-warms all non-literal inline runs off the main thread in one Rust batch JNI call. */
    fun warmInline(blocks: List<MdBlock>) {
        if (!runtimeAvailable || blocks.isEmpty()) return
        warmInlineAll(listOf(blocks))
    }

    /** Pre-warms inline runs across multiple opening documents in a single Rust batch JNI call. */
    fun warmInlineAll(documents: Collection<List<MdBlock>>) {
        if (!runtimeAvailable || documents.isEmpty()) return
        val candidates = LinkedHashSet<String>(64)
        for (blocks in documents) {
            for (block in blocks) {
                collectInlineCandidates(block, candidates)
            }
        }
        if (candidates.isEmpty()) return
        val missing = ArrayList<String>(candidates.size)
        if (available) {
            synchronized(inlineLock) {
                for (text in candidates) {
                    if (!inline.containsKey(text)) missing.add(text)
                }
            }
        } else {
            for (text in candidates) {
                if (inlineRuns(text) == null) missing.add(text)
            }
        }
        if (missing.isEmpty()) return
        if (!available || !warmInlineBatch(missing)) {
            for (text in missing) {
                parseInline(text)
            }
        }
    }

    private fun collectInlineCandidates(block: MdBlock, out: LinkedHashSet<String>) {
        when (block) {
            is MdBlock.Heading -> if (block.text.length >= 2 && !literalInlineSource(block.text)) out.add(block.text)
            is MdBlock.Paragraph -> if (block.text.length >= 2 && !literalInlineSource(block.text)) out.add(block.text)
            is MdBlock.Quote -> if (block.text.length >= 2 && !literalInlineSource(block.text)) out.add(block.text)
            is MdBlock.Bullet -> collectBulletInlineCandidates(block, out)
            is MdBlock.Table -> collectTableInlineCandidates(block, out)
            is MdBlock.Code, is MdBlock.Rule -> Unit
        }
    }

    private fun collectTableInlineCandidates(table: MdBlock.Table, out: LinkedHashSet<String>) {
        for (cell in table.header) {
            if (cell.length >= 2 && !literalInlineSource(cell)) out.add(cell)
        }
        for (row in table.rows) {
            for (cell in row) {
                if (cell.length >= 2 && !literalInlineSource(cell)) out.add(cell)
            }
        }
    }

    private fun collectBulletInlineCandidates(bullet: MdBlock.Bullet, out: LinkedHashSet<String>) {
        for (item in bullet.items) {
            if (item.length >= 2 && !literalInlineSource(item)) out.add(item)
        }
        for (nested in bullet.children.values) {
            for (child in nested) collectBulletInlineCandidates(child, out)
        }
    }

    private fun warmInlineBatch(texts: List<String>): Boolean {
        val candidateTexts = ArrayList<String>(texts.size)
        val candidateBytes = ArrayList<ByteArray>(texts.size)
        for (text in texts) {
            if (text.length > MAX_DOCUMENT_BYTES || hasUnpairedSurrogate(text)) continue
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_DOCUMENT_BYTES) {
                candidateTexts.add(text)
                candidateBytes.add(bytes)
            }
        }
        if (candidateTexts.isEmpty()) return true
        var from = 0
        while (from < candidateTexts.size) {
            var to = from
            var weight = 4L
            while (to < candidateTexts.size &&
                to - from < 256 &&
                weight + 4 + candidateBytes[to].size <= MAX_REQUEST_BYTES
            ) {
                weight += 4 + candidateBytes[to].size
                to++
            }
            if (to == from) {
                from++
                continue
            }
            val request = ByteBuffer.allocate(weight.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            request.putInt(to - from)
            for (i in from until to) {
                val bytes = candidateBytes[i]
                request.putInt(bytes.size).put(bytes)
            }
            val response = try {
                NativeMarkdownJni.nativeInlineBatch(request.array())
            } catch (_: UnsatisfiedLinkError) {
                return false
            }
            if (response != null && response.size in 4..MAX_RESPONSE_BYTES) {
                val reader = Reader(ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN))
                if (reader.integer() == to - from) {
                    val parsed = ArrayList<Pair<String, List<NativeInlineRun>>>(to - from)
                    var valid = true
                    for (i in from until to) {
                        val status = reader.integer()
                        if (status == 4) continue
                        if (status != 0) {
                            valid = false
                            break
                        }
                        val runs = List(reader.count()) {
                            NativeInlineRun(reader.string(), reader.integer(), reader.optionalString())
                        }
                        parsed.add(candidateTexts[i] to runs)
                    }
                    if (valid && !reader.input.hasRemaining() && parsed.isNotEmpty()) {
                        rememberInlineBatch(parsed)
                    }
                }
            }
            from = to
        }
        return true
    }
    fun imageSegments(source: String, streaming: Boolean): List<MessageSegment>? {
        val reader = runtime(3, source, flag = streaming) ?: return null
        val imageCount = reader.count()
        val result = ArrayList<MessageSegment>(imageCount * 2 + 1); var plain = 0
        repeat(imageCount) {
            val start = reader.integer(); val end = reader.integer(); val alt = reader.integer(); val altLength = reader.integer(); val url = reader.integer(); val urlLength = reader.integer()
            if (plain < start) result += MessageSegment.Text(source.substring(plain, start))
            result += MessageSegment.Image(source.substring(alt, alt + altLength), source.substring(url, url + urlLength)); plain = end
        }
        if (plain < source.length) result += MessageSegment.Text(source.substring(plain))
        return result
    }
    fun paragraphContinues(source: String, previous: Int): Boolean = runtime(4, source, previous) != null
    fun codeAppend(source: String, from: Int, previous: Int, bodyLine: Boolean): IntArray? {
        val scanFrom = if (bodyLine) previous else from
        val reader = runtime(5, source, scanFrom, previous - scanFrom, bodyLine) ?: return null
        val relative = reader.integer(); val nextBody = reader.integer()
        return intArrayOf(if (bodyLine && relative == 0) from else scanFrom + relative, nextBody)
    }
    fun tableAppend(source: String, from: Int, columns: Int, previousLength: Int, previousCells: List<String>?): NativeTableAppend? {
        val completedRow = previousCells?.takeIf { source.getOrNull(previousLength) == '\n' }
        val scanFrom = if (completedRow == null) from else previousLength + 1
        val reader = runtime(6, source, scanFrom, columns) ?: return null
        val last = scanFrom + reader.integer()
        val count = reader.count()
        val completed = ArrayList<List<String>>(count + if (completedRow == null) 0 else 1)
        if (completedRow != null) completed.add(completedRow)
        repeat(count) { completed.add(List(reader.count()) { reader.string() }) }
        val partial = if (reader.integer() == 0) null else List(reader.count()) { reader.string() }
        return NativeTableAppend(last, completed, partial)
    }

    private data class InlineEntry(val runs: List<NativeInlineRun>, val weight: Long)
    private val inlineLock = Any()
    private val inline = LinkedHashMap<String, InlineEntry>(16, 0.75f, true)
    private var inlineWeight = 0L

    fun inlineRuns(text: String): List<NativeInlineRun>? = synchronized(inlineLock) { inline[text]?.runs }

    private fun rememberInline(text: String, runs: List<NativeInlineRun>) {
        val weight = inlineEntryWeight(text, runs)
        if (weight > 2L * 1024 * 1024) return
        synchronized(inlineLock) {
            putInlineLocked(text, runs, weight)
        }
    }

    private fun rememberInlineBatch(entries: List<Pair<String, List<NativeInlineRun>>>) {
        synchronized(inlineLock) {
            for (index in entries.indices) {
                val (text, runs) = entries[index]
                val weight = inlineEntryWeight(text, runs)
                if (weight <= 2L * 1024 * 1024) putInlineLocked(text, runs, weight)
            }
        }
    }

    private fun inlineEntryWeight(text: String, runs: List<NativeInlineRun>): Long {
        var weight = text.length * 2L
        for (index in runs.indices) {
            val run = runs[index]
            weight += 40L + 2L * run.text.length + 2L * (run.link?.length ?: 0)
        }
        return weight
    }

    private fun putInlineLocked(text: String, runs: List<NativeInlineRun>, weight: Long) {
        inline.remove(text)?.let { inlineWeight -= it.weight }
        inline[text] = InlineEntry(runs, weight)
        inlineWeight += weight
        while (inline.size > 1024 || inlineWeight > 2L * 1024 * 1024) {
            val iterator = inline.entries.iterator()
            inlineWeight -= iterator.next().value.weight
            iterator.remove()
        }
    }

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            if (c.code in 0xD800..0xDFFF) {
                if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) {
                    i += 2
                    continue
                }
                return true
            }
            i++
        }
        return false
    }

    /** Omitted keys request the existing Kotlin parser for that complete document. */
    suspend fun parseBatch(texts: List<String>): Map<String, List<MdBlock>> {
        if (!available || texts.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, List<MdBlock>>()
        for (batch in texts.chunked(BATCH_SIZE)) {
            val candidateTexts = ArrayList<String>(batch.size)
            val candidateBytes = ArrayList<ByteArray>(batch.size)
            for (text in batch) {
                if (text.length > MAX_DOCUMENT_BYTES || hasUnpairedSurrogate(text)) continue
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.size <= MAX_DOCUMENT_BYTES) {
                    candidateTexts += text
                    candidateBytes += bytes
                }
            }
            // Split by bytes as well as count, so sixteen large documents cannot exceed JNI bounds.
            var from = 0
            while (from < candidateTexts.size) {
                var to = from
                var weight = 8L
                while (to < candidateTexts.size && weight + 4 + candidateBytes[to].size <= MAX_REQUEST_BYTES) {
                    weight += 4 + candidateBytes[to].size
                    to++
                }
                val request = ByteBuffer.allocate(weight.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                request.putInt(MAGIC).putInt(to - from)
                for (i in from until to) {
                    val bytes = candidateBytes[i]
                    request.putInt(bytes.size).put(bytes)
                }
                result.putAll(call(request.array(), candidateTexts.subList(from, to)))
                from = to
            }
        }
        return result
    }

    private suspend fun call(request: ByteArray, sources: List<String>): Map<String, List<MdBlock>> =
        suspendCancellableCoroutine { continuation ->
            val handle = NativeMarkdownJni.nativeCreate()
            if (handle <= 0) {
                continuation.resumeWithException(IOException("无法创建原生 Markdown 任务"))
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { NativeMarkdownJni.nativeCancel(handle) }
            try {
                if (continuation.isActive) continuation.resume(decode(NativeMarkdownJni.nativeParse(handle, request), sources))
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            } finally {
                NativeMarkdownJni.nativeRelease(handle)
            }
        }

    internal fun decode(bytes: ByteArray, sources: List<String>): Map<String, List<MdBlock>> {
        if (bytes.size !in 8..MAX_RESPONSE_BYTES) throw IOException("原生 Markdown 结果大小无效")
        val reader = Reader(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
        reader.valid(reader.integer() == MAGIC && reader.integer() == sources.size)
        val result = LinkedHashMap<String, List<MdBlock>>()
        for (source in sources) {
            val status = reader.integer()
            reader.valid(status == 0 || status == 4)
            if (status == 4) continue
            val length = reader.integer()
            reader.valid(length >= 0 && length <= reader.input.remaining())
            val end = reader.input.position() + length
            val document = reader.input.slice().order(ByteOrder.LITTLE_ENDIAN).also { it.limit(length) }
            val parsed = Reader(document)
            val blocks = parsed.blocks(0)
            val inlineCount = parsed.count()
            val preparedInline = ArrayList<Pair<String, List<NativeInlineRun>>>(inlineCount)
            repeat(inlineCount) {
                val text = parsed.string()
                val runs = List(parsed.count()) {
                    val display = parsed.string()
                    val style = parsed.integer()
                    parsed.valid(style in 0..63 && !(style and 4 != 0 && style and 16 != 0))
                    val link = parsed.optionalString()
                    NativeInlineRun(display, style, link)
                }
                preparedInline += text to runs
            }
            parsed.valid(!document.hasRemaining())
            if (preparedInline.isNotEmpty()) rememberInlineBatch(preparedInline)
            reader.input.position(end)
            result[source] = blocks
        }
        reader.valid(!reader.input.hasRemaining())
        return result
    }

    private class Reader(val input: ByteBuffer) {
        private var nodes = 0
        fun valid(condition: Boolean) { if (!condition) throw IOException("原生 Markdown 结果格式无效") }
        fun integer(): Int { valid(input.remaining() >= 4); return input.int }
        fun count(): Int = integer().also { valid(it in 0..MAX_NODES && it <= input.remaining() / 4) }
        fun string(): String {
            val size = integer()
            valid(size >= 0 && size <= input.remaining())
            if (size == 0) return ""
            val start = input.position()
            val text = String(input.array(), input.arrayOffset() + start, size, Charsets.UTF_8)
            input.position(start + size)
            return text
        }
        fun optionalString(): String? {
            val size = integer()
            valid(size >= 0 && size <= input.remaining())
            if (size == 0) return null
            val start = input.position()
            val text = String(input.array(), input.arrayOffset() + start, size, Charsets.UTF_8)
            input.position(start + size)
            return text
        }
        fun blocks(depth: Int): List<MdBlock> {
            valid(depth <= 8)
            val n = count()
            return if (n == 0) emptyList() else List(n) { block(depth) }
        }
        private fun block(depth: Int): MdBlock {
            nodes++
            valid(nodes <= MAX_NODES)
            return when (integer()) {
                1 -> MdBlock.Heading(integer().also { valid(it in 1..6) }, string())
                2 -> MdBlock.Paragraph(string())
                3 -> {
                    val ordered = integer().also { valid(it in 0..1) } == 1
                    val nesting = integer().also { valid(it in 0..MAX_LIST_DEPTH) }
                    val start = integer().also { valid(it in 0..MAX_LIST_START) }
                    val itemCount = count()
                    val items = if (itemCount == 0) emptyList() else List(itemCount) { string() }
                    val childCount = count()
                    val children = if (childCount == 0) emptyMap() else LinkedHashMap<Int, List<MdBlock.Bullet>>(childCount + (childCount + 2) / 3).apply {
                        repeat(childCount) {
                            val index = integer().also { valid(it in items.indices && it !in this) }
                            this[index] = blocks(depth + 1).map { valid(it is MdBlock.Bullet); it as MdBlock.Bullet }
                        }
                    }
                    MdBlock.Bullet(items, ordered, nesting, start, children)
                }
                4 -> MdBlock.Code(string(), string())
                5 -> MdBlock.Quote(string())
                6 -> MdBlock.Rule
                7 -> MdBlock.Table(List(count()) { string() }, List(count()) { List(count()) { string() } })
                else -> throw IOException("原生 Markdown 块类型无效")
            }
        }
    }
}

package com.suixing.agent.ui.chat.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/**
 * 助手回复里的一张图：Markdown 图片语法 `![alt](url)`，url 是 http(s) 地址或 `data:image/...;base64,`。
 *
 * 为什么单独抽出来：解析是纯函数，能在 JVM 单测里逐条钉住；渲染层只管把 [MessageSegment.Text]
 * 交给 MarkdownText、把 [MessageSegment.Image] 交给图片块。混在 Compose 里就没法验证了。
 */
@Immutable
internal sealed interface MessageSegment {
    data class Text(val text: String) : MessageSegment
    data class Image(val alt: String, val url: String) : MessageSegment
}

internal val LocalPreparedImageSegments = staticCompositionLocalOf<Map<String, List<MessageSegment>>> { emptyMap() }

private data class ImageSegmentsSource(val text: String, val streaming: Boolean, val version: Int, val id: Int)
private class CompletedImageSegments(val source: ImageSegmentsSource, val segments: List<MessageSegment>)

/**
 * Tracks the last committed `![` marker scan so monotonically growing streaming messages
 * inspect only the appended delta (plus one overlap char for a split `!` / `[`) on Main
 * instead of re-scanning the entire prefix on every token.
 */
internal class ImageMarkerScanCache {
    private var lastText: String = ""
    private var lastSourceId: Int = 0
    private var lastVersion: Int = -1
    private var hasMarker: Boolean = false

    fun hasImageMarker(text: String, sourceVersion: Int, sourceId: Int): Boolean {
        if (text === lastText) return hasMarker
        if (sourceId != 0 && sourceId == lastSourceId && sourceVersion >= lastVersion && text.length >= lastText.length) {
            if (hasMarker) return true
            val from = (lastText.length - 1).coerceAtLeast(0)
            return text.indexOf("![", from) >= 0
        }
        return text.indexOf("![") >= 0
    }

    fun record(text: String, sourceVersion: Int, sourceId: Int, foundMarker: Boolean) {
        lastText = text
        lastSourceId = sourceId
        lastVersion = sourceVersion
        hasMarker = foundMarker
    }
}

@Composable
internal fun rememberImageSegments(
    text: String,
    streaming: Boolean = false,
    sourceVersion: Int = -1,
    sourceId: Int = 0,
): List<MessageSegment> {
    val source = ImageSegmentsSource(text, streaming, sourceVersion, sourceId)
    val complete = remember(sourceId) {
        mutableStateOf(CompletedImageSegments(ImageSegmentsSource("", false, -1, 0), emptyList()), referentialEqualityPolicy())
    }
    val markerCache = remember(sourceId) { ImageMarkerScanCache() }
    val hasMarker = markerCache.hasImageMarker(text, sourceVersion, sourceId)
    if (!hasMarker) {
        val plain = remember(text) { if (text.isEmpty()) emptyList() else listOf(MessageSegment.Text(text)) }
        SideEffect {
            markerCache.record(text, sourceVersion, sourceId, foundMarker = false)
            val prev = complete.value
            if (prev.segments !== plain || prev.source != source) {
                complete.value = CompletedImageSegments(source, plain)
            }
        }
        return plain
    }
    if (!streaming) LocalPreparedImageSegments.current[text]?.let { prepared ->
        SideEffect {
            markerCache.record(text, sourceVersion, sourceId, foundMarker = true)
            val prev = complete.value
            if (prev.segments !== prepared || prev.source != source) {
                complete.value = CompletedImageSegments(source, prepared)
            }
        }
        return prepared
    }
    val cached = complete.value
    if (!streaming && cached.source.text == text && !cached.source.streaming) {
        SideEffect { markerCache.record(text, sourceVersion, sourceId, foundMarker = true) }
        return cached.segments
    }
    if (!streaming) {
        val settled = remember(text) { splitImageSegments(text, streaming = false) }
        SideEffect {
            markerCache.record(text, sourceVersion, sourceId, foundMarker = true)
            val prev = complete.value
            if (prev.segments !== settled || prev.source != source) {
                complete.value = CompletedImageSegments(source, settled)
            }
        }
        return settled
    }
    SideEffect { markerCache.record(text, sourceVersion, sourceId, foundMarker = true) }
    val current = rememberUpdatedState(source)
    LaunchedEffect(complete) {
        snapshotFlow { current.value }.conflate().collect { requested ->
            val segments = withContext(Dispatchers.Default) { splitImageSegments(requested.text, requested.streaming) }
            val latest = current.value
            if (latest == requested || requested.id != 0 && latest.id == requested.id &&
                latest.streaming == requested.streaming && latest.version >= requested.version &&
                latest.text.length >= requested.text.length
            ) complete.value = CompletedImageSegments(requested, segments)
        }
    }
    return if (cached.source.text == text || sourceId != 0 && cached.source.id == sourceId &&
        sourceVersion >= cached.source.version && text.length >= cached.source.text.length
    ) cached.segments else emptyList()
}

private fun isImageRegexSpace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'

/** Find the closing parenthesis of a renderable image, or return -1. */
private fun renderableImageUrlEnd(text: String, altEnd: Int): Int {
    val n = text.length
    if (altEnd >= n - 2 || text[altEnd + 1] != '(') return -1
    val urlStart = altEnd + 2
    var urlEnd = urlStart
    while (urlEnd < n) {
        val ch = text[urlEnd]
        if (ch == ')' || isImageRegexSpace(ch)) break
        urlEnd++
    }
    if (urlEnd == urlStart || urlEnd >= n || text[urlEnd] != ')') return -1
    return if (isRenderableImageUrlRegion(text, urlStart, urlEnd)) urlEnd else -1
}

private fun isRenderableImageUrlRegion(text: String, start: Int, end: Int): Boolean {
    val len = end - start
    return (len >= 7 && text.regionMatches(start, "http://", 0, 7, ignoreCase = true)) ||
        (len >= 8 && text.regionMatches(start, "https://", 0, 8, ignoreCase = true)) ||
        (len >= 11 && text.regionMatches(start, "data:image/", 0, 11, ignoreCase = true))
}

/** 只认这两种：能联网取的地址，与内联的 base64 图片。其它（相对路径、file://）当普通文字。 */
internal fun isRenderableImageUrl(url: String): Boolean =
    url.startsWith("http://", true) ||
        url.startsWith("https://", true) ||
        url.startsWith("data:image/", true)

/** `data:image/png;base64,AAAA` → `AAAA`；不是 data URL 时返回 null。 */
internal fun base64PayloadOf(url: String): String? {
    if (!url.startsWith("data:image/", true)) return null
    val at = url.indexOf(";base64,")
    if (at < 0) return null
    return url.substring(at + ";base64,".length).takeIf { it.isNotBlank() }
}

/**
 * 把一段正文切成「文字段 / 图片段」，保序。
 *
 * 围栏代码块（``` 或 ~~~）里的 `![x](y)` **不算图片**：那是用户/Al 想展示的源码，换成图就把
 * 例子吃掉了。行内代码里的同样不动（同一行里成对的反引号）。
 */
internal fun splitImageSegments(text: String, streaming: Boolean = false): List<MessageSegment> {
    if (text.isEmpty()) return emptyList()
    if (!text.contains("![")) return listOf(MessageSegment.Text(text))
    NativeMarkdown.imageSegments(text, streaming)?.let { return it }

    var out: ArrayList<MessageSegment>? = null
    var plainStart = 0
    var fence: String? = null
    var i = 0
    val len = text.length
    var altEnd = -1

    while (i < len) {
        // 行首的围栏：切换代码块状态，本身当普通文字。
        // 直接 startsWith 判定，不再每行 substring(3) 分配一个小 String —— 这段在流式
        // 每帧都跑，长文一次就是几百次分配；剩余不足 3 字符时 startsWith 同样返回 false。
        if (i == 0 || text[i - 1] == '\n') {
            val marker = when {
                text.startsWith("```", i) -> "```"
                text.startsWith("~~~", i) -> "~~~"
                else -> null
            }
            if (marker != null) {
                fence = if (fence == null) marker else if (fence == marker) null else fence
            }
        }
        val c = text[i]
        if (fence == null && c == '\\' && i + 1 < len &&
            (text[i + 1] == '`' || text[i + 1] == '\\' || text[i + 1] == '!')
        ) {
            i += 2
            continue
        }
        if (fence == null && c == '`') {
            val openingEnd = backtickRunEnd(text, i)
            val lineEnd = text.indexOf('\n', openingEnd).let { if (it < 0) len else it }
            var closing = text.indexOf('`', openingEnd)
            var spanEnd = openingEnd
            while (closing in openingEnd until lineEnd) {
                val closingEnd = backtickRunEnd(text, closing)
                if (closingEnd - closing == openingEnd - i) {
                    spanEnd = closingEnd
                    break
                }
                closing = text.indexOf('`', closingEnd)
            }
            // A streamed example can contain a complete image before its closing backticks arrive.
            if (spanEnd == openingEnd && streaming && lineEnd == len) spanEnd = lineEnd
            i = spanEnd
            continue
        }
        if (fence == null && c == '!' && i + 1 < len && text[i + 1] == '[') {
            // Markers before the same closing bracket can reuse its position.
            // len also records that there are no more closing brackets.
            val altStart = i + 2
            if (altEnd < altStart) {
                altEnd = text.indexOf(']', altStart).let { if (it < 0) len else it }
            }
            val urlEnd = renderableImageUrlEnd(text, altEnd)
            if (urlEnd >= 0) {
                val segments = out ?: ArrayList<MessageSegment>(4).also { out = it }
                if (i > plainStart) segments += MessageSegment.Text(text.substring(plainStart, i))
                segments += MessageSegment.Image(
                    alt = text.substring(altStart, altEnd),
                    url = text.substring(altEnd + 2, urlEnd),
                )
                i = urlEnd + 1
                plainStart = i
                continue
            }
        }
        i++
    }
    val segments = out ?: return listOf(MessageSegment.Text(text))
    if (plainStart < len) {
        segments += MessageSegment.Text(text.substring(plainStart))
    }
    return segments
}

private fun backtickRunEnd(text: String, start: Int): Int {
    var end = start
    while (end < text.length && text[end] == '`') end++
    return end
}

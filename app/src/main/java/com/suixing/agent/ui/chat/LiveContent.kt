package com.suixing.agent.ui.chat

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal data class LiveContent(val chatId: String, val runId: String, val parts: List<LivePart>)

internal fun ChatUiState.screenSnapshot(): ChatUiState = copy(
    liveParts = emptyList(),
    streaming = "",
    // 思考正文现在以修订号参与判等（issue #57 §3）；快照里把它归零，
    // 语义与原来"清空 reasoning 字符串"一致：这份快照不再代表活的思考流。
    reasoningRevision = 0,
)

internal fun ChatUiState.liveContent(): LiveContent = LiveContent(conversationId, liveRunId, liveParts)

/** Text updates replace their versioned wrapper; unchanged tool blocks retain their UI lists. */
internal class LivePartProjection(private val runId: String) {
    private var previous: List<LivePart> = emptyList()
    private var mapped: List<Part?> = emptyList()
    private var reasoningVisible = true
    private var rendered: List<Part> = emptyList()

    @Synchronized
    fun project(parts: List<LivePart>, showReasoning: Boolean): List<Part> {
        if (parts === previous && showReasoning == reasoningVisible) return rendered
        // Fast path for monotonic tail text/thinking streaming (99% of 60Hz ticks):
        // when only the last element changed and maps 1-to-1 to the last rendered Part,
        // skip full list remapping, equality scan, and tool-coalescing rebuild.
        val count = parts.size
        if (count > 0 && count == previous.size && count == mapped.size &&
            showReasoning == reasoningVisible && rendered.isNotEmpty()
        ) {
            val tailIndex = count - 1
            val tailPart = parts[tailIndex]
            val isStreamTail = tailPart is LivePart.Text || (tailPart is LivePart.Thinking && showReasoning)
            if (isStreamTail && tailPart !== previous[tailIndex] && mapped[tailIndex] === rendered[rendered.lastIndex]) {
                var prefixUnchanged = true
                for (i in 0 until tailIndex) {
                    if (parts[i] !== previous[i]) {
                        prefixUnchanged = false
                        break
                    }
                }
                if (prefixUnchanged) {
                    val mappedTail: Part = if (tailPart is LivePart.Text) {
                        val text = tailPart.text
                        Part.Text(
                            text = text,
                            bornAtMs = tailPart.bornAtMs,
                            sourceVersion = tailPart.version,
                            sourceId = System.identityHashCode(tailPart.buffer),
                            hasImageMarker = tailPart.buffer.hasImageMarkerIn(text),
                        )
                    } else {
                        val thinking = tailPart as LivePart.Thinking
                        Part.Thinking(thinking.text, thinking.tokens, thinking.elapsedMs, runId)
                    }
                    val nextMapped = ArrayList<Part?>(mapped).apply { set(tailIndex, mappedTail) }
                    val nextRendered = ArrayList<Part>(rendered).apply { set(lastIndex, mappedTail) }
                    previous = parts
                    mapped = nextMapped
                    rendered = nextRendered
                    return nextRendered
                }
            }
        }
        val next = parts.mapIndexed { index, part ->
            if (previous.getOrNull(index) === part &&
                (part !is LivePart.Thinking || showReasoning == reasoningVisible)) {
                mapped[index]
            } else when (part) {
                is LivePart.Thinking -> if (showReasoning) {
                    Part.Thinking(part.text, part.tokens, part.elapsedMs, runId)
                } else null
                is LivePart.Tools -> Part.Tools(part.calls.map(ToolLine::of))
                is LivePart.Text -> {
                    val text = part.text
                    Part.Text(
                        text = text,
                        bornAtMs = part.bornAtMs,
                        sourceVersion = part.version,
                        sourceId = System.identityHashCode(part.buffer),
                        hasImageMarker = part.buffer.hasImageMarkerIn(text),
                    )
                }
                is LivePart.Steer -> Part.Steer(part.message)
                is LivePart.Trace -> Part.Trace(part.note)
                is LivePart.Compress -> Part.Compress(part.checkpoint)
            }
        }
        var unchanged = next.size == mapped.size
        if (unchanged) {
            for (i in 0 until next.size) {
                if (next[i] !== mapped[i]) {
                    unchanged = false
                    break
                }
            }
        }
        previous = parts
        mapped = next
        reasoningVisible = showReasoning
        if (!unchanged) rendered = buildList {
            var index = 0
            while (index < next.size) {
                val start = index
                val part = next[index++]
                if (part !is Part.Tools) {
                    if (part != null) add(part)
                    continue
                }
                var callCount = part.calls.size
                while (next.getOrNull(index) is Part.Tools) {
                    callCount += (next[index++] as Part.Tools).calls.size
                }
                val old = rendered.getOrNull(size) as? Part.Tools
                var callIndex = 0
                add(if (old != null && old.calls.size == callCount &&
                    (start until index).all { (next[it] as Part.Tools).calls.all { call -> old.calls[callIndex++] === call } }
                ) old else if (index == start + 1) part else Part.Tools(buildList {
                    for (position in start until index) addAll((next[position] as Part.Tools).calls)
                }))
            }
        }
        return rendered
    }
}

internal fun projectLiveContent(
    source: Flow<LiveContent>,
    projection: LivePartProjection,
    chatId: String,
    runId: String,
    showReasoning: Boolean,
): Flow<Pair<LiveContent, List<Part>>> = flow {
    var matchedRun = false
    var hasRenderedParts = false
    source
        .conflate()
        .flowOn(Dispatchers.Default)
        .collect { live ->
            if (live.chatId == chatId && live.runId == runId) {
                matchedRun = true
                // Materialize the text snapshot on demand off Main: while the collector is busy,
                // only the single conflated LiveContent revision is buffered (never 64 full strings).
                val parts = withContext(Dispatchers.Default) {
                    projection.project(live.parts, showReasoning)
                }
                if (parts.isNotEmpty()) hasRenderedParts = true
                emit(live to parts)
            } else if (!matchedRun || !hasRenderedParts) {
                // Initial mount against a foreign/empty source still signals readiness
                // so conversation switches never deadlock awaiting an unowned run.
                emit(live to emptyList())
            }
            // Once this (chatId, runId) has rendered live parts, ignore mismatched post-endSession
            // emissions (liveRunId == "") while LiveTranscriptRow awaits disposal on the next
            // screenState frame so the live bubble never collapses to an empty shell for 1 frame.
        }
}

/** The token stream subscribes inside the live item; the stored transcript remains skippable. */
@Composable
internal fun LiveMessageParts(
    actions: ChatScreenActions,
    chatId: String,
    runId: String,
    showReasoning: Boolean,
    content: @Composable (List<Part>) -> Unit,
) {
    val projection = remember(chatId, runId) { LivePartProjection(runId) }
    val flow = remember(actions, chatId, runId, showReasoning) {
        projectLiveContent(actions.liveContent, projection, chatId, runId, showReasoning)
    }
    key(chatId, runId) {
        val prepared by flow.collectAsStateWithLifecycle<Pair<LiveContent, List<Part>>?>(initialValue = null)
        val parts = prepared?.takeIf { it.first.chatId == chatId && it.first.runId == runId }?.second.orEmpty()
        val visible = remember(IdentityKey(parts), showReasoning) {
            if (showReasoning || parts.none { it is Part.Thinking }) parts
            else parts.filterNot { it is Part.Thinking }
        }
        content(visible)
        InitialViewportContentReady(prepared != null)
    }
}

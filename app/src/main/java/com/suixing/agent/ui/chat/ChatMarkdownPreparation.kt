package com.suixing.agent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.suixing.agent.ui.chat.markdown.MdBlock
import com.suixing.agent.ui.chat.markdown.MessageSegment
import com.suixing.agent.ui.chat.markdown.SettledBlocks
import com.suixing.agent.ui.chat.markdown.peekPreparedMarkdown
import com.suixing.agent.ui.chat.markdown.prepareMarkdownTexts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PendingRowMarkdown(
    val id: String,
    private val texts: List<String>,
    private val cached: RowMarkdownDocuments,
    val segments: Map<String, List<MessageSegment>>,
) {
    fun collectMissingTexts(destination: MutableList<String>) {
        for (index in texts.indices) {
            val text = texts[index]
            if (text.length >= SettledBlocks.MIN_CHARS && !cached.containsKey(text)) destination.add(text)
        }
    }

    fun documentsFrom(prepared: RowMarkdownDocuments): RowMarkdownDocuments {
        if (texts.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, List<MdBlock>>(((texts.size * 4 + 2) / 3).coerceAtLeast(4))
        for (index in texts.indices) {
            val text = texts[index]
            val document = cached[text] ?: prepared[text]
            if (document != null) result[text] = document
        }
        return result
    }
}

/** A parser may finish after paging, editing, or switching chats; only a current projection publishes. */
@Composable
internal fun rememberChatMarkdownPreparation(
    state: ChatUiState,
    transcript: ChatTranscriptProjection,
    actions: ChatScreenActions,
): suspend (List<ChatRow>) -> Unit {
    val rowDocuments = transcript.rowDocuments
    val listState = transcript.listState
    val rowKeyIndices = transcript.rowKeyIndices
    val visible = transcript.visible
    val conversationId = state.conversationId
    val messagesRevision = state.messagesRevision
    val activeRuns = state.activeRuns
    val liveRunId = state.liveRunId
    val runningHere = state.runningHere
    return remember(
        rowDocuments,
        listState,
        IdentityKey(rowKeyIndices),
        IdentityKey(visible),
        actions,
        conversationId,
        messagesRevision,
        IdentityKey(activeRuns),
        liveRunId,
        runningHere,
    ) {
        suspend fun prepareRows(rows: List<ChatRow>) {
            fun sourceIsCurrent(): Boolean {
                val current = actions.screenState.value
                return current.conversationId == conversationId &&
                    current.messagesRevision == messagesRevision && current.activeRuns == activeRuns &&
                    current.liveRunId == liveRunId && current.runningHere == runningHere
            }
            var readyToPublish: ArrayList<Triple<String, Map<String, List<MdBlock>>, Map<String, List<MessageSegment>>>>? = null
            var backgroundInputs: ArrayList<Triple<ChatRow, RowMarkdownDocuments?, Map<String, List<MessageSegment>>>>? = null
            for (index in rows.indices) {
                val row = rows[index]
                val id = row.message.id
                val documents = rowDocuments.peek(id)
                val cachedSegments = rowDocuments.peekImageSegments(id)
                if (row.parts.isEmpty() && documents == null && cachedSegments.isEmpty()) continue
                when (val plan = planRowMarkdown(row.parts, documents, cachedSegments) { text ->
                    SettledBlocks.get(text) ?: peekPreparedMarkdown(text)
                }) {
                    RowMarkdownPlan.Cached -> Unit
                    is RowMarkdownPlan.Ready -> {
                        val target = readyToPublish
                            ?: ArrayList<Triple<String, Map<String, List<MdBlock>>, Map<String, List<MessageSegment>>>>(rows.size)
                                .also { readyToPublish = it }
                        target.add(Triple(id, plan.documents, plan.segments))
                    }
                    RowMarkdownPlan.NeedsBackground -> {
                        val target = backgroundInputs
                            ?: ArrayList<Triple<ChatRow, RowMarkdownDocuments?, Map<String, List<MessageSegment>>>>(rows.size)
                                .also { backgroundInputs = it }
                        target.add(Triple(row, documents, cachedSegments))
                    }
                }
            }
            val coldSources = backgroundInputs
            if (coldSources != null) {
                val (pending, prepared) = withContext(Dispatchers.Default) {
                    val pending = ArrayList<PendingRowMarkdown>(coldSources.size)
                    for (index in coldSources.indices) {
                        val (row, documents, cachedSegments) = coldSources[index]
                        val segments = imageSegmentsToPrepare(row.parts, cachedSegments)
                        val sameSegments = segments === cachedSegments || segments.keys == cachedSegments.keys
                        val texts = markdownTextsToPrepare(
                            row.parts,
                            if (sameSegments) documents else null,
                            segments,
                        )
                        if (texts != null) {
                            pending.add(PendingRowMarkdown(row.message.id, texts, documents.orEmpty(), segments))
                        }
                    }
                    val missing = ArrayList<String>(pending.size)
                    for (index in pending.indices) pending[index].collectMissingTexts(missing)
                    val prepared = if (missing.isNotEmpty()) prepareMarkdownTexts(missing) else emptyMap()
                    pending to prepared
                }
                // A parser may finish after a branch/page/chat changed during suspension.
                // Its old document must not publish into, or evict, the current row cache.
                if (!sourceIsCurrent()) return
                publishReadyDocuments(rowDocuments, readyToPublish)
                for (index in pending.indices) {
                    val row = pending[index]
                    rowDocuments.publish(row.id, row.documentsFrom(prepared), row.segments)
                }
            } else if (readyToPublish != null) {
                publishReadyDocuments(rowDocuments, readyToPublish)
            }
            if (!sourceIsCurrent()) return
            if (rowDocuments.hasPreparedDocuments()) {
                val visibleItems = listState.layoutInfo.visibleItemsInfo
                val retained = HashSet<String>(maxOf((rows.size + visibleItems.size) * 2, 16))
                for (index in rows.indices) retained.add(rows[index].message.id)
                for (index in visibleItems.indices) {
                    rowKeyIndices[visibleItems[index].key]?.let { retained.add(visible[it].message.id) }
                }
                rowDocuments.retainDocuments(retained)
            }
        }

        ::prepareRows
    }
}

private fun publishReadyDocuments(
    rowDocuments: RowMarkdownCache,
    readyToPublish: ArrayList<Triple<String, Map<String, List<MdBlock>>, Map<String, List<MessageSegment>>>>?,
) {
    if (readyToPublish == null) return
    for (index in readyToPublish.indices) {
        val (id, documents, segments) = readyToPublish[index]
        rowDocuments.publish(id, documents, segments)
    }
}

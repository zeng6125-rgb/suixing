package com.suixing.agent.ui.chat

import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.ViewportBookmark

/** Preserves indexOfFirst semantics even for older transcripts with duplicate IDs. */
internal fun List<StoredMessage>.firstPositions(): Map<String, Int> = buildMap {
    forEachIndexed { index, message -> putIfAbsent(message.id, index) }
}

/** The transcript only looks up checkpoint boundaries and saved reading positions. */
internal fun List<StoredMessage>.readingPositions(
    checkpoints: List<ContextCheckpoint>,
    bookmark: ViewportBookmark?,
): Map<String, Int> {
    val reading = bookmark?.takeUnless { it.followLatest }
    if (checkpoints.isEmpty() && reading == null) return emptyMap()
    val missing = HashSet<String>()
    for (checkpoint in checkpoints) {
        missing.add(checkpoint.fromMessageId)
        missing.add(checkpoint.toMessageId)
    }
    if (reading != null) {
        reading.messageId?.let(missing::add)
        missing.addAll(reading.nearbyMessageIds)
    }
    if (missing.isEmpty()) return emptyMap()
    return buildMap(missing.size) {
        for ((index, message) in this@readingPositions.withIndex()) {
            if (missing.remove(message.id)) {
                put(message.id, index)
                if (missing.isEmpty()) break
            }
        }
    }
}

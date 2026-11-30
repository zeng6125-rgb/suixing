package com.suixing.agent.ui.chat

import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.ViewportBookmark
import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

class MessagePositionsTest {
    private fun checkpoint(from: String, to: String) = ContextCheckpoint(
        "checkpoint", 0L, from, to, "summary", 2, 0,
    )

    @Test fun readingPositionsKeepFirstOccurrencesAndOmitUnloadedBoundaries() {
        val messages = listOf("duplicate", "anchor", "duplicate", "other").map {
            StoredMessage(it, Roles.USER, "body")
        }
        val checkpoints = listOf(checkpoint("duplicate", "not-loaded"))
        val bookmark = ViewportBookmark(
            "chat", messageId = "anchor", nearbyMessageIds = listOf("duplicate"), followLatest = false,
        )
        assertEquals(mapOf("duplicate" to 0, "anchor" to 1), messages.readingPositions(checkpoints, bookmark))
        assertEquals(mapOf("duplicate" to 0), messages.readingPositions(checkpoints, bookmark.copy(followLatest = true)))
        assertEquals(emptyMap<String, Int>(), messages.readingPositions(emptyList(), bookmark.copy(followLatest = true)))
    }

    @Test fun loadedTranscriptIndexCost() {
        for ((size, iterations) in listOf(250 to 800, 2400 to 120, 12000 to 30)) {
            val messages = List(size) { StoredMessage("message-$it", Roles.USER, "body") }
            val first = "message-${size / 2}"
            val last = "message-${size - 5}"
            val checkpoints = listOf(checkpoint(first, last))
            val bookmark = ViewportBookmark("chat", messageId = last,
                nearbyMessageIds = listOf(first), followLatest = false)
            assertEquals(messages.firstPositions().filterKeys { it == first || it == last },
                messages.readingPositions(checkpoints, bookmark))
            measureJvmBatches("reading-index-full rows=$size", iterations) {
                messages.firstPositions().getValue(last)
            }
            measureJvmBatches("reading-index-restore rows=$size", iterations) {
                messages.readingPositions(checkpoints, bookmark).getValue(last)
            }
        }
    }
}

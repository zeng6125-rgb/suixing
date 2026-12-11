package com.suixing.agent.ui.chat

import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.geometry.Offset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollPerfIsolationTest {

    @Test
    fun `writing another run expansion slot does not invalidate observers of unrelated rows`() {
        val backing = mutableStateMapOf<String, Boolean>()
        val expansion = ReasoningExpansion("chat-1", backing)
        val partsA = listOf(
            Part.Thinking("think A", 10, 20, "run-a"),
            Part.Tools(listOf(ToolLine("read_file", "{}", true, true, 5))),
            Part.Text("answer A"),
        )
        val partsB = listOf(
            Part.Thinking("think B", 10, 20, "run-b"),
            Part.Text("answer B"),
        )

        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            var rowAInvalidations = 0
            var timeAInvalidations = 0
            val rowAToken = Any()
            val timeAToken = Any()

            fun observeRowA(): Boolean {
                var expanded = false
                observer.observeReads(rowAToken, { rowAInvalidations++ }) {
                    expanded = expansion.summaryExpanded(partsA, "run-a", streaming = false)
                }
                return expanded
            }

            fun observeTimeA(): Boolean? {
                var visible: Boolean? = null
                observer.observeReads(timeAToken, { timeAInvalidations++ }) {
                    visible = expansion.stored("time:run-a")
                }
                return visible
            }

            assertFalse(observeRowA())
            assertNull(observeTimeA())

            // Mutating run-b (simulating scrolling past historical rows or toggling another row)
            // must not invalidate run-a's summary or timestamp scopes.
            expansion.settleSummary("run-b", expanded = false, deferred = false)
            expansion.set(summarySlot("run-b"), true)
            expansion.set(thinkSlot(partsB, 0, "run-b"), true)
            expansion.set("time:run-b", false)
            Snapshot.sendApplyNotifications()

            assertEquals(0, rowAInvalidations)
            assertEquals(0, timeAInvalidations)

            // Toggling run-a's nested tool call must invalidate run-a's summary observer only.
            val toolsSlotA = processFoldSlot(partsA, 1, "run-a")!!
            expansion.set("$toolsSlotA:call:0", true)
            Snapshot.sendApplyNotifications()

            assertEquals(1, rowAInvalidations)
            assertEquals(0, timeAInvalidations)
            assertTrue(observeRowA())

            // Toggling run-a's timestamp invalidates timeA without touching rowA.
            expansion.set("time:run-a", false)
            Snapshot.sendApplyNotifications()

            assertEquals(1, rowAInvalidations)
            assertEquals(1, timeAInvalidations)
            assertEquals(false, observeTimeA())
        } finally {
            observer.stop()
        }
    }

    @Test
    fun `retainedViewport never allocates or evicts active historical viewports`() {
        val expansion = ReasoningExpansion("chat-1", mutableMapOf())
        val existing = expansion.viewport("run-old:text:0")
        repeat(64) { index ->
            assertNull(expansion.retainedViewport("historical-$index:text:0"))
        }
        assertSame(existing, expansion.retainedViewport("run-old:text:0"))
    }

    @Test
    fun `isProtectedRun matches only the currently protected run`() {
        val expansion = ReasoningExpansion("chat-1", mutableMapOf())
        assertFalse(expansion.isProtectedRun("run-1"))
        expansion.protectRun("run-1")
        assertTrue(expansion.isProtectedRun("run-1"))
        assertFalse(expansion.isProtectedRun("run-2"))
        expansion.protectRun("run-2")
        assertFalse(expansion.isProtectedRun("run-1"))
        assertTrue(expansion.isProtectedRun("run-2"))
    }

    @Test
    fun `BlockPressInteractionSource tracks press state synchronously and notifies only on edges`() = runBlocking {
        val source = BlockPressInteractionSource()
        var notifications = 0
        source.onPressedChanged = { notifications++ }

        assertFalse(source.isPressed)
        val firstPress = PressInteraction.Press(Offset.Zero)
        val secondPress = PressInteraction.Press(Offset(10f, 10f))

        source.emit(firstPress)
        assertTrue(source.isPressed)
        assertEquals(1, notifications)

        // Nested press keeps pressed=true without redundant draw invalidation.
        source.emit(secondPress)
        assertTrue(source.isPressed)
        assertEquals(1, notifications)

        // First release still leaves one active press.
        source.emit(PressInteraction.Release(firstPress))
        assertTrue(source.isPressed)
        assertEquals(1, notifications)

        // Final cancel clears pressed and triggers one edge notification.
        assertTrue(source.tryEmit(PressInteraction.Cancel(secondPress)))
        assertFalse(source.isPressed)
        assertEquals(2, notifications)

        // Extra cancel is a no-op and never underflows.
        assertTrue(source.tryEmit(PressInteraction.Cancel(secondPress)))
        assertFalse(source.isPressed)
        assertEquals(2, notifications)
    }

    @Test
    fun `formatTime reuses ThreadLocal Date without stale timestamp bleed`() {
        val now = System.currentTimeMillis()
        val recent = now - 60_000L
        val older = now - 3 * 24 * 60 * 60 * 1000L
        val expectedRecent = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(recent))
        val expectedOlder = SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(older))

        assertEquals(expectedRecent, formatTime(recent))
        assertEquals(expectedOlder, formatTime(older))
        assertEquals(expectedRecent, formatTime(recent))
    }
}

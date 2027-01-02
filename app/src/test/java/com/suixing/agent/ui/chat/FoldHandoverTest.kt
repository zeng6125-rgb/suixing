package com.suixing.agent.ui.chat

import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FoldHandoverTest {
    @Test fun `folded reasoning keeps the first nonblank line without splitting its remaining text`() {
        val inputs = listOf("", " \t\r\n\u2003", "\r\n \t正文🙂 \r\n余下内容",
            "第一行\r仍在同一行\n后续", "\n预览\n" + "后续内容\n".repeat(10_000))
        for (text in inputs) {
            assertEquals(text.split('\n').firstOrNull { it.isNotBlank() }?.trim().orEmpty(),
                reasoningPreview(text))
        }
    }

    @Test fun `visiting folded history keeps existing reasoning reveal state`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        val existing = state.viewport("already-opened").prose
        repeat(32) { assertNull(state.retainedProse("folded-$it")) }
        assertSame(existing, state.retainedProse("already-opened"))
    }

    @Test fun `single pass fold identities preserve raw run ordinals and cumulative calls`() {
        val firstCall = ToolLine("run-shell", "{}", false, true, 0)
        val source = listOf(
            Part.Thinking("legacy", 0, 0, ""),
            Part.Tools(listOf(firstCall, firstCall)),
            Part.Thinking("named", 0, 0, "fallback"),
            Part.Thinking("legacy again", 0, 0, ""),
            Part.Text("body"),
            Part.Tools(listOf(firstCall)),
        )
        val expected = source.indices.map { processFoldSlot(source, it, "fallback") }
        assertEquals(expected, processFoldSlots(source, "fallback"))
        assertEquals(listOf("fallback:0", "fallback:tools:0", "fallback:0", "fallback:1", null,
            "fallback:tools:2"), expected)
    }

    @Test fun `fold identity indexing reads a long process once`() {
        var reads = 0
        val source = object : AbstractList<Part>() {
            override val size = 10_000
            override fun get(index: Int): Part {
                reads++
                return Part.Thinking("think", 0, 0, "run")
            }
        }
        val slots = processFoldSlots(source, "run")
        assertEquals(10_000, reads)
        assertEquals("run:9999", slots.last())
    }

    private val think = Part.Thinking("already read", 10, 20, "run")
    private val call = ToolLine("run-shell", "{}", false, true, 0)
    private val parts = listOf(think, Part.Tools(listOf(call)), Part.Text("answer"))

    @Test fun `history only groups consecutive successes from the same run`() {
        val ok = call.copy(done = true)
        val step = listOf(think, Part.Tools(listOf(ok, ok)))
        val long = List(200) { step }.flatten() + think
        assertEquals(400, earlierStepsEnd(long, 0, long.size))
        assertEquals(398, earlierStepsEnd(long, 0, long.lastIndex))
        for (boundary in listOf(
            Part.Tools(listOf(call)), Part.Tools(listOf(call.copy(preparing = true))),
            Part.Tools(listOf(ok, ok.copy(ok = false))), Part.Tools(listOf(ok.copy(name = "skill_read"))),
            Part.Trace("retry"), Part.Text("progress"),
            Part.Steer(StoredMessage("input", "user", "stop")),
            Part.Compress(ContextCheckpoint("c", 0, "from", "to", "summary", 3, 30)),
        )) {
            val source = step + think + boundary + step + think
            assertEquals(2, earlierStepsEnd(source, 0, source.size))
            assertEquals(6, earlierStepsEnd(source, 4, source.size))
        }
        assertEquals(0, earlierStepsEnd(step + think.copy(runId = "another"), 0, 3))
    }

    @Test fun `only a streaming tail with unchanged ordinals can reuse the layout`() {
        val cache = ProcessLayoutCache("run")
        val tools = Part.Tools(listOf(call.copy(done = true)))
        val prefix = listOf(think, tools)
        val layout = cache.layout(prefix + think)
        assertEquals(2, layout.thoughtCount)
        assertEquals(1, layout.callCount)
        assertSame(layout, cache.layout(prefix + think.copy(text = "more")))
        assertNotSame(layout, cache.layout(prefix + think.copy(runId = "different")))
        val blank = cache.layout(prefix + Part.Text(" "))
        val answer = cache.layout(prefix + Part.Text("a"))
        assertNotSame(blank, answer)
        assertEquals(2, answer.tailStart)
        assertEquals("run:text:0", answer.textSlots.last())
        assertSame(answer, cache.layout(prefix + Part.Text("ab")))
        val replaced = cache.layout(listOf(think, Part.Tools(listOf(call, call)), Part.Text("ab")))
        assertNotSame(answer, replaced)
        assertEquals(2, replaced.callCount)
        assertNotSame(replaced, cache.layout(parts.dropLast(1)))
    }

    @Test fun `closing previous steps overrides an open detail at handover`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        val source = listOf(think, Part.Tools(listOf(call.copy(done = true))), think, Part.Text("answer"))
        state.set("run:tools:0", true)
        assertTrue(state.summaryExpanded(source, "run", streaming = false))
        state.set("run:0:steps", false)
        assertFalse(state.summaryExpanded(source, "run", streaming = false))
        state.set("run:0:steps", true)
        assertTrue(state.summaryExpanded(source, "run", streaming = false))
    }

    @Test fun `untouched completed process can close while live process starts open`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        assertTrue(state.summaryExpanded(parts, "run", streaming = true))
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `visible live process completes during press drag or fling without collapsing until idle`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        var pressed = true
        var scrolling = false
        state.holdCompletion = { run -> run == "run" && (pressed || scrolling) }
        state.protectRun("run")
        assertTrue(state.summaryExpanded(parts, "run", streaming = true))

        // The task really finished. Only its default presentation stays live-sized.
        fun assertHeld() {
            val held = state.completionDeferred("run")
            val expanded = state.summaryExpanded(parts, "run", streaming = false)
            assertTrue(held)
            assertTrue(expanded)
            state.settleSummary("run", expanded, held)
            assertNull(state.stored(summarySlot("run")))
        }
        assertHeld() // The finger is down but has not moved yet.
        scrolling = true
        assertHeld() // Dragging still owns the viewport.
        pressed = false
        assertHeld() // The finger lifted, but the fling has not stopped.

        scrolling = false
        val settled = state.summaryExpanded(parts, "run", streaming = false)
        assertFalse(settled)
        state.settleSummary("run", settled, state.completionDeferred("run"))
        assertEquals(false, state.stored(summarySlot("run")))
        // A later touch must never reopen a run whose hand-over already completed.
        pressed = true
        assertFalse(state.completionDeferred("run"))
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `completion hold preserves explicit choices and never postpones historical runs`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        var visibleRun = "run"
        state.holdCompletion = { it == visibleRun }
        state.protectRun("run")
        state.set(summarySlot("run"), false)
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
        state.set(summarySlot("run"), true)
        assertTrue(state.summaryExpanded(parts, "run", streaming = false))
        assertFalse(state.summaryExpanded(parts, "old-run", streaming = false))

        // While scrolling older content the newly completed row is offscreen.
        visibleRun = "old-run"
        assertFalse(state.completionDeferred("run"))
        assertFalse(state.completionDeferred("old-run"))
    }

    @Test fun `manually opened thinking keeps completed process open until explicitly reclosed`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        val slot = thinkSlot(parts, 0, "run")
        state.set(slot, true)
        assertTrue(state.summaryExpanded(parts, "run", streaming = false))
        state.set(slot, false)
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
        state.set(slot, true)
        assertTrue(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `opened tool detail preserves visible process but a closed tool parent wins`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        val slot = processFoldSlot(parts, 1, "run")!!
        state.set("$slot:call:0", true)
        assertTrue(state.hasOpenFold(parts, "run"))
        state.set(slot, false)
        assertFalse(state.hasOpenFold(parts, "run"))
        state.set(slot, true)
        assertTrue(state.hasOpenFold(parts, "run"))
    }

    @Test fun `explicit summary close overrides both open descendants and reading latch`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        state.set(thinkSlot(parts, 0, "run"), true)
        state.set(summarySlot("run"), false)
        assertFalse(state.summaryExpanded(parts, "run", streaming = true))
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
        state.set(summarySlot("run"), true)
        assertTrue(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `reading does not count as manually opening a fold`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        assertTrue(state.summaryExpanded(parts, "run", streaming = true))
        assertNull(state.stored(thinkSlot(parts, 0, "run")))
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `legacy reading latch cannot prevent automatic completion collapse`() {
        val state = ReasoningExpansion("chat", mutableMapOf())
        state.set("run:reading", true)
        assertFalse(state.summaryExpanded(parts, "run", streaming = false))
    }

    @Test fun `different conversations and runs never share manual choices`() {
        val entries = mutableMapOf<String, Boolean>()
        val first = ReasoningExpansion("first", entries)
        val second = ReasoningExpansion("second", entries)
        first.set(summarySlot("run"), true)
        assertNull(second.stored(summarySlot("run")))
        assertNull(first.stored(summarySlot("other")))
    }

    @Test fun `tool identity stays the same when result arrives and distinguishes later bundles`() {
        val later = parts + Part.Tools(listOf(call))
        val completed = later.map { part ->
            if (part is Part.Tools) Part.Tools(part.calls.map { it.copy(done = true, elapsedMs = 30) }) else part
        }
        assertEquals(processFoldSlot(later, 1, "run"), processFoldSlot(completed, 1, "run"))
        assertEquals(processFoldSlot(later, 3, "run"), processFoldSlot(completed, 3, "run"))
        assertNotEquals(processFoldSlot(later, 1, "run"), processFoldSlot(later, 3, "run"))
    }

    @Test fun `final prose and all following parts remain in source order outside process`() {
        val source = parts + Part.Tools(listOf(call)) + Part.Trace("retry")
        val tail = processTailStart(source)
        assertEquals(2, tail)
        assertEquals(source, source.take(tail) + source.drop(tail))
        assertEquals(listOf(parts.last(), source[3], source[4]), source.drop(tail))
        assertEquals(1, processTailStart(listOf(think)))
        assertEquals(0, processTailStart(emptyList()))
    }

    @Test fun `new prose moves the previous tail into prefix without losing or reordering its parts`() {
        val previous = parts + Part.Tools(listOf(call)) + Part.Trace("retry")
        val finalProse = Part.Text("new answer after the tool")
        val next = previous + finalProse
        val boundary = processTailStart(next)
        assertEquals(previous, next.take(boundary))
        assertEquals(listOf(finalProse), next.drop(boundary))
        assertEquals(previous.drop(processTailStart(previous)), next.take(boundary).drop(processTailStart(previous)))
    }
}

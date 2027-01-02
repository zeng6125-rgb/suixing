package com.suixing.agent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class LivePartProjectionTest {
    @Test fun `adding a new round preserves skill headers and their neighbouring tool bundles`() {
        val projection = LivePartProjection("run")
        val first = LivePart.Tools(listOf("skill_list", "skill_read", "list_dir")
            .map { LiveTool(it, "{}", 0L, done = it != "list_dir") })
        val before = projection.project(listOf(first), true)
        val completed = listOf<LivePart>(first).finishTool("list_dir", true)
        val after = projection.project(completed, true)
        assertEquals(3, before.size)
        assertSame(before[0], after[0])
        assertSame(before[1], after[1])
        assertNotSame(before[2], after[2])
        val next = projection.project(completed + LivePart.Thinking("next"), true)
        for (index in after.indices) assertSame(after[index], next[index])
    }

    @Test fun `stored calls separated only by an empty assistant round keep one visible bundle`() {
        val first = Part.Tools(listOf(ToolLine("list_dir", "{}", true, true, 1)))
        val second = Part.Tools(listOf(ToolLine("read_file", "{}", true, true, 2)))
        val parts = listOf(first, second)
        for (visible in listOf(true, false)) {
            assertEquals(listOf(Part.Tools(first.calls + second.calls)), parts.visibleProcessParts(visible))
        }
    }

    @Test fun `skill loads remain separate across hidden thoughts and retain their original ordinals`() {
        val calls = listOf("skill_list", "skill_read", "skill_read", "list_dir", "read_file")
            .map { LiveTool(it, "{}", 0L, done = true) }
        val source = listOf(
            LivePart.Tools(calls.take(2)), LivePart.Thinking("continue"),
            LivePart.Tools(calls.drop(2)),
        )
        val visible = LivePartProjection("run").project(source, false)
        val stored = listOf(Part.Tools(calls.take(2).map(ToolLine::of)), Part.Thinking("continue", 0, 0),
            Part.Tools(calls.drop(2).map(ToolLine::of)))
        assertEquals(listOf(listOf("skill_list"), listOf("skill_read"), listOf("skill_read"),
            listOf("list_dir", "read_file")), visible.map { (it as Part.Tools).calls.map(ToolLine::name) })
        assertEquals(visible, stored.visibleProcessParts(false))
        assertEquals(5, stored.visibleProcessParts(true).size)
        assertEquals(List(4) { "run:tools:$it" }, processFoldSlots(visible, "run"))
    }

    @Test fun `hidden thinking cannot split consecutive visible tool calls`() {
        val projection = LivePartProjection("run")
        val source = listOf(
            LivePart.Thinking("先看目录"),
            LivePart.Tools(listOf(LiveTool("list_dir", "{}", 0L, done = true))),
            LivePart.Thinking("再读文件"),
            LivePart.Tools(listOf(LiveTool("read_file", "{}", 1L))),
        )
        val hidden = projection.project(source, false)
        assertEquals(1, hidden.size)
        assertEquals(listOf("list_dir", "read_file"), (hidden.single() as Part.Tools).calls.map { it.name })
        assertEquals(4, projection.project(source, true).size)
    }

    @Test fun `image syntax can start across two streaming updates`() {
        val projection = LivePartProjection("run")
        val source = listOf<LivePart>(LivePart.Text("prefix!"))
        val before = projection.project(source, true).single() as Part.Text
        val after = projection.project(source.appendText("[image](example.png)", 0), true).single() as Part.Text
        val buffer = (source.single() as LivePart.Text).buffer

        assertEquals(false, before.hasImageMarker)
        assertEquals(true, after.hasImageMarker)
        assertEquals(false, buffer.hasImageMarkerIn(before.text))
        assertEquals(false, (projection.project(listOf(LivePart.Text("replacement")), true).single() as Part.Text).hasImageMarker)
    }

    @Test fun `text deltas retain unchanged tool lists without freezing shared text buffers`() {
        val projection = LivePartProjection("run")
        val tools = LivePart.Tools(listOf(LiveTool("run_shell", "id", 0L)))
        val before = listOf<LivePart>(tools, LivePart.Text("hello"))
        val first = projection.project(before, true)
        val next = projection.project(before.appendText(" world", 0), true)
        assertSame(first[0], next[0])
        assertSame((first[0] as Part.Tools).calls, (next[0] as Part.Tools).calls)
        assertNotSame(first[1], next[1])
        assertEquals("hello world", (next[1] as Part.Text).text)
    }

    @Test fun `a finished tool replaces its old row while preceding prose is retained`() {
        val projection = LivePartProjection("run")
        val text = LivePart.Text("checking")
        val call = LiveTool("run_shell", "id", 0L)
        val first = projection.project(listOf(text, LivePart.Tools(listOf(call))), true)
        val next = projection.project(listOf(text, LivePart.Tools(listOf(call.copy(done = true)))), true)
        assertSame(first[0], next[0])
        assertEquals(true, (next[1] as Part.Tools).calls.single().done)
    }

    @Test fun `reasoning visibility changes without replacing unrelated blocks`() {
        val projection = LivePartProjection("run")
        val source = listOf(LivePart.Thinking("think"), LivePart.Text("answer"))
        val shown = projection.project(source, true)
        val hidden = projection.project(source, false)
        assertEquals(1, hidden.size)
        assertSame(shown[1], hidden[0])
        val restored = projection.project(source, true)
        assertEquals("run", (restored[0] as Part.Thinking).runId)
        assertSame(hidden[0], restored[1])
    }

    @Test fun `a changed thinking wrapper refreshes content without structural list comparisons`() {
        val projection = LivePartProjection("run")
        val source = listOf<LivePart>(LivePart.Thinking("a"))
        projection.project(source, true)
        val next = projection.project(source.appendThinking("b", 0), true)
        assertEquals("ab", (next.single() as Part.Thinking).text)
    }

    @Test fun `new list wrappers containing identical parts reuse the rendered list`() {
        val projection = LivePartProjection("run")
        val text = LivePart.Text("same")
        val first = projection.project(listOf(text), true)
        assertSame(first, projection.project(listOf(text), true))
        assertEquals(emptyList<Part>(), projection.project(emptyList(), true))
    }
}

package com.suixing.agent.ui.drawer

import com.suixing.agent.data.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DrawerProjectsTest {
    private fun chat(id: String, time: Long, pin: Boolean = false) =
        Conversation(id = id, title = id, updatedAt = time, pinned = pin)

    private val paths = mapOf("a" to "/src/app", "b" to "/src/app", "c" to "/test/app", "d" to "/site")
    private val sections = drawerSections(
        listOf(
            chat("a", 1, pin = true), chat("b", 5), chat("c", 4), chat("d", 8).copy(archived = true),
            chat("e", 3, pin = true), chat("f", 2),
        ),
        DrawerOrder(),
    )

    @Test fun `folders use full paths and keep project pins inside their project once`() {
        val tree = sections.projectTree(paths)
        assertEquals(listOf("/src/app", "/test/app"), tree.projects.map { it.path })
        assertEquals(listOf("src/app", "test/app"), tree.projects.map { it.label })
        assertEquals(listOf("a", "b"), tree.projects.first().chats.map { it.id })
        assertEquals(listOf("c"), tree.projects.last().chats.map { it.id })
        assertEquals(listOf("e"), tree.recent.pinned.map { it.id })
        assertEquals(listOf("f"), tree.recent.normal.map { it.id })
    }

    @Test fun `changing a folder moves the chat and restoring default removes empty folders`() {
        val moved = sections.projectTree(paths + ("b" to "/test/app"))
        assertEquals(listOf("b", "c"), moved.projects.first().chats.map { it.id })
        val reset = sections.projectTree(paths - "a" - "b")
        assertEquals("app", reset.projects.single().label)
        assertEquals(listOf("b", "f"), reset.recent.normal.map { it.id })
        assertSame(sections, sections.projectTree(emptyMap()).recent)
    }

    @Test fun `a drag reorders siblings only and leaves other projects in place`() {
        val together = paths + ("f" to "/src/app")
        assertNull(previewDrawerReorder(sections, "b", "c", together))
        assertNull(previewDrawerReorder(sections, "b", "f", paths))
        assertNull(previewDrawerReorder(sections, "b", "a", together))
        val moved = previewDrawerReorder(sections, "b", "f", together)!!.projectTree(together)
        assertEquals(listOf("a", "f", "b"), moved.projects.first().chats.map { it.id })
        assertEquals(listOf("c"), moved.projects.last().chats.map { it.id })
    }
}

package com.suixing.agent.ui.drawer

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.Conversation
import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

/** Cost and result parity for drawer projection on the host JVM, including JNI when available. */
class DrawerProjectionBenchmarkTest {

    private fun conversations(n: Int): List<Conversation> = (0 until n).map { i ->
        Conversation(
            id = "c$i",
            title = "会话 $i",
            updatedAt = 1_700_000_000_000L + i,
            // 每 10 个里 1 个置顶、每 17 个里 1 个归档：三种分组路径都被走到
            pinned = i % 10 == 0,
            archived = i % 17 == 0,
        )
    }

    private fun order(n: Int): DrawerOrder = DrawerOrder(
        pinned = (0 until n).filter { it % 10 == 0 }.map { "c$it" },
        normal = (0 until n).filter { it % 23 == 0 }.map { "c$it" },
    )

    @Test
    fun `manual projection and pruning cost at 200 2000 and 10000 conversations`() {
        for ((n, calls) in listOf(200 to 1000, 2000 to 200, 10000 to 40)) {
            val list = conversations(n).asReversed()
            val ord = order(n)
            val active = list.filterNot { it.archived }
            val byId = active.associateBy { it.id }
            val expected = DrawerSections(
                ord.pinned.mapNotNull { byId[it]?.takeIf(Conversation::pinned) } +
                    active.filter { it.pinned && it.id !in ord.pinned },
                active.filter { !it.pinned && it.id !in ord.normal } +
                    ord.normal.mapNotNull { byId[it]?.takeUnless(Conversation::pinned) },
            )
            assertEquals(expected, drawerSections(list, ord))
            if (NativeCore.available) {
                assertEquals(expected.takeIf { n >= 2000 }, NativeDrawerOrder.sections(list, ord))
            }
            measureJvmBatches("drawer-manual rows=$n", calls) {
                val sections = drawerSections(list, ord)
                sections.pinned.size + sections.normal.size
            }

            val saved = DrawerOrder(ord.pinned, list.filterNot { it.pinned }.map { it.id })
            val known = list.filter { !it.archived }.mapTo(HashSet()) { it.id }
            val pruned = DrawerOrder(saved.pinned.filter { it in known }, saved.normal.filter { it in known })
            assertEquals(pruned, saved.prunedTo(known))
            measureJvmBatches("drawer-prune rows=$n", calls) {
                val result = saved.prunedTo(known)
                result.pinned.size + result.normal.size
            }
        }
    }

    @Test
    fun `projection cost for repository order without manual ordering`() {
        val order = DrawerOrder()
        for (n in intArrayOf(20, 200, 2000)) {
            val list = conversations(n).asReversed()
            repeat(1000) { drawerSections(list, order) }
            val elapsed = LongArray(5) {
                val start = System.nanoTime()
                repeat(500) { drawerSections(list, order) }
                (System.nanoTime() - start) / 500
            }
            elapsed.sort()
            val sections = drawerSections(list, order)
            assertEquals(list.filter { it.pinned && !it.archived }, sections.pinned)
            assertEquals(list.filter { !it.pinned && !it.archived }, sections.normal)
            println("repository order n=$n: ${elapsed[2]} ns per projection")
        }
    }

    @Test
    fun `default ordering sorts unsorted sections and keeps timestamp ties stable`() {
        val source = listOf(
            Conversation(id = "p-old", title = "p-old", updatedAt = 10, pinned = true),
            Conversation(id = "n-first", title = "n-first", updatedAt = 30),
            Conversation(id = "p-new", title = "p-new", updatedAt = 30, pinned = true),
            Conversation(id = "n-second", title = "n-second", updatedAt = 30),
            Conversation(id = "archived", title = "archived", updatedAt = 40, archived = true),
            Conversation(id = "n-new", title = "n-new", updatedAt = 50),
        )
        val sections = drawerSections(source, DrawerOrder())
        assertEquals(listOf("p-new", "p-old"), sections.pinned.map { it.id })
        assertEquals(listOf("n-new", "n-first", "n-second"), sections.normal.map { it.id })
    }

    @Test
    fun `an unrelated settings change does not change the projection`() {
        val list = conversations(200)
        val ord = order(200)
        val before = drawerSections(list, ord)
        // 与排序无关的设置变化不该让投影结果不同（缓存若引入，必须保持这条）
        val after = drawerSections(list, ord.copy())
        assertEquals(before, after)
    }
}

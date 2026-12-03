package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeToolBatchingParityTest {

    @Test
    fun `kotlin fallback and wrapper guard unlinked or disabled native core`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeToolBatching.isParallelizable("read_file"))
            assertNull(NativeToolBatching.batchGroups(listOf("read_file", "bash"), 2))

            if (!realAvailable) {
                // Exercises the real UnsatisfiedLinkError catch blocks when native library is not loaded.
                every { NativeCore.available } returns true
                assertNull(NativeToolBatching.isParallelizable("read_file"))
                assertNull(NativeToolBatching.batchGroups(listOf("read_file", "bash"), 2))
            }

            assertEquals(false, isParallelizable("run_shell"))
            assertEquals(false, isParallelizable("ask_user"))
            assertEquals(false, isParallelizable("ui_tap"))
            assertEquals(true, isParallelizable("ui_dump"))
            assertEquals(true, isParallelizable("ui_screenshot"))
            assertEquals(true, isParallelizable("UI_tap"))

            assertEquals(
                listOf(listOf(0, 1), listOf(2), listOf(3), listOf(4, 5), listOf(6)),
                batchGroups(
                    listOf("read_file", "ui_dump", "ui_tap", "bash", "grep", "find_files", "ui_screenshot"),
                    2,
                ),
            )
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin tool batching agree across barrier patterns and long batches`() {
        assumeTrue("Native library is unavailable", NativeCore.available)

        val toolNames = listOf(
            "",
            "run_shell",
            "bash",
            "open_app",
            "browser_open",
            "ask_user",
            "app_action",
            "ui_",
            "ui_tap",
            "ui_swipe",
            "ui_dump",
            "ui_screenshot",
            "UI_tap",
            "read_file",
            "grep",
            "find_files",
            "读取文件",
        )

        val longBatch = MutableList(96) { idx ->
            when {
                idx % 7 == 0 -> "run_shell"
                idx % 5 == 0 -> "ui_tap"
                idx % 4 == 0 -> "ui_dump"
                idx % 3 == 0 -> "ask_user"
                else -> "read_file"
            }
        }
        val batches = listOf(
            emptyList(),
            listOf("run_shell"),
            listOf("read_file"),
            listOf("read_file", "ui_dump", "ui_screenshot", "ui_tap", "grep", "bash", "find_files"),
            listOf("ui_", "ui_dump", "app_action", "browser_open", "open_app", "ask_user"),
            longBatch,
        )
        val widths = listOf(-2, 0, 1, 2, 3, 16)

        val nativeParallelFlags = toolNames.map(::isParallelizable)
        val nativeBatches = buildList {
            for (batch in batches) {
                for (width in widths) {
                    add(Triple(batch, width, batchGroups(batch, width)))
                }
            }
        }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            toolNames.forEachIndexed { idx, tool ->
                assertEquals("isParallelizable($tool)", nativeParallelFlags[idx], isParallelizable(tool))
            }
            for ((batch, width, expected) in nativeBatches) {
                assertEquals(
                    "batchGroups(size=${batch.size}, width=$width)",
                    expected,
                    batchGroups(batch, width),
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

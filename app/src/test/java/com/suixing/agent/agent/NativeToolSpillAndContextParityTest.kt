package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.MemoryEntry
import com.suixing.agent.data.NativeMemoryPrompt
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NativeToolSpillAndContextParityTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `kotlin fallback and unlinked guard preserve spill prune and injected context`() {
        val realAvailable = NativeCore.available
        val spillDir = File(folder.root, "spills").apply { mkdirs() }
        repeat(6) { idx ->
            File(spillDir, "f-$idx.txt").apply { writeText("x"); setLastModified(1_000L + idx * 10L) }
        }
        val memory = linkedMapOf(
            "z" to MemoryEntry("v1"),
            "a" to MemoryEntry("v2"),
        )

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeToolSpill.sanitizeToolFilename("read_file"))
            assertNull(NativeToolSpill.planPruneDeleteIndices(longArrayOf(1L, 2L, 3L), 1))
            assertNull(NativeMemoryPrompt.injectedUserContext("hi", memory.entries, true, true))

            val spilled = spillToolOutput(spillDir, "   ", "a".repeat(200), maxKept = 10)!!
            assertTrue(File(spilled.path).name.startsWith("tool-"))
            pruneOldSpills(spillDir, keep = 2)
            assertEquals(2, spillDir.listFiles()!!.size)

            val ctx = injectedUserContext("  \u00a0\u3000About\u00a0  ", memory, injectProfile = true, injectMemory = true)
            assertEquals("\n\n## 关于用户（画像）\nAbout\n\n## 你记得的事\n- a: v2\n- z: v1", ctx)
            assertEquals("", injectedUserContext("\u00a0", memory, true, false))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertNull(NativeToolSpill.sanitizeToolFilename("read_file"))
                assertNull(NativeToolSpill.planPruneDeleteIndices(longArrayOf(1L, 2L, 3L), 1))
                assertNull(NativeMemoryPrompt.injectedUserContext("hi", memory.entries, true, true))
                assertEquals(ctx, injectedUserContext("  \u00a0\u3000About\u00a0  ", memory, true, true))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin spill and injected user context match across edge cases`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val memory = (45 downTo 1).associate { "k_%02d".format(it) to MemoryEntry("x".repeat(420)) }
        val profile = "  \u3000USER_INFO\u00a0 "
        val timestamps = longArrayOf(10L, 50L, 20L, 50L, 30L)
        val toolNames = listOf("", " \u3000\t", "bash", "a/b:c*d?" + "x".repeat(50))

        val nativeCtxAll = injectedUserContext(profile, memory, injectProfile = true, injectMemory = true)
        val nativeCtxProf = injectedUserContext(profile, memory, injectProfile = true, injectMemory = false)
        val nativeCtxMem = injectedUserContext(profile, memory, injectProfile = false, injectMemory = true)
        val nativeSanitized = toolNames.map {
            NativeToolSpill.sanitizeToolFilename(it)
        }
        val nativeDropSingle = NativeToolSpill.planPruneDeleteIndices(longArrayOf(100L, 100L), 1)?.toList()
        val nativeDropMulti = NativeToolSpill.planPruneDeleteIndices(timestamps, 2)?.toList()

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(injectedUserContext(profile, memory, true, true), nativeCtxAll)
            assertEquals(injectedUserContext(profile, memory, true, false), nativeCtxProf)
            assertEquals(injectedUserContext(profile, memory, false, true), nativeCtxMem)
            assertEquals(listOf("tool", "tool", "bash", "a_b_c_d_" + "x".repeat(32)), nativeSanitized)
            assertEquals(listOf(1), nativeDropSingle)
            assertEquals(listOf(4, 2, 0), nativeDropMulti)
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

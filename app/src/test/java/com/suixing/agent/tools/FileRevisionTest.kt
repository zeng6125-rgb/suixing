package com.suixing.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** issue #44 第八项：文件乐观锁的 revision 语义。 */
class FileRevisionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `same content gives the same revision`() {
        assertEquals(revisionOf("hello"), revisionOf("hello"))
    }

    @Test
    fun `changed content gives a different revision`() {
        assertNotEquals(revisionOf("hello"), revisionOf("hello "))
        assertNotEquals(revisionOf("a"), revisionOf("b"))
    }

    @Test
    fun `revision is not based on mtime`() {
        // 同长度不同内容也必须区分：只按长度判等会漏掉"改了一个字"的情况。
        assertNotEquals(revisionOf("abc"), revisionOf("abd"))
    }

    @Test
    fun `firstLineAndLogicalLineCount matches String lines across line endings`() {
        val samples = listOf(
            "",
            "single",
            "alpha\n",
            "alpha\nbeta\ngamma",
            "alpha\r\nbeta\r\n",
            "\r\n",
            "\r\r",
            "first\rsecond\nthird\r\nfourth",
        )
        for (sample in samples) {
            val expected = sample.lines()
            assertEquals(expected.first() to expected.size, firstLineAndLogicalLineCount(sample))
        }
    }

    @Test
    fun `sweepStaleParts removes expired part files up to max depth and keeps fresh or deeper ones`() {
        val root = tmp.newFolder("workspace")
        val now = 1_700_000_000_000L
        val staleTime = now - 25L * 60 * 60 * 1000
        val freshTime = now - 1_000L

        val staleShallow = File(root, "a/b/old.apk.part").apply {
            parentFile?.mkdirs(); writeText("x"); setLastModified(staleTime)
        }
        val freshShallow = File(root, "a/b/new.apk.part").apply {
            parentFile?.mkdirs(); writeText("x"); setLastModified(freshTime)
        }
        val nonPart = File(root, "a/b/keep.apk").apply {
            parentFile?.mkdirs(); writeText("x"); setLastModified(staleTime)
        }
        val staleDepth6 = File(root, "d1/d2/d3/d4/d5/limit.part").apply {
            parentFile?.mkdirs(); writeText("x"); setLastModified(staleTime)
        }
        val staleDepth7 = File(root, "d1/d2/d3/d4/d5/d6/too_deep.part").apply {
            parentFile?.mkdirs(); writeText("x"); setLastModified(staleTime)
        }

        sweepStaleParts(root, now = now)

        assertFalse(staleShallow.exists())
        assertFalse(staleDepth6.exists())
        assertTrue(freshShallow.exists())
        assertTrue(nonPart.exists())
        assertTrue(staleDepth7.exists())
    }
}

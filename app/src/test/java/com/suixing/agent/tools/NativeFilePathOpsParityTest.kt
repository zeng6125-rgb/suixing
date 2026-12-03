package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeFilePathOpsParityTest {
    @Test
    fun kotlinFallbacksMatchObservedLiteralsParentGuardRevisionAndPackageRules() {
        val cmd = """cp "/sdcard/my doc.txt" '/data/local/tmp/a b'; ls /proc/self /sys/a /dev/null /tmp/${'$'}VAR /tmp/*.txt /tmp/ok.log"""
        assertEquals(
            listOf("/sdcard/my doc.txt", "/data/local/tmp/a b", "/tmp/ok.log"),
            extractObservedLiteralsKotlin(cmd),
        )
        assertTrue(hasNoParentSegmentKotlin("a/..hidden/b..c"))
        assertFalse(hasNoParentSegmentKotlin("a/../b"))
        assertFalse(hasNoParentSegmentKotlin("a\\..\\b"))
        assertEquals("5-5e918d2", revisionOfKotlin("hello"))
        assertTrue(isValidPackageNameKotlin("com.suixing.agent_1"))
        assertFalse(isValidPackageNameKotlin("com.bad-name"))
    }

    @Test
    fun nativeFilePathOpsMatchKotlinAcrossEdgeAndSurrogateCases() {
        assumeTrue(NativeCore.available)
        val commands = listOf(
            "",
            """cp "/sdcard/my doc.txt" '/data/local/tmp/a b'; ls /proc/self /sys/a /dev/null /tmp/${'$'}VAR /tmp/*.txt /tmp/ok.log""",
            "echo \"unclosed /tmp/skip /tmp/still-skip",
            "/a /b /c /d /e /f /g /h /i /j",
            "/t/\uD800 /\uD83D\uDE00",
        )
        for (cmd in commands) {
            assertEquals(extractObservedLiteralsKotlin(cmd), NativeFilePathOps.extractObservedLiterals(cmd))
        }

        val paths = listOf("", ".", "..", "a/..", "../a", "a/../b", "a\\..\\b", "..hidden/a..b", "a/\uD83D\uDE00/b")
        for (p in paths) {
            assertEquals(hasNoParentSegmentKotlin(p), NativeFilePathOps.hasNoParentSegment(p))
        }

        val texts = listOf("", "hello", "line1\r\nline2", "中文\uD83D\uDE00", "lone\uD800surrogate")
        for (t in texts) {
            assertEquals(revisionOfKotlin(t), NativeFilePathOps.revisionOf(t))
        }

        val pkgs = listOf("", "com.suixing.agent", "a_1.B2", "com.bad-pkg", "com.bad;id", "com.\uD83D\uDE00")
        for (pkg in pkgs) {
            assertEquals(isValidPackageNameKotlin(pkg), NativeFilePathOps.isValidPackageName(pkg))
        }
    }
}

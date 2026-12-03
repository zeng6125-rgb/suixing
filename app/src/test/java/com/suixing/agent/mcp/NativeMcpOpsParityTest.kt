package com.suixing.agent.mcp

import com.suixing.agent.core.NativeCore
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeMcpOpsParityTest {
    @Test
    fun kotlinFallbackPreservesQuotesEscapesKvDedupAndToolNameCap() {
        assertEquals(
            listOf("python", "/sdcard/my server.py", "a\"b", "c\\d", "trail"),
            McpProtocol.splitCommandKotlin("python \"/sdcard/my server.py\" \"a\\\"b\" 'c\\d' \"\" '' trail\\"),
        )
        assertEquals(
            listOf("a\uD800", "\uD83D\uDE00"),
            McpProtocol.splitCommandKotlin("  a\uD800\u3000\uD83D\uDE00 "),
        )
        val env = McpProtocol.parseEnvKotlin("# comment\r\nTOKEN=1\nPATH=/bin:/usr/bin\rTOKEN=2\n=bare")
        assertEquals(listOf("TOKEN", "PATH", ""), env.keys.toList())
        assertEquals(mapOf("TOKEN" to "2", "PATH" to "/bin:/usr/bin", "" to "bare"), env)

        val headers = McpProtocol.parseHeadersKotlin("  # h: 1\nAuthorization: Bearer a:b\r\nX-Id : 42\nno-colon")
        assertEquals(mapOf("Authorization" to "Bearer a:b", "X-Id" to "42"), headers)

        assertEquals("mcp__a__b__t", mcpToolNameKotlin("a\uD83D\uDE00b", "t"))
        assertEquals(64, mcpToolNameKotlin("s".repeat(200), "t".repeat(200)).length)
    }

    @Test
    fun nativeMcpOpsMatchKotlinAcrossAllCases() {
        assumeTrue(NativeCore.available)
        val commands = listOf(
            "",
            "   \t\u00a0\u3000 ",
            """python "/sdcard/my server.py" --flag""",
            """su -c 'node \x /data/local/tmp/s.js'""",
            """a\ b "c\"d" "" '' trail\""",
            "a\uD800 \uD83D\uDE00",
        )
        for (cmd in commands) {
            assertEquals(McpProtocol.splitCommandKotlin(cmd), NativeMcpOps.splitCommand(cmd))
        }

        val kvCases = listOf(
            "",
            "# comment\r\nTOKEN = abc\r\nPATH=/usr/bin:/bin\rTOKEN=xyz\n=bare\nno-delim",
            "Authorization: Bearer a:b\nX-Trace: 1\u3000\n# skip: me\nAuthorization: Bearer c:d",
        )
        for (raw in kvCases) {
            val envNative = NativeMcpOps.parseKvLines(raw, '=')!!
            val envKotlin = McpProtocol.parseEnvKotlin(raw)
            assertEquals(envKotlin, envNative)
            assertEquals(envKotlin.keys.toList(), envNative.keys.toList())

            val hdrNative = NativeMcpOps.parseKvLines(raw, ':')!!
            val hdrKotlin = McpProtocol.parseHeadersKotlin(raw)
            assertEquals(hdrKotlin, hdrNative)
            assertEquals(hdrKotlin.keys.toList(), hdrNative.keys.toList())
        }

        val toolPairs = listOf(
            "github" to "create_issue",
            "" to "",
            "my server" to "run",
            "a\uD83D\uDE00b" to "tool/name",
            "s".repeat(200) to "t".repeat(200),
            ("server" + "a".repeat(60)) to "tool",
            ("server" + "b".repeat(60)) to "tool",
        )
        for ((srv, tool) in toolPairs) {
            assertEquals(mcpToolNameKotlin(srv, tool), NativeMcpOps.toolName(srv, tool))
        }
    }
}

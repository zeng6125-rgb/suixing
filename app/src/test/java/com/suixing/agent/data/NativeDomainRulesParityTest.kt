package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import com.suixing.agent.llm.isPrivateEndpointHost
import com.suixing.agent.llm.isSensitiveHeaderName
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeDomainRulesParityTest {

    @Test
    fun `native and kotlin release relation and transcript redaction agree including errors`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val versionPairs = listOf(
            "0.8.99" to "v0.8.545",
            "0.8.545" to "v0.8.532",
            " 0.8.545 " to "V0.8.545.0-rc1+99",
            "1.0" to "1.0.0.0",
            "" to "1.0.0",
            "1" to "1.0.0",
            "0.8.545" to "0..1",
            "0.8.545" to "0.8.-1",
            "0.8.545" to "999999999999.0.0",
            "0.8.545" to "1.2.3.4.5",
        )
        val nativeVersions = versionPairs.map { (cur, pub) ->
            runCatching { releaseRelation(cur, pub) }
        }
        val redactionSamples = listOf(
            Triple("ui_type", "/ui_type secret", """{"text":"secret"}"""),
            Triple("ui_type_into", "/ui_type_into\tpwd", """{"text":"pwd"}"""),
            Triple("clipboard_write", "/clipboard_write", """{"text":"k"}"""),
            Triple("clipboard_read", "/clipboard_read", "{}"),
            Triple("read_file", "/read_file /a.txt", """{"path":"/a.txt"}"""),
            Triple("run_shell", "echo hi", "{}"),
        )
        val nativeArgs = redactionSamples.map { (t, _, a) -> TranscriptRedaction.argumentsForTranscript(t, a) }
        val nativeCmds = redactionSamples.map { (t, txt, a) -> TranscriptRedaction.commandForTranscript(txt, t, a) }
        val nativeOuts = redactionSamples.map { (t, _, _) -> TranscriptRedaction.outputForTranscript(t, "raw-out") }
        val nativeFlags = redactionSamples.map { (t, _, _) -> TranscriptRedaction.isRedacted(t) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            versionPairs.forEachIndexed { idx, (cur, pub) ->
                val actual = runCatching { releaseRelation(cur, pub) }
                val expected = nativeVersions[idx]
                assertEquals(expected.isSuccess, actual.isSuccess)
                if (expected.isSuccess) {
                    assertEquals(expected.getOrNull(), actual.getOrNull())
                } else {
                    val ee = expected.exceptionOrNull()!!
                    val ae = actual.exceptionOrNull()!!
                    assertEquals(ee::class.java, ae::class.java)
                    assertEquals(ee.message, ae.message)
                }
            }
            redactionSamples.forEachIndexed { idx, (t, txt, a) ->
                assertEquals(nativeArgs[idx], TranscriptRedaction.argumentsForTranscript(t, a))
                assertEquals(nativeCmds[idx], TranscriptRedaction.commandForTranscript(txt, t, a))
                assertEquals(nativeOuts[idx], TranscriptRedaction.outputForTranscript(t, "raw-out"))
                assertEquals(nativeFlags[idx], TranscriptRedaction.isRedacted(t))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `kotlin fallback preserves version error types and redaction placeholder`() {
        val singlePart = runCatching { releaseRelation("1", "1.0") }.exceptionOrNull()!!
        assertEquals(IllegalArgumentException::class.java, singlePart::class.java)
        assertEquals("无法识别版本号：1", singlePart.message)

        val badPart = runCatching { releaseRelation("0.8.545", "bad") }.exceptionOrNull()!!
        assertEquals(IllegalStateException::class.java, badPart::class.java)
        assertEquals("无法识别版本号：bad", badPart.message)

        assertEquals(
            """/clipboard_write {"redacted":"${TranscriptRedaction.PLACEHOLDER}"}""",
            TranscriptRedaction.commandForTranscript("/clipboard_write secret", "clipboard_write", "{}"),
        )
    }

    @Test
    fun `native and kotlin endpoint host and header rules agree`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val hosts = listOf(
            "",
            "localhost",
            "  LOCALHOST\u3000",
            "[localhost]",
            "[ localhost ]",
            ".local",
            "[.local]",
            "a.local",
            "proxy.LOCAL",
            "10.1.2.3",
            "000010.0.0.1",
            "127.0.0.1",
            "192.168.1.2",
            "[192.168.1.2]",
            "169.254.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "172.15.255.255",
            "172.32.0.1",
            "10.attacker.com",
            "10.999.0.1",
            "172.16.1",
            "::1",
            "[::1]",
            "fd00::1",
            "8.8.8.8",
        )
        val headers = listOf(
            "",
            "Authorization",
            "authorization",
            "x-authorization",
            "Cookie",
            "set-cookie",
            "X-Auth-Token",
            "token",
            "x-api-key",
            "X-APIKEY",
            "content-type",
            "x-to\u212Aen",
        )
        val nativeHosts = hosts.map { isPrivateEndpointHost(it) }
        val nativeHeaders = headers.map { isSensitiveHeaderName(it) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            hosts.forEachIndexed { idx, host ->
                assertEquals("host=$host", nativeHosts[idx], isPrivateEndpointHost(host))
            }
            headers.forEachIndexed { idx, header ->
                assertEquals("header=$header", nativeHeaders[idx], isSensitiveHeaderName(header))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

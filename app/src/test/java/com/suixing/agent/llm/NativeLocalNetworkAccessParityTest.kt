package com.suixing.agent.llm

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.NativeDomainRules
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeLocalNetworkAccessParityTest {

    @Test
    fun `kotlin fallback and domain bridge handle unlinked or disabled native core cleanly`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeDomainRules.localHostSpan("http://127.0.0.1:8080/v1"))
            assertNull(NativeDomainRules.isLocalHost("127.0.0.1"))
            assertNull(NativeDomainRules.isLocalTarget("http://127.0.0.1:8080/v1"))

            if (!realAvailable) {
                // Exercises the real UnsatisfiedLinkError catch blocks when native library is not loaded.
                every { NativeCore.available } returns true
                assertNull(NativeDomainRules.localHostSpan("http://127.0.0.1:8080/v1"))
                assertNull(NativeDomainRules.isLocalHost("127.0.0.1"))
                assertNull(NativeDomainRules.isLocalTarget("http://127.0.0.1:8080/v1"))
            }

            assertEquals("[::1]", LocalNetworkAccess.hostOf("https://[::1]:11434/api/chat"))
            assertEquals("::1", LocalNetworkAccess.hostOf("[::1]:8080/v1"))
            assertEquals("192.168.1.5", LocalNetworkAccess.hostOf("  192.168.1.5:8080/v1  "))
            assertEquals("", LocalNetworkAccess.hostOf("   "))

            assertEquals(true, LocalNetworkAccess.isLocalHost("010.0.0.1"))
            assertEquals(false, LocalNetworkAccess.isLocalHost("0001.2.3.4"))
            assertEquals(true, LocalNetworkAccess.isLocalHost("[::1.]"))
            assertEquals(false, LocalNetworkAccess.isLocalHost("[::1]."))
            assertEquals(true, LocalNetworkAccess.isLocalTarget("http://my-nas/api"))
            assertEquals(false, LocalNetworkAccess.isLocalTarget("https://api.openai.com/v1/chat"))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin hostOf isLocalHost and isLocalTarget agree across fast and fallback paths`() {
        assumeTrue("Native library is unavailable", NativeCore.available)

        val urls = listOf(
            "",
            "   \t  ",
            "localhost",
            "  LOCALHOST:11434/api/tags  ",
            "http://127.0.0.1:8080/v1/chat",
            "HTTP://USER:PASS@localhost:11434/v1?stream=true",
            "https://[::1]:11434/api/chat",
            "wss://[FE80::1]:8443/ws",
            "ws://[::ffff:192.168.1.10]:80/stream",
            "https://[::ffff:8.8.8.8]/dns-query",
            "[::1]:8080/v1",
            "192.168.1.5:8080/v1",
            "172.16.0.1/api",
            "172.31.255.254:80/api",
            "172.32.0.1:80/api",
            "10.1.2.3",
            "169.254.169.254/latest/meta-data",
            "0.0.0.0:8000",
            "https://api.openai.com/v1/chat/completions?foo=bar",
            "http://user@my-nas:9000/api",
            "my-nas?foo=1",
            "nas.local:8080",
            "sub.localhost:3000/health",
            "http://my_host:8080/v1",
            "http://192.168.1/",
            "http://127.0.0.1:999999999999/",
            "//[::1]:8080/v1",
            "ftp://192.168.1.1/file",
            "http://[::1",
            "http://[::1%25eth0]:8080/",
            "http://example.com/#frag#two",
            "\u3000http://localhost:8080/v1\u3000",
            "http://loc\u00E1lhost:8080/v1",
        )

        val hosts = listOf(
            "",
            "  ",
            "localhost",
            "LOCALHOST.",
            "[::1]",
            "[::1.]",
            "[::1].",
            "[localhost",
            ".local",
            ".localhost",
            "myserver",
            "example.com",
            "001.2.3.4",
            "0001.2.3.4",
            "010.0.0.1",
            "127.0.0.1",
            "169.254.0.1",
            "172.15.255.255",
            "172.16.0.0",
            "172.31.255.255",
            "172.32.0.0",
            "192.168.0.1",
            "999.0.0.1",
            "::",
            "::1",
            "fe80::1",
            "fc00::1",
            "fd12:3456::1",
            "2001:db8::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
            "::ffff:8.8.8.8",
            "loc\u00E1lhost",
            "\u3000LOCALHOST\u3000",
        )

        val nativeHosts = urls.map(LocalNetworkAccess::hostOf)
        val nativeTargets = urls.map(LocalNetworkAccess::isLocalTarget)
        val nativeLocalHosts = hosts.map(LocalNetworkAccess::isLocalHost)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            urls.forEachIndexed { idx, url ->
                assertEquals("hostOf($url)", nativeHosts[idx], LocalNetworkAccess.hostOf(url))
                assertEquals(
                    "isLocalTarget($url)",
                    nativeTargets[idx],
                    LocalNetworkAccess.isLocalTarget(url),
                )
            }
            hosts.forEachIndexed { idx, host ->
                assertEquals("isLocalHost($host)", nativeLocalHosts[idx], LocalNetworkAccess.isLocalHost(host))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

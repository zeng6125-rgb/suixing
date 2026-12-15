package com.suixing.agent.tools

import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.SettingsRepository
import com.sun.net.httpserver.HttpServer
import io.mockk.coEvery
import io.mockk.mockk
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeWebHtmlTest {

    @Test fun searchDistinguishesAnExactLimitFromTruncatedJson() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val json = """{"results":[{"title":"match"}]}"""
        val limit = 1024 * 1024
        for (size in listOf(limit, limit + 1)) {
            server.createContext("/$size") { exchange ->
                exchange.requestBody.close()
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write(json.padStart(size).toByteArray()) }
            }
        }
        server.start()
        try {
            val settings = mockk<SettingsRepository>()
            val tools = WebTools(mockk(), settings)
            suspend fun search(size: Int): ToolResult {
                coEvery { settings.current() } returns AppSettings(searchEndpoint = "http://127.0.0.1:${server.address.port}/$size")
                return tools.execute("web_search", buildJsonObject { put("query", "test") })
            }
            val exact = search(limit)
            assertTrue(exact.output, exact.ok && exact.output.contains("match"))
            val oversized = search(limit + 1)
            assertFalse(oversized.output, oversized.ok)
            assertTrue(oversized.output, oversized.output.contains("exceeds"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `htmlToText handles unclosed tags comments entities and blank line collapsing`() {
        val sample = "<p>First</p><!-- hide --><script>x</script>\n\n\n\n<ul><li>Item &amp; 1</li></ul><>keep"
        assertEquals("First\n\n- Item & 1\n<>keep", htmlToText(sample))
    }

    @Test
    fun `decodeEntities leaves overflowing hex intact and drops overrange unicode`() {
        assertEquals("&#x80000000;", decodeEntities("&#x80000000;"))
        assertEquals("A", decodeEntities("&#x0041;&#x200000;"))
        assertEquals(" X", decodeEntities("&NbSp;X"))
        assertEquals("<>plain<\ntail", htmlToText("<>plain<<br>tail</p>"))
    }

    @Test
    fun `native byte wrappers guard invalid ranges cleanly`() {
        val sample = "<p>Hello</p>".toByteArray(Charsets.UTF_8)
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, -1, "text/html", null, false, 100))
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, sample.size + 1, "text/html", null, false, 100))
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, sample.size, "text/html", null, false, 0))
        assertEquals(null, NativeWebHtml.parseDuckDuckGoBytes(sample, -1, "text/html", null, 5))
        assertEquals(null, NativeWebHtml.formatTavilyBytes(sample, sample.size + 1, 5))
    }
}

package com.suixing.agent.tools

import com.suixing.agent.ui.browser.BrowserOpenRequest
import com.suixing.agent.ui.browser.BrowserOpenRequests
import com.suixing.agent.ui.browser.BrowserTarget
import com.suixing.agent.ui.browser.browserPageResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserToolsTest {
    @Test fun `tool previews resolve the chosen project without a foreground browser`() = runBlocking {
        val project = java.io.File(System.getProperty("java.io.tmpdir"), "项目 A")
        val targets = mutableListOf<BrowserTarget>()
        val tools = BrowserTools { target -> targets += target; ToolResult.success("ok") }
        assertTrue(tools.specs.single().description.contains("background"))
        kotlinx.coroutines.withContext(ToolWorkspace(project)) {
            assertTrue(tools.execute("browser_open", buildJsonObject { put("target", "~/网页/one.html?q=1#box") }).ok)
        }
        assertEquals(BrowserTarget.Document(java.io.File(project, "网页/one.html").absolutePath, "q=1", "box"), targets.single())
    }

    @Test fun `browser tool uses the app browser for a web page and an HTML document`() = runBlocking {
        val targets = mutableListOf<BrowserTarget>()
        val page = ToolResult.success("rendered page")
        val tools = BrowserTools { target -> targets += target; page }
        val name = tools.specs.single().name

        assertEquals("browser_open", name)
        assertEquals(page, tools.execute(name, buildJsonObject { put("target", "https://example.com/page") }))
        assertEquals(page, tools.execute(name, buildJsonObject { put("target", "~/网页/demo.html?q=a#part") }))
        assertEquals(listOf(BrowserTarget.Web("https://example.com/page"),
            BrowserTarget.Document("~/网页/demo.html", "q=a", "part")), targets)
    }

    @Test fun `unsupported or malformed targets do not navigate`() = runBlocking {
        val tools = BrowserTools { error("invalid target reached the browser") }
        for (target in listOf("mailto:user@example.com", "report.pdf", "https://", "")) {
            assertFalse(tools.execute("browser_open", buildJsonObject { put("target", target) }).ok)
        }
        assertFalse(tools.execute("browser_open", buildJsonObject { put("target", JsonPrimitive(true)) }).ok)
    }

    @Test fun `one active browser request waits for its own rendered result`() = runBlocking {
        val target = BrowserTarget.Web("https://example.com/")
        lateinit var active: BrowserOpenRequest
        val requests = BrowserOpenRequests { active = it; it.result.await() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { requests.open(target) }
        assertFalse(first.isCompleted)
        assertEquals(target, active.target)
        assertFalse(requests.open(target).ok)

        active.result.complete(ToolResult.success("first page"))
        assertEquals("first page", first.await().output)
        val second = async(start = CoroutineStart.UNDISPATCHED) { requests.open(target) }
        active.result.complete(ToolResult.success("second page"))
        assertEquals("second page", second.await().output)
    }

    @Test fun `cancelling or declining a request releases the browser slot`() = runBlocking {
        var attempt = 0
        lateinit var cancelled: BrowserOpenRequest
        val requests = BrowserOpenRequests {
            when (++attempt) {
                1 -> error("load failed")
                2 -> { cancelled = it; it.result.await() }
                else -> ToolResult.success("ready")
            }
        }
        val target = BrowserTarget.Web("https://example.com/")
        assertFalse(requests.open(target).ok)
        val first = async(start = CoroutineStart.UNDISPATCHED) { requests.open(target) }
        first.cancelAndJoin()
        assertTrue(cancelled.result.isCancelled)
        assertTrue(requests.open(target).ok)
    }

    @Test fun `rendered page output reports truncation and preserves local address`() {
        val result = browserPageResult("/workspace/网页.html#section", "网页", JsonPrimitive("文".repeat(12_001)).toString())
        val page = Json.parseToJsonElement(result.output).jsonObject
        assertTrue(result.ok)
        assertEquals("/workspace/网页.html#section", page.str("url"))
        assertEquals("网页", page.str("title"))
        assertEquals(12_000, page.str("text")?.length)
        assertTrue(page.bool("truncated", false))
        assertFalse(browserPageResult("https://example.com/", "", "null").ok)
    }
}

package com.suixing.agent.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ToolPreviewTest {
    @Test fun browserHeadersShowAFileOrHostInsteadOfRequestJson() {
        assertEquals("首页.html", toolArgumentPreview("browser_open", """{"target":"~/演示/首页.html?q=1"}"""))
        assertEquals("docs.test", toolArgumentPreview("browser_open", """{"target":"https://docs.test/api?token=private"}"""))
    }

    @Test fun browserCardsUseTheOriginalRenderedFileAfterSwitchingProjects() {
        val args = """{"target":"./site/index.html"}"""
        val result = """{"url":"/sdcard/old/site/index.html#part","text":"ok"}"""
        val expected = com.suixing.agent.ui.browser.BrowserTarget.Document("/sdcard/old/site/index.html", fragment = "part")
        assertEquals(expected, browserPreviewTarget(args, result, java.io.File("/sdcard/new")))
        assertNull(browserPreviewTarget("""{"target":"intent://launch"}""", null, null))
    }

    @Test fun skillPreviewShowsOnlyItsNameAndKeepsRedaction() {
        assertEquals("数据整理", toolArgumentPreview("skill_read", """{"name":" 数据整理 ","extra":"other"}"""))
        assertNull(toolArgumentPreview("skill_read", """{"content":"not a name"}"""))
        assertFalse(toolArgumentPreview("skill_read", """{"name":"demo token=private-value"}""")!!.contains("private-value"))
    }

    @Test fun nativeBashArgumentsUseTheSameCredentialSafePreview() {
        val raw = """{"command":"curl -H 'Authorization: Bearer private-token' https://example.test"}"""
        val preview = toolArgumentPreview("bash", raw)!!
        assertFalse(preview.contains("private-token"))
        assertTrue(preview.contains("example.test"))
        assertTrue(raw.contains("private-token"))
    }

    @Test fun masksNestedCredentialsAndBearerHeaderWithoutChangingArguments() {
        val raw = """{"headers":{"Authorization":"Bearer abc123"},"api_key":"secret-key","path":"/workspace/project"}"""
        val preview = toolArgumentPreview("run_shell", raw)!!
        assertFalse(preview.contains("abc123"))
        assertFalse(preview.contains("secret-key"))
        assertTrue(preview.contains("/workspace/project"))
        assertTrue(raw.contains("secret-key"))
    }
    @Test fun shellAndUrlCredentialsAreMaskedAsPreviewText() {
        val preview = toolArgumentPreview("run_shell",
            """curl -H 'Authorization: Bearer abc123' 'https://alice:user-password@example.test/?token=token-value&x=1' API_KEY=secret-value""")!!
        for (secret in listOf("abc123", "token-value", "secret-value", "alice", "user-password")) assertFalse(preview.contains(secret))
        assertTrue(preview.contains("example.test"))
    }
    @Test fun ordinaryCallsAndNonSecretTokenLimitsRemainReadable() {
        assertEquals("""{"command":"ls -la","max_tokens":100}""",
            toolArgumentPreview("run_shell", """{"command":"ls -la","max_tokens":100}"""))
        assertNull(toolArgumentPreview("run_shell", "{}"))
    }
    @Test fun respectsExistingSensitiveToolRedaction() {
        assertFalse(toolArgumentPreview("ui_type", """{"text":"private-value"}""")!!.contains("private-value"))
    }
}

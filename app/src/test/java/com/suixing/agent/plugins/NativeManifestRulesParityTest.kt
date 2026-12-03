package com.suixing.agent.plugins

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeManifestRulesParityTest {

    private fun manifestPairs(): List<Pair<String, String>> = listOf(
        // Valid official id, tool, env, https, get & explicit medium risk
        """
        {
          "schema_version": 1,
          "api_version": 1,
          "id": "acme-tool-1",
          "version": "1.0.0",
          "display_name": {"zh": "Acme"},
          "description": {"zh": "Valid plugin"},
          "tools": [
            {
              "name": "fetch_data",
              "description": "read",
              "exec": {"type": "http", "method": "get", "url": "https://api.example.com/v1"},
              "risk": "medium"
            }
          ],
          "env": [{"name": "API_KEY_1", "required": true}]
        }
        """.trimIndent() to "acme-tool-1",
        // Dot in id, uppercase tool, bad env, insecure http, downgrade risk rejected
        """
        {
          "schema_version": 1,
          "api_version": 1,
          "id": "acme.tool",
          "version": "1.0.0",
          "display_name": {"zh": "Bad"},
          "description": {"zh": "Bad rules"},
          "tools": [
            {
              "name": "Bad-Tool",
              "description": "write",
              "exec": {"type": "http", "method": "POST", "url": "http://example.com/v1"},
              "risk": "low"
            },
            {
              "name": "run_local",
              "description": "local",
              "exec": {"type": "http", "method": "GET", "url": "http://127.0.0.1:8080/ping"}
            },
            {
              "name": "tpl_tool",
              "description": "tpl",
              "exec": {"type": "http", "method": "POST", "url": "https://example.com/x", "needs_root": false}
            },
            {
              "name": "root_shell",
              "description": "sh",
              "exec": {"type": "shell", "command": "ls", "needs_root": true},
              "risk": "low"
            }
          ],
          "env": [{"name": "bad_env"}]
        }
        """.trimIndent() to "acme.tool",
    )

    @Test
    fun `kotlin fallback and unlinked native guard preserve exact manifest issues and risks`() {
        val realAvailable = NativeCore.available
        val cases = manifestPairs()
        val sampleTools = listOf(
            ToolDecl("get_tool", "d", exec = ExecDecl(type = "http", method = "get", url = "https://x"), risk = "medium"),
            ToolDecl("post_tool", "d", exec = ExecDecl(type = "http", method = "POST", url = "https://x"), risk = "low"),
            ToolDecl("sh_tool", "d", exec = ExecDecl(type = "shell", command = "ls", needsRoot = true), risk = "low"),
        )

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativePluginOps.isOfficialId("acme-tool"))
            assertNull(NativePluginOps.isValidToolName("fetch_data"))
            assertNull(NativePluginOps.isValidEnvName("API_KEY"))
            assertNull(NativePluginOps.isAllowedHttpExecUrl("https://a.com"))
            assertNull(NativePluginOps.inferRisk(false, "http", "GET", null))

            val results = cases.map { (json, dir) -> ManifestValidator.validate(json, dir) }
            assertTrue(results[0].ok)
            assertEquals("medium", results[0].summary?.risk)
            assertFalse(results[1].ok)
            assertEquals("high", results[1].summary?.risk)
            assertTrue(results[1].issues.any { it.code == ReasonCode.ID_MISMATCH })
            assertTrue(results[1].issues.any { it.code == ReasonCode.TOOL_NAME_INVALID })
            assertTrue(results[1].issues.any { it.code == ReasonCode.HTTPS_REQUIRED })
            assertEquals(listOf("medium", "medium", "high"), sampleTools.map(ManifestValidator::riskOf))

            if (!realAvailable) {
                // Force NativeCore.available = true without loaded native binary: every JNI wrapper must
                // catch UnsatisfiedLinkError and fall back cleanly instead of throwing.
                every { NativeCore.available } returns true
                assertNull(NativePluginOps.isOfficialId("acme-tool"))
                assertNull(NativePluginOps.isValidToolName("fetch_data"))
                assertNull(NativePluginOps.isValidEnvName("API_KEY"))
                assertNull(NativePluginOps.isAllowedHttpExecUrl("https://a.com"))
                assertNull(NativePluginOps.inferRisk(false, "http", "GET", null))
                assertEquals(listOf("medium", "medium", "high"), sampleTools.map(ManifestValidator::riskOf))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin manifest validator rules produce identical issues and summaries`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val cases = manifestPairs()
        val nativeResults = cases.map { (json, dir) -> ManifestValidator.validate(json, dir) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            cases.forEachIndexed { idx, (json, dir) ->
                val fallback = ManifestValidator.validate(json, dir)
                assertEquals("issues[$idx]", fallback.issues, nativeResults[idx].issues)
                assertEquals("summary[$idx]", fallback.summary, nativeResults[idx].summary)
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

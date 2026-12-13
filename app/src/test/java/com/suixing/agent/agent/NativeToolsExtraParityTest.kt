package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.plugins.ContextDecl
import com.suixing.agent.plugins.ContextWhen
import com.suixing.agent.plugins.DepDecl
import com.suixing.agent.plugins.EnvDecl
import com.suixing.agent.plugins.ExecDecl
import com.suixing.agent.plugins.HookDecl
import com.suixing.agent.plugins.I18nText
import com.suixing.agent.plugins.ManifestValidator
import com.suixing.agent.plugins.PluginJson
import com.suixing.agent.plugins.PluginRuntime
import com.suixing.agent.plugins.PluginSpec
import com.suixing.agent.plugins.ResponseDecl
import com.suixing.agent.plugins.ToolDecl
import com.suixing.agent.plugins.WhenDecl
import com.suixing.agent.service.shellToolDrivesUi
import com.suixing.agent.service.shellToolDrivesUiKotlin
import com.suixing.agent.ui.browser.browserPageResult
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeToolsExtraParityTest {

    private fun isRustKotlinWhitespace(code: Int): Boolean =
        code in 0x09..0x0D ||
            code in 0x1C..0x20 ||
            code == 0x00A0 ||
            code == 0x1680 ||
            code in 0x2000..0x200A ||
            code == 0x2028 ||
            code == 0x2029 ||
            code == 0x202F ||
            code == 0x205F ||
            code == 0x3000

    private val fullManifestJson = """
        {
          "schema_version": 1,
          "id": "github-extra",
          "version": "1.2.3",
          "api_version": 1,
          "display_name": {"zh": "GitHub 搜索", "en": "GitHub Search"},
          "description": {"zh": "搜仓库与代码", "en": "Search repos"},
          "author": "suixing",
          "homepage": "https://example.com/plugin",
          "enabled_by_default": true,
          "unknown_field": {"nested": [1, 2, true, null]},
          "env": [
            {"name": "GITHUB_TOKEN", "required": true, "default_value": "tok", "secret": false, "description": "token"}
          ],
          "tools": [
            {
              "name": "repo_search",
              "description": "search repos",
              "parameters": {
                "type": "object",
                "properties": {
                  "q": {"type": "string"},
                  "limit": {"type": "number", "default": 1.00}
                },
                "required": ["q"]
              },
              "risk": "medium",
              "exec": {
                "type": "http",
                "method": "POST",
                "url": "https://api.github.com/search?q={{q}}",
                "headers": {"Accept": "application/json", "X-Env": "{{env.GITHUB_TOKEN}}"},
                "body": "{\"q\":\"{{q}}\",\"limit\":{{limit}}}",
                "timeout_seconds": 30,
                "response": {"format": "json", "pick": "items.0", "max_chars": 4096},
                "needs_root": false,
                "shell": "sh"
              }
            }
          ],
          "hooks": [
            {
              "on": "tools/pre-execute",
              "when": {"tool": "run_shell", "regex": "rm\\s+-rf", "min_risk": "high"},
              "action": "deny",
              "message": "blocked"
            }
          ],
          "context": [
            {"source": "template", "content": "now={{time.now}}", "when": {"min_battery": 20}}
          ],
          "triggers": [{"on": "message", "weight": 2.50}],
          "deps": [
            {
              "id": "git",
              "url": "https://example.com/git.zip",
              "sha256": "deadbeef",
              "size_bytes": 123456789012,
              "install": "unzip {{src}}",
              "remove": "rm -rf {{plugin_dir}}"
            }
          ]
        }
    """.trimIndent()

    private val minimalManifestJson = """
        {
          "schema_version": 1,
          "id": "mini",
          "version": "0.1.0",
          "api_version": 1,
          "display_name": {"zh": "简"},
          "description": {"zh": "述"},
          "tools": [
            {
              "name": "ping",
              "description": "p",
              "exec": {"type": "shell", "command": "echo hi"}
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `exhaustive 65536 BMP whitespace table matches Kotlin Char isWhitespace`() {
        for (code in 0..0xFFFF) {
            assertEquals(
                "Whitespace mismatch at U+${code.toString(16).uppercase().padStart(4, '0')}",
                code.toChar().isWhitespace(),
                isRustKotlinWhitespace(code),
            )
        }
    }

    @Test
    fun `PluginSpec model field counts stay locked to Rust wire schema`() {
        fun fieldNames(descriptor: kotlinx.serialization.descriptors.SerialDescriptor): List<String> =
            List(descriptor.elementsCount) { descriptor.getElementName(it) }

        assertEquals(
            listOf(
                "schemaVersion", "id", "version", "apiVersion", "displayName", "description",
                "author", "homepage", "enabledByDefault", "env", "tools", "hooks", "context",
                "triggers", "deps",
            ),
            fieldNames(PluginSpec.serializer().descriptor),
        )
        assertEquals(listOf("zh", "en"), fieldNames(I18nText.serializer().descriptor))
        assertEquals(
            listOf("name", "required", "defaultValue", "secret", "description"),
            fieldNames(EnvDecl.serializer().descriptor),
        )
        assertEquals(
            listOf("name", "description", "parameters", "risk", "exec"),
            fieldNames(ToolDecl.serializer().descriptor),
        )
        assertEquals(
            listOf(
                "type", "method", "url", "headers", "body", "timeoutSeconds", "response",
                "command", "cwd", "needsRoot", "shell",
            ),
            fieldNames(ExecDecl.serializer().descriptor),
        )
        assertEquals(listOf("format", "pick", "maxChars"), fieldNames(ResponseDecl.serializer().descriptor))
        assertEquals(listOf("on", "when", "action", "message"), fieldNames(HookDecl.serializer().descriptor))
        assertEquals(listOf("tool", "regex", "minRisk"), fieldNames(WhenDecl.serializer().descriptor))
        assertEquals(listOf("source", "content", "when"), fieldNames(ContextDecl.serializer().descriptor))
        assertEquals(listOf("minBattery"), fieldNames(ContextWhen.serializer().descriptor))
        assertEquals(
            listOf("id", "url", "sha256", "sizeBytes", "install", "remove"),
            fieldNames(DepDecl.serializer().descriptor),
        )
    }

    @Test
    fun `wire decoder rejects bad magic and truncated buffers cleanly`() {
        val badMagic = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x12345678).putInt(0)
        badMagic.flip()
        assertNull(NativeToolsExtra.decodeManifestWireSafe(badMagic))

        val truncated = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeToolsExtra.MAGIC_PLUGIN_MANIFEST)
        truncated.flip()
        assertNull(NativeToolsExtra.decodeManifestWireSafe(truncated))
    }

    @Test
    fun `kotlin fallbacks and unlinked native guards preserve exact semantics`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(0, NativeToolsExtra.estimateTokens(""))
            assertNull(NativeToolsExtra.estimateTokens("hello"))
            assertNull(NativeToolsExtra.browserPageResult("https://x", "t", "\"hi\""))
            assertNull(NativeToolsExtra.decodePluginManifest(fullManifestJson))
            assertNull(NativeToolsExtra.matchSimpleHookRegex("rm\\s+-rf", "rm -rf /"))

            assertEquals(2, tokensFor("abc"))
            assertEquals(9, tokensFor("测试测试测试测试"))
            assertEquals(1, tokensFor("\uD800"))
            assertEquals(
                tokensFor("hello 世界") + (5 + 2) / 3 + IMAGE_TOKENS,
                estimateTokens(
                    StoredMessage(
                        id = "m",
                        role = Roles.ASSISTANT,
                        text = "hello 世界",
                        toolArgs = "12",
                        toolOutput = "345",
                        imageBase64 = "x",
                    ),
                ),
            )

            val page = browserPageResult("https://example.com/", "t", JsonPrimitive("ok").toString())
            assertTrue(page.ok)
            assertEquals("""{"url":"https://example.com/","title":"t","text":"ok","truncated":false}""", page.output)
            assertFalse(browserPageResult("https://example.com/", "t", "null").ok)
            assertFalse(browserPageResult("https://example.com/", "t", null).ok)

            val validRes = ManifestValidator.validate(fullManifestJson, "github-extra")
            assertTrue(validRes.ok)
            assertEquals("github-extra", validRes.spec?.id)

            assertTrue(PluginRuntime.hookToolMatches("apk-forensics.strings_hunt", "apk-forensics_strings_hunt"))
            assertTrue(PluginRuntime.hookToolMatches("run_shell", "run_shell"))
            assertFalse(PluginRuntime.hookToolMatches("run_shell", "run_shell2"))
            assertFalse(PluginRuntime.hookToolMatches("a.b", "a-b"))

            assertTrue(shellToolDrivesUi("bash", "input tap 10 20"))
            assertTrue(shellToolDrivesUiKotlin("am start -n example/.Main"))
            assertFalse(shellToolDrivesUi("bash", "input -d 4 tap 10 20"))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertNull(NativeToolsExtra.estimateTokens("hello"))
                assertNull(NativeToolsExtra.browserPageResult("https://x", "t", "\"hi\""))
                assertNull(NativeToolsExtra.decodePluginManifest(fullManifestJson))
                assertNull(NativeToolsExtra.matchSimpleHookRegex("rm\\s+-rf", "rm -rf /"))
                assertEquals(2, tokensFor("abc"))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin agree across tokens browserPageResult manifest decode and hook regex`() {
        assumeTrue("Native library is unavailable", NativeCore.available)

        val tokenSamples = listOf(
            "",
            "   \t\r\n\u00A0\u3000",
            "abc",
            "  a b c  ",
            "测试test测试test",
            "这是一个用来测试的中文句子",
            "\uF900\uFAFF\uFF00\uFFEF\u2E80\u9FFF",
            "😀🎉🚀",
            "\uD800",
            "a".repeat(2500) + "中文".repeat(200) + "   \u3000" + "xyz",
        )
        val nativeTokens = tokenSamples.map { tokensFor(it) }

        val allControls = buildString {
            for (c in 0..0x1F) append(c.toChar())
            append(0x7F.toChar())
            append("\"\\/")
        }
        val browserSamples = listOf(
            Triple("/workspace/网页.html#sec", "网页", JsonPrimitive("文".repeat(12_001)).toString()),
            Triple("https://example.com/", "t".repeat(600), JsonPrimitive(allControls).toString()),
            Triple("https://example.com/", "a".repeat(511) + "😀", JsonPrimitive("ok").toString()),
            Triple("https://example.com/", "", JsonPrimitive("b".repeat(11_999) + "😀").toString()),
            Triple("https://example.com/", "", "\"\\uD83D\\uDE00\""),
            Triple("https://example.com/", "\uD800", JsonPrimitive("x").toString()),
            Triple("https://example.com/", "", "  null \n"),
            Triple("https://example.com/", "", "123"),
            Triple("https://example.com/", "", "{not json"),
        )
        val nativeBrowser = browserSamples.map { (a, t, r) -> browserPageResult(a, t, r) }

        val manifestSamples = listOf(
            fullManifestJson to "github-extra",
            minimalManifestJson to "mini",
            """{"schema_version":1,"schema_version":1,"id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}""" to "a",
            """{"schema_version":"1","id":"a","version":"1","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}""" to "a",
            """{"schema_version":1,"id":"a","version":"\uD83D\uDE00","api_version":1,"display_name":{"zh":"a"},"description":{"zh":"b"},"tools":[]}""" to "a",
            "{ invalid json" to "a",
        )
        val nativeManifests = manifestSamples.map { (json, dir) -> ManifestValidator.validate(json, dir) }
        val nativeDecodedFull = NativeToolsExtra.decodePluginManifest(fullManifestJson)
        val kotlinDecodedFull = PluginJson.decodeFromString(PluginSpec.serializer(), fullManifestJson)
        assertEquals(kotlinDecodedFull, nativeDecodedFull)

        val spec = PluginSpec(
            schemaVersion = 1,
            id = "guard",
            version = "1.0.0",
            apiVersion = 1,
            displayName = I18nText("守卫"),
            description = I18nText("d"),
            tools = emptyList(),
        )
        val hookCases = listOf(
            Triple("protected-tail", "x".repeat(700) + "protected-tail", "run_shell"),
            Triple("rm\\s+-rf", """{"command":"rm   -rf /sdcard"}""", "run_shell"),
            Triple("rm\\s+-rf", """{"command":"rm-rf /sdcard"}""", "run_shell"),
            Triple("pm\\s+clear|\\bmkfs\\b", "mkfs.ext4 /dev/x", "run_shell"),
            Triple("\\bmkfs\\b", "amkfs", "run_shell"),
            Triple("\\brm\\b", "中文rm中文", "run_shell"),
            Triple("\\brm\\b", "érmé", "run_shell"),
            Triple("\\brm\\b", "rm\u0301", "run_shell"),
            Triple("([unclosed", "{}", "run_shell"),
            Triple("secret$", "my secret", "run_shell"),
            Triple("", "anything", "run_shell"),
        )
        val nativeVerdicts = hookCases.map { (pat, args, tool) ->
            val hook = HookDecl(on = "tools/pre-execute", `when` = WhenDecl(tool = tool, regex = pat), action = "deny")
            PluginRuntime.preExecute(listOf(spec to hook), tool, args, null)
        }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            tokenSamples.forEachIndexed { idx, s ->
                assertEquals("tokensFor[$idx]", tokensFor(s), nativeTokens[idx])
            }
            browserSamples.forEachIndexed { idx, (a, t, r) ->
                assertEquals("browserPageResult[$idx]", browserPageResult(a, t, r), nativeBrowser[idx])
            }
            manifestSamples.forEachIndexed { idx, (json, dir) ->
                val expected = ManifestValidator.validate(json, dir)
                assertEquals("manifest[$idx].spec", expected.spec, nativeManifests[idx].spec)
                assertEquals("manifest[$idx].issues", expected.issues, nativeManifests[idx].issues)
                assertEquals("manifest[$idx].summary", expected.summary, nativeManifests[idx].summary)
            }
            hookCases.forEachIndexed { idx, (pat, args, tool) ->
                val hook = HookDecl(on = "tools/pre-execute", `when` = WhenDecl(tool = tool, regex = pat), action = "deny")
                assertEquals(
                    "preExecute[$idx]",
                    PluginRuntime.preExecute(listOf(spec to hook), tool, args, null),
                    nativeVerdicts[idx],
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

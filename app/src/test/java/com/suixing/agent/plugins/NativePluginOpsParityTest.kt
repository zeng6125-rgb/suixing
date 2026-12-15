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

class NativePluginOpsParityTest {

    private fun responseCases(): List<Triple<String, ResponseDecl?, Int>> = listOf(
        Triple(
            """{"z":1,"data":{"items":[{"name":"a/b","val":1.00,"txt":"hi\uD83D\uDE00\"\\"}]}}""",
            ResponseDecl(pick = " data . items . +0 ", maxChars = 8000),
            200,
        ),
        Triple(
            """{"msg":"${"a".repeat(120)}\uD83D\uDE00${"b".repeat(40)}"}""",
            ResponseDecl(pick = "msg", maxChars = 123),
            200,
        ),
        Triple("""<html>boom</html>""", ResponseDecl(pick = "data.0"), 200),
        Triple("""42""", ResponseDecl(pick = "data"), 200),
        Triple("""{"a":[1,2]}""", ResponseDecl(pick = "a.-1"), 200),
        Triple("""{"a":[1,2]}""", ResponseDecl(pick = "a.9"), 200),
        Triple("""{"a":{"c\u000c":"\f"}}""", ResponseDecl(pick = "a"), 200),
        Triple("", null, 204),
        Triple("   \n\t ", ResponseDecl(pick = "   "), 200),
        Triple("x".repeat(260), ResponseDecl(maxChars = 110), 200),
        Triple("""{"error":"rate limit"}""", ResponseDecl(pick = "error", maxChars = 120), 429),
    )

    @Test
    fun `kotlin fallback and unlinked guard preserve shape pick and escape semantics`() {
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativePluginOps.shapePick("""{"a":1}""", "a", 100))
            assertNull(NativePluginOps.shapeBytes("""{"a":1}""".encodeToByteArray(), 7, 200, true, "a", 100))
            assertNull(NativePluginOps.transformText("a\nb", NativePluginOps.MODE_HEADER_SAFE))
            assertNull(NativePluginOps.isInsideJsonString("""{"a":"{{x}}"}""", 6))

            assertEquals("a b c", PluginRuntime.headerSafe("a\nb\rc"))
            assertEquals("""x\"y\\n\n\t""", PluginRuntime.jsonEscapeIfInString("x\"y\\n\n\t", true))
            assertEquals("x\"y", PluginRuntime.jsonEscapeIfInString("x\"y", false))

            val res = PluginRuntime.shape(responseCases()[0].first, 200, true, responseCases()[0].second)
            assertTrue(res.ok)
            assertTrue(res.output.contains(""""val":1.00"""))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin agree across shape pick transforms and render modes`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val cases = responseCases()
        val nativeShape = cases.map { (raw, decl, code) -> PluginRuntime.shape(raw, code, code in 200..299, decl) }
        val nativeShapeBytes = cases.map { (raw, decl, code) ->
            val utf8 = raw.encodeToByteArray()
            val padded = utf8 + byteArrayOf(0x7f, 0x7f)
            PluginRuntime.shapeBytes(padded, utf8.size, code, code in 200..299, decl)
        }

        val template = """{"q":"\uD83D\uDE00\"{{q}}","n":{{n}},"u":"\uD800{{x}}"}"""
        val qIdx = template.indexOf("{{q}}")
        val nIdx = template.indexOf("{{n}}")
        val insideSamples = listOf(-1, 0, qIdx, nIdx, template.length, template.length + 5)
        val nativeInside = insideSamples.map { PluginRuntime.isInsideJsonString(template, it) }

        val headerInputs = listOf("Bearer ok", "a\r\nb\nc", "\uD83D\uDE00\nline", "\uD800\nline")
        val nativeHeaders = headerInputs.map { PluginRuntime.headerSafe(it) }

        val jsonInputs = listOf("plain", "a\"b\\c\n\r\t\u0007", "\uD83D\uDE00\"ok", "\uD800\"bad")
        val nativeJsonTrue = jsonInputs.map { PluginRuntime.jsonEscapeIfInString(it, true) }
        val nativeJsonFalse = jsonInputs.map { PluginRuntime.jsonEscapeIfInString(it, false) }

        val vars = mapOf("q" to "he\"llo\n\uD83D\uDE00", "n" to "42")
        val missingNativeJson = mutableListOf<String>()
        val renderedNativeJson = PluginRuntime.render(
            """{"q":"{{q}}","n":{{n}},"miss":"{{env.KEY}}"}""",
            vars,
            missingNativeJson,
            jsonAware = PluginRuntime::jsonEscapeIfInString,
        )
        val missingNativeHeader = mutableListOf<String>()
        val renderedNativeHeader = PluginRuntime.render(
            "Bearer {{q}} {{env.TOK}}",
            vars,
            missingNativeHeader,
            transform = PluginRuntime::headerSafe,
        )

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            cases.forEachIndexed { idx, (raw, decl, code) ->
                val ok = code in 200..299
                val expected = PluginRuntime.shape(raw, code, ok, decl)
                assertEquals("shape mismatch at $idx", expected, nativeShape[idx])
                assertEquals("shapeBytes mismatch at $idx", expected, nativeShapeBytes[idx])
            }
            insideSamples.forEachIndexed { idx, pos ->
                assertEquals("inside mismatch at pos=$pos", nativeInside[idx], PluginRuntime.isInsideJsonString(template, pos))
            }
            headerInputs.forEachIndexed { idx, v ->
                assertEquals("headerSafe mismatch at $idx", nativeHeaders[idx], PluginRuntime.headerSafe(v))
            }
            jsonInputs.forEachIndexed { idx, v ->
                assertEquals("jsonEscape(true) mismatch at $idx", nativeJsonTrue[idx], PluginRuntime.jsonEscapeIfInString(v, true))
                assertEquals("jsonEscape(false) mismatch at $idx", nativeJsonFalse[idx], PluginRuntime.jsonEscapeIfInString(v, false))
            }

            val missingKotlinJson = mutableListOf<String>()
            val renderedKotlinJson = PluginRuntime.render(
                """{"q":"{{q}}","n":{{n}},"miss":"{{env.KEY}}"}""",
                vars,
                missingKotlinJson,
                jsonAware = PluginRuntime::jsonEscapeIfInString,
            )
            assertEquals(renderedNativeJson, renderedKotlinJson)
            assertEquals(missingNativeJson, missingKotlinJson)

            val missingKotlinHeader = mutableListOf<String>()
            val renderedKotlinHeader = PluginRuntime.render(
                "Bearer {{q}} {{env.TOK}}",
                vars,
                missingKotlinHeader,
                transform = PluginRuntime::headerSafe,
            )
            assertEquals(renderedNativeHeader, renderedKotlinHeader)
            assertEquals(missingNativeHeader, missingKotlinHeader)
            assertFalse(renderedNativeHeader.contains('\n'))
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

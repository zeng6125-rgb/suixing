package com.suixing.agent.mcp

import com.suixing.agent.core.NativeCore
import com.suixing.agent.tools.VirtualScreenTools
import com.suixing.agent.ui.chat.redactPreviewLineKotlin
import com.suixing.agent.ui.chat.toolArgumentPreview
import com.suixing.agent.voice.Dictation
import com.suixing.agent.voice.DictationRecorder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64
import kotlin.math.sqrt

class NativeMcpToolWireParityTest {

    private fun classifyRpcLineKotlinReference(line: String): NativeMcpToolWire.RpcLineDecision {
        if (line.isBlank()) return NativeMcpToolWire.RpcLineDecision.Ignore
        val message = try {
            McpProtocol.json.parseToJsonElement(line).jsonObject
        } catch (_: Exception) {
            return if (line.trimStart().startsWith('{')) {
                NativeMcpToolWire.RpcLineDecision.BrokenJson
            } else {
                NativeMcpToolWire.RpcLineDecision.Ignore
            }
        }
        if (message["method"] != null && message["id"] != null) {
            val reply = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", message.getValue("id"))
                put("error", buildJsonObject {
                    put("code", -32601)
                    put("message", "Client method not supported")
                })
            }
            return NativeMcpToolWire.RpcLineDecision.ServerRequest(reply.toString())
        }
        val id = (message["id"] as? JsonPrimitive)?.content?.toLongOrNull()
            ?: return NativeMcpToolWire.RpcLineDecision.Ignore
        return NativeMcpToolWire.RpcLineDecision.Response(id)
    }

    private fun matchHttpEventKotlinReference(
        payload: String,
        expectedId: Long,
    ): NativeMcpToolWire.HttpSseDecision {
        if (payload == "[DONE]") return NativeMcpToolWire.HttpSseDecision.Skip
        val parsed = runCatching { McpProtocol.json.parseToJsonElement(payload).jsonObject }
            .getOrNull()
            ?: return NativeMcpToolWire.HttpSseDecision.InvalidJson
        val expected = JsonPrimitive(expectedId)
        val matches = parsed["id"] == expected &&
            parsed["method"] == null &&
            (parsed.containsKey("result") || parsed.containsKey("error"))
        return if (matches) NativeMcpToolWire.HttpSseDecision.Match else NativeMcpToolWire.HttpSseDecision.Skip
    }

    private fun processPcmChunkKotlinReference(
        samples: ShortArray,
        count: Int,
        outLe: ByteArray,
    ): Pair<Double, Float> {
        var sum = 0.0
        for (index in 0 until count) {
            val sample = samples[index]
            sum += sample.toDouble() * sample
            outLe[index * 2] = sample.toByte()
            outLe[index * 2 + 1] = (sample.toInt() shr 8).toByte()
        }
        val rms = sqrt(sum / count)
        val level = (rms / Short.MAX_VALUE * 5f).toFloat().coerceIn(0f, 1f)
        return rms to level
    }

    @Test
    fun kotlinFallbacksPreserveSemanticsForPreviewDictationAndVirtualScreenStatus() {
        // ToolPreview plain text & streaming partial JSON redaction.
        val shell = "curl -H 'Authorization: Bearer secret-tok' 'https://alice:pw@example.test/?token=abc&x=1' API_KEY=xyz"
        val preview = toolArgumentPreview("run_shell", shell)!!
        for (secret in listOf("secret-tok", "alice", "pw", "abc", "xyz")) {
            assertFalse("leaked $secret in $preview", preview.contains(secret))
        }
        assertTrue(preview.contains("example.test"))

        val partialJson = """{"command":"curl -H 'Basic dXNlcjpwYXNz' https://example.test"""
        val partialPreview = toolArgumentPreview("run_shell", partialJson)!!
        assertFalse(partialPreview.contains("dXNlcjpwYXNz"))
        assertTrue(partialPreview.contains("Basic •••"))

        // Lenient JSON still redacts secret key values.
        val lenient = toolArgumentPreview("run_shell", "{api_key: super-secret, path: ok}")!!
        assertFalse(lenient.contains("super-secret"))
        assertTrue(lenient.contains("ok"))

        // Dictation text extraction preserves exact Kotlin behavior including JsonNull edge case.
        assertEquals("你好，世界", Dictation.extractTranscribedText("""{"segments":[1,2],"text":"  你好，世界 \u3000"}"""))
        assertNull(Dictation.extractTranscribedText("""{"text":"   "}"""))
        assertNull(Dictation.extractTranscribedText("""{"segments":[]}"""))
        assertEquals("null", Dictation.extractTranscribedText("""{"text":null}"""))
        assertEquals("123", Dictation.extractTranscribedText("""{"text":123}"""))
        assertTrue(runCatching { Dictation.extractTranscribedText("not json") }.isFailure)

        // Dictation WAV header layout.
        val hdr = DictationRecorder.wavHeaderKotlin(3200)
        assertEquals(44, hdr.size)
        assertEquals("RIFF", String(hdr, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(hdr, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(hdr, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(hdr, 36, 4, Charsets.US_ASCII))

        // VirtualScreenTools status JSON encoding.
        val statusNoWarn = VirtualScreenTools.encodeVirtualScreenStatus(
            running = true,
            displayId = 3,
            width = 1080,
            height = 1920,
            previewVisible = false,
            hasFrame = true,
            rootAvailable = false,
            warning = null,
        )
        assertEquals(
            """{"running":true,"display_id":3,"width":1080,"height":1920,"preview_visible":false,"has_frame":true,"root_available":false}""",
            statusNoWarn,
        )
        val statusWithWarn = VirtualScreenTools.encodeVirtualScreenStatus(
            running = false,
            displayId = -1,
            width = 0,
            height = 0,
            previewVisible = false,
            hasFrame = false,
            rootAvailable = true,
            warning = "虚拟屏\"警告\"\n第二行\u0007",
        )
        assertEquals(
            VirtualScreenTools.encodeVirtualScreenStatusKotlin(
                running = false,
                displayId = -1,
                width = 0,
                height = 0,
                previewVisible = false,
                hasFrame = false,
                rootAvailable = true,
                warning = "虚拟屏\"警告\"\n第二行\u0007",
            ),
            statusWithWarn,
        )
    }

    @Test
    fun nativeMcpToolWireMatchesKotlinReferenceAcrossAllHotPaths() {
        assumeTrue(NativeCore.available)

        // 1A. StdioTransport RPC line classification.
        val rpcLines = listOf(
            "",
            "   \t\u3000 ",
            "Server started on stdio",
            "[1, 2, 3]",
            "42",
            "  {broken",
            "\u3000{\"id\":1}",
            "{\"id\":1} trailing",
            """{"jsonrpc":"2.0","method":"notifications/progress","params":{"p":1}}""",
            """{"jsonrpc":"2.0","id":42,"method":"sampling/createMessage","params":{}}""",
            """{"jsonrpc":"2.0","id":"req-\"1\"","method":"ping"}""",
            """{"jsonrpc":"2.0","id":null,"method":null}""",
            """{"jsonrpc":"2.0","id":7,"result":{"big":1e99999,"nested":{"method":"x","id":99}}}""",
            """{"jsonrpc":"2.0","id":-9,"error":{"code":-1}}""",
            """{"jsonrpc":"2.0","id":"abc","result":{}}""",
            """{"jsonrpc":"2.0","id":null,"result":{}}""",
            """{"jsonrpc":"2.0","id":{"a":1},"result":{}}""",
            """{"jsonrpc":"2.0","id":1.5,"result":{}}""",
            """{"jsonrpc":"2.0","id":99999999999999999999999,"result":{}}""",
        )
        val actionSlot = IntArray(1)
        val idSlot = LongArray(1)
        for (line in rpcLines) {
            val expected = classifyRpcLineKotlinReference(line)
            val actual = NativeMcpToolWire.classifyRpcLine(line, actionSlot, idSlot)
            assertEquals("RPC mismatch for: $line", expected, actual)
        }

        // Edge cases must fall back cleanly (`null`) so Kotlin stays authoritative.
        val rpcFallbacks = listOf(
            """{"jsonrpc":"2.0","id":"7","result":{}}""",
            """{"jsonrpc":"2.0","id":"+7","result":{}}""",
            """{"jsonrpc":"2.0","id":-0,"result":{}}""",
            """{"jsonrpc":"2.0","id":1,"id":2,"result":{}}""",
            """{"jsonrpc":"2.0","id":1,"result":"\uD83D\uDE00"}""",
            "{\"id\":1,\"x\":\"\uD800\"}",
            """{"id":{"k":1},"method":"ping"}""",
        )
        for (line in rpcFallbacks) {
            assertNull("Expected fallback for: $line", NativeMcpToolWire.classifyRpcLine(line, actionSlot, idSlot))
        }

        // 1B. HttpTransport SSE event matching.
        val httpPayloads = listOf(
            "[DONE]",
            """{"jsonrpc":"2.0","method":"notifications/progress"}""",
            """{"jsonrpc":"2.0","id":8,"result":{}}""",
            """{"jsonrpc":"2.0","id":7,"method":"ping","result":{}}""",
            """{"jsonrpc":"2.0","id":7}""",
            "{\"jsonrpc\":\"2.0\",\"id\":7,\n \"result\":{\"tools\":[]}}",
            """{"jsonrpc":"2.0","id":7,"error":{"code":-32000}}""",
            "[1,2,3]",
            "{bad",
        )
        for (payload in httpPayloads) {
            assertEquals(
                "HTTP SSE mismatch for: $payload",
                matchHttpEventKotlinReference(payload, 7L),
                NativeMcpToolWire.matchHttpResponse(payload, 7L),
            )
        }
        assertNull(NativeMcpToolWire.matchHttpResponse("""{"jsonrpc":"2.0","id":"7","result":{}}""", 7L))

        // 2. ToolPreview plain/fallback redaction.
        val previewLines = listOf(
            "curl -H 'Authorization: Bearer abc123' 'https://alice:pw@example.test/?token=t1&x=1' API_KEY=k1",
            """{"command":"curl -H 'Basic dXNlcjpwYXNz'""",
            "\n\u3000  hello world \r\nsecond line",
            "   {}   ",
            "x".repeat(700),
        )
        for (text in previewLines) {
            val expected = redactPreviewLineKotlin(text)
            val nativePlain = NativeMcpToolWire.previewPlainText(text)
            val nativeLine = NativeMcpToolWire.redactPreviewLine(text)
            val unwrap = { o: NativeMcpToolWire.TextOutcome? ->
                when (o) {
                    is NativeMcpToolWire.TextOutcome.Ready -> o.text
                    NativeMcpToolWire.TextOutcome.Empty -> null
                    null -> throw AssertionError("unexpected fallback for: $text")
                }
            }
            assertEquals(expected, unwrap(nativeLine))
            if (text != "x".repeat(700) && text != "   {}   ") {
                assertEquals(expected, unwrap(nativePlain))
            }
        }
        // Single unquoted token / complete lenient object must fall back in previewPlainText.
        assertNull(NativeMcpToolWire.previewPlainText("hello"))
        assertNull(NativeMcpToolWire.previewPlainText("{api_key: secret}"))

        // 3. Dictation PCM chunk, WAV header, and ASR JSON extraction.
        val pcmCases = listOf(
            shortArrayOf(0, 0, 0, 0),
            shortArrayOf(0, 16384, -16384, 32767),
            shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, -1, 1, 1234, -5678),
            ShortArray(5000) { ((it * 997) % 65536 - 32768).toShort() },
        )
        val rmsSlot = DoubleArray(1)
        for (samples in pcmCases) {
            val ktLe = ByteArray(samples.size * 2)
            val rsLe = ByteArray(samples.size * 2)
            val (ktRms, ktLevel) = processPcmChunkKotlinReference(samples, samples.size, ktLe)
            val rsLevel = NativeMcpToolWire.processPcmChunk(samples, samples.size, rsLe, rmsSlot)
            assertTrue(rsLevel >= 0f)
            assertArrayEquals(ktLe, rsLe)
            assertEquals(ktRms, rmsSlot[0], 0.0)
            assertEquals(ktLevel, rsLevel, 0.0f)
        }
        for (size in listOf(0, 2, 3200, 1_920_000)) {
            assertArrayEquals(
                DictationRecorder.wavHeaderKotlin(size),
                NativeMcpToolWire.wavHeader(DictationRecorder.SAMPLE_RATE, 1, 16, size),
            )
        }
        val asrCases = listOf(
            """{"task":"transcribe","segments":[{"id":0}],"text":"  你好，世界 \u3000"}""",
            """{"text":"   "}""",
            """{"segments":[]}""",
        )
        for (raw in asrCases) {
            val expected = Dictation.extractTranscribedTextKotlin(raw)
            val actual = when (val o = NativeMcpToolWire.extractDictationText(raw)) {
                is NativeMcpToolWire.TextOutcome.Ready -> o.text
                NativeMcpToolWire.TextOutcome.Empty -> null
                null -> throw AssertionError("unexpected fallback for: $raw")
            }
            assertEquals(expected, actual)
        }
        assertNull(NativeMcpToolWire.extractDictationText("""{"text":null}"""))
        assertNull(NativeMcpToolWire.extractDictationText("""{"text":123}"""))
        assertNull(NativeMcpToolWire.extractDictationText("not json"))

        // 4. Base64 NO_WRAP encoding (UiTools & VirtualScreenTools screenshots).
        val b64Cases = listOf(
            ByteArray(0),
            "f".toByteArray(),
            "fo".toByteArray(),
            "foo".toByteArray(),
            "foob".toByteArray(),
            "fooba".toByteArray(),
            "foobar".toByteArray(),
            ByteArray(256) { it.toByte() },
            ByteArray(128 * 1024) { ((it * 31 + 17) and 0xFF).toByte() },
        )
        for (bytes in b64Cases) {
            assertEquals(
                Base64.getEncoder().encodeToString(bytes),
                NativeMcpToolWire.encodeBase64NoWrap(bytes),
            )
        }

        // 5. VirtualScreenTools status JSON encoding.
        val warnings = listOf(null, "", "普通警告", "含\"引号\"\\反斜杠\n换行\u0007控制符😀")
        for (warn in warnings) {
            assertEquals(
                VirtualScreenTools.encodeVirtualScreenStatusKotlin(
                    running = true,
                    displayId = 3,
                    width = 1080,
                    height = 1920,
                    previewVisible = false,
                    hasFrame = true,
                    rootAvailable = true,
                    warning = warn,
                ),
                NativeMcpToolWire.encodeVirtualScreenStatus(
                    running = true,
                    displayId = 3,
                    width = 1080,
                    height = 1920,
                    previewVisible = false,
                    hasFrame = true,
                    rootAvailable = true,
                    warning = warn,
                ),
            )
        }
    }
}

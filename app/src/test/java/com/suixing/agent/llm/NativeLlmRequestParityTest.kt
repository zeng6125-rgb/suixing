package com.suixing.agent.llm

import com.suixing.agent.core.JsonStreamingBody
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.WireStringParts
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.PROTOCOL_RESPONSES
import com.suixing.agent.data.Roles
import com.suixing.agent.tools.ToolSpec
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeLlmRequestParityTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun sampleTools(): List<ToolSpec> = listOf(
        // Missing type & properties -> exercises normalizedSchema()
        ToolSpec(
            name = "missing_schema",
            description = "desc \"quoted\"\nline",
            parameters = buildJsonObject {
                put("required", JsonArray(listOf(JsonPrimitive("x"))))
            },
        ),
        // Already normalized schema
        ToolSpec(
            name = "full_schema",
            description = "中文工具",
            parameters = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
            },
        ),
    )

    private fun sampleMessages(): List<ChatMessage> = listOf(
        ChatMessage.system(" \u00A0\u2007First system  "),
        ChatMessage.system("Second\u00A0system\u00A0\u202F "),
        ChatMessage.system("\u00A0\u2007\u202F"),
        ChatMessage.user("Look 中文😀", imagesBase64 = listOf("IMG_A", "IMG_B")),
        ChatMessage.user("   ", imageBase64 = "SINGLE_IMG"),
        ChatMessage.assistant(
            "",
            listOf(
                ToolCallRequest("call_1", "missing_schema", """ { "z": 1, "a": 2 } """),
                ToolCallRequest("call_2", "full_schema", "{broken"),
                ToolCallRequest("call_3", "full_schema", "[1,2]"),
            ),
        ),
        // Interleaved user message to exercise orderedToolResults
        ChatMessage.user("interleaved note"),
        ChatMessage.tool("call_1", "result 1\tline"),
        ChatMessage.tool("call_2", "result 2"),
        ChatMessage.tool("call_3", "result 3"),
        ChatMessage(role = "developer", text = "custom role"),
    )

    private fun sampleSettings(protocol: String): AppSettings = AppSettings(
        baseUrl = "https://example.test/v1",
        model = "model-x",
        protocol = protocol,
        sendTemperature = true,
        temperature = 0.6,
        sendTopP = true,
        topP = 1e-5f,
        maxTokens = 1024,
        reasoningEffort = "medium",
        retryOnFailure = false,
    )

    private fun kotlinReferenceBytes(
        client: LlmClient,
        settings: AppSettings,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
    ): Pair<ByteArray, Long> {
        val build = LlmClient::class.java.getDeclaredMethod(
            "buildRequestBody",
            AppSettings::class.java,
            List::class.java,
            List::class.java,
            String::class.java,
            WireStringParts::class.java,
        ).apply { isAccessible = true }
        val parts = WireStringParts()
        val dom = build.invoke(client, settings, messages, tools, settings.protocol, parts) as JsonObject
        val body = JsonStreamingBody(dom, parts, jsonMedia, EmptyCoroutineContext, ownDocument = true)
        val buf = Buffer()
        body.writeTo(buf)
        val bytes = buf.readByteArray()
        assertEquals(bytes.size.toLong(), body.contentLength())
        return bytes to body.characterLength
    }

    @Test
    fun `descriptor encodes header, flags, tool pool, multi-image and tool calls accurately`() {
        val client = LlmClient()
        val settings = sampleSettings(PROTOCOL_ANTHROPIC)
        val tools = sampleTools()
        val ordered = client.orderedToolResults(sampleMessages())

        val encoded = NativeLlmRequest.encodeDescriptor(
            settings = settings,
            orderedMessages = ordered,
            tools = tools,
            protocol = settings.protocol,
            context = EmptyCoroutineContext,
            serializeTool = { spec -> client.encodeToolRawJson(settings.protocol, spec) },
        )
        assertNotNull(encoded)
        encoded!!

        val buf = ByteBuffer.wrap(encoded.bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(NativeLlmRequest.MAGIC, buf.int)
        assertEquals(encoded.pool.size, buf.int)
        assertEquals(NativeLlmRequest.PROTO_ANTHROPIC, buf.get().toInt())
        val expectedFlags = NativeLlmRequest.FLAG_SEND_TEMPERATURE or
            NativeLlmRequest.FLAG_SEND_TOP_P or
            NativeLlmRequest.FLAG_HAS_REASONING_EFFORT
        assertEquals(expectedFlags, buf.get().toInt())
        assertEquals(0, buf.short.toInt())

        val modelIdx = buf.int
        assertEquals("model-x", encoded.pool[modelIdx])
        assertEquals(1024, buf.int)
        assertEquals("0.6", encoded.pool[buf.int])
        assertEquals(1e-5f.toString(), encoded.pool[buf.int])
        assertEquals("medium", encoded.pool[buf.int])
        assertEquals(tools.size, buf.int)
        assertEquals(ordered.size, buf.int)

        // Tool pool entries match raw JSON strings
        for (tool in tools) {
            val idx = buf.int
            assertEquals(client.encodeToolRawJson(PROTOCOL_ANTHROPIC, tool), encoded.pool[idx])
        }

        // Verify all messages decode cleanly and consume the entire buffer
        for (msg in ordered) {
            val roleKind = buf.get().toInt()
            val msgFlags = buf.get().toInt()
            assertEquals(0, buf.short.toInt())
            val roleIdx = buf.int
            val textIdx = buf.int
            val callIdIdx = buf.int
            val imgCount = buf.int
            val callCount = buf.int

            when (msg.role) {
                Roles.SYSTEM -> {
                    assertEquals(NativeLlmRequest.ROLE_SYSTEM, roleKind)
                    assertEquals(NativeLlmRequest.NONE_IDX, roleIdx)
                }
                Roles.USER -> {
                    assertEquals(NativeLlmRequest.ROLE_USER, roleKind)
                    assertEquals(NativeLlmRequest.NONE_IDX, roleIdx)
                }
                Roles.ASSISTANT -> {
                    assertEquals(NativeLlmRequest.ROLE_ASSISTANT, roleKind)
                    assertEquals(NativeLlmRequest.NONE_IDX, roleIdx)
                }
                Roles.TOOL -> {
                    assertEquals(NativeLlmRequest.ROLE_TOOL, roleKind)
                    assertEquals(NativeLlmRequest.NONE_IDX, roleIdx)
                }
                else -> {
                    assertEquals(NativeLlmRequest.ROLE_CUSTOM, roleKind)
                    assertEquals(msg.role, encoded.pool[roleIdx])
                }
            }
            if (msg.text.isNotEmpty()) {
                assertTrue(msgFlags and NativeLlmRequest.MSG_FLAG_TEXT_NON_EMPTY != 0)
                assertEquals(msg.text.isNotBlank(), msgFlags and NativeLlmRequest.MSG_FLAG_TEXT_NON_BLANK != 0)
                assertEquals(msg.text, encoded.pool[textIdx])
            } else {
                assertEquals(0, msgFlags and NativeLlmRequest.MSG_FLAG_TEXT_NON_EMPTY)
                assertEquals(NativeLlmRequest.NONE_IDX, textIdx)
            }
            if (msg.toolCallId != null) {
                assertTrue(msgFlags and NativeLlmRequest.MSG_FLAG_HAS_TOOL_CALL_ID != 0)
                assertEquals(msg.toolCallId, encoded.pool[callIdIdx])
            } else {
                assertEquals(0, msgFlags and NativeLlmRequest.MSG_FLAG_HAS_TOOL_CALL_ID)
                assertEquals(NativeLlmRequest.NONE_IDX, callIdIdx)
            }
            assertEquals(msg.imageCount, imgCount)
            val imgs = msg.allImages
            for (j in 0 until imgCount) {
                assertEquals(imgs[j], encoded.pool[buf.int])
            }
            assertEquals(msg.toolCalls.size, callCount)
            for (call in msg.toolCalls) {
                assertEquals(call.id, encoded.pool[buf.int])
                assertEquals(call.name, encoded.pool[buf.int])
                assertEquals(call.arguments, encoded.pool[buf.int])
            }
        }
        assertEquals("descriptor must have no trailing bytes", 0, buf.remaining())
    }

    @Test
    fun `tool schema raw JSON cache preserves normalizedSchema and identity caching across all protocols`() {
        val client = LlmClient()
        val spec = sampleTools().first()

        val openai1 = client.encodeToolRawJson(PROTOCOL_OPENAI, spec)
        val openai2 = client.encodeToolRawJson(PROTOCOL_OPENAI, spec)
        assertSame("same ToolSpec instance must hit raw JSON cache", openai1, openai2)
        assertTrue(openai1.contains(""""type":"object""""))
        assertTrue(openai1.contains(""""properties":{}"""))
        assertTrue(openai1.contains(""""required":["x"]"""))

        val anthropic1 = client.encodeToolRawJson(PROTOCOL_ANTHROPIC, spec)
        val anthropic2 = client.encodeToolRawJson(PROTOCOL_ANTHROPIC, spec)
        assertSame(anthropic1, anthropic2)
        assertTrue(anthropic1.contains(""""input_schema":"""))
        assertNotEquals(openai1, anthropic1)

        val responses1 = client.encodeToolRawJson(PROTOCOL_RESPONSES, spec)
        val responses2 = client.encodeToolRawJson(PROTOCOL_RESPONSES, spec)
        assertSame(responses1, responses2)
        assertTrue(responses1.startsWith("""{"type":"function","name":"missing_schema""""))
        assertNotEquals(openai1, responses1)
    }

    @Test
    fun `orderedToolResults groups tool results beside calls and avoids allocation when already ordered`() {
        val client = LlmClient()
        val alreadyOrdered = listOf(
            ChatMessage.user("hi"),
            ChatMessage.assistant("", listOf(ToolCallRequest("c1", "echo", "{}"))),
            ChatMessage.tool("c1", "ok"),
            ChatMessage.user("next"),
        )
        assertSame(alreadyOrdered, client.orderedToolResults(alreadyOrdered))

        val reordered = client.orderedToolResults(sampleMessages())
        val assistantIdx = reordered.indexOfFirst { it.role == Roles.ASSISTANT }
        assertEquals(listOf("call_1", "call_2", "call_3"), listOf(
            reordered[assistantIdx + 1].toolCallId,
            reordered[assistantIdx + 2].toolCallId,
            reordered[assistantIdx + 3].toolCallId,
        ))
        assertEquals("interleaved note", reordered[assistantIdx + 4].text)
    }

    @Test
    fun `cancelled coroutine context aborts descriptor encoding with IOException`() {
        val client = LlmClient()
        val cancelledJob = Job().apply { cancel() }
        try {
            NativeLlmRequest.encodeDescriptor(
                settings = sampleSettings(PROTOCOL_OPENAI),
                orderedMessages = sampleMessages(),
                tools = sampleTools(),
                protocol = PROTOCOL_OPENAI,
                context = cancelledJob,
                serializeTool = { client.encodeToolRawJson(PROTOCOL_OPENAI, it) },
            )
            fail("Expected IOException on cancelled coroutine context")
        } catch (_: IOException) {
            // Expected cancellation wrapped in IOException by ensureIoActive()
        }
    }

    @Test
    fun `fallback parity when NativeCore is unavailable matches buildRequestBody across all 3 protocols`() = runBlocking {
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            for (protocol in listOf(PROTOCOL_OPENAI, PROTOCOL_ANTHROPIC, PROTOCOL_RESPONSES)) {
                val settings = sampleSettings(protocol)
                val messages = sampleMessages()
                val tools = sampleTools()

                val prepared = NativeLlmRequest.prepare(
                    settings = settings,
                    messages = messages,
                    tools = tools,
                    protocol = protocol,
                    mediaType = jsonMedia,
                    context = EmptyCoroutineContext,
                    orderedMessages = { LlmClient().orderedToolResults(it) },
                    serializeTool = { LlmClient().encodeToolRawJson(protocol, it) },
                )
                assertNull("NativeLlmRequest.prepare must return null when NativeCore is unavailable", prepared)

                var captured: ByteArray? = null
                val http = OkHttpClient.Builder().addInterceptor { chain ->
                    val buf = Buffer()
                    chain.request().body!!.writeTo(buf)
                    captured = buf.readByteArray()
                    val sse = when (protocol) {
                        PROTOCOL_ANTHROPIC -> "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"
                        PROTOCOL_RESPONSES -> "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{}}\n\n"
                        else -> "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }.build()
                try {
                    val client = LlmClient(http)
                    val (expectedBytes, _) = kotlinReferenceBytes(client, settings, messages, tools)
                    client.complete(settings, messages, tools)
                    assertNotNull(captured)
                    assertEquals(
                        "fallback body mismatch for protocol=$protocol",
                        String(expectedBytes, Charsets.UTF_8),
                        String(captured!!, Charsets.UTF_8),
                    )
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `kotlin system trimming trims boundary NBSP and omits NBSP-only system messages`() {
        val client = LlmClient()
        for (protocol in listOf(PROTOCOL_ANTHROPIC, PROTOCOL_RESPONSES)) {
            val settings = sampleSettings(protocol)
            val (onlyNbspBytes, _) = kotlinReferenceBytes(
                client,
                settings,
                listOf(
                    ChatMessage.system("\u00A0\u2007\u202F"),
                    ChatMessage.user("hello"),
                ),
                emptyList(),
            )
            val onlyNbspJson = String(onlyNbspBytes, Charsets.UTF_8)
            val fieldName = if (protocol == PROTOCOL_ANTHROPIC) "\"system\":" else "\"instructions\":"
            assertTrue("NBSP-only system must be omitted for $protocol: $onlyNbspJson", !onlyNbspJson.contains(fieldName))

            val (boundaryBytes, _) = kotlinReferenceBytes(
                client,
                settings,
                listOf(
                    ChatMessage.system("\u00A0\u2007alpha\u00A0beta\u202F\u00A0"),
                    ChatMessage.user("hello"),
                ),
                emptyList(),
            )
            val boundaryJson = String(boundaryBytes, Charsets.UTF_8)
            assertTrue(
                "boundary NBSP/2007/202F must be trimmed while interior NBSP stays: $boundaryJson",
                boundaryJson.contains("${fieldName}\"alpha\u00A0beta\""),
            )
        }
    }

    @Test
    fun `native and kotlin produce byte-identical output and lengths across all 3 protocols`() {
        assumeTrue("Native library is unavailable on host JVM", NativeCore.available)
        val client = LlmClient()
        val messages = sampleMessages()
        val tools = sampleTools()

        for (protocol in listOf(PROTOCOL_OPENAI, PROTOCOL_ANTHROPIC, PROTOCOL_RESPONSES)) {
            val settings = sampleSettings(protocol)
            val (expectedBytes, expectedChars) = kotlinReferenceBytes(client, settings, messages, tools)
            val nativeBody = NativeLlmRequest.prepare(
                settings = settings,
                messages = messages,
                tools = tools,
                protocol = protocol,
                mediaType = jsonMedia,
                context = EmptyCoroutineContext,
                orderedMessages = client::orderedToolResults,
                serializeTool = { client.encodeToolRawJson(protocol, it) },
            )
            assertNotNull("native body expected for $protocol", nativeBody)
            nativeBody!!
            assertEquals(expectedBytes.size.toLong(), nativeBody.contentLength())
            assertEquals(expectedChars, nativeBody.characterLength)

            // Verify repeatable writes (retries)
            repeat(2) {
                val buf = Buffer()
                nativeBody.writeTo(buf)
                assertEquals(
                    String(expectedBytes, Charsets.UTF_8),
                    buf.readUtf8(),
                )
            }
        }
    }
}

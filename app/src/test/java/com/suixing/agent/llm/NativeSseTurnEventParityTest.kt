package com.suixing.agent.llm

import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.PROTOCOL_RESPONSES
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSseTurnEventParityTest {

    private fun putOptString(buf: ByteBuffer, value: String?) {
        if (value == null) {
            buf.putInt(-1)
            return
        }
        buf.putInt(value.length)
        for (ch in value) buf.putChar(ch)
    }

    private fun encodeTurnEvent(
        text: String? = null,
        reasoning: String? = null,
        stopIfNull: Boolean = false,
        calls: List<NativeTurnCall> = emptyList(),
        finishReason: String? = null,
        finishByTools: Boolean = false,
        usage: Usage? = null,
        mergeUsage: Boolean = false,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
        var mask = 0
        if (stopIfNull) mask = mask or 1
        if (finishReason != null) mask = mask or 2
        if (finishByTools) mask = mask or 4
        if (usage != null) mask = mask or 8
        if (mergeUsage) mask = mask or 16
        buf.putInt(mask)
        putOptString(buf, text)
        putOptString(buf, reasoning)
        buf.putInt(calls.size)
        for (call in calls) {
            buf.putInt(call.mode)
            buf.putInt(call.index)
            putOptString(buf, call.itemId)
            putOptString(buf, call.id)
            putOptString(buf, call.name)
            putOptString(buf, call.arguments)
        }
        if (finishReason != null) putOptString(buf, finishReason)
        if (usage != null) {
            buf.putInt(usage.promptTokens)
            buf.putInt(usage.completionTokens)
            buf.putInt(usage.reasoningTokens)
            buf.putInt(usage.cachedTokens)
        }
        buf.flip()
        return buf
    }

    @Test
    fun `openai tool call finish reason and usage turn events match json chunk parity`() {
        val jsonChunks = listOf(
            """{"choices":[{"delta":{"reasoning_content":"想一下🙂","tool_calls":[{"index":0,"id":"c1","function":{"name":"edit_file","arguments":"{\"path\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"name":"","arguments":"\"中文.kt\"}"}}]},"finish_reason":"tool_calls"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":45,"prompt_tokens_details":{"cached_tokens":80},"completion_tokens_details":{"reasoning_tokens":15}}}""",
        )
        val expected = LlmClient.StreamTurn(PROTOCOL_OPENAI)
        val expectedText = StringBuilder()
        val expectedReason = StringBuilder()
        for (raw in jsonChunks) {
            expected.accept(
                Json.parseToJsonElement(raw).jsonObject,
                { expectedText.append(it) },
                { expectedReason.append(it) },
            )
        }

        val actual = LlmClient.StreamTurn(PROTOCOL_OPENAI)
        val actualText = StringBuilder()
        val actualReason = StringBuilder()
        val nativeEvents = listOf(
            encodeTurnEvent(
                reasoning = "想一下🙂",
                calls = listOf(NativeTurnCall(0, 0, null, "c1", "edit_file", """{"path":""")),
            ),
            encodeTurnEvent(
                calls = listOf(NativeTurnCall(0, 0, null, "", "", """"中文.kt"}""")),
                finishReason = "tool_calls",
            ),
            encodeTurnEvent(
                usage = Usage(promptTokens = 120, completionTokens = 45, reasoningTokens = 15, cachedTokens = 80),
            ),
        )
        for (wire in nativeEvents) {
            val event = NativeSseStream.decodeTurnEventPayload(wire)
            assertEquals(0, wire.remaining())
            actual.acceptTurnEvent(event, { actualText.append(it) }, { actualReason.append(it) })
        }

        assertEquals(expected.toTurn(), actual.toTurn())
        assertEquals(expectedText.toString(), actualText.toString())
        assertEquals(expectedReason.toString(), actualReason.toString())
    }

    @Test
    fun `anthropic message_start tool_use message_delta usage merge and message_stop match json parity`() {
        val jsonChunks = listOf(
            """{"type":"message_start","message":{"usage":{"input_tokens":300,"cache_read_input_tokens":100}}}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"run_shell","input":{}}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"cmd\":\"echo 你好\"}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":77,"output_tokens_details":{"thinking_tokens":19}}}""",
            """{"type":"message_stop"}""",
        )
        val expected = LlmClient.StreamTurn(PROTOCOL_ANTHROPIC)
        for (raw in jsonChunks) {
            expected.accept(Json.parseToJsonElement(raw).jsonObject, {}, {})
        }

        val actual = LlmClient.StreamTurn(PROTOCOL_ANTHROPIC)
        val nativeEvents = listOf(
            encodeTurnEvent(usage = Usage(promptTokens = 300, cachedTokens = 100)),
            encodeTurnEvent(calls = listOf(NativeTurnCall(0, 1, null, "toolu_1", "run_shell", null))),
            encodeTurnEvent(calls = listOf(NativeTurnCall(0, 1, null, null, null, """{"cmd":"echo 你好"}"""))),
            encodeTurnEvent(
                finishReason = "tool_calls",
                usage = Usage(completionTokens = 77, reasoningTokens = 19),
                mergeUsage = true,
            ),
            encodeTurnEvent(stopIfNull = true),
        )
        for (wire in nativeEvents) {
            val event = NativeSseStream.decodeTurnEventPayload(wire)
            assertEquals(0, wire.remaining())
            actual.acceptTurnEvent(event, {}, {})
        }

        assertEquals(expected.toTurn(), actual.toTurn())
        assertEquals(Usage(300, 77, 19, 100), actual.toTurn().usage)
        assertEquals("tool_calls", actual.toTurn().finishReason)
    }

    @Test
    fun `responses function_call completed and incomplete turn events match json parity`() {
        val completedChunks = listOf(
            """{"type":"response.output_item.added","item":{"type":"function_call","id":"item_1","call_id":"call_9","name":"search","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item_1","delta":"{\"q\":\"🚀\"}"}""",
            """{"type":"response.completed","response":{"usage":{"input_tokens":50,"output_tokens":20}}}""",
        )
        val expectedCompleted = LlmClient.StreamTurn(PROTOCOL_RESPONSES)
        for (raw in completedChunks) {
            expectedCompleted.accept(Json.parseToJsonElement(raw).jsonObject, {}, {})
        }

        val actualCompleted = LlmClient.StreamTurn(PROTOCOL_RESPONSES)
        for (wire in listOf(
            encodeTurnEvent(calls = listOf(NativeTurnCall(1, 0, "item_1", "call_9", "search", ""))),
            encodeTurnEvent(calls = listOf(NativeTurnCall(2, 0, "item_1", null, null, """{"q":"🚀"}"""))),
            encodeTurnEvent(finishByTools = true, usage = Usage(promptTokens = 50, completionTokens = 20)),
        )) {
            val event = NativeSseStream.decodeTurnEventPayload(wire)
            assertEquals(0, wire.remaining())
            actualCompleted.acceptTurnEvent(event, {}, {})
        }
        assertEquals(expectedCompleted.toTurn(), actualCompleted.toTurn())
        assertEquals("tool_calls", actualCompleted.toTurn().finishReason)

        // Plain completed without tool calls resolves to "stop", incomplete maps max_output_tokens -> "length".
        val plain = LlmClient.StreamTurn(PROTOCOL_RESPONSES)
        plain.acceptTurnEvent(NativeSseStream.decodeTurnEventPayload(encodeTurnEvent(finishByTools = true)), {}, {})
        assertEquals("stop", plain.toTurn().finishReason)

        val incomplete = LlmClient.StreamTurn(PROTOCOL_RESPONSES)
        incomplete.acceptTurnEvent(
            NativeSseStream.decodeTurnEventPayload(encodeTurnEvent(finishReason = "length")),
            {},
            {},
        )
        assertEquals("length", incomplete.toTurn().finishReason)
    }
}

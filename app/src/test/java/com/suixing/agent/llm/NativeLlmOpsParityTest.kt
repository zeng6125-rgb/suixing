package com.suixing.agent.llm

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.PROTOCOL_RESPONSES
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeLlmOpsParityTest {

    private fun endpointCases(): List<Pair<String, String>> = listOf(
        "" to PROTOCOL_OPENAI,
        "   ///  " to PROTOCOL_ANTHROPIC,
        "\u00A0https://api.example.com/\u3000" to PROTOCOL_OPENAI,
        "https://api.example.com/v1/" to PROTOCOL_OPENAI,
        "https://api.example.com/v1/chat/completions/" to PROTOCOL_OPENAI,
        "https://api.example.com/v1" to PROTOCOL_ANTHROPIC,
        "https://api.example.com" to PROTOCOL_ANTHROPIC,
        "https://api.example.com/v1/messages//" to PROTOCOL_ANTHROPIC,
        "https://api.example.com/v1/" to PROTOCOL_RESPONSES,
        "https://api.example.com/responses" to PROTOCOL_RESPONSES,
        "https://api.example.com/models/" to PROTOCOL_OPENAI,
        "https://api.example.com/\uD800bad/" to PROTOCOL_OPENAI,
    )

    private fun httpCases(): List<Pair<Int, String>> = listOf(
        400 to """{"error":{"message":"bad schema","param":"tools","code":"11129"}}""",
        401 to "   ",
        403 to """{"detail":"region blocked"}""",
        404 to "<html>\n  404\tNot   Found  </html>",
        408 to """{"message":"\uD83D\uDE00 timeout"}""",
        413 to "payload too large",
        429 to """{"msg":"rate limit"}""",
        503 to "<html>\uD800broken</html>",
        418 to "teapot",
    )

    @Test
    fun `kotlin fallback and unlinked guard preserve endpoint and friendly http formatting`() {
        val client = LlmClient()
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeLlmOps.resolveEndpoint("https://api.example.com/v1", PROTOCOL_OPENAI, models = false))
            assertNull(NativeLlmOps.friendlyHttp(429, "limit"))

            assertEquals(
                "https://api.example.com/v1/messages",
                client.endpoint("https://api.example.com/v1/", PROTOCOL_ANTHROPIC),
            )
            assertEquals(
                "https://api.example.com/v1/models",
                client.modelsEndpoint("https://api.example.com/v1/messages", PROTOCOL_ANTHROPIC),
            )
            assertEquals(
                "API Key 不对或已失效（HTTP 401）",
                friendlyHttp(401, "  "),
            )
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin agree across endpoint resolution and friendly http errors`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val client = LlmClient()
        val epCases = endpointCases()
        val httpSamples = httpCases()

        val nativeEndpoints = epCases.map { (url, proto) -> runCatching { client.endpoint(url, proto) } }
        val nativeModels = epCases.map { (url, proto) -> runCatching { client.modelsEndpoint(url, proto) } }
        val nativeFriendly = httpSamples.map { (code, body) -> friendlyHttp(code, body) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            epCases.forEachIndexed { idx, (url, proto) ->
                val actualEp = runCatching { client.endpoint(url, proto) }
                assertEquals(nativeEndpoints[idx].isSuccess, actualEp.isSuccess)
                assertEquals(nativeEndpoints[idx].getOrNull(), actualEp.getOrNull())
                assertEquals(
                    nativeEndpoints[idx].exceptionOrNull()?.message,
                    actualEp.exceptionOrNull()?.message,
                )

                val actualMod = runCatching { client.modelsEndpoint(url, proto) }
                assertEquals(nativeModels[idx].isSuccess, actualMod.isSuccess)
                assertEquals(nativeModels[idx].getOrNull(), actualMod.getOrNull())
                assertEquals(
                    nativeModels[idx].exceptionOrNull()?.message,
                    actualMod.exceptionOrNull()?.message,
                )
            }
            httpSamples.forEachIndexed { idx, (code, body) ->
                assertEquals("friendlyHttp mismatch at $idx", nativeFriendly[idx], friendlyHttp(code, body))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

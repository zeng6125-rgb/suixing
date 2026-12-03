package com.suixing.agent.ui.settings

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.NativeDomainRules
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeModelWindowParityTest {

    private fun tokenInputs() = listOf(
        "",
        "   ",
        "0",
        "-0",
        "-1",
        "128000",
        "128k",
        "128K",
        " 1.5 k ",
        "1.001k",
        "131.072k",
        "1m",
        "1M",
        "1.5m",
        "9999k",
        "9999.001k",
        "10m",
        "1e3",
        "1dk",
        "0x1p3",
        "k",
        "m",
        "abc",
        "1.2.3",
        "\u3000128k\u3000",
    )

    private fun modelInputs() = listOf(
        "",
        "   ",
        "claude-3-7-sonnet",
        "Gemini-2.5-Pro",
        "deepseek-chat",
        "gpt-4o",
        "gpt-5",
        "o1-preview",
        "o3-mini",
        "o4-mini",
        "Qwen3.8-Flash",
        "GLM-4.5",
        "kimi-k2",
        "moonshot-v1-128k",
        "llama-3.3-70b",
        "mistral-large",
        "claude-gpt-4-gemini",
        "gpt-4-gemini",
        "custom-local-model",
        "\u212Aimi",
    )

    @Test
    fun `kotlin fallback and domain guard match token parsing and family suggestions`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(NativeDomainRules.WINDOW_FALLBACK, NativeDomainRules.parseWindowTokens("128k"))
            assertEquals(NativeDomainRules.WINDOW_FALLBACK, NativeDomainRules.suggestedContextWindow("claude"))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertEquals(NativeDomainRules.WINDOW_FALLBACK, NativeDomainRules.parseWindowTokens("128k"))
                assertEquals(NativeDomainRules.WINDOW_FALLBACK, NativeDomainRules.suggestedContextWindow("claude"))
            }

            assertEquals(128_000, parseWindowTokens("128k"))
            assertEquals(1_001, parseWindowTokens("1.001k"))
            assertEquals(9_999_000, parseWindowTokens("9999k"))
            assertNull(parseWindowTokens("9999.001k"))
            assertNull(parseWindowTokens("-1"))
            assertEquals(0, parseWindowTokens("-0"))
            assertEquals(200_000, suggestedContextWindow("claude-gpt-4-gemini"))
            assertEquals(1_000_000, suggestedContextWindow("gpt-4-gemini"))
            assertNull(suggestedContextWindow("unknown-model"))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin window parser and suggestions match across edge cases`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val tokens = tokenInputs()
        val models = modelInputs()
        val nativeTokens = tokens.map(::parseWindowTokens)
        val nativeModels = models.map(::suggestedContextWindow)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            tokens.forEachIndexed { idx, raw ->
                assertEquals("parseWindowTokens($raw)", parseWindowTokens(raw), nativeTokens[idx])
            }
            models.forEachIndexed { idx, model ->
                assertEquals(
                    "suggestedContextWindow($model)",
                    suggestedContextWindow(model),
                    nativeModels[idx],
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

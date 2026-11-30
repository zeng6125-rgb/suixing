package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeUsageAggregationWallParityTest {

    @Test
    fun `native and kotlin foldTotals produce identical wallElapsedMs and run watermarks`() {
        assumeTrue("Native usage aggregation library is unavailable", NativeCore.available)
        val initial = ChatTotals(
            turns = 1,
            steps = 1,
            promptTokens = 50,
            completionTokens = 10,
            elapsedMs = 100,
            firstTokenMs = 20,
            longestTurnTokens = 60,
            trailingRunId = "run-0",
            trailingRunPromptTokens = 50,
            trailingRunCompletionTokens = 10,
            wallElapsedMs = 400,
            trailingRunRequestMs = 100,
            trailingRunWallMs = 400,
        )
        val messages = listOf(
            StoredMessage(id = "a0b", role = Roles.ASSISTANT, runId = "run-0", elapsedMs = 25, runElapsedMs = 425),
            StoredMessage(id = "u1", role = Roles.USER, text = "hi"),
            StoredMessage(id = "a1", role = Roles.ASSISTANT, runId = "run-1", promptTokens = 100, completionTokens = 20, elapsedMs = 50, firstTokenMs = 10),
            StoredMessage(id = "t1", role = Roles.TOOL, runId = "run-1"),
            StoredMessage(id = "s1", role = Roles.USER, text = "steer", steer = true, runId = "run-1"),
            StoredMessage(id = "a1b", role = Roles.ASSISTANT, runId = "run-1", promptTokens = 150, completionTokens = 30, elapsedMs = 70, runElapsedMs = 950),
            StoredMessage(id = "u2", role = Roles.USER, text = "next"),
            StoredMessage(id = "a2", role = Roles.ASSISTANT, elapsedMs = 40, runElapsedMs = 1200),
        )
        val nativeDefault = foldTotals(messages)
        val nativeIncremental = foldTotals(messages, initial)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(foldTotals(messages), nativeDefault)
            assertEquals(foldTotals(messages, initial), nativeIncremental)
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

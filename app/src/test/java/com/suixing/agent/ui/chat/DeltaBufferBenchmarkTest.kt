package com.suixing.agent.ui.chat

import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

class DeltaBufferBenchmarkTest {
    @Test
    fun `append then publish one four and sixteen streaming chunks`() {
        for (chunks in intArrayOf(1, 4, 16)) {
            val buffer = DeltaBuffer()
            val text = "流式回答の一段内容 ${"a".repeat(32)}"
            val reasoning = "推理片段"
            val expected = text.repeat(chunks) to reasoning.repeat(chunks)
            fun publish() = buffer.locked {
                repeat(chunks) { buffer.append("chat", text, reasoning) }
                buffer.take("chat")
            }
            assertEquals(expected, publish())

            val iterations = 5_000
            val checksum = measureJvmBatches("delta-buffer chunks=$chunks", iterations) {
                val (visible, thought) = publish()
                visible.length + thought.length + visible.last().code + thought.last().code
            }
            val expectedValue = expected.first.length + expected.second.length + text.last().code + reasoning.last().code
            assertEquals(expectedValue.toLong() * iterations * 19, checksum)
        }
    }
}

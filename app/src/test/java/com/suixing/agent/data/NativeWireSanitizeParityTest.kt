package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeWireSanitizeParityTest {

    private fun user(id: String) = StoredMessage(id = id, role = Roles.USER, text = id)
    private fun ask(id: String) = StoredMessage(id = id, role = Roles.ASSISTANT, text = id)
    private fun call(id: String, vararg callIds: String) = StoredMessage(
        id = id,
        role = Roles.ASSISTANT,
        text = "",
        toolCalls = callIds.map { StoredToolCall(id = it, name = "read_file", arguments = "{}") },
    )
    private fun result(id: String, callId: String?) = StoredMessage(
        id = id,
        role = Roles.TOOL,
        text = id,
        toolCallId = callId,
        toolName = "read_file",
    )

    private fun sampleConversations(): List<List<StoredMessage>> = listOf(
        emptyList(),
        listOf(user("u1"), ask("a1"), user("u2")),
        listOf(user("u1"), call("a1", "c1"), result("t1", "c1"), ask("a2")),
        listOf(user("u1"), call("a1", "c1", "c2"), result("t1", "c1")),
        listOf(user("u1"), result("t1", null), result("t2", "missing"), ask("a1")),
        listOf(
            call("a1", "c1", "c2"),
            result("t1", "c1"),
            user("steer"),
            result("dup", "c1"),
            ask("plain"),
            result("t2", "c2"),
            result("orphan", "absent"),
        ),
        listOf(
            call("a1", "c1", "c2"),
            result("t1", "c1"),
            call("a2", "c2"),
            result("t2", "c2"),
        ),
        listOf(call("dupDeclared", "c1", "c1"), result("t1", "c1")),
    )

    @Test
    fun `kotlin fallback and unlinked native guard match pairing semantics`() {
        val realAvailable = NativeCore.available
        val samples = sampleConversations()
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeWireSanitize.sanitize(samples[2]))
            for (conv in samples) {
                val expected = WireSanitize.apply(conv).map { it.id }
                if (!realAvailable) {
                    every { NativeCore.available } returns true
                    assertEquals(expected, WireSanitize.apply(conv).map { it.id })
                    every { NativeCore.available } returns false
                }
            }
            val plain = samples[1]
            assertSame(plain, WireSanitize.apply(plain))
            assertEquals(listOf("a1", "t1", "steer", "plain", "t2"), WireSanitize.apply(samples[5]).map { it.id })
            assertEquals(emptyList<String>(), WireSanitize.apply(samples[7]).map { it.id })
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin wire sanitize preserve identical kept sequences`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val samples = sampleConversations()
        val nativeIds = samples.map { conv -> WireSanitize.apply(conv).map { it.id } }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            samples.forEachIndexed { idx, conv ->
                assertEquals(
                    "sample[$idx]",
                    WireSanitize.apply(conv).map { it.id },
                    nativeIds[idx],
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

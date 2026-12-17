package com.suixing.agent.agent

import com.suixing.agent.data.AppSettings
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteerOrderTest {
    @Test fun reorderChangesTheNextBatchWithoutPromotingOtherMessages() {
        val settings = AppSettings()
        val host = AgentRunHost(
            llm = mockk(), goals = null, goalTools = null, childConfig = null, approvalSourceTitle = null,
            childStates = MutableStateFlow(emptyMap()), subagentReadyChats = MutableStateFlow(emptySet()),
            isLive = { _, _ -> true }, publishState = { _, _ -> }, onCompleted = {},
        )
        val run = AgentRun(host, "chat", "title", settings, "parent")
        for (id in listOf("a", "b", "c", "d")) {
            assertTrue(run.steer(id, id, immediate = id == "c" || id == "d"))
        }
        assertTrue(run.swapSteers("a", "b"))
        assertTrue(run.swapSteers("c", "d"))
        assertFalse(run.swapSteers("c", "b"))
        val delivered = mutableListOf<String>()
        fun drain() = run.drainSteering(mutableListOf(), mutableListOf(), {
            if (it is AgentEvent.Steered) delivered += it.id
        }, settings)
        assertEquals(2, drain())
        assertEquals(listOf("d", "c"), delivered)
        assertFalse(run.swapSteers("d", "c"))
        assertEquals(2, drain())
        assertEquals(listOf("d", "c", "b", "a"), delivered)
    }
}

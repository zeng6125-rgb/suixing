package com.suixing.agent.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWakeLockPolicyTest {
    @Test
    fun `holds wakelock when an active run is not waiting on approval`() {
        assertTrue(shouldHoldRunWakeLock(setOf("chat-1"), emptySet(), inStartupGrace = false))
    }

    @Test
    fun `releases wakelock when the only active run is parked on user approval`() {
        assertFalse(shouldHoldRunWakeLock(setOf("chat-1"), setOf("chat-1"), inStartupGrace = false))
    }

    @Test
    fun `keeps wakelock when multiple runs exist and at least one is not parked`() {
        assertTrue(shouldHoldRunWakeLock(setOf("chat-1", "chat-2"), setOf("chat-1"), inStartupGrace = false))
    }

    @Test
    fun `releases wakelock when every active run is parked on user approval`() {
        assertFalse(shouldHoldRunWakeLock(setOf("chat-1", "chat-2"), setOf("chat-1", "chat-2"), inStartupGrace = true))
    }

    @Test
    fun `holds wakelock only during startup grace when no runs are registered yet`() {
        assertTrue(shouldHoldRunWakeLock(emptySet(), emptySet(), inStartupGrace = true))
        assertFalse(shouldHoldRunWakeLock(emptySet(), emptySet(), inStartupGrace = false))
    }
}

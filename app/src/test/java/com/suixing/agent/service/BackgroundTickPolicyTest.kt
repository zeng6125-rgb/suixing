package com.suixing.agent.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundTickPolicyTest {
    @Test
    fun `touchFxTickMode runs active while lit or session or driving run exists`() {
        assertEquals(
            TouchFxTickMode.Active,
            touchFxTickMode(
                lit = true,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = true,
                edgeAlpha = 0f,
                hasTransientEffects = false,
                releaseFailed = false,
            ),
        )
        assertEquals(
            TouchFxTickMode.Active,
            touchFxTickMode(
                lit = false,
                hasSession = true,
                hasActiveDrivingRun = false,
                windowUp = false,
                edgeAlpha = 0f,
                hasTransientEffects = false,
                releaseFailed = false,
            ),
        )
        assertEquals(
            TouchFxTickMode.Active,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = true,
                windowUp = true,
                edgeAlpha = 0f,
                hasTransientEffects = false,
                releaseFailed = false,
            ),
        )
    }

    @Test
    fun `touchFxTickMode settles only while window still has pending fade, transient fx, or release failure`() {
        assertEquals(
            TouchFxTickMode.Settle,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = true,
                edgeAlpha = 0.25f,
                hasTransientEffects = false,
                releaseFailed = false,
            ),
        )
        assertEquals(
            TouchFxTickMode.Settle,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = true,
                edgeAlpha = 0f,
                hasTransientEffects = true,
                releaseFailed = false,
            ),
        )
        assertEquals(
            TouchFxTickMode.Settle,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = true,
                edgeAlpha = 0f,
                hasTransientEffects = false,
                releaseFailed = true,
            ),
        )
    }

    @Test
    fun `touchFxTickMode stops completely when window is up but idle`() {
        assertEquals(
            TouchFxTickMode.Stop,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = true,
                edgeAlpha = 0f,
                hasTransientEffects = false,
                releaseFailed = false,
            ),
        )
        assertEquals(
            TouchFxTickMode.Stop,
            touchFxTickMode(
                lit = false,
                hasSession = false,
                hasActiveDrivingRun = false,
                windowUp = false,
                edgeAlpha = 0.5f,
                hasTransientEffects = true,
                releaseFailed = false,
            ),
        )
    }

    @Test
    fun `shouldEmitTouchFxHeartbeat suppresses idle trace writes after fade-out`() {
        assertTrue(
            shouldEmitTouchFxHeartbeat(
                target = 0f,
                lastTarget = 1f,
                session = false,
                alpha = 0f,
                runningCount = 0,
                elapsedSinceLastMs = 100L,
            ),
        )
        assertFalse(
            shouldEmitTouchFxHeartbeat(
                target = 0f,
                lastTarget = 0f,
                session = false,
                alpha = 0f,
                runningCount = 0,
                elapsedSinceLastMs = 60_000L,
            ),
        )
        assertTrue(
            shouldEmitTouchFxHeartbeat(
                target = 1f,
                lastTarget = 1f,
                session = true,
                alpha = 0.9f,
                runningCount = 1,
                elapsedSinceLastMs = FX_LIGHT_TRACE_MS,
            ),
        )
    }
}

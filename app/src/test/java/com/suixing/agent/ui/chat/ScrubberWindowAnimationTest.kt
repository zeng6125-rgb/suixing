package com.suixing.agent.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrubberWindowAnimationTest {
    @Test fun `a newer reading window enters from below then glides up to center`() = runBlocking {
        assertIncomingShift(20, 21, 11f)
    }

    @Test fun `an older reading window enters from above then glides down to center`() = runBlocking {
        assertIncomingShift(20, 19, -11f)
    }

    @Test fun `another forward window accumulates monotonically without sawtoothing`() = runBlocking {
        assertContinuousShift(11f)
    }

    @Test fun `a reversed window cancels in-flight offset and settles cleanly`() = runBlocking {
        assertContinuousShift(-11f)
    }

    private suspend fun assertContinuousShift(nextShift: Float) = kotlinx.coroutines.coroutineScope {
        val clock = BroadcastFrameClock()
        val nudge = Animatable(0f)
        val velocity = floatArrayOf(0f)
        val maxExtent = 16.5f
        var frame = 0L
        val first = launch(clock, start = CoroutineStart.UNDISPATCHED) {
            animateScrubberNudge(nudge, 11f, maxExtent, velocity)
        }
        repeat(5) {
            frame += 16_000_000L
            clock.sendFrame(frame)
            yield()
        }
        assertTrue("the next window arrives during the previous entry", first.isActive)
        val position = nudge.value
        val speed = velocity[0]
        assertTrue("the first entry has left its starting position", position < 11f)
        assertTrue("the first entry is still moving", speed != 0f)
        first.cancelAndJoin()
        val expectedCombined = combineScrubberNudge(position, nextShift, maxExtent)
        val next = launch(clock, start = CoroutineStart.UNDISPATCHED) {
            animateScrubberNudge(nudge, nextShift, maxExtent, velocity)
        }
        try {
            assertEquals("changing windows must combine monotonically with in-flight offset",
                expectedCombined, nudge.value, 0.001f)
            assertEquals("changing windows must retain the sampled speed", speed, velocity[0], 0.001f)
            repeat(120) {
                if (next.isActive) {
                    frame += 16_000_000L
                    clock.sendFrame(frame)
                    yield()
                }
            }
            assertFalse("continuous window entries must settle", next.isActive)
            assertEquals(0f, nudge.value, 0.001f)
            assertEquals(0f, velocity[0], 0.001f)
        } finally {
            next.cancelAndJoin()
        }
    }

    private suspend fun assertIncomingShift(previousTurn: Int, nextTurn: Int, expectedOffset: Float) =
        kotlinx.coroutines.coroutineScope {
            val previous = scrubberWindow(40, previousTurn, 40).first
            val current = scrubberWindow(40, nextTurn, 40).first
            assertTrue(scrubberNudgeNeeded(previous, current, -1, false))
            val shift = scrubberWindowNudgeShift(previous, current, 11f, -1, false)
            val clock = BroadcastFrameClock()
            val nudge = Animatable(0f)
            val velocity = floatArrayOf(0f)
            val animation = launch(clock, start = CoroutineStart.UNDISPATCHED) {
                animateScrubberNudge(nudge, shift, 16.5f, velocity)
            }
            try {
                assertEquals("the new window must begin at the previous tick's position",
                    expectedOffset, nudge.value, 0.001f)
                var frame = 0L
                repeat(120) {
                    if (animation.isActive) {
                        frame += 16_000_000L
                        clock.sendFrame(frame)
                        yield()
                    }
                }
                assertFalse("the reading-window entry must settle", animation.isActive)
                assertEquals(0f, nudge.value, 0.001f)
                assertEquals(0f, velocity[0], 0.001f)
            } finally {
                animation.cancelAndJoin()
            }
        }
}

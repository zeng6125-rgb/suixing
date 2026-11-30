package com.suixing.agent.ui.chat

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextRevealStateTest {
    @Test fun `completed long reply drains within two slow frames after settling starts`() = runBlocking {
        withTimeout(5_000) {
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(UnitApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            val source = "a".repeat(140_000) + "🙂"
            val streaming = mutableStateOf(true)
            val progress = TextRevealState()
            var shown = ""
            var now = 0L

            suspend fun frame(ms: Long) {
                Snapshot.sendApplyNotifications()
                repeat(8) { yield() }
                now += ms * 1_000_000L
                clock.sendFrame(now)
                repeat(8) { yield() }
            }

            try {
                composition.setContent {
                    val text = rememberTypedText(
                        source, enabled = true, startAtZero = true, retained = progress,
                        finishing = !streaming.value,
                    )
                    SideEffect { shown = text }
                }
                repeat(3) { frame(16) }
                frame(200)
                frame(16)
                assertTrue("streaming must stay gradual even after a stalled frame", shown.length in 1 until source.length)
                streaming.value = false
                frame(16) // Commit the end of streaming.
                repeat(2) { frame(200) }
                frame(16) // Present the final progress from the second slow frame.
                assertEquals("the completed reply must be fully displayed", source.length, shown.length)
                assertTrue(shown.endsWith("🙂"))
            } finally {
                composition.dispose()
                recomposer.close()
                runner.cancelAndJoin()
            }
        }
    }

    @Test fun `moving live prose into process retains characters already shown`() {
        val state = TextRevealState()
        state.startIfNeeded(true)
        state.advance(100)
        val shown = state.revealed
        assertTrue(shown in 1 until 100)
        state.startIfNeeded(true)
        assertEquals(shown, state.revealed)
        state.advance(100)
        assertTrue(state.revealed > shown)
    }

    @Test fun `completion continues the existing tail instead of replaying or skipping it`() {
        val state = TextRevealState()
        state.startIfNeeded(true)
        state.advance(100)
        val shown = state.revealed
        state.startIfNeeded(false)
        assertEquals(shown, state.revealed)
        var frames = 0
        while (state.revealed < 100 && frames++ < 100) {
            val before = state.revealed
            state.advance(100)
            assertTrue(state.revealed > before)
        }
        assertEquals(100, state.revealed)
    }

    @Test fun `historical text never starts an animation`() {
        val state = TextRevealState()
        state.startIfNeeded(false)
        assertFalse(state.everStreamed)
        assertFalse(state.startedTyping)
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}

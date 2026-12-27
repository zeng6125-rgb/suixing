package com.suixing.agent.ui.components

import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the card's production composition lifetime and real Animatables without Android windows. */
class PopupCompositionLifecycleTest {
    @Test fun `closed cards allocate no motion and a completed exit releases it`() = withHarness {
        start()
        assertNull(motion)
        visible = true
        settleOpen()
        val first = motion
        assertNotNull(first)

        visible = false
        frames(2)
        assertSame("the outgoing card must retain its animation state", first, motion)
        settleClosed()
        assertNull(motion)

        visible = true
        settleOpen()
        assertNotSame("a fully closed card must have released its motion", first, motion)
    }

    @Test fun `reopening during exit retains and reverses the same motion`() = withHarness {
        start()
        visible = true
        settleOpen()
        val first = requireNotNull(motion)

        visible = false
        frames(3)
        assertSame(first, motion)
        assertTrue("exit must have advanced before reversal", first.opacity.value in 0f..0.9999f)
        assertTrue("exit must not have completed before reversal", first.opacity.value > 0f)

        visible = true
        frames(1)
        assertSame("reversal must keep the mounted card", first, motion)
        settleOpen()
        assertSame(first, motion)
        assertTrue(first.opacity.value == 1f && first.progress.value == 1f)

        visible = false
        settleClosed()
    }

    @Test fun `cold open defers motion past window setup frames while exit reversal does not`() = withHarness {
        start()
        visible = true
        frames(1)
        val cold = requireNotNull(motion)
        assertEquals("frame 1 keeps opacity 0 while attaching window", 0f, cold.opacity.value, 1e-6f)
        assertFalse("frame 1 must not prewarm before window attach", cold.prewarming)
        frames(1)
        assertEquals("frame 2 keeps opacity 0 during GPU upload prewarm", 0f, cold.opacity.value, 1e-6f)
        assertTrue("frame 2 must raise prewarming so HWUI prepares shadow and glyphs", cold.prewarming)
        frames(1)
        assertEquals("cold open must stay at opacity 0 across window attach and first measure", 0f, cold.opacity.value, 1e-6f)
        assertFalse("prewarming must clear once enter animation begins", cold.prewarming)
        settleOpen()
        assertEquals(1f, cold.opacity.value, 1e-6f)
        assertFalse(cold.prewarming)

        visible = false
        frames(3)
        assertTrue("exit must be in progress", cold.opacity.value in 0.01f..0.99f)
        visible = true
        frames(1)
        val reversalStart = cold.opacity.value
        assertFalse("exit reversal must not enter cold prewarm", cold.prewarming)
        frames(2)
        assertTrue(
            "reversal must advance without waiting for cold-open setup frames ($reversalStart -> ${cold.opacity.value})",
            cold.opacity.value > reversalStart,
        )
        settleOpen()
    }

    @Test fun `menu ripple registry stays empty on open and replays buffered press on first interaction`() = runBlocking {
        withTimeout(5000) {
            val registry = MenuRippleRegistry()
            registry.horizontalOverflowPx = 12
            val shape = RoundedCornerShape(8.dp)
            val first = MenuRippleItem(registry, shape)
            val second = MenuRippleItem(registry, shape)
            registry.register(first)
            registry.register(second)

            assertTrue("opening a menu must not eagerly mount ripple layers", registry.activeItems.isEmpty())
            assertFalse(first.active)
            assertFalse(second.active)

            // Fast tap emitted before MenuRippleLayer's indication collector attaches.
            val press = PressInteraction.Press(Offset(10f, 20f))
            val release = PressInteraction.Release(press)
            assertTrue(first.interactionSource.tryEmit(press))
            assertTrue(first.interactionSource.tryEmit(release))

            assertEquals("only the pressed item activates", listOf(first), registry.activeItems.toList())
            assertTrue(first.active)
            assertFalse(second.active)

            val received: List<Interaction> = first.interactionSource.interactions.take(2).toList()
            val remappedPress = received[0] as PressInteraction.Press
            val remappedRelease = received[1] as PressInteraction.Release
            assertEquals(Offset(22f, 20f), remappedPress.pressPosition)
            assertSame("release must reference the remapped press", remappedPress, remappedRelease.press)

            registry.unregister(first)
            assertTrue(registry.activeItems.isEmpty())
        }
    }

    @Test fun `shared motion presets configure spring damping stiffness and color duration`() {
        assertTrue(SuixingMotion.PressSpring.stiffness >= 800f)
        assertTrue(SuixingMotion.PressSpring.dampingRatio in 0.5f..1f)
        assertTrue(SuixingMotion.ToggleSpring.dampingRatio in 0.5f..1f)
        assertTrue(SuixingMotion.ColorTween.durationMillis in 100..250)
    }

    private class Harness(scope: CoroutineScope) {
        var visible by mutableStateOf(false)
        var motion: PopupMotionState? = null
            private set
        private val clock = BroadcastFrameClock()
        private val recomposer = Recomposer(scope.coroutineContext)
        private val composition = Composition(UnitApplier(), recomposer)
        private val runner = scope.launch(clock, CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        private var nanos = 0L

        suspend fun start() {
            composition.setContent {
                val mounted = rememberMountedPopupMotion(visible, compactMotion = true)
                SideEffect { motion = mounted }
            }
            frames(3)
        }

        suspend fun settleOpen() {
            frames(2)
            repeat(120) {
                val current = motion
                if (current != null && current.opacity.value == 1f && current.progress.value == 1f) return
                frames(1)
            }
            error("popup did not finish entering")
        }

        suspend fun settleClosed() {
            frames(2)
            repeat(120) {
                if (motion == null) return
                frames(1)
            }
            error("popup did not leave composition after its exit")
        }

        suspend fun frames(count: Int) {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                repeat(8) { yield() }
                nanos += 16_000_000L
                clock.sendFrame(nanos)
                Snapshot.sendApplyNotifications()
                repeat(8) { yield() }
            }
        }

        suspend fun close() {
            composition.dispose()
            recomposer.close()
            runner.cancelAndJoin()
        }
    }

    private fun withHarness(block: suspend Harness.() -> Unit) = runBlocking {
        withTimeout(5000) {
            val harness = Harness(this)
            try { harness.block() } finally { harness.close() }
        }
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}

package com.suixing.agent.ui.drawer

import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerHomeShieldTest {
    @Test
    fun `backing and chat cache only invalidate when the drawer crosses zero`() {
        val state = SuixingDrawerState(DrawerValue.Closed)
        val session = state.beginGesture()
        val changes = mutableListOf<Boolean>()
        val observer = SnapshotStateObserver { it() }
        // A layer re-reads its state after each invalidation.
        lateinit var onChange: (Unit) -> Unit
        onChange = { observer.observeReads(Unit, onChange) { changes += state.isHomeExposed } }
        observer.start()
        try {
            observer.observeReads(Unit, onChange) { assertFalse(state.isHomeExposed) }
            for (progress in listOf(0.1f, 0.4f, 0.9f, 1f, 0.6f, 0f)) {
                state.applyGestureFrame(session, progress)
                Snapshot.sendApplyNotifications()
            }
            assertEquals(listOf(true, false), changes)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test
    fun `opening and open both shield home`() {
        val opening = drawerMotionLifecycle(DrawerValue.Open)
        assertEquals(DrawerHomeLifecycle.Opening, opening)
        assertTrue(opening.shieldsHome)

        val open = drawerSettledLifecycle(DrawerValue.Open)
        assertEquals(DrawerHomeLifecycle.Open, open)
        assertTrue(open.shieldsHome)
    }

    @Test
    fun `closing and closed separate the transition from rest`() {
        val closing = drawerMotionLifecycle(DrawerValue.Closed)
        assertEquals(DrawerHomeLifecycle.Closing, closing)
        assertTrue(closing.shieldsHome)

        val closed = drawerSettledLifecycle(DrawerValue.Closed)
        assertEquals(DrawerHomeLifecycle.Closed, closed)
        assertFalse(closed.shieldsHome)
    }

    @Test
    fun `a released half drag and a reverse drag remain shielded`() {
        val dragging = DrawerHomeLifecycle.Dragging
        assertTrue(dragging.shieldsHome)
        assertTrue(drawerMotionLifecycle(DrawerValue.Open).shieldsHome)
        assertTrue(drawerSettledLifecycle(DrawerValue.Open).shieldsHome)

        val reverse = drawerMotionLifecycle(DrawerValue.Closed)
        assertEquals(DrawerHomeLifecycle.Closing, reverse)
        assertTrue(reverse.shieldsHome)
        assertFalse(drawerSettledLifecycle(DrawerValue.Closed).shieldsHome)
    }

    @Test
    fun `cancelling a half-open drag keeps home shielded`() {
        val exposed = drawerIdleLifecycle(0.4f)
        assertEquals(DrawerHomeLifecycle.Exposed, exposed)
        assertTrue(exposed.shieldsHome)

        val closed = drawerIdleLifecycle(0f)
        assertEquals(DrawerHomeLifecycle.Closed, closed)
        assertFalse(closed.shieldsHome)
    }

    @Test
    fun `a system back close stays shielded until settled closed`() {
        val back = drawerMotionLifecycle(DrawerValue.Closed)
        assertEquals(DrawerHomeLifecycle.Closing, back)
        assertTrue(back.shieldsHome)
        assertFalse(drawerSettledLifecycle(DrawerValue.Closed).shieldsHome)
    }

    @Test
    fun `the hit region starts at the panel width and excludes drawer rows`() {
        val panelWidth = 300f
        assertFalse(drawerHomeShieldContains(0f, panelWidth))
        assertFalse(drawerHomeShieldContains(299.9f, panelWidth))
        assertTrue(drawerHomeShieldContains(300f, panelWidth))
        assertTrue(drawerHomeShieldContains(300.1f, panelWidth))
    }

    @Test
    fun `the shield follows the panel edge while the drawer opens or closes`() {
        val panelWidth = 300f
        assertEquals(0f, drawerHomeShieldStartPx(panelWidth, 0f), 0f)
        assertEquals(75f, drawerHomeShieldStartPx(panelWidth, 0.25f), 0f)
        assertEquals(150f, drawerHomeShieldStartPx(panelWidth, 0.5f), 0f)
        assertEquals(300f, drawerHomeShieldStartPx(panelWidth, 1f), 0f)

        // The fixed-300dp version missed this whole strip at half open.
        val half = drawerHomeShieldStartPx(panelWidth, 0.5f)
        assertFalse(drawerHomeShieldContains(149.9f, half))
        assertTrue(drawerHomeShieldContains(150f, half))
        assertTrue(drawerHomeShieldContains(299.9f, half))
    }

    @Test
    fun `state keeps the shield through an owned drag and a cancelled half open`() = runBlocking {
        val state = SuixingDrawerState(DrawerValue.Closed)
        assertFalse(state.homeShieldActive)

        val session = state.beginGesture()
        assertTrue("an owned gesture counts even before progress moves", state.homeShieldActive)
        state.applyGestureFrame(session, 0.4f)
        assertTrue(state.homeShieldActive)

        assertTrue(state.cancelGesture(session))
        assertTrue("the leftover half-open panel still exposes home", state.homeShieldActive)
        assertFalse(state.isOpen)
    }

    @Test
    fun `state drops the shield only when snap closes the panel`() = runBlocking {
        val state = SuixingDrawerState(DrawerValue.Open)
        assertTrue(state.homeShieldActive)

        state.snapTo(DrawerValue.Closed)
        assertFalse(state.homeShieldActive)

        state.snapTo(DrawerValue.Open)
        assertTrue(state.homeShieldActive)
        state.progress.snapTo(1.05f)
        assertEquals(1f, state.visualProgress.value, 0f)
        state.progress.snapTo(-0.05f)
        assertEquals(0f, state.visualProgress.value, 0f)
    }

    @Test
    fun `homeCornerStep only invalidates while progress crosses the first ten percent`() {
        val state = SuixingDrawerState(DrawerValue.Closed)
        val session = state.beginGesture()
        val observed = mutableListOf<Int>()
        val observer = SnapshotStateObserver { it() }
        lateinit var onChange: (Unit) -> Unit
        onChange = { observer.observeReads(Unit, onChange) { observed += state.homeCornerStep } }
        observer.start()
        try {
            observer.observeReads(Unit, onChange) { assertEquals(0, state.homeCornerStep) }
            // Jump directly into [0.10, 1.0]: one transition to HOME_CORNER_STEPS, then zero invalidations.
            for (progress in listOf(0.10f, 0.25f, 0.50f, 0.75f, 1.0f, 0.60f, 0.15f, 0.10f)) {
                state.applyGestureFrame(session, progress)
                Snapshot.sendApplyNotifications()
            }
            assertEquals(listOf(HOME_CORNER_STEPS), observed)
            // Crossing back below 0.10 to 0 invalidates again.
            state.applyGestureFrame(session, 0f)
            Snapshot.sendApplyNotifications()
            assertEquals(listOf(HOME_CORNER_STEPS, 0), observed)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test
    fun `edgeGestureExcluded defers updates until drawer motion settles`() = runBlocking {
        val clock = BroadcastFrameClock()
        val jobs = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + clock + jobs)
        try {
            val state = SuixingDrawerState(DrawerValue.Closed)
            assertTrue(state.edgeGestureExcluded)
            assertFalse(SuixingDrawerState(DrawerValue.Open).edgeGestureExcluded)

            var frameNanos = 0L
            suspend fun pump(frames: Int) {
                repeat(frames) {
                    Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    clock.sendFrame(frameNanos)
                    Snapshot.sendApplyNotifications()
                    repeat(6) { yield() }
                }
            }

            // Opening keeps edge exclusion unchanged during motion, then drops it on settle.
            val opening = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                state.animateTo(DrawerValue.Open, DRAWER_OPEN_SPEC)
            }
            assertTrue(state.isMoving)
            assertTrue("Must not trigger WindowManager IPC on Frame 1 of open", state.edgeGestureExcluded)
            pump(4)
            assertTrue(state.isMoving)
            assertTrue(state.edgeGestureExcluded)
            pump(90)
            assertTrue(opening.isCompleted)
            assertFalse(state.isMoving)
            assertFalse("Once settled open, system back edge swipe must be allowed", state.edgeGestureExcluded)

            // Closing keeps edge exclusion dropped during motion, then restores it on settle.
            val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                state.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
            }
            assertTrue(state.isMoving)
            assertFalse("Must not trigger WindowManager IPC on Frame 1 of close", state.edgeGestureExcluded)
            pump(4)
            assertTrue(state.isMoving)
            assertFalse(state.edgeGestureExcluded)
            pump(90)
            assertTrue(closing.isCompleted)
            assertFalse(state.isMoving)
            assertTrue("Once settled closed, left edge exclusion must be restored", state.edgeGestureExcluded)

            // Cancelled half-open drag drops exclusion once idle in Exposed state.
            val drag = state.beginGesture()
            assertTrue(state.edgeGestureExcluded)
            state.applyGestureFrame(drag, 0.4f)
            assertTrue(state.edgeGestureExcluded)
            assertTrue(state.cancelGesture(drag))
            assertFalse(state.isMoving)
            assertFalse(state.edgeGestureExcluded)
        } finally {
            jobs.cancelAndJoin()
        }
    }
}

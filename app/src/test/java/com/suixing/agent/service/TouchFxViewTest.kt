package com.suixing.agent.service

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.util.DisplayMetrics
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Test

class TouchFxViewTest {
    private fun createFxView(shown: Boolean): FxView {
        val metrics = DisplayMetrics().apply { density = 2f }
        val resources = mockk<Resources>(relaxed = true).also {
            every { it.displayMetrics } returns metrics
        }
        val context = mockk<Context>(relaxed = true).also {
            every { it.resources } returns resources
        }
        val bounds = Rect().apply {
            left = 0
            top = 0
            right = 1080
            bottom = 2400
        }
        return spyk(FxView(context, bounds, 64f) { bounds }).also { view ->
            every { view.isShown } returns shown
        }
    }

    @Test fun `idle and invisible FxView schedules zero frames`() {
        var nowMs = 10_000L
        mockkStatic(SystemClock::class)
        try {
            every { SystemClock.uptimeMillis() } answers { nowMs }
            val canvas = mockk<Canvas>(relaxed = true)

            val idleView = createFxView(shown = true)
            idleView.drawFrame(canvas)
            verify(exactly = 0) { idleView.postInvalidateOnAnimation() }
            verify(exactly = 0) { idleView.postInvalidateDelayed(any()) }

            // Redundant reset and disable on clean idle view must not invalidate.
            idleView.reset()
            idleView.setEdgeEnabled(false)
            verify(exactly = 0) { idleView.invalidate() }

            // Disabled edge ignores flashEdge and reports no transient effects.
            idleView.flashEdge()
            assertFalse(idleView.hasTransientEffects)

            // Hidden/invisible view must not keep scheduling animation frames even with active effects.
            val hiddenView = createFxView(shown = false)
            hiddenView.setEdgeEnabled(true)
            hiddenView.setTarget(1f)
            hiddenView.addRing(100f, 200f, holdMs = 0L, delayMs = 0L)
            hiddenView.drawFrame(canvas)
            verify(exactly = 0) { hiddenView.postInvalidateOnAnimation() }
            verify(exactly = 0) { hiddenView.postInvalidateDelayed(any()) }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }

    @Test fun `visible FxView schedules frame pacing only while active`() {
        var nowMs = 10_000L
        mockkStatic(SystemClock::class)
        try {
            every { SystemClock.uptimeMillis() } answers { nowMs }
            val canvas = mockk<Canvas>(relaxed = true)
            val fx = createFxView(shown = true)

            // Active breath schedules 25fps delayed frame, not 120Hz animation loop.
            fx.setEdgeEnabled(true)
            fx.setTarget(1f)
            fx.drawFrame(canvas)
            verify(exactly = 0) { fx.postInvalidateOnAnimation() }
            verify(exactly = 1) { fx.postInvalidateDelayed(FX_BREATH_FRAME_MS) }

            // Gesture ring schedules vsync animation frame.
            fx.addRing(100f, 200f, holdMs = 0L, delayMs = 0L)
            fx.drawFrame(canvas)
            verify(exactly = 1) { fx.postInvalidateOnAnimation() }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }
}

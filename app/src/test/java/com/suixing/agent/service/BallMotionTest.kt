package com.suixing.agent.service

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.ImageView
import com.suixing.agent.core.RoundIconClip
import com.suixing.agent.core.RoundIconFrame
import com.suixing.agent.core.RoundIconFrames
import com.suixing.agent.core.RoundIconMotion
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class BallMotionTest {
    @Test fun `looping animation reuses cached BitmapDrawables and clears cache on detach`() {
        var nowMs = 0L
        var durationScale = 1f
        val queued = ArrayDeque<Runnable>()
        var currentDrawable: Drawable? = null
        var drawablesCreated = 0

        val bitmapA = mockk<Bitmap>(relaxed = true).also { every { it.byteCount } returns 64 }
        val bitmapB = mockk<Bitmap>(relaxed = true).also { every { it.byteCount } returns 64 }
        val clip = RoundIconClip(
            listOf(
                RoundIconFrame(bitmapA, durationMs = 50L),
                RoundIconFrame(bitmapB, durationMs = 50L),
            ),
        )

        val resolver = mockk<ContentResolver>(relaxed = true)
        val power = mockk<PowerManager>(relaxed = true).also { every { it.isInteractive } returns true }
        val context = mockk<Context>(relaxed = true).also {
            every { it.contentResolver } returns resolver
            every { it.getSystemService(PowerManager::class.java) } returns power
        }
        val target = mockk<ImageView>(relaxed = true).also { view ->
            every { view.drawable } answers { currentDrawable }
            every { view.setImageDrawable(any()) } answers { currentDrawable = firstArg() }
        }
        val handler = mockk<Handler>(relaxed = true).also { h ->
            every { h.post(any()) } answers {
                queued.addLast(firstArg())
                true
            }
            every { h.postDelayed(any(), any()) } answers {
                queued.addLast(firstArg())
                true
            }
            every { h.removeCallbacks(any()) } answers {
                queued.remove(firstArg())
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        mockkObject(RoundIconFrames)
        mockkStatic(SystemClock::class)
        mockkStatic(Settings.Global::class)
        try {
            every { RoundIconFrames.peek(RoundIconMotion.Blink) } returns clip
            every { SystemClock.uptimeMillis() } answers { nowMs }
            every { Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE) } returns mockk<Uri>()
            every { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) } answers { durationScale }

            val motion = BallMotion(context, target, handler, scope) {
                drawablesCreated++
                mockk<BitmapDrawable>(relaxed = true)
            }
            motion.onAttach()

            // Frame 0 at t=0
            queued.removeFirst().run()
            val firstDrawableA = currentDrawable
            assertEquals(1, drawablesCreated)

            // Frame 1 at t=50
            nowMs = 50L
            queued.removeFirst().run()
            val firstDrawableB = currentDrawable
            assertEquals(2, drawablesCreated)

            // Loop wraps back to frame 0 at t=100: must reuse exact cached drawable with zero allocations.
            nowMs = 100L
            queued.removeFirst().run()
            assertSame(firstDrawableA, currentDrawable)
            assertEquals(2, drawablesCreated)

            // Loop wraps back to frame 1 at t=150: must reuse exact cached drawable.
            nowMs = 150L
            queued.removeFirst().run()
            assertSame(firstDrawableB, currentDrawable)
            assertEquals(2, drawablesCreated)

            // Screen off stops all pending ticks.
            motion.setInteractive(false)
            assertEquals(0, queued.size)

            // Screen on resumes and reuses the same clip's cached drawables without re-allocating.
            motion.setInteractive(true)
            nowMs = 200L
            queued.removeFirst().run()
            assertSame(firstDrawableA, currentDrawable)
            assertEquals(2, drawablesCreated)

            // Detach clears cached drawables so evicted clips are not retained.
            motion.onDetach()
            assertEquals(0, queued.size)

            // Static fallback when animator duration scale is 0 sets resource only once.
            durationScale = 0f
            motion.onAttach()
            motion.setRunning(true)
            verify(exactly = 1) { target.setImageResource(any()) }
            assertEquals(0, queued.size)
            motion.onDetach()
        } finally {
            scope.cancel()
            unmockkStatic(Settings.Global::class)
            unmockkStatic(SystemClock::class)
            unmockkObject(RoundIconFrames)
        }
    }
}

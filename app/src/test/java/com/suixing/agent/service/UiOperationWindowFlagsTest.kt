package com.suixing.agent.service

import android.view.Choreographer
import android.view.WindowManager
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiOperationWindowFlagsTest {
    @Test fun inputWithoutAControlWindowDoesNotWaitForAFrame() = runBlocking {
        val main = object : MainCoroutineDispatcher() {
            override val immediate get() = this
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        mockkStatic(Dispatchers::class, Choreographer::class)
        try {
            every { Dispatchers.Main } returns main
            every { Choreographer.getInstance() } throws AssertionError("No controls to disable")
            assertEquals("sent", TouchFx.withoutInputControls { "sent" })
        } finally {
            unmockkStatic(Dispatchers::class, Choreographer::class)
        }
    }

    @Test fun visibleControlsUseHardwareRenderingWithoutTakingKeyboardFocus() {
        val flags = uiOperationWindowFlags(captureHidden = false, inputDepth = 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED != 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test fun captureAndNestedInputKeepHardwareRenderingWhileReleasingTouch() {
        for ((hidden, depth) in listOf(true to 0, false to 1, false to 2)) {
            val flags = uiOperationWindowFlags(hidden, depth)
            assertTrue(flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED != 0)
            assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        }
    }
}

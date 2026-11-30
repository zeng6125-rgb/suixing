package com.suixing.agent.ui.theme

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Verifies Default <-> MIUIX theme host switching preserves mounted navigation/screen slots. */
class ThemeSwitchPreservationTest {
    @Test
    fun `switching theme and glass wrappers preserves mounted remember and effects`() = runBlocking {
        withTimeout(10_000L) {
            var useMiuix by mutableStateOf(false)
            var useGlass by mutableStateOf(false)
            var currentUseMiuix by mutableStateOf(false)
            var mounts = 0
            var disposes = 0
            var observedToken: Any? = null
            var observedLocal = false
            var observedGlass = false

            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext)
            val composition = Composition(UnitApplier(), recomposer)
            val runner = launch(clock, CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            var nanos = 0L

            suspend fun advanceFrames(count: Int = 3) {
                repeat(count) {
                    Snapshot.sendApplyNotifications()
                    repeat(6) { yield() }
                    nanos += 16_000_000L
                    clock.sendFrame(nanos)
                    repeat(6) { yield() }
                }
            }

            try {
                composition.setContent {
                    CompositionLocalProvider(LocalUseMiuix provides currentUseMiuix) {
                        ThemeModeHost(
                            useMiuix = useMiuix,
                            miuixWrapper = { inner ->
                                CompositionLocalProvider(LocalUseMiuix provides true) {
                                    if (useGlass) {
                                        CompositionLocalProvider(LocalMiuixGlass provides true) { inner() }
                                    } else inner()
                                }
                            },
                        ) {
                            val token = remember { Any() }
                            DisposableEffect(Unit) {
                                mounts++
                                onDispose { disposes++ }
                            }
                            val active = LocalUseMiuix.current
                            val glass = LocalMiuixGlass.current
                            SideEffect {
                                observedToken = token
                                observedLocal = active
                                observedGlass = glass
                            }
                        }
                    }
                }
                advanceFrames()
                val initialToken = observedToken
                assertEquals(1, mounts)
                assertEquals(0, disposes)
                assertEquals(false, observedLocal)

                useMiuix = true
                currentUseMiuix = true
                advanceFrames()
                assertSame("default -> MIUIX must retain the mounted composition tree", initialToken, observedToken)
                assertEquals(1, mounts)
                assertEquals(0, disposes)
                assertEquals(true, observedLocal)

                useGlass = true
                advanceFrames()
                assertSame(initialToken, observedToken)
                assertEquals(1, mounts)
                assertEquals(0, disposes)
                assertEquals(true, observedGlass)

                useGlass = false
                advanceFrames()
                assertSame(initialToken, observedToken)
                assertEquals(1, mounts)
                assertEquals(0, disposes)
                assertEquals(false, observedGlass)

                useMiuix = false
                currentUseMiuix = false
                advanceFrames()
                assertSame("MIUIX -> default must retain the mounted composition tree", initialToken, observedToken)
                assertEquals(1, mounts)
                assertEquals(0, disposes)
                assertEquals(false, observedLocal)
            } finally {
                composition.dispose()
                recomposer.close()
                runner.cancelAndJoin()
            }
        }
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }
}

package com.suixing.agent.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageRefreshPolicyTest {

    @Test
    fun `initial startup refresh always runs regardless of foreground or dirty state`() {
        for (inForeground in listOf(false, true)) {
            for (dirty in listOf(false, true)) {
                assertTrue(
                    shouldRunPeriodicUsageRefresh(
                        initialDone = false,
                        inForeground = inForeground,
                        dirty = dirty,
                    ),
                )
            }
        }
    }

    @Test
    fun `periodic refresh skips when backgrounded and clean`() {
        assertFalse(shouldRunPeriodicUsageRefresh(initialDone = true, inForeground = false, dirty = false))
        assertTrue(shouldRunPeriodicUsageRefresh(initialDone = true, inForeground = true, dirty = false))
        assertTrue(shouldRunPeriodicUsageRefresh(initialDone = true, inForeground = false, dirty = true))
        assertTrue(shouldRunPeriodicUsageRefresh(initialDone = true, inForeground = true, dirty = true))
    }

    @Test
    fun `policy gates periodic refreshes by foreground state and completion epoch`() {
        val policy = UsageRefreshPolicy(initialForeground = false)
        assertTrue("Initial startup refresh must run in background", policy.shouldRefresh())

        val initialEpoch = policy.snapshotDirtyEpoch()
        policy.markRefreshed(initialEpoch)
        assertFalse("Clean background tick must skip disk refresh", policy.shouldRefresh())

        policy.onForegroundChanged(true)
        assertTrue("Foreground tick may run periodic refresh", policy.shouldRefresh())

        policy.onForegroundChanged(false)
        assertFalse("Returning to background when clean skips periodic refresh", policy.shouldRefresh())

        policy.markDirty()
        assertTrue("Completed or deleted chat marks periodic refresh due in background", policy.shouldRefresh())
        val dirtyEpoch = policy.snapshotDirtyEpoch()
        policy.markRefreshed(dirtyEpoch)
        assertFalse("Completing observed epoch clears dirty flag", policy.shouldRefresh())
    }

    @Test
    fun `completion arriving during an in-flight refresh keeps next tick dirty`() {
        val policy = UsageRefreshPolicy(initialForeground = false)
        val startedEpoch = policy.snapshotDirtyEpoch()
        policy.markDirty()
        policy.markRefreshed(startedEpoch)
        assertTrue("In-flight completion must remain dirty for the next cycle", policy.shouldRefresh())

        val caughtUpEpoch = policy.snapshotDirtyEpoch()
        policy.markRefreshed(caughtUpEpoch)
        assertFalse(policy.shouldRefresh())
    }

    @Test
    fun `failed initial refresh keeps startup gate open for retry`() {
        val policy = UsageRefreshPolicy(initialForeground = false)
        assertTrue(policy.shouldRefresh())
        assertTrue("Unconfirmed initial refresh must remain due", policy.shouldRefresh())
    }
}

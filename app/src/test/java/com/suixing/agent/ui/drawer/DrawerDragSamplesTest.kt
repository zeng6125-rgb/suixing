package com.suixing.agent.ui.drawer

import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerDragSamplesTest {
    @Test fun matchesThePreviousQueueAcrossBatchingReplacementAndReuse() {
        val old = PreviousSamples()
        val samples = DrawerDragSamples()
        repeat(3) { cycle ->
            old.clear()
            samples.clear()
            for (index in 0..150) {
                val time = (cycle * 1000L + index / 2) * 4_000_000
                val progress = (index % 29) / 29f
                val discard = index < 3
                old.add(time, progress, discard)
                samples.add(time, progress, discard)
                if (index > 64) {
                    val probe = time - 8_333_333
                    assertEquals(old.positionAt(probe), samples.positionAt(probe), 0f)
                    assertEquals(old.hasPendingFrames, samples.hasPendingFrames)
                }
            }
            assertEquals(old.positionAt(Long.MAX_VALUE), samples.positionAt(Long.MAX_VALUE), 0f)
            assertEquals(false, samples.hasPendingFrames)
        }
    }

    @Test fun replayTwoSecondsOfDrawerMotion() {
        val old = PreviousSamples()
        val samples = DrawerDragSamples()
        val before = measureJvmBatches("drawer-samples-before frames=240", 150) {
            old.clear()
            replay(old::add, old::positionAt)
        }
        val after = measureJvmBatches("drawer-samples-after frames=240", 150) {
            samples.clear()
            replay(samples::add, samples::positionAt)
        }
        assertEquals(before, after)
    }

    private inline fun replay(add: (Long, Float, Boolean) -> Unit, positionAt: (Long) -> Float): Int {
        var checksum = 0
        for (frame in 0 until 240) {
            val time = frame * 8_333_333L
            val progress = if (frame <= 120) frame / 120f else (240 - frame) / 120f
            add(time, progress, frame == 0)
            if (frame % 2 == 0) add(time + 4_000_000, progress, false)
            checksum += positionAt(time - 4_000_000).toRawBits()
        }
        return checksum
    }

    private class PreviousSamples {
        private data class Sample(val time: Long, val position: Float)
        private val values = ArrayDeque<Sample>()
        val hasPendingFrames get() = values.size > 1

        fun add(timeNanos: Long, progress: Float, discardEarlier: Boolean) {
            val previous = values.lastOrNull()
            val time = maxOf(timeNanos, previous?.time ?: 0L)
            if (discardEarlier) values.clear() else if (previous?.time == time) values.removeLast()
            values.addLast(Sample(time, progress))
        }

        fun positionAt(drawTime: Long): Float {
            while (values.size > 1 && values[1].time <= drawTime) values.removeFirst()
            val first = values.first()
            val next = values.getOrNull(1)
            return if (next == null || drawTime <= first.time) first.position else {
                val fraction = (drawTime - first.time).toFloat() / (next.time - first.time)
                first.position + (next.position - first.position) * fraction
            }
        }

        fun clear() = values.clear()
    }
}

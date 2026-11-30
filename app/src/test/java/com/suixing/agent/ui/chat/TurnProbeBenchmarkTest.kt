package com.suixing.agent.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

class TurnProbeBenchmarkTest {
    @Test fun selectsTheSameRowAtBoundariesAndTies() {
        val items = listOf(Item(12, -20), Item(13, 60), Item(14, 60), Item(15, 180))
        assertEquals(0, TurnMarks.rowAtProbe(emptyList(), 0f))
        for (probe in floatArrayOf(-21f, -20f, 59.5f, 60f, 179.5f, 180f, 310f)) {
            assertEquals(previousRowAtProbe(items, probe), TurnMarks.rowAtProbe(items, probe))
        }
    }

    @Test fun measuresProbeLookupAtDifferentVisibleRowCounts() {
        for (visible in intArrayOf(8, 24, 80)) {
            val items = List(visible) { Item(100 + it, it * 40 - 20) }
            val probes = FloatArray(256) {
                TurnMarks.probeOffset(it % 40 - 20, visible * 40 + it % 40 - 20)
            }
            val before = measureJvmBatches("turn-probe-before visible=$visible lookups=256", 1000) {
                var sum = 0
                for (probe in probes) sum += previousRowAtProbe(items, probe)
                sum
            }
            val after = measureJvmBatches("turn-probe-after visible=$visible lookups=256", 1000) {
                var sum = 0
                for (probe in probes) sum += TurnMarks.rowAtProbe(items, probe)
                sum
            }
            assertEquals(before, after)
        }
    }

    private fun previousRowAtProbe(items: List<LazyListItemInfo>, probe: Float): Int =
        items.lastOrNull { it.offset <= probe }?.index ?: items.firstOrNull()?.index ?: 0

    private data class Item(override val index: Int, override val offset: Int) : LazyListItemInfo {
        override val key: Any get() = index
        override val size: Int get() = 40
        override val contentType: Any? get() = null
    }
}

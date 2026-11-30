package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import com.suixing.agent.ui.measureJvmBatches
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageWindowsBenchmarkTest {
    private val end = LocalDate.of(2026, 11, 30)
    private val counts = listOf(7, 30, 90)

    @Test
    fun `project three overlapping windows from a usage snapshot`() {
        for ((chatCount, dayCount, modelCount) in listOf(Triple(12, 15, 4), Triple(80, 45, 8), Triple(200, 90, 8))) {
            val modelNames = List(modelCount) { "vendor/model-$it" }
            val dates = List(dayCount) { end.minusDays(it.toLong()).toString() }
            val snapshot = UsageSnapshot(chats = (0 until chatCount).associate { chat ->
                "chat-$chat" to ChatUsage(
                    dailyModels = dates.associateWith { date ->
                        modelNames.associateWith { model ->
                            val prompt = (100 + chat + model.length + date.last().digitToInt()).toLong()
                            UsageBucket(TokenTally(prompt = prompt, completion = 40, cached = 20), reported = 1)
                        }
                    },
                    deletedAt = if (chat % 11 == 0) 1L else 0L,
                )
            })
            val expected = counts.associateWith { usageWindow(snapshot, it, end) }
            assertEquals(expected, usageWindows(snapshot, counts, end))
            val calls = if (chatCount < 20) 60 else if (chatCount < 100) 12 else 3
            measureJvmBatches("usage-windows rows=${chatCount * dayCount * modelCount}", calls) {
                usageWindows(snapshot, counts, end).getValue(90).usage.tokens.total.toInt()
            }
            val dates90 = (90 - 1 downTo 0).map { end.minusDays(it.toLong()).toString() }
            val dailySources = snapshot.chats.values.map { it.dailyModels }
            measureJvmBatches("usage-snapshot-kotlin rows=${chatCount * dayCount * modelCount}", calls) {
                foldUsageSnapshot(snapshot.chats.values).coverage.tokens.total.toInt()
            }
            measureJvmBatches("usage-window-kotlin rows=${chatCount * dayCount * modelCount}", calls) {
                foldUsageWindow(dailySources, dates90).usage.tokens.total.toInt()
            }
            if (NativeCore.available) {
                fun nativeSnapshot() = checkNotNull(NativeUsageAggregation.aggregate(snapshot.chats.values))
                assertEquals(foldUsageSnapshot(snapshot.chats.values), nativeSnapshot())
                assertEquals(expected.getValue(90).usage, nativeSnapshot().coverage)
                assertEquals(
                    (0 until chatCount).count { it % 11 == 0 }.toLong() * dayCount * modelCount,
                    nativeSnapshot().deletedCoverage.reported,
                )
                assertEquals(expected.getValue(90), checkNotNull(NativeUsageAggregation.window(snapshot.chats.values, dates90)))
                measureJvmBatches("usage-snapshot-native rows=${chatCount * dayCount * modelCount}", calls) {
                    nativeSnapshot().coverage.tokens.total.toInt()
                }
                measureJvmBatches("usage-window-native rows=${chatCount * dayCount * modelCount}", calls) {
                    checkNotNull(NativeUsageAggregation.window(snapshot.chats.values, dates90)).usage.tokens.total.toInt()
                }
            }
        }
    }
}

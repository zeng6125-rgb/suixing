package com.suixing.agent.ui.files

import com.suixing.agent.ui.measureJvmBatches
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class FileListProjectionBenchmarkTest {
    private fun entry(name: String, directory: Boolean) =
        FileListingEntry(File(name), FileListingMetadata(directory, 0L, 0L))

    @Test
    fun `production ordering cost at 100 1000 and 5000 entries`() {
        for (size in intArrayOf(100, 1_000, 5_000)) {
            val input = List(size) { index ->
                entry("第${index}个文件_Report-${index}-数据说明.txt", index % 7 == 0)
            }.shuffled(Random(42))
            val expected = input.sortedWith(compareBy({ !it.isDirectory }, { it.sortName }))
            val sample = input.toMutableList().apply { sortFileListingEntries(this) }
            assertEquals(expected, sample)

            val iterations = if (size == 5_000) 160 else 600
            measureJvmBatches("file-sort entries=$size", iterations) {
                val entries = input.toMutableList()
                sortFileListingEntries(entries)
                entries.first().name.length + entries.last().name.length
            }
        }
    }

    @Test
    fun `directories lead and case insensitive ties keep their enumeration order`() {
        val lower = entry("alpha", false)
        val upper = entry("Alpha", false)
        val entries = mutableListOf(lower, entry("Zulu", true), upper, entry("beta", false))
        sortFileListingEntries(entries)
        assertEquals(listOf("Zulu", "alpha", "Alpha", "beta"), entries.map { it.name })
    }
}

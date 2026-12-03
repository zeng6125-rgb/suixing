package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeCompactionPlanParityTest {

    private fun history(count: Int, toolIndices: Set<Int> = emptySet()): List<StoredMessage> =
        (1..count).map { idx ->
            StoredMessage(
                id = "m$idx",
                role = if (idx in toolIndices) Roles.TOOL else Roles.USER,
                text = "msg-$idx",
            )
        }

    private fun cp(from: String, to: String, summary: String = "sum") =
        ContextCheckpoint("cp-$to", 1L, from, to, summary, 1, 10)

    @Test
    fun `native and kotlin compaction plans agree across checkpoints, tools, summaries, and retry gate`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val cases = listOf(
            Triple(history(5), 6, emptyList<ContextCheckpoint>()),
            Triple(history(20), 6, emptyList()),
            Triple(history(20, setOf(15)), 6, emptyList()),
            Triple(history(20), 6, listOf(cp("m1", "m8"))),
            Triple(history(14), 6, listOf(cp("m1", "m8"))),
            Triple(history(20), 6, listOf(cp("m1", "m5"), cp("m6", "m10"), cp("m12", "m9"), cp("m1", "m12", " "))),
        )
        val nativePlans = cases.map { (h, k, cps) -> planCompaction(h, keepRecent = k, checkpoints = cps) }
        val nativeReusable = cases.map { (h, _, cps) -> reusableCheckpoint(h, cps) }
        val summaryInputs = listOf(
            Triple("  useful summary  ", "stop", 5000),
            Triple("   \n ", null, 5000),
            Triple("half", "cut", 5000),
            Triple("half", "length", 5000),
            Triple("half", "max_tokens", 5000),
            Triple("half", "content_filter", 5000),
            Triple("x".repeat(32_001), "stop", 100_000),
            Triple("x".repeat(2_001), "stop", 100),
            Triple("x".repeat(1_000), "stop", 2_000),
        )
        val nativeSummaries = summaryInputs.map { (t, r, c) -> checkedSummary(t, r, c) }
        val gateCases = listOf(
            listOf(20, 100_000, 0, -1, 0),
            listOf(20, 100_000, 0, 20, 100_000),
            listOf(24, 100_000, 0, 20, 100_000),
            listOf(21, 110_000, 0, 20, 100_000),
            listOf(20, 100_000, 1, 20, 100_000),
        )
        val nativeGate = gateCases.map { g ->
            CompactionRetryGate().apply {
                if (g[3] >= 0) rejected(g[3], g[4])
            }.allows(g[0], g[1], g[2] == 1)
        }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            cases.forEachIndexed { idx, (h, k, cps) ->
                assertEquals("plan #$idx", nativePlans[idx], planCompaction(h, keepRecent = k, checkpoints = cps))
                assertEquals("reusable #$idx", nativeReusable[idx], reusableCheckpoint(h, cps))
            }
            summaryInputs.forEachIndexed { idx, (t, r, c) ->
                assertEquals("summary #$idx", nativeSummaries[idx], checkedSummary(t, r, c))
            }
            gateCases.forEachIndexed { idx, g ->
                val actual = CompactionRetryGate().apply {
                    if (g[3] >= 0) rejected(g[3], g[4])
                }.allows(g[0], g[1], g[2] == 1)
                assertEquals("gate #$idx", nativeGate[idx], actual)
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `kotlin fallback handles duplicate ids, content_filter finish reason, and reset`() {
        val dupRows = listOf(
            StoredMessage(id = "dup", role = Roles.USER, text = "first"),
            StoredMessage(id = "dup", role = Roles.USER, text = "second"),
            StoredMessage(id = "m3", role = Roles.USER, text = "third"),
            StoredMessage(id = "m4", role = Roles.USER, text = "fourth"),
            StoredMessage(id = "m5", role = Roles.USER, text = "fifth"),
            StoredMessage(id = "m6", role = Roles.USER, text = "sixth"),
            StoredMessage(id = "m7", role = Roles.USER, text = "seventh"),
            StoredMessage(id = "m8", role = Roles.USER, text = "eighth"),
            StoredMessage(id = "m9", role = Roles.USER, text = "ninth"),
            StoredMessage(id = "m10", role = Roles.USER, text = "tenth"),
        )
        val plan = planCompaction(dupRows, keepRecent = 4, minMessages = 5, checkpoints = listOf(cp("dup", "m3")))!!
        assertEquals(listOf("dup", "m3", "m4", "m5", "m6"), plan.coveredIds)
        assertNull(reusableCheckpoint(dupRows, listOf(cp("missing", "m3"))))
        assertFalse(checkedSummary("partial", "content_filter", 5000).commit)
        val gate = CompactionRetryGate()
        gate.rejected(10, 50_000)
        assertFalse(gate.allows(13, 54_999, false))
        assertTrue(gate.allows(13, 55_000, false))
    }
}

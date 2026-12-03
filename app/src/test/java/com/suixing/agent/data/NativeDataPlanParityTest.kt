package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.random.Random

class NativeDataPlanParityTest {

    private fun cases(): List<Triple<List<StoredMessage>, Map<String, String>, String?>> {
        val emoji = "\uD83D\uDE00"
        val unpaired = "\uD800x"
        val complex = listOf(
            StoredMessage(id = "orphan", role = Roles.ASSISTANT, text = "orphan", runId = "r0"),
            StoredMessage(id = "s0", role = Roles.USER, text = "early steer", steer = true),
            StoredMessage(id = "u1-$emoji", role = Roles.USER, text = "q1"),
            StoredMessage(id = "a1", role = Roles.ASSISTANT, text = "legacy", runId = null),
            StoredMessage(id = "a2", role = Roles.ASSISTANT, text = "b1", runId = "r1-$emoji"),
            StoredMessage(id = "t2", role = Roles.TOOL, toolName = "sh", toolCallId = "c1", runId = "r1-$emoji"),
            StoredMessage(id = "s1", role = Roles.USER, text = "mid steer", steer = true),
            StoredMessage(id = "u1-$emoji", role = Roles.USER, text = "dup-id steer", steer = true),
            StoredMessage(id = "a3", role = Roles.ASSISTANT, text = "b2", runId = "r2"),
            StoredMessage(id = "u2-$unpaired", role = Roles.USER, text = "q2"),
            StoredMessage(id = "a4", role = Roles.ASSISTANT, text = "legacy-only", runId = null),
            StoredMessage(id = "u3", role = Roles.USER, text = "q3 no reply"),
        )
        return listOf(
            Triple(emptyList(), emptyMap(), null),
            Triple(complex, emptyMap(), null),
            Triple(complex, mapOf("u1-$emoji" to "r1-$emoji", "u2-$unpaired" to "missing"), null),
            Triple(complex, mapOf("u1-$emoji" to "fresh-run", "u2-$unpaired" to BASE_RUN), "fresh-run"),
            Triple(complex, mapOf("u1-$emoji" to "fresh-run"), null),
            Triple(listOf(StoredMessage(id = "uOnly", role = Roles.USER, text = "only")), emptyMap(), null),
        )
    }

    @Test
    fun `kotlin fallback and unlinked guard preserve branch and trim semantics`() {
        val sampleCases = cases()
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeDataPlan.active(sampleCases[1].first, emptyMap(), null))
            assertNull(NativeDataPlan.chosenRuns(sampleCases[1].first, emptyMap(), null))
            assertNull(NativeDataPlan.withoutLastAnswer(sampleCases[1].first))

            val (_, base) = sampleCases[1] to sampleCases[1].first
            val shown = Transcript.active(base, mapOf("u1-\uD83D\uDE00" to "r1-\uD83D\uDE00"))
            assertEquals(
                listOf("orphan", "s0", "u1-\uD83D\uDE00", "a2", "t2", "s1", "u1-\uD83D\uDE00", "u2-\uD800x", "a4", "u3"),
                shown.map { it.id },
            )
            // Last non-steer user is u3 (unanswered), so withoutLastAnswer returns exact input list.
            assertEquals(base, Transcript.withoutLastAnswer(base))
            assertEquals(
                listOf("orphan", "s0", "u1-\uD83D\uDE00", "a1", "a2", "t2", "s1", "u1-\uD83D\uDE00", "a3", "u2-\uD800x"),
                Transcript.withoutLastAnswer(base.dropLast(1)).map { it.id },
            )
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin produce identical transcript views across randomized histories`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val rng = Random(20261203)
        val allCases = cases().toMutableList()
        val idPool = listOf("", "q1", "q2", "m\uD83D\uDE00", "m2", "m3", "dup\uD800")
        val runPool = listOf(null, "", "r1", "r2-\uD83D\uDE80", "r3")
        repeat(60) {
            val size = rng.nextInt(0, 28)
            val rows = List(size) { idx ->
                val isUser = rng.nextInt(3) == 0
                val steer = isUser && rng.nextInt(3) == 0
                val id = if (rng.nextInt(5) == 0) idPool[rng.nextInt(idPool.size)] else "id_${idx % 12}"
                StoredMessage(
                    id = id,
                    role = if (isUser) Roles.USER else if (rng.nextBoolean()) Roles.ASSISTANT else Roles.TOOL,
                    text = "t$idx",
                    steer = steer,
                    runId = if (isUser) null else runPool[rng.nextInt(runPool.size)],
                )
            }
            val active = LinkedHashMap<String, String>()
            for (r in rows) {
                if (r.role == Roles.USER && rng.nextBoolean()) {
                    active[r.id] = listOf("", "r1", "fresh", "r2-\uD83D\uDE80", "stale")[rng.nextInt(5)]
                }
            }
            val pending = listOf(null, "", "fresh", "other")[rng.nextInt(4)]
            allCases.add(Triple(rows, active, pending))
        }

        val nativeActive = allCases.map { (msgs, act, pend) ->
            Transcript.active(msgs, act, pendingRun = pend).map { it.id }
        }
        val nativeChosen = allCases.map { (msgs, act, pend) ->
            Transcript.chosenRuns(msgs, act, pendingRun = pend)
        }
        val nativeWithoutLast = allCases.map { (msgs, _, _) ->
            Transcript.withoutLastAnswer(msgs).map { it.id }
        }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            allCases.forEachIndexed { idx, (msgs, act, pend) ->
                assertEquals("active mismatch at case $idx", nativeActive[idx], Transcript.active(msgs, act, pendingRun = pend).map { it.id })
                assertEquals("chosenRuns mismatch at case $idx", nativeChosen[idx], Transcript.chosenRuns(msgs, act, pendingRun = pend))
                assertEquals("withoutLastAnswer mismatch at case $idx", nativeWithoutLast[idx], Transcript.withoutLastAnswer(msgs).map { it.id })
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}

package com.suixing.agent.ui.chat

import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.measureJvmBatches
import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptPlanBenchmarkTest {
    @Test fun planningPagedConversations() {
        for ((turns, iterations) in listOf(12 to 500, 400 to 30, 2000 to 8)) {
            val messages = buildList {
                repeat(turns) { turn ->
                    val run = "run-$turn"
                    add(StoredMessage("q$turn", Roles.USER, "Question"))
                    add(StoredMessage("draft$turn", Roles.ASSISTANT, "Old answer", runId = "$run-old"))
                    add(StoredMessage("a$turn", Roles.ASSISTANT, "Read", runId = run))
                    add(StoredMessage("t$turn", Roles.TOOL, "OK", toolName = "read", runId = run))
                    add(StoredMessage("s$turn", Roles.USER, "Clarification", steer = true, runId = run))
                    add(StoredMessage("z$turn", Roles.ASSISTANT, "Done", runId = run))
                }
            }
            val active = (0 until turns step 7).associate { "q$it" to "run-$it-old" }
            val expected = groupRowsJvm(messages, active, false)
            assertEquals(expected, groupRows(messages, active, false))
            val pending = "run-${turns - 1}"
            assertEquals(
                groupRowsJvm(messages, active, true, pending),
                groupRows(messages, active, true, pending),
            )
            val want = 8
            assertEquals(TurnPage((turns - want) * 6, turns, want), turnPage(messages, want))
            measureJvmBatches("transcript-group rows=${messages.size}", iterations) {
                groupRows(messages, active, false).size
            }
            measureJvmBatches("transcript-page rows=${messages.size}", iterations * 10) {
                turnPage(messages, want).from
            }
        }
    }
}

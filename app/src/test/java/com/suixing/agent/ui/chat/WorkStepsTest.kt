package com.suixing.agent.ui.chat

import com.suixing.agent.data.FileActivity
import com.suixing.agent.data.FileActivityKind
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkStepsTest {
    private val thought = Part.Thinking("检查", 2, 35, "run")
    private val command = ToolLine("bash", "{}", true, true, 12)
    private fun tools(vararg calls: ToolLine) = Part.Tools(calls.toList())

    @Test fun `compact steps use actual calls and unique changed paths and stop at prose`() {
        val edit = ToolLine.of(StoredMessage("edit", Roles.TOOL, toolName = "edit_file",
            fileActivities = listOf(FileActivity("a.txt", FileActivityKind.MODIFIED))))
        val parts = listOf(thought, tools(command, edit), thought, tools(edit, command), Part.Text("已完成"), tools(command))
        val step = conciseStep(parts, 0, streaming = false)!!
        assertEquals(4, step.end)
        assertEquals("已编辑 1 个文件 · 已运行 2 条命令", step.title)
        assertNull(conciseStep(parts, 4, streaming = false))
        assertEquals("已运行 1 条命令", conciseStep(parts, 5, streaming = false)?.title)
    }

    @Test fun `live commands have a running label until the tool actually completes`() {
        val parts = listOf(tools(command, command.copy(name = "run_shell", done = false, ok = false)))
        assertEquals("正在执行 2 条命令", conciseStep(parts, 0, streaming = true)?.title)
        assertNull(conciseStep(parts, 0, streaming = false))
        assertEquals("正在思考", conciseStep(listOf(thought), 0, streaming = true)?.title)
        assertEquals("已思考", conciseStep(listOf(thought), 0, streaming = false)?.title)
    }

    @Test fun `failures approvals skill and preview cards never disappear into compact steps`() {
        for (line in listOf(command.copy(ok = false), command.copy(done = false, preparing = true),
            command.copy(name = "skill_read"), command.copy(name = "skill_list"), command.copy(name = "browser_open"))) {
            val parts = listOf(tools(command), tools(line), thought)
            assertEquals(1, conciseStep(parts, 0, streaming = true)?.end)
            assertNull(conciseStep(parts, 1, streaming = true))
        }
        assertNull(conciseStep(listOf(Part.Trace("自动重试")), 0, streaming = true))
        assertEquals(1, conciseStep(listOf(thought, thought.copy(runId = "other")), 0, streaming = false)?.end)
    }
}

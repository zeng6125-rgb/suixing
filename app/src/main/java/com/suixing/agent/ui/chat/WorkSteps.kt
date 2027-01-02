package com.suixing.agent.ui.chat

import com.suixing.agent.R
import com.suixing.agent.data.FileActivityKind

internal data class ConciseStep(val end: Int, val title: String, val icon: Int)

/** Only group adjacent actions. Prose, user interventions and standalone cards stay in order. */
internal fun conciseStep(parts: List<Part>, start: Int, streaming: Boolean): ConciseStep? {
    var end = start
    var run: String? = null
    var commands = 0
    var other = 0
    var runningCommand = false
    var runningOther = false
    val edited = mutableSetOf<String>()
    while (end < parts.size) {
        when (val part = parts[end]) {
            is Part.Thinking -> {
                if (run != null && run != part.runId) break
                run = part.runId
            }
            is Part.Tools -> {
                if (part.calls.any { it.standalone || it.preparing || if (it.done) !it.ok else !streaming }) break
                for (line in part.calls) {
                    if (line.name == "bash" || line.name == "run_shell" || line.name == "ssh_exec" || line.name == "job_start") {
                        commands++
                        if (!line.done) runningCommand = true
                        continue
                    }
                    var changed = false
                    for (file in line.message?.fileActivities.orEmpty()) {
                        if (file.kind == FileActivityKind.CREATED || file.kind == FileActivityKind.MODIFIED) {
                            edited.add(file.path)
                            changed = true
                        }
                    }
                    if (!changed) other++
                    if (!line.done) runningOther = true
                }
            }
            else -> break
        }
        end++
    }
    if (end == start) return null
    val labels = buildList {
        if (edited.isNotEmpty()) add("已编辑 ${edited.size} 个文件")
        if (commands > 0) add(if (runningCommand) "正在执行 $commands 条命令" else "已运行 $commands 条命令")
        if (other > 0) add(if (runningOther) "正在调用 $other 次工具" else "已调用 $other 次工具")
    }
    val icon = when {
        edited.isNotEmpty() -> R.drawable.ic_file_code
        commands > 0 -> R.drawable.ic_terminal
        other > 0 -> R.drawable.ic_wrench
        else -> R.drawable.ic_brain
    }
    val title = if (labels.isNotEmpty()) labels.joinToString(" · ")
        else if (streaming && end == parts.size) "正在思考" else "已思考"
    return ConciseStep(end, title, icon)
}

package com.suixing.agent.ui.drawer

import androidx.compose.runtime.Immutable
import com.suixing.agent.data.Conversation

@Immutable
internal data class DrawerProject(val path: String, val label: String, val chats: List<Conversation>)

@Immutable
internal data class DrawerTree(val projects: List<DrawerProject>, val recent: DrawerSections)

internal fun DrawerSections.projectTree(workspaces: Map<String, String>): DrawerTree {
    if (workspaces.isEmpty()) return DrawerTree(emptyList(), this)
    val groups = linkedMapOf<String, MutableList<Conversation>>()
    fun collect(rows: List<Conversation>) = rows.filter { row ->
        val path = workspaces[row.id] ?: return@filter true
        groups.getOrPut(path) { mutableListOf() }.add(row)
        false
    }
    val recent = DrawerSections(collect(pinned), collect(normal))
    val names = groups.keys.groupingBy { it.substringAfterLast('/') }.eachCount()
    val projects = groups.map { (path, chats) ->
        val name = path.substringAfterLast('/')
        val label = if (names[name] == 1) name else path.substringBeforeLast('/').substringAfterLast('/') + "/" + name
        DrawerProject(path, label, chats)
    }.sortedByDescending { project -> project.chats.maxOf { it.updatedAt } }
    return DrawerTree(projects, recent)
}

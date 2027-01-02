package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.skills.Skill
import com.suixing.agent.skills.oneLineFallback
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Lives in traceNote, alongside retry information. Never sent as a model message or tool call. */
@Serializable
internal data class PromptTrace(
    val revision: String,
    val skillCount: Int? = null,
    val names: String = "",
    val change: String = "",
    val workspace: String? = null,
) {
    val visible get() = skillCount != null || change.isNotEmpty()

    fun encode(note: String? = null): String =
        PREFIX + Json.encodeToString(this) + if (note.isNullOrBlank()) "" else "\n$note"

    companion object {
        const val PREFIX = "@prompt:"
        fun decode(note: String?): PromptTrace? {
            if (note == null || !note.startsWith(PREFIX)) return null
            return runCatching { Json.decodeFromString<PromptTrace>(note.substringBefore('\n').removePrefix(PREFIX)) }.getOrNull()
        }

        fun prepare(
            text: String,
            previous: PromptTrace?,
            catalog: List<Skill>?,
            workspace: String? = null,
            reason: String = "",
        ): PromptTrace {
            // Compare across restarts without persisting a second copy of the persona, profile and memory.
            val revision = NativeCore.sha256Digest(text.toByteArray()).toHexString()
            val enabled = catalog?.filter { it.enabled }
            val names = enabled?.joinToString("、", limit = 24, truncated = "…") { oneLineFallback(it.name, 48) }.orEmpty()
            val change = when {
                previous == null || previous.revision == revision -> ""
                reason.isNotEmpty() -> reason
                previous.workspace != workspace -> "工作目录变更"
                previous.skillCount != enabled?.size || previous.names != names -> "可用技能变更"
                else -> "系统提示词变更"
            }
            return PromptTrace(revision, enabled?.size, names, change, workspace)
        }
    }
}

/** Old successful skill results are receipts. Only a current skill_read supplies current instructions. */
internal fun List<StoredMessage>.forSkillReplay(): List<StoredMessage> {
    var replay: MutableList<StoredMessage>? = null
    for ((index, message) in withIndex()) {
        if (message.role != Roles.TOOL || message.toolOk == false) continue
        val receipt = when (message.toolName) {
            "skill_read" -> "Skill read in an earlier task. Read it again only if needed for the current task."
            "skill_list" -> "Skills listed in an earlier task. Use the current catalog."
            else -> continue
        }
        if (replay == null) replay = toMutableList()
        replay[index] = message.copy(toolOutput = receipt)
    }
    return replay ?: this
}

package com.suixing.agent.agent

import com.suixing.agent.data.MemoryEntry
import com.suixing.agent.data.NativeMemoryPrompt
import com.suixing.agent.data.memoryPromptBody

/** The exact optional suffix used by systemPrompt; disabled sections contribute no bytes. */
internal fun injectedUserContext(
    profile: String,
    memory: Map<String, MemoryEntry>,
    injectProfile: Boolean,
    injectMemory: Boolean,
): String {
    if (!injectProfile && (!injectMemory || memory.isEmpty())) return ""
    NativeMemoryPrompt.injectedUserContext(profile, memory.entries, injectProfile, injectMemory)
        ?.let { return it }
    return buildString {
        val about = if (injectProfile) profile.trim() else ""
        if (about.isNotBlank()) {
            append("\n\n## 关于用户（画像）\n")
            append(about)
        }
        if (injectMemory && memory.isNotEmpty()) {
            append("\n\n## 你记得的事\n")
            append(memoryPromptBody(memory))
        }
    }
}

package com.suixing.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.suixing.agent.core.NativeCore

private val emptyArguments = JsonObject(emptyMap())

/** Reject malformed or non-object arguments before approval, hooks, or tool side effects. */
internal fun parseToolArguments(raw: String): JsonObject {
    if (raw == "{}" || raw.isBlank()) return emptyArguments
    return NativeCore.parseObject(raw) ?: (Json.parseToJsonElement(raw) as? JsonObject)
        ?: throw IllegalArgumentException("Tool arguments must be a JSON object")
}

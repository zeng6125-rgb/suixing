package com.suixing.agent.agent

import com.suixing.agent.tools.Schema
import com.suixing.agent.tools.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val ASK_USER_TOOL = "ask_user"

internal val ASK_USER_SPEC = ToolSpec(
    name = ASK_USER_TOOL,
    description = "Ask a focused question and wait for the user's answer before continuing. " +
        "Use this when a missing preference or fact changes the work. The user may answer freely or skip.",
    parameters = Schema.objectOf(
        listOf(
            "question" to Schema.string("A single question in the user's language"),
            "options" to Schema.arrayOf("Optional short suggestions, up to six", Schema.string("")),
        ),
        listOf("question"),
    ),
)

internal fun parseUserQuestion(args: JsonObject): ApprovalGate.Question? {
    fun text(value: JsonPrimitive?) = value?.takeIf { it.isString }?.content?.trim()
    val question = text(args["question"] as? JsonPrimitive)?.takeIf { it.length in 1..1000 } ?: return null
    val options = args["options"] ?: return ApprovalGate.Question(question)
    if (options !is JsonArray || options.size > 6) return null
    val suggestions = options.map {
        text(it as? JsonPrimitive)?.takeIf { option -> option.length in 1..160 } ?: return null
    }
    return ApprovalGate.Question(question, suggestions.distinct())
}

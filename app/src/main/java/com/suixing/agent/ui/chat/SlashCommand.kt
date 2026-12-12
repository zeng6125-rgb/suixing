package com.suixing.agent.ui.chat

import com.suixing.agent.tools.ToolSpec
import com.suixing.agent.data.NativeRuntimeWire
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.TranscriptRedaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A composer command such as `/goal finish the migration` or `/web_search {"query":"…"}`. */
internal data class SlashCommand(
    val name: String,
    /** Everything after the first whitespace, already trimmed. */
    val argument: String,
)

/**
 * The composer only treats a message as a command when the first token is a slash plus a
 * tool-like name. A bare `/` or a path such as `/data/...` stays ordinary text.
 */
internal fun parseSlashCommand(text: String): SlashCommand? {
    when (val native = NativeRuntimeWire.parseSlashCommandSpan(text)) {
        is NativeRuntimeWire.SlashParseResult.Matched -> {
            return SlashCommand(
                name = text.substring(native.tokenStart + 1, native.tokenEnd).lowercase(),
                argument = text.substring(native.argStart, native.argEnd),
            )
        }
        NativeRuntimeWire.SlashParseResult.NotMatch -> return null
        NativeRuntimeWire.SlashParseResult.Fallback -> Unit
    }
    val token = slashCommandTokenFallback(text) ?: return null
    val end = token.last + 1
    return SlashCommand(text.substring(token.first + 1, end).lowercase(), text.substring(end).trim())
}

private fun Char.isCommandLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

/** Source range of the slash and tool name, for rendering or parsing the command. */
internal fun slashCommandToken(text: String): IntRange? {
    when (val native = NativeRuntimeWire.parseSlashCommandSpan(text)) {
        is NativeRuntimeWire.SlashParseResult.Matched -> return native.tokenStart until native.tokenEnd
        NativeRuntimeWire.SlashParseResult.NotMatch -> return null
        NativeRuntimeWire.SlashParseResult.Fallback -> Unit
    }
    return slashCommandTokenFallback(text)
}

private fun slashCommandTokenFallback(text: String): IntRange? {
    val start = text.indexOfFirst { !it.isWhitespace() }
    if (start < 0 || text[start] != '/' || text.getOrNull(start + 1)?.isCommandLetter() != true) return null
    var end = start + 2
    while (end < text.length) {
        val char = text[end]
        if (char.isWhitespace()) break
        if (!char.isCommandLetter() && char !in '0'..'9' && char != '_') return null
        end++
    }
    return start until end
}

/** `/goal` reads; `/goal resume` resumes; `/goal clear` clears. */
internal fun SlashCommand.toolName(): String =
    when {
        name == "goal" && argument.isBlank() -> "goal_read"
        name == "goal" && argument.equals("resume", ignoreCase = true) -> "goal_resume"
        else -> name
    }

internal fun SlashCommand.toolArguments(spec: ToolSpec): JsonObject? {
    if (name == "goal" && toolName() == "goal_resume") return buildJsonObject { }
    if (name == "goal" && argument.equals("clear", ignoreCase = true)) {
        return buildJsonObject { put("text", "") }
    }
    val args = slashArguments(spec, argument) ?: return null
    // An explicitly malformed goal object must not be interpreted as a request to clear it.
    if (name == "goal" && argument.isNotBlank() && (args["text"] as? JsonPrimitive)?.isString != true) return null
    return args
}

/** Editing alone never executes a command, but user command secrets still cannot enter disk/title. */
internal fun editedTranscriptMessage(message: StoredMessage, text: String): StoredMessage {
    val command = if (message.role == Roles.USER) parseSlashCommand(text) else null
    val stored = command?.let { TranscriptRedaction.commandForTranscript(text, it.toolName(), "") } ?: text
    return message.copy(text = stored, edited = true)
}

/**
 * Maps the typed tail to the tool's own JSON schema.
 *
 * Three accepted forms, in order: `{"json":"object"}`, a single string placed in the
 * first required string property (or the first string property), and an empty object for
 * argument-less tools. Anything else returns null; the caller reports the usage rather
 * than sending a guessed call.
 */
internal fun slashArguments(spec: ToolSpec, argument: String): JsonObject? {
    if (argument.isBlank()) return buildJsonObject { }
    if (argument.startsWith("{")) {
        when (val native = NativeRuntimeWire.parseSlashJsonObject(argument)) {
            is NativeRuntimeWire.DecodeResult.Loaded -> return native.value
            NativeRuntimeWire.DecodeResult.Fallback -> Unit
        }
        return runCatching { Json.parseToJsonElement(argument).jsonObject }.getOrNull()
    }
    val properties = runCatching {
        spec.parameters["properties"]!!.jsonObject
    }.getOrNull() ?: return null
    val required = (spec.parameters["required"] as? JsonArray)
        .orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.content }
    val key = required.firstOrNull { name ->
        (properties[name] as? JsonObject)?.stringType() == true
    } ?: properties.entries.firstOrNull { (_, value) ->
        (value as? JsonObject)?.stringType() == true
    }?.key ?: return null
    // A selected reference supplies a path value to file tools, while other text stays verbatim.
    val reference = if (key == "path" || key.endsWith("_path") || key.endsWith("Path")) {
        fileReferences(argument).singleOrNull()?.takeIf {
            it.start == 0 && it.end == argument.length
        }
    } else null
    return buildJsonObject { put(key, reference?.path ?: argument) }
}

private fun JsonObject.stringType(): Boolean =
    (this["type"] as? JsonPrimitive)?.content == "string"

/**
 * Fast native-backed slash command filtering (prefix or fuzzy) with exact Kotlin fallback.
 * Matches [slashSuggestions] semantics when [fuzzy] is false.
 */
internal fun filterSlashCommandCandidates(
    commands: List<Pair<String, String>>,
    text: String,
    limit: Int = 5,
    fuzzy: Boolean = false,
): List<Pair<String, String>> {
    if (commands.isEmpty() || limit <= 0) return emptyList()
    val names = ArrayList<String>(commands.size)
    for (entry in commands) names.add(entry.first)
    NativeRuntimeWire.filterSlashCommands(text, names, limit, fuzzy)?.let { indices ->
        if (indices.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>(indices.size)
        for (idx in indices) out.add(commands[idx])
        return out
    }
    val query = slashQuery(text) ?: return emptyList()
    if (!fuzzy) {
        return commands
            .filter { it.first.startsWith(query, ignoreCase = true) }
            .sortedBy { if (it.first.equals(query, ignoreCase = true)) 0 else 1 }
            .take(limit)
    }
    val buckets = Array(4) { ArrayList<Pair<String, String>>() }
    for (entry in commands) {
        val rank = fuzzySlashRank(entry.first, query) ?: continue
        buckets[rank].add(entry)
    }
    val out = ArrayList<Pair<String, String>>(limit)
    for (bucket in buckets) {
        for (item in bucket) {
            if (out.size >= limit) return out
            out.add(item)
        }
    }
    return out
}

private fun fuzzySlashRank(candidate: String, query: String): Int? {
    if (query.isEmpty()) return if (candidate.isEmpty()) 0 else 1
    if (candidate.length < query.length) return null
    if (candidate.equals(query, ignoreCase = true)) return 0
    if (candidate.startsWith(query, ignoreCase = true)) return 1
    if (candidate.contains(query, ignoreCase = true)) return 2
    var qi = 0
    for (i in candidate.indices) {
        if (candidate[i].equals(query[qi], ignoreCase = true)) {
            qi++
            if (qi == query.length) return 3
        }
    }
    return null
}

package com.suixing.agent.ui.chat

import com.suixing.agent.data.TranscriptRedaction
import com.suixing.agent.mcp.NativeMcpToolWire
import com.suixing.agent.ui.browser.BrowserTarget
import com.suixing.agent.ui.browser.browserTargetFromUri
import kotlinx.serialization.json.*

private val previewJson = Json { isLenient = true }
internal const val SKILL_READ = "skill_read"
internal const val SKILL_LIST = "skill_list"
internal val ToolLine.isSkill get() = name == SKILL_READ || name == SKILL_LIST
internal val ToolLine.standalone get() = isSkill || name == "browser_open"

internal fun browserPreviewTarget(args: String, output: String?, workspace: java.io.File?): BrowserTarget? {
    fun value(text: String, key: String) = runCatching {
        (previewJson.parseToJsonElement(text).jsonObject[key] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()
    val target = value(args, "target")?.let(::browserTargetFromUri) ?: return null
    if (target !is BrowserTarget.Document) return target
    val rendered = output?.let { value(it, "url") }?.let(::browserTargetFromUri) as? BrowserTarget.Document
    if (rendered != null) return rendered
    if (workspace == null) return target
    return runCatching {
        target.copy(path = com.suixing.agent.tools.resolveUserPath(workspace, target.path).absolutePath)
    }.getOrNull()
}
private val secretKey = Regex("(?i)^(?:[a-z0-9]+[_-])*(?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|passwd|secret|authorization|cookie|credential)$")
private val bearer = Regex("""(?i)\b(Bearer|Basic)\s+[a-z0-9._~+/=-]+""")
private val urlCredentials = Regex("""(?i)(\b[a-z][a-z0-9+.-]*://)[^/\s@]+@""")
private val assignment = Regex("""(?i)([\w-]*(?:api[_-]?key|token|password|secret)\s*[=:]\s*)(?:"[^"]*"|'[^']*'|[^\s,;&}]+)""")

/** Header-only redaction. Execution arguments, approval text and the expanded call stay intact. */
internal fun toolArgumentPreview(name: String, arguments: String): String? {
    if (name == SKILL_LIST) return null
    val stored = TranscriptRedaction.argumentsForTranscript(name, arguments)
    if (stored.isBlank()) return null
    if (name == "browser_open") {
        return when (val target = browserPreviewTarget(stored, null, null)) {
            is BrowserTarget.Web -> runCatching { java.net.URI(target.url).host }.getOrNull()
            is BrowserTarget.Document -> redactPreviewLineKotlin(target.path.substringAfterLast('/'))
            null -> null
        }
    }
    if (name == SKILL_READ) {
        val skill = runCatching { previewJson.parseToJsonElement(stored).jsonObject["name"] }.getOrNull()
        return (skill as? JsonPrimitive)?.contentOrNull?.let(::redactPreviewLineKotlin)
    }
    when (val outcome = NativeToolPreview.preview(stored)) {
        is NativePreviewOutcome.Ready -> return outcome.text
        NativePreviewOutcome.Empty -> return null
        null -> Unit
    }
    when (val outcome = NativeMcpToolWire.previewPlainText(stored)) {
        is NativeMcpToolWire.TextOutcome.Ready -> return outcome.text
        NativeMcpToolWire.TextOutcome.Empty -> return null
        null -> Unit
    }
    fun mask(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> {
            var updated: LinkedHashMap<String, JsonElement>? = null
            value.entries.forEachIndexed { idx, (key, child) ->
                val redactedChild = if (secretKey.matches(key)) JsonPrimitive("•••") else mask(child)
                if (updated == null && redactedChild !== child) {
                    updated = LinkedHashMap<String, JsonElement>(value.size).apply {
                        for ((k, v) in value.entries.take(idx)) put(k, v)
                    }
                }
                updated?.put(key, redactedChild)
            }
            updated?.let(::JsonObject) ?: value
        }
        is JsonArray -> {
            var updated: ArrayList<JsonElement>? = null
            for (i in value.indices) {
                val child = value[i]
                val redactedChild = mask(child)
                if (updated == null && redactedChild !== child) {
                    updated = ArrayList<JsonElement>(value.size).apply {
                        for (j in 0 until i) add(value[j])
                    }
                }
                updated?.add(redactedChild)
            }
            updated?.let(::JsonArray) ?: value
        }
        else -> value
    }
    val structured = runCatching { mask(previewJson.parseToJsonElement(stored)).toString() }.getOrDefault(stored)
    when (val outcome = NativeMcpToolWire.redactPreviewLine(structured)) {
        is NativeMcpToolWire.TextOutcome.Ready -> return outcome.text
        NativeMcpToolWire.TextOutcome.Empty -> return null
        null -> Unit
    }
    return redactPreviewLineKotlin(structured)
}

internal fun redactPreviewLineKotlin(structured: String): String? {
    val withoutCredentials = if (structured.contains("://")) {
        urlCredentials.replace(structured) { it.groupValues[1] + "•••@" }
    } else structured
    val afterBearer = if (
        withoutCredentials.contains("bearer", ignoreCase = true) ||
        withoutCredentials.contains("basic", ignoreCase = true)
    ) {
        bearer.replace(withoutCredentials) { it.groupValues[1] + " •••" }
    } else withoutCredentials
    val safe = if (
        (afterBearer.contains('=') || afterBearer.contains(':')) &&
        (afterBearer.contains("api", ignoreCase = true) ||
            afterBearer.contains("token", ignoreCase = true) ||
            afterBearer.contains("password", ignoreCase = true) ||
            afterBearer.contains("secret", ignoreCase = true))
    ) {
        assignment.replace(afterBearer) { it.groupValues[1] + "•••" }
    } else afterBearer
    return firstNonBlankTrimmedLine(safe)?.takeIf { it != "{}" }?.take(512)
}

private fun firstNonBlankTrimmedLine(text: String): String? {
    var lineStart = 0
    val len = text.length
    while (lineStart <= len) {
        val lf = text.indexOf('\n', lineStart)
        val rawEnd = if (lf < 0) len else lf
        var end = if (rawEnd > lineStart && text[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
        var start = lineStart
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start < end) return text.substring(start, end)
        if (lf < 0) break
        lineStart = lf + 1
    }
    return null
}

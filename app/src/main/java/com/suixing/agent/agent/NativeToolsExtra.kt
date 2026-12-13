package com.suixing.agent.agent

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import com.suixing.agent.plugins.ContextDecl
import com.suixing.agent.plugins.ContextWhen
import com.suixing.agent.plugins.DepDecl
import com.suixing.agent.plugins.ExecDecl
import com.suixing.agent.plugins.HookDecl
import com.suixing.agent.plugins.I18nText
import com.suixing.agent.plugins.PluginSpec
import com.suixing.agent.plugins.ResponseDecl
import com.suixing.agent.plugins.ToolDecl
import com.suixing.agent.plugins.WhenDecl
import com.suixing.agent.tools.ToolResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal object NativeToolsExtraJni {
    @JvmStatic
    external fun nativeEstimateTokens(text: String, outStatus: IntArray): Int

    @JvmStatic
    external fun nativeBrowserPageResult(
        address: String,
        title: String,
        response: String,
        outStatus: IntArray,
    ): ByteArray?

    @JvmStatic
    external fun nativeDecodePluginManifest(
        manifestJson: String,
        sink: NativeToolsExtraBufferSink<*>,
    ): Int

    @JvmStatic
    external fun nativeMatchSimpleHookRegex(pattern: String, args: String): Int
}

@Keep
internal class NativeToolsExtraBufferSink<T>(private val decode: (ByteBuffer) -> T?) {
    var result: T? = null
        private set

    /** The native DirectByteBuffer is borrowed only for the duration of this synchronous callback. */
    @Keep
    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        result = decode(input)
    }
}

/**
 * Safe Rust hot-path bridge for Track 4:
 * - [tokensFor] UTF-16 CJK/ASCII/whitespace token estimator
 * - [com.suixing.agent.ui.browser.browserPageResult] zero-DOM WebView JSON unpack + encode
 * - [com.suixing.agent.plugins.ManifestValidator] zero-DOM `PluginSpec` manifest decoder
 * - [com.suixing.agent.plugins.PluginRuntime] linear-time zero-backtracking simple hook regex matcher
 */
internal object NativeToolsExtra {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_NOT_STRING = 5

    internal const val MAGIC_PLUGIN_MANIFEST = 0x314D_5053 // "SPM1"

    private const val MAX_TOKEN_UNITS = 8 * 1024 * 1024
    private const val MAX_BROWSER_ADDR_UNITS = 64 * 1024
    private const val MAX_BROWSER_TITLE_UNITS = 64 * 1024
    private const val MAX_BROWSER_RESP_UNITS = 1024 * 1024
    private const val MAX_MANIFEST_UNITS = 4 * 1024 * 1024
    private const val MAX_HOOK_PATTERN_UNITS = 1024
    private const val MAX_HOOK_ARGS_UNITS = 1_048_576
    private const val MAX_COLLECTION_ITEMS = 16_384

    fun estimateTokens(text: String): Int? {
        if (text.isEmpty()) return 0
        if (!NativeCore.available || text.length > MAX_TOKEN_UNITS) return null
        val status = IntArray(1)
        val tokens = try {
            NativeToolsExtraJni.nativeEstimateTokens(text, status)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return if (status[0] == STATUS_OK) tokens else null
    }

    fun browserPageResult(address: String, title: String, response: String): ToolResult? {
        if (
            !NativeCore.available ||
            address.length > MAX_BROWSER_ADDR_UNITS ||
            title.length > MAX_BROWSER_TITLE_UNITS ||
            response.length > MAX_BROWSER_RESP_UNITS
        ) {
            return null
        }
        val status = IntArray(1)
        val bytes = try {
            NativeToolsExtraJni.nativeBrowserPageResult(address, title, response, status)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status[0]) {
            STATUS_OK -> bytes?.let { ToolResult.success(it.decodeToString()) }
            STATUS_NOT_STRING -> ToolResult.failure("网页正文无法读取")
            else -> null
        }
    }

    fun decodePluginManifest(manifestJson: String): PluginSpec? {
        if (!NativeCore.available || manifestJson.isEmpty() || manifestJson.length > MAX_MANIFEST_UNITS) {
            return null
        }
        val sink = NativeToolsExtraBufferSink(::decodeManifestWireSafe)
        val status = try {
            NativeToolsExtraJni.nativeDecodePluginManifest(manifestJson, sink)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return if (status == STATUS_OK) sink.result else null
    }

    fun matchSimpleHookRegex(pattern: String, args: String): Boolean? {
        if (
            !NativeCore.available ||
            pattern.length > MAX_HOOK_PATTERN_UNITS ||
            args.length > MAX_HOOK_ARGS_UNITS
        ) {
            return null
        }
        val code = try {
            NativeToolsExtraJni.nativeMatchSimpleHookRegex(pattern, args)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    internal fun decodeManifestWireSafe(buf: ByteBuffer): PluginSpec? =
        runCatching { decodeManifestWire(buf) }.getOrNull()

    private fun decodeManifestWire(buf: ByteBuffer): PluginSpec {
        check(readInt(buf) == MAGIC_PLUGIN_MANIFEST)
        val schemaVersion = readInt(buf)
        val id = readString(buf)
        val version = readString(buf)
        val apiVersion = readInt(buf)
        val displayName = I18nText(zh = readString(buf), en = readOptString(buf))
        val description = I18nText(zh = readString(buf), en = readOptString(buf))
        val author = readOptString(buf)
        val homepage = readOptString(buf)
        val enabledByDefault = readBool(buf)

        val envCount = readCount(buf)
        val env = if (envCount == 0) emptyList() else List(envCount) {
            com.suixing.agent.plugins.EnvDecl(
                name = readString(buf),
                required = readBool(buf),
                defaultValue = readOptString(buf),
                secret = readBool(buf),
                description = readOptString(buf),
            )
        }

        val toolCount = readCount(buf)
        val tools = if (toolCount == 0) emptyList() else List(toolCount) {
            val name = readString(buf)
            val desc = readString(buf)
            val parameters = if (readBool(buf)) {
                val elem = NativeJsonTree.element(buf)
                check(elem is JsonObject)
                elem
            } else {
                null
            }
            val risk = readOptString(buf)
            val execType = readString(buf)
            val method = readOptString(buf)
            val url = readOptString(buf)
            val headerCount = readCount(buf)
            val headers = if (headerCount == 0) {
                emptyMap()
            } else {
                val map = LinkedHashMap<String, String>(headerCount + (headerCount + 2) / 3)
                repeat(headerCount) {
                    map[readString(buf)] = readString(buf)
                }
                map
            }
            val body = readOptString(buf)
            val timeoutSeconds = readInt(buf)
            val response = if (readBool(buf)) {
                ResponseDecl(
                    format = readString(buf),
                    pick = readOptString(buf),
                    maxChars = readInt(buf),
                )
            } else {
                null
            }
            val command = readOptString(buf)
            val cwd = readOptString(buf)
            val needsRoot = readBool(buf)
            val shell = readOptString(buf)
            ToolDecl(
                name = name,
                description = desc,
                parameters = parameters,
                risk = risk,
                exec = ExecDecl(
                    type = execType,
                    method = method,
                    url = url,
                    headers = headers,
                    body = body,
                    timeoutSeconds = timeoutSeconds,
                    response = response,
                    command = command,
                    cwd = cwd,
                    needsRoot = needsRoot,
                    shell = shell,
                ),
            )
        }

        val hookCount = readCount(buf)
        val hooks = if (hookCount == 0) emptyList() else List(hookCount) {
            HookDecl(
                on = readString(buf),
                `when` = WhenDecl(
                    tool = readOptString(buf),
                    regex = readOptString(buf),
                    minRisk = readOptString(buf),
                ),
                action = readString(buf),
                message = readOptString(buf),
            )
        }

        val contextCount = readCount(buf)
        val context = if (contextCount == 0) emptyList() else List(contextCount) {
            val source = readString(buf)
            val content = readString(buf)
            val cond = if (readBool(buf)) {
                ContextWhen(minBattery = if (readBool(buf)) readInt(buf) else null)
            } else {
                null
            }
            ContextDecl(source = source, content = content, `when` = cond)
        }

        val triggerCount = readCount(buf)
        val triggers: List<JsonElement> = if (triggerCount == 0) {
            emptyList()
        } else {
            List(triggerCount) { NativeJsonTree.element(buf) }
        }

        val depCount = readCount(buf)
        val deps = if (depCount == 0) emptyList() else List(depCount) {
            DepDecl(
                id = readString(buf),
                url = readString(buf),
                sha256 = readString(buf),
                sizeBytes = if (readBool(buf)) readLong(buf) else null,
                install = readString(buf),
                remove = readOptString(buf),
            )
        }

        check(!buf.hasRemaining())
        return PluginSpec(
            schemaVersion = schemaVersion,
            id = id,
            version = version,
            apiVersion = apiVersion,
            displayName = displayName,
            description = description,
            author = author,
            homepage = homepage,
            enabledByDefault = enabledByDefault,
            env = env,
            tools = tools,
            hooks = hooks,
            context = context,
            triggers = triggers,
            deps = deps,
        )
    }

    private fun readBool(buf: ByteBuffer): Boolean {
        check(buf.remaining() >= 1)
        val b = buf.get().toInt() and 0xFF
        check(b == 0 || b == 1)
        return b == 1
    }

    private fun readInt(buf: ByteBuffer): Int {
        check(buf.remaining() >= 4)
        return buf.int
    }

    private fun readLong(buf: ByteBuffer): Long {
        check(buf.remaining() >= 8)
        return buf.long
    }

    private fun readCount(buf: ByteBuffer): Int {
        val count = readInt(buf)
        check(count in 0..MAX_COLLECTION_ITEMS)
        return count
    }

    private fun readString(buf: ByteBuffer): String = NativeJsonTree.string(buf, MAX_MANIFEST_UNITS)

    private fun readOptString(buf: ByteBuffer): String? =
        if (readBool(buf)) readString(buf) else null
}

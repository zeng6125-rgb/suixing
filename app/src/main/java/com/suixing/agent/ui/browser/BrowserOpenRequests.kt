package com.suixing.agent.ui.browser

import android.webkit.WebView
import com.suixing.agent.agent.NativeToolsExtra
import com.suixing.agent.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PAGE_TEXT_LIMIT = 12_000

internal class BrowserOpenRequest(val target: BrowserTarget) {
    val result = CompletableDeferred<ToolResult>()
    private var reading = false

    fun fail(message: String) {
        if (result.isActive) result.complete(ToolResult.failure(message))
    }

    fun read(view: WebView, url: String, address: String) {
        if (reading || !result.isActive) return
        reading = true
        val title = view.title.orEmpty()
        view.evaluateJavascript(
            "(function(){return (document.body ? document.body.innerText || '' : '').slice(0,${PAGE_TEXT_LIMIT + 1})})()",
        ) { response ->
            if (result.isActive) {
                val currentUrl = runCatching { view.url }.getOrNull()
                if (currentUrl != url) fail("网页在读取期间已切换")
                else result.complete(browserPageResult(address, title, response))
            }
        }
    }
}

internal fun browserPageResult(address: String, title: String, response: String?): ToolResult {
    if (response == null) return ToolResult.failure("网页正文无法读取")
    NativeToolsExtra.browserPageResult(address, title, response)?.let { return it }
    val text = (runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonPrimitive)
        ?.takeIf { value -> value.isString }?.content
        ?: return ToolResult.failure("网页正文无法读取")
    return ToolResult.success(buildJsonObject {
        put("url", address)
        put("title", title.take(512))
        put("text", text.take(PAGE_TEXT_LIMIT))
        put("truncated", text.length > PAGE_TEXT_LIMIT)
    }.toString())
}

/** Keep at most one off-screen renderer alive. Accessed on Main. */
internal class BrowserOpenRequests(private val render: suspend (BrowserOpenRequest) -> ToolResult) {
    private var active = false

    suspend fun open(target: BrowserTarget): ToolResult {
        if (active) return ToolResult.failure("正在预览另一个网页")
        val request = BrowserOpenRequest(target)
        active = true
        return try {
            withTimeoutOrNull(30_000) { render(request) } ?: ToolResult.failure("网页加载超时")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ToolResult.failure(failure.message ?: "网页预览失败")
        } finally {
            request.result.cancel()
            active = false
        }
    }
}

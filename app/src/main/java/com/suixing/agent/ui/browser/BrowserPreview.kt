package com.suixing.agent.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.suixing.agent.R
import com.suixing.agent.tools.ToolResult
import com.suixing.agent.tools.resolveUserPath
import com.suixing.agent.ui.components.suixingIconPainter
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalPreviewBrowser = compositionLocalOf<((BrowserTarget) -> Unit)?> { null }

internal fun previewNavigationAllowed(localPage: String?, url: String): Boolean {
    if (localPage == null) return isWebUrl(url)
    val end = localPage.indexOf('/', "https://".length)
    return end >= 0 && url.regionMatches(0, localPage, 0, end + 1)
}

private class PreviewPage(val url: String, val files: BrowserLocalFiles?) {
    val localPage = url.takeIf { files != null }
}

private suspend fun preparePreview(context: Context, target: BrowserTarget): PreviewPage {
    startBrowserEngine(context)
    val page = when (target) {
        is BrowserTarget.Web -> PreviewPage(target.url, null)
        is BrowserTarget.Document -> withContext(Dispatchers.IO) {
            val files = BrowserLocalFiles()
            PreviewPage(files.open(target, resolveUserPath(context, target.path)), files)
        }
    }
    if (page.files == null && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        error("当前系统 WebView 不支持独立网页预览，请更新 WebView 或手动打开浏览器")
    }
    return page
}

@SuppressLint("SetJavaScriptEnabled")
private fun previewView(
    context: Context,
    page: PreviewPage,
    request: BrowserOpenRequest?,
    onFailure: (String) -> Unit,
): WebView = WebView(context).apply {
    val isolated = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    if (isolated) WebViewCompat.setProfile(this, "JAgentPreview")
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = isolated
        allowFileAccess = false
        allowContentAccess = false
        blockNetworkLoads = page.files != null
        javaScriptCanOpenWindowsAutomatically = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        useWideViewPort = true
        loadWithOverviewMode = true
    }
    setDownloadListener { _, _, _, _, _ -> }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !previewNavigationAllowed(page.localPage, request.url.toString())

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            if (previewNavigationAllowed(page.localPage, url)) return page.files?.response(url)
            return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (request == null || view.url != url || !previewNavigationAllowed(page.localPage, url)) return
            request.read(view, url, page.files?.displayUrl(url) ?: url)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onFailure(error.description.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) onFailure("网页请求失败（HTTP ${errorResponse.statusCode}）")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onFailure("网页渲染已中断，请重新预览")
            return true
        }
    }
}

/** Runs on Main using the application context, without a window or Activity navigation. */
internal suspend fun renderBrowserPreview(context: Context, request: BrowserOpenRequest): ToolResult {
    val app = context.applicationContext
    val page = preparePreview(app, request.target)
    val view = previewView(app, page, request, request::fail)
    try {
        val display = app.resources.displayMetrics
        view.measure(View.MeasureSpec.makeMeasureSpec(display.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(display.heightPixels, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, display.widthPixels, display.heightPixels)
        view.loadUrl(page.url)
        return request.result.await()
    } finally {
        view.destroy()
    }
}

internal fun previewPosition(available: IntSize, window: IntSize, drag: Offset): IntOffset {
    val right = available.width - window.width
    return IntOffset(
        (right + drag.x.roundToInt()).coerceIn(0, right),
        drag.y.roundToInt().coerceIn(0, available.height - window.height),
    )
}

@Composable
internal fun BrowserPreviewWindow(
    target: BrowserTarget,
    modifier: Modifier,
    keyboardInset: () -> Int,
    onDismiss: () -> Unit,
    onExpand: () -> Unit,
) {
    val context = LocalContext.current
    var page by remember(target) { mutableStateOf<PreviewPage?>(null) }
    var failure by remember(target) { mutableStateOf<String?>(null) }
    LaunchedEffect(target) {
        try { page = preparePreview(context, target) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error.message ?: "无法预览网页" }
    }
    var minimized by remember { mutableStateOf(false) }
    var drag by remember { mutableStateOf(Offset.Zero) }
    val barHeight = 48.dp
    // Only the panel handles touches. The surrounding layout has no input or focus target.
    Layout(modifier = modifier, content = {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            shadowElevation = 8.dp,
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth().height(barHeight).pointerInput(Unit) {
                        detectDragGestures { change, delta ->
                            change.consume()
                            drag += delta
                        }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (minimized) "展开预览" else "小窗预览",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        modifier = Modifier.weight(1f).clickable { minimized = !minimized }
                            .padding(start = 14.dp, top = 10.dp, bottom = 10.dp),
                    )
                    if (!minimized) {
                        IconButton(onClick = { minimized = true }) {
                            Icon(suixingIconPainter(R.drawable.ic_minimize_2), "收起预览", Modifier.size(18.dp))
                        }
                        IconButton(onClick = onExpand) {
                            Icon(suixingIconPainter(R.drawable.ic_globe), "在内置浏览器打开", Modifier.size(18.dp))
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(suixingIconPainter(R.drawable.ic_x), "关闭预览", Modifier.size(18.dp))
                    }
                }
                val ready = page
                if (ready == null || failure != null) {
                    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                        Text(failure ?: "正在加载…", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { host -> previewView(host, ready, null) { failure = it }.apply { loadUrl(ready.url) } },
                        update = { if (minimized) it.onPause() else it.onResume() },
                        onRelease = { it.destroy() },
                    )
                }
            }
        }
    }) { children, constraints ->
        val width = constraints.maxWidth
        val height = (constraints.maxHeight - keyboardInset()).coerceAtLeast(0)
        val available = IntSize(width, height)
        val window = if (minimized) {
            IntSize(136.dp.roundToPx().coerceAtMost(width), barHeight.roundToPx().coerceAtMost(height))
        } else {
            IntSize(
                (width * 0.78f).roundToInt().coerceIn(252.dp.roundToPx(), 440.dp.roundToPx()).coerceAtMost(width),
                (height * 0.46f).roundToInt().coerceIn(180.dp.roundToPx(), 400.dp.roundToPx()).coerceAtMost(height),
            )
        }
        val panel = children.single().measure(Constraints.fixed(window.width, window.height))
        layout(width, constraints.maxHeight) {
            panel.place(previewPosition(available, window, drag))
        }
    }
}

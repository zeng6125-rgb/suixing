package com.suixing.agent.ui.browser

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import com.suixing.agent.R
import com.suixing.agent.tools.resolveUserPath
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.PageTopBar
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.PageTopBarTextAction
import com.suixing.agent.ui.components.imePaddingBottom
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BrowserPage(val url: String, val toolRequest: BrowserOpenRequest?)

private const val BROWSER_TITLE = "浏览器"

private val BrowserTarget.inputAddress: String
    get() = when (this) {
        is BrowserTarget.Web -> url
        is BrowserTarget.Document -> path
    }

@androidx.compose.runtime.Stable
internal class BrowserSession(private var saved: Bundle? = null) {
    val openingDrawn = CompletableDeferred<Unit>()

    suspend fun awaitEngine(startEngine: suspend () -> Unit) {
        openingDrawn.await()
        withFrameNanos { }
        startEngine()
    }

    val files = BrowserLocalFiles(saved?.getStringArrayList("browser-roots").orEmpty())
    var view: WebView? by mutableStateOf(null)
    var title by mutableStateOf(BROWSER_TITLE)
    var address by mutableStateOf("")
    var editing by mutableStateOf(false)
    var progress by mutableIntStateOf(100)
    private var pageCommitted by mutableStateOf(false)
    private var pendingOpeningFrame: OpeningFrame? = null
    private var pendingRevealFallback: Runnable? = null
    private var replacedUrl: String? = null
    private var openingFailed = false
    val showOpening: Boolean get() = !pageCommitted && error == null
    var canBack by mutableStateOf(false)
    var canForward by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var page by mutableStateOf<BrowserPage?>(null)
    var loadedPage: BrowserPage? = null
    var webViewGeneration by mutableIntStateOf(0)
    var rendererGone by mutableStateOf(false)

    fun titleChanged(view: WebView, title: String?) {
        if (this.view === view) this.title = title?.takeIf { it.isNotBlank() } ?: BROWSER_TITLE
    }

    fun save(): Bundle = (
        view?.takeIf { !rendererGone }?.let { web ->
            Bundle().also { bundle -> try { web.saveState(bundle) } catch (_: Throwable) {} }
        } ?: saved?.let(::Bundle) ?: Bundle()
        ).apply {
        putStringArrayList("browser-roots", files.savedRoots())
    }

    fun restore(view: WebView): Boolean {
        val previous = saved ?: return false
        val history = view.restoreState(previous) ?: return false
        val item = history.currentItem
        if (!editing) address = files.displayUrl(item?.url.orEmpty())
        titleChanged(view, item?.title)
        val index = history.currentIndex
        canBack = index > 0
        canForward = index >= 0 && index < history.size - 1
        return true
    }

    fun load(view: WebView, page: BrowserPage) {
        resetOpeningFrame()
        replacedUrl = view.url
        loadedPage = page
        view.loadUrl(page.url)
    }

    fun reload(): Boolean {
        if (rendererGone) return false
        val view = view ?: return false
        resetOpeningFrame()
        replacedUrl = view.url
        view.reload()
        return true
    }

    fun pageStarted(view: WebView, url: String?) {
        if (this.view !== view) return
        resetOpeningFrame()
        if (url != null && url == replacedUrl) replacedUrl = null
        error = null
        title = BROWSER_TITLE
        if (!editing) address = files.displayUrl(url.orEmpty())
    }

    fun historyUpdated(view: WebView, url: String?) {
        if (this.view !== view) return
        val editingAddress = editing
        // Reloads and redirects can commit the same URL as the replaced document.
        if (url != null && (!editingAddress || url == replacedUrl) && view.url == url) {
            if (url == replacedUrl) replacedUrl = null
            if (!editingAddress) address = files.displayUrl(url)
        }
        canBack = view.canGoBack()
        canForward = view.canGoForward()
    }

    private fun matchesPage(view: WebView, url: String): Boolean =
        this.view === view && url != replacedUrl && view.url == url

    fun pageFinished(view: WebView, url: String?) {
        if (url == null || this.view !== view) return
        if (!matchesPage(view, url)) {
            val liveUrl = try { view.url } catch (_: Throwable) { null }
            if (liveUrl != null && liveUrl != replacedUrl && isWebUrl(liveUrl)) {
                showPageWhenReady(view, liveUrl)
            }
            return
        }
        if (title == BROWSER_TITLE) titleChanged(view, view.title)
        showPageWhenReady(view, url)
        val request = loadedPage?.toolRequest?.takeIf { !openingFailed && isWebUrl(url) }
        val editingAddress = editing
        if (!editingAddress || request != null) {
            val displayed = files.displayUrl(url)
            if (!editingAddress) address = displayed
            request?.read(view, url, displayed)
        }
    }

    fun pageFailed(view: WebView, message: String, failedUrl: String? = null) {
        if (this.view !== view) return
        val liveUrl = try { view.url } catch (_: Throwable) { null }
        if (failedUrl != null && failedUrl == replacedUrl && liveUrl != failedUrl) return
        cancelRevealFallback(view)
        pendingOpeningFrame = null
        openingFailed = true
        error = message
        loadedPage?.toolRequest?.fail(message)
    }

    fun sslFailed(view: WebView, failedUrl: String?) {
        if (this.view !== view || pageCommitted) return
        val liveUrl = try { view.url } catch (_: Throwable) { null }
        if (!isMainFrameSslError(liveUrl, page?.url, failedUrl)) return
        pageFailed(view, "网页安全证书无效，无法打开", failedUrl)
    }

    fun renderProcessGone(view: WebView, didCrash: Boolean): Boolean {
        if (this.view !== view) return true
        val message = if (didCrash) {
            "网页渲染进程异常退出，请点击刷新重试"
        } else {
            "系统内存不足导致网页重置，请点击刷新重试"
        }
        val activeRequest = loadedPage?.toolRequest
        cancelRevealFallback(view)
        pendingOpeningFrame = null
        replacedUrl = null
        saved = null
        openingFailed = true
        pageCommitted = false
        rendererGone = true
        this.view = null
        loadedPage = null
        canBack = false
        canForward = false
        progress = 100
        error = message
        activeRequest?.fail(message)
        webViewGeneration++
        return true
    }

    fun prepareFreshNavigation() {
        error = null
        if (rendererGone) {
            rendererGone = false
            loadedPage = null
            pageCommitted = false
        }
    }

    fun showPageWhenReady(view: WebView, url: String?) {
        if (url == null || pageCommitted || openingFailed || this.view !== view || url == replacedUrl) return
        val liveUrl = try { view.url } catch (_: Throwable) { null } ?: return
        if (liveUrl == replacedUrl) return
        if (liveUrl != url && !isWebUrl(liveUrl)) return
        if (pendingOpeningFrame?.url == liveUrl) return
        cancelRevealFallback(view)
        val callback = OpeningFrame(view, liveUrl)
        pendingOpeningFrame = callback
        view.postVisualStateCallback(0, callback)
        // On some Android/HyperOS WebView builds, an INVISIBLE WebView may throttle or never
        // deliver postVisualStateCallback; reveal after a short grace window so pages never stay blank.
        val fallback = Runnable {
            if (pendingOpeningFrame === callback) callback.revealIfCurrent()
        }
        pendingRevealFallback = fallback
        view.postDelayed(fallback, VISUAL_STATE_FALLBACK_MS)
    }

    private inner class OpeningFrame(val web: WebView, val url: String) : WebView.VisualStateCallback() {
        override fun onComplete(requestId: Long) {
            revealIfCurrent()
        }

        fun revealIfCurrent() {
            if (pendingOpeningFrame !== this) return
            pendingOpeningFrame = null
            cancelRevealFallback(web)
            val liveUrl = try { web.url } catch (_: Throwable) { null }
            // Allow reveal if still on this WebView and either exact URL matches or an in-flight
            // SPA/redirect moved to another committed URL (not the stale replacedUrl).
            if (this@BrowserSession.view === web && !openingFailed &&
                liveUrl != null && liveUrl != replacedUrl && (liveUrl == url || isWebUrl(liveUrl))
            ) {
                web.visibility = View.VISIBLE
                pageCommitted = true
            }
        }
    }

    private fun cancelRevealFallback(web: WebView?) {
        val fallback = pendingRevealFallback ?: return
        pendingRevealFallback = null
        if (web != null) try { web.removeCallbacks(fallback) } catch (_: Throwable) {}
    }

    private fun resetOpeningFrame() {
        cancelRevealFallback(view)
        pendingOpeningFrame = null
        openingFailed = false
    }

    fun release(view: WebView) {
        val wasCurrent = this.view === view
        if (wasCurrent) {
            resetOpeningFrame()
            replacedUrl = null
            saved = save()
            this.view = null
            loadedPage = null
            pageCommitted = false
        }
        try { view.stopLoading() } catch (_: Throwable) {}
        try { (view.parent as? ViewGroup)?.removeView(view) } catch (_: Throwable) {}
        try { view.destroy() } catch (_: Throwable) {}
    }

    companion object {
        val saver = Saver<BrowserSession, Bundle>(save = { it.save() }, restore = { BrowserSession(it) })
    }
}

/** The engine belongs to the process. A cancelled page only stops waiting for it. */
internal class BrowserEngineStartup {
    private var readiness: CompletableDeferred<Unit>? = null

    suspend fun awaitReady(start: (CompletableDeferred<Unit>) -> Unit) {
        val ready = readiness?.takeUnless { it.isCancelled } ?: CompletableDeferred<Unit>().also {
            readiness = it
            try {
                start(it)
            } catch (failure: Exception) {
                it.completeExceptionally(failure)
            }
        }
        ready.await()
    }
}

private val browserEngineStartup = BrowserEngineStartup()

private suspend fun startBrowserEngine(context: Context) {
    browserEngineStartup.awaitReady { ready ->
        val config = WebViewStartUpConfig.Builder(Dispatchers.IO.asExecutor()).build()
        WebViewCompat.startUpWebView(
            context.applicationContext,
            config,
            object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                override fun onResult(result: WebViewStartUpResult) {
                    ready.complete(Unit)
                }

                override fun onError(error: WebViewStartupException) {
                    ready.completeExceptionally(IllegalStateException("无法启动系统 WebView", error))
                }
            },
        )
    }
}

@Composable
internal fun BrowserScreen(
    target: BrowserTarget,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    toolRequest: BrowserOpenRequest? = null,
) {
    val session = rememberSaveable(target, saver = BrowserSession.saver) {
        BrowserSession().apply { address = target.inputAddress }
    }
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val navigation = remember { arrayOfNulls<Job>(1) }
    val latestTarget by rememberUpdatedState(target)
    val latestToolRequest by rememberUpdatedState(toolRequest)
    fun navigate(target: BrowserTarget, request: BrowserOpenRequest? = null) {
        navigation[0]?.cancel()
        if (request == null) latestToolRequest?.fail("用户切换了网页")
        session.prepareFreshNavigation()
        session.address = target.inputAddress
        navigation[0] = scope.launch {
            try {
                keyboard?.hide()
                focus.clearFocus()
                val url = when (target) {
                    is BrowserTarget.Web -> target.url
                    is BrowserTarget.Document -> withContext(Dispatchers.IO) {
                        session.files.open(target, resolveUserPath(context, target.path))
                    }
                }
                if (session.view == null) session.awaitEngine { startBrowserEngine(context) }
                val page = BrowserPage(url, request)
                session.address = session.files.displayUrl(page.url)
                session.page = page
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val message = failure.message ?: "无法打开这个网页"
                session.error = message
                request?.fail(message)
            }
        }
    }
    LaunchedEffect(target, toolRequest) { navigate(target, toolRequest) }
    DisposableEffect(toolRequest) {
        onDispose { toolRequest?.fail("浏览器已关闭") }
    }
    BackHandler {
        val web = session.view
        if (web?.canGoBack() == true) {
            latestToolRequest?.fail("用户切换了网页")
            web.goBack()
        } else onBack()
    }
    BrowserLifecycleObserver(session)

    val pageColor = MaterialTheme.colorScheme.background
    val heldImePx = LocalHeldImePx.current
    val onReload = remember(session) {
        {
            latestToolRequest?.fail("用户重新加载了网页")
            session.error = null
            if (!session.reload()) {
                val retryTarget = session.page?.url
                    ?.let { browserAddressTarget(session.files.displayUrl(it)) }
                    ?: latestTarget
                navigate(retryTarget)
            }
        }
    }
    val onNavigate: (BrowserTarget) -> Unit = remember(session) { { next -> navigate(next) } }
    val onCopyUrl = remember(session, scope, clipboard, context) {
        {
            val urlText = session.address.trim()
            if (urlText.isNotEmpty()) {
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("url", urlText)))
                }
                Toast.makeText(context.applicationContext, "已复制链接", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val onOpenExternal = remember(session, uriHandler, onNavigate) {
        {
            val liveUrl = session.view?.url?.takeIf(::isWebUrl)
                ?: session.address.trim().takeIf(::isWebUrl)
            if (liveUrl != null) {
                openExternalBrowserUri(uriHandler, liveUrl, onNavigate) { msg -> session.error = msg }
            }
        }
    }
    val rootModifier = remember(modifier, pageColor, heldImePx) {
        modifier
            .fillMaxSize()
            .background(pageColor)
            .preferredFrameRate(FrameRateCategory.High)
            .imePaddingBottom(heldImePx)
    }
    Column(rootModifier.navBarPaddingExcludingIme(heldImePx)) {
        BrowserToolbar(
            session = session,
            onBack = onBack,
            onReload = onReload,
            onCopyUrl = onCopyUrl,
            onOpenExternal = onOpenExternal,
            onNavigate = onNavigate,
        )
        // Never wrap hardware WebView in Modifier.layerBackdrop: BrowserToolbar is an opaque
        // sibling above this Box (no blur overlap), and offscreen GraphicsLayer recording of
        // Chromium WebView during IME/search resizes risks HWUI/RenderThread crashes.
        BrowserContent(
            session,
            uriHandler,
            onNavigate,
            Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@Composable
private fun BrowserLifecycleObserver(session: BrowserSession) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            val view = session.view
            when (event) {
                Lifecycle.Event.ON_RESUME -> view?.onResume()
                Lifecycle.Event.ON_PAUSE -> view?.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

private val BrowserToolbarBaseModifier = Modifier
    .fillMaxWidth()
    .zIndex(1f)
    .preferredFrameRate(FrameRateCategory.High)

@Composable
private fun BrowserToolbar(
    session: BrowserSession,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onCopyUrl: () -> Unit,
    onOpenExternal: () -> Unit,
    onNavigate: (BrowserTarget) -> Unit,
) {
    val pageBg = MaterialTheme.colorScheme.background
    val toolbarModifier = remember(session, pageBg) {
        BrowserToolbarBaseModifier
            .background(pageBg)
            .drawWithContent {
                drawContent()
                if (!session.openingDrawn.isCompleted) session.openingDrawn.complete(Unit)
            }
    }
    Column(modifier = toolbarModifier) {
        BrowserTopBar(session, onBack, onReload, onCopyUrl, onOpenExternal)
        BrowserAddressBar(session, onNavigate)
    }
}

@Composable
private fun BrowserTopBar(
    session: BrowserSession,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onCopyUrl: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val onGoBack = remember(session) {
        {
            session.loadedPage?.toolRequest?.fail("用户切换了网页")
            session.view?.goBack()
            Unit
        }
    }
    val onGoForward = remember(session) {
        {
            session.loadedPage?.toolRequest?.fail("用户切换了网页")
            session.view?.goForward()
            Unit
        }
    }
    PageTopBar(title = session.title, onBack = onBack) {
        BrowserTopBarActions(
            session = session,
            onGoBack = onGoBack,
            onGoForward = onGoForward,
            onReload = onReload,
            onCopyUrl = onCopyUrl,
            onOpenExternal = onOpenExternal,
        )
    }
}

private val BrowserMenuIconModifier = Modifier.size(18.dp)
private val BrowserClearIconModifier = Modifier.size(16.dp)

@Composable
private fun BrowserTopBarActions(
    session: BrowserSession,
    onGoBack: () -> Unit,
    onGoForward: () -> Unit,
    onReload: () -> Unit,
    onCopyUrl: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    var moreOpen by remember { mutableStateOf(false) }
    val hasWebUrl = isWebUrl(session.address.trim()) || session.view?.url?.let(::isWebUrl) == true
    PageTopBarAction(
        com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_left),
        "后退",
        onGoBack,
        enabled = session.canBack,
        glyphSize = 22.dp,
    )
    PageTopBarAction(
        com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_right),
        "前进",
        onGoForward,
        enabled = session.canForward,
        glyphSize = 22.dp,
    )
    PageTopBarAction(
        com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
        "刷新",
        onReload,
    )
    Box {
        PageTopBarAction(
            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_more_vertical),
            "更多操作",
            onClick = { moreOpen = true },
        )
        ActionMenu(
            expanded = moreOpen,
            onDismissRequest = { moreOpen = false },
            overlayPaneTitle = "网页操作",
        ) {
            ActionMenuItem(
                text = { Text("复制链接") },
                leadingIcon = {
                    Icon(
                        com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy),
                        contentDescription = null,
                        modifier = BrowserMenuIconModifier,
                    )
                },
                enabled = session.address.isNotBlank(),
                onClick = {
                    moreOpen = false
                    onCopyUrl()
                },
            )
            if (hasWebUrl) {
                ActionMenuItem(
                    text = { Text("在外部浏览器打开") },
                    leadingIcon = {
                        Icon(
                            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_globe),
                            contentDescription = null,
                            modifier = BrowserMenuIconModifier,
                        )
                    },
                    onClick = {
                        moreOpen = false
                        onOpenExternal()
                    },
                )
            }
        }
    }
}

private val BrowserUrlKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go)
private val BrowserAddressRowPadding = Modifier.padding(start = 16.dp, end = 4.dp, bottom = 8.dp)
private val BrowserAddressRowPlainModifier = Modifier.fillMaxWidth().then(BrowserAddressRowPadding)
private val BrowserErrorOuterModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
private val BrowserErrorInnerModifier = Modifier.fillMaxWidth().padding(12.dp)
private val BrowserWebViewFillModifier = Modifier.fillMaxSize()
private val BrowserOpeningFadeIn = fadeIn(tween(140))
private val BrowserOpeningFadeOut = fadeOut(tween(180))
private val BrowserProgressTween = tween<Float>(durationMillis = 160, easing = FastOutSlowInEasing)
private val BrowserProgressFadeTween = tween<Float>(durationMillis = 160, easing = FastOutSlowInEasing)
private val BrowserProgressTrackHeight = 3.dp

@Composable
private fun BrowserAddressBar(
    session: BrowserSession,
    onNavigate: (BrowserTarget) -> Unit,
) {
    val onSubmit = remember(session, onNavigate) {
        {
            val destination = browserAddressTarget(session.address)
            if (destination != null) onNavigate(destination) else session.error = "请输入网址或 HTML 文件路径"
        }
    }
    val onAddressChange = remember(session) { { value: String -> session.address = value } }
    val onAddressFocus = remember(session) { { state: FocusState -> session.editing = state.isFocused } }
    val keyboardActions = remember(onSubmit) { KeyboardActions(onGo = { onSubmit() }) }
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val cutoutInsets = if (useMiuix) WindowInsets.displayCutout else null
    val rowModifier = remember(useMiuix, cutoutInsets) {
        if (cutoutInsets != null) {
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(cutoutInsets.only(WindowInsetsSides.Horizontal))
                .then(BrowserAddressRowPadding)
        } else {
            BrowserAddressRowPlainModifier
        }
    }
    Row(
        rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fieldModifier = remember(onAddressFocus) {
            Modifier.weight(1f).onFocusChanged(onAddressFocus)
        }
        CompactOutlinedTextField(
            value = session.address,
            onValueChange = onAddressChange,
            modifier = fieldModifier,
            placeholder = { Text("输入网址或 HTML 文件路径") },
            trailingIcon = if (session.editing && session.address.isNotEmpty()) {
                {
                    SuixingIconButton(onClick = { session.address = "" }) {
                        Icon(
                            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_x),
                            contentDescription = "清空地址栏",
                            modifier = BrowserClearIconModifier,
                        )
                    }
                }
            } else null,
            singleLine = true,
            keyboardOptions = BrowserUrlKeyboardOptions,
            keyboardActions = keyboardActions,
        )
        SuixingTextButton(onClick = onSubmit) { Text("前往") }
    }
}

@Composable
private fun BrowserErrorBanner(session: BrowserSession) {
    session.error?.let { message ->
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            modifier = BrowserErrorOuterModifier,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                modifier = BrowserErrorInnerModifier,
            )
        }
    }
}

@Composable
private fun BrowserContent(
    session: BrowserSession,
    uriHandler: UriHandler,
    navigate: (BrowserTarget) -> Unit,
    modifier: Modifier,
) {
    Column(modifier.clipToBounds()) {
        BrowserErrorBanner(session)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            BrowserWebView(
                session = session,
                uriHandler = uriHandler,
                navigate = navigate,
                modifier = BrowserWebViewFillModifier,
            )
            BrowserOpeningIndicator(session = session, modifier = Modifier.align(Alignment.Center))
            BrowserLoadingProgressBar(session = session, modifier = Modifier.align(Alignment.TopCenter))
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BrowserWebView(
    session: BrowserSession,
    uriHandler: UriHandler,
    navigate: (BrowserTarget) -> Unit,
    modifier: Modifier,
) {
    val page = session.page ?: return
    if (session.rendererGone) return
    key(session.webViewGeneration) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                visibility = View.INVISIBLE
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                try {
                    val cookies = CookieManager.getInstance()
                    cookies.setAcceptCookie(true)
                    cookies.setAcceptThirdPartyCookies(this, true)
                } catch (_: Throwable) {}
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView, newProgress: Int) {
                        if (session.view === view) {
                            session.progress = newProgress
                            if (newProgress >= 80 && session.showOpening) {
                                session.showPageWhenReady(view, view.url)
                            }
                        }
                    }
                    override fun onReceivedTitle(view: WebView, title: String?) {
                        session.titleChanged(view, title)
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        session.files.response(request.url.toString())

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (request.isForMainFrame && request.hasGesture()) {
                            session.loadedPage?.toolRequest?.fail("用户切换了网页")
                        }
                        val url = request.url.toString()
                        val scheme = request.url.scheme
                        if (isWebUrl(url) || scheme == "about" || scheme == "data" || scheme == "blob") return false
                        if (!request.isForMainFrame) return true
                        if (!request.hasGesture()) {
                            val fallback = browserIntentFallbackUrl(url)
                            if (fallback != null) navigate(BrowserTarget.Web(fallback))
                            return true
                        }
                        val document = browserTargetFromUri(url)
                        if (document != null) {
                            navigate(document)
                        } else {
                            openExternalBrowserUri(uriHandler, url, navigate) { message ->
                                session.error = message
                            }
                        }
                        return true
                    }

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        session.pageStarted(view, url)
                    }

                    override fun onPageCommitVisible(view: WebView, url: String?) {
                        session.showPageWhenReady(view, url)
                    }

                    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                        session.historyUpdated(view, url)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        session.pageFinished(view, url)
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame && !isBenignNavigationAbort(error.description?.toString())) {
                            session.pageFailed(view, "网页加载失败：${error.description}", request.url?.toString())
                        }
                    }

                    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                        handler.cancel()
                        session.sslFailed(view, error.url)
                    }

                    override fun onReceivedHttpError(
                        view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse,
                    ) {
                        if (request.isForMainFrame) {
                            session.loadedPage?.toolRequest?.fail("网页请求失败（HTTP ${errorResponse.statusCode}）")
                        }
                    }

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
                        session.renderProcessGone(view, detail.didCrash())
                }
                session.view = this
                if (page.toolRequest == null && session.restore(this)) session.loadedPage = page
            }
        },
        update = { web ->
            if (session.loadedPage !== page) {
                session.load(web, page)
            }
        },
        onRelease = { session.release(it) },
    )
    }
}

private const val VISUAL_STATE_FALLBACK_MS = 350L

internal fun isBenignNavigationAbort(description: String?): Boolean =
    description != null && description.contains("ERR_ABORTED", ignoreCase = true)

internal fun isMainFrameSslError(liveUrl: String?, requestedUrl: String?, failedUrl: String?): Boolean {
    if (failedUrl.isNullOrBlank()) return true
    val target = liveUrl?.takeIf { it.isNotBlank() } ?: requestedUrl?.takeIf { it.isNotBlank() } ?: return true
    return failedUrl == target ||
        runCatching {
            val a = java.net.URI(failedUrl)
            val b = java.net.URI(target)
            a.host != null && a.host.equals(b.host, ignoreCase = true)
        }.getOrDefault(false)
}

internal fun browserIntentFallbackUrl(url: String): String? {
    if (!url.startsWith("intent:", ignoreCase = true)) return null
    val fragment = url.substringAfter("#Intent;", missingDelimiterValue = "")
    if (fragment.isEmpty()) return null
    for (part in fragment.split(';')) {
        if (part.startsWith("S.browser_fallback_url=")) {
            val raw = part.removePrefix("S.browser_fallback_url=")
            val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
            return decoded.takeIf(::isWebUrl)
        }
    }
    return null
}

/**
 * Compose's AndroidUriHandler wraps ActivityNotFoundException in IllegalArgumentException,
 * and custom deep links on search engines (baiduboxapp://, intent://, etc.) can also throw
 * SecurityException. Catch all of them so tapping a search result never crashes the app.
 */
internal fun openExternalBrowserUri(
    uriHandler: UriHandler,
    url: String,
    navigate: (BrowserTarget) -> Unit,
    onError: (String) -> Unit,
) {
    try {
        uriHandler.openUri(url)
    } catch (_: ActivityNotFoundException) {
        val fallback = browserIntentFallbackUrl(url)
        if (fallback != null) navigate(BrowserTarget.Web(fallback)) else onError("没有可打开此链接的应用")
    } catch (_: IllegalArgumentException) {
        val fallback = browserIntentFallbackUrl(url)
        if (fallback != null) navigate(BrowserTarget.Web(fallback)) else onError("没有可打开此链接的应用")
    } catch (_: SecurityException) {
        val fallback = browserIntentFallbackUrl(url)
        if (fallback != null) navigate(BrowserTarget.Web(fallback)) else onError("没有可打开此链接的应用")
    }
}

@Composable
private fun BrowserOpeningIndicator(
    session: BrowserSession,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = session.showOpening,
        enter = BrowserOpeningFadeIn,
        exit = BrowserOpeningFadeOut,
        modifier = modifier.preferredFrameRate(FrameRateCategory.High),
    ) {
        Text(
            "正在打开网页…",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

internal fun browserProgressTarget(progress: Int, hasError: Boolean): Float = when {
    hasError -> 0f
    progress < 100 -> progress.coerceIn(0, 100) / 100f
    else -> 1f
}

internal fun shouldSnapBrowserProgress(
    targetProgress: Float,
    currentProgress: Float,
    alphaValue: Float,
    alphaTarget: Float,
): Boolean = targetProgress < currentProgress || (alphaValue <= 0.001f && alphaTarget <= 0.001f)

@Composable
private fun BrowserLoadingProgressBar(
    session: BrowserSession,
    modifier: Modifier = Modifier,
) {
    val progressAnim = remember(session) { Animatable(0f) }
    val alphaAnim = remember(session) { Animatable(0f) }
    LaunchedEffect(session) {
        launch {
            snapshotFlow { session.progress < 100 && session.error == null }
                .distinctUntilChanged()
                .collect { visible ->
                    if (visible && progressAnim.value >= 0.99f) progressAnim.snapTo(0f)
                    alphaAnim.animateTo(if (visible) 1f else 0f, BrowserProgressFadeTween)
                }
        }
        snapshotFlow {
            browserProgressTarget(session.progress, session.error != null)
        }.distinctUntilChanged().collectLatest { targetProgress ->
            if (shouldSnapBrowserProgress(targetProgress, progressAnim.value, alphaAnim.value, alphaAnim.targetValue)) {
                progressAnim.snapTo(targetProgress)
            } else {
                progressAnim.animateTo(targetProgress, BrowserProgressTween)
            }
        }
    }
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val indicatorColor = if (useMiuix) MiuixTheme.colorScheme.primary else MaterialTheme.colorScheme.primary
    val trackColor = if (useMiuix) {
        MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
    }
    val barModifier = remember(modifier, progressAnim, alphaAnim, indicatorColor, trackColor) {
        modifier
            .fillMaxWidth()
            .height(BrowserProgressTrackHeight)
            .preferredFrameRate(FrameRateCategory.High)
            .drawWithCache {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                onDrawBehind {
                    val alpha = alphaAnim.value
                    if (alpha <= 0.001f) return@onDrawBehind
                    val fraction = progressAnim.value.coerceIn(0f, 1f)
                    drawRect(color = trackColor, alpha = alpha)
                    if (fraction > 0f) {
                        drawRoundRect(
                            color = indicatorColor,
                            alpha = alpha,
                            size = Size(width = size.width * fraction, height = size.height),
                            cornerRadius = radius,
                        )
                    }
                }
            }
    }
    Spacer(barModifier)
}

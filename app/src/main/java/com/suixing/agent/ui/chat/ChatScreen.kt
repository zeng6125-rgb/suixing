package com.suixing.agent.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.suixing.agent.core.Core
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.browser.BrowserPreviewWindow
import com.suixing.agent.ui.browser.BrowserTarget
import com.suixing.agent.ui.browser.LocalOpenBrowser
import com.suixing.agent.ui.browser.LocalPreviewBrowser
import com.suixing.agent.ui.browser.browserDocument
import com.suixing.agent.ui.chat.markdown.LocalPathClick
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.LocalSetSelectionActive
import com.suixing.agent.ui.components.MiuixGlassSceneHost
import com.suixing.agent.ui.theme.LocalDarkTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal val SUGGESTIONS = listOf(
    "看看现在屏幕上是什么",
    "把下载目录里最新的三个文件列出来",
    "搜一下今天有什么科技新闻",
    "打开设置看看还剩多少存储空间",
)

private val ChatScreenHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val ZeroWindowInsets = WindowInsets(0, 0, 0, 0)

/** 聊天页：常驻的会话正文、输入区与右侧回合导航条。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    /** The generation popup's empty-list escape hatch into the model settings page. */
    onOpenSettings: () -> Unit = {},
    /** 顶栏溢出菜单：拉起系统浏览器 / 打开内置终端页。 */
    onOpenBrowser: () -> Unit = {},
    onOpenTerminal: () -> Unit = {},
    onViewSubagents: (String, String?) -> Unit = { _, _ -> },
) {
    val actions = remember(viewModel) { ChatScreenActions(viewModel) }
    val state by actions.screenState.collectAsStateWithLifecycle()
    val accessibleActions = rememberChatAccessibility(state.conversationId)
    val subagentUi = remember(state.conversationId, onViewSubagents) {
        SubagentUiState { id -> onViewSubagents(state.conversationId, id) }
    }
    // Only changes consumed by this page and its children invalidate the screen integration.
    // Floating-console geometry is excluded; voice/model settings still reach their consumers.
    val settings by remember {
        Core.settings.flow.distinctUntilChanged { a, b -> a.sameForChat(b) }
    }.collectAsStateWithLifecycle(initialValue = remember { Core.settings.peekOrDefault() })
    val positionStorageReady by Core.conversationViewports.ready.collectAsStateWithLifecycle()
    val openingBookmark = remember(state.conversationId, positionStorageReady) {
        if (positionStorageReady) Core.conversationViewports.get(state.conversationId) else null
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // The unsent text is the view model's, keyed by conversation: typing here, opening
    // another chat and coming back restores exactly what was left, and nothing leaks
    // across the switch.
    // What `/` can run here: the same persona filter the agent run uses, with the goal alias.
    // MCP connects and drops tools after this screen composed; the registry's revision is
    // what makes the slash list follow it (issue #76 F-05).
    val catalogRevision by Core.tools.catalogRevision.collectAsStateWithLifecycle()
    val slashTools = remember(state.assistantId, settings.assistants, settings.activeAssistantId, catalogRevision) {
        val assistant = settings.assistant(state.assistantId) ?: settings.activeAssistant()
        val disabled = assistant?.disabledTools?.toSet().orEmpty()
        slashCommands(
            Core.tools.excluding(disabled).all()
                .map { tool ->
                    tool.spec.name to tool.spec.description.lineSequence().firstOrNull().orEmpty()
                },
        )
    }

    val dialogs = rememberChatDialogState(state)
    val inputBindings = rememberChatInputBindings(state, actions, scope, snackbarHostState, dialogs)
    val editMessage = remember(dialogs) { { message: StoredMessage -> dialogs.editing = message } }
    val composerHState = remember { mutableStateOf(0.dp) }
    val composerH by composerHState
    val composerHeightProvider = remember(composerHState) { { composerHState.value } }
    // Pass IME height as State so bottom-avoiding layout/draw nodes read it without recomposing ChatScreen.
    val imePxState = LocalHeldImePx.current
    val navBarPx = with(LocalDensity.current) { WindowInsets.navigationBars.getBottom(this) }
    // Freeze bottom padding while reading history (null sentinel until first seeded, keyed per conversation).
    val heldFootprintState = remember(state.conversationId) { mutableStateOf<Dp?>(null) }
    var heldFootprint by heldFootprintState
    val heldFootprintProvider = remember(heldFootprintState) { { heldFootprintState.value } }
    val stackFootprint = with(LocalDensity.current) {
        // composerH excludes COMPOSER_BOTTOM_PAD; add 12dp transcript air plus navBar inset as contentPadding.
        composerH + COMPOSER_BOTTOM_PAD + 12.dp + navBarPx.toDp()
    }

    val latestUserAt = remember(state.conversationId, state.messagesRevision) {
        state.messages.lastOrNull { it.role == Roles.USER }?.timestamp ?: 0L
    }


    val live by actions.liveActive.collectAsStateWithLifecycle()
    val transcript = rememberChatTranscriptProjection(state, positionStorageReady, openingBookmark, live)
    val messagePositions = transcript.messagePositions
    val shownTurns = transcript.shownTurns
    val visible = transcript.visible
    val rowKeys = transcript.rowKeys
    val rowKeyIndices = transcript.rowKeyIndices
    val viewport = transcript.viewport
    val rowOffset = transcript.rowOffset
    val listState = transcript.listState
    val itemCount = transcript.itemCount
    // Content activity is observed separately; the reply card itself exists from run start.
    // 流式气泡开关与 pin 信号都只需要「有没有活内容」这个布尔：
    // 收 VM 的 liveActive（distinct 去抖），思考期的 40ms 批次不再重组整屏。

    val contextReadout = rememberChatContextReadout(state, settings, messagePositions, viewport, actions, catalogRevision)

    val runPresentation = rememberChatRunPresentation(state)
    val reasoningExpansion = runPresentation.reasoningExpansion
    // Reading is natively top-anchored; explicit follow-to-end lives in ChatScroll.kt.
    // A swipe disables following, so neither streaming nor settlement seeks the list.

    val gesture = remember { ChatReadingGesture() }
    val viewConfig = LocalViewConfiguration.current
    val selectionFocus = LocalFocusManager.current
    val selectionTracker = remember(state.conversationId) { SelectionFocusTracker() }
    val setSelectionActive = LocalSetSelectionActive.current
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val overscrollHost = rememberVerticalMiuixOverscrollHost(enabled = useMiuix)
    val overscrollActiveNow: () -> Boolean = remember(overscrollHost) {
        { overscrollHost?.active == true }
    }
    val gesturePressedNow = remember(gesture) { { gesture.pressed } }
    val gestureGuardNow = remember(gesture) { { gesture.pressGuardOn } }
    val scroll = rememberChatScroll(
        // 内容版本：消息条数 + 流式/思考字符数。只在真正"长高"时变，滚动本身不会触发。
        listState = listState,
        autoFollow = settings.autoFollow,
        pressedNow = gesturePressedNow,
        guardNow = gestureGuardNow,
        conversationId = state.conversationId,
        initialFollowing = openingBookmark?.followLatest != false,
        overscrollActiveNow = overscrollActiveNow,
    )


    val transcriptPosition = rememberChatReadingPosition(
        state, settings, transcript, gesture, scroll, reasoningExpansion, overscrollActiveNow,
    )

    val prepareRows = rememberChatMarkdownPreparation(state, transcript, actions)
    val contentReadiness = remember(viewport) { ViewportContentReadiness() }
    val earlierPaging = rememberChatEarlierPaging(
        state, transcript, actions, scope, scroll, gesture, live,
        transcriptPosition, prepareRows, contentReadiness, overscrollActiveNow,
    )
    val loadingEarlier by earlierPaging.loading
    val loadEarlier = earlierPaging.onLoad
    key(state.conversationId) {
        BindConversationViewport(
            viewport, actions, scroll, visible, rowKeys, rowKeyIndices, rowOffset, itemCount, shownTurns, state.turnCount,
            MaterialTheme.typography.bodyMedium.fontSize.value * LocalDensity.current.fontScale,
            positionStorageReady, state.messagesRevision, prepareRows, contentReadiness,
            visible.isNotEmpty() || live || state.runningHere,
        )
    }
    // Observe stickToBottom inside snapshotFlow so scroll flips never recompose ChatScreen.
    // Wait until composerH has its first measured height before freezing heldFootprint for readers.
    val latestStackFootprint = rememberUpdatedState(stackFootprint)
    LaunchedEffect(scroll) {
        snapshotFlow {
            if (composerHState.value <= 0.dp) null else scroll.stickToBottom to latestStackFootprint.value
        }.collect { sample ->
            if (sample == null) return@collect
            val (stick, footprint) = sample
            if (stick || heldFootprint == null) heldFootprint = footprint
        }
    }

    val revealGuardSpec = rememberChatSelectionGuard(gesture, listState, scroll, viewConfig, setSelectionActive)
    PruneChatPresentation(actions, scroll, transcript, runPresentation)
    val bubbleMaxWidth = with(LocalConfiguration.current) { screenWidthDp.dp } *
        settings.bubbleWidthFraction

    val latestTranscript = rememberUpdatedState(transcript)
    val latestPrepareRows = rememberUpdatedState(prepareRows)

    fun jumpToLatest() {
        scroll.latestRequestGeneration++
        viewport.followOverride = true
        val conversationId = scroll.conversationId
        val currentTranscript = latestTranscript.value
        val token = ++currentTranscript.navigationToken[0]
        val totalItems = maxOf(listState.layoutInfo.totalItemsCount, currentTranscript.itemCount)
        val mode = chooseLatestNavigationMode(
            presented = viewport.presented,
            entranceProgress = viewport.entrance.value,
            canScrollForward = listState.canScrollForward,
            totalItemsCount = totalItems,
        )
        if (mode == LatestNavigationMode.SmoothGlide) {
            scroll.beginLatestGlide(token, currentTranscript.page.turns, currentTranscript.currentReadingTurn.value)
        }
        currentTranscript.navigationJob[0]?.cancel()
        if (mode == LatestNavigationMode.ImmediatePin) {
            scroll.allowBottomResume = true
            scroll.stickToBottom = true
            if (viewport.presented) scroll.restoring = false
            transcriptPosition.requestLatest()
            val syncLast = totalItems - 1
            if (syncLast >= 0) {
                listState.requestScrollToItem(syncLast, TRANSCRIPT_END_OFFSET)
            }
            currentTranscript.navigationJob[0] = scope.launch {
                try {
                    if (token != currentTranscript.navigationToken[0] ||
                        scroll.conversationId != conversationId ||
                        !scroll.stickToBottom
                    ) return@launch
                    if (listState.canScrollForward) {
                        listState.pinToBottomForced(latestTranscript.value.itemCount)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                } finally {
                    if (token == currentTranscript.navigationToken[0] &&
                        scroll.conversationId == conversationId &&
                        scroll.stickToBottom
                    ) {
                        if (viewport.presented) scroll.restoring = false
                        transcriptPosition.requestLatest()
                    }
                }
            }
            return
        }

        transcriptPosition.rebaseAfterNavigation()
        val tailRows = openingViewportRows(currentTranscript.visible, currentTranscript.visible.lastIndex)
        val glide = scope.launch {
            try {
                navigateTranscriptToLatest(
                    listState = listState,
                    navigation = viewport.navigation,
                    tailRows = tailRows,
                    prepareRows = latestPrepareRows.value,
                    shouldContinue = {
                        token == currentTranscript.navigationToken[0] &&
                            scroll.conversationId == conversationId &&
                            scroll.stickToBottom
                    },
                    prepScope = scope,
                )
                if (token == currentTranscript.navigationToken[0] &&
                    scroll.conversationId == conversationId &&
                    scroll.stickToBottom &&
                    listState.canScrollForward
                ) {
                    listState.pinToBottomForced(latestTranscript.value.itemCount)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (token == currentTranscript.navigationToken[0] &&
                    scroll.conversationId == conversationId &&
                    scroll.stickToBottom &&
                    listState.canScrollForward
                ) {
                    try {
                        listState.pinToBottomForced(latestTranscript.value.itemCount)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                if (token == currentTranscript.navigationToken[0] &&
                    scroll.conversationId == conversationId
                ) {
                    if (viewport.presented) scroll.restoring = false
                    if (scroll.stickToBottom) {
                        transcriptPosition.requestLatest()
                    } else {
                        transcriptPosition.rebaseAfterNavigation()
                    }
                }
            }
        }
        currentTranscript.navigationJob[0] = glide
        // 触摸可能在协程开始前就取消追底。
        glide.invokeOnCompletion { scroll.finishTurnNavigation(token) }
    }
    val onComposerHeightChanged: (Dp) -> Unit = remember(composerHState) {
        { if (composerHState.value != it) composerHState.value = it }
    }
    val onJumpToLatest: () -> Unit = remember(scroll, viewport, transcriptPosition, listState, scope) {
        { jumpToLatest() }
    }

    // 顶部提示条已移除，这里不再需要倒计时收起它的定时器（失败原因画在转录里的红色回执卡上）。
    val previewTarget = remember(state.conversationId) { mutableStateOf<BrowserTarget?>(null) }
    val preview: (BrowserTarget) -> Unit = remember(previewTarget) { { previewTarget.value = it } }
    val openBrowser = LocalOpenBrowser.current
    val openFolder = com.suixing.agent.ui.files.LocalOpenFolder.current
    val workspace = com.suixing.agent.ui.files.LocalChatWorkspace.current
    val onPathMenu: (String) -> Unit = remember(preview, openFolder, workspace, dialogs, scope) { { path ->
        scope.launch {
            try {
                val document = browserDocument(path)
                val (file, directory) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val root = workspace ?: com.suixing.agent.tools.workspaceDir(Core.appContext)
                    val file = com.suixing.agent.tools.resolveUserPath(root, document?.path ?: path).canonicalFile
                    file to file.isDirectory
                }
                when {
                    directory && openFolder != null -> openFolder(file, false)
                    document != null -> preview(document.copy(path = file.absolutePath))
                    else -> dialogs.pathMenuPath = file.absolutePath
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { snackbarHostState.showSnackbar(failure.message ?: "无法打开此路径") }
        }
    } }
    val onOpenSubagent = remember(subagentUi) { { id: String -> subagentUi.show(id) } }
    CompositionLocalProvider(
        LocalPathClick provides onPathMenu,
        LocalPreviewBrowser provides preview,
        LocalAccessibleChatActions provides accessibleActions,
        LocalOpenSubagent provides onOpenSubagent,
    ) {
    Scaffold(
        modifier = ChatScreenHighFrameRateModifier,
        containerColor = MaterialTheme.colorScheme.background,
        // No topBar slot: the header floats over the transcript as three discs, so the
        // scaffold must not reserve a strip for it — content scrolling behind the
        // buttons is the whole point of the floating header.
        contentWindowInsets = ZeroWindowInsets,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        val pageBackground = MaterialTheme.colorScheme.background
        val canvasColor = if (useMiuix) pageBackground else MaterialTheme.colorScheme.surface
        val canvas = if (!useMiuix && !LocalDarkTheme.current) {
            val tint = MaterialTheme.colorScheme.primary
            remember(canvasColor, tint) {
                Brush.verticalGradient(listOf(canvasColor, tint.copy(alpha = 0.06f)))
            }
        } else null
        Box(
            Modifier
                .fillMaxSize()
                .then(if (canvas == null) Modifier else Modifier.background(canvas))
                .padding(padding),
        ) {
            val renderViewport: @Composable () -> Unit = {
                ChatTranscriptViewport(
                    state, settings, transcript, contextReadout, runPresentation, actions, inputBindings,
                    transcriptPosition, revealGuardSpec, gesture, scroll, selectionTracker, viewConfig,
                    selectionFocus, setSelectionActive, composerH, navBarPx, imePxState,
                    heldFootprintProvider, stackFootprint, bubbleMaxWidth, live,
                    loadingEarlier, loadEarlier, editMessage, onOpenSettings,
                    earlierPaging.onItemsComposed,
                )
            }
            val renderBackground: @Composable () -> Unit = {
                if (overscrollHost != null) {
                    CompositionLocalProvider(
                        LocalViewportContentReadiness provides contentReadiness,
                        // 保留 Miuix 弹性过卷体验，同时通过 VerticalOnlyOverscrollFactory 锁死纯纵向过卷，
                        // 并把弹簧回弹状态同步给 TranscriptPosition / ChatScroll，让弹性与锚定完美融合。
                        androidx.compose.foundation.LocalOverscrollFactory provides overscrollHost.factory,
                        content = renderViewport,
                    )
                } else {
                    CompositionLocalProvider(
                        LocalViewportContentReadiness provides contentReadiness,
                        content = renderViewport,
                    )
                }
            }
            val renderOverlays: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {
                ChatScreenHeader(state.title, actions, contextReadout, subagentUi, canvasColor, onOpenBrowser, onOpenTerminal)

                ChatTurnNavigation(state.conversationId, state.runningHere, state.liveRunId, transcript, live, actions, scope, scroll,
                    transcriptPosition, prepareRows, imePxState)

                ChatComposerPanel(
                    state, settings, actions, inputBindings, dialogs, contextReadout, subagentUi,
                    slashTools, latestUserAt, scope, snackbarHostState, scroll, itemCount, navBarPx, imePxState,
                    onOpenSettings, onJumpToLatest, onHeightChanged = onComposerHeightChanged,
                )
                JumpToLatestButton(
                    scroll = scroll,
                    loading = state.loading,
                    composerHeight = composerHeightProvider,
                    imePxState = imePxState,
                    navBarPx = navBarPx,
                    onClick = onJumpToLatest,
                )
            }
            // Only enter MiuixAdaptersKt when MIUIX glass is enabled so JDK-17 unit tests never load classfile-65 Backdrop.
            if (com.suixing.agent.ui.theme.LocalMiuixGlass.current) {
                MiuixGlassSceneHost(
                    backdropColor = pageBackground,
                    backgroundContent = renderBackground,
                    overlayContent = renderOverlays,
                )
            } else {
                renderBackground()
                renderOverlays()
            }
            previewTarget.value?.let { target ->
                key(target) {
                    BrowserPreviewWindow(
                        target = target,
                        modifier = Modifier.fillMaxSize().statusBarsPadding()
                            .padding(start = 12.dp, end = 12.dp, top = 60.dp, bottom = stackFootprint),
                        keyboardInset = { (imePxState.value - navBarPx).coerceAtLeast(0) },
                        onDismiss = { previewTarget.value = null },
                        onExpand = {
                            previewTarget.value = null
                            openBrowser?.invoke(target)
                        },
                    )
                }
            }
        }
        ChatInlineOverlays(state.todos, settings, dialogs, inputBindings, composerH, onOpenSettings)
    }
    }

    ChatDialogs(state, settings, dialogs, actions, scope, snackbarHostState)

}


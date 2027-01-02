@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.suixing.agent.ui

import android.app.ActivityManager
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import com.suixing.agent.ui.components.ImeTransitionCoordinator
import com.suixing.agent.ui.components.LocalComposerImeReservePx
import com.suixing.agent.ui.components.LocalImeLayoutPx
import com.suixing.agent.ui.components.imeFrameHeldPx
import com.suixing.agent.ui.components.imeFrameLayoutPx
import com.suixing.agent.ui.components.imeFrameReservePx
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import com.suixing.agent.ui.drawer.SuixingDrawer
import com.suixing.agent.ui.drawer.drawerHomeCornerFraction
import com.suixing.agent.ui.drawer.rememberSuixingDrawerState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.Conversation
import com.suixing.agent.service.FloatConsoleService
import com.suixing.agent.service.ChatCompletionNotifications
import com.suixing.agent.ui.assistant.AssistantEditor
import com.suixing.agent.ui.assistant.AssistantSheet
import com.suixing.agent.ui.capability.CapabilityScreen
import com.suixing.agent.ui.browser.BROWSER_ROUTE
import com.suixing.agent.ui.browser.BrowserScreen
import com.suixing.agent.ui.browser.BrowserTarget
import com.suixing.agent.ui.browser.BrowserUriHandler
import com.suixing.agent.ui.browser.LocalOpenBrowser
import com.suixing.agent.ui.browser.browserRoute
import com.suixing.agent.ui.automation.UI_AUTOMATION_ROUTE
import com.suixing.agent.ui.automation.UiAutomationScreen
import com.suixing.agent.ui.chat.ChatScreen
import com.suixing.agent.ui.chat.REVEAL_EASING
import com.suixing.agent.ui.chat.SubagentListScreen
import com.suixing.agent.ui.chat.SubagentConversationScreen
import com.suixing.agent.ui.chat.SwitchLoadingIndicatorHost
import com.suixing.agent.ui.chat.ChatViewModel
import com.suixing.agent.ui.chat.ObserveConversationRead
import com.suixing.agent.ui.terminal.TerminalScreen
import com.suixing.agent.ui.components.FullScreenOverlay
import com.suixing.agent.ui.components.LocalDrawerBusy
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.LocalOpenSidebar
import com.suixing.agent.ui.components.LocalSetSelectionActive
import com.suixing.agent.ui.components.OnboardingOverlay
import com.suixing.agent.ui.components.imePaddingBottom
import com.suixing.agent.ui.drawer.DRAWER_SHEET_WIDTH
import com.suixing.agent.ui.drawer.DRAWER_CLOSE_SPEC
import com.suixing.agent.ui.drawer.DRAWER_OPEN_SPEC
import com.suixing.agent.ui.drawer.Drawer
import com.suixing.agent.ui.drawer.DrawerBackHandler
import com.suixing.agent.ui.drawer.DrawerHomeCardRim
import com.suixing.agent.ui.drawer.HOME_CORNER_STEPS
import com.suixing.agent.ui.drawer.drawHomeCardShadow
import com.suixing.agent.ui.drawer.drawerHomeCornerStep
import com.suixing.agent.ui.extension.ExtensionScreen
import com.suixing.agent.ui.files.FilesScreen
import com.suixing.agent.ui.files.LocalChatWorkspace
import com.suixing.agent.ui.files.LocalOpenFolder
import com.suixing.agent.ui.onboarding.OnboardingHost
import com.suixing.agent.ui.schedules.SchedulesScreen
import com.suixing.agent.ui.settings.AboutScreen
import com.suixing.agent.ui.settings.AssistantScreen
import com.suixing.agent.ui.settings.ProfileScreen
import com.suixing.agent.ui.settings.SettingsPageRoute
import com.suixing.agent.ui.settings.SUBAGENT_SETTINGS_ROUTE
import com.suixing.agent.ui.settings.SettingsScreen
import com.suixing.agent.ui.settings.ToolsScreen
import com.suixing.agent.ui.tasks.TasksScreen
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.LocalDrawerSurfaceColor
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
/**
 * Home layer corner radius matching typical physical display corners (`radius / (density / 160)`).
 * Quantized into pre-allocated shapes so drawer open/close frames never allocate outlines.
 */
private const val SCREEN_CORNER_DP = 57.33f
private val HomeCornerShapes: Array<Shape> = Array(HOME_CORNER_STEPS + 1) { step ->
    when (step) {
        0 -> RectangleShape
        HOME_CORNER_STEPS -> RoundedCornerShape(SCREEN_CORNER_DP.dp)
        else -> RoundedCornerShape((SCREEN_CORNER_DP * step / HOME_CORNER_STEPS).dp)
    }
}

internal fun drawerHomeCornerShape(progress: Float): Shape =
    HomeCornerShapes[drawerHomeCornerStep(progress)]

private const val BROWSER_HOME_URL = "https://github.com/zeng6125-rgb/suixing"

private val SETTINGS_SUBROUTES = listOf(
    "settings/model",
    "settings/conversation",
    SUBAGENT_SETTINGS_ROUTE,
    "settings/appearance",
    com.suixing.agent.ui.settings.PLUGINS_SKILLS_ROUTE,
    com.suixing.agent.ui.settings.SSH_SETTINGS_ROUTE,
    "settings/network",
    "settings/data",
    "settings/chats",
    "settings/storage",
    "settings/usage",
    "settings/perf",
)

private val FullSizeModifier = Modifier.fillMaxSize()
private val OverlayTapShieldModifier = Modifier.pointerInput(Unit) { detectTapGestures { } }
private val NavHostCoveredModifier = FullSizeModifier.then(
    OverlayTapShieldModifier.preferredFrameRate(FrameRateCategory.High),
)
private val OnboardingRevealSpec = tween<Float>(420, easing = REVEAL_EASING)
private val LoadingIndicatorFadeSpec = tween<Float>(LOADING_INDICATOR_FADE_MS, easing = FastOutSlowInEasing)
private val RevealCrossfadeSpec = tween<Float>(REVEAL_CROSSFADE_MS, easing = FastOutSlowInEasing)
private val NavEnterSlide = slideInHorizontally(animationSpec = PageMotion.intOffsetSpec(entering = true)) { fullWidth -> fullWidth }
private val NavExitSlide = slideOutHorizontally(animationSpec = PageMotion.intOffsetSpec(entering = true)) { fullWidth ->
    -(fullWidth * PageMotion.DEPTH_FRACTION).toInt()
}
private val NavPopEnterSlide = slideInHorizontally(animationSpec = PageMotion.intOffsetSpec(entering = false)) { fullWidth ->
    -(fullWidth * PageMotion.DEPTH_FRACTION).toInt()
}
private val NavPopExitSlide = slideOutHorizontally(animationSpec = PageMotion.intOffsetSpec(entering = false)) { fullWidth -> fullWidth }

/**
 * Root app shell hosting the persistent chat layer, left conversation drawer, and overlay NavHost.
 */
@Composable
fun SuixingApp() {
    val navController = rememberNavController()
    val subagentReadingState = rememberSaveableStateHolder()
    val backStackEntry by navController.currentBackStackEntryAsState()
    // "empty" sits at the bottom of the overlay NavHost when the persistent chat layer is uncovered.
    val route = backStackEntry?.destination?.route?.substringBefore('?') ?: "empty"
    // Keep as State and read inside graphicsLayer so 300ms route transitions never recompose the shell.
    val baseShiftState = animateFloatAsState(
        targetValue = if (route == "empty") 0f else 1f,
        animationSpec = PageMotion.floatSpec(entering = route != "empty"),
        label = "baseShift",
    )

    val chat: ChatViewModel = viewModel()
    LaunchedEffect(Unit) {
        Core.settings.writeFailures.collect { message ->
            android.widget.Toast.makeText(Core.appContext, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // Subscribe only to scalar IDs at shell level; full conversation list lives inside drawerContent.
    val activeConversationId by remember(chat) {
        chat.state.map { it.conversationId }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = "")
    val assistantId by remember(chat) {
        chat.state.map { it.assistantId }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = "")

    val drawerState = rememberSuixingDrawerState()
    var shellAssistants by remember { mutableStateOf(false) }
    var editorAssistantId by remember { mutableStateOf<String?>(null) }
    var showOnboarding by remember { mutableStateOf(false) }
    var onboardingViaPortal by remember { mutableStateOf(false) }
    val onboardingPortalReveal = remember { mutableFloatStateOf(0f) }
    // Only suppress initial chat composition on cold first-run onboarding, never when replaying from settings.
    var onboardingIsFirstRun by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!Core.settings.current().onboardingSeen) {
            onboardingIsFirstRun = true
            onboardingPortalReveal.floatValue = 0f
            onboardingViaPortal = false
            showOnboarding = true
        }
    }
    // Observe only floatingConsole here; full AppSettings subscriptions are isolated to leaf hosts below.
    val consoleOn by remember {
        Core.settings.flow.map { it.floatingConsole }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var chatWorkspace by remember(activeConversationId) { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(activeConversationId) {
        if (activeConversationId.isNotEmpty()) chatWorkspace = Core.chats.selectedWorkspace(activeConversationId)
    }
    // Returning from the system's overlay page is the only moment the grant can have
    // changed, so the switch is decided here rather than on the way out.
    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (FloatConsoleService.canDrawOverlays(context)) {
            scope.launch { Core.settings.update { it.copy(floatingConsole = true) } }
            FloatConsoleService.start(context)
        }
    }

    // Opening a destination preserves the drawer underneath. Only conversation switches close it.
    // Publish the busy holder without subscribing the shell to every animation frame.
    val switchIntents = remember { ConversationSwitchIntents() }
    val openFolder: (java.io.File?, Boolean) -> Unit = remember(navController, activeConversationId, switchIntents) { { folder, select ->
        switchIntents.invalidate()
        val args = listOfNotNull(
            folder?.let { "path=${Uri.encode(it.absolutePath)}" },
            if (select) "chat=${Uri.encode(activeConversationId)}" else null,
        )
        navController.navigate("folder?${args.joinToString("&")}") { launchSingleTop = true }
    } }
    val drawerBusyState = switchIntents.busy
    val conversationLayer = rememberGraphicsLayer()
    val conversationHandoff = remember { ConversationSwitchHandoff() }
    val homeView = LocalView.current
    val frozenConversation = remember { mutableStateOf<Pair<Int, ImageBitmap>?>(null) }
    val pendingDrawerConversationId = remember { mutableStateOf<Pair<Int, String>?>(null) }
    val revealOverlayToken = remember { mutableStateOf<Int?>(null) }
    val revealOverlayAlpha = remember { Animatable(1f) }
    val revealOverlayAlphaProvider = remember(revealOverlayAlpha) { { revealOverlayAlpha.value } }
    val switchLoadingTarget = remember { mutableStateOf<Pair<Int, String>?>(null) }
    val switchLoadingAlpha = remember { Animatable(0f) }
    val switchLoadingAlphaProvider = remember(switchLoadingAlpha) { { switchLoadingAlpha.value } }
    val presentedConversationState = chat.presentedConversation.collectAsStateWithLifecycle()
    val conversationSwitchJob = remember { mutableStateOf<Job?>(null) }
    val capturingFrozenToken = remember { mutableStateOf<Int?>(null) }
    val cancelPendingSwitch: () -> Unit = remember(switchIntents, conversationSwitchJob, pendingDrawerConversationId, switchLoadingTarget) { {
        switchIntents.invalidate()
        conversationSwitchJob.value?.cancel()
        pendingDrawerConversationId.value = null
        switchLoadingTarget.value = null
    } }
    LaunchedEffect(drawerState) {
        snapshotFlow { drawerState.gestureSession }.filterNotNull().collect {
            if (drawerBusyState.value) cancelPendingSwitch()
        }
    }

    val routeNow by rememberUpdatedState(route)
    val open: (String) -> Unit = remember(navController, cancelPendingSwitch) { { target ->
        // Keep the drawer open underneath pushed top-level overlay routes so back reveals it intact.
        if (target != routeNow) {
            cancelPendingSwitch()
            navController.navigate(target) {
                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    } }
    val push: (String) -> Unit = remember(navController, cancelPendingSwitch) { { target ->
        if (target != routeNow) {
            cancelPendingSwitch()
            navController.navigate(target) { launchSingleTop = true }
        }
    } }
    val openSubagents: (String, String?) -> Unit = remember(navController, cancelPendingSwitch) { { chatId, id ->
        cancelPendingSwitch()
        val target = "subagents/${Uri.encode(chatId)}" + (id?.let { "/${Uri.encode(it)}" } ?: "")
        navController.navigate(target) { launchSingleTop = true }
    } }
    val showChat: () -> Unit = remember(navController) { {
        if (routeNow != "empty") {
            navController.popBackStack("empty", inclusive = false)
        }
    } }

    val openBrowserTarget: (BrowserTarget) -> Unit = remember(navController, switchIntents) { { target ->
        switchIntents.invalidate()
        navController.navigate(browserRoute(target)) { launchSingleTop = true }
    } }
    val externalUriHandler = LocalUriHandler.current
    val browserUriHandler = remember(openBrowserTarget, externalUriHandler) {
        BrowserUriHandler(openBrowserTarget, externalUriHandler)
    }
    val openBrowser: () -> Unit = remember(openBrowserTarget) { { openBrowserTarget(BrowserTarget.Web(BROWSER_HOME_URL)) } }
    val openTerminal: () -> Unit = remember(open) { { open("terminal") } }
    LaunchedEffect(Unit) {
        Core.terminals.openRequested.collect { requested ->
            if (requested) {
                Core.terminals.openRequested.value = false
                open("terminal")
            }
        }
    }

    val closeDrawer: () -> Unit = remember(cancelPendingSwitch, scope, drawerState) { {
        cancelPendingSwitch()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            drawerState.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
        }
    } }
    val chatFromDrawer: () -> Unit = remember(cancelPendingSwitch, scope, drawerState, showChat) { {
        cancelPendingSwitch()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            drawerState.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
        }
        showChat()
    } }
    val freezeCache = remember { DrawerFreezeCache() }
    LaunchedEffect(chat) {
        ChatCompletionNotifications.openRequested.collectLatest { id ->
            if (id == null) return@collectLatest
            if (Core.chats.conversations.value.isEmpty()) Core.chats.load()
            Core.chats.conversations.value.firstOrNull { it.id == id }?.let { conversation ->
                chatFromDrawer()
                chat.openConversation(conversation)
            }
            ChatCompletionNotifications.openRequested.compareAndSet(id, null)
        }
    }
    // 返回上一页：顶栏按钮与系统返回都走这里。
    val goBack: () -> Unit = remember(navController, cancelPendingSwitch) { {
        if (routeNow != "empty" && navController.previousBackStackEntry != null) {
            cancelPendingSwitch()
            navController.popBackStack()
        }
    } }


    // Filter out minor IME close rebound frames and freeze during text selection handle popups;
    // pass State holders down so consumers read IME offsets in layout/draw without shell recomposition.
    val rootDensity = LocalDensity.current
    var selectionActive by remember { mutableStateOf(false) }
    val imeInsets = WindowInsets.ime
    val imeSource = WindowInsets.imeAnimationSource
    val imeTarget = WindowInsets.imeAnimationTarget
    val imeCoordinator = remember { ImeTransitionCoordinator() }
    val imeFrameState = remember(rootDensity, imeInsets, imeSource, imeTarget) {
        derivedStateOf {
            // Read the system inset in the consumer's layout/draw pass so layout never trails
            // the IME by a frame, while sharing one atomic frame snapshot across all consumers.
            val target = imeTarget.getBottom(rootDensity)
            val source = imeSource.getBottom(rootDensity)
            imeCoordinator.update(
                rawPx = imeInsets.getBottom(rootDensity),
                sourcePx = source,
                targetPx = target,
                frozen = selectionActive && target != 0,
            )
        }
    }
    val heldImeState = remember(imeFrameState) {
        derivedStateOf { imeFrameHeldPx(imeFrameState.value) }
    }
    val composerImeReserve = remember(imeFrameState) {
        derivedStateOf { imeFrameReservePx(imeFrameState.value) }
    }
    val imeLayoutState = remember(imeFrameState) {
        derivedStateOf { imeFrameLayoutPx(imeFrameState.value) }
    }
    val chatFrozen = remember(drawerState, drawerBusyState, heldImeState, capturingFrozenToken, revealOverlayToken) {
        derivedStateOf(structuralEqualityPolicy()) {
            revealOverlayToken.value == null &&
                (drawerState.freezesChat(drawerBusyState.value) || capturingFrozenToken.value != null) &&
                heldImeState.value == 0
        }
    }
    val homeFreezeLayer = rememberGraphicsLayer()
    // Warm & new-chat switches try a short 72ms budget so the drawer glides shut already showing
    // the new page; cold switches keep the real TopBar & Composer intact, show a minimal centered
    // loading indicator during the 120fps drawer slide, and wake ChatScreen as soon as the drawer
    // visually lands (visualProgress <= 0.02f) for a soft transcript fade-in.
    val launchBudgetedSwitch: (
        highlightId: String,
        trigger: () -> Unit,
        matchesPresented: (String?) -> Boolean,
    ) -> Unit = remember(
        chat, switchIntents, scope, conversationHandoff, conversationLayer, showChat, drawerState,
        freezeCache, heldImeState, homeFreezeLayer, frozenConversation, pendingDrawerConversationId,
        revealOverlayToken, revealOverlayAlpha, switchLoadingTarget, switchLoadingAlpha,
        capturingFrozenToken, conversationSwitchJob,
    ) {
        { highlightId, trigger, matchesPresented ->
            val previousImage = frozenConversation.value?.second
            val canReuseHomeFreeze = previousImage == null &&
                drawerState.freezesChat(drawerBusyState.value) &&
                freezeCache.hasFrame() &&
                heldImeState.value == 0
            if (canReuseHomeFreeze) capturingFrozenToken.value = -1
            val token = switchIntents.begin()
            if (canReuseHomeFreeze) capturingFrozenToken.value = token
            pendingDrawerConversationId.value = token to highlightId
            frozenConversation.value = previousImage?.let { token to it }
            conversationSwitchJob.value?.cancel()
            conversationSwitchJob.value = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var indicatorFadeJob: Job? = null
                try {
                    conversationHandoff.closeWithBudget(
                        budgetMs = WARM_SWITCH_BUDGET_MS,
                        start = start@{
                            val image = try {
                                when {
                                    previousImage != null -> previousImage
                                    canReuseHomeFreeze -> homeFreezeLayer.toImageBitmap()
                                    else -> {
                                        conversationHandoff.awaitDraw(capture = true)
                                        if (!switchIntents.isCurrent(token)) return@start false
                                        conversationLayer.toImageBitmap()
                                    }
                                }
                            } finally {
                                if (capturingFrozenToken.value == token) capturingFrozenToken.value = null
                            }
                            if (!switchIntents.isCurrent(token)) return@start false
                            revealOverlayAlpha.snapTo(1f)
                            frozenConversation.value = token to image
                            showChat()
                            trigger()
                            switchIntents.isCurrent(token)
                        },
                        awaitReady = awaitReady@{
                            combine(
                                chat.presentedConversation,
                                snapshotFlow { !switchIntents.isCurrent(token) },
                            ) { presented, obsolete -> obsolete || matchesPresented(presented) }.first { it }
                            if (!switchIntents.isCurrent(token)) return@awaitReady false
                            conversationHandoff.awaitDraw(closeToken = token)
                            switchIntents.isCurrent(token)
                        },
                        closePrepared = {
                            frozenConversation.value = null
                            drawerState.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
                        },
                        closeDeferred = {
                            if (!matchesPresented(chat.presentedConversation.value)) {
                                indicatorFadeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    switchLoadingAlpha.snapTo(0f)
                                    switchLoadingTarget.value = token to highlightId
                                    switchLoadingAlpha.animateTo(1f, LoadingIndicatorFadeSpec)
                                }
                            }
                            drawerState.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
                        },
                        awaitDrawerNearSettled = {
                            snapshotFlow {
                                drawerState.visualProgress.value <= DRAWER_WAKE_PROGRESS || !switchIntents.isCurrent(token)
                            }.first { it }
                            switchIntents.isCurrent(token)
                        },
                        awaitReveal = awaitReveal@{
                            if (!switchIntents.isCurrent(token)) return@awaitReveal
                            revealOverlayToken.value = token
                            combine(
                                chat.presentedConversation,
                                snapshotFlow { !switchIntents.isCurrent(token) },
                            ) { presented, obsolete -> obsolete || matchesPresented(presented) }.first { it }
                            indicatorFadeJob?.cancel()
                            if (switchLoadingTarget.value?.first == token) switchLoadingTarget.value = null
                            if (!switchIntents.isCurrent(token)) return@awaitReveal
                            conversationHandoff.awaitDraw()
                            if (!switchIntents.isCurrent(token)) return@awaitReveal
                            if (frozenConversation.value?.first == token) {
                                revealOverlayAlpha.animateTo(0f, RevealCrossfadeSpec)
                                if (frozenConversation.value?.first == token) frozenConversation.value = null
                            }
                        },
                    )
                } finally {
                    indicatorFadeJob?.cancel()
                    if (capturingFrozenToken.value == token) capturingFrozenToken.value = null
                    if (switchLoadingTarget.value?.first == token) switchLoadingTarget.value = null
                    if (revealOverlayToken.value == token) {
                        freezeCache.markStale()
                        revealOverlayToken.value = null
                    }
                    if (frozenConversation.value?.first == token) frozenConversation.value = null
                    if (pendingDrawerConversationId.value?.first == token) pendingDrawerConversationId.value = null
                    switchIntents.finish(token)
                }
            }
        }
    }
    val switchFromDrawer: (Conversation) -> Unit = remember(
        chat, chatFromDrawer, switchIntents, scope, conversationHandoff, showChat, drawerState,
        freezeCache, heldImeState, frozenConversation, pendingDrawerConversationId,
        revealOverlayToken, switchLoadingTarget, switchLoadingAlpha,
        conversationSwitchJob, launchBudgetedSwitch,
    ) {
        switch@{ conversation ->
            if (chat.state.value.conversationId == conversation.id &&
                chat.presentedConversation.value == conversation.id
            ) {
                conversationSwitchJob.value?.cancel()
                frozenConversation.value = null
                switchLoadingTarget.value = null
                pendingDrawerConversationId.value = null
                chat.openConversation(conversation)
                chatFromDrawer()
                return@switch
            }
            if (chat.isConversationWarm(conversation.id)) {
                launchBudgetedSwitch(
                    conversation.id,
                    { chat.openConversation(conversation) },
                    { presented -> presented == conversation.id },
                )
                return@switch
            }
            // Cold switch: give fast cold reads a 64ms window to present completely before closing
            // (zero spinner). Otherwise capture 1 frame of the real TopBar & Composer (loading=true),
            // close at 120fps with a minimal centered spinner while disk IO + bookmark paging +
            // Markdown prewarm run in parallel, and immediately unmount the spinner as soon as the
            // target presents so it never lingers over visible messages.
            val token = switchIntents.begin()
            pendingDrawerConversationId.value = token to conversation.id
            conversationSwitchJob.value?.cancel()
            conversationSwitchJob.value = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var indicatorFadeJob: Job? = null
                try {
                    conversationHandoff.closeParallel(
                        startLoad = {
                            showChat()
                            val bookmark = if (Core.conversationViewports.ready.value) {
                                Core.conversationViewports.get(conversation.id)
                            } else {
                                null
                            }
                            chat.openConversationPrewarm(
                                conversation,
                                bookmark = bookmark,
                                publishLoading = true,
                            )
                        },
                        prepareChrome = prepareChrome@{
                            val presentedInBudget = withTimeoutOrNull(SWITCH_CHROME_CAPTURE_BUDGET_MS) {
                                combine(
                                    chat.composedConversation,
                                    snapshotFlow { !switchIntents.isCurrent(token) },
                                ) { composed, obsolete -> obsolete || composed == conversation.id }.first { it }
                                if (!switchIntents.isCurrent(token)) return@withTimeoutOrNull false
                                combine(
                                    chat.presentedConversation,
                                    snapshotFlow { !switchIntents.isCurrent(token) },
                                ) { presented, obsolete -> obsolete || presented == conversation.id }.first { it }
                                if (!switchIntents.isCurrent(token)) return@withTimeoutOrNull false
                                conversationHandoff.awaitDraw(closeToken = token)
                                true
                            }
                            if (!switchIntents.isCurrent(token)) return@prepareChrome false
                            if (presentedInBudget == true) return@prepareChrome true
                            if (chat.composedConversation.value == conversation.id &&
                                chat.presentedConversation.value != conversation.id
                            ) {
                                withTimeoutOrNull(24L) { conversationHandoff.awaitDraw(closeToken = token) }
                            }
                            if (!switchIntents.isCurrent(token)) return@prepareChrome false
                            if (chat.presentedConversation.value != conversation.id) {
                                indicatorFadeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    switchLoadingAlpha.snapTo(0f)
                                    switchLoadingTarget.value = token to conversation.id
                                    switchLoadingAlpha.animateTo(1f, LoadingIndicatorFadeSpec)
                                }
                            }
                            true
                        },
                        closeDrawer = {
                            drawerState.animateTo(DrawerValue.Closed, DRAWER_CLOSE_SPEC)
                        },
                        awaitDrawerNearSettled = {
                            snapshotFlow {
                                drawerState.visualProgress.value <= DRAWER_WAKE_PROGRESS || !switchIntents.isCurrent(token)
                            }.first { it }
                            switchIntents.isCurrent(token)
                        },
                        awaitReveal = awaitReveal@{
                            if (!switchIntents.isCurrent(token)) return@awaitReveal
                            if (chat.presentedConversation.value == conversation.id) {
                                indicatorFadeJob?.cancel()
                                if (switchLoadingTarget.value?.first == token) switchLoadingTarget.value = null
                                revealOverlayToken.value = token
                                return@awaitReveal
                            }
                            revealOverlayToken.value = token
                            combine(
                                chat.presentedConversation,
                                snapshotFlow { !switchIntents.isCurrent(token) },
                            ) { presented, obsolete -> obsolete || presented == conversation.id }.first { it }
                            indicatorFadeJob?.cancel()
                            if (switchLoadingTarget.value?.first == token) switchLoadingTarget.value = null
                        },
                    )
                } finally {
                    indicatorFadeJob?.cancel()
                    if (switchLoadingTarget.value?.first == token) switchLoadingTarget.value = null
                    if (revealOverlayToken.value == token) {
                        freezeCache.markStale()
                        revealOverlayToken.value = null
                    }
                    if (frozenConversation.value?.first == token) frozenConversation.value = null
                    if (pendingDrawerConversationId.value?.first == token) pendingDrawerConversationId.value = null
                    switchIntents.finish(token)
                }
            }
        }
    }
    val newChatFromDrawer: () -> Unit = remember(chat, launchBudgetedSwitch) {
        {
            val previousId = chat.state.value.conversationId
            launchBudgetedSwitch(
                "",
                { chat.newConversation() },
                { presented -> presented != null && presented != previousId },
            )
        }
    }
    val chatDrawing = remember(
        chatFrozen, homeFreezeLayer, freezeCache, conversationLayer, conversationHandoff,
        homeView, heldImeState, switchIntents, revealOverlayToken,
    ) {
        Modifier.drawWithContent {
            fun recordFrozenFrame(closeToken: Int? = null) {
                homeFreezeLayer.compositingStrategy = CompositingStrategy.Offscreen
                homeFreezeLayer.record { this@drawWithContent.drawContent() }
                freezeCache.record(size, closeToken)
            }
            fun releaseFrozenFrame() {
                if (freezeCache.clear()) {
                    homeFreezeLayer.compositingStrategy = CompositingStrategy.Auto
                    homeFreezeLayer.record(size = IntSize.Zero) {}
                }
            }
            if (chatFrozen.value) {
                if (!freezeCache.takeForFreeze(size, switchIntents)) {
                    recordFrozenFrame()
                }
                drawLayer(homeFreezeLayer)
            } else {
                val keepFrozenForReveal = revealOverlayToken.value != null
                conversationHandoff.draw(
                    content = {
                        if (!keepFrozenForReveal) releaseFrozenFrame()
                        drawContent()
                    },
                    record = {
                        releaseFrozenFrame()
                        conversationLayer.record { this@drawWithContent.drawContent() }
                        drawLayer(conversationLayer)
                    },
                    post = { action -> homeView.post { action() } },
                    drawForClose = { token ->
                        if (heldImeState.value == 0 && switchIntents.isCurrent(token)) {
                            if (!freezeCache.isPreparedFor(size, token)) recordFrozenFrame(token)
                            drawLayer(homeFreezeLayer)
                            true
                        } else {
                            false
                        }
                    },
                )
            }
        }
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val openSidebar: () -> Unit = remember(scope, drawerState, cancelPendingSwitch, focusManager, keyboardController, heldImeState) { {
        if (routeNow == "empty") {
            if (heldImeState.value > 0) keyboardController?.hide()
            focusManager.clearFocus(force = true)
            cancelPendingSwitch()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // Claim the shared motion before the next frame, just like close and conversation switch.
                drawerState.animateTo(DrawerValue.Open, DRAWER_OPEN_SPEC)
            }
        }
    } }
    val setSelectionActive: (Boolean) -> Unit = remember { { selectionActive = it } }
    CompositionLocalProvider(
        LocalDrawerBusy provides drawerBusyState,
        LocalOpenBrowser provides openBrowserTarget,
        LocalChatWorkspace provides chatWorkspace,
        LocalOpenFolder provides openFolder,
        LocalUriHandler provides browserUriHandler,
        LocalOpenSidebar provides openSidebar,
        LocalHeldImePx provides heldImeState,
        LocalComposerImeReservePx provides composerImeReserve,
        LocalImeLayoutPx provides imeLayoutState,
        LocalSetSelectionActive provides setSelectionActive,
    ) {
        // Paint the window background to match the active theme surface behind IME corners/gaps.
        val activity = LocalActivity.current
        val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
        val pageCanvasColor = if (useMiuix) {
            MaterialTheme.colorScheme.background
        } else {
            MaterialTheme.colorScheme.surface
        }
        val surfaceArgb = pageCanvasColor.toArgb()
        LaunchedEffect(activity, surfaceArgb) {
            activity?.window?.setBackgroundDrawable(ColorDrawable(surfaceArgb))
        }
        val surfaceColor = pageCanvasColor
        val canvasTint = MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)
        val screenHeightPx = with(rootDensity) {
            LocalConfiguration.current.screenHeightDp.dp.toPx()
        }
        val darkShell = LocalDarkTheme.current
        val drawerSurfaceColor = LocalDrawerSurfaceColor.current ?: MaterialTheme.colorScheme.surfaceContainerHigh
        val drawerProgress = drawerState.visualProgress
        val onboardingAppReveal = animateFloatAsState(
            targetValue = if (showOnboarding && !onboardingViaPortal) 0f else 1f,
            animationSpec = if (onboardingViaPortal) snap() else OnboardingRevealSpec,
            label = "onboarding-app-reveal",
        )
        val blurCache = remember { BlurEffectCache() }
        val enableOnboardingBlur = remember(context) {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            shouldEnableOnboardingBlur(
                sdkInt = Build.VERSION.SDK_INT,
                isLowRamDevice = activityManager?.isLowRamDevice == true,
            )
        }
        val onUseAssistant = remember(chat) { { assistant: Assistant -> chat.useAssistant(assistant) } }
        val onSetDefaultAssistant = remember(chat) { { assistant: Assistant -> chat.setDefaultAssistant(assistant) } }
        val onSaveAssistant = remember(chat) { { assistant: Assistant -> chat.saveAssistant(assistant) } }
        val onDeleteAssistant = remember(chat) { { assistant: Assistant -> chat.deleteAssistant(assistant) } }
        val shellSurfaceModifier = remember(
            onboardingAppReveal,
            showOnboarding,
            onboardingViaPortal,
            onboardingPortalReveal,
            blurCache,
            enableOnboardingBlur,
            screenHeightPx,
            useMiuix,
            darkShell,
            surfaceColor,
            canvasTint,
            heldImeState,
            drawerState,
            drawerSurfaceColor,
        ) {
            FullSizeModifier
                .graphicsLayer {
                    // 虹膜本身已遮住边缘，主页只做同心缩放，避免全屏模糊和透明合成。
                    if (showOnboarding && onboardingViaPortal) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            renderEffect = null
                            blurCache.step = -1
                            blurCache.effect = null
                        }
                        val reveal = onboardingPortalReveal.floatValue
                        alpha = if (reveal == 0f) 0f else 1f
                        val scale = 0.96f + 0.04f * reveal
                        scaleX = scale
                        scaleY = scale
                        return@graphicsLayer
                    }
                    val p = onboardingAppReveal.value
                    if (p < 0.999f) {
                        val s = 0.90f + 0.10f * p
                        scaleX = s
                        scaleY = s
                        translationY = (1f - p) * 20.dp.toPx()
                        alpha = 0.72f + 0.28f * p
                        if (enableOnboardingBlur) {
                            val blurPx = (1f - p) * 14.dp.toPx()
                            if (blurPx > 0.5f) {
                                // 按 1px 步进缓存 BlurEffect，避免动画每帧反复构造 RenderEffect 对象。
                                val step = blurPx.toInt().coerceAtLeast(1)
                                if (step != blurCache.step || blurCache.effect == null) {
                                    blurCache.step = step
                                    val q = step.toFloat()
                                    blurCache.effect = BlurEffect(q, q, TileMode.Clamp)
                                }
                                renderEffect = blurCache.effect
                            } else {
                                renderEffect = null
                                blurCache.step = -1
                                blurCache.effect = null
                            }
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            renderEffect = null
                            blurCache.step = -1
                            blurCache.effect = null
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        renderEffect = null
                        blurCache.step = -1
                        blurCache.effect = null
                    }
                }
                .drawWithCache {
                    // Only the strip behind the IME can show the shell gradient; read heldImeState
                    // inside onDrawBehind so IME animation frames never rebuild this cache block.
                    val fullHeight = screenHeightPx.coerceAtLeast(1f)
                    val imeBrush = if (!useMiuix && !darkShell) {
                        Brush.verticalGradient(
                            colors = listOf(surfaceColor, canvasTint),
                            startY = 0f,
                            endY = fullHeight,
                        )
                    } else {
                        null
                    }
                    onDrawBehind {
                        val keyboard = heldImeState.value
                        val canvasHeight = (size.height - keyboard).coerceAtLeast(0f)
                        val canvasSize = Size(size.width, canvasHeight)
                        val keyboardTop = Offset(0f, canvasHeight)
                        val keyboardSize = Size(size.width, size.height - canvasHeight)
                        if (canvasHeight > 0f) {
                            val backing = if (drawerState.isHomeExposed) drawerSurfaceColor else surfaceColor
                            drawRect(color = backing, size = canvasSize)
                        }
                        if (canvasHeight < size.height) {
                            if (imeBrush == null) {
                                drawRect(color = surfaceColor, topLeft = keyboardTop, size = keyboardSize)
                            } else {
                                val scaleY = ((screenHeightPx - keyboard).coerceAtLeast(1f)) / fullHeight
                                clipRect(top = canvasHeight) {
                                    withTransform({
                                        scale(scaleX = 1f, scaleY = scaleY, pivot = Offset.Zero)
                                    }) {
                                        drawRect(
                                            brush = imeBrush,
                                            topLeft = Offset.Zero,
                                            size = Size(size.width, (size.height / scaleY).coerceAtLeast(fullHeight)),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
        }
        val baseShiftModifier = remember(baseShiftState) {
            FullSizeModifier.graphicsLayer {
                translationX = -size.width * PageMotion.DEPTH_FRACTION * baseShiftState.value
            }
        }
        Surface(
            color = Color.Transparent,
            modifier = shellSurfaceModifier,
        ) {
            // Match the route underneath a nested page: same depth, duration and easing. Layers
            // remain opaque so text from two different pages never crossfades together.
            Box(baseShiftModifier) {
            SuixingDrawer(
                state = drawerState,
                gesturesEnabled = route == "empty",
                drawerContent = {
                    val drawerUpdatesAllowed = remember(drawerState) { mutableStateOf(!drawerState.isMoving) }
                    LaunchedEffect(drawerState, route) {
                        if (route == "empty") {
                            drawerState.observeContentUpdates { drawerUpdatesAllowed.value = it }
                        }
                    }
                    val drawerLifecycle = com.suixing.agent.ui.chat.rememberChatUiLifecycleOwner {
                        route == "empty" && !drawerState.isMoving && drawerUpdatesAllowed.value
                    }
                    val drawerConversations by chat.conversations.collectAsStateWithLifecycle(
                        lifecycleOwner = drawerLifecycle,
                    )
                    val runningIds by remember {
                        Core.engine.runsFlow.map { it.keys }.distinctUntilChanged()
                    }.collectAsStateWithLifecycle(initialValue = emptySet<String>(), lifecycleOwner = drawerLifecycle)
                    val consoleOnNow = rememberUpdatedState(consoleOn)
                    val drawerOpenState = remember(drawerState) { { drawerState.isOpen } }
                    val drawerAnimActive = remember(drawerState, route) {
                        { route == "empty" && drawerState.homeShieldActive && !drawerState.isMoving }
                    }
                    val onDrawerDelete = remember<(Conversation) -> Unit>(chat) { { chat.deleteConversation(it) } }
                    val onDrawerRename = remember<(Conversation, String) -> Unit>(chat) {
                        { conversation, title -> chat.renameConversation(conversation.id, title) }
                    }
                    val onDrawerTogglePin = remember<(Conversation) -> Unit>(scope) {
                        { conversation ->
                            scope.launch { Core.chats.setPinned(conversation.id, !conversation.pinned) }
                        }
                    }
                    val onDrawerToggleArchive = remember<(Conversation) -> Unit>(scope) {
                        { conversation ->
                            scope.launch { Core.chats.setArchived(conversation.id, !conversation.archived) }
                        }
                    }
                    val onDrawerAssistants = remember(closeDrawer) {
                        {
                            closeDrawer()
                            shellAssistants = true
                        }
                    }
                    val onDrawerToggleConsole: () -> Unit = remember(scope, context, overlayPermissionLauncher, consoleOnNow) {
                        {
                            if (consoleOnNow.value) {
                                scope.launch { Core.settings.update { it.copy(floatingConsole = false) } }
                                FloatConsoleService.stop(context)
                            } else if (FloatConsoleService.canDrawOverlays(context)) {
                                scope.launch { Core.settings.update { it.copy(floatingConsole = true) } }
                                FloatConsoleService.start(context)
                            } else {
                                overlayPermissionLauncher.launch(
                                    FloatConsoleService.overlayPermissionIntent(context),
                                )
                            }
                        }
                    }
                    val drawerActiveId = pendingDrawerConversationId.value?.second ?: activeConversationId
                    Drawer(
                        open = drawerOpenState,
                        route = route,
                        dataLifecycle = drawerLifecycle,
                        conversations = drawerConversations,
                        activeId = drawerActiveId,
                        runningId = runningIds,
                        runningAnimationActive = drawerAnimActive,
                        onNew = newChatFromDrawer,
                        onOpenConversation = switchFromDrawer,
                        onDeleteConversation = onDrawerDelete,
                        onRenameConversation = onDrawerRename,
                        onTogglePin = onDrawerTogglePin,
                        onToggleArchive = onDrawerToggleArchive,
                        onNavigate = open,
                        onAssistants = onDrawerAssistants,
                        consoleOn = consoleOn,
                        onToggleConsole = onDrawerToggleConsole,
                    )
                },
            ) {
                // Render a delicate dual-layer 2D SDF shadow behind the home card; add a 0.5dp micro-rim only in dark mode.
                val panelWidthPx = with(LocalDensity.current) { DRAWER_SHEET_WIDTH.dp.toPx() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawHomeCardShadow(
                            progressState = drawerProgress,
                            panelWidthPx = panelWidthPx,
                            cornerMaxDp = SCREEN_CORNER_DP,
                            darkTheme = darkShell,
                        ),
                ) {
                    val homeCardModifier = remember(drawerProgress, panelWidthPx) {
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val progress = drawerProgress.value
                                translationX = panelWidthPx * progress
                                val scale = 1f - 0.05f * progress
                                scaleX = scale
                                scaleY = scale
                                transformOrigin = TransformOrigin.Center
                                shape = drawerHomeCornerShape(progress)
                                clip = progress > 0f
                            }
                    }
                    val chatLayerModifier = remember(chatDrawing) { FullSizeModifier.then(chatDrawing) }
                    Box(modifier = homeCardModifier) {
                        // Keep chat permanently mounted underneath overlay routes; IME is consumed inside chat layout/draw.
                        Box(chatLayerModifier) {
                            if (!(showOnboarding && onboardingIsFirstRun)) {
                                val chatVisible = route == "empty" && !showOnboarding && editorAssistantId == null
                                val chatLifecycle = com.suixing.agent.ui.chat.rememberChatUiLifecycleOwner {
                                    chatVisible && !chatFrozen.value
                                }
                                ObserveConversationRead(chat, visible = chatVisible)
                                val openSettingsFromChat = remember(open) { { open("settings") } }
                                CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides chatLifecycle) {
                                    ChatScreen(
                                        viewModel = chat,
                                        onOpenSettings = openSettingsFromChat,
                                        onOpenBrowser = openBrowser,
                                        onOpenTerminal = openTerminal,
                                        onViewSubagents = openSubagents,
                                    )
                                }
                            }
                        }
                        FrozenConversation(frozenConversation, revealOverlayAlphaProvider)
                        SwitchLoadingIndicatorHost(
                            target = switchLoadingTarget,
                            chatFrozen = chatFrozen,
                            presentedConversation = presentedConversationState,
                            alphaProvider = switchLoadingAlphaProvider,
                        )
                        if (darkShell) {
                            DrawerHomeCardRim(
                                state = drawerState,
                                cornerMaxDp = SCREEN_CORNER_DP,
                            )
                        }
                    }
                }
            }
            }
            // SuixingDrawer owns the transparent right-side input shield while open;
            // tapping it closes the drawer. Back and drawer actions share DRAWER_CLOSE_SPEC.
            val openOnboardingFromSettings = remember {
                {
                    onboardingPortalReveal.floatValue = 0f
                    onboardingViaPortal = false
                    showOnboarding = true
                }
            }
            val openFileFromFiles = remember<((java.io.File) -> Unit)>(chat, chatFromDrawer) { { file ->
                if (chat.referenceFile(file.absolutePath)) chatFromDrawer()
            } }
            val openSubagentDetail = remember(openSubagents) { { parentId: String, id: String? ->
                openSubagents(parentId, id)
            } }
            val openConversationFromRoute = remember(chat, showChat) { { id: String ->
                // 回调里读当前值就够（不在组合期订阅）：外壳根部
                // 订阅会让整个外壳跟着会话列表每次变化重组。
                chat.conversations.value.firstOrNull { it.id == id }
                    ?.let { chat.openConversation(it) }
                showChat()
            } }
            NavHost(
                navController = navController,
                startDestination = "empty",
                // Keep transparent so pop reveals chat immediately; block stray taps onto chat when covered.
                modifier = if (route == "empty") FullSizeModifier else NavHostCoveredModifier,
                enterTransition = { NavEnterSlide },
                exitTransition = { NavExitSlide },
                popEnterTransition = { NavPopEnterSlide },
                popExitTransition = { NavPopExitSlide },
            ) {
                composable("empty") { }
                composable(
                    BROWSER_ROUTE,
                    arguments = listOf("url", "path", "query", "fragment").map { name ->
                        navArgument(name) { type = NavType.StringType; nullable = true; defaultValue = null }
                    },
                    enterTransition = { EnterTransition.None },
                ) { entry ->
                    val path = entry.arguments?.getString("path")
                    val target = if (path != null) {
                        BrowserTarget.Document(
                            path,
                            entry.arguments?.getString("query"),
                            entry.arguments?.getString("fragment"),
                        )
                    } else {
                        BrowserTarget.Web(entry.arguments?.getString("url") ?: BROWSER_HOME_URL)
                    }
                    key(target) {
                        BrowserScreen(target, onBack = goBack)
                    }
                }
                composable("subagents/{chatId}") { entry ->
                    val parentId = checkNotNull(entry.arguments?.getString("chatId"))
                    val onOpenChild = remember(openSubagentDetail, parentId) {
                        { id: String -> openSubagentDetail(parentId, id) }
                    }
                    SubagentListScreen(parentId, goBack, onOpenChild)
                }
                composable("subagents/{chatId}/{id}") { entry ->
                    SubagentConversationScreen(
                        checkNotNull(entry.arguments?.getString("chatId")),
                        checkNotNull(entry.arguments?.getString("id")),
                        subagentReadingState,
                        goBack,
                    )
                }
                composable("files") {
                    FilesScreen(
                        onBack = goBack,
                        onReference = openFileFromFiles,
                    )
                }
                composable(
                    "folder?path={path}&chat={chat}",
                    arguments = listOf("path", "chat").map { name ->
                        navArgument(name) { type = NavType.StringType; nullable = true; defaultValue = null }
                    },
                ) { entry ->
                    val id = entry.arguments?.getString("chat")
                    FilesScreen(
                        onBack = goBack,
                        onReference = openFileFromFiles,
                        initialDirectory = entry.arguments?.getString("path")?.let { java.io.File(it) },
                        onSelectDirectory = if (id == null) null else { directory ->
                            Core.chats.setWorkspace(id, directory)
                            chatWorkspace = Core.chats.selectedWorkspace(id)
                            goBack()
                        },
                    )
                }
                composable("tasks") { TasksScreen(onBack = goBack) }
                composable("schedules") { SchedulesScreen(onBack = goBack) }
                composable("settings") {
                    SettingsScreen(
                        onOpen = push,
                        onBack = goBack,
                        onOpenOnboarding = openOnboardingFromSettings,
                    )
                }
                SETTINGS_SUBROUTES.forEach { subroute ->
                    composable(subroute) {
                        SettingsPageRoute(
                            route = subroute,
                            onOpen = push,
                            onBack = goBack,
                            onOpenConversation = openConversationFromRoute,
                        )
                    }
                }
                composable("capability") { CapabilityScreen(onBack = goBack, onOpen = push) }
                composable(UI_AUTOMATION_ROUTE) { UiAutomationScreen(onBack = goBack, onOpen = push) }
                composable("tools") { ToolsScreen(onBack = goBack) }
                composable("about") { AboutScreen(onBack = goBack) }
                composable("terminal") {
                    TerminalScreen(
                        onBack = goBack,
                        chatId = activeConversationId,
                        onOpenSshSettings = { push(com.suixing.agent.ui.settings.SSH_SETTINGS_ROUTE) },
                    )
                }
                composable("extension") { ExtensionScreen(onBack = goBack) }
                composable("profile") { ProfileScreen(onBack = goBack) }
                composable("assistants") {
                    AssistantsRoute(
                        activeId = assistantId,
                        onUse = onUseAssistant,
                        onSetDefault = onSetDefaultAssistant,
                        onSave = onSaveAssistant,
                        onDelete = onDeleteAssistant,
                        onBack = goBack,
                    )
                }
            }
            // Registered after NavHost (LIFO) so Back closes the exposed drawer on the chat route without recomposing shell.
            DrawerBackHandler(drawerState, route, closeDrawer)
        }

        // Rendered outside the navigation host so a prompt cannot be missed while the
        // user is on another screen — the agent is blocked until it is answered.
        PendingApprovals(chat.conversations)
        com.suixing.agent.ui.settings.AppUpdateHost(onboardingVisible = showOnboarding)

        // 首次启动引导：覆盖在主应用 Surface 之上，「开始使用」触发中心星环汇聚 + 虹膜揭开动效。
        val onCloseOnboarding = remember {
            {
                showOnboarding = false
                onboardingIsFirstRun = false
            }
        }
        val onLaunchOnboarding = remember {
            {
                onboardingPortalReveal.floatValue = 0f
                onboardingViaPortal = true
            }
        }
        val onPrepareOnboardingReveal = remember {
            {
                if (onboardingIsFirstRun) onboardingIsFirstRun = false
            }
        }
        OnboardingOverlay(visible = showOnboarding, viaPortal = onboardingViaPortal) {
            OnboardingHost(
                onClose = onCloseOnboarding,
                onLaunchStart = onLaunchOnboarding,
                onReadyForReveal = onPrepareOnboardingReveal,
                portalReveal = onboardingPortalReveal,
            )
        }

        // 抽屉里那张半屏表。挂在外壳、不在任何一页里：抽屉是外壳自己的面板，表跟着它走，
        // 与聊天页那张共用同一个 AssistantSheet（回调也同一套）。
        if (shellAssistants) {
            val onOpenAssistantEditor = remember {
                { id: String ->
                    shellAssistants = false
                    editorAssistantId = id
                }
            }
            val onDismissShellAssistants = remember { { shellAssistants = false } }
            ShellAssistantSheet(
                activeId = assistantId,
                onUse = onUseAssistant,
                onSetDefault = onSetDefaultAssistant,
                // 编辑/新建：收掉半屏表，编辑器画在主窗口的全屏覆盖层（结构路，0.8.105）。
                onOpenEditor = onOpenAssistantEditor,
                onDismiss = onDismissShellAssistants,
            )
        }

        // 助手编辑器：主窗口里的全屏一层，盖住抽屉与半屏表之上的一切。Dialog 窗口在这台设备上
        // 的状态栏行为修了四轮都不对，所以这一页不再有自己的窗口；BACK 由它自己的 BackHandler 收。
        // 进出场与导航页同一套动画（FullScreenOverlay），退场那 200ms 里内容靠 lastEditorId 留住。
        var lastEditorId by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(editorAssistantId) {
            if (editorAssistantId != null) lastEditorId = editorAssistantId
        }
        val onSaveEditorAssistant = remember(chat) {
            { assistant: Assistant ->
                chat.saveAssistant(assistant)
                editorAssistantId = null
            }
        }
        val onDeleteEditorAssistant = remember(chat) {
            { assistant: Assistant ->
                chat.deleteAssistant(assistant)
                editorAssistantId = null
            }
        }
        val onDismissEditorAssistant = remember { { editorAssistantId = null } }
        FullScreenOverlay(visible = editorAssistantId != null) {
            val id = editorAssistantId ?: lastEditorId
            if (id != null) {
                AssistantEditorHost(
                    id = id,
                    backEnabled = editorAssistantId != null,
                    onSave = onSaveEditorAssistant,
                    onDelete = onDeleteEditorAssistant,
                    onDismiss = onDismissEditorAssistant,
                )
            }
        }
    }
}


@Composable
private fun FrozenConversation(
    snapshot: State<Pair<Int, ImageBitmap>?>,
    alphaProvider: () -> Float,
) {
    snapshot.value?.second?.let { image ->
        val fadeModifier = remember(alphaProvider) {
            FullSizeModifier.graphicsLayer { alpha = alphaProvider() }
        }
        Image(bitmap = image, contentDescription = null, modifier = fadeModifier)
    }
}

/**
 * 助手设置整页。整份 settings 下沉到这一层订阅（#54 5.48）：改任何设置只重跑这一页，
 * 不再把外壳连同抽屉、聊天页一起拖进来重组 —— 与上面 `DrawerBackHandler` 同一个思路。
 */
@Composable
private fun AssistantsRoute(
    activeId: String,
    onUse: (Assistant) -> Unit,
    onSetDefault: (Assistant) -> Unit,
    onSave: (Assistant) -> Unit,
    onDelete: (Assistant) -> Unit,
    onBack: () -> Unit,
) {
    val settings by Core.settings.flow.collectAsStateWithLifecycle(initialValue = remember { Core.settings.peekOrDefault() })
    AssistantScreen(
        assistants = settings.assistants,
        activeId = activeId.ifBlank { settings.activeAssistantId },
        settings = settings,
        onUse = onUse,
        onSetDefault = onSetDefault,
        onSave = onSave,
        onDelete = onDelete,
        onBack = onBack,
    )
}

/** 抽屉那张半屏助手表，订阅同理（#54 5.48）。 */
@Composable
private fun ShellAssistantSheet(
    activeId: String,
    onUse: (Assistant) -> Unit,
    onSetDefault: (Assistant) -> Unit,
    onOpenEditor: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val settings by Core.settings.flow.collectAsStateWithLifecycle(initialValue = remember { Core.settings.peekOrDefault() })
    AssistantSheet(
        assistants = settings.assistants,
        activeId = activeId.ifBlank { settings.activeAssistantId },
        settings = settings,
        onUse = onUse,
        onSetDefault = onSetDefault,
        onOpenEditor = onOpenEditor,
        onDismiss = onDismiss,
    )
}

/**
 * 助手编辑器的内容（主窗口全屏覆盖层里那一层）。订阅同样下沉到这里：
 * 覆盖层开着时改设置，只有编辑器本身重跑（#54 5.48）。
 */
@Composable
private fun AssistantEditorHost(
    id: String,
    backEnabled: Boolean,
    onSave: (Assistant) -> Unit,
    onDelete: (Assistant) -> Unit,
    onDismiss: () -> Unit,
) {
    val settings by Core.settings.flow.collectAsStateWithLifecycle(initialValue = remember { Core.settings.peekOrDefault() })
    val servers by Core.mcp.servers.collectAsStateWithLifecycle()
    val toolNames = remember(servers) {
        Core.tools.names() + com.suixing.agent.agent.SUBAGENT_SPECS.map { it.name }
    }
    val target = settings.assistants.firstOrNull { it.id == id } ?: Assistant(id = id, avatar = "🧭")
    AssistantEditor(
        initial = target,
        settings = settings,
        toolNames = toolNames,
        backEnabled = backEnabled,
        onSave = onSave,
        // 只剩一个助手时不给删（删完就没有「当前助手」了）。
        onDelete = if (settings.assistants.size > 1) { { onDelete(target) } } else null,
        onDismiss = onDismiss,
    )
}

/**
 * Enable the 14dp offscreen onboarding [BlurEffect] only on Android 12+ (API 31+) devices that
 * are not marked as low-RAM; low-RAM devices fall back to scale, translation, and alpha dimming.
 */
internal fun shouldEnableOnboardingBlur(sdkInt: Int, isLowRamDevice: Boolean): Boolean =
    sdkInt >= Build.VERSION_CODES.S && !isLowRamDevice

private class BlurEffectCache {
    var step: Int = -1
    var effect: BlurEffect? = null
}

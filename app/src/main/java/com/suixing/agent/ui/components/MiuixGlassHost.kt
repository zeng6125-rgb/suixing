package com.suixing.agent.ui.components

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.core.Core
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.miuixScaledCorner
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.glass.GlassDropdownDefaults
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.PopupLayout

private class GlassScene(val backdrop: LayerBackdrop) {
    var consumers by mutableIntStateOf(0)
    var webViews by mutableIntStateOf(0)
    var warmed by mutableStateOf(false)
}

private val LocalGlassScene = staticCompositionLocalOf<GlassScene?> { null }
internal val LocalPrewarmedGlassBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

private const val GLASS_POPUP_EXIT_MS = 360L
private val GlassOverlayHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val GlassOverlayFillSizeModifier = Modifier.fillMaxSize()
private val GlassOverlayFillSizeHighFpsModifier = Modifier
    .fillMaxSize()
    .preferredFrameRate(FrameRateCategory.High)
// Above HWUI's NON_ZERO_ALPHA cull threshold (0.001f) yet < 1 LSB (0.002 * 255 = 0.51) so
// RenderThread compiles & caches AGSL/Vulkan shaders invisibly during idle post-startup.
private val GlassPrewarmHostModifier = Modifier.graphicsLayer { alpha = 0.002f }
private val GlassPrewarmProbeModifier = Modifier.size(24.dp)
private val GlassPrewarmBlurProbeModifier = Modifier
    .size(16.dp)
    .graphicsLayer {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            renderEffect = BlurEffect(4f, 4f, TileMode.Clamp)
        }
    }
    .background(Color.White)
private val ZeroWindowInsets = WindowInsets(0, 0, 0, 0)
private val ZeroPaddingValues = PaddingValues(0.dp)
private val GlassActionMenuContentPadding = PaddingValues(vertical = GlassPopupDefaults.ContentPaddingVertical)
internal val LocalGlassPopupContentMaxHeight = compositionLocalOf { Dp.Infinity }

/**
 * Provides the root MIUIX [Scaffold] popup host across both Standard MIUIX and MIUIX Glass modes
 * while preserving the wrapped subtree across `miuixGlass` toggles via [movableContentOf].
 */
@Composable
internal fun MiuixOverlayHost(
    useGlass: Boolean,
    content: @Composable () -> Unit,
) {
    val sharedContent = remember {
        movableContentOf<@Composable () -> Unit> { body -> body() }
    }
    if (useGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        MiuixGlassHost { sharedContent(content) }
    } else {
        Scaffold(
            modifier = GlassOverlayFillSizeModifier,
            contentWindowInsets = ZeroWindowInsets,
            containerColor = Color.Transparent,
        ) {
            Box(GlassOverlayFillSizeModifier) {
                sharedContent(content)
            }
        }
    }
}

/** The scaffold draws overlays above the sampled scene. Recording is attached only while in use. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun MiuixGlassHost(content: @Composable () -> Unit) {
    val backdrop = rememberLayerBackdrop(backgroundColor = MaterialTheme.colorScheme.background)
    val scene = remember(backdrop) { GlassScene(backdrop) }
    val captureBackdrop by remember(scene) {
        derivedStateOf { scene.webViews == 0 && scene.consumers > 0 }
    }
    val backdropModifier = remember(backdrop) { GlassOverlayFillSizeModifier.layerBackdrop(backdrop) }
    CompositionLocalProvider(LocalGlassScene provides scene) {
        Scaffold(
            modifier = GlassOverlayFillSizeModifier,
            contentWindowInsets = ZeroWindowInsets,
            containerColor = Color.Transparent,
        ) {
            Box(GlassOverlayFillSizeModifier) {
                Box(if (captureBackdrop) backdropModifier else GlassOverlayFillSizeModifier) {
                    content()
                }
                GlassOverlayShaderPrewarm(scene)
            }
        }
    }
}

// Chromium draws hardware layers directly. Recording the root again for an overlay can
// leave animated WebView layers missing for a frame when the menu opens or closes.
@Composable
internal fun ExcludeWebViewFromGlassCapture() {
    val scene = LocalGlassScene.current ?: return
    DisposableEffect(scene) {
        scene.webViews++
        onDispose { scene.webViews-- }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun GlassOverlayShaderPrewarm(scene: GlassScene) {
    if (scene.warmed) return
    var step by remember(scene) { mutableIntStateOf(0) }
    LaunchedEffect(scene) {
        if (!isRuntimeShaderSupported()) return@LaunchedEffect
        Core.startup.awaitMaintenance()
        withFrameNanos { }
        step = 1
        withFrameNanos { }
        step = 2
        withFrameNanos { }
        withFrameNanos { }
        scene.warmed = true
    }
    if (step == 0) return
    // Compile the same materials against a small local layer without recording the whole app.
    val backdrop = rememberLayerBackdrop(backgroundColor = MaterialTheme.colorScheme.background)
    Box(GlassPrewarmHostModifier) {
        Box(Modifier.size(88.dp, 24.dp).layerBackdrop(backdrop).background(Color.White))
        if (step == 2) GlassOverlayShaderPrewarmProbes(backdrop)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun GlassOverlayShaderPrewarmProbes(backdrop: LayerBackdrop) {
    val popupVisuals = GlassPopupDefaults.visuals()
    val dialogMaterial = GlassDialogDefaults.material()
    val dialogStroke = GlassDialogDefaults.stroke()
    val sheetMaterial = GlassBottomSheetDefaults.material()
    val sheetStroke = GlassBottomSheetDefaults.stroke()
    val probeShape = remember { GlassShape(8.dp) }
    Row {
        Box(
            modifier = GlassPrewarmProbeModifier.glassPanel(
                backdrop = backdrop,
                shape = probeShape,
                style = popupVisuals.style,
                material = popupVisuals.material,
                stroke = popupVisuals.stroke,
                shadow = popupVisuals.shadow,
                shading = true,
            ),
        )
        Box(
            modifier = GlassPrewarmProbeModifier.glassPanel(
                backdrop = backdrop,
                shape = probeShape,
                material = dialogMaterial,
                stroke = dialogStroke,
                shadow = GlassShadows.High,
                shading = true,
            ),
        )
        if (sheetMaterial != dialogMaterial || sheetStroke != dialogStroke) {
            Box(
                modifier = GlassPrewarmProbeModifier.glassPanel(
                    backdrop = backdrop,
                    shape = probeShape,
                    material = sheetMaterial,
                    stroke = sheetStroke,
                    shadow = GlassShadows.High,
                    shading = true,
                ),
            )
        }
        Box(modifier = GlassPrewarmBlurProbeModifier)
    }
}

@Composable
internal fun glassOverlayBackdrop(): LayerBackdrop? {
    val shared = LocalPrewarmedGlassBackdrop.current
    val scene = LocalGlassScene.current ?: return shared
    if (scene.webViews > 0) return null
    if (shared != null) {
        // A real menu opened during startup supersedes the pending shader probes.
        if (!scene.warmed) SideEffect { scene.warmed = true }
        return shared
    }
    DisposableEffect(scene) {
        scene.consumers++
        scene.warmed = true
        onDispose { scene.consumers-- }
    }
    return scene.backdrop
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MiuixGlassAnchoredPopupShell(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    minWidth: Dp,
    maxWidth: Dp,
    maxHeight: Dp,
    baseCornerRadius: Dp,
    contentPadding: PaddingValues,
    preferAbove: Boolean,
    minAboveSpace: Dp,
    minBelowSpace: Dp,
    anchorMode: GlassPopupAnchorMode,
    anchorProvider: (() -> LayoutCoordinates?)?,
    remeasureKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Store coordinates in a plain ref while closed so scroll/streaming never allocates or mutates snapshot state.
    val anchorCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val lastTriggerRect = remember { arrayOf(Rect.Zero) }
    var keepMounted by remember { mutableStateOf(visible) }
    var observedTriggerRect by remember { mutableStateOf(Rect.Zero) }
    if (anchorProvider == null) {
        // Use onPlaced while closed so dozens of idle menu anchors do not register global window-position
        // observers that fire at 120Hz during list scrolls and IME animations; promote to
        // onGloballyPositioned only while this popup is actually open.
        val closedAnchorModifier = remember(anchorCoords) {
            Modifier.onPlaced { coordinates ->
                anchorCoords[0] = coordinates.parentLayoutCoordinates
            }
        }
        val anchorModifier = if (visible) {
            Modifier.onGloballyPositioned { coordinates ->
                val parent = coordinates.parentLayoutCoordinates
                anchorCoords[0] = parent
                if (parent != null && parent.isAttached) {
                    val current = parent.boundsInWindow()
                    if (current.width > 0f && current != observedTriggerRect) observedTriggerRect = current
                }
            }
        } else {
            closedAnchorModifier
        }
        Spacer(anchorModifier)
    }
    if (!visible && !keepMounted) return

    val layoutVisible = remember { mutableStateOf(true) }
    val latestVisible by rememberUpdatedState(visible)
    val latestOnDismiss by rememberUpdatedState(onDismissRequest)
    val onDismissCallback = remember { { latestOnDismiss() } }
    val prewarmedBackdrop = glassOverlayBackdrop()
    val needsRootFrame = prewarmedBackdrop != null && LocalPrewarmedGlassBackdrop.current == null

    val triggerRect = if (visible) {
        val live = (anchorProvider?.invoke() ?: anchorCoords[0])?.takeIf { it.isAttached }?.boundsInWindow()
        when {
            live != null && live.width > 0f -> live
            observedTriggerRect.width > 0f -> observedTriggerRect
            else -> lastTriggerRect[0]
        }
    } else {
        lastTriggerRect[0]
    }
    if (triggerRect.width > 0f) {
        lastTriggerRect[0] = triggerRect
    }

    LaunchedEffect(visible) {
        if (visible) {
            keepMounted = true
            layoutVisible.value = true
        } else if (keepMounted) {
            // Let MIUIX arcPosition(false) (response 0.35s) / arcFade(false) settle before unmounting PopupLayout.
            delay(GLASS_POPUP_EXIT_MS)
            if (!latestVisible) {
                layoutVisible.value = false
                keepMounted = false
                lastTriggerRect[0] = Rect.Zero
                observedTriggerRect = Rect.Zero
            }
        }
    }

    if (triggerRect.width <= 0f) {
        return
    }

    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val containerSize = LocalWindowInfo.current.containerSize
    val windowWidthPx = containerSize.width.toFloat()
    val windowHeightPx = containerSize.height.toFloat()
    val lastImeBottomPx = remember(density) { FloatArray(1) }
    if (visible) {
        val imeTargetBottom = maxOf(
            WindowInsets.imeAnimationSource.getBottom(density),
            WindowInsets.imeAnimationTarget.getBottom(density),
        )
        val effectiveBottom = if (imeTargetBottom > 0) imeTargetBottom else WindowInsets.ime.getBottom(density)
        lastImeBottomPx[0] = effectiveBottom.toFloat()
    }
    val imeBottomPx = lastImeBottomPx[0]
    val safeTopPx = WindowInsets.statusBars.getTop(density).toFloat()
    val gapPx = with(density) { 8.dp.toPx() }
    val safeMarginPx = with(density) { 16.dp.toPx() }
    val estWidthPx = with(density) { minWidth.toPx() }
    val minAbovePx = with(density) { minAboveSpace.toPx() }
    val minBelowPx = with(density) { minBelowSpace.toPx() }
    val nudgePx = with(density) {
        when (anchorMode) {
            is GlassPopupAnchorMode.TriggerLeft -> anchorMode.nudge.toPx()
            else -> 0f
        }
    }
    val spec = resolveGlassDropdownAnchor(
        trigger = triggerRect,
        windowWidthPx = windowWidthPx,
        windowHeightPx = windowHeightPx,
        safeTopPx = safeTopPx,
        usableBottomPx = windowHeightPx - maxOf(safeMarginPx, imeBottomPx),
        safeMarginPx = safeMarginPx,
        gapPx = gapPx,
        estimatedMenuWidthPx = estWidthPx,
        nudgePx = nudgePx,
        anchorMode = anchorMode,
        preferAbove = preferAbove,
        minAboveSpacePx = minAbovePx,
        minBelowSpacePx = minBelowPx,
        layoutDirection = layoutDirection,
    )
    val cornerRadius = miuixScaledCorner(baseCornerRadius, LocalMiuixCornerScale.current)
    val bottomClearanceDp = with(density) {
        val raw = if (spec.openAbove) {
            maxOf(imeBottomPx, windowHeightPx - (spec.virtualAnchor.bottom + safeMarginPx))
        } else {
            imeBottomPx
        }
        raw.coerceAtLeast(0f).toDp()
    }
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val contentMaxHeight = with(density) {
        val available = glassPopupAvailableHeightPx(
            windowHeightPx = containerSize.height,
            safeTopPx = safeInsets.getTop(this),
            safeBottomPx = safeInsets.getBottom(this),
            bottomClearancePx = bottomClearanceDp.roundToPx(),
            safeMarginPx = safeMarginPx.roundToInt(),
        ).toDp()
        (minOf(maxHeight, available) - contentPadding.calculateTopPadding() -
            contentPadding.calculateBottomPadding()).coerceAtLeast(0.dp)
    }
    PopupLayout(
        visible = layoutVisible,
        enableWindowDim = false,
        enableBackHandler = false,
        enterTransition = EnterTransition.None,
        exitTransition = ExitTransition.None,
        renderInRootScaffold = true,
    ) {
        val popupAnchor = rememberGlassPopupAnchor()
        val hostCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
        var anchorPositioned by remember { mutableStateOf(false) }
        var rootReady by remember(prewarmedBackdrop) { mutableStateOf(false) }
        if (needsRootFrame && visible && anchorPositioned && !rootReady) {
            LaunchedEffect(prewarmedBackdrop) {
                // Only a newly attached root backdrop needs a frame to record the scene.
                withFrameNanos { }
                rootReady = true
            }
        }
        val sizing = remember(minWidth, maxWidth, maxHeight) {
            GlassPopupSizing(
                minWidth = minWidth,
                maxWidth = maxWidth,
                maxHeight = maxHeight,
                safeMargin = 16.dp,
            )
        }
        val scopedContent: @Composable ColumnScope.() -> Unit = remember(content, remeasureKey, contentMaxHeight) {
            {
                CompositionLocalProvider(LocalGlassPopupContentMaxHeight provides contentMaxHeight) {
                    content()
                }
            }
        }
        val outsideTapModifier = remember {
            GlassOverlayFillSizeModifier.pointerInput(Unit) {
                detectTapGestures { latestOnDismiss() }
            }
        }
        val hostContainerModifier = remember(bottomClearanceDp, hostCoords) {
            GlassOverlayFillSizeModifier
                .padding(bottom = bottomClearanceDp)
                .onPlaced { hostCoords[0] = it }
        }
        CompositionLocalProvider(LocalPrewarmedGlassBackdrop provides prewarmedBackdrop) {
            Box(GlassOverlayFillSizeHighFpsModifier) {
                if (visible) {
                    // Catches outside taps inside any IME / upward-clearance area below the constrained surface.
                    Box(outsideTapModifier)
                }
                Box(hostContainerModifier) {
                    Spacer(
                        Modifier
                            .layout { measurable, _ ->
                                val v = spec.virtualAnchor
                                val w = v.width.roundToInt().coerceAtLeast(1)
                                val h = v.height.roundToInt().coerceAtLeast(1)
                                val placeable = measurable.measure(Constraints.fixed(w, h))
                                val origin = hostCoords[0]?.takeIf { it.isAttached }?.positionInWindow() ?: Offset.Zero
                                val x = (v.left - origin.x).roundToInt()
                                val y = (v.top - origin.y).roundToInt()
                                layout(0, 0) { placeable.place(x, y) }
                            }
                            .glassPopupAnchorValue(popupAnchor)
                            .onGloballyPositioned {
                                if (!anchorPositioned) anchorPositioned = true
                            },
                    )
                    GlassDropdownPopup(
                        show = visible && anchorPositioned && (!needsRootFrame || rootReady),
                        onDismissRequest = onDismissCallback,
                        anchorBounds = spec.virtualAnchor,
                        backdrop = prewarmedBackdrop,
                        modifier = GlassOverlayHighFrameRateModifier,
                        anchor = popupAnchor,
                        sizing = sizing,
                        visuals = GlassPopupDefaults.visuals(),
                        cornerRadius = cornerRadius,
                        contentPadding = contentPadding,
                        content = scopedContent,
                    )
                }
            }
        }
    }
}

@Composable
internal fun MiuixGlassActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    minWidth: Dp,
    maxHeight: Dp,
    anchorWidth: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val resolvedMinWidth = anchorWidth?.takeIf { it > 0.dp } ?: minWidth
    val resolvedMaxWidth = anchorWidth?.takeIf { it > 0.dp } ?: maxOf(minWidth, GlassPopupDefaults.MaxWidth)
    val boundedMaxHeight = if (maxHeight != Dp.Infinity) maxHeight else GlassPopupDefaults.MaxHeight
    MiuixGlassAnchoredPopupShell(
        visible = expanded,
        onDismissRequest = onDismissRequest,
        minWidth = resolvedMinWidth,
        maxWidth = resolvedMaxWidth,
        maxHeight = boundedMaxHeight,
        baseCornerRadius = GlassDropdownDefaults.CornerRadius,
        contentPadding = GlassActionMenuContentPadding,
        preferAbove = false,
        minAboveSpace = 120.dp,
        minBelowSpace = 120.dp,
        anchorMode = GlassPopupAnchorMode.AutoSide,
        anchorProvider = null,
    ) {
        CompositionLocalProvider(LocalGlassMenu provides true) {
            content()
        }
    }
}

@Composable
internal fun MiuixGlassStatusPopup(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    minWidth: Dp = 200.dp,
    maxWidth: Dp = Dp.Unspecified,
    maxHeight: Dp = Dp.Unspecified,
    contentPadding: PaddingValues = PopupCardPadding,
    preferAbove: Boolean = false,
    anchorMode: GlassPopupAnchorMode = GlassPopupAnchorMode.AutoSide,
    anchorProvider: (() -> LayoutCoordinates?)? = null,
    remeasureKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val resolvedMaxWidth = if (maxWidth != Dp.Unspecified) maxWidth else GlassPopupDefaults.MaxWidth
    val resolvedMaxHeight = if (maxHeight != Dp.Unspecified && maxHeight != Dp.Infinity) {
        maxHeight
    } else {
        GlassPopupDefaults.MaxHeight
    }
    MiuixGlassAnchoredPopupShell(
        visible = visible,
        onDismissRequest = onDismissRequest,
        minWidth = minWidth,
        maxWidth = resolvedMaxWidth,
        maxHeight = resolvedMaxHeight,
        baseCornerRadius = GlassDropdownDefaults.CornerRadius,
        contentPadding = contentPadding,
        preferAbove = preferAbove,
        minAboveSpace = 150.dp,
        minBelowSpace = 120.dp,
        anchorMode = anchorMode,
        anchorProvider = anchorProvider,
        remeasureKey = remeasureKey,
    ) {
        ProvideDualContentColor(scheme.onSurfaceContainer) {
            content()
        }
    }
}

@Composable
internal fun MiuixGlassFloatingPopup(
    active: Boolean,
    popupPositionProvider: PopupPositionProvider,
    content: @Composable () -> Unit,
) {
    val anchorCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val hostCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val anchorModifier = remember(anchorCoords) {
        Modifier.onPlaced { coordinates ->
            anchorCoords[0] = coordinates.parentLayoutCoordinates
        }
    }
    Spacer(anchorModifier)
    if (!active) return
    // Pre-acquire the root LayerBackdrop as soon as the floating popup activates so the scene is
    // already recorded when the inner card enters on the following frame.
    val prewarmedBackdrop = glassOverlayBackdrop()
    val visibleState = remember { mutableStateOf(true) }
    val layoutDirection = LocalLayoutDirection.current
    PopupLayout(
        visible = visibleState,
        enableWindowDim = false,
        enableBackHandler = false,
        enterTransition = EnterTransition.None,
        exitTransition = ExitTransition.None,
        renderInRootScaffold = true,
    ) {
        CompositionLocalProvider(LocalPrewarmedGlassBackdrop provides prewarmedBackdrop) {
            Layout(
                modifier = GlassOverlayFillSizeHighFpsModifier
                    .onPlaced { hostCoords[0] = it },
                content = content,
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                val placeables = measurables.map { it.measure(loose) }
                val popupWidth = placeables.maxOfOrNull { it.width } ?: 0
                val popupHeight = placeables.maxOfOrNull { it.height } ?: 0
                val anchorRect = anchorCoords[0]?.takeIf { it.isAttached }?.boundsInWindow()
                val hostOrigin = hostCoords[0]?.takeIf { it.isAttached }?.positionInWindow() ?: Offset.Zero
                val intRect = anchorRect?.let {
                    IntRect(
                        left = it.left.roundToInt(),
                        top = it.top.roundToInt(),
                        right = it.right.roundToInt(),
                        bottom = it.bottom.roundToInt(),
                    )
                } ?: IntRect.Zero
                val pos = popupPositionProvider.calculatePosition(
                    anchorBounds = intRect,
                    windowSize = IntSize(constraints.maxWidth, constraints.maxHeight),
                    layoutDirection = layoutDirection,
                    popupContentSize = IntSize(popupWidth, popupHeight),
                )
                layout(constraints.maxWidth, constraints.maxHeight) {
                    if (anchorRect != null && anchorRect.width > 0f) {
                        val x = pos.x - hostOrigin.x.roundToInt()
                        val y = pos.y - hostOrigin.y.roundToInt()
                        placeables.forEach { it.placeRelative(x, y) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MiuixGlassFloatingCard(
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    GlassFloatingToolbar(
        modifier = modifier.then(GlassOverlayHighFrameRateModifier),
        backdrop = glassOverlayBackdrop(),
        cornerRadius = cornerRadius,
        outSidePadding = ZeroPaddingValues,
        material = GlassPopupDefaults.material(),
        fill = GlassPopupDefaults.containerColor(),
        stroke = GlassPopupDefaults.stroke(),
        shadow = GlassShadows.Regular,
    ) {
        ProvideDualContentColor(scheme.onSurfaceContainer) {
            content()
        }
    }
}

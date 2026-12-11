package com.suixing.agent.ui.components

import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.IdentityHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private val LocalMenuRippleHost = compositionLocalOf<MenuRippleRegistry?> { null }

/** Neutral feedback adapts to the surface's brightness, independently of the accent palette. */
@Composable
internal fun neutralRippleColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() >= 0.5f) Color.Black else Color.White

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberMenuRippleConfiguration(): RippleConfiguration {
    val color = neutralRippleColor()
    return remember(color) { RippleConfiguration(color = color) }
}

/** The original content measures the host; the feedback layer only matches its final size. */
@Composable
internal fun MenuRippleHost(
    modifier: Modifier = Modifier,
    horizontalOverflow: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    val registry = remember { MenuRippleRegistry() }
    val density = LocalDensity.current
    val overflowPx = with(density) { horizontalOverflow.roundToPx().coerceAtLeast(0) }
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val rippleColor = neutralRippleColor()
    val localIndication = LocalIndication.current
    val indication = if (useMiuix) localIndication else remember(rippleColor) { ripple(color = rippleColor) }
    SideEffect { registry.horizontalOverflowPx = overflowPx }
    DisposableEffect(registry) {
        onDispose { registry.clear() }
    }
    Box(
        modifier.then(registry.positionModifier),
        propagateMinConstraints = true,
    ) {
        CompositionLocalProvider(LocalMenuRippleHost provides registry, content = content)
        if (registry.activeItems.isNotEmpty()) {
            Box(
                Modifier.matchParentSize().layout { measurable, constraints ->
                    val extraWidth = overflowPx * 2
                    val expanded = constraints.copy(
                        minWidth = constraints.minWidth + extraWidth,
                        maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + extraWidth
                            else Constraints.Infinity,
                    )
                    val layer = measurable.measure(expanded)
                    layout((layer.width - extraWidth).coerceAtLeast(0), layer.height) {
                        layer.placeRelative(-overflowPx, 0)
                    }
                },
            ) {
                registry.activeItems.forEach { item ->
                    key(item) {
                        MenuRippleLayer(item, indication)
                    }
                }
            }
        }
    }
}

/**
 * Feedback layer reads geometry in layout/draw phases only, so row placement or scrolling
 * never triggers recomposition.
 */
@Composable
private fun MenuRippleLayer(item: MenuRippleItem, indication: Indication) {
    Box(
        Modifier.fillMaxWidth()
            .layout { measurable, constraints ->
                val heightPx = item.heightPx.coerceAtLeast(0)
                val placeable = measurable.measure(
                    constraints.copy(minHeight = heightPx, maxHeight = heightPx),
                )
                layout(placeable.width, heightPx) {
                    placeable.place(0, item.topPx.roundToInt())
                }
            }
            .clip(item.shape)
            .drawWithContent {
                val top = (item.visibleTopPx - item.topPx).coerceIn(0f, size.height)
                val bottom = (item.visibleBottomPx - item.topPx).coerceIn(top, size.height)
                if (bottom > top) {
                    clipRect(top = top, bottom = bottom) {
                        this@drawWithContent.drawContent()
                    }
                }
            }
            .indication(item.interactionSource, indication),
    )
}

/** One feedback owner per original control, with no added click target or semantics. */
@Composable
internal fun rememberMenuRippleItem(shape: Shape = MaterialTheme.shapes.small): MenuRippleItem? {
    val registry = LocalMenuRippleHost.current ?: return null
    val item = remember(registry) { MenuRippleItem(registry, shape) }
    SideEffect { item.shape = shape }
    DisposableEffect(registry, item) {
        registry.register(item)
        onDispose {
            registry.unregister(item)
            item.clear()
        }
    }
    return item
}

internal fun Modifier.menuRipplePosition(item: MenuRippleItem?): Modifier =
    if (item == null) this else then(item.positionModifier)

/** Keep the caller's modifier order and original clickable geometry. */
@Composable
internal fun Modifier.menuRippleClickable(
    enabled: Boolean = true,
    role: Role? = null,
    onClick: () -> Unit,
): Modifier {
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    val cornerScale = com.suixing.agent.ui.theme.LocalMiuixCornerScale.current
    val fallbackShape = MaterialTheme.shapes.small
    val shape = remember(useMiuix, cornerScale, fallbackShape) {
        if (useMiuix) {
            RoundedCornerShape(com.suixing.agent.ui.theme.miuixScaledCorner(10.dp, cornerScale))
        } else {
            fallbackShape
        }
    }
    val item = rememberMenuRippleItem(shape)
    val source = item?.interactionSource ?: remember { MutableInteractionSource() }
    val indication = if (item == null) {
        if (useMiuix) {
            LocalIndication.current
        } else {
            val color = neutralRippleColor()
            remember(color) { ripple(color = color) }
        }
    } else {
        null
    }
    // The host clips feedback on its own layer, leaving room for icons shifted into card padding.
    val feedbackModifier = if (item == null) clip(shape) else menuRipplePosition(item)
    return feedbackModifier.clickable(
        enabled = enabled,
        role = role,
        interactionSource = source,
        indication = indication,
        onClick = onClick,
    )
}

@Stable
internal class MenuRippleItem internal constructor(private val registry: MenuRippleRegistry, shape: Shape) {
    internal var shape by mutableStateOf(shape)
    private var coordinates: LayoutCoordinates? = null
    private var leftPx = 0f
    internal var active: Boolean = false
        private set
    internal var topPx by mutableFloatStateOf(0f)
        private set
    internal var heightPx by mutableIntStateOf(0)
        private set
    internal var visibleTopPx by mutableFloatStateOf(0f)
        private set
    internal var visibleBottomPx by mutableFloatStateOf(0f)
        private set
    private val source = HorizontalMenuInteractionSource(
        onInteraction = { registry.activate(this) },
        left = { leftPx + registry.horizontalOverflowPx },
    )
    val interactionSource: MutableInteractionSource get() = source
    internal val positionModifier: Modifier = Modifier.onGloballyPositioned(::place)

    internal fun place(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        if (active) registry.update(this)
    }

    internal fun markActive(host: LayoutCoordinates?) {
        active = true
        update(host)
    }

    internal fun update(host: LayoutCoordinates?) {
        val control = coordinates
        if (host?.isAttached != true || control?.isAttached != true) {
            if (visibleTopPx != 0f) visibleTopPx = 0f
            if (visibleBottomPx != 0f) visibleBottomPx = 0f
            return
        }
        val bounds = host.localBoundingBoxOf(control, clipBounds = false)
        val visibleBounds = host.localBoundingBoxOf(control, clipBounds = true)
        leftPx = bounds.left
        topPx = bounds.top
        heightPx = control.size.height
        visibleTopPx = visibleBounds.top
        visibleBottomPx = visibleBounds.bottom
    }

    internal fun clear() {
        active = false
        coordinates = null
        visibleTopPx = 0f
        visibleBottomPx = 0f
        source.clear()
    }
}

internal class MenuRippleRegistry {
    private val registered = ArrayList<MenuRippleItem>()
    val activeItems = mutableStateListOf<MenuRippleItem>()
    val positionModifier: Modifier = Modifier.onGloballyPositioned(::placeHost)
    var horizontalOverflowPx = 0
    private var coordinates: LayoutCoordinates? = null

    fun register(item: MenuRippleItem) {
        registered.add(item)
    }

    fun unregister(item: MenuRippleItem) {
        registered.remove(item)
        activeItems.remove(item)
    }

    fun activate(item: MenuRippleItem) {
        if (item.active) return
        item.markActive(coordinates)
        if (item !in activeItems) {
            activeItems.add(item)
        }
    }

    fun placeHost(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        for (i in 0 until activeItems.size) {
            activeItems[i].update(coordinates)
        }
    }

    fun update(item: MenuRippleItem) { item.update(coordinates) }

    fun clear() {
        coordinates = null
        for (i in 0 until registered.size) {
            registered[i].clear()
        }
        registered.clear()
        activeItems.clear()
    }
}

/** Release and Cancel must refer to the remapped Press object seen by the native ripple. */
internal class HorizontalMenuInteractionSource(
    private val onInteraction: () -> Unit = {},
    private val left: () -> Float,
) : MutableInteractionSource {
    private val delegate = MutableInteractionSource()
    private val presses = IdentityHashMap<PressInteraction.Press, PressInteraction.Press>()
    private val pending = ArrayDeque<Interaction>(4)
    private var collectorAttached = false

    override val interactions: Flow<Interaction> = flow {
        val buffered = synchronized(pending) {
            collectorAttached = true
            if (pending.isEmpty()) null else ArrayList(pending).also { pending.clear() }
        }
        if (buffered != null) {
            for (i in 0 until buffered.size) {
                emit(buffered[i])
            }
        }
        try {
            delegate.interactions.collect { emit(it) }
        } finally {
            synchronized(pending) {
                collectorAttached = false
            }
        }
    }

    override suspend fun emit(interaction: Interaction) {
        onInteraction()
        val remapped = remap(interaction)
        val shouldBuffer = synchronized(pending) {
            if (!collectorAttached) {
                enqueuePendingLocked(remapped)
                true
            } else {
                false
            }
        }
        if (!shouldBuffer) {
            delegate.emit(remapped)
        }
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        onInteraction()
        val remapped = remap(interaction)
        val buffered = synchronized(pending) {
            if (!collectorAttached) {
                enqueuePendingLocked(remapped)
                true
            } else {
                false
            }
        }
        return if (buffered) true else delegate.tryEmit(remapped)
    }

    private fun enqueuePendingLocked(interaction: Interaction) {
        while (pending.size >= 4) pending.removeFirst()
        pending.addLast(interaction)
    }

    private fun remap(interaction: Interaction): Interaction = when (interaction) {
        is PressInteraction.Press -> {
            val position = interaction.pressPosition
            PressInteraction.Press(
                if (position.isSpecified) Offset(position.x + left(), position.y) else position,
            ).also { presses[interaction] = it }
        }
        is PressInteraction.Release -> presses.remove(interaction.press)?.let { PressInteraction.Release(it) }
            ?: interaction
        is PressInteraction.Cancel -> presses.remove(interaction.press)?.let { PressInteraction.Cancel(it) }
            ?: interaction
        else -> interaction
    }

    fun clear() {
        presses.clear()
        synchronized(pending) {
            pending.clear()
        }
    }
}

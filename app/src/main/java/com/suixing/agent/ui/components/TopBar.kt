package com.suixing.agent.ui.components

import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.Velocity
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.utils.MiuixOverscrollFactory
import top.yukonga.miuix.kmp.utils.overScrollVertical
import kotlin.math.abs
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suixing.agent.R

/** Page actions share the same theme ink and touch target. */
@Composable
internal fun PageTopBarAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    glyphSize: Dp = pageTopBarActionGlyphDp(com.suixing.agent.ui.theme.LocalUseMiuix.current).dp,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixPageTopBarAction(
            icon = icon,
            contentDescription = contentDescription,
            onClick = onClick,
            enabled = enabled,
            glyphSize = glyphSize,
        )
        return
    }
    CircleIconAction(
        icon = rememberVectorPainter(icon),
        label = contentDescription,
        onClick = onClick,
        size = 40.dp,
        glyphSize = glyphSize,
        enabled = enabled,
    )
}

private val DefaultTopBarTextActionPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
private val TopBarHandleGapModifier = Modifier.width(10.dp)
private val TopBarLeadingGapModifier = Modifier.width(12.dp)
private val TopBarSubtitleChevronModifier = Modifier.size(16.dp)
private val TopBarSubtitleTrailingGapModifier = Modifier.width(8.dp)
private val TopBarBodyFullSizeModifier = Modifier.fillMaxSize()
private val TopBarBottomGapModifier = Modifier.height(12.dp)

/** Text actions inside a top bar share the height, shape, and glass treatment of icon actions. */
@Composable
internal fun PageTopBarTextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixPageTopBarTextAction(
            label = label,
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            primary = primary,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 40.dp),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (primary) scheme.primary else scheme.onSurface,
        ),
        contentPadding = DefaultTopBarTextActionPadding,
    ) {
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The screen header every tab opens with.
 *
 * The sidebar handle lives here rather than in each screen: the shell publishes
 * [LocalOpenSidebar] once and every header grows the same button, so a new screen
 * cannot forget to offer the way back to the rest of the app.
 */
@Composable
fun SuixingTopBar(
    title: String,
    subtitle: String? = null,
    onSubtitleClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    subtitleTrailing: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    /**
     * 行内容的起始内边距。默认 8dp（有抽屉手柄的页：手柄自己带视觉重量）；没有手柄、
     * 直接以头像/返回箭头开头的页传 16dp，与页面内容的 16dp 边距对齐（用户：编辑页
     * 「左边距大一点点」）。
     */
    startPadding: Dp = 8.dp,
    onBack: (() -> Unit)? = null,
    backdrop: Backdrop? = null,
    isContentScrolled: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
    if (useMiuix && onBack != null) {
        PageTopBar(
            title = title,
            onBack = onBack,
            subtitle = subtitle,
            backdrop = backdrop,
            isContentScrolled = isContentScrolled,
            actions = actions,
        )
        return
    }
    Box(
        Modifier
            .fillMaxWidth()
            .then(
                if (useMiuix) {
                    Modifier.background(scheme.background)
                } else {
                    Modifier.background(
                        // 三档渐隐，不是两档：两档（10% → 透明）在 68dp 的高度里到一半就淡没了，
                        // 按钮与标题看着像浮在文字上。18%/6% 用户仍说「淡」——这一栏背后是整页
                        // surface，对比只来自 primary 与 surface 的色差，18% 在浅色主题里只有几个
                        // 色阶。现在 26%/10% 起步，到栏底才归零，于是这一栏有明确的「底」，又不会
                        // 在栏下缘留一条硬边。
                        //
                        // 没有叠 surfaceContainerLow(0.35) 的平铺：平铺在渐变最淡的栏底仍是满值，
                        // 栏底会立刻撞回页面的 surface，正好把这条渐变要消掉的那条硬边又画回来。
                        // 「有底」由 26% 的起步和下面那条 1dp 收边一起给，不需要再加一层。
                        remember(scheme.primary) {
                            Brush.verticalGradient(
                                0f to scheme.primary.copy(alpha = 0.26f),
                                0.55f to scheme.primary.copy(alpha = 0.10f),
                                1f to Color.Transparent,
                            )
                        },
                    )
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .statusBarsPadding()
                .fillMaxWidth()
                .padding(start = startPadding, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // On the left, because the drawer it opens is on the left: a handle on the
            // far side of the header from the panel it reveals reads as a bug even when
            // it works.
            val openSidebar = LocalOpenSidebar.current
            if (openSidebar != null) {
                // The round handle, not the rounded square: the user held the square
                // against a circular reference and read the button as unchanged. Its 44dp
                // is the chat header's own handle size — this bar and that one are the
                // app's top bars, and their handles were 38dp and 44dp side by side.
                DrawerButton(size = 44.dp)
                Spacer(TopBarHandleGapModifier)
            }
            if (leading != null) {
                leading()
                Spacer(TopBarLeadingGapModifier)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null || subtitleTrailing != null) {
                    val interactive = onSubtitleClick != null
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (subtitle != null) {
                            // One button for the label and its caret. They used to be two
                            // clickables, so TalkBack announced the switch twice and the caret
                            // on its own was a 16dp target. The caret is decoration now and the
                            // pair carries a standard 48dp target — the bar grows by it when a
                            // screen turns the subtitle into a control.
                            Row(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .then(
                                        // 可点与否只看这一处：原来靠上面的 `interactive` 保证
                                        // 这里的 `!!` 安全，两处一旦不同步就是点击即崩。
                                        onSubtitleClick?.let { tap ->
                                            Modifier
                                                .heightIn(min = 48.dp)
                                                .suixingClickable(MaterialTheme.shapes.small, onClick = tap)
                                                .padding(horizontal = 6.dp)
                                        } ?: Modifier,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (interactive) {
                                        scheme.primary
                                    } else {
                                        scheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (interactive) {
                                    Icon(
                                        painter = suixingIconPainter(R.drawable.ic_chevron_down),
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = TopBarSubtitleChevronModifier,
                                    )
                                }
                            }
                        }
                        if (subtitleTrailing != null) {
                            Spacer(TopBarSubtitleTrailingGapModifier)
                            subtitleTrailing()
                        }
                    }
                }
            }
            actions()
        }
        // 栏底不再画任何线：发丝线、渐变收边都去掉了——用户明确说「顶栏不要分割线了」。
        // 这一栏的分层改由渐变自己承担（顶部 26% 起步、到栏底归零），栏下缘本来就是软的。
    }
}

/**
 * The bar for a page that is not a top-level destination: a back button instead of the
 * drawer handle.
 *
 * The drawer belongs to the chat screen alone. On a sub-page a hamburger offers a way
 * *sideways* out of a screen the user is in the middle of, while the way back — the one
 * they actually want — is not on screen at all.
 */
@Composable
internal fun rememberGlassTopBarBackdrop(pageColor: Color): LayerBackdrop? =
    if (pageBackdropOverlayActive(com.suixing.agent.ui.theme.LocalMiuixGlass.current)) {
        rememberLayerBackdrop(backgroundColor = pageColor)
    } else {
        null
    }

private class HorizontalOnlyOverscrollFactory(
    private val delegateFactory: OverscrollFactory,
) : OverscrollFactory {
    override fun createOverscrollEffect(): OverscrollEffect =
        HorizontalOnlyOverscrollEffect(delegateFactory.createOverscrollEffect())

    override fun equals(other: Any?): Boolean =
        other is HorizontalOnlyOverscrollFactory && delegateFactory == other.delegateFactory

    override fun hashCode(): Int = delegateFactory.hashCode()
}

private class HorizontalOnlyOverscrollEffect(
    private val delegate: OverscrollEffect,
) : OverscrollEffect {
    override val isInProgress: Boolean
        get() = delegate.isInProgress

    override val node: DelegatableNode
        get() = delegate.node

    override fun applyToScroll(
        delta: Offset,
        source: NestedScrollSource,
        performScroll: (Offset) -> Offset,
    ): Offset {
        var consumedY = 0f
        val consumedX = delegate.applyToScroll(Offset(delta.x, 0f), source) { remainingHorizontal ->
            val inner = performScroll(Offset(remainingHorizontal.x, delta.y))
            consumedY = inner.y
            Offset(inner.x, 0f)
        }.x
        return Offset(consumedX, consumedY)
    }

    override suspend fun applyToFling(
        velocity: Velocity,
        performFling: suspend (Velocity) -> Velocity,
    ) {
        if (abs(velocity.x) < 0.01f && !delegate.isInProgress) {
            performFling(velocity).let { Unit }
            return
        }
        delegate.applyToFling(Velocity(velocity.x, 0f)) { remainingHorizontal ->
            val inner = performFling(Velocity(remainingHorizontal.x, velocity.y))
            Velocity(inner.x, 0f)
        }
    }
}

/**
 * Mounts [backdrop] outside `overScrollVertical` so short pages that do not fill the viewport can
 * still bounce upward beneath [GlassTopAppBar] and report vertical overscroll offsets for the
 * floating circular top-bar buttons, while horizontal scrollers keep native MIUIX overscroll.
 */
private object GlassOverscrollDefaults {
    val horizontalOnly: OverscrollFactory by lazy(LazyThreadSafetyMode.NONE) {
        HorizontalOnlyOverscrollFactory(MiuixOverscrollFactory)
    }
}
private val TopBarHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val TopBarZeroWindowInsets = WindowInsets(0, 0, 0, 0)
private val MaterialPageTopBarRowModifier = Modifier
    .fillMaxWidth()
    .statusBarsPadding()
    .heightIn(min = 72.dp)
    .padding(horizontal = 12.dp)
    .offset(y = 16.dp)

/**
 * Evaluates whether the floating glass top bar is scrolled while short-circuiting scroll-state
 * reads completely outside MIUIX Glass mode so non-glass top bars never subscribe to list scroll.
 */
internal inline fun resolveTopBarScrolled(
    useGlass: Boolean,
    verticalOverscrolled: Boolean,
    isContentScrolled: () -> Boolean,
): Boolean = useGlass && (verticalOverscrolled || isContentScrolled())

@Composable
internal fun GlassBackdropOverscrollHost(
    backdrop: LayerBackdrop?,
    onVerticalOverscrollOffsetChange: (Float) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    if (backdrop == null) {
        content(Modifier)
        return
    }
    val hostModifier = remember(backdrop, onVerticalOverscrollOffsetChange) {
        Modifier
            .layerBackdrop(backdrop)
            .overScrollVertical(onOffsetChanged = onVerticalOverscrollOffsetChange)
    }
    CompositionLocalProvider(LocalOverscrollFactory provides GlassOverscrollDefaults.horizontalOnly) {
        content(hostModifier)
    }
}

@Composable
internal fun PageBackdropScaffold(
    title: String,
    onBack: () -> Unit,
    isContentScrolled: Boolean,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    topBarBottomContent: (@Composable () -> Unit)? = null,
    snackbarHost: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    imeAvoidance: Boolean = true,
    content: @Composable (contentModifier: Modifier, topPadding: Dp) -> Unit,
) {
    val scrolledState = rememberUpdatedState(isContentScrolled)
    val scrolledProvider = remember { { scrolledState.value } }
    PageBackdropScaffold(
        title = title,
        onBack = onBack,
        isContentScrolledProvider = scrolledProvider,
        modifier = modifier,
        subtitle = subtitle,
        actions = actions,
        topBarBottomContent = topBarBottomContent,
        snackbarHost = snackbarHost,
        bottomBar = bottomBar,
        imeAvoidance = imeAvoidance,
        content = content,
    )
}

@Composable
internal fun PageBackdropScaffold(
    title: String,
    onBack: () -> Unit,
    isContentScrolledProvider: () -> Boolean,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    topBarBottomContent: (@Composable () -> Unit)? = null,
    snackbarHost: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    imeAvoidance: Boolean = true,
    content: @Composable (contentModifier: Modifier, topPadding: Dp) -> Unit,
) {
    val pageColor = MaterialTheme.colorScheme.background
    val backdrop = rememberGlassTopBarBackdrop(pageColor)
    val useGlass = backdrop != null
    var verticalOverscrolled by remember(useGlass) { mutableStateOf(false) }
    val onOverscrollChange = remember(useGlass) {
        { offset: Float ->
            val floated = isVerticalOverscrollFloated(offset)
            if (verticalOverscrolled != floated) {
                verticalOverscrolled = floated
            }
        }
    }
    val isTopBarScrolledState = remember(useGlass, isContentScrolledProvider) {
        derivedStateOf {
            resolveTopBarScrolled(useGlass, verticalOverscrolled, isContentScrolledProvider)
        }
    }
    val heldImePx = LocalHeldImePx.current
    Scaffold(
        modifier = modifier
            .then(TopBarHighFrameRateModifier)
            .background(pageColor)
            .then(if (imeAvoidance) Modifier.imePaddingBottom(heldImePx) else Modifier),
        containerColor = pageColor,
        contentWindowInsets = TopBarZeroWindowInsets,
        topBar = {
            PageTopBar(
                title = title,
                onBack = onBack,
                subtitle = subtitle,
                backdrop = backdrop,
                isContentScrolled = isTopBarScrolledState.value,
                bottomContent = topBarBottomContent,
                actions = actions,
            )
        },
        snackbarHost = snackbarHost,
        bottomBar = bottomBar,
    ) { scaffoldPadding ->
        if (backdrop == null) {
            content(TopBarBodyFullSizeModifier.padding(scaffoldPadding), 0.dp)
        } else {
            val top = scaffoldPadding.calculateTopPadding()
            val bottom = scaffoldPadding.calculateBottomPadding()
            GlassBackdropOverscrollHost(
                backdrop = backdrop,
                onVerticalOverscrollOffsetChange = onOverscrollChange,
            ) { overscrollBackdropModifier ->
                content(TopBarBodyFullSizeModifier.padding(bottom = bottom).then(overscrollBackdropModifier), top)
            }
        }
    }
}

/** Shared immutable prefetch window for Compose 1.13+ LazyColumn composables. */
internal val DefaultListCacheWindow: LazyLayoutCacheWindow =
    LazyLayoutCacheWindow(aheadFraction = 0.75f, behindFraction = 0.5f)

@Composable
internal fun PageListBackdropScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    topBarBottomContent: (@Composable () -> Unit)? = null,
    snackbarHost: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (Modifier, PaddingValues, androidx.compose.foundation.lazy.LazyListState) -> Unit,
) {
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    val isContentScrolled = remember(state) { { state.canScrollBackward } }
    PageBackdropScaffold(
        title = title,
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
        modifier = modifier,
        subtitle = subtitle,
        actions = actions,
        topBarBottomContent = topBarBottomContent,
        snackbarHost = snackbarHost,
        bottomBar = bottomBar,
    ) { contentModifier, topPadding ->
        content(contentModifier, settingsPagePadding(topPadding), state)
    }
}

@Composable
fun PageTopBar(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) = PageTopBar(
    title = title,
    onBack = onBack,
    subtitle = subtitle,
    backdrop = null,
    isContentScrolled = false,
    bottomContent = null,
    actions = actions,
)

@Composable
internal fun PageTopBar(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    backdrop: Backdrop? = null,
    isContentScrolled: Boolean = false,
    bottomContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixPageTopBar(
            title = title,
            onBack = onBack,
            subtitle = subtitle,
            backdrop = backdrop,
            isContentScrolled = isContentScrolled,
            bottomContent = bottomContent,
            actions = actions,
        )
        return
    }
    // 栏底不画线，也不再铺另一层底色：底色与页面同一个 background（用户原话「顶栏的颜色和
    // 页面颜色一致就行，不用分色块」——这一栏原本用 surfaceContainerLow，于是只有子页顶上
    // 挂着一块看得见的色块）。分层只剩栏下那 12dp 空隙，也不靠阴影（README「不用阴影」）：
    // 阴影在滚动内容上方是一圈灰雾，浅色侧尤其脏。
    Surface(color = MaterialTheme.colorScheme.background) {
        Column {
            Row(
                // 56 → 64dp / min 72dp + 12dp bar inset + 16dp vertical offset (without changing bar height).
                modifier = MaterialPageTopBarRowModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // No disc behind the glyph on purpose: this bar is a filled surface of its
                // own, and a button with a second surface colour on top of it read as a
                // sticker. The chat header is the other way round — it floats over the
                // transcript with no fill, so there every button carries its own disc.
                CircleActionButton(
                    painter = suixingIconPainter(R.drawable.ic_arrow_left),
                    contentDescription = "返回",
                    onClick = onBack,
                    containerColor = Color.Transparent,
                    iconSize = 22.dp,
                    shadowElevation = 0.dp,
                )
                Spacer(TopBarLeadingGapModifier)
                // **结构性对齐**：标题的中心**必然**等于行的垂直中心（也就等于返回箭头 disc 的中心），
                // 与有没有副标题无关。保证它的是两个 modifier，不是任何补偿数字：
                //   · `Box(Modifier.weight(1f))` —— Box 的高度由**最高的子项**决定，而副标题是用
                //     `offset` 挂出去的（offset 不参与布局）⇒ Box 高 = 标题行高（titleMedium 25dp）
                //     ⇒ Box 被 Row 的 `CenterVertically` 居中 ⇒ **Box 中心 = 行中心**；
                //   · 标题 `align(Alignment.CenterStart)` ⇒ 标题在 Box 内居中 ⇒ **标题中心 = Box 中心**。
                //   串起来：标题中心 = 行中心 = disc 中心 ✔（不再依赖任何 ±Ndp 的补偿）。
                // 副标题：同样 CenterStart 居中，再整体下移「两行行高之和的一半」= 两行紧挨时的中心距；
                // 用 LocalDensity 把 sp 行高换算成 dp（`toDp()` 会算上 fontScale）⇒ 字号档变了自动跟随，
                // 不写死 9/18 这种数字。
                //
                // 历史（别再退回补丁）：这里曾用 `.offset(y = if (subtitle != null) 9.dp else 0.dp)`
                // 上下挪整列 —— 那是补偿数字，还写反过一次符号（−9 让标题比不改更歪 18dp）。
                // 只存在普通数组里，**不进快照**（issue #54 C-8）：`onTextLayout` 在测量/布局
                // 阶段回调，写 State 就是跨阶段回写 —— 每次文本排版都要多一轮组合+布局。
                // 位移在一趟布局里先测量后放置，存放位即可读到本次测量值；
                // 读点在 `offset { }` 里（放置阶段），与 MarkdownText 的 `caret[0]` 同一写法。
                val baseTitleStyle = MaterialTheme.typography.titleMedium
                val titleStyle = remember(baseTitleStyle) {
                    baseTitleStyle.copy(
                        platformStyle = androidx.compose.ui.text.PlatformTextStyle(
                            includeFontPadding = false,
                        ),
                    )
                }
                val opticalShift = remember(title, subtitle, titleStyle) { FloatArray(1) }
                val onTitleTextLayout = remember(opticalShift) {
                    { layout: TextLayoutResult -> opticalShift[0] = opticalCenterShift(layout) }
                }
                Box(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        // 关掉字体自带的上下留白：默认 includeFontPadding 让文字盒比字形盒高，
                        // 文字看起来比返回图标低半像素到一像素（用户：「标题和 icon 没有严格垂直居中」）。
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = onTitleTextLayout,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            // 字形视觉中心 vs 行盒中心：字体上伸/下伸不对称，居中盒子并不等于居中字。
                            // 用文字自己报上来的 baseline 算差多少，再补回同样的距离 —— 换字号/字体
                            // 自动跟随，不是写死的 ±Ndp。
                            .offset { IntOffset(0, opticalShift[0].roundToInt()) },
                    )
                    if (subtitle != null) {
                        // 行高**先取成局部 val**：`MaterialTheme.typography` 是 @Composable 读取，而
                        // `with(LocalDensity.current) { … }` 的 lambda 不是 @Composable ⇒ 在块内读它
                        // 编译不过（TextUnit 的类型推断也跟着塌：Unresolved reference 'plus'）。
                        // 读出来再换算就没这个问题；`(titleLine + subLine)` 保持 TextUnit、`/ 2` 也在
                        // TextUnit 上算，最后 `.toDp()`（会算上 fontScale ⇒ 字号档自动跟随）。
                        val subStyle = MaterialTheme.typography.bodySmall
                        val titleLine = baseTitleStyle.lineHeight
                        val subLine = subStyle.lineHeight
                        // 用 Dp 相加而不是 TextUnit 相加：TextUnit 的 `+` 在类型推断不稳时会被解析成
                        // 歧义候选（本轮就踩到：Unresolved reference 'plus' + 重载歧义）。先各自 toDp()
                        // 再相加，类型是明确的 Dp。toDp() 会算上 fontScale ⇒ 字号档自动跟随。
                        val density = LocalDensity.current
                        val stackShift: Dp = remember(density, titleLine, subLine) {
                            with(density) { titleLine.toDp() + subLine.toDp() } / 2
                        }
                        Text(
                            text = subtitle,
                            style = subStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .offset(y = stackShift),
                        )
                    }
                }
                actions()
            }
            // The gap every page's first control keeps from the bar — and why it sits *inside*
            // this Surface instead of beside it: Scaffold's topBar slot only takes the tallest
            // child (M3 1.3.1's ScaffoldLayout uses maxByOrNull { it.height }, every child
            // placed at (0,0)), so a Spacer emitted as a sibling adds no height in a Scaffold
            // host — only a Column host (tools, extension) ever saw it. This bar's colour is the
            // page background, so carrying the gap inside is invisible, and now every host gets
            // the same 12dp. 12dp reads as deliberate without wasting a row of content.
            Spacer(TopBarBottomGapModifier)
            bottomContent?.invoke()
        }
    }
}

/**
 * 让文字在行盒里**视觉**居中需要的位移（px，向下为正）。
 *
 * `Text` 的盒高是上伸 + 下伸，而不是字形的实际高度；中文/拉丁混排时字形压在 baseline 之上，
 * 盒子里下伸那一段是空的 ⇒ 盒子居中后字看起来偏高。这里按 baseline 与字高估出字形中心，
 * 与盒中心求差；字号、字体、行高变了都自动跟随，不需要写死补偿值。
 */
internal fun opticalCenterShift(layout: TextLayoutResult): Float {
    if (layout.lineCount <= 0) return 0f
    val baseline = layout.getLineBaseline(0)
    // 字形中心 ≈ baseline 往上半个字高（中文全角 ≈ 0.37em，英文大写 ≈ 0.36em）。
    val em = layout.layoutInput.style.fontSize
    val emPx = if (em.isSp) with(layout.layoutInput.density) { em.toPx() } else em.value
    val glyphCenter = baseline - emPx * 0.37f
    return layout.size.height / 2f - glyphCenter
}

package com.suixing.agent.ui.onboarding

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.suixing.agent.R
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.FONT_PRESET_SYSTEM
import com.suixing.agent.ui.chat.REVEAL_EASING
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingMark
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.theme.AppearancePalette
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.LocalUserBubbleColor
import com.suixing.agent.ui.theme.UI_THEME_DEFAULT
import com.suixing.agent.ui.theme.UI_THEME_MIUIX
import com.suixing.agent.ui.theme.miuixScaledCorner

private val ThemeModeOptions = listOf("跟随系统", "浅色", "深色")
private val FontPresetOptions = listOf("系统字体", "JAgent 字体")
private val FontScaleOptions = listOf("小", "标准", "大", "特大")
private val CornerScaleOptions = listOf("方正", "标准", "圆润")
private val AssistantStyleOptions = listOf("卡片", "扁平")

private val FontScaleLabels = listOf("小字号", "标准字号", "大字号", "特大字号")
private val CornerScaleLabels = listOf("方正圆角", "标准圆角", "圆润圆角")

private val ResetButtonModifier = Modifier
    .fillMaxWidth()
    .heightIn(min = SettingsStyle.ControlHeight)
private val PreviewCardPadding = PaddingValues(14.dp)
private val PreviewLiveDotModifier = Modifier.size(6.dp)
private val PreviewBodyPaddingModifier = Modifier.fillMaxWidth().padding(12.dp)
private val PreviewBubblePaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
private val PreviewBubbleGapSpacing = Arrangement.spacedBy(6.dp)
private val PreviewCardSpacing10 = Arrangement.spacedBy(10.dp)
private val PreviewCardSpacing14 = Arrangement.spacedBy(14.dp)
private val PreviewDotSpec = infiniteRepeatable<Float>(
    animation = tween(1600, easing = FastOutSlowInEasing),
    repeatMode = RepeatMode.Reverse,
)
private val PreviewPadTween = tween<Dp>(200, easing = REVEAL_EASING)
private val TileBorderWidthTween = tween<Float>(160, easing = REVEAL_EASING)
private val PreviewSummaryTransition =
    (fadeIn(tween(160)) + slideInVertically { 8 })
        .togetherWith(fadeOut(tween(100)) + slideOutVertically { -8 })
private val WireframeBoxShape = RoundedCornerShape(8.dp)
private val WireframeBoxModifier = Modifier
    .fillMaxWidth()
    .height(38.dp)
    .clip(WireframeBoxShape)
private val PaletteSwatchDotModifier = Modifier.size(21.dp).clip(CircleShape)
private val PaletteCheckEnter = fadeIn(tween(150)) + scaleIn(initialScale = 0.6f)
private val PaletteCheckExit = fadeOut(tween(100)) + scaleOut(targetScale = 0.6f)
private val PaletteCheckIconModifier = Modifier.size(12.dp)

private fun Modifier.animatedPadding(horizontal: State<Dp>, vertical: State<Dp>): Modifier =
    layout { measurable, constraints ->
        val hPx = horizontal.value.roundToPx()
        val vPx = vertical.value.roundToPx()
        val placeable = measurable.measure(constraints.offset(-hPx * 2, -vPx * 2))
        layout(
            constraints.constrainWidth(placeable.width + hPx * 2),
            constraints.constrainHeight(placeable.height + vPx * 2),
        ) {
            placeable.placeRelative(hPx, vPx)
        }
    }

/** 生成主题与配色的一行摘要，供预览徽章与完成页共用。 */
internal fun formatAppearanceSummary(
    settings: AppSettings,
    glassSupported: Boolean = true,
): String {
    val themeLabel = when {
        settings.uiTheme == UI_THEME_MIUIX && glassSupported && settings.miuixGlass -> "MIUIX（玻璃）"
        settings.uiTheme == UI_THEME_MIUIX -> "MIUIX"
        else -> "Material 3"
    }
    val paletteLabel = AppearancePalette.fromId(settings.paletteMode).label
    val modeLabel = when (settings.themeMode) {
        1 -> "浅色"
        2 -> "深色"
        else -> "跟随系统"
    }
    return "$themeLabel · $paletteLabel · $modeLabel"
}

/** 生成字体、字号、圆角与助手样式的摘要，供完成页展示。 */
internal fun formatTypographySummary(settings: AppSettings): String {
    val font = if (settings.fontPreset == FONT_PRESET_SYSTEM) "系统字体" else "JAgent 字体"
    val scale = FontScaleLabels[settings.fontScale.coerceIn(0, FontScaleLabels.lastIndex)]
    val corner = CornerScaleLabels[settings.cornerScale.coerceIn(0, CornerScaleLabels.lastIndex)]
    val style = if (settings.assistantCard) "卡片回复" else "扁平回复"
    return "$font · $scale · $corner · $style"
}

/**
 * 引导页第二页：外观设置。
 *
 * 所有选项通过 `Core.settings.update` 立即写盘并触发根部 `SuixingTheme` 重绘，
 * 用户可以在当前页直接看到 Material 3 / MIUIX、玻璃效果、深浅色、配色板、字体与气泡形态的实时 morph 变化。
 */
@Composable
fun OnboardingAppearancePage(
    settings: AppSettings,
    scroll: ScrollState,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
) {
    val glassSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val dark = LocalDarkTheme.current
    val currentPalette = AppearancePalette.fromId(settings.paletteMode)

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
    ) {
        Spacer(OnboardingTopGapModifier)
        OnboardingPageHeader(
            icon = suixingIcon(R.drawable.ic_palette),
            eyebrow = "个性外观",
            title = "挑一套顺眼的外观",
            subtitle = "所有改动实时生效，之后的每一步引导和主页都会立刻跟着换装。",
            modifier = Modifier.onboardingStaggeredEnter(0),
        )
        Spacer(OnboardingHeaderGapModifier)

        AppearanceLivePreviewCard(
            settings = settings,
            glassSupported = glassSupported,
            modifier = Modifier.onboardingStaggeredEnter(1),
        )
        Spacer(OnboardingSectionGapModifier)

        Column(modifier = Modifier.onboardingStaggeredEnter(2)) {
            OnboardingSectionLabel("主题与配色")
            SuixingCard {
                Column(
                    modifier = OnboardingFillWidthModifier,
                    verticalArrangement = PreviewCardSpacing14,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("界面风格", style = SettingsStyle.rowTitle)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Max),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ThemeStyleTile(
                                title = "Material 3",
                                caption = "原生通透质感",
                                isMiuixStyle = false,
                                selected = settings.uiTheme != UI_THEME_MIUIX,
                                onClick = { onUpdate { it.copy(uiTheme = UI_THEME_DEFAULT) } },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                            ThemeStyleTile(
                                title = "MIUIX",
                                caption = "HyperOS 风格",
                                isMiuixStyle = true,
                                selected = settings.uiTheme == UI_THEME_MIUIX,
                                onClick = { onUpdate { it.copy(uiTheme = UI_THEME_MIUIX) } },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                        }
                    }

                    OnboardingRevealPanel(visible = settings.uiTheme == UI_THEME_MIUIX) {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            SuixingHorizontalDivider()
                            SettingRow(
                                title = "玻璃效果",
                                subtitle = if (!glassSupported) "需要安卓 13 或更高版本" else "顶栏与弹窗叠加柔和模糊质感",
                                verticalPadding = 2.dp,
                                control = {
                                    SettingsSwitch(
                                        checked = glassSupported && settings.miuixGlass,
                                        onCheckedChange = { on -> onUpdate { it.copy(miuixGlass = on) } },
                                        enabled = glassSupported,
                                    )
                                },
                            )
                        }
                    }

                    SuixingHorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("深浅模式", style = SettingsStyle.rowTitle)
                        SegmentedPill(
                            options = ThemeModeOptions,
                            selectedIndex = settings.themeMode.coerceIn(0, 2),
                            onSelect = { index -> onUpdate { it.copy(themeMode = index) } },
                        )
                    }

                    SuixingHorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("配色方案", style = SettingsStyle.rowTitle)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Max),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AppearancePalette.entries.forEach { palette ->
                                PaletteSwatchCard(
                                    palette = palette,
                                    dark = dark,
                                    selected = palette == currentPalette,
                                    onClick = { onUpdate { it.copy(paletteMode = palette.id) } },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                )
                            }
                        }
                        Text(
                            text = "「跟随壁纸」需安卓 12 以上，配色会在 Material 3 与 MIUIX 下同步生效。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(OnboardingSectionGapModifier)
        Column(modifier = Modifier.onboardingStaggeredEnter(3)) {
            OnboardingSectionLabel("文字与对话样式")
            SuixingCard {
                Column(
                    modifier = OnboardingFillWidthModifier,
                    verticalArrangement = PreviewCardSpacing14,
                ) {
                    AppearanceSegmentedRow(
                        title = "字体",
                        hint = "「JAgent 字体」使用衬线正文字体，「系统字体」使用系统无衬线体。",
                        options = FontPresetOptions,
                        selectedIndex = if (settings.fontPreset == FONT_PRESET_SYSTEM) 0 else 1,
                        onSelect = { index ->
                            val nextPreset = if (index == 0) FONT_PRESET_SYSTEM else com.suixing.agent.data.FONT_PRESET_JAGENT
                            onUpdate { it.copy(fontPreset = nextPreset) }
                        },
                    )
                    SuixingHorizontalDivider()
                    AppearanceSegmentedRow(
                        title = "字号",
                        options = FontScaleOptions,
                        selectedIndex = settings.fontScale.coerceIn(0, 3),
                        onSelect = { index -> onUpdate { it.copy(fontScale = index) } },
                    )
                    SuixingHorizontalDivider()
                    AppearanceSegmentedRow(
                        title = "圆角",
                        options = CornerScaleOptions,
                        selectedIndex = settings.cornerScale.coerceIn(0, 2),
                        onSelect = { index -> onUpdate { it.copy(cornerScale = index) } },
                    )
                    SuixingHorizontalDivider()
                    AppearanceSegmentedRow(
                        title = "助手回复样式",
                        hint = "「卡片」有边框与底色，「扁平」像文章一样直接铺在页面上。",
                        options = AssistantStyleOptions,
                        selectedIndex = if (settings.assistantCard) 0 else 1,
                        onSelect = { index -> onUpdate { it.copy(assistantCard = index == 0) } },
                    )
                }
            }
        }

        Spacer(OnboardingCardGapModifier)
        Column(modifier = Modifier.onboardingStaggeredEnter(4)) {
            val resetAppearance = remember(onUpdate) {
                {
                    val defaults = AppSettings()
                    onUpdate {
                        it.copy(
                            uiTheme = defaults.uiTheme,
                            miuixGlass = defaults.miuixGlass,
                            themeMode = defaults.themeMode,
                            paletteMode = defaults.paletteMode,
                            fontPreset = defaults.fontPreset,
                            fontScale = defaults.fontScale,
                            cornerScale = defaults.cornerScale,
                            assistantCard = defaults.assistantCard,
                        )
                    }
                }
            }
            SuixingOutlinedButton(
                onClick = resetAppearance,
                modifier = ResetButtonModifier,
                shape = MaterialTheme.shapes.small,
            ) {
                Icon(
                    imageVector = suixingIcon(R.drawable.ic_rotate_cw),
                    contentDescription = null,
                    modifier = OnboardingButtonIconModifier,
                )
                Spacer(OnboardingRowGap6Modifier)
                Text("恢复默认外观", style = SettingsStyle.metadata)
            }
            Spacer(OnboardingSmallGapModifier)
            Text(
                text = "气泡宽度、打字机等更多外观项可在「设置 → 外观」调整。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(OnboardingHeaderGapModifier)
    }
}

@Composable
private fun AppearanceLivePreviewCard(
    settings: AppSettings,
    glassSupported: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = LocalDarkTheme.current
    val useMiuix = LocalUseMiuix.current
    val cornerScale = LocalMiuixCornerScale.current
    val useGlassPreview = useMiuix && glassSupported && settings.miuixGlass
    val previewShape = if (useMiuix) {
        val r = miuixScaledCorner(12.dp, cornerScale)
        remember(r) { RoundedCornerShape(r) }
    } else {
        MaterialTheme.shapes.medium
    }
    val bubbleShape = if (useMiuix) {
        val r = miuixScaledCorner(14.dp, cornerScale)
        remember(r) { RoundedCornerShape(r) }
    } else {
        MaterialTheme.shapes.medium
    }

    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val liveDotAlpha = if (shouldAnimateOnboardingTransition(lifecycleState)) {
        rememberInfiniteTransition(label = "preview-dot").animateFloat(
            initialValue = 0.38f,
            targetValue = 1f,
            animationSpec = PreviewDotSpec,
            label = "preview-dot-alpha",
        )
    } else {
        null
    }
    val liveDotAlphaState = rememberUpdatedState(liveDotAlpha)

    // Keep animated colors & padding as State objects read only in draw/layout phases:
    // theme/palette/style toggles morph at 120Hz without recomposing this preview card every frame.
    val canvasBg = animateColorAsState(scheme.background, SuixingMotion.ColorTween, label = "preview-canvas")
    val chromeBg = animateColorAsState(
        targetValue = when {
            useGlassPreview -> scheme.surfaceContainerHigh.copy(alpha = 0.72f)
            useMiuix -> scheme.surfaceContainerLow
            else -> scheme.surfaceContainerLowest
        },
        animationSpec = SuixingMotion.ColorTween,
        label = "preview-chrome-bg",
    )
    val chromeHighlight = animateColorAsState(
        targetValue = when {
            useGlassPreview -> Color.White.copy(alpha = if (dark) 0.14f else 0.65f)
            else -> scheme.outlineVariant.copy(alpha = 0.65f)
        },
        animationSpec = SuixingMotion.ColorTween,
        label = "preview-chrome-line",
    )
    val userBubbleBg = animateColorAsState(
        LocalUserBubbleColor.current ?: scheme.primaryContainer,
        SuixingMotion.ColorTween,
        label = "preview-user-bubble",
    )
    val userBubbleFg = if (LocalUserBubbleColor.current != null) scheme.onSurface else scheme.onPrimaryContainer

    val assistantBg = animateColorAsState(
        if (settings.assistantCard) scheme.surfaceContainer else Color.Transparent,
        SuixingMotion.ColorTween,
        label = "preview-assistant-bg",
    )
    val assistantBorder = animateColorAsState(
        if (settings.assistantCard && !useMiuix) scheme.outlineVariant else Color.Transparent,
        SuixingMotion.ColorTween,
        label = "preview-assistant-border",
    )
    val assistantPadH = animateDpAsState(
        if (settings.assistantCard) 12.dp else 2.dp,
        PreviewPadTween,
        label = "preview-assistant-pad-h",
    )
    val assistantPadV = animateDpAsState(
        if (settings.assistantCard) 10.dp else 2.dp,
        PreviewPadTween,
        label = "preview-assistant-pad-v",
    )
    val summary = remember(settings, glassSupported) { formatAppearanceSummary(settings, glassSupported) }

    SuixingCard(modifier = modifier, contentPadding = PreviewCardPadding) {
        Column(verticalArrangement = PreviewCardSpacing10) {
            Row(
                modifier = OnboardingFillWidthModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = PreviewBubbleGapSpacing,
                ) {
                    val dotColor = scheme.primary
                    Spacer(
                        PreviewLiveDotModifier.drawBehind {
                            drawCircle(color = dotColor.copy(alpha = liveDotAlphaState.value?.value ?: 1f))
                        },
                    )
                    Text(
                        text = "实时预览",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                    )
                }
                AnimatedContent(
                    targetState = summary,
                    transitionSpec = { PreviewSummaryTransition },
                    label = "preview-summary",
                ) { text ->
                    OnboardingBadge(text = text)
                }
            }

            val previewOutline = remember(scheme.outlineVariant) { BorderStroke(1.dp, scheme.outlineVariant) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(previewShape)
                    .drawBehind { drawRect(color = canvasBg.value) }
                    .border(previewOutline, previewShape),
            ) {
                // 微缩应用顶栏：切换 M3 / MIUIX / 玻璃效果时，顶部胶囊条材质与高光实时形变
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawWithCache {
                            val strokePx = 0.5.dp.toPx()
                            val half = strokePx * 0.5f
                            val strokeStyle = Stroke(width = strokePx)
                            val strokeSize = Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            )
                            onDrawBehind {
                                drawRect(color = chromeBg.value)
                                drawRect(
                                    color = chromeHighlight.value,
                                    topLeft = Offset(half, half),
                                    size = strokeSize,
                                    style = strokeStyle,
                                )
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "JAgent",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (useMiuix) FontWeight.SemiBold else FontWeight.Medium,
                        color = scheme.onSurface,
                    )
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(scheme.primary.copy(alpha = if (useGlassPreview) 0.18f else 0.12f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = when {
                                useGlassPreview -> "Glass"
                                useMiuix -> "HyperOS"
                                else -> "M3"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.primary,
                        )
                    }
                }
                Column(
                    modifier = PreviewBodyPaddingModifier,
                    verticalArrangement = PreviewCardSpacing10,
                ) {
                    Row(
                        modifier = OnboardingFillWidthModifier,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(bubbleShape)
                                .drawBehind { drawRect(color = userBubbleBg.value) }
                                .then(PreviewBubblePaddingModifier),
                        ) {
                            Text(
                                text = "把今天的界面调得更顺眼一点",
                                style = MaterialTheme.typography.bodyMedium,
                                color = userBubbleFg,
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SuixingMark(size = 18.dp)
                            Text(
                                text = "JAgent",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(bubbleShape)
                                .drawWithCache {
                                    val cornerPx = bubbleShape.topStart.toPx(size, this)
                                    val strokePx = 1.dp.toPx()
                                    val half = strokePx * 0.5f
                                    val strokeRadius = CornerRadius(
                                        (cornerPx - half).coerceAtLeast(0f),
                                        (cornerPx - half).coerceAtLeast(0f),
                                    )
                                    val strokeSize = Size(
                                        (size.width - strokePx).coerceAtLeast(0f),
                                        (size.height - strokePx).coerceAtLeast(0f),
                                    )
                                    val strokeStyle = Stroke(width = strokePx)
                                    onDrawBehind {
                                        val fill = assistantBg.value
                                        if (fill.alpha > 0f) drawRect(color = fill)
                                        val border = assistantBorder.value
                                        if (border.alpha > 0f) {
                                            drawRoundRect(
                                                color = border,
                                                topLeft = Offset(half, half),
                                                size = strokeSize,
                                                cornerRadius = strokeRadius,
                                                style = strokeStyle,
                                            )
                                        }
                                    }
                                }
                                .animatedPadding(horizontal = assistantPadH, vertical = assistantPadV),
                        ) {
                            Text(
                                text = "已实时同步当前配色、字体与圆角风格。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (settings.assistantCard) scheme.onSurface else scheme.onBackground,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeStyleTile(
    title: String,
    caption: String,
    isMiuixStyle: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val cornerScale = LocalMiuixCornerScale.current
    val shape = if (useMiuix) {
        val r = miuixScaledCorner(12.dp, cornerScale)
        remember(r) { RoundedCornerShape(r) }
    } else {
        MaterialTheme.shapes.medium
    }

    val interactionSource = remember { MutableInteractionSource() }
    val container = animateColorAsState(
        if (selected) scheme.surfaceContainerHigh else scheme.surfaceContainerLow,
        SuixingMotion.ColorTween,
        label = "theme-tile-bg",
    )
    val borderColor = animateColorAsState(
        if (selected) scheme.primary else scheme.outlineVariant,
        SuixingMotion.ColorTween,
        label = "theme-tile-border",
    )
    val borderWidthDp = animateFloatAsState(
        if (selected) 2f else 1f,
        TileBorderWidthTween,
        label = "theme-tile-width",
    )

    Surface(
        onClick = onClick,
        modifier = modifier
            .suixingPressScale(interactionSource, pressedScale = 0.96f)
            .semantics { this.selected = selected },
        shape = shape,
        color = Color.Transparent,
        contentColor = scheme.onSurface,
        interactionSource = interactionSource,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val cornerPx = shape.topStart.toPx(size, this)
                    val fillRadius = CornerRadius(cornerPx, cornerPx)
                    val stroke1Px = 1.dp.toPx()
                    val stroke2Px = 2.dp.toPx()
                    val stroke1 = Stroke(width = stroke1Px)
                    val stroke2 = Stroke(width = stroke2Px)
                    onDrawBehind {
                        drawRoundRect(color = container.value, cornerRadius = fillRadius)
                        val widthVal = borderWidthDp.value
                        val strokePx = widthVal.dp.toPx()
                        val half = strokePx * 0.5f
                        val r = (cornerPx - half).coerceAtLeast(0f)
                        val style = when (widthVal) {
                            1f -> stroke1
                            2f -> stroke2
                            else -> Stroke(width = strokePx)
                        }
                        drawRoundRect(
                            color = borderColor.value,
                            topLeft = Offset(half, half),
                            size = Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            ),
                            cornerRadius = CornerRadius(r, r),
                            style = style,
                        )
                    }
                }
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 区分两种风格的微缩线框：M3 为胶囊顶栏+悬浮圆钮，MIUIX 为大标题分组+开关胶囊。
            val barColor = animateColorAsState(
                targetValue = if (selected) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.45f),
                animationSpec = SuixingMotion.ColorTween,
                label = "theme-wireframe-bar",
            )
            val cardColor = scheme.surfaceContainerHighest
            val surfaceBg = scheme.background
            val accentPillColor = scheme.primaryContainer
            Box(
                modifier = WireframeBoxModifier
                    .background(surfaceBg)
                    .drawWithCache {
                        val cr4 = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                        val cr6 = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                        val cr3 = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                        val cr5 = CornerRadius(5.dp.toPx(), 5.dp.toPx())
                        val x7 = 7.dp.toPx()
                        val y6 = 6.dp.toPx()
                        val h6 = 6.dp.toPx()
                        val y16 = 16.dp.toPx()
                        val miuixTopSize = Size(size.width * 0.34f, h6)
                        val miuixCardSize = Size(size.width - 14.dp.toPx(), 15.dp.toPx())
                        val miuixSwitchPos = Offset(size.width - 22.dp.toPx(), 20.5.dp.toPx())
                        val miuixSwitchSize = Size(11.dp.toPx(), h6)
                        val m3TopSize = Size(size.width * 0.56f, h6)
                        val m3CardSize = Size(size.width * 0.62f, 14.dp.toPx())
                        val m3PillPos = Offset(size.width - 21.dp.toPx(), 19.dp.toPx())
                        val m3PillSize = Size(14.dp.toPx(), 11.dp.toPx())
                        onDrawBehind {
                            val activeBarColor = barColor.value
                            if (isMiuixStyle) {
                                drawRoundRect(color = activeBarColor, topLeft = Offset(x7, y6), size = miuixTopSize, cornerRadius = cr4)
                                drawRoundRect(color = cardColor, topLeft = Offset(x7, y16), size = miuixCardSize, cornerRadius = cr6)
                                drawRoundRect(color = activeBarColor, topLeft = miuixSwitchPos, size = miuixSwitchSize, cornerRadius = cr3)
                            } else {
                                drawRoundRect(color = cardColor, topLeft = Offset(x7, y6), size = m3TopSize, cornerRadius = cr4)
                                drawRoundRect(color = cardColor, topLeft = Offset(x7, y16), size = m3CardSize, cornerRadius = cr4)
                                drawRoundRect(color = accentPillColor, topLeft = m3PillPos, size = m3PillSize, cornerRadius = cr5)
                            }
                        }
                    },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = caption,
                        style = SettingsStyle.description,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OnboardingSelectionCheck(
                    selected = selected,
                    selectedColor = scheme.primary,
                    unselectedColor = scheme.outline,
                )
            }
        }
    }
}

@Composable
private fun PaletteSwatchCard(
    palette: AppearancePalette,
    dark: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeScheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val cornerScale = LocalMiuixCornerScale.current
    val shape = if (useMiuix) {
        val r = miuixScaledCorner(12.dp, cornerScale)
        remember(r) { RoundedCornerShape(r) }
    } else {
        MaterialTheme.shapes.small
    }
    val previewScheme = remember(palette, dark) { palette.scheme(dark) }
    val primarySwatch: Color
    val surfaceSwatch: Color
    val accentSwatch: Color
    if (palette == AppearancePalette.WALLPAPER && selected) {
        primarySwatch = activeScheme.primary
        surfaceSwatch = activeScheme.background
        accentSwatch = activeScheme.primaryContainer
    } else {
        primarySwatch = previewScheme.primary
        surfaceSwatch = previewScheme.background
        accentSwatch = previewScheme.primaryContainer
    }

    val interactionSource = remember { MutableInteractionSource() }
    val container = animateColorAsState(
        if (selected) activeScheme.surfaceContainerHigh else activeScheme.surfaceContainerLow,
        SuixingMotion.ColorTween,
        label = "palette-bg",
    )
    val borderColor = animateColorAsState(
        if (selected) activeScheme.primary else activeScheme.outlineVariant,
        SuixingMotion.ColorTween,
        label = "palette-border",
    )
    val borderWidthDp = animateFloatAsState(
        if (selected) 2f else 1f,
        TileBorderWidthTween,
        label = "palette-width",
    )
    val swatchPop = animateFloatAsState(
        targetValue = if (selected) 1.08f else 1f,
        animationSpec = SuixingMotion.ToggleSpring,
        label = "palette-pop",
    )

    Surface(
        onClick = onClick,
        modifier = modifier
            .suixingPressScale(interactionSource, pressedScale = 0.95f)
            .semantics { this.selected = selected },
        shape = shape,
        color = Color.Transparent,
        contentColor = activeScheme.onSurface,
        interactionSource = interactionSource,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val cornerPx = shape.topStart.toPx(size, this)
                    val fillRadius = CornerRadius(cornerPx, cornerPx)
                    val stroke1 = Stroke(width = 1.dp.toPx())
                    val stroke2 = Stroke(width = 2.dp.toPx())
                    onDrawBehind {
                        drawRoundRect(color = container.value, cornerRadius = fillRadius)
                        val widthVal = borderWidthDp.value
                        val strokePx = widthVal.dp.toPx()
                        val half = strokePx * 0.5f
                        val r = (cornerPx - half).coerceAtLeast(0f)
                        val style = when (widthVal) {
                            1f -> stroke1
                            2f -> stroke2
                            else -> Stroke(width = strokePx)
                        }
                        drawRoundRect(
                            color = borderColor.value,
                            topLeft = Offset(half, half),
                            size = Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            ),
                            cornerRadius = CornerRadius(r, r),
                            style = style,
                        )
                    }
                }
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.graphicsLayer {
                    val s = swatchPop.value
                    scaleX = s
                    scaleY = s
                },
                horizontalArrangement = Arrangement.spacedBy((-6).dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = PaletteSwatchDotModifier
                        .background(primarySwatch)
                        .border(1.dp, activeScheme.outlineVariant, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = selected,
                        enter = PaletteCheckEnter,
                        exit = PaletteCheckExit,
                    ) {
                        Icon(
                            imageVector = suixingIcon(R.drawable.ic_check),
                            contentDescription = null,
                            tint = if (palette == AppearancePalette.WALLPAPER && selected) {
                                activeScheme.onPrimary
                            } else {
                                previewScheme.onPrimary
                            },
                            modifier = PaletteCheckIconModifier,
                        )
                    }
                }
                Box(
                    PaletteSwatchDotModifier
                        .background(accentSwatch)
                        .border(1.dp, activeScheme.outlineVariant, CircleShape),
                )
                Box(
                    PaletteSwatchDotModifier
                        .background(surfaceSwatch)
                        .border(1.dp, activeScheme.outlineVariant, CircleShape),
                )
            }
            Text(
                text = palette.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) activeScheme.primary else activeScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AppearanceSegmentedRow(
    title: String,
    hint: String? = null,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = title, style = SettingsStyle.rowTitle)
        if (hint != null) {
            Text(
                text = hint,
                style = SettingsStyle.description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SegmentedPill(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
        )
    }
}

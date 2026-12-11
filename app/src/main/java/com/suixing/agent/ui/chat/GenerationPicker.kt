package com.suixing.agent.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.suixing.agent.ui.components.SuixingButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.suixing.agent.ui.components.SuixingRadioButton
import com.suixing.agent.ui.components.PopupCardPadding
import com.suixing.agent.ui.components.suixingPressScale
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.R
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.choiceFor
import com.suixing.agent.data.groupModels
import com.suixing.agent.data.modelOffers
import com.suixing.agent.ui.components.LocalGlassPopupContentMaxHeight
import com.suixing.agent.ui.components.LevelSlider
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.ProviderIdentityBadge
import com.suixing.agent.ui.components.menuRippleClickable
import com.suixing.agent.ui.components.REASONING_LEVELS
import com.suixing.agent.ui.theme.LocalMiuixGlass
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem

/**
 * The thinking level a run in this conversation would actually send.
 *
 * One chain, read by both the caption and the sheet so they cannot disagree with the wire:
 * the conversation's own pick first, then the endpoint's own declaration (only meaningful
 * while that endpoint owns its sampling), then the app-wide default. The view model's
 * `chooseReasoning` writes to the first link and nothing else.
 */
internal fun reasoningWire(
    settings: AppSettings,
    provider: ProviderConfig?,
    conversationLevel: String?,
): String = conversationLevel
    ?: provider?.takeIf { it.ownSampling }?.reasoningEffort
    ?: settings.reasoningEffort

@Stable
private class FoldedProvidersState(
    val map: SnapshotStateMap<String, Boolean> = mutableStateMapOf(),
)

private val ReasoningBadgeShape = RoundedCornerShape(4.dp)
private val EmptyModelsButtonShape = RoundedCornerShape(12.dp)
private val ReasoningBadgePaddingModifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
private val SelectorChevronModifier = Modifier.size(16.dp)
private val FullWidthModifier = Modifier.fillMaxWidth()
private val ZeroPaddingValues = PaddingValues(0.dp)
private val GenerationGlassAnchor = com.suixing.agent.ui.components.GlassPopupAnchorMode.TriggerLeft(32.dp)
private val PickerPageSlideInSpec = tween<IntOffset>(200, easing = FastOutSlowInEasing)
private val PickerPageFadeInSpec = tween<Float>(150, delayMillis = 25)
private val PickerPageSlideOutSpec = tween<IntOffset>(150, easing = FastOutSlowInEasing)
private val PickerPageFadeOutSpec = tween<Float>(90)
private val PickerPageSizeSpec = tween<IntSize>(200, easing = FastOutSlowInEasing)
private val PickerSizeTransform = SizeTransform(clip = true) { _, _ -> PickerPageSizeSpec }
private val PickerSlideLeftTransform = ContentTransform(
    targetContentEnter = slideInHorizontally(PickerPageSlideInSpec) { it / 7 } + fadeIn(PickerPageFadeInSpec),
    initialContentExit = slideOutHorizontally(PickerPageSlideOutSpec) { -it / 7 } + fadeOut(PickerPageFadeOutSpec),
    sizeTransform = PickerSizeTransform,
)
private val PickerSlideRightTransform = ContentTransform(
    targetContentEnter = slideInHorizontally(PickerPageSlideInSpec) { -it / 7 } + fadeIn(PickerPageFadeInSpec),
    initialContentExit = slideOutHorizontally(PickerPageSlideOutSpec) { it / 7 } + fadeOut(PickerPageFadeOutSpec),
    sizeTransform = PickerSizeTransform,
)
private val ProviderChevronSpec = tween<Float>(durationMillis = 200, easing = FastOutSlowInEasing)
private val PickerItemPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val PickerItemFadeInSpec = tween<Float>(180)
private val PickerItemFadeOutSpec = tween<Float>(120)
private val PickerListSizeSpec = spring<IntSize>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 560f,
    visibilityThreshold = IntSize.VisibilityThreshold,
)
private val PickerListModifier = FullWidthModifier
    .preferredFrameRate(FrameRateCategory.High)
    .animateContentSize(animationSpec = PickerListSizeSpec)
private val SummaryColumnModifier = FullWidthModifier.padding(PopupCardPadding)
private val SummaryChevronGapModifier = Modifier.width(6.dp)
private val SummaryChevronIconModifier = Modifier.size(18.dp)
private val SummarySectionGapModifier = Modifier.height(12.dp)
private val SummaryLevelBadgePaddingModifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
private val SummarySliderGapModifier = Modifier.height(4.dp)
private val BackArrowIconModifier = Modifier.size(18.dp)
private val BackArrowGapModifier = Modifier.width(8.dp)
private val EmptyModelsGapModifier = Modifier.height(8.dp)
private val ProviderBadgeGapModifier = Modifier.width(10.dp)
private val ProviderChevronBaseModifier = Modifier.padding(start = 8.dp).size(16.dp)
private val ModelRadioGapModifier = Modifier.width(8.dp)
private val ModelContentType: (String) -> Any = { "model" }

/** A flat text dropdown: label plus a caret, no container of its own. */
@Composable
internal fun UnifiedSelector(
    settings: AppSettings,
    conversationProviderId: String?,
    conversationModel: String?,
    /** The conversation's own thinking level, if it ever picked one. */
    conversationReasoningEffort: String?,
    onClick: () -> Unit,
) {
    val (model, level) = remember(
        IdentityKey(settings),
        conversationProviderId,
        conversationModel,
        conversationReasoningEffort,
    ) {
        val choice = settings.choiceFor(conversationProviderId, conversationModel)
        val provider = settings.providers.firstOrNull { it.id == choice.providerId }
            ?: settings.providers.firstOrNull {
                it.baseUrl.trimEnd('/') == choice.baseUrl.trimEnd('/')
            }
        val wire = reasoningWire(settings, provider, conversationReasoningEffort)
        val resolvedLevel = REASONING_LEVELS.firstOrNull { it.first == wire }?.second ?: "默认"
        val resolvedModel = provider?.displayModel(choice.model)
            ?.takeIf { it != choice.model }
            ?: choice.model.substringAfter('/').ifBlank { "选模型" }
        resolvedModel to resolvedLevel
    }
    val interaction = remember { MutableInteractionSource() }
    val selectorIndication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        LocalIndication.current
    } else {
        remember { ripple() }
    }
    Row(
        modifier = Modifier
            // No cap on the row: the composer's own Spacer(weight) absorbs whatever is
            // left, and capping the row was what squeezed the name down to a single
            // ellipsis while 200dp of the row sat empty. The name carries its own cap
            // instead, and the badge and the caret take the width they need.
            .suixingPressScale(interaction, pressedScale = 0.96f)
            .clip(MaterialTheme.shapes.small)
            .clickable(
                interactionSource = interaction,
                indication = selectorIndication,
                onClick = onClick,
            )
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = model,
            // labelMedium as it comes: it is 13sp already, and writing the same number again
            // as a literal also pinned the size against 「外观 → 字号」, which scales the ramp.
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // Weighted, so it is measured last and gets whatever the badge and the caret leave
            // — they are fixed short things and must never be the ones to give way. `fill =
            // false` keeps a short name from stretching its own tap target across the row.
            // Wide enough for a real model id (Qwen3.8-Flash), narrow enough that the badge,
            // the ring, the mic and the send button still fit one row.
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(max = 160.dp),
        )
        Surface(shape = ReasoningBadgeShape, color = MaterialTheme.colorScheme.primaryContainer) {
            Text(
                text = level,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                // Never ellipsized: the level is a fixed short word, and a "xh…" badge is
                // both unreadable and pointless — the name beside it is what gets cut.
                maxLines = 1,
                modifier = ReasoningBadgePaddingModifier,
            )
        }
        Icon(
            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = SelectorChevronModifier,
        )
    }
}

@Composable
internal fun GenerationSheet(
    settings: AppSettings,
    /** This conversation's own pick, or null while it follows the persona and defaults. */
    conversationProviderId: String?,
    conversationModel: String?,
    /** The conversation's own thinking level, if it ever picked one. */
    conversationReasoningEffort: String?,
    /** Writes a level onto this conversation alone; see the view model's chooseReasoning. */
    onChooseReasoning: (String) -> Unit,
    /** Whether the card is open. It animates in and out on this, so it stays composed. */
    visible: Boolean,
    /** Composer supplies one shared outside-tap window for its three cards. */
    scrim: Boolean = true,
    onPickModel: (ProviderConfig, String) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val windowWidth = LocalConfiguration.current.screenWidthDp.dp
    val lastPage = remember { arrayOfNulls<MutableState<Boolean>>(1) }
    // The outgoing popup retains its page. Every new opening starts with the summary.
    val page = if (visible) {
        val openedPage = remember { mutableStateOf(false) }
        SideEffect { lastPage[0] = openedPage }
        openedPage
    } else lastPage[0]
    val picking = page?.value == true
    val popupWidth = popupCap(300.dp, windowWidth)
    // Folded state lives outside MenuCard so collapsing an endpoint survives closing the sheet.
    val folded = remember { FoldedProvidersState() }
    // provider 提到组合外 remember（几何只依赖 density）。
    val modelCardProvider = remember(density) {
        val gap = with(density) { 8.dp.roundToPx() }
        val edge = with(density) { POPUP_EDGE_AIR.roundToPx() }
        val nudgeLeft = with(density) { 32.dp.roundToPx() }
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val maxLeft = (windowSize.width - edge - popupContentSize.width).coerceAtLeast(edge)
                val x = (anchorBounds.left - nudgeLeft).coerceIn(edge, maxLeft)
                val y = (anchorBounds.top - popupContentSize.height - gap).coerceAtLeast(edge)
                return IntOffset(x, y)
            }
        }
    }
    val popupModifier = remember(popupWidth) {
        Modifier.width(popupWidth).preferredFrameRate(FrameRateCategory.High)
    }
    val onPickingChange = remember(page) { { next: Boolean -> page?.value = next } }

    MenuCard(
        scrim = scrim,
        // Anchored to the composer's own top edge, not a sheet from the screen's bottom:
        // the picker is a control of the row that opened it. Start-aligned plus [nudge] is
        // how the card ends up centred on the model button.
        visible = visible,
        onDismiss = onDismiss,
        // **显式定位**（不用 alignment）：锚点就是模型按钮自己的框（见 [TurnScrubber] 的挂点），
        // 于是卡片底边 = 按钮上沿 −8dp（长在按钮上方，不盖住它）、右缘 = 按钮右缘。
        // 全程只用 Popup 给的 anchorBounds 与卡片实际尺寸，不依赖任何测量状态 ⇒ 不会跳位。
        alignment = Alignment.BottomEnd,
        offset = IntOffset.Zero,
        // **provider 必须 remember**（优化清单 chat-P1；同文件 `:1117` 的圆环菜单是正确写法）：
        // 原来每次重组都在组合体里 new 一个匿名对象 ⇒ 卡片参数恒变，开着时每帧重跑定位。
        popupPositionProvider = modelCardProvider,
        // Focus-less: opening this card must not take the keyboard off the field, or the
        // composer falls by the keyboard's height under a card anchored to where it used to
        // be. See [MenuCard]'s focusable and the scrim in [Composer].
        focusable = false,
        modifier = popupModifier,
        contentPadding = ZeroPaddingValues,
        compactMotion = true,
        glassMinWidth = popupWidth,
        glassMaxWidth = popupWidth,
        glassMaxHeight = 380.dp,
        glassPreferAbove = true,
        glassAnchorMode = GenerationGlassAnchor,
        glassRemeasureKey = picking,
    ) {
        key(page) {
            GenerationSheetContent(
                settings = settings,
                conversationProviderId = conversationProviderId,
                conversationModel = conversationModel,
                conversationReasoningEffort = conversationReasoningEffort,
                picking = picking,
                visible = visible,
                onPickingChange = onPickingChange,
                folded = folded,
                onChooseReasoning = onChooseReasoning,
                onPickModel = onPickModel,
                onOpenSettings = onOpenSettings,
            )
        }
    }
}

@Composable
private fun GenerationSheetContent(
    settings: AppSettings,
    conversationProviderId: String?,
    conversationModel: String?,
    conversationReasoningEffort: String?,
    picking: Boolean,
    visible: Boolean,
    onPickingChange: (Boolean) -> Unit,
    folded: FoldedProvidersState,
    onChooseReasoning: (String) -> Unit,
    onPickModel: (ProviderConfig, String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val (choice, provider) = remember(
        IdentityKey(settings),
        conversationProviderId,
        conversationModel,
    ) {
        val resolvedChoice = settings.choiceFor(conversationProviderId, conversationModel)
        val resolvedProvider = settings.providers.firstOrNull { it.id == resolvedChoice.providerId }
            ?: settings.providers.firstOrNull {
                it.baseUrl.trimEnd('/') == resolvedChoice.baseUrl.trimEnd('/')
            }
            ?: settings.providers.firstOrNull { it.enabled.isNotEmpty() }
        resolvedChoice to resolvedProvider
    }
    val onBackToSummary = remember(onPickingChange) { { onPickingChange(false) } }
    val onOpenModels = remember(onPickingChange) { { onPickingChange(true) } }
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    AnimatedContent(
        targetState = picking,
        contentAlignment = Alignment.BottomStart,
        transitionSpec = {
            if (targetState == ltr) PickerSlideLeftTransform else PickerSlideRightTransform
        },
        label = "generationPickerPage",
    ) { showModels ->
        val interactive = visible && showModels == picking
        if (showModels) {
            GenerationModelPage(
                settings = settings,
                selectedProviderId = choice.providerId,
                selectedModel = choice.model,
                folded = folded,
                interactive = interactive,
                onBack = onBackToSummary,
                onPickModel = onPickModel,
                onOpenSettings = onOpenSettings,
            )
        } else {
            val wire = reasoningWire(settings, provider, conversationReasoningEffort)
            val levelIndex = REASONING_LEVELS.indexOfFirst { it.first == wire }.coerceAtLeast(0)
            val modelLabel = provider?.displayModel(choice.model)
                ?.takeIf { it != choice.model }
                ?: choice.model.substringAfter('/').ifBlank { "选模型" }
            GenerationSummaryPage(
                modelLabel = modelLabel,
                levelIndex = levelIndex,
                interactive = interactive,
                onOpenModels = onOpenModels,
                onChooseReasoning = onChooseReasoning,
            )
        }
    }
}

@Composable
private fun GenerationSummaryPage(
    modelLabel: String,
    levelIndex: Int,
    interactive: Boolean,
    onOpenModels: () -> Unit,
    onChooseReasoning: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val onLevelChange = remember(interactive, onChooseReasoning) {
        { index: Int -> if (interactive) onChooseReasoning(REASONING_LEVELS[index].first) }
    }
    Column(SummaryColumnModifier) {
        Row(
            modifier = FullWidthModifier
                .menuRippleClickable(enabled = interactive, onClick = onOpenModels)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val labelWeightModifier = remember(this) { Modifier.weight(1f) }
            Text(
                text = modelLabel,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = labelWeightModifier,
            )
            Spacer(SummaryChevronGapModifier)
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_right),
                contentDescription = "选择模型",
                tint = scheme.onSurfaceVariant,
                modifier = SummaryChevronIconModifier,
            )
        }
        Spacer(SummarySectionGapModifier)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val titleWeightModifier = remember(this) { Modifier.weight(1f) }
            Text(
                text = "思考强度",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
                modifier = titleWeightModifier,
            )
            Surface(shape = CircleShape, color = scheme.primaryContainer) {
                Text(
                    text = REASONING_LEVELS[levelIndex].second,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onPrimaryContainer,
                    modifier = SummaryLevelBadgePaddingModifier,
                )
            }
        }
        Spacer(SummarySliderGapModifier)
        LevelSlider(levelIndex = levelIndex, levels = REASONING_LEVELS.size, onChange = onLevelChange)
    }
}

@Composable
private fun GenerationModelPage(
    settings: AppSettings,
    selectedProviderId: String?,
    selectedModel: String,
    folded: FoldedProvidersState,
    interactive: Boolean,
    onBack: () -> Unit,
    onPickModel: (ProviderConfig, String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val providers = settings.providers
    val foldedMap = folded.map
    val useGlass = LocalMiuixGlass.current
    val scheme = MaterialTheme.colorScheme
    val initiallyOpenProviderId = remember { selectedProviderId }
    val offers = remember(IdentityKey(providers)) { modelOffers(providers) }
    val viewport = if (offers.isEmpty()) {
        Modifier
    } else {
        val maxHeight = minOf(376.dp, LocalGlassPopupContentMaxHeight.current)
        remember(maxHeight) { GenerationModelPageViewport(maxHeight) }
    }
    val insets = if (useGlass) GlassPopupDefaults.ItemPaddingHorizontal else 18.dp
    val pageModifier = remember(viewport) { FullWidthModifier.then(viewport).padding(vertical = 6.dp) }
    val backRowPaddingModifier = remember(insets) { Modifier.heightIn(min = 44.dp).padding(horizontal = insets) }
    val emptyPaddingModifier = remember(insets) { Modifier.padding(horizontal = insets, vertical = 8.dp) }
    Column(pageModifier) {
        Row(
            modifier = FullWidthModifier
                .menuRippleClickable(enabled = interactive, onClick = onBack)
                .then(backRowPaddingModifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_arrow_left),
                contentDescription = "返回生成设置",
                tint = scheme.onSurfaceVariant,
                modifier = BackArrowIconModifier,
            )
            Spacer(BackArrowGapModifier)
            Text(text = "选择模型", style = MaterialTheme.typography.titleMedium)
        }
        if (offers.isEmpty()) {
            Column(emptyPaddingModifier) {
                Text(
                    text = "还没有启用任何模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(EmptyModelsGapModifier)
                SuixingButton(
                    onClick = onOpenSettings,
                    enabled = interactive,
                    shape = EmptyModelsButtonShape,
                ) {
                    Text("去设置里拉取")
                }
            }
        } else {
            val haptic = LocalHapticFeedback.current
            val groupedOffers = remember(offers) { mutableMapOf<String, List<Pair<String, List<String>>>>() }
            LazyColumn(
                modifier = PickerListModifier,
                cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
            ) {
                for (i in offers.indices) {
                    val (owner, modelIds) = offers[i]
                    val open = !(foldedMap[owner.id] ?: (owner.id != initiallyOpenProviderId))
                    item(key = "provider:${owner.id}", contentType = "provider") {
                        val headerAnimModifier = remember(this) {
                            Modifier.animateItem(
                                fadeInSpec = null,
                                placementSpec = PickerItemPlacementSpec,
                                fadeOutSpec = null,
                            )
                        }
                        val onToggle = remember(foldedMap, owner.id, initiallyOpenProviderId, haptic) {
                            {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val wasFolded = foldedMap[owner.id] ?: (owner.id != initiallyOpenProviderId)
                                foldedMap[owner.id] = !wasFolded
                            }
                        }
                        GenerationProviderHeader(
                            owner = owner,
                            open = open,
                            interactive = interactive,
                            inset = insets,
                            onToggle = onToggle,
                            modifier = headerAnimModifier,
                        )
                    }
                    if (open) {
                        val groups = groupedOffers.getOrPut(owner.id) { groupModels(modelIds) }
                        for (g in groups.indices) {
                            val (group, ids) = groups[g]
                            if (groups.size > 1) {
                                item(key = "group:${owner.id}:$group", contentType = "group") {
                                    val groupAnimModifier = remember(this) {
                                        Modifier.animateItem(
                                            fadeInSpec = PickerItemFadeInSpec,
                                            placementSpec = PickerItemPlacementSpec,
                                            fadeOutSpec = PickerItemFadeOutSpec,
                                        )
                                    }
                                    GenerationGroupHeader(group, insets, groupAnimModifier)
                                }
                            }
                            items(ids, key = { "model:${owner.id}:$it" }, contentType = ModelContentType) { id ->
                                val itemAnimModifier = remember(this) {
                                    Modifier.animateItem(
                                        fadeInSpec = PickerItemFadeInSpec,
                                        placementSpec = PickerItemPlacementSpec,
                                        fadeOutSpec = PickerItemFadeOutSpec,
                                    )
                                }
                                val label = remember(owner, id) { owner.displayModel(id) }
                                val selected = owner.id == selectedProviderId && id == selectedModel
                                val onPick = remember(onPickModel, owner, id) { { onPickModel(owner, id) } }
                                if (useGlass) {
                                    Box(modifier = itemAnimModifier) {
                                        GlassPopupItem(
                                            text = label,
                                            selected = selected,
                                            enabled = interactive,
                                            onClick = onPick,
                                        )
                                    }
                                } else {
                                    GenerationModelRow(
                                        label = label,
                                        selected = selected,
                                        interactive = interactive,
                                        inset = insets,
                                        onPick = onPick,
                                        modifier = itemAnimModifier,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Cap the page before measuring its header and list, so only the list needs to scroll. */
private class GenerationModelPageViewport(private val maxHeight: Dp) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(
            constraints.copy(maxHeight = constraints.constrainHeight(maxHeight.roundToPx())),
        )
        return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = 0

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = 0

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        maxHeight.roundToPx()

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        maxHeight.roundToPx()
}

@Composable
private fun GenerationProviderHeader(
    owner: ProviderConfig,
    open: Boolean,
    interactive: Boolean,
    inset: Dp,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val titleStyle = remember(typography.bodyMedium) {
        typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
    }
    val chevronRotation = animateFloatAsState(
        targetValue = if (open) 180f else 0f,
        animationSpec = ProviderChevronSpec,
        label = "gen-provider-chevron",
    )
    val rowPaddingModifier = remember(inset) {
        Modifier.heightIn(min = 44.dp).padding(horizontal = inset, vertical = 6.dp)
    }
    val chevronModifier = remember(chevronRotation) {
        ProviderChevronBaseModifier.graphicsLayer { rotationZ = chevronRotation.value }
    }
    Row(
        modifier = modifier
            .then(FullWidthModifier)
            .menuRippleClickable(enabled = interactive, onClick = onToggle)
            .then(rowPaddingModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val labelWeightModifier = remember(this) { Modifier.weight(1f) }
        ProviderIdentityBadge(
            name = owner.shortLabel,
            baseUrl = owner.baseUrl,
            size = 24.dp,
            selected = open,
        )
        Spacer(ProviderBadgeGapModifier)
        Text(
            text = owner.shortLabel,
            style = titleStyle,
            color = scheme.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = labelWeightModifier,
        )
        Icon(
            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
            contentDescription = if (open) "折叠" else "展开",
            tint = scheme.onSurfaceVariant,
            modifier = chevronModifier,
        )
    }
}

@Composable
private fun GenerationGroupHeader(
    group: String,
    inset: Dp,
    modifier: Modifier = Modifier,
) {
    val paddingModifier = remember(modifier, inset) {
        modifier.padding(start = inset, end = inset, top = 6.dp, bottom = 2.dp)
    }
    Text(
        text = group,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = paddingModifier,
    )
}

@Composable
private fun GenerationModelRow(
    label: String,
    selected: Boolean,
    interactive: Boolean,
    inset: Dp,
    onPick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowPaddingModifier = remember(inset) {
        Modifier.heightIn(min = 44.dp).padding(vertical = 8.dp, horizontal = inset)
    }
    Row(
        modifier = modifier
            .then(FullWidthModifier)
            .menuRippleClickable(enabled = interactive, onClick = onPick)
            .then(rowPaddingModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SuixingRadioButton(selected = selected, onClick = null)
        Spacer(ModelRadioGapModifier)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * What the dictation card is doing.
 *
 * The card used to be a single `listening` flag, which is why a recognizer that refused the
 * app closed the card without a word: there was no state in which a failure could be shown.
 */
internal sealed interface VoicePhase {
    /** Between startListening and onReadyForSpeech: the recognizer is warming up. */
    object Preparing : VoicePhase

    object Listening : VoicePhase

    /** Speech ended; the recognizer is turning it into text, and the mic is closed. */
    object Thinking : VoicePhase

    /** It failed. [message] says why in plain words, [code] keeps the raw code for retry. */
    data class Failed(val message: String, val code: Int) : VoicePhase
}

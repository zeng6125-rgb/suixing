package com.suixing.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.ActionMenuStyle
import com.suixing.agent.ui.components.MenuRippleSurface
import com.suixing.agent.ui.components.MenuRippleCheckbox
import com.suixing.agent.ui.components.ProviderIdentityBadge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.PopupShadowMargin
import com.suixing.agent.data.groupModels
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_RESPONSES
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.SuixingDialog

/**
 * 贴锚点下方的下拉位置：水平与锚点左缘对齐（放不下就往左收），垂直优先放下方、放不下翻到上方。
 *
 * 坐标是**窗口坐标**（`PopupPositionProvider` 的约定）；`popupContentSize` 收到的是**卡片**
 * 尺寸 —— [MenuCard] 的 `ShadowPopupPositionProvider` 会先把 24dp 阴影余量减掉再传进来。
 */
private class AnchorBelowProvider(private val gapPx: Int) :
    androidx.compose.ui.window.PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect,
        windowSize: androidx.compose.ui.unit.IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        popupContentSize: androidx.compose.ui.unit.IntSize,
    ): androidx.compose.ui.unit.IntOffset {
        val width = popupContentSize.width
        val height = popupContentSize.height
        val x = anchorBounds.left.coerceIn(0, (windowSize.width - width).coerceAtLeast(0))
        val below = anchorBounds.bottom + gapPx
        val above = anchorBounds.top - gapPx - height
        val y = when {
            below + height <= windowSize.height -> below
            above >= 0 -> above
            else -> (windowSize.height - height).coerceAtLeast(0)
        }
        return androidx.compose.ui.unit.IntOffset(x, y)
    }
}

/**
 * 模型选择器保留与锚点等宽的MenuCard和原有动效，表面、描边及菜单行间距与ActionMenu统一。
 * 横向留白只在可点击行内部，选中底色与涟漪都可覆盖卡片全宽。
 */
@Composable
private fun ModelDropdownMenu(
    expanded: Boolean, onDismiss: () -> Unit, anchorWidth: Int,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val width = with(density) { anchorWidth.toDp() }
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        com.suixing.agent.ui.components.ActionMenu(
            expanded = expanded,
            onDismissRequest = onDismiss,
            anchorWidth = width.takeIf { anchorWidth > 0 },
        ) {
            content()
        }
        return
    }
    val gapPx = with(density) { 4.dp.roundToPx() }
    // provider 必须 remember：否则每次重组都是新实例 ⇒ MenuCard 的参数恒变，开着时每帧重跑定位。
    val provider = remember(gapPx) { AnchorBelowProvider(gapPx) }
    /**
     * 阴影余量按可用空间收。
     *
     * 这两个下拉的卡片宽度 = 锚点宽度（几乎满宽：屏幕 385dp − 页面两侧 16dp = 353dp），
     * 而 [MenuCard] 默认每边预留 24dp 阴影余量 ⇒ 窗口要 353 + 48 = **401dp**，屏幕只有
     * 385dp ⇒ Popup 按约束把卡片压到 337dp，**比按钮窄一圈**（用户：「宽度没有对应上下拉
     * 按钮宽度」）。这里把余量收到「屏幕宽 − 锚点宽」的一半，卡片因此能保持与按钮等宽。
     *
     * 上限仍是 24dp：屏幕够宽时（如平板）不缩。
     */
    val availableDp = LocalConfiguration.current.screenWidthDp.dp - width
    // 每边再让 1dp：窗口正好等于屏幕宽时，insets/取整都可能让它差一点放不下。
    val marginDp = (availableDp / 2 - 1.dp).coerceIn(0.dp, PopupShadowMargin)
    MenuCard(
        visible = expanded,
        onDismiss = onDismiss,
        alignment = Alignment.TopStart,
        offset = IntOffset.Zero,
        popupPositionProvider = provider,
        modifier = if (anchorWidth > 0) Modifier.width(width) else Modifier,
        shadowMargin = marginDp,
        // A shared popup surface and hairline separate the menu from the page in both themes.
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
        contentPadding = ActionMenuVerticalPadding,
        compactMotion = true,
    ) {
        // **滚动必须在卡片内容里、不能挂在 MenuCard 的 modifier 上**：那个 modifier 在
        // `popupCardSurface()`（画背景与阴影）**外层** ⇒ 滚动时背景和阴影会跟着内容一起挪。
        // 放在这里，卡片本体（圆角 + 阴影）固定，只有菜单项滚。
        Column(ModelDropdownScrollModifier.verticalScroll(rememberScrollState())) {
            content()
        }
    }
}


/**
 * 设置页那种「卡片式下拉按钮」：身份方块 + 主标题 + 副标题 + 箭头。
 *
 * **供应商与接口协议共用它**（用户：「模型页的接口协议的按钮也改成和供应商一样的样式」）。
 * 原来接口协议那枚走的是一个 `CompactOutlinedTextField` 锚点，画出来是个**输入框**，
 * 与上面那张供应商卡片完全不是一个东西；现在两者是同一套外观。
 */
private val SelectionArrowTween = tween<Float>(160)
private val ProtocolPickerOptions = listOf(
    PROTOCOL_OPENAI to "OpenAI 兼容",
    PROTOCOL_ANTHROPIC to "Anthropic",
    PROTOCOL_RESPONSES to "OpenAI Responses",
)

@Composable
private fun SelectionCardButton(
    /** 左边的身份方块。 */
    identity: @Composable () -> Unit,
    title: String,
    subtitle: String,
    expanded: Boolean,
    enabled: Boolean,
    /**
     * 无障碍描述。**不能叫 `contentDescription`** —— `semantics { }` 块里那个名字是语义属性
     * 本身，同名会变成「把 val 赋给 val」（编译器报 "val cannot be reassigned"）。
     */
    description: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val rotation = animateFloatAsState(if (expanded && enabled) 180f else 0f, SelectionArrowTween, label = "selectionArrow")
    val border = remember(expanded, enabled, colors.primary, colors.outlineVariant) {
        BorderStroke(1.dp, if (expanded && enabled) colors.primary else colors.outlineVariant.copy(alpha = 0.65f))
    }
    val useMiuix = LocalUseMiuix.current
    val miuixColors = if (useMiuix) MiuixTheme.colorScheme else null
    val miuixStyles = if (useMiuix) MiuixTheme.textStyles else null
    val secondary = miuixColors?.onSurfaceVariantSummary ?: colors.onSurfaceVariant
    val cardModifier = SelectorFillWidthModifier.graphicsLayer { alpha = if (enabled) 1f else 0.38f }.semantics {
        contentDescription = description
        stateDescription = if (expanded && enabled) "已展开" else "已收起"
        if (useMiuix && !enabled) disabled()
    }
    val cardContent: @Composable () -> Unit = {
        Row(
            SelectorButtonRowModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = SelectorButtonRowSpacing,
        ) {
            identity()
            Column(Modifier.weight(1f)) {
                Text(title, style = miuixStyles?.body1 ?: SettingsStyle.body, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(subtitle, style = miuixStyles?.footnote1 ?: SettingsStyle.badge, color = secondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(
                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
                null,
                SelectorChevronModifier.graphicsLayer { rotationZ = rotation.value },
                tint = secondary,
            )
        }
    }
    if (miuixColors != null) {
        MiuixSurfaceContainer(
            modifier = cardModifier,
            onClick = onClick.takeIf { enabled },
            color = miuixColors.surfaceContainer,
            border = border.takeIf { expanded && enabled },
            content = cardContent,
        )
    } else {
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = MaterialTheme.shapes.small,
            color = colors.surfaceContainerLow,
            border = border,
            modifier = cardModifier,
            content = cardContent,
        )
    }
}

@Composable
internal fun ProviderDropdown(
    providers: List<ProviderConfig>, selected: ProviderConfig?, enabled: Boolean,
    /** 展开状态由页面持有：BACK 必须先收起它，而不是直接退页面（见模型页的 BackHandler）。 */
    expanded: Boolean, onExpandedChange: (Boolean) -> Unit,
    onSelect: (ProviderConfig) -> Unit,
    onAdd: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val open = expanded
    val anchorWidthPx = remember { IntArray(1) }
    val colors = MaterialTheme.colorScheme
    val endpoint = remember(selected?.baseUrl) { providerEndpointLabel(selected?.baseUrl.orEmpty()) }
    val placeholder = if (onAdd != null) "添加供应商" else "选择供应商"
    Box(SelectorProviderTopModifier.onSizeChanged { anchorWidthPx[0] = it.width }) {
        val onOpenProviderDropdown = remember(providers.isEmpty(), onAdd, onExpandedChange) {
            { if (providers.isEmpty()) onAdd?.invoke() else onExpandedChange(true); Unit }
        }
        SelectionCardButton(
            identity = { ProviderIdentity(selected?.label.orEmpty(), selected?.baseUrl.orEmpty()) },
            title = selected?.label ?: placeholder,
            subtitle = when {
                selected != null -> endpoint
                onAdd != null -> "连接模型服务或自己的网关"
                else -> "从已启用模型的供应商中选择"
            },
            expanded = open,
            enabled = enabled && (providers.isNotEmpty() || onAdd != null),
            description = "供应商：${selected?.label ?: placeholder}",
            onClick = onOpenProviderDropdown,
        )
        ModelDropdownMenu(
            expanded = open && enabled, onDismiss = { onExpandedChange(false) }, anchorWidth = anchorWidthPx[0],
        ) {
            val headerPadding = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
                SelectorHeaderPaddingMiuix
            } else {
                SelectorHeaderPaddingMaterial
            }
            Row(SelectorFillWidthModifier.padding(headerPadding), verticalAlignment = Alignment.CenterVertically) {
                Text("切换供应商", style = SettingsStyle.metadata, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (onDelete != null) {
                    val onDeleteCurrent = remember(onExpandedChange, onDelete) {
                        { onExpandedChange(false); onDelete() }
                    }
                    SuixingIconButton(enabled = selected != null && providers.size > 1,
                        onClick = onDeleteCurrent) {
                        Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_trash), "删除当前供应商", SelectorSmallIconModifier,
                            tint = if (selected != null && providers.size > 1) colors.onSurfaceVariant else colors.onSurface.copy(alpha = 0.38f))
                    }
                }
            }
            providers.forEach { provider ->
                val chosen = selected?.id == provider.id
                val host = remember(provider.baseUrl) { providerEndpointLabel(provider.baseUrl) }
                val onSelectProvider = remember(provider, onExpandedChange, onSelect) {
                    { onExpandedChange(false); onSelect(provider) }
                }
                ActionMenuItem(
                    text = {
                        Column(verticalArrangement = SelectorSubtitleSpacing) {
                            Text(provider.label, style = SettingsStyle.body, fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(host, style = SettingsStyle.description, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    leadingIcon = { ProviderIdentity(provider.label, provider.baseUrl) },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = SelectorTrailingSpacing) {
                            Text("${provider.enabled.size} 模型", style = SettingsStyle.badge, color = colors.onSurfaceVariant)
                            Box(SelectorTrailingBoxModifier, contentAlignment = Alignment.Center) {
                                if (chosen) Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_check), "当前供应商", SelectorSmallIconModifier, tint = colors.primary)
                            }
                        }
                    },
                    onClick = onSelectProvider,
                    selected = chosen,
                )
            }
            if (onAdd != null) {
                val onAddProvider = remember(onExpandedChange, onAdd) {
                    { onExpandedChange(false); onAdd() }
                }
                ActionMenuItem(
                    text = { Text("添加供应商", style = SettingsStyle.controlLabel, color = colors.primary) },
                    leadingIcon = { Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_plus), null, SelectorPlusIconModifier, tint = colors.primary) },
                    onClick = onAddProvider,
                )
            }
        }
    }
}

/** Brand badge for known vendors/protocols, falling back to clean initials for custom or unbadged endpoints. */
@Composable
internal fun ProviderIdentity(name: String, baseUrl: String = "") {
    ProviderIdentityBadge(name = name, baseUrl = baseUrl, size = 30.dp)
}


/** 协议在身份方块里的名字：协议 id 本身不适合直接当名字（`PROTOCOL_OPENAI` 是空串）。 */
private fun protocolMarkName(protocol: String): String = when (protocol) {
    PROTOCOL_ANTHROPIC -> "anthropic"
    PROTOCOL_RESPONSES -> "openai-responses"
    else -> "openai"
}

/** 协议对应的那种 API（按钮副标题与菜单项共用一处口径）。 */
private fun protocolApiLabel(protocol: String): String = when (protocol) {
    PROTOCOL_ANTHROPIC -> "Messages API"
    PROTOCOL_RESPONSES -> "Responses API"
    else -> "Chat Completions API"
}

@Composable
internal fun CompactProtocolPicker(
    protocol: String,
    onPick: (String) -> Unit,
    /** 同 [ProviderDropdown]：展开状态归页面，BACK 才能先收起。 */
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    val open = expanded
    val anchorWidthPx = remember { IntArray(1) }
    val colors = MaterialTheme.colorScheme
    val options = ProtocolPickerOptions
    val chosen = options.firstOrNull { it.first == protocol } ?: options.first()
    Box(SelectorFillWidthModifier.onSizeChanged { anchorWidthPx[0] = it.width }) {
        // **与供应商同一套外观**（用户：「模型页的接口协议的按钮也改成和供应商一样的样式」）：
        // 原来是一个 `CompactOutlinedTextField` 锚点，画出来是个输入框，
        // 与上面那张供应商卡片完全不是一个东西。
        val onOpenProtocol = remember(onExpandedChange) { { onExpandedChange(true) } }
        SelectionCardButton(
            identity = { ProviderIdentity(protocolMarkName(chosen.first)) },
            title = chosen.second,
            subtitle = protocolApiLabel(chosen.first),
            expanded = open,
            enabled = true,
            description = "接口协议：${chosen.second}",
            onClick = onOpenProtocol,
        )
        ModelDropdownMenu(expanded = open, onDismiss = { onExpandedChange(false) }, anchorWidth = anchorWidthPx[0]) {
            options.forEach { (value, label) ->
                val isChosen = value == protocol || protocol.isBlank() && value == PROTOCOL_OPENAI
                val onPickProtocol = remember(value, onExpandedChange, onPick) {
                    { onExpandedChange(false); onPick(value) }
                }
                ActionMenuItem(
                    text = {
                        Column(verticalArrangement = SelectorSubtitleSpacing) {
                            Text(label, style = SettingsStyle.body,
                                fontWeight = if (isChosen) FontWeight.SemiBold else FontWeight.Normal)
                            Text(protocolApiLabel(value), style = SettingsStyle.description, color = colors.onSurfaceVariant)
                        }
                    },
                    trailingIcon = {
                        Box(SelectorTrailingBoxModifier, contentAlignment = Alignment.Center) {
                            if (isChosen) Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_check), "当前协议", SelectorSmallIconModifier, tint = colors.primary)
                        }
                    },
                    onClick = onPickProtocol,
                    selected = isChosen,
                )
            }
        }
    }
}

@Composable
internal fun EnabledModelDropdown(
    provider: ProviderConfig?,
    selectedId: String,
    placeholder: String,
    subtitle: String,
    enabled: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onPick: (String) -> Unit,
) {
    val models = provider?.enabled.orEmpty()
    val canOpen = enabled && models.isNotEmpty()
    val anchorWidthPx = remember { IntArray(1) }
    val colors = MaterialTheme.colorScheme
    val title = selectedId.takeIf { it.isNotEmpty() }?.let { provider?.displayModel(it) } ?: placeholder
    val iconShape = MaterialTheme.shapes.small
    val identity: @Composable () -> Unit = remember(colors.surfaceContainerHighest, colors.onSurfaceVariant, iconShape) {
        {
            Box(
                SelectorIdentityBoxModifier.clip(iconShape).background(colors.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_cpu), null, SelectorSmallIconModifier, tint = colors.onSurfaceVariant)
            }
        }
    }
    val onOpenModels = remember(onExpandedChange) { { onExpandedChange(true) } }
    Box(SelectorFillWidthModifier.onSizeChanged { anchorWidthPx[0] = it.width }) {
        SelectionCardButton(
            identity = identity,
            title = title,
            subtitle = if (models.isEmpty()) "先启用一个模型" else subtitle,
            expanded = expanded,
            enabled = canOpen,
            description = "$placeholder：$title",
            onClick = onOpenModels,
        )
        ModelDropdownMenu(expanded && canOpen, { onExpandedChange(false) }, anchorWidthPx[0]) {
            models.forEach { id ->
                val chosen = id == selectedId
                val label = provider?.displayModel(id) ?: id
                val onPickModel = remember(id, onExpandedChange, onPick) {
                    { onExpandedChange(false); onPick(id) }
                }
                ActionMenuItem(
                    text = {
                        Column(verticalArrangement = SelectorSubtitleSpacing) {
                            Text(label, style = SettingsStyle.body,
                                fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (label != id) Text(id, style = SettingsStyle.description,
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    leadingIcon = identity,
                    trailingIcon = {
                        Box(SelectorTrailingBoxModifier, contentAlignment = Alignment.Center) {
                            if (chosen) Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_check), "当前模型", SelectorSmallIconModifier, tint = colors.primary)
                        }
                    },
                    onClick = onPickModel,
                    selected = chosen,
                )
            }
        }
    }
}

@Composable
internal fun FetchedModelsDialog(
    provider: ProviderConfig,
    candidates: List<String>,
    onToggle: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember(provider.id) { mutableStateOf("") }
    val groups = remember(candidates, query) {
        val needle = query.trim()
        groupModels(candidates.distinct().filter { needle.isEmpty() || it.contains(needle, true) })
    }
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择模型 · ${provider.label}") },
        text = {
            Column(verticalArrangement = ModelPickerSearchSpacing) {
                CompactOutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text("搜索模型") }, placeholder = { Text("输入模型名称或关键字") },
                    modifier = SelectorFillWidthModifier)
                Text("已启用 ${provider.enabled.size} 个 · 勾选后才需要保存", style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (groups.isEmpty()) Text(if (candidates.isEmpty()) "尚无模型，请先获取或添加自定义模型。" else "没有匹配的模型。",
                    style = SettingsStyle.description)
                val onSurface = MaterialTheme.colorScheme.onSurface
                val selectedModelColor = remember(onSurface) { onSurface.copy(alpha = 0.04f) }
                val enabledSet = remember(provider.enabled) { provider.enabled.toHashSet() }
                LazyColumn(
                    ModelPickerListModifier,
                    cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
                ) {
                    groups.forEach { (group, ids) ->
                        item(key = "group:$group", contentType = "model-group") {
                            val headerModifier = remember(this) {
                                ModelGroupHeaderModifier.animateItem(
                                    fadeInSpec = ModelPickerFadeInSpec,
                                    placementSpec = ModelPickerPlacementSpec,
                                    fadeOutSpec = ModelPickerFadeOutSpec,
                                )
                            }
                            Text(
                                group,
                                style = SettingsStyle.badge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = headerModifier,
                            )
                        }
                        items(ids, key = { "model:$it" }, contentType = { "model-choice" }) { id ->
                            val selected = id in enabledSet
                            val toggleRow = remember(id, selected, onToggle) { { onToggle(id, !selected) } }
                            val toggleChecked = remember(id, onToggle) { { checked: Boolean -> onToggle(id, checked) } }
                            val itemModifier = remember(this) {
                                Modifier.animateItem(
                                    fadeInSpec = ModelPickerFadeInSpec,
                                    placementSpec = ModelPickerPlacementSpec,
                                    fadeOutSpec = ModelPickerFadeOutSpec,
                                )
                            }
                            MenuRippleSurface(
                                onClick = toggleRow,
                                modifier = itemModifier,
                                shape = MaterialTheme.shapes.small,
                                color = if (selected) selectedModelColor
                                    else androidx.compose.ui.graphics.Color.Transparent,
                            ) {
                                Row(ModelChoiceRowModifier, verticalAlignment = Alignment.CenterVertically) {
                                    MenuRippleCheckbox(checked = selected, onCheckedChange = toggleChecked)
                                    Text(provider.displayModel(id), style = SettingsStyle.body, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("完成") } },
    )
}

private val ModelDropdownScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = ActionMenuStyle.MaxHeight)
    .preferredFrameRate(FrameRateCategory.High)
private val SelectorFillWidthModifier = Modifier.fillMaxWidth()
private val SelectorProviderTopModifier = Modifier.fillMaxWidth().padding(top = 8.dp)
private val SelectorButtonRowModifier = Modifier.heightIn(min = SettingsStyle.ControlHeight).padding(horizontal = 12.dp, vertical = 6.dp)
private val SelectorButtonRowSpacing = Arrangement.spacedBy(10.dp)
private val SelectorChevronModifier = Modifier.size(18.dp).preferredFrameRate(FrameRateCategory.High)
private val SelectorHeaderPaddingMiuix = PaddingValues(start = 20.dp, end = 8.dp)
private val SelectorHeaderPaddingMaterial = PaddingValues(start = ActionMenuStyle.HorizontalPadding, end = 4.dp)
private val SelectorSmallIconModifier = Modifier.size(16.dp)
private val SelectorTrailingBoxModifier = Modifier.size(18.dp)
private val SelectorPlusIconModifier = Modifier.size(18.dp)
private val SelectorIdentityBoxModifier = Modifier.size(30.dp)
private val SelectorSubtitleSpacing = Arrangement.spacedBy(SettingsStyle.SubtitleGap)
private val SelectorTrailingSpacing = Arrangement.spacedBy(8.dp)
private val ModelPickerSearchSpacing = Arrangement.spacedBy(8.dp)
private val ModelPickerListModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 360.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val ActionMenuVerticalPadding = PaddingValues(vertical = ActionMenuStyle.VerticalPadding)
private val ModelGroupHeaderModifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
private val ModelChoiceRowModifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
private val ModelPickerPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val ModelPickerFadeInSpec = tween<Float>(180)
private val ModelPickerFadeOutSpec = tween<Float>(120)

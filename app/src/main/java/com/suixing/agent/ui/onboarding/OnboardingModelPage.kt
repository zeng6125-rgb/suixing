package com.suixing.agent.ui.onboarding

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.groupModels
import com.suixing.agent.llm.ProviderModel
import com.suixing.agent.llm.describeError
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.ProviderBrandBadge
import com.suixing.agent.ui.components.REASONING_LEVELS
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.resolveProviderBrand
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingFilterChip
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingRadioButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.suixingClickable
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.settings.providerEndpointLabel
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.LocalDismissState

private val OnboardingModelDividerModifier = Modifier
    .fillMaxWidth()
    .height(1.dp)
private val OnboardingModelChipSpacing = Arrangement.spacedBy(8.dp)
private val OnboardingModelPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val OnboardingModelFadeInSpec = tween<Float>(180)
private val OnboardingModelFadeOutSpec = tween<Float>(120)
private val OnboardingModelHintTransition = fadeIn(tween(160)).togetherWith(fadeOut(tween(110)))
private val OnboardingModelDialogListModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 380.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val OnboardingModelCardSpacing12 = Arrangement.spacedBy(12.dp)
private val OnboardingModelCardSpacing10 = Arrangement.spacedBy(10.dp)
private val OnboardingModelDialogSpacing8 = Arrangement.spacedBy(8.dp)
private val OnboardingModelGroupHeaderGapModifier = Modifier.height(4.dp)
private val OnboardingModelDividerGapModifier = Modifier.height(1.dp)
private val OnboardingModelGroupEndGapModifier = Modifier.height(10.dp)
private val OnboardingModelItemPadding = Modifier.padding(vertical = 8.dp)

/**
 * 引导页第四页：选模型、定思考强度。
 *
 * 模型名可以手填，也可以点「获取模型列表」从端点的 `/models` 拉一份清单来挑——上游说了算，不猜。
 * 思考强度使用全站共用的 [REASONING_LEVELS]。
 */
@Composable
fun ModelPage(
    draft: OnboardingDraft,
    stored: AppSettings,
    scroll: ScrollState,
    onChange: (OnboardingDraft) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client = remember { Core.llm }
    var loading by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<ProviderModel>>(emptyList()) }
    var pickerOpen by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
    ) {
        Spacer(OnboardingTopGapModifier)
        OnboardingPageHeader(
            icon = suixingIcon(R.drawable.ic_cpu),
            eyebrow = "模型与推理",
            title = "选一个模型",
            subtitle = "模型名即发送到接口的原始 ID；不确定怎么拼时，拉取一次接口列表来挑最省事。",
            modifier = Modifier.onboardingStaggeredEnter(0),
        )
        Spacer(OnboardingHeaderGapModifier)

        Column(modifier = Modifier.onboardingStaggeredEnter(1)) {
            OnboardingSectionLabel("默认模型")
            SuixingCard {
                Column(
                    modifier = OnboardingFillWidthModifier,
                    verticalArrangement = OnboardingModelCardSpacing12,
                ) {
                    val activeBrand = resolveProviderBrand(draft.presetId, draft.baseUrl)
                    val vendorName = draft.presetName.ifBlank { presetFor(draft.baseUrl)?.name ?: "当前接口" }
                    Row(
                        modifier = OnboardingFillWidthModifier,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProviderBrandBadge(
                            brand = activeBrand,
                            selected = true,
                            size = 32.dp,
                        )
                        Spacer(OnboardingRowGap10Modifier)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = vendorName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(SettingsStyle.SubtitleSpacerModifier)
                            Text(
                                text = if (draft.baseUrl.isNotBlank()) providerEndpointLabel(draft.baseUrl) else "暂未填写接口地址",
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    SuixingHorizontalDivider()
                    OutlinedTextField(
                        value = draft.model,
                        onValueChange = { onChange(draft.copy(model = it, touched = true)) },
                        label = { Text("模型名") },
                        placeholder = { Text("例如：deepseek-chat / gpt-4o") },
                        supportingText = {
                            AnimatedContent(
                                targetState = draft.model.isBlank(),
                                transitionSpec = { OnboardingModelHintTransition },
                                label = "model-supporting-hint",
                            ) { empty ->
                                Text(
                                    if (empty) {
                                        "还没有模型名"
                                    } else {
                                        "保存的是原始 ID：这里填什么，发给接口的就是什么"
                                    },
                                )
                            }
                        },
                        singleLine = true,
                        shape = MaterialTheme.shapes.small,
                        modifier = OnboardingFillWidthModifier,
                    )

                    SuixingOutlinedButton(
                        enabled = !loading && draft.baseUrl.isNotBlank(),
                        onClick = {
                            scope.launch {
                                loading = true
                                notice = null
                                val probe = stored.mergeOnboarding(draft)
                                runCatching { client.listModelDetails(probe) }.fold(
                                    onSuccess = { details ->
                                        fetched = details
                                        if (fetched.isEmpty()) {
                                            notice = "这个接口没有返回任何模型，直接手填模型名吧。"
                                        } else {
                                            pickerOpen = true
                                        }
                                    },
                                    onFailure = {
                                        if (it is CancellationException) throw it
                                        notice = describeError(it)
                                    },
                                )
                                loading = false
                            }
                        },
                    ) {
                        AnimatedContent(
                            targetState = loading,
                            transitionSpec = { OnboardingModelHintTransition },
                            label = "model-fetch-btn",
                        ) { isLoading ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isLoading) {
                                    SuixingCircularProgressIndicator(size = 14.dp, strokeWidth = 2.dp)
                                    Spacer(OnboardingRowGap8Modifier)
                                }
                                Text(if (isLoading) "获取中…" else "获取模型列表")
                            }
                        }
                    }

                    OnboardingRevealPanel(visible = notice != null) {
                        OnboardingNoticeBanner(
                            text = notice.orEmpty(),
                            info = true,
                        )
                    }
                }
            }
        }

        Spacer(OnboardingHeaderGapModifier)
        Column(modifier = Modifier.onboardingStaggeredEnter(2)) {
            OnboardingSectionLabel("思考强度")
            SuixingCard {
                Column(
                    modifier = OnboardingFillWidthModifier,
                    verticalArrangement = OnboardingModelCardSpacing10,
                ) {
                    Text(
                        text = "推理模型思考多久。接口不支持这个参数时会自动忽略，不会报错。",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        OnboardingFillWidthModifier
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = OnboardingModelChipSpacing,
                    ) {
                        REASONING_LEVELS.forEach { (wire, label) ->
                            SuixingFilterChip(
                                selected = draft.reasoningEffort == wire,
                                onClick = { onChange(draft.copy(reasoningEffort = wire, touched = true)) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        text = "不确定就保持默认（Default）：由模型自己决定是否思考。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(OnboardingHeaderGapModifier)
    }

    if (pickerOpen) {
        ModelPickerDialog(
            models = fetched,
            current = draft.model,
            onDismiss = { pickerOpen = false },
            onPick = { picked ->
                val window = picked.contextLength
                val maxOutput = picked.maxOutputTokens
                onChange(
                    draft.copy(
                        model = picked.id,
                        touched = true,
                        modelContexts = if (window != null && window > 0) {
                            draft.modelContexts + (picked.id to window)
                        } else {
                            draft.modelContexts
                        },
                        modelMaxTokens = if (maxOutput != null && maxOutput > 0) {
                            draft.modelMaxTokens + (picked.id to maxOutput)
                        } else {
                            draft.modelMaxTokens
                        },
                    ),
                )
            },
        )
    }
}

@Composable
private fun ModelPickerDialog(
    models: List<ProviderModel>,
    current: String,
    onDismiss: () -> Unit,
    onPick: (ProviderModel) -> Unit,
) {
    val useMiuix = LocalUseMiuix.current
    var query by remember(models) { mutableStateOf("") }
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("选模型") },
        text = {
            val dismissPicker = if (useMiuix) LocalDismissState.current ?: onDismiss else onDismiss
            val grouped = remember(models, query) {
                val needle = query.trim()
                val filteredIds = if (needle.isEmpty()) {
                    models.map { it.id }
                } else {
                    models.mapNotNull { m -> m.id.takeIf { it.contains(needle, ignoreCase = true) } }
                }
                groupModels(filteredIds)
            }
            val modelsById = remember(models) { models.associateBy { it.id } }
            Column(verticalArrangement = OnboardingModelDialogSpacing8) {
                if (models.size > 8) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text("搜索模型") },
                        placeholder = { Text("输入模型名称或关键字") },
                        shape = MaterialTheme.shapes.small,
                        modifier = OnboardingFillWidthModifier,
                    )
                }
                if (grouped.isEmpty()) {
                    Text(
                        text = "没有匹配的模型。",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LazyColumn(
                    modifier = OnboardingModelDialogListModifier,
                    cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
                ) {
                    grouped.forEach { (group, ids) ->
                        item(key = "group:$group", contentType = "model-group") {
                            Column(
                                modifier = Modifier.animateItem(
                                    fadeInSpec = OnboardingModelFadeInSpec,
                                    placementSpec = OnboardingModelPlacementSpec,
                                    fadeOutSpec = OnboardingModelFadeOutSpec,
                                ),
                            ) {
                                Text(
                                    text = group,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(OnboardingModelGroupHeaderGapModifier)
                            }
                        }
                        items(ids, key = { "model:$it" }, contentType = { "model" }) { id ->
                            val onPickModel = remember(id, modelsById, onPick, dismissPicker) {
                                {
                                    modelsById[id]?.let(onPick)
                                    dismissPicker()
                                }
                            }
                            if (useMiuix) {
                                val selected = id == current
                                SettingRow(
                                    title = id,
                                    control = { SuixingRadioButton(selected = selected, onClick = null) },
                                    onClick = onPickModel,
                                    titleMaxLines = 1,
                                    verticalPadding = 8.dp,
                                    modifier = Modifier
                                        .animateItem(
                                            fadeInSpec = OnboardingModelFadeInSpec,
                                            placementSpec = OnboardingModelPlacementSpec,
                                            fadeOutSpec = OnboardingModelFadeOutSpec,
                                        )
                                        .semantics { this.selected = selected },
                                )
                                return@items
                            }
                            Column(
                                modifier = Modifier.animateItem(
                                    fadeInSpec = OnboardingModelFadeInSpec,
                                    placementSpec = OnboardingModelPlacementSpec,
                                    fadeOutSpec = OnboardingModelFadeOutSpec,
                                ),
                            ) {
                                Text(
                                    text = id,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (id == current) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = OnboardingFillWidthModifier
                                        .suixingClickable(MaterialTheme.shapes.small, onClick = onPickModel)
                                        .then(OnboardingModelItemPadding),
                                )
                                Spacer(OnboardingModelDividerGapModifier)
                                Box(
                                    OnboardingModelDividerModifier
                                        .background(MaterialTheme.colorScheme.outlineVariant),
                                )
                            }
                        }
                        item(key = "group-gap:$group", contentType = "model-group-gap") {
                            Spacer(
                                Modifier
                                    .animateItem(
                                        fadeInSpec = null,
                                        placementSpec = OnboardingModelPlacementSpec,
                                        fadeOutSpec = null,
                                    )
                                    .then(OnboardingModelGroupEndGapModifier),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("关闭") } },
    )
}

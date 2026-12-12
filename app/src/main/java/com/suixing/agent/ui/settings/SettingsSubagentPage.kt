package com.suixing.agent.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.SubagentModelSelection
import com.suixing.agent.data.SubagentProfile
import com.suixing.agent.data.resolve
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@androidx.compose.runtime.Immutable
internal data class SubagentSettingsSlice(
    val subagentsEnabled: Boolean,
    val subagentParallelism: Int,
    val subagentModel: SubagentModelSelection?,
    val providers: List<ProviderConfig>,
    val assistants: List<Assistant>,
    val subagentProfiles: List<SubagentProfile>,
    val defaultSubagentProfileId: String,
)

internal fun AppSettings.toSubagentSettingsSlice(): SubagentSettingsSlice =
    SubagentSettingsSlice(
        subagentsEnabled = subagentsEnabled,
        subagentParallelism = subagentParallelism,
        subagentModel = subagentModel,
        providers = providers,
        assistants = assistants,
        subagentProfiles = subagentProfiles,
        defaultSubagentProfileId = defaultSubagentProfileId,
    )

private val SubagentModelSourceOptions = listOf("跟随当前会话", "指定模型")
private val SubagentListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SubagentListSpacing = Arrangement.spacedBy(10.dp)
private val SubagentCardColumnModifier = Modifier.fillMaxWidth()
private val SubagentCardSpacing = Arrangement.spacedBy(12.dp)

@Composable
internal fun SubagentSettingsPage(onBack: () -> Unit) {
    val initialStored = remember { Core.settings.peekOrDefault().toSubagentSettingsSlice() }
    val stored by remember {
        Core.settings.flow.map { it.toSubagentSettingsSlice() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialStored)
    val scope = rememberCoroutineScope()
    val parallelism = stored.subagentParallelism.coerceIn(1, 3)
    val selection = stored.subagentModel
    val providers = remember(stored.providers) {
        stored.providers.filter { provider -> provider.baseUrl.isNotBlank() && provider.enabled.any { it.isNotBlank() } }
    }
    val effectiveProvider = remember(selection, providers) { selection?.resolve(providers) }
    var choosingModel by rememberSaveable(selection != null) { mutableStateOf(selection != null) }
    var providerId by rememberSaveable(selection?.providerId) { mutableStateOf(selection?.providerId.orEmpty()) }
    val provider = providers.firstOrNull { it.id == providerId }
    var providerMenuOpen by remember { mutableStateOf(false) }
    var modelMenuOpen by remember(providerId) { mutableStateOf(false) }
    fun dismissMenu(): Boolean = when {
        modelMenuOpen -> { modelMenuOpen = false; true }
        providerMenuOpen -> { providerMenuOpen = false; true }
        else -> false
    }
    androidx.activity.compose.BackHandler(enabled = modelMenuOpen || providerMenuOpen) { dismissMenu() }
    val onToggleSubagents: (Boolean) -> Unit = remember(scope) { { on -> scope.persist { it.copy(subagentsEnabled = on) } } }
    val onParallelismChange: (Float) -> Unit = remember(scope) {
        { value -> scope.persist { it.copy(subagentParallelism = value.toInt()) } }
    }
    val onProviderMenuChange: (Boolean) -> Unit = remember { { open -> providerMenuOpen = open } }
    val onModelMenuChange: (Boolean) -> Unit = remember(providerId) { { open -> modelMenuOpen = open } }
    val onSelectProvider: (com.suixing.agent.data.ProviderConfig) -> Unit = remember { { picked -> providerId = picked.id } }
    SettingsListScaffold(
        title = SettingsPage.SUBAGENT.title,
        onBack = { if (!dismissMenu()) onBack() },
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(SubagentListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = SubagentListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "sec-delegation", contentType = "section") { SectionHeader("任务委派", first = true) }
            item(key = "card-delegation", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = SubagentCardColumnModifier,
                        verticalArrangement = SubagentCardSpacing,
                    ) {
                        SettingRow(
                            title = "允许委派子任务",
                            subtitle = "助手可将复杂任务拆开，子任务继承父任务的工具权限，可能增加模型调用。",
                            verticalPadding = 4.dp,
                            control = {
                                SettingsSwitch(
                                    checked = stored.subagentsEnabled,
                                    onCheckedChange = onToggleSubagents,
                                )
                            },
                        )
                        if (stored.subagentsEnabled) {
                            SuixingHorizontalDivider()
                            LabeledSlider(
                                label = "子任务并行数 $parallelism",
                                hint = "每轮最多创建 6 个子任务。父任务正常结束前会等待子任务；停止父任务时一同取消。",
                                value = parallelism.toFloat(),
                                range = 1f..3f,
                                steps = 1,
                                topPadding = 0.dp,
                                onValueChange = onParallelismChange,
                            )
                        }
                    }
                }
            }
            item(key = "sec-subagent-model", contentType = "section") { SectionHeader("子任务模型") }
            item(key = "card-subagent-model-source", contentType = "card") {
                val hasSelection = selection != null
                val onModelSourceSelect: (Int) -> Unit = remember(scope, hasSelection) {
                    { index ->
                        choosingModel = index == 1
                        dismissMenu()
                        if (index == 0 && hasSelection) {
                            scope.persist { it.copy(subagentModel = null) }
                        }
                    }
                }
                SuixingCard {
                    LabeledBlock(
                        label = "模型来源",
                        hint = if (selection != null && effectiveProvider == null) {
                            "原先指定的模型已不可用，子任务会跟随当前会话。"
                        } else {
                            "默认跟随当前会话的模型。选好供应商和模型后，从下一次运行起仅对子任务生效。"
                        },
                        topPadding = 0.dp,
                    ) {
                        SegmentedPill(
                            options = SubagentModelSourceOptions,
                            selectedIndex = if (choosingModel) 1 else 0,
                            onSelect = onModelSourceSelect,
                        )
                    }
                }
            }
            if (choosingModel) {
                item(key = "subagent-provider-picker", contentType = "selector") {
                    ProviderDropdown(
                        providers = providers,
                        selected = provider,
                        enabled = true,
                        expanded = providerMenuOpen,
                        onExpandedChange = onProviderMenuChange,
                        onSelect = onSelectProvider,
                    )
                }
                if (providers.isEmpty()) item(key = "subagent-provider-empty", contentType = "empty") {
                    SuixingCard {
                        Text(
                            "请先在「模型与生成」中启用至少一个模型。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (provider != null) item(key = "subagent-model-picker", contentType = "selector") {
                    val onPickSubagentModel: (String) -> Unit = remember(scope, provider.id) {
                        { model ->
                            val choice = SubagentModelSelection(provider.id, model)
                            scope.persist { if (choice.resolve(it.providers) != null) it.copy(subagentModel = choice) else it }
                        }
                    }
                    EnabledModelDropdown(
                        provider = provider,
                        selectedId = selection?.model?.takeIf { effectiveProvider?.id == provider.id }.orEmpty(),
                        placeholder = "选择子任务模型",
                        subtitle = "选定后保存，仅用于子任务",
                        enabled = true,
                        expanded = modelMenuOpen,
                        onExpandedChange = onModelMenuChange,
                        onPick = onPickSubagentModel,
                    )
                }
            }
            item(key = "sec-subagent-profiles", contentType = "section") { SectionHeader("子任务模板") }
            item(key = "card-subagent-profiles", contentType = "card") { SubagentProfilesCard(stored) }
        }
    }
}

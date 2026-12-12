package com.suixing.agent.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.SuixingCheckbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.agent.CHILD_EXCLUDED_TOOL_NAMES
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.SubagentModelSelection
import com.suixing.agent.data.SubagentProfile
import com.suixing.agent.data.label
import com.suixing.agent.data.resolve
import com.suixing.agent.plugins.PluginRuntime
import com.suixing.agent.tools.ToolSpec
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.actionIconButtonColors
import com.suixing.agent.ui.components.RowChevron
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/** Includes connected MCP and enabled plugin tools without doing catalog IO during composition. */
@Composable
internal fun rememberSubagentToolSpecs(): List<ToolSpec>? {
    val revision by Core.tools.catalogRevision.collectAsStateWithLifecycle()
    val specs by produceState<List<ToolSpec>?>(initialValue = null, key1 = revision) {
        value = withContext(Dispatchers.IO) {
            val builtin = Core.tools.all().map { it.spec }
            val plugins = PluginRuntime.toolSpecs(PluginRuntime.enabledPlugins(), builtin.mapTo(HashSet()) { it.name })
            (builtin + plugins)
                .filterNot { it.name in CHILD_EXCLUDED_TOOL_NAMES }
                .distinctBy { it.name }
                .sortedBy { it.name }
        }
    }
    return specs
}

@Composable
internal fun rememberSubagentToolNames(): List<String>? {
    val specs = rememberSubagentToolSpecs() ?: return null
    return remember(specs) { specs.map { it.name } }
}

@Composable
internal fun SubagentProfilesCard(settings: SubagentSettingsSlice) {
    val scope = rememberCoroutineScope()
    val tools = rememberSubagentToolNames()
    var editing by remember { mutableStateOf<SubagentProfile?>(null) }
    var deleting by remember { mutableStateOf<SubagentProfile?>(null) }
    var defaultMenu by remember { mutableStateOf(false) }
    val defaultAnchorWidthPx = remember { IntArray(1) }
    val density = LocalDensity.current
    val default = settings.subagentProfiles.firstOrNull { it.id == settings.defaultSubagentProfileId }
    SuixingCard(contentPadding = ProfileCardPadding) {
        Text("配置模板", style = SettingsStyle.cardTitle, modifier = ProfileHorizontalPadModifier)
        Text("创建子任务时可选模板，再单独调整助手、模型、工具和预算；修改模板不影响已经启动的任务。",
            style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = ProfileHorizontalPadModifier)
        Box(SubagentFillWidthModifier.onSizeChanged { defaultAnchorWidthPx[0] = it.width }) {
            SettingRow(title = "默认模板", subtitle = default?.name ?: "跟随父任务与子任务模型设置",
                onClick = { defaultMenu = true }, control = { RowChevron() },
                contentPadding = ProfileRowPadding)
            ActionMenu(expanded = defaultMenu, onDismissRequest = { defaultMenu = false },
                anchorWidth = with(density) { defaultAnchorWidthPx[0].toDp() }) {
                ActionMenuItem(text = { Text("跟随父任务") }, selected = default == null, onClick = {
                    defaultMenu = false
                    scope.persist { it.copy(defaultSubagentProfileId = "") }
                })
                settings.subagentProfiles.forEach { profile ->
                    ActionMenuItem(text = { Text(profile.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        selected = profile.id == default?.id, onClick = {
                        defaultMenu = false
                        scope.persist { current ->
                            if (current.subagentProfiles.any { it.id == profile.id }) current.copy(defaultSubagentProfileId = profile.id)
                            else current
                        }
                    })
                }
            }
        }
        settings.subagentProfiles.forEach { profile ->
            key(profile.id) {
                var menu by remember(profile.id) { mutableStateOf(false) }
                val editProfile = remember(profile) { { editing = profile } }
                val openMenu = remember(profile.id) { { menu = true } }
                val dismissMenu = remember(profile.id) { { menu = false } }
                val summary = remember(profile, settings.assistants) {
                    subagentProfileSummary(profile, settings.assistants)
                }
                SettingRow(title = profile.name + if (profile.id == default?.id) " · 默认" else "",
                    subtitle = summary, onClick = editProfile,
                    contentPadding = ProfileRowPadding, interactiveControl = true,
                    control = {
                        Box {
                            SuixingIconButton(onClick = openMenu, colors = actionIconButtonColors()) {
                                Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_more_vertical), "${profile.name}的操作", SubagentActionIconModifier)
                            }
                            ActionMenu(expanded = menu, onDismissRequest = dismissMenu) {
                                ActionMenuItem(text = { Text("编辑") }, onClick = { menu = false; editing = profile })
                                ActionMenuItem(text = { Text("复制") }, onClick = {
                                    menu = false
                                    editing = profile.copy(id = newProfileId(), name = "${profile.name}副本")
                                })
                                ActionMenuItem(text = { Text("设为默认") }, onClick = {
                                    menu = false
                                    scope.persist { current ->
                                        if (current.subagentProfiles.any { it.id == profile.id }) current.copy(defaultSubagentProfileId = profile.id)
                                        else current
                                    }
                                })
                                ActionMenuItem(text = { Text("删除") }, onClick = { menu = false; deleting = profile })
                            }
                        }
                    })
            }
        }
        if (settings.subagentProfiles.isEmpty()) Text("还没有模板，可从新建模板开始。", style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = ProfileEmptyHintModifier)
        SuixingTextButton(onClick = { editing = SubagentProfile(id = newProfileId(), name = "新模板") },
            modifier = ProfileHorizontalPadModifier) { Text("新建模板") }
    }
    editing?.let { original ->
        var draft by remember(original.id) { mutableStateOf(original) }
        var saving by remember(original.id) { mutableStateOf(false) }
        var error by remember(original.id) { mutableStateOf("") }
        SuixingDialog(
            onDismissRequest = { if (!saving) editing = null },
            properties = DialogProperties(dismissOnBackPress = !saving, dismissOnClickOutside = !saving),
            title = { Text(if (settings.subagentProfiles.any { it.id == original.id }) "编辑子任务模板" else "新建子任务模板") },
            text = {
                Column(SubagentDialogScrollModifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = SubagentFieldSpacing) {
                    CompactOutlinedTextField(value = draft.name, onValueChange = { draft = draft.copy(name = it) },
                        label = { Text("模板名称") }, placeholder = { Text("例如：代码审查 / 资料调研") },
                        enabled = !saving, singleLine = true, modifier = SubagentFillWidthModifier)
                    if (tools == null) Text("正在读取工具目录…", style = SettingsStyle.description)
                    else SubagentConfigEditor(draft, { if (!saving) draft = it }, settings.providers, settings.assistants, tools)
                    if (error.isNotBlank()) Text(error, style = SettingsStyle.description, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { dialog ->
                SuixingTextButton(enabled = !saving && tools != null, onClick = {
                    if (!saving) {
                        val validation = if (draft.name.isBlank()) "请输入模板名称。" else subagentProfileValidation(draft, settings.providers, settings.assistants, tools.orEmpty())
                        if (validation != null) error = validation
                        else {
                            val saved = draft.copy(name = draft.name.trim())
                            saving = true
                            scope.launch {
                                try {
                                    Core.settings.update { current ->
                                        val entries = current.subagentProfiles
                                        current.copy(subagentProfiles = if (entries.any { it.id == saved.id }) {
                                            entries.map { if (it.id == saved.id) saved else it }
                                        } else entries + saved)
                                    }
                                    dialog.closeThen { editing = null }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: "模板保存失败。"; saving = false }
                            }
                        }
                    }
                }) { Text(if (saving) "保存中…" else "保存") }
            },
            dismissButton = { dialog -> SuixingTextButton(enabled = !saving, onClick = { dialog.closeThen { editing = null } }) { Text("取消") } },
        )
    }
    deleting?.let { profile ->
        SuixingDialog(onDismissRequest = { deleting = null }, title = { Text("删除模板？") },
            text = { Text("删除“${profile.name}”不会改变已创建的子任务或它们的记录。") },
            confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen {
                deleting = null
                scope.persist { current -> current.copy(
                    subagentProfiles = current.subagentProfiles.filterNot { it.id == profile.id },
                    defaultSubagentProfileId = current.defaultSubagentProfileId.takeUnless { it == profile.id }.orEmpty(),
                ) }
            } }) { Text("删除") } },
            dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { deleting = null } }) { Text("取消") } },
        )
    }
}

private fun newProfileId(): String = "profile_${UUID.randomUUID()}"

internal fun subagentProfileSummary(profile: SubagentProfile, settings: AppSettings): String =
    subagentProfileSummary(profile, settings.assistants)

internal fun subagentProfileSummary(profile: SubagentProfile, assistants: List<Assistant>): String {
    val assistant = assistants.firstOrNull { it.id == profile.assistantId }?.label ?: "跟随父助手"
    val model = profile.model?.model ?: "继承模型"
    val tools = profile.allowedTools?.let { if (it.isEmpty()) "仅文字" else "${it.size}个工具" } ?: "继承工具"
    return "$assistant · $model · ${profile.approvalMode?.label ?: "继承审批"} · $tools"
}

internal fun subagentProfileValidation(profile: SubagentProfile, settings: AppSettings, toolNames: List<String>): String? =
    subagentProfileValidation(profile, settings.providers, settings.assistants, toolNames)

internal fun subagentProfileValidation(
    profile: SubagentProfile,
    providers: List<ProviderConfig>,
    assistants: List<Assistant>,
    toolNames: List<String>,
): String? = when {
    profile.assistantId.isNotBlank() && assistants.none { it.id == profile.assistantId } -> "指定助手已不可用，请重新选择。"
    profile.model != null && profile.model.resolve(providers) == null -> "请从已启用的供应商中选择有效模型。"
    profile.maxToolRounds != null && profile.maxToolRounds <= 0 && profile.maxToolRounds != 0 -> "最多工具轮数需大于 0。"
    profile.timeoutSeconds != 0 && profile.timeoutSeconds !in 10..600 -> "时长请输入0（不限时）或10到600秒。"
    profile.allowedActions.any { (name, _) -> profile.allowedTools != null && name !in profile.allowedTools } -> "动作限制必须属于已选择的工具。"
    else -> null
}

private val SubagentModelOptions = listOf("继承", "指定模型")
private val SubagentApprovalModes = listOf(null, ApprovalMode.ASK, ApprovalMode.AUTO, ApprovalMode.DENY)
private val SubagentApprovalOptions = listOf("继承", "询问", "自动", "禁止")
private val SubagentToolScopeOptions = listOf("继承父工具", "自选工具")
private val SubagentRoundModeOptions = listOf("继承", "不限制", "指定")
private val SubagentNumberKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
private val ReadOnlyResearchTools = listOf(
    "read_file", "list_dir", "find_files", "grep_files",
    "web_search", "web_fetch", "skill_list", "skill_read",
    "memory_read", "profile_read", "device_info",
)
private val FileWorkTools = ReadOnlyResearchTools + listOf("write_file", "edit_file", "deliver_file")
private val SubagentToolPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val SubagentToolFadeInSpec = tween<Float>(180)
private val SubagentToolFadeOutSpec = tween<Float>(120)
private val SubagentChevronTween = tween<Float>(220)
private val SubagentChevronGapModifier = Modifier.width(4.dp)
private val SubagentChevronIconModifier = Modifier.size(16.dp).preferredFrameRate(FrameRateCategory.High)
private val SubagentFillWidthModifier = Modifier.fillMaxWidth()
private val SubagentDialogScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 480.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val SubagentToolListModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 230.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val SubagentFieldSpacing = Arrangement.spacedBy(SettingsStyle.FieldGap)
private val ProfileHorizontalPadModifier = Modifier.padding(horizontal = SettingsStyle.CardPadding)
private val ProfileEmptyHintModifier = Modifier
    .padding(horizontal = SettingsStyle.CardPadding)
    .padding(top = SettingsStyle.FieldGap)

/** Shared by template editing and per-task creation; callers own scrolling and confirmation. */
@Composable
internal fun SubagentConfigEditor(
    profile: SubagentProfile,
    onChange: (SubagentProfile) -> Unit,
    settings: AppSettings,
    toolNames: List<String>,
) = SubagentConfigEditor(
    profile = profile,
    onChange = onChange,
    allProviders = settings.providers,
    assistants = settings.assistants,
    toolNames = toolNames,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentConfigEditor(
    profile: SubagentProfile,
    onChange: (SubagentProfile) -> Unit,
    allProviders: List<ProviderConfig>,
    assistants: List<Assistant>,
    toolNames: List<String>,
) {
    val haptic = LocalHapticFeedback.current
    val providers = remember(allProviders) {
        allProviders.filter { it.baseUrl.isNotBlank() && it.enabled.any(String::isNotBlank) }
    }
    val assistantChoices = remember(assistants) {
        listOf("" to "跟随父助手") + assistants.map { it.id to it.label }
    }
    var providerMenu by remember(profile.id) { mutableStateOf(false) }
    var modelMenu by remember(profile.id, profile.model?.providerId) { mutableStateOf(false) }
    var toolsExpanded by remember(profile.id) { mutableStateOf(false) }
    var actionsExpanded by remember(profile.id) { mutableStateOf(profile.allowedActions.isNotEmpty()) }
    var query by remember(profile.id) { mutableStateOf("") }
    var roundMode by remember(profile.id) {
        mutableIntStateOf(when (profile.maxToolRounds) { null -> 0; 0 -> 1; else -> 2 })
    }
    var timeoutText by remember(profile.id) { mutableStateOf(profile.timeoutSeconds.toString()) }
    var roundText by remember(profile.id) {
        mutableStateOf(profile.maxToolRounds?.takeIf { it > 0 }?.toString().orEmpty())
    }
    LaunchedEffect(profile.timeoutSeconds) {
        val current = timeoutText.toIntOrNull() ?: 0
        if (timeoutText.isNotEmpty() && current != profile.timeoutSeconds) {
            timeoutText = profile.timeoutSeconds.toString()
        }
    }
    LaunchedEffect(profile.maxToolRounds) {
        when (profile.maxToolRounds) {
            null -> roundMode = 0
            0 -> if (roundMode != 2) roundMode = 1
            else -> if (profile.maxToolRounds > 0) {
                roundMode = 2
                if (roundText.toIntOrNull() != profile.maxToolRounds) {
                    roundText = profile.maxToolRounds.toString()
                }
            }
        }
    }
    val availableSpecs = rememberSubagentToolSpecs()
    val toolActions = remember(availableSpecs, toolNames) {
        val selected = toolNames.toSet()
        availableSpecs.orEmpty()
            .filter { it.name in selected }
            .mapNotNull { spec -> spec.actionValues().takeIf { it.isNotEmpty() }?.let { spec.name to it } }
            .toMap()
    }
    Column(verticalArrangement = SubagentFieldSpacing) {
        ProfileChoiceRow(
            "助手",
            profile.assistantId,
            assistants.firstOrNull { it.id == profile.assistantId }?.label ?: "跟随父助手",
            assistantChoices,
        ) { id -> onChange(profile.copy(assistantId = id)) }
        Text("只改变子任务使用的助手，不切换父会话助手。", style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("模型", style = SettingsStyle.metadata)
        SegmentedPill(options = SubagentModelOptions, selectedIndex = if (profile.model == null) 0 else 1,
            onSelect = { onChange(profile.copy(model = if (it == 0) null else profile.model ?: SubagentModelSelection("", ""))) })
        profile.model?.let { selection ->
            val provider = providers.firstOrNull { it.id == selection.providerId }
            ProviderDropdown(providers, provider, true, providerMenu, { providerMenu = it },
                onSelect = { onChange(profile.copy(model = SubagentModelSelection(it.id, ""))) })
            EnabledModelDropdown(provider, selection.model, "选择模型", "仅用于此子任务配置", true,
                modelMenu, { modelMenu = it }, onPick = { id ->
                    provider?.let { onChange(profile.copy(model = SubagentModelSelection(it.id, id))) }
                })
            if (providers.isEmpty()) Text("请先在模型设置中启用模型。", style = SettingsStyle.description,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("工具审批", style = SettingsStyle.metadata)
        SegmentedPill(options = SubagentApprovalOptions, selectedIndex = SubagentApprovalModes.indexOf(profile.approvalMode),
            onSelect = { onChange(profile.copy(approvalMode = SubagentApprovalModes[it])) })
        Text("实际权限取父任务和本配置的交集，审批只能更严格。", style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("工具范围", style = SettingsStyle.metadata)
        SegmentedPill(options = SubagentToolScopeOptions, selectedIndex = if (profile.allowedTools == null) 0 else 1,
            onSelect = { index ->
                val chosen = if (index == 0) null else profile.allowedTools ?: emptyList()
                onChange(profile.copy(allowedTools = chosen,
                    allowedActions = if (chosen == null) profile.allowedActions else profile.allowedActions.filterKeys { it in chosen }))
            })
        if (profile.allowedTools != null) {
            val toolsChevronRotation = animateFloatAsState(
                targetValue = if (toolsExpanded) 180f else 0f,
                animationSpec = SubagentChevronTween,
                label = "subagent-tools-chevron",
            )
            SuixingTextButton(onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                toolsExpanded = !toolsExpanded
            }) {
                Text(if (toolsExpanded) "收起工具列表" else "选择工具 · ${profile.allowedTools.size}个")
                Spacer(SubagentChevronGapModifier)
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
                    contentDescription = null,
                    modifier = SubagentChevronIconModifier.graphicsLayer { rotationZ = toolsChevronRotation.value },
                )
            }
            if (profile.allowedTools.isEmpty()) Text("未选择工具时，子任务只生成文字。", style = SettingsStyle.description,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            AnimatedVisibility(
                visible = toolsExpanded,
                enter = SuixingMotion.PanelEnter,
                exit = SuixingMotion.PanelExit,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(SettingsStyle.FieldGap)) {
                    CompactOutlinedTextField(query, { query = it }, label = { Text("搜索工具名称") },
                        placeholder = { Text("输入工具名筛选") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val options = remember(toolNames, profile.allowedTools, query) {
                        val needle = query.trim()
                        (toolNames + profile.allowedTools).distinct().filter { it.contains(needle, true) }
                    }
                    val allowedSet = remember(profile.allowedTools) { profile.allowedTools.toHashSet() }
                    val toolNameSet = remember(toolNames) { toolNames.toHashSet() }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(SettingsStyle.FieldGap)) {
                        val pickPreset: (List<String>) -> Unit = { candidates ->
                            val picked = candidates.filter { it in toolNameSet }.distinct()
                            onChange(profile.copy(allowedTools = picked, allowedActions = profile.allowedActions.filterKeys { it in picked }))
                        }
                        SuixingTextButton(onClick = { pickPreset(ReadOnlyResearchTools) }) { Text("只读调研") }
                        SuixingTextButton(onClick = { pickPreset(FileWorkTools) }) { Text("文件协作") }
                        SuixingTextButton(onClick = {
                            val merged = (profile.allowedTools + options).distinct()
                            onChange(profile.copy(allowedTools = merged))
                        }) { Text("全选当前") }
                        SuixingTextButton(onClick = {
                            onChange(profile.copy(allowedTools = emptyList(), allowedActions = emptyMap()))
                        }) { Text("清空") }
                    }
                    LazyColumn(
                        modifier = SubagentToolListModifier,
                        cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
                    ) {
                        items(options, key = { it }, contentType = { "tool-choice" }) { name ->
                            val checked = name in allowedSet
                            fun setSelected(selected: Boolean) {
                                val chosen = if (selected) (profile.allowedTools + name).distinct() else profile.allowedTools - name
                                onChange(profile.copy(allowedTools = chosen,
                                    allowedActions = profile.allowedActions.filterKeys { it in chosen }))
                            }
                            val itemModifier = remember(this) {
                                Modifier.animateItem(
                                    fadeInSpec = SubagentToolFadeInSpec,
                                    placementSpec = SubagentToolPlacementSpec,
                                    fadeOutSpec = SubagentToolFadeOutSpec,
                                )
                            }
                            SettingRow(
                                title = name,
                                titleMaxLines = 2,
                                subtitle = if (name in toolNameSet) Core.tools.groupOf(name).ifBlank { if (name.startsWith("mcp_")) "MCP" else "插件或扩展" }
                                    else "当前未连接或不可用",
                                onClick = { setSelected(!checked) },
                                control = { SuixingCheckbox(checked, { setSelected(it) }) },
                                modifier = itemModifier,
                            )
                        }
                    }
                }
            }
        }
        val actionOptions = remember(toolNames, toolActions, profile.allowedTools) {
            val allowed = profile.allowedTools?.toHashSet()
            toolNames.filter { allowed == null || it in allowed }.mapNotNull { name ->
                toolActions[name]?.let { name to it }
            }
        }
        if (actionOptions.isNotEmpty()) {
            val actionsChevronRotation = animateFloatAsState(
                targetValue = if (actionsExpanded) 180f else 0f,
                animationSpec = SubagentChevronTween,
                label = "subagent-actions-chevron",
            )
            SuixingTextButton(onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                actionsExpanded = !actionsExpanded
            }) {
                Text(if (actionsExpanded) "收起动作限制" else "动作限制 · ${profile.allowedActions.size}个工具")
                Spacer(SubagentChevronGapModifier)
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
                    contentDescription = null,
                    modifier = SubagentChevronIconModifier.graphicsLayer { rotationZ = actionsChevronRotation.value },
                )
            }
        }
        AnimatedVisibility(
            visible = actionsExpanded && actionOptions.isNotEmpty(),
            enter = SuixingMotion.PanelEnter,
            exit = SuixingMotion.PanelExit,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsStyle.FieldGap)) {
                actionOptions.forEach { (name, actions) ->
                    val restricted = name in profile.allowedActions
                    SettingRow(title = "$name 的动作", subtitle = if (restricted) "仅允许所选动作" else "允许此工具的所有动作",
                        control = { SettingsSwitch(restricted, { selected ->
                            onChange(profile.copy(allowedActions = if (selected) profile.allowedActions + (name to emptyList()) else profile.allowedActions - name))
                        }) })
                    AnimatedVisibility(
                        visible = restricted,
                        enter = SuixingMotion.PanelEnter,
                        exit = SuixingMotion.PanelExit,
                    ) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(SettingsStyle.FieldGap)) {
                            actions.forEach { action ->
                                val checked = action in profile.allowedActions[name].orEmpty()
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    SuixingCheckbox(checked, { selected ->
                                        val values = if (selected) (profile.allowedActions[name].orEmpty() + action).distinct() else profile.allowedActions[name].orEmpty() - action
                                        onChange(profile.copy(allowedActions = profile.allowedActions + (name to values)))
                                    })
                                    Text(actionLabel(name, action), style = SettingsStyle.description)
                                }
                            }
                        }
                    }
                }
            }
        }
        Text("轮数预算", style = SettingsStyle.metadata)
        SegmentedPill(options = SubagentRoundModeOptions, selectedIndex = roundMode, onSelect = { index ->
            roundMode = index
            when (index) {
                0 -> onChange(profile.copy(maxToolRounds = null))
                1 -> onChange(profile.copy(maxToolRounds = 0))
                else -> {
                    val chosen = profile.maxToolRounds?.takeIf { it > 0 } ?: roundText.toIntOrNull()?.takeIf { it > 0 } ?: 20
                    roundText = chosen.toString()
                    onChange(profile.copy(maxToolRounds = chosen))
                }
            }
        })
        if (roundMode == 2) CompactOutlinedTextField(roundText, { next ->
            val filtered = next.filter(Char::isDigit).take(4)
            roundText = filtered
            val parsed = filtered.toIntOrNull()?.takeIf { it > 0 } ?: -1
            onChange(profile.copy(maxToolRounds = parsed))
        }, label = { Text("最多工具轮数") }, placeholder = { Text("例如：20") }, singleLine = true, keyboardOptions = SubagentNumberKeyboardOptions, modifier = SubagentFillWidthModifier)
        CompactOutlinedTextField(timeoutText, { next ->
            val filtered = next.filter(Char::isDigit).take(4)
            timeoutText = filtered
            onChange(profile.copy(timeoutSeconds = filtered.toIntOrNull() ?: 0))
        }, label = { Text("最长运行时间（秒，0不限时）") }, placeholder = { Text("0 表示不限时，如 120") }, singleLine = true,
            keyboardOptions = SubagentNumberKeyboardOptions, modifier = SubagentFillWidthModifier)
        CompactOutlinedTextField(profile.extraInstructions, { onChange(profile.copy(extraInstructions = it)) },
            label = { Text("补充要求（可选）") }, placeholder = { Text("例如：只读代码，输出简洁结论") }, minLines = 2, maxLines = 5, modifier = SubagentFillWidthModifier)
    }
}

private fun ToolSpec.actionValues(): List<String> {
    val properties = parameters["properties"] as? JsonObject ?: return emptyList()
    val action = properties["action"] as? JsonObject ?: return emptyList()
    return (action["enum"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}

private fun actionLabel(tool: String, action: String): String = if (tool == "ui_virtual_screen") when (action) {
    "status" -> "查询状态"; "open" -> "开启"; "preview" -> "预览"; "close" -> "关闭"; "screenshot" -> "截图"; "open_app" -> "打开应用"; else -> action
} else action

@Composable
private fun ProfileChoiceRow(title: String, selectedId: String, selected: String, choices: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var menu by remember(title) { mutableStateOf(false) }
    val anchorWidthPx = remember { IntArray(1) }
    val density = LocalDensity.current
    Box(Modifier.fillMaxWidth().onSizeChanged { anchorWidthPx[0] = it.width }) {
        SettingRow(title = title, subtitle = selected, onClick = { menu = true }, control = { RowChevron() })
        ActionMenu(expanded = menu, onDismissRequest = { menu = false },
            anchorWidth = with(density) { anchorWidthPx[0].toDp() }, modifier = Modifier.heightIn(max = 300.dp)) {
            choices.forEach { (id, label) ->
                ActionMenuItem(text = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) }, selected = selectedId == id,
                    onClick = { menu = false; onPick(id) })
            }
        }
    }
}

private val ProfileCardPadding = PaddingValues(vertical = SettingsStyle.CardPadding)
private val ProfileRowPadding = PaddingValues(horizontal = SettingsStyle.CardPadding)
private val SubagentActionIconModifier = Modifier.size(18.dp)

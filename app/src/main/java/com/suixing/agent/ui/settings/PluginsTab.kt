package com.suixing.agent.ui.settings

import android.content.ClipData
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.plugins.EnvDecl
import com.suixing.agent.plugins.InstallResult
import com.suixing.agent.plugins.PluginEntry
import com.suixing.agent.plugins.PluginLevel
import com.suixing.agent.plugins.PluginRuntime
import com.suixing.agent.plugins.PluginSpec
import com.suixing.agent.plugins.Severity
import com.suixing.agent.plugins.ToolDecl
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.DefaultListCacheWindow
import com.suixing.agent.ui.components.EmptyState
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.settingsPagePadding
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.Tone
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val PluginListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val PluginListSpacing = Arrangement.spacedBy(10.dp)
private val PluginFillWidthModifier = Modifier.fillMaxWidth()
private val PluginActionButtonModifier = Modifier.height(34.dp)
private val PluginActionIconModifier = Modifier.size(15.dp)
private val PluginActionGapModifier = Modifier.width(5.dp)
private val PluginActionRowSpacing = Arrangement.spacedBy(8.dp)
private val PluginEmptyPaddingModifier = Modifier.padding(top = 8.dp)
private val PluginActionButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
private val PluginDetailButtonPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
private val PluginDetailsVerticalScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 420.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val PluginBadgeSpacing = Arrangement.spacedBy(6.dp)
private val PluginTemplateTypes = listOf("HTTP 接口", "Shell 命令")
private val PluginTestJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Imperative command bridge so the top bar can trigger plugin actions without duplicating launchers. */
@Stable
internal class PluginPageController {
    var refreshTick by mutableIntStateOf(0)
        private set
    var pickZipTick by mutableIntStateOf(0)
        private set
    var urlDialogOpen by mutableStateOf(false)
    var templateDialogOpen by mutableStateOf(false)
    var traceDialogOpen by mutableStateOf(false)
    var replaceMode by mutableStateOf(false)

    fun refresh() {
        refreshTick++
    }

    fun pickLocalZip(replace: Boolean = false) {
        replaceMode = replace
        pickZipTick++
    }
}

@Composable
internal fun rememberPluginPageController(): PluginPageController = remember { PluginPageController() }

/**
 * Full-featured plugin management list (LazyColumn).
 * Supports local `.zip`/`.sapkg` install & overwrite-update, URL install, in-app template creation,
 * full required+optional env editing, live tool test-run, clean zip export, and trace log viewer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginsSection(
    onNotify: (String) -> Unit,
    controller: PluginPageController = rememberPluginPageController(),
    listModifier: Modifier = Modifier.fillMaxSize(),
    contentPadding: PaddingValues = settingsPagePadding(),
    listState: LazyListState = rememberLazyListState(),
    header: (@Composable () -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var entries by remember { mutableStateOf<List<PluginEntry>>(emptyList()) }
    var missingEnvById by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<PluginSpec?>(null) }
    var uninstalling by remember { mutableStateOf<PluginSpec?>(null) }
    var pending by remember { mutableStateOf<InstallResult?>(null) }
    var pendingWasReplace by remember { mutableStateOf(false) }
    var envFor by remember { mutableStateOf<PluginSpec?>(null) }
    var testingTool by remember { mutableStateOf<Pair<PluginSpec, ToolDecl>?>(null) }
    var exportingPluginId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(controller.refreshTick) {
        val list = runCatching { Core.plugins.list() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        val missing = withContext(Dispatchers.IO) {
            val map = LinkedHashMap<String, Int>(list.size)
            for (entry in list) {
                val count = runCatching { Core.plugins.missingRequiredEnv(entry.id).size }.getOrDefault(0)
                if (count > 0) map[entry.id] = count
            }
            map
        }
        entries = list
        missingEnvById = missing
        loaded = true
    }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val replace = controller.replaceMode
        scope.launch {
            val staged = withContext(Dispatchers.IO) {
                runCatching {
                    val target = File(context.cacheDir, "plugin-import-${System.currentTimeMillis()}.zip")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    } ?: return@runCatching null
                    target
                }.getOrNull()
            }
            if (staged == null) {
                onNotify("读不到这个文件")
                return@launch
            }
            val result = runCatching {
                Core.plugins.install(
                    fromZip = staged,
                    builtinToolNames = Core.tools.names().toSet(),
                    replaceExisting = replace,
                )
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                withContext(Dispatchers.IO) { runCatching { staged.delete() } }
                onNotify("导入失败：${error.message ?: error.javaClass.simpleName}")
                return@launch
            }
            withContext(Dispatchers.IO) { runCatching { staged.delete() } }
            pendingWasReplace = replace
            pending = result
        }
    }

    val zipExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val id = exportingPluginId
        exportingPluginId = null
        if (uri == null || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        Core.plugins.exportZip(id, out)
                    } ?: error("无法写入目标文件")
                }
            }
            result.onSuccess { count -> onNotify("已导出插件包（$count 个文件，不含密钥）") }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    onNotify("导出失败：${err.message ?: err.javaClass.simpleName}")
                }
        }
    }

    LaunchedEffect(controller.pickZipTick) {
        if (controller.pickZipTick > 0) {
            zipPicker.launch(arrayOf("*/*"))
        }
    }

    val enabledCount = remember(entries) { entries.count { it.state.enabled } }
    val pluginRootPath = remember(context) { File(context.filesDir, "plugins").absolutePath }
    val filteredEntries = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) entries else entries.filter { entry ->
            val spec = entry.spec
            entry.id.contains(q, ignoreCase = true) ||
                spec?.displayName?.zh?.contains(q, ignoreCase = true) == true ||
                spec?.description?.zh?.contains(q, ignoreCase = true) == true ||
                spec?.tools?.any { it.name.contains(q, ignoreCase = true) } == true
        }
    }
    val onPickLocalZip = remember(controller) { { controller.pickLocalZip(replace = false) } }
    val onOpenUrlDialog = remember(controller) { { controller.urlDialogOpen = true } }
    val onOpenTemplateDialog = remember(controller) { { controller.templateDialogOpen = true } }
    val onOpenTraceDialog = remember(controller) { { controller.traceDialogOpen = true } }

    LazyColumn(
        state = listState,
        modifier = listModifier.then(PluginListFrameRateModifier),
        contentPadding = contentPadding,
        verticalArrangement = PluginListSpacing,
        cacheWindow = DefaultListCacheWindow,
    ) {
        if (header != null) {
            item(key = "plugins-header", contentType = "tabs-header") { header() }
        }
        item(key = "plugins-summary", contentType = "plugins-summary") {
            SuixingCard {
                Row(
                    modifier = PluginFillWidthModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (entries.isEmpty()) "插件扩展" else "已安装 ${entries.size} 个 · 已启用 $enabledCount 个",
                            style = SettingsStyle.cardTitle,
                        )
                        Spacer(SettingsStyle.SubtitleSpacerModifier)
                        Text(
                            text = "支持 HTTP / Shell 工具、前置 Hook 拦截与上下文注入，密钥经 Keystore 加密独立存储。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    modifier = PluginFillWidthModifier,
                    horizontalArrangement = PluginActionRowSpacing,
                    verticalArrangement = PluginActionRowSpacing,
                ) {
                    SuixingOutlinedButton(
                        onClick = onPickLocalZip,
                        modifier = PluginActionButtonModifier,
                        contentPadding = PluginActionButtonPadding,
                    ) {
                        Icon(suixingIcon(R.drawable.ic_plus), null, modifier = PluginActionIconModifier)
                        Spacer(PluginActionGapModifier)
                        Text("安装本地包", style = SettingsStyle.metadata)
                    }
                    SuixingOutlinedButton(
                        onClick = onOpenUrlDialog,
                        modifier = PluginActionButtonModifier,
                        contentPadding = PluginActionButtonPadding,
                    ) {
                        Icon(suixingIcon(R.drawable.ic_download), null, modifier = PluginActionIconModifier)
                        Spacer(PluginActionGapModifier)
                        Text("链接导入", style = SettingsStyle.metadata)
                    }
                    SuixingOutlinedButton(
                        onClick = onOpenTemplateDialog,
                        modifier = PluginActionButtonModifier,
                        contentPadding = PluginActionButtonPadding,
                    ) {
                        Icon(suixingIcon(R.drawable.ic_wrench), null, modifier = PluginActionIconModifier)
                        Spacer(PluginActionGapModifier)
                        Text("新建模板", style = SettingsStyle.metadata)
                    }
                    SuixingOutlinedButton(
                        onClick = onOpenTraceDialog,
                        modifier = PluginActionButtonModifier,
                        contentPadding = PluginActionButtonPadding,
                    ) {
                        Icon(suixingIcon(R.drawable.ic_file_text), null, modifier = PluginActionIconModifier)
                        Spacer(PluginActionGapModifier)
                        Text("运行日志", style = SettingsStyle.metadata)
                    }
                }
            }
        }

        if (entries.size >= 4 || query.isNotBlank()) {
            item(key = "plugins-search", contentType = "plugins-search") {
                OutlinedTextField(
                    textStyle = SettingsStyle.fieldText,
                    value = query,
                    onValueChange = { query = it },
                    modifier = PluginFillWidthModifier,
                    singleLine = true,
                    label = { Text("搜索插件") },
                    placeholder = { Text("按名称、ID 或工具名过滤") },
                )
            }
        }

        if (entries.isEmpty()) {
            if (loaded) {
                item(key = "plugins-empty", contentType = "plugins-empty") {
                    EmptyState(
                        title = "还没有安装插件",
                        subtitle = "可以从本地选择 .zip / .sapkg 安装、从链接下载，或点「新建模板」在手机上直接生成一个 HTTP/Shell 插件。\n\n" +
                            "目录：$pluginRootPath\n" +
                            "命名规则：id 小写字母开头，只含小写字母/数字/横杠且 ≤32 字；工具名可含下划线。",
                        modifier = PluginEmptyPaddingModifier,
                    )
                }
            }
        } else if (filteredEntries.isEmpty()) {
            item(key = "plugins-no-match", contentType = "plugins-empty") {
                EmptyState(
                    title = "没有匹配的插件",
                    subtitle = "试试换一个插件名、ID 或工具关键字。",
                    modifier = PluginEmptyPaddingModifier,
                )
            }
        } else {
            items(filteredEntries, key = { it.id }, contentType = { "plugin-row" }) { entry ->
                val missingCount = missingEnvById[entry.id] ?: 0
                val onOpenEntry = remember(entry.id, scope) {
                    {
                        scope.launch { detail = Core.plugins.readSpec(entry.id) }
                        Unit
                    }
                }
                val onToggleEntry = remember(entry.id, scope, onNotify) {
                    { wanted: Boolean ->
                        scope.launch {
                            if (wanted) {
                                val missing = Core.plugins.missingRequiredEnv(entry.id)
                                if (missing.isNotEmpty()) {
                                    onNotify("还缺 ${missing.size} 个必填配置，先填写")
                                    envFor = Core.plugins.readSpec(entry.id)
                                    return@launch
                                }
                            }
                            Core.plugins.setEnabled(entry.id, wanted)
                            controller.refresh()
                        }
                        Unit
                    }
                }
                val onQuickEnv = remember(entry.id, scope) {
                    {
                        scope.launch { envFor = Core.plugins.readSpec(entry.id) }
                        Unit
                    }
                }
                PluginRow(
                    entry = entry,
                    missingEnvCount = missingCount,
                    onOpen = onOpenEntry,
                    onToggle = onToggleEntry,
                    onOpenEnv = onQuickEnv,
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }

    detail?.let { spec ->
        val current = entries.firstOrNull { it.id == spec.id }
        PluginDetailDialog(
            spec = spec,
            enabled = current?.state?.enabled == true,
            dir = current?.dir?.absolutePath.orEmpty(),
            onDismiss = { detail = null },
            onFillEnv = { envFor = spec },
            onTestTool = { tool -> testingTool = spec to tool },
            onUpdateZip = {
                detail = null
                controller.pickLocalZip(replace = true)
            },
            onExportZip = {
                exportingPluginId = spec.id
                zipExporter.launch("${spec.id}.zip")
            },
            onUninstall = {
                detail = null
                uninstalling = spec
            },
            onToggle = { wanted ->
                scope.launch {
                    if (wanted && Core.plugins.missingRequiredEnv(spec.id).isNotEmpty()) {
                        envFor = spec
                        return@launch
                    }
                    Core.plugins.setEnabled(spec.id, wanted)
                    detail = null
                    controller.refresh()
                }
            },
        )
    }

    uninstalling?.let { target ->
        SuixingDialog(
            onDismissRequest = { uninstalling = null },
            title = { Text("卸载插件？") },
            text = { Text("将删除「${target.displayName.zh}」（${target.id}）及其本地文件与配置，此操作不可撤销。") },
            confirmButton = { dialog ->
                SuixingTextButton(onClick = {
                    dialog.closeThen {
                        uninstalling = null
                        scope.launch {
                            runCatching { Core.plugins.uninstall(target.id) }
                                .onFailure { err ->
                                    if (err is CancellationException) throw err
                                    onNotify("卸载失败：${err.message ?: err.javaClass.simpleName}")
                                }
                                .onSuccess {
                                    controller.refresh()
                                    onNotify("已卸载 ${target.displayName.zh}")
                                }
                        }
                    }
                }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen { uninstalling = null } }) { Text("取消") }
            },
        )
    }

    pending?.let { result ->
        InstallConfirmDialog(
            result = result,
            isUpdate = pendingWasReplace,
            onCancel = {
                scope.launch {
                    if (!pendingWasReplace) {
                        result.spec?.let { Core.plugins.uninstall(it.id, wipe = true) }
                    }
                    pending = null
                    controller.refresh()
                }
            },
            onConfirm = {
                scope.launch {
                    result.spec?.let { Core.plugins.confirmInstall(it.id) }
                    pending = null
                    controller.refresh()
                    val action = if (pendingWasReplace) "已更新" else "已安装"
                    onNotify("$action ${result.summary?.displayName?.zh ?: "插件"}")
                }
            },
        )
    }

    envFor?.let { spec ->
        EnvDialog(
            spec = spec,
            onDismiss = { envFor = null },
            onSave = { values ->
                scope.launch {
                    val outcome = runCatching { Core.plugins.setEnvValues(spec.id, values) }
                        .onFailure { if (it is CancellationException) throw it }
                    if (outcome.isSuccess) {
                        envFor = null
                        controller.refresh()
                        onNotify("已保存插件配置")
                    } else {
                        onNotify("安全存储不可用，插件配置未保存")
                    }
                }
            },
        )
    }

    testingTool?.let { (spec, tool) ->
        PluginToolTestDialog(
            spec = spec,
            tool = tool,
            onDismiss = { testingTool = null },
        )
    }

    if (controller.urlDialogOpen) {
        PluginUrlImportDialog(
            onDismiss = { controller.urlDialogOpen = false },
            onInstall = { url, replace ->
                controller.urlDialogOpen = false
                scope.launch {
                    onNotify("正在下载插件包…")
                    val result = runCatching {
                        Core.plugins.installFromUrl(
                            url = url,
                            cacheDir = context.cacheDir,
                            builtinToolNames = Core.tools.names().toSet(),
                            replaceExisting = replace,
                        )
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        onNotify("下载失败：${err.message ?: err.javaClass.simpleName}")
                        return@launch
                    }
                    pendingWasReplace = replace
                    pending = result
                }
            },
        )
    }

    if (controller.templateDialogOpen) {
        PluginTemplateCreateDialog(
            onDismiss = { controller.templateDialogOpen = false },
            onCreate = { id, title, desc, execType, toolName, template ->
                controller.templateDialogOpen = false
                scope.launch {
                    val result = runCatching {
                        Core.plugins.createTemplatePlugin(
                            id = id,
                            displayName = title,
                            description = desc,
                            execType = execType,
                            toolName = toolName,
                            templateValue = template,
                            builtinToolNames = Core.tools.names().toSet(),
                        )
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        onNotify("创建失败：${err.message ?: err.javaClass.simpleName}")
                        return@launch
                    }
                    pendingWasReplace = false
                    pending = result
                }
            },
        )
    }

    if (controller.traceDialogOpen) {
        PluginTraceDialog(
            onDismiss = { controller.traceDialogOpen = false },
            onNotify = onNotify,
        )
    }
}

/** Backwards-compatible entry kept for any caller embedding the plugin store directly. */
@Composable
fun PluginsTab(onNotify: (String) -> Unit) {
    PluginsSection(onNotify = onNotify)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginRow(
    entry: PluginEntry,
    missingEnvCount: Int,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onOpenEnv: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spec = entry.spec
    val subtitle = remember(spec?.version, spec?.author) {
        listOfNotNull(
            spec?.version?.let { "v$it" },
            spec?.author?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
    }
    val capabilitySummary = remember(spec) {
        if (spec == null) "" else buildList {
            if (spec.tools.isNotEmpty()) add("${spec.tools.size} 个工具")
            if (spec.hooks.isNotEmpty()) add("${spec.hooks.size} 个 Hook")
            if (spec.context.isNotEmpty()) add("${spec.context.size} 条上下文")
            if (spec.env.isNotEmpty()) add("${spec.env.size} 项 env")
        }.joinToString(" · ")
    }
    SuixingCard(modifier = modifier, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = spec?.displayName?.zh ?: entry.id,
                    style = SettingsStyle.sectionTitle,
                )
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = subtitle.ifBlank { entry.id },
                    style = SettingsStyle.badge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            entry.level?.let { LevelBadge(it) }
            Spacer(Modifier.width(6.dp))
            RiskBadge(spec)
            Spacer(Modifier.width(10.dp))
            SettingsSwitch(checked = entry.state.enabled, onCheckedChange = onToggle)
        }
        if (capabilitySummary.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = capabilitySummary,
                style = SettingsStyle.badge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (missingEnvCount > 0) {
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = PluginBadgeSpacing, verticalArrangement = PluginBadgeSpacing) {
                StatusPill(text = "缺 $missingEnvCount 项必填配置", tone = Tone.WARN)
            }
        }
        if (entry.issues.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            entry.issues.take(2).forEach { issue ->
                Text(
                    text = "${issue.code}: ${issue.message}",
                    style = SettingsStyle.badge,
                    color = if (issue.severity == Severity.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        SuixingHorizontalDivider()
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = PluginFillWidthModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = entry.id,
                style = SettingsStyle.badge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (spec?.env?.isNotEmpty() == true) {
                SuixingTextButton(
                    onClick = onOpenEnv,
                    contentPadding = PluginDetailButtonPadding,
                ) { Text("配置") }
            }
            SuixingTextButton(
                onClick = onOpen,
                contentPadding = PluginDetailButtonPadding,
            ) { Text("详情") }
        }
    }
}

@Composable
private fun LevelBadge(level: PluginLevel) {
    val tone = when (level) {
        PluginLevel.L1, PluginLevel.L2 -> Tone.OK
        PluginLevel.L3, PluginLevel.L4 -> Tone.WARN
    }
    StatusPill(text = level.name, tone = tone)
}

@Composable
private fun RiskBadge(spec: PluginSpec?) {
    val risk = spec?.tools?.firstOrNull()?.risk
    if (risk.isNullOrBlank()) return
    StatusPill(
        text = risk,
        tone = if (risk == "read" || risk == "low" || risk == "network") Tone.OK else Tone.WARN,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginDetailDialog(
    spec: PluginSpec,
    enabled: Boolean,
    dir: String,
    onDismiss: () -> Unit,
    onFillEnv: () -> Unit,
    onTestTool: (ToolDecl) -> Unit,
    onUpdateZip: () -> Unit,
    onExportZip: () -> Unit,
    onUninstall: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    var env by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    val context = LocalContext.current
    val baseDescStyle = SettingsStyle.description
    val monoDescStyle = remember(baseDescStyle) { baseDescStyle.copy(fontFamily = FontFamily.Monospace) }
    LaunchedEffect(spec.id) {
        env = runCatching { Core.plugins.env(spec.id) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyMap())
    }
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text(spec.displayName.zh) },
        text = {
            SelectionContainer {
                Column(pluginDetailsScrollModifier()) {
                    Text(spec.description.zh, style = baseDescStyle)
                    if (dir.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Text("目录", style = SettingsStyle.sectionTitle)
                        Text(
                            text = dir,
                            style = monoDescStyle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable {
                                clipboardScope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("plugin_dir", dir)))
                                }
                                Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                    spec.tools.forEach { tool ->
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = PluginFillWidthModifier,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "工具 ${spec.id}_${tool.name}（${tool.risk ?: "low"}）",
                                style = SettingsStyle.sectionTitle,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            SuixingTextButton(
                                onClick = { onTestTool(tool) },
                                contentPadding = PluginDetailButtonPadding,
                            ) { Text("试跑") }
                        }
                        if (tool.description.isNotBlank()) {
                            Text(tool.description, style = baseDescStyle)
                        }
                        val template = tool.exec.command ?: tool.exec.url ?: tool.exec.type
                        Text(
                            text = template,
                            style = monoDescStyle,
                        )
                    }
                    if (spec.hooks.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("Hooks", style = SettingsStyle.sectionTitle)
                        spec.hooks.forEach { hook ->
                            Text(
                                text = "${hook.on} → ${hook.action}" +
                                    (hook.`when`.tool?.let { "（工具 $it）" } ?: "") +
                                    (hook.message?.let { "：$it" } ?: ""),
                                style = SettingsStyle.description,
                            )
                        }
                    }
                    if (spec.context.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("注入的上下文", style = SettingsStyle.sectionTitle)
                        spec.context.forEach { block ->
                            Text(block.content, style = SettingsStyle.description)
                        }
                    }
                    if (spec.env.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("环境变量（env）", style = SettingsStyle.sectionTitle)
                        spec.env.forEach { decl ->
                            val value = env[decl.name]
                            val shown = when {
                                !value.isNullOrEmpty() -> if (decl.secret) "••••••（已保存）" else value
                                !decl.defaultValue.isNullOrEmpty() ->
                                    if (decl.secret) "••••••（默认值）" else "${decl.defaultValue}（默认值）"
                                else -> "（未填）"
                            }
                            Text(
                                text = decl.name + (if (decl.required) "（必填）" else "（选填）") + " = " + shown,
                                style = SettingsStyle.description,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = PluginActionRowSpacing,
                        verticalArrangement = PluginActionRowSpacing,
                    ) {
                        if (spec.env.isNotEmpty()) {
                            SuixingOutlinedButton(
                                onClick = onFillEnv,
                                modifier = PluginActionButtonModifier,
                                contentPadding = PluginActionButtonPadding,
                            ) { Text("配置 env", style = SettingsStyle.metadata) }
                        }
                        SuixingOutlinedButton(
                            onClick = onUpdateZip,
                            modifier = PluginActionButtonModifier,
                            contentPadding = PluginActionButtonPadding,
                        ) { Text("覆盖更新", style = SettingsStyle.metadata) }
                        SuixingOutlinedButton(
                            onClick = onExportZip,
                            modifier = PluginActionButtonModifier,
                            contentPadding = PluginActionButtonPadding,
                        ) { Text("导出 zip", style = SettingsStyle.metadata) }
                    }
                }
            }
        },
        confirmButton = {
            if (enabled) {
                SuixingTextButton(onClick = { onToggle(false) }) { Text("停用") }
            } else {
                SuixingTextButton(onClick = { onToggle(true) }) { Text("启用") }
            }
        },
        dismissButton = { scope ->
            Row {
                SuixingTextButton(onClick = { scope.closeThen(onUninstall) }) {
                    Text("卸载", color = MaterialTheme.colorScheme.error)
                }
                SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("关闭") }
            }
        },
    )
}

@Composable
private fun InstallConfirmDialog(
    result: InstallResult,
    isUpdate: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val summary = result.summary
    val baseDescStyle = SettingsStyle.description
    val monoDescStyle = remember(baseDescStyle) { baseDescStyle.copy(fontFamily = FontFamily.Monospace) }
    SuixingDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                when {
                    !result.ok -> "这个包不能安装"
                    isUpdate -> "确认覆盖更新"
                    else -> "确认安装"
                },
            )
        },
        text = {
            SelectionContainer {
                Column(pluginDetailsScrollModifier()) {
                    Text(
                        text = summary?.displayName?.zh ?: "（读不出名字）",
                        style = SettingsStyle.sectionTitle,
                    )
                    Text(
                        text = listOfNotNull(
                            summary?.id,
                            summary?.version?.let { "v$it" },
                            result.level?.name,
                            summary?.risk,
                        ).joinToString(" · "),
                        style = SettingsStyle.badge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (isUpdate && result.ok) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "覆盖更新会保留你已保存的加密 env 配置和当前启用状态。",
                            style = SettingsStyle.badge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (result.execTemplates.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("会执行的内容", style = SettingsStyle.sectionTitle)
                        result.execTemplates.forEach { template ->
                            Text(
                                text = template,
                                style = monoDescStyle,
                            )
                        }
                    }
                    if (result.issues.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        result.issues.forEach { issue ->
                            Text(
                                text = "[${issue.severity.name}] ${issue.code}: ${issue.message}",
                                style = SettingsStyle.badge,
                                color = if (issue.severity == Severity.ERROR) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(onClick = { scope.closeThen(onConfirm) }, enabled = result.ok) {
                Text(if (isUpdate) "更新" else "安装")
            }
        },
        dismissButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onCancel) }) { Text("取消") } },
    )
}

@Composable
private fun pluginDetailsScrollModifier(): Modifier {
    val scroll = rememberScrollState()
    return PluginDetailsVerticalScrollModifier.verticalScroll(scroll)
}

/** Edits all declared env variables (required and optional), preserving existing secrets when left untouched. */
@Composable
private fun EnvDialog(
    spec: PluginSpec,
    onDismiss: () -> Unit,
    onSave: (Map<String, String>) -> Unit,
) {
    val fields = remember(spec.id) { spec.env }
    var existing by remember(spec.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var values by remember(spec.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loaded by remember(spec.id) { mutableStateOf(false) }

    LaunchedEffect(spec.id) {
        val current = runCatching { Core.plugins.env(spec.id) }.getOrDefault(emptyMap())
        existing = current
        values = fields.associate { decl ->
            val saved = current[decl.name].orEmpty()
            decl.name to when {
                decl.secret -> "" // Secret fields stay blank unless user types a replacement.
                saved.isNotEmpty() -> saved
                else -> decl.defaultValue.orEmpty()
            }
        }
        loaded = true
    }

    val requiredSatisfied = remember(fields, values, existing) {
        fields.filter { it.required }.all { decl ->
            val typed = values[decl.name].orEmpty()
            typed.isNotBlank() || !existing[decl.name].isNullOrEmpty() || !decl.defaultValue.isNullOrEmpty()
        }
    }

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置 ${spec.displayName.zh}") },
        text = {
            Column(
                modifier = PluginDetailsVerticalScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!loaded) {
                    Text("正在读取已保存配置…", style = SettingsStyle.description)
                } else {
                    fields.forEach { decl: EnvDecl ->
                        val hasExistingSecret = decl.secret && !existing[decl.name].isNullOrEmpty()
                        OutlinedTextField(
                            value = values[decl.name].orEmpty(),
                            onValueChange = { next -> values = values + (decl.name to next) },
                            label = {
                                Text(decl.name + if (decl.required) "（必填）" else "（选填）")
                            },
                            placeholder = {
                                Text(
                                    when {
                                        hasExistingSecret -> "已保存密钥，留空保持不变"
                                        !decl.defaultValue.isNullOrEmpty() -> "默认：${if (decl.secret) "••••••" else decl.defaultValue}"
                                        else -> "输入 ${decl.name}"
                                    },
                                )
                            },
                            supportingText = decl.description?.let { { Text(it) } },
                            visualTransformation = if (decl.secret) PasswordVisualTransformation() else VisualTransformation.None,
                            singleLine = true,
                            modifier = PluginFillWidthModifier,
                        )
                    }
                }
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(
                onClick = {
                    val updates = LinkedHashMap<String, String>()
                    for (decl in fields) {
                        val typed = values[decl.name].orEmpty()
                        if (decl.secret) {
                            if (typed.isNotEmpty()) updates[decl.name] = typed
                        } else {
                            updates[decl.name] = typed
                        }
                    }
                    scope.closeThen { onSave(updates) }
                },
                enabled = loaded && requiredSatisfied,
            ) { Text("保存") }
        },
        dismissButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("取消") } },
    )
}

@Composable
private fun PluginToolTestDialog(
    spec: PluginSpec,
    tool: ToolDecl,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val baseBadgeStyle = SettingsStyle.badge
    val monoBadgeStyle = remember(baseBadgeStyle) { baseBadgeStyle.copy(fontFamily = FontFamily.Monospace) }
    val defaultArgs = remember(tool) { buildDefaultArgsJson(tool) }
    var argsText by remember(tool) { mutableStateOf(defaultArgs) }
    var running by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var lastOk by remember { mutableStateOf<Boolean?>(null) }

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("试跑 ${spec.id}_${tool.name}") },
        text = {
            Column(
                modifier = PluginDetailsVerticalScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "输入 JSON 参数并直接执行一次插件工具（走完整 env 注入与输出裁剪）：",
                    style = baseBadgeStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = argsText,
                    onValueChange = { argsText = it },
                    label = { Text("参数 JSON") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = PluginFillWidthModifier,
                )
                if (running) {
                    Text("正在执行…", style = SettingsStyle.description, color = MaterialTheme.colorScheme.primary)
                }
                output?.let { text ->
                    Row(
                        modifier = PluginFillWidthModifier,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (lastOk == true) "执行成功" else "执行失败",
                            style = SettingsStyle.sectionTitle,
                            color = if (lastOk == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        SuixingTextButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("plugin_tool_output", text)))
                                }
                                Toast.makeText(context, "已复制结果", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PluginDetailButtonPadding,
                        ) { Text("复制结果") }
                    }
                    SelectionContainer {
                        Text(
                            text = text,
                            style = monoBadgeStyle,
                        )
                    }
                }
            }
        },
        confirmButton = {
            SuixingTextButton(
                enabled = !running,
                onClick = {
                    val parsed = runCatching {
                        val raw = argsText.trim().ifBlank { "{}" }
                        PluginTestJson.parseToJsonElement(raw) as? JsonObject
                    }.getOrNull()
                    if (parsed == null) {
                        lastOk = false
                        output = "参数必须是合法 JSON 对象，例如 {\"query\":\"test\"}"
                        return@SuixingTextButton
                    }
                    running = true
                    output = null
                    scope.launch {
                        val started = System.currentTimeMillis()
                        val result = withContext(Dispatchers.IO) {
                            runCatching { PluginRuntime.execute(spec, tool, parsed) }
                                .getOrElse { err ->
                                    if (err is CancellationException) throw err
                                    com.suixing.agent.tools.ToolResult.failure(err.message ?: err.javaClass.simpleName)
                                }
                        }
                        val ms = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                        lastOk = result.ok
                        output = "(${ms}ms)\n${result.output}"
                        running = false
                    }
                },
            ) { Text(if (running) "执行中…" else "运行") }
        },
        dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("关闭") } },
    )
}

private fun buildDefaultArgsJson(tool: ToolDecl): String {
    val props = tool.parameters?.get("properties") as? JsonObject ?: return "{}"
    if (props.isEmpty()) return "{}"
    val sample = buildJsonObject {
        for (key in props.keys) {
            put(key, "")
        }
    }
    return sample.toString()
}

@Composable
private fun PluginUrlImportDialog(
    onDismiss: () -> Unit,
    onInstall: (url: String, replaceExisting: Boolean) -> Unit,
) {
    var url by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf(false) }

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("从链接安装插件") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "输入插件压缩包（.zip / .sapkg，≤8 MB）的直链，下载后仍会进入完整白盒校验与确认流程。",
                    style = SettingsStyle.badge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("插件包 URL") },
                    placeholder = { Text("https://example.com/my-plugin.zip") },
                    singleLine = true,
                    modifier = PluginFillWidthModifier,
                )
                Row(
                    modifier = PluginFillWidthModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "覆盖更新同名插件（保留 env）",
                        style = SettingsStyle.description,
                        modifier = Modifier.weight(1f),
                    )
                    SettingsSwitch(checked = replace, onCheckedChange = { replace = it })
                }
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(
                enabled = url.trim().startsWith("http://", ignoreCase = true) ||
                    url.trim().startsWith("https://", ignoreCase = true),
                onClick = { scope.closeThen { onInstall(url.trim(), replace) } },
            ) { Text("下载并校验") }
        },
        dismissButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("取消") } },
    )
}

@Composable
private fun PluginTemplateCreateDialog(
    onDismiss: () -> Unit,
    onCreate: (id: String, title: String, desc: String, execType: String, toolName: String, template: String) -> Unit,
) {
    var typeIndex by remember { mutableIntStateOf(0) }
    var id by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var toolName by remember { mutableStateOf("run") }
    var template by remember { mutableStateOf("https://httpbin.org/get?q={{query}}") }

    val execType = if (typeIndex == 0) "http" else "shell"
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建模板插件") },
        text = {
            Column(
                modifier = PluginDetailsVerticalScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SegmentedPill(
                    options = PluginTemplateTypes,
                    selectedIndex = typeIndex,
                    onSelect = { next ->
                        typeIndex = next
                        if (next == 0 && !template.startsWith("http")) {
                            template = "https://httpbin.org/get?q={{query}}"
                        } else if (next == 1 && template.startsWith("http")) {
                            template = "printf '%s\\n' '{{query}}'"
                        }
                    },
                )
                OutlinedTextField(
                    value = id,
                    onValueChange = { id = it.lowercase() },
                    label = { Text("插件 ID（必填）") },
                    placeholder = { Text("例如 weather-check（小写字母/数字/横杠）") },
                    singleLine = true,
                    modifier = PluginFillWidthModifier,
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("显示名称") },
                    placeholder = { Text("例如 天气查询") },
                    singleLine = true,
                    modifier = PluginFillWidthModifier,
                )
                OutlinedTextField(
                    value = toolName,
                    onValueChange = { toolName = it.lowercase() },
                    label = { Text("工具名（注册为 <id>_<工具名>）") },
                    placeholder = { Text("例如 query") },
                    singleLine = true,
                    modifier = PluginFillWidthModifier,
                )
                OutlinedTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    label = { Text("功能描述") },
                    placeholder = { Text("给模型看的简短说明") },
                    singleLine = true,
                    modifier = PluginFillWidthModifier,
                )
                OutlinedTextField(
                    value = template,
                    onValueChange = { template = it },
                    label = { Text(if (typeIndex == 0) "请求 URL 模板" else "Shell 命令模板") },
                    supportingText = { Text("支持使用 {{query}} 引用参数，后续可在目录内编辑 manifest.json 扩展。") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = PluginFillWidthModifier,
                )
            }
        },
        confirmButton = { scope ->
            SuixingTextButton(
                enabled = id.trim().isNotEmpty() && toolName.trim().isNotEmpty() && template.trim().isNotEmpty(),
                onClick = {
                    scope.closeThen {
                        onCreate(id.trim(), title.trim(), desc.trim(), execType, toolName.trim(), template.trim())
                    }
                },
            ) { Text("生成并校验") }
        },
        dismissButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("取消") } },
    )
}

@Composable
private fun PluginTraceDialog(
    onDismiss: () -> Unit,
    onNotify: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val baseBadgeStyle = SettingsStyle.badge
    val monoBadgeStyle = remember(baseBadgeStyle) { baseBadgeStyle.copy(fontFamily = FontFamily.Monospace) }
    var logText by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(tick) {
        logText = Core.plugins.readTraceTail(8000)
    }

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件运行日志") },
        text = {
            Column(
                modifier = PluginDetailsVerticalScrollModifier
                    .verticalScroll(rememberScrollState())
                    .then(if (LocalUseMiuix.current) Modifier else Modifier.horizontalScroll(rememberScrollState())),
            ) {
                val text = logText
                when {
                    text == null -> Text("正在读取日志…", style = SettingsStyle.description)
                    text.isBlank() -> Text("暂无插件运行或报错记录。", style = SettingsStyle.description)
                    else -> SelectionContainer {
                        Text(
                            text = text,
                            style = monoBadgeStyle,
                        )
                    }
                }
            }
        },
        confirmButton = { dialog ->
            Row {
                if (!logText.isNullOrBlank()) {
                    SuixingTextButton(onClick = {
                        val content = logText.orEmpty()
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("plugin_trace", content)))
                            onNotify("已复制日志")
                        }
                    }) { Text("复制") }
                    SuixingTextButton(onClick = {
                        scope.launch {
                            Core.plugins.clearTrace()
                            tick++
                            onNotify("已清空插件日志")
                        }
                    }) { Text("清空") }
                }
                SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("关闭") }
            }
        },
    )
}

package com.suixing.agent.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.skills.Skill
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.pageTopBarActionGlyphDp
import com.suixing.agent.ui.components.settingsPagePadding
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.extension.SkillUrlImportDialog
import com.suixing.agent.ui.extension.SkillViewDialog
import com.suixing.agent.ui.extension.SkillsSection
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val PLUGINS_SKILLS_ROUTE = "settings/plugins-skills"

private val PluginsSkillsTabs = listOf("插件", "技能")
private val PluginsSkillsMenuIconModifier = Modifier.size(18.dp)
private val PluginsSkillsSnackbarModifier = Modifier.padding(bottom = 12.dp)

/**
 * Dedicated Settings sub-page elevating Plugins and Skills into a first-class two-tab workspace.
 */
@Composable
fun PluginsSkillsScreen(
    onBack: () -> Unit,
    initialTab: Int = 0,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, PluginsSkillsTabs.lastIndex)) }
    val pluginController = rememberPluginPageController()

    var pluginMenuOpen by remember { mutableStateOf(false) }
    var skillViewing by remember { mutableStateOf<Skill?>(null) }
    var skillDeleting by remember { mutableStateOf<Skill?>(null) }
    var skillImportMenu by remember { mutableStateOf(false) }
    var skillUrlImport by remember { mutableStateOf(false) }
    var skillRefresh by remember { mutableIntStateOf(0) }

    val notify: (String) -> Unit = remember(scope, snackbar) {
        { text: String ->
            scope.launch { snackbar.showSnackbar(text) }
        }
    }
    val onViewSkill: (Skill) -> Unit = remember { { skillViewing = it } }
    val onDeleteSkill: (Skill) -> Unit = remember { { skillDeleting = it } }
    val onToggleSkill: (Skill, Boolean) -> Unit = remember(scope, notify) {
        { skill: Skill, enabled: Boolean ->
            scope.launch {
                Core.skills.setEnabled(skill.id, enabled)
                skillRefresh++
                notify(if (enabled) "已启用 ${skill.name}" else "已停用 ${skill.name}")
            }
        }
    }

    val folderImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val count = runCatching { Core.skills.importTree(uri) }.getOrElse { error ->
                if (error is CancellationException) throw error
                snackbar.showSnackbar("导入失败：${error.message ?: error::class.java.simpleName}")
                return@launch
            }
            skillRefresh++
            snackbar.showSnackbar(
                if (count == 0) {
                    "没找到技能：需要含 SKILL.md 的文件夹，或一个 .md 文件"
                } else {
                    "已导入 $count 个技能，默认关闭，打开开关后生效"
                },
            )
        }
    }

    val fileImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val skill = runCatching { Core.skills.importFile(uri) }.getOrElse { error ->
                if (error is CancellationException) throw error
                snackbar.showSnackbar("导入失败：${error.message ?: error::class.java.simpleName}")
                return@launch
            }
            if (skill == null) {
                snackbar.showSnackbar("只能导入 .md 文件")
                return@launch
            }
            skillRefresh++
            snackbar.showSnackbar("已导入技能「${skill.name}」，默认关闭，打开开关后生效")
        }
    }

    val tabStates = remember { List(PluginsSkillsTabs.size) { LazyListState() } }
    val onSelectTab = remember(tabStates, scope) {
        { next: Int ->
            val switched = tab != next
            tab = next
            if (switched && tabStates[next].canScrollBackward) {
                scope.launch { tabStates[next].scrollToItem(0) }
            }
        }
    }
    val isContentScrolledProvider = remember(tabStates) { { tabStates[tab].canScrollBackward } }
    val tabStripHeader: @Composable () -> Unit = remember(tab, onSelectTab) {
        {
            SegmentedPill(
                options = PluginsSkillsTabs,
                selectedIndex = tab,
                onSelect = onSelectTab,
                role = Role.Tab,
            )
        }
    }

    PageBackdropScaffold(
        title = "插件与技能",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolledProvider,
        actions = {
            PageTopBarAction(
                icon = suixingIcon(R.drawable.ic_rotate_cw),
                contentDescription = "刷新",
                onClick = {
                    if (tab == 0) {
                        pluginController.refresh()
                        notify("已刷新插件列表")
                    } else {
                        skillRefresh++
                    }
                },
            )
            Box {
                PageTopBarAction(
                    icon = suixingIcon(if (tab == 0) R.drawable.ic_plus else R.drawable.ic_download),
                    contentDescription = if (tab == 0) "插件操作" else "导入技能",
                    glyphSize = if (!LocalUseMiuix.current && tab == 1) {
                        20.dp
                    } else {
                        pageTopBarActionGlyphDp(LocalUseMiuix.current).dp
                    },
                    onClick = {
                        if (tab == 0) {
                            pluginMenuOpen = true
                        } else {
                            skillImportMenu = true
                        }
                    },
                )
                ActionMenu(
                    expanded = pluginMenuOpen,
                    onDismissRequest = { pluginMenuOpen = false },
                ) {
                    ActionMenuItem(
                        text = { Text("安装本地包（.zip / .sapkg）") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_plus), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            pluginMenuOpen = false
                            pluginController.pickLocalZip(replace = false)
                        },
                    )
                    ActionMenuItem(
                        text = { Text("覆盖更新插件（保留 env）") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_rotate_cw), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            pluginMenuOpen = false
                            pluginController.pickLocalZip(replace = true)
                        },
                    )
                    ActionMenuItem(
                        text = { Text("从链接导入插件") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_download), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            pluginMenuOpen = false
                            pluginController.urlDialogOpen = true
                        },
                    )
                    ActionMenuItem(
                        text = { Text("新建模板插件") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_wrench), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            pluginMenuOpen = false
                            pluginController.templateDialogOpen = true
                        },
                    )
                    ActionMenuItem(
                        text = { Text("查看运行日志") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_file_text), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            pluginMenuOpen = false
                            pluginController.traceDialogOpen = true
                        },
                    )
                }
                ActionMenu(
                    expanded = skillImportMenu,
                    onDismissRequest = { skillImportMenu = false },
                ) {
                    ActionMenuItem(
                        text = { Text("选文件夹（批量）") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_folder_open), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            skillImportMenu = false
                            folderImporter.launch(null)
                        },
                    )
                    ActionMenuItem(
                        text = { Text("选 .md 文件") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_file_text), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            skillImportMenu = false
                            fileImporter.launch(arrayOf("text/markdown", "text/plain", "*/*"))
                        },
                    )
                    ActionMenuItem(
                        text = { Text("从链接导入") },
                        leadingIcon = { Icon(suixingIcon(R.drawable.ic_download), null, modifier = PluginsSkillsMenuIconModifier) },
                        onClick = {
                            skillImportMenu = false
                            skillUrlImport = true
                        },
                    )
                }
            }
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .navBarPaddingExcludingIme()
                    .then(PluginsSkillsSnackbarModifier),
            )
        },
    ) { contentModifier, topPadding ->
        val listPadding = settingsPagePadding(topPadding)
        val activeState = tabStates[tab]
        if (tab == 0) {
            PluginsSection(
                onNotify = notify,
                controller = pluginController,
                listModifier = contentModifier,
                contentPadding = listPadding,
                listState = activeState,
                header = tabStripHeader,
            )
        } else {
            SkillsSection(
                refresh = skillRefresh,
                onView = onViewSkill,
                onDelete = onDeleteSkill,
                onToggle = onToggleSkill,
                listModifier = contentModifier,
                contentPadding = listPadding,
                listState = activeState,
                header = tabStripHeader,
            )
        }
    }

    skillViewing?.let { skill ->
        SkillViewDialog(skill = skill, onDismiss = { skillViewing = null })
    }

    skillDeleting?.let { target ->
        SuixingDialog(
            onDismissRequest = { skillDeleting = null },
            title = { Text("删除技能") },
            text = { Text("确定要删除「${target.name}」吗？删除后模型就读不到它了。") },
            confirmButton = { dialog ->
                SuixingTextButton(onClick = {
                    dialog.closeThen {
                        skillDeleting = null
                        scope.launch {
                            runCatching { Core.skills.delete(target.id) }
                                .onFailure { if (it is CancellationException) throw it }
                                .onSuccess {
                                    skillRefresh++
                                    notify("已删除 ${target.name}")
                                }
                                .onFailure { notify("删除失败：${it.message ?: "未知错误"}") }
                        }
                    }
                }) { Text("删除") }
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen { skillDeleting = null } }) { Text("取消") }
            },
        )
    }

    if (skillUrlImport) {
        SkillUrlImportDialog(
            onDismiss = { skillUrlImport = false },
            onImport = { url ->
                skillUrlImport = false
                scope.launch {
                    val skill = runCatching { Core.skills.importUrl(url) }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        snackbar.showSnackbar("导入失败：${error.message ?: error::class.java.simpleName}")
                        return@launch
                    }
                    skillRefresh++
                    snackbar.showSnackbar("已下载技能「${skill.name}」，默认关闭，打开开关后生效")
                }
            },
        )
    }
}

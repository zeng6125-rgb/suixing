package com.suixing.agent.ui.extension

import android.content.ClipData
import android.widget.Toast
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.EmptyState
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.settingsPagePadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.suixing.agent.ui.components.SettingsSwitch
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.skills.Skill
import com.suixing.agent.skills.SkillSource
import com.suixing.agent.skills.groupSkills
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.theme.MonoStyle
import com.suixing.agent.ui.theme.Tone
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException

/** ThreadLocal 复用 SimpleDateFormat 与 Date，避免每次格式化新建对象且保持线程安全。 */
private val SKILL_DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
}
private val SKILL_DATE = object : ThreadLocal<Date>() {
    override fun initialValue(): Date = Date(0L)
}
private val SkillListSpacing = Arrangement.spacedBy(10.dp)
private val SkillListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SkillFillWidthModifier = Modifier.fillMaxWidth()
private val SkillPillGap = Arrangement.spacedBy(6.dp)
private val SkillTrashIconModifier = Modifier.size(20.dp)
private val SkillViewScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 420.dp)
    .preferredFrameRate(FrameRateCategory.High)

/**
 * Skills are instruction documents. Only their names and one-line descriptions
 * reach the model up front; the body is pulled in with the `skill_read` tool, so
 * a big library stays cheap.
 */
@Composable
fun SkillsSection(
    refresh: Int,
    onView: (Skill) -> Unit,
    onDelete: (Skill) -> Unit,
    onToggle: (Skill, Boolean) -> Unit,
    listModifier: Modifier = Modifier.fillMaxSize(),
    contentPadding: androidx.compose.foundation.layout.PaddingValues = settingsPagePadding(),
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    header: (@Composable () -> Unit)? = null,
) {
    var skills by remember { mutableStateOf<List<Skill>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val rootPath = remember { Core.skills.root.absolutePath }

    LaunchedEffect(refresh) {
        // Listing needs metadata only; the selected dialog loads one full document.
        // External-storage failure is shown separately from the initial loading state.
        try {
            skills = Core.skills.listHeaders()
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = "读取技能失败：${failure.message ?: failure::class.java.simpleName}"
        }
    }

    val loaded = skills
    val failure = error
    val filtered = remember(loaded, query) {
        val list = loaded ?: return@remember emptyList()
        val q = query.trim()
        if (q.isEmpty()) list else list.filter { skill ->
            skill.name.contains(q, ignoreCase = true) ||
                skill.description.contains(q, ignoreCase = true) ||
                skill.id.contains(q, ignoreCase = true)
        }
    }
    // 分组结果与 `filtered` 一一对应：`LazyListScope` 里不能 remember，所以在这里取一次
    // （原来在列表内容 lambda 里每次重组都跑 2 次 filter + 建 2 个 List）。
    val groups = remember(filtered) { if (filtered.isEmpty()) emptyList() else groupSkills(filtered) }
    val infoCardColor = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    LazyColumn(
        state = listState,
        modifier = listModifier.then(SkillListFrameRateModifier),
        contentPadding = contentPadding,
        verticalArrangement = SkillListSpacing,
        cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
    ) {
        if (header != null) {
            item(key = "tools-tabs", contentType = "tools-tabs") { header() }
        }
        item(key = "skill-intro", contentType = "skill-intro") { SkillIntroCard(rootPath) }
        if ((loaded?.size ?: 0) >= 4 || query.isNotBlank()) {
            item(key = "skill-search", contentType = "skill-search") {
                OutlinedTextField(
                    textStyle = SettingsStyle.fieldText,
                    value = query,
                    onValueChange = { query = it },
                    modifier = SkillFillWidthModifier,
                    singleLine = true,
                    label = { Text("搜索技能") },
                    placeholder = { Text("按名称、描述或 ID 过滤") },
                )
            }
        }

        when {
            failure != null -> item(key = "skill-error", contentType = "skill-status") {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Text(
                        text = failure,
                        style = SettingsStyle.body,
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                    )
                }
            }

            // 首帧不画任何东西：读盘只要几毫秒，而"闪一下"正是这一帧造成的 —— 进度条画一帧再被列表
            // 顶掉，看起来和"先空后满"一样是闪。空态只在**确实读完了且确实是空的**时候画（下一支）。
            loaded == null -> Unit

            loaded.isEmpty() -> item(key = "skill-empty", contentType = "skill-status") {
                SuixingCard(containerColor = infoCardColor) {
                    Text(
                        text = "还没有技能。可以在右上角「导入技能」里选一个含 SKILL.md 的文件夹、" +
                            "选一个 .md 文件，或直接填一个 SKILL.md 的链接导入。",
                        style = SettingsStyle.body,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            groups.isEmpty() -> item(key = "skill-no-match", contentType = "skill-status") {
                EmptyState(
                    title = "没有匹配的技能",
                    subtitle = "试试换一个技能名或用途关键字。",
                )
            }

            else -> {
                // Grouped by where the skill came from. The switch is a badge on the card, not
                // a group of its own: a switched-off download is still a download, and a user
                // who turned something off is looking for it where they left it.
                for (group in groups) {
                    item(key = "group-${group.title}", contentType = "skill-group") {
                        SkillGroupHeader(group.title, group.skills.size)
                    }
                    items(
                        group.skills,
                        key = { it.path },
                        contentType = { "skill-row" },
                    ) { skill ->
                        val handleView = remember(skill, onView) { { onView(skill) } }
                        val handleDelete = remember(skill, onDelete) { { onDelete(skill) } }
                        val handleToggle = remember(skill, onToggle) { { enabled: Boolean -> onToggle(skill, enabled) } }
                        SkillCard(
                            skill = skill,
                            onView = handleView,
                            onDelete = handleDelete,
                            onToggle = handleToggle,
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillGroupHeader(title: String, count: Int) {
    Row(
        modifier = Modifier.padding(top = SettingsStyle.SectionTop, bottom = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = SettingsStyle.sectionTitle)
        Spacer(Modifier.width(8.dp))
        Text(
            text = "$count",
            style = SettingsStyle.badge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 「来源：链接 · 2026-10-11」 — the two facts that make a downloaded file checkable, and the
 * only place they are shown. A skill made on this device has no URL to show.
 */
private fun downloadedLine(skill: Skill): String {
    val stamp = if (skill.sourceAt > 0L) {
        val date = SKILL_DATE.get()!!
        date.time = skill.sourceAt
        " · " + SKILL_DATE_FORMAT.get()!!.format(date)
    } else {
        ""
    }
    return "来源：${skill.sourceUrl}$stamp"
}

private fun sourceLabel(source: SkillSource): String = when (source) {
    SkillSource.USER -> "我创建的"
    SkillSource.DOWNLOADED -> "网络下载"
    SkillSource.BUILTIN -> "内置"
}

@Composable
private fun SkillIntroCard(rootPath: String) {
    SuixingCard(
        containerColor = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SoftIcon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_info), size = 34.dp, tint = MaterialTheme.colorScheme.secondary)
            Spacer(Modifier.width(12.dp))
            Text("什么是技能", style = SettingsStyle.cardTitle)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = "技能是写给模型看的操作手册：一段固定的流程、一套规范、某个 App 的用法。" +
                "模型平时只看到技能的名字和用途，需要时才用 skill_read 读全文，所以装很多也不占上下文。",
            style = SettingsStyle.description,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            // The rule the user asked for, said where they first meet it: what was written in the
            // conversation works at once, what came in from outside waits for a human to read it.
            // The catalogue goes into the system prompt, so an unopened downloaded file would be
            // instructions the model follows on the user's behalf without the user ever having
            // read them — that is the whole reason the two cases differ.
            text = "自己创建的（在对话里让模型新建的）默认开启，存下来就能用；" +
                "从链接或文件导入的默认关闭，确认内容没问题再打开开关——" +
                "下载来的文字是别人写的，模型会当成指令执行。",
            style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "关掉的技能留在本机，只是不进模型的技能目录、skill_read 也读不到。",
            style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = "每个技能是一个文件夹，里面放 SKILL.md：\n" +
                    "---\n" +
                    "name: 每日签到\n" +
                    "description: 打开某 App 完成签到\n" +
                    "---\n" +
                    "1. 用 open_app 打开…\n\n" +
                    "也可以直接放一个单独的 .md 文件。",
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                style = MonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = rootPath,
            style = SettingsStyle.badge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SkillCard(
    skill: Skill,
    onView: () -> Unit,
    onDelete: () -> Unit,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 「来源：链接 · 日期」要一次 SimpleDateFormat.format。只跟这两项有关，按它们记住即可：
    // 开关、正文长度之类变化引起的重组不必再格式化一遍。文案与分隔符完全不变。
    val downloaded = remember(skill.sourceUrl, skill.sourceAt) { downloadedLine(skill) }
    SuixingCard(modifier = modifier, onClick = onView) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SoftIcon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_book_open), tint = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = skill.name,
                    style = SettingsStyle.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = skill.description.ifBlank { "id: ${skill.id}" },
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(4.dp))
            // Off means the skill stays on disk but leaves the prompt catalogue and
            // becomes unreadable to the model — the cheap way to park a skill.
            SettingsSwitch(checked = skill.enabled, onCheckedChange = onToggle)
            SuixingIconButton(onClick = onDelete) {
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_trash),
                    contentDescription = "删除",
                    modifier = SkillTrashIconModifier,
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = SkillPillGap) {
            StatusPill(
                text = sourceLabel(skill.source),
                tone = if (skill.source == SkillSource.DOWNLOADED) Tone.WARN else Tone.INFO,
            )
            // A skill that is off is not in the system prompt, so it must not look like one
            // that is: the switch alone is easy to miss when scrolling a list of cards.
            if (!skill.enabled) StatusPill(text = "已关闭 · 不生效", tone = Tone.OFF)
        }
        if (skill.source == SkillSource.DOWNLOADED && skill.sourceUrl.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = downloaded,
                style = SettingsStyle.badge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(
            text = skill.path,
            style = SettingsStyle.badge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.outline,
        )

        Spacer(Modifier.height(10.dp))
        SuixingHorizontalDivider()
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SuixingTextButton(onClick = onView) { Text("查看全文") }
            Spacer(Modifier.weight(1f))
            if (skill.body.isNotEmpty()) {
                Text(
                    text = "${skill.body.length} 字",
                    style = SettingsStyle.badge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun SkillViewDialog(skill: Skill, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    var loaded by remember(skill.id, skill.body) {
        mutableStateOf(skill.takeIf { it.body.isNotEmpty() })
    }
    var failure by remember(skill.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(skill.id, skill.body) {
        if (loaded != null) return@LaunchedEffect
        try {
            loaded = Core.skills.load(skill.id)
            if (loaded == null) failure = "技能已不存在，请刷新列表。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = "读取技能失败：${error.message ?: error::class.java.simpleName}"
        }
    }
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(skill.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (skill.description.isNotBlank()) {
                    Text(
                        text = skill.description,
                        style = SettingsStyle.badge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                SelectionContainer {
                    Text(
                        text = loaded?.body ?: failure ?: "正在读取…",
                        modifier = SkillViewScrollModifier
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                        style = SettingsStyle.body,
                    )
                }
            }
        },
        confirmButton = { dialog ->
            Row {
                val body = loaded?.body
                if (!body.isNullOrEmpty()) {
                    SuixingTextButton(onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("skill", body)))
                        }
                        Toast.makeText(context, "已复制技能全文", Toast.LENGTH_SHORT).show()
                    }) { Text("复制全文") }
                }
                SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("关闭") }
            }
        },
    )
}

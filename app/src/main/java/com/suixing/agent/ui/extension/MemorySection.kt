package com.suixing.agent.ui.extension

import android.content.ClipData
import android.widget.Toast
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.settingsPagePadding
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingDialog
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A memory row being typed in the editor. [isNew] locks the name field. */
data class MemoryDraft(val key: String, val value: String, val isNew: Boolean)

private val MemoryListSpacing = Arrangement.spacedBy(10.dp)
private val MemoryFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val MemoryGapSmallModifier = Modifier.height(6.dp)
private val MemoryGapMediumModifier = Modifier.height(8.dp)
private val MemoryGapLargeModifier = Modifier.height(10.dp)
private val MemoryRowHeaderModifier = Modifier.fillMaxWidth()
private val MemoryDeleteButtonModifier = Modifier.minimumInteractiveComponentSize().size(30.dp)
private val MemoryDeleteIconModifier = Modifier.size(16.dp)
private val MemoryFieldNameModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
private val MemoryFieldValueModifier = Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 260.dp)
private val MemoryItemFadeInSpec = tween<Float>(durationMillis = 180)
private val MemoryItemFadeOutSpec = tween<Float>(durationMillis = 120)
private val MemoryItemPlacementSpec = spring(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)

/**
 * The agent's own notes.
 *
 * The model writes these through `memory_write`, and the whole set is prepended to
 * every request — so this screen is not a viewer, it is the prompt. Editing or
 * deleting here changes what the model knows on the next turn.
 */
@Composable
fun MemorySection(
    refresh: Int,
    newRequest: Int,
    onNotify: (String) -> Unit,
    listModifier: Modifier = Modifier.fillMaxSize(),
    topPadding: androidx.compose.ui.unit.Dp = 0.dp,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
) {
    val scope = rememberCoroutineScope()
    val entries by Core.memory.entries.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<MemoryDraft?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refresh) { Core.memory.load() }
    LaunchedEffect(newRequest) {
        if (newRequest > 0) editing = MemoryDraft("", "", isNew = true)
    }

    val rows = remember(entries) { entries.entries.sortedByDescending { it.value.updatedAt } }
    val filteredRows = remember(rows, query) {
        val q = query.trim()
        if (q.isEmpty()) rows else rows.filter { (key, item) ->
            key.contains(q, ignoreCase = true) || item.value.contains(q, ignoreCase = true)
        }
    }

    val infoCardColor = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    LazyColumn(
        state = listState,
        modifier = listModifier.then(MemoryFrameRateModifier),
        contentPadding = settingsPagePadding(topPadding),
        verticalArrangement = MemoryListSpacing,
        cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
    ) {
            item(key = "memory-intro", contentType = "memory-intro") {
                SuixingCard(
                    modifier = Modifier.animateItem(
                        fadeInSpec = MemoryItemFadeInSpec,
                        placementSpec = MemoryItemPlacementSpec,
                        fadeOutSpec = MemoryItemFadeOutSpec,
                    ),
                    containerColor = infoCardColor,
                ) {
                    Text(
                        text = "模型自己写下的长期备忘，每次对话都会带上。",
                        style = SettingsStyle.body,
                    )
                    Spacer(MemoryGapSmallModifier)
                    Text(
                        text = "它用 memory_write 记东西，单条最多 4000 字；这里改动会立刻影响它下次回答。",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (rows.size >= 5 || query.isNotBlank()) {
                item(key = "memory-search", contentType = "memory-search") {
                    OutlinedTextField(
                        textStyle = SettingsStyle.fieldText,
                        value = query,
                        onValueChange = { query = it },
                        modifier = MemoryRowHeaderModifier,
                        singleLine = true,
                        label = { Text("搜索记忆") },
                        placeholder = { Text("按名称或内容关键字过滤（共 ${rows.size} 条）") },
                        trailingIcon = if (query.isNotEmpty()) {
                            {
                                SuixingIconButton(onClick = { query = "" }) {
                                    Icon(
                                        com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_x),
                                        contentDescription = "清除搜索",
                                        modifier = MemoryDeleteIconModifier,
                                    )
                                }
                            }
                        } else null,
                    )
                }
            }

            if (rows.isEmpty()) {
                item(key = "memory-empty", contentType = "memory-empty") {
                    SuixingCard(
                        modifier = Modifier.animateItem(
                            fadeInSpec = MemoryItemFadeInSpec,
                            placementSpec = MemoryItemPlacementSpec,
                            fadeOutSpec = MemoryItemFadeOutSpec,
                        ),
                        containerColor = infoCardColor,
                    ) {
                        Text("还没有任何备忘", style = SettingsStyle.sectionTitle)
                        Spacer(MemoryGapSmallModifier)
                        Text(
                            text = "让它「记住我用的是联通宽带」之类的话，这里就会出现一条；" +
                                "右上角的 + 也可以自己加。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (filteredRows.isEmpty()) {
                item(key = "memory-no-match", contentType = "memory-empty") {
                    SuixingCard(
                        modifier = Modifier.animateItem(
                            fadeInSpec = MemoryItemFadeInSpec,
                            placementSpec = MemoryItemPlacementSpec,
                            fadeOutSpec = MemoryItemFadeOutSpec,
                        ),
                        containerColor = infoCardColor,
                    ) {
                        Text("没有匹配的记忆", style = SettingsStyle.sectionTitle)
                        Spacer(MemoryGapSmallModifier)
                        Text(
                            text = "换一个名称或内容关键字试试。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            items(
                filteredRows,
                key = { it.key },
                contentType = { "memory-row" },
            ) { row ->
                val onEditRow = remember(row.key, row.value.value) {
                    { editing = MemoryDraft(row.key, row.value.value, isNew = false) }
                }
                val onDeleteRow = remember(row.key) { { deleting = row.key } }
                SuixingCard(
                    modifier = Modifier.animateItem(
                        fadeInSpec = MemoryItemFadeInSpec,
                        placementSpec = MemoryItemPlacementSpec,
                        fadeOutSpec = MemoryItemFadeOutSpec,
                    ),
                    onClick = onEditRow,
                ) {
                    Layout(
                        modifier = MemoryRowHeaderModifier,
                        content = {
                            Text(
                                text = row.key,
                                style = SettingsStyle.sectionTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            SuixingIconButton(
                                onClick = onDeleteRow,
                                modifier = MemoryDeleteButtonModifier,
                            ) {
                                Icon(
                                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_x),
                                    contentDescription = "删除 ${row.key}",
                                    modifier = MemoryDeleteIconModifier,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                    ) { measurables, constraints ->
                        val loose = constraints.copy(minWidth = 0, minHeight = 0)
                        val button = measurables[1].measure(loose)
                        val title = measurables[0].measure(
                            loose.copy(maxWidth = (constraints.maxWidth - button.width).coerceAtLeast(0)),
                        )
                        // Share 6dp of the 48dp button target with the card's top padding and
                        // following gap. The body stays below the button; large titles grow normally.
                        val overlap = 6.dp.roundToPx()
                        val height = constraints.constrainHeight(maxOf(title.height, button.height - overlap * 2))
                        val width = constraints.constrainWidth(title.width + button.width)
                        layout(width, height) {
                            title.placeRelative(0, (height - title.height) / 2)
                            button.placeRelative(width - button.width, (height - button.height) / 2)
                        }
                    }
                    Spacer(MemoryGapSmallModifier)
                    Text(
                        text = row.value.value,
                        style = SettingsStyle.body,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.value.updatedAt > 0L) {
                        Spacer(MemoryGapMediumModifier)
                        Text(
                            // 一次 SimpleDateFormat.format，只跟这个时间戳走：记住它，编辑、
                            // 开关之类引起的重组不必再格式化一遍。文案与格式完全不变。
                            text = remember(row.value.updatedAt) {
                                "更新于 ${formatMemoryTime(row.value.updatedAt)}"
                            },
                            style = SettingsStyle.badge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

    editing?.let { draft ->
        MemoryEditorDialog(
            draft = draft,
            onDismiss = { editing = null },
            onSave = { saved ->
                // 先把结果问清楚再决定关不关窗：写失败（含超长被拒）时用户刚打的整段
                // 内容还在对话框里，关掉就等于让他重打。
                val ok = runCatching { Core.memory.put(saved.key, saved.value) }.getOrDefault(false)
                // A note the store refused for length alone is not a mystery failure:
                // saying how far over the cap it is tells the user what to cut.
                val overLength = saved.value.length > MemoryStore.MAX_VALUE_LENGTH
                if (ok) {
                    editing = null
                    onNotify("已保存「${saved.key}」")
                    null
                } else if (overLength) {
                    "内容过长（${saved.value.length}/${MemoryStore.MAX_VALUE_LENGTH} 字），请精简后再记"
                } else {
                    "保存失败，内容没能写入，请重试"
                }
            },
        )
    }

    deleting?.let { key ->
        SuixingDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除这条备忘") },
            text = { Text("「$key」会从模型下次看到的记忆里消失。") },
            confirmButton = { dialog ->
                SuixingTextButton(
                    onClick = {
                        dialog.closeThen {
                            deleting = null
                            scope.launch {
                                val ok = Core.memory.remove(key)
                                onNotify(if (ok) "已删除「$key」" else "删除失败")
                            }
                        }
                    },
                ) { Text("删除") }
            },
            dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { deleting = null } }) { Text("取消") } },
        )
    }
}

@Composable
private fun MemoryEditorDialog(
    draft: MemoryDraft,
    onDismiss: () -> Unit,
    // suspend 返回 null 表示写成功、对话框可以关；非 null 是要就地显示的失败原因。
    onSave: suspend (MemoryDraft) -> String?,
) {
    var key by remember { mutableStateOf(draft.key) }
    var value by remember { mutableStateOf(draft.value) }
    var failure by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val overLimit = value.length > MemoryStore.MAX_VALUE_LENGTH

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (draft.isNew) "新增记忆" else "修改记忆") },
        text = {
            Column {
                OutlinedTextField(
                    textStyle = SettingsStyle.fieldText,
                    value = key,
                    onValueChange = { key = it; failure = null },
                    label = { Text("名称") },
                    placeholder = { Text("例如：常用编程语言 / 居住城市") },
                    singleLine = true,
                    enabled = draft.isNew,
                    modifier = MemoryFieldNameModifier,
                )
                Spacer(MemoryGapLargeModifier)
                OutlinedTextField(
                    textStyle = SettingsStyle.fieldText,
                    value = value,
                    onValueChange = { value = it; failure = null },
                    label = { Text("内容") },
                    placeholder = { Text("输入需要长期记住的信息") },
                    isError = overLimit,
                    supportingText = {
                        Text(
                            text = "${value.length} / ${MemoryStore.MAX_VALUE_LENGTH} 字",
                            color = if (overLimit) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    minLines = 3,
                    modifier = MemoryFieldValueModifier,
                )
                failure?.let { message ->
                    Spacer(MemoryGapMediumModifier)
                    Text(
                        text = message,
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = { dialog ->
            SuixingTextButton(
                enabled = key.isNotBlank() && !overLimit && !saving,
                onClick = {
                    saving = true
                    scope.launch {
                        failure = onSave(draft.copy(key = key.trim(), value = value))
                        saving = false
                    }
                },
            ) { Text("保存") }
        },
        dismissButton = { dialog ->
            Row {
                if (value.isNotEmpty()) {
                    SuixingTextButton(onClick = {
                        val copyText = value
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("memory", copyText)))
                        }
                        Toast.makeText(context, "已复制内容", Toast.LENGTH_SHORT).show()
                    }) { Text("复制") }
                }
                SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("取消") }
            }
        },
    )
}

private val MEMORY_TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
}
private val MEMORY_TIME_DATE = object : ThreadLocal<Date>() {
    override fun initialValue(): Date = Date(0L)
}

private fun formatMemoryTime(timestamp: Long): String {
    val date = MEMORY_TIME_DATE.get()!!
    date.time = timestamp
    return MEMORY_TIME_FORMAT.get()!!.format(date)
}

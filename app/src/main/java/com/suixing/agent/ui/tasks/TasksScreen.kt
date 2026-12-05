@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.suixing.agent.ui.tasks

import android.widget.Toast
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.suixing.agent.core.Core
import com.suixing.agent.data.TODO_COMPLETED
import com.suixing.agent.data.TODO_IN_PROGRESS
import com.suixing.agent.data.TODO_PENDING
import com.suixing.agent.data.TodoItem
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.navBarContentPadding
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.CancellationException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The agent's task board: what was promised, what is moving, what landed.
 *
 * The board is the model's own list, so editing here is deliberately blunt — a tap walks
 * a line through the three states, a long press removes it. Both apply a targeted mutation
 * to the latest stored board, so an agent write between page load and tap is not erased.
 */
@Composable
fun TasksScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var items by remember { mutableStateOf<List<TodoItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    val screenActive = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) {
        onDispose { screenActive.set(false) }
    }
    // 长按不再直接删：先记下目标，确认弹窗点「删除」才真的写回。
    var pendingDelete by remember { mutableStateOf<TodoItem?>(null) }
    LaunchedEffect(Unit) {
        items = withContext(Dispatchers.IO) { Core.todos.read() }
        loaded = true
    }
    // Apply the change to the *latest stored list*, not to this screen's snapshot. The
    // agent's todo_write may have added or changed rows since the page loaded.
    val apply: ((List<TodoItem>) -> List<TodoItem>) -> Unit = { mutate ->
        items = mutate(items) // optimistic local view
        Core.appScope.launch(Dispatchers.IO) {
            try {
                val stored = Core.todos.mutate(mutate)
                withContext(Dispatchers.Main.immediate) {
                    if (screenActive.get()) items = stored
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val persisted = try {
                    Core.todos.read()
                } catch (_: Exception) {
                    null
                }
                withContext(Dispatchers.Main.immediate) {
                    if (!screenActive.get()) return@withContext
                    if (persisted != null) items = persisted
                    Toast.makeText(
                        context,
                        "保存失败：${failure.message ?: "未知错误"}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }
    // 分组只算一次：todoGroup 是 LazyListScope 扩展，它的内容 lambda 不是 @Composable，
    // 放不进 remember —— 而它以前每次重组都对全表 filter 三遍。
    val grouped = remember(items) { items.groupBy { it.status } }
    val onToggle: (TodoItem) -> Unit = { row ->
        // A tap walks the line on: 待办 → 进行中 → 已完成 → 待办.
        val next = when (row.status) {
            TODO_PENDING -> TODO_IN_PROGRESS
            TODO_IN_PROGRESS -> TODO_COMPLETED
            else -> TODO_PENDING
        }
        apply { list -> list.map { if (it.id == row.id) it.copy(status = next) else it } }
    }
    val onAskDelete: (TodoItem) -> Unit = { pendingDelete = it }
    val scheme = MaterialTheme.colorScheme
    val listState = rememberLazyListState()
    val bottomPadding = navBarContentPadding(12.dp).calculateBottomPadding()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    PageBackdropScaffold(
        title = "任务",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
    ) { contentModifier, topPadding ->
        val listPadding = remember(topPadding, bottomPadding) {
            PaddingValues(start = 16.dp, top = topPadding, end = 16.dp, bottom = bottomPadding)
        }
        LazyColumn(
            state = listState,
            modifier = contentModifier,
            contentPadding = listPadding,
            verticalArrangement = TodoListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (loaded && items.isEmpty()) {
                item(key = "empty", contentType = "todo-empty") {
                    Text(
                        text = "任务板是空的。在对话里让模型做多步任务，它会把步骤记到这里；" +
                            "出现之后点一下切换状态，长按删除。",
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            todoGroup("进行中", TODO_IN_PROGRESS, scheme.primary, grouped[TODO_IN_PROGRESS].orEmpty(), onToggle, onAskDelete)
            todoGroup("待办", TODO_PENDING, scheme.onSurfaceVariant, grouped[TODO_PENDING].orEmpty(), onToggle, onAskDelete)
            todoGroup("已完成", TODO_COMPLETED, scheme.tertiary, grouped[TODO_COMPLETED].orEmpty(), onToggle, onAskDelete)
        }
    }

    // 长按删除要过一道确认：整表覆盖写回，误触就永久丢一条。
    pendingDelete?.let { target ->
        SuixingDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除任务") },
            text = { Text("确定要删除「${target.subject}」吗？") },
            confirmButton = { scope ->
                SuixingTextButton(onClick = {
                    scope.closeThen {
                        pendingDelete = null
                        apply { list -> list.filterNot { it.id == target.id } }
                    }
                }) { Text("删除") }
            },
            dismissButton = { scope -> SuixingTextButton(onClick = { scope.closeThen { pendingDelete = null } }) { Text("取消") } },
        )
    }
}

private val TodoCardPadding = PaddingValues(0.dp)
private val TodoListSpacing = Arrangement.spacedBy(12.dp)
private val TodoDotSizeModifier = Modifier.size(8.dp)
private val TodoHeadGapModifier = Modifier.width(8.dp)
private val TodoCountGapModifier = Modifier.width(6.dp)
private val TodoHeadBottomGapModifier = Modifier.height(6.dp)
private val TodoRowGapModifier = Modifier.width(10.dp)
private val TodoRowPaddingModifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
private val TodoPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val TodoFadeInSpec = tween<Float>(180)
private val TodoFadeOutSpec = tween<Float>(120)

/** One status section: a header with its count, then that status' lines. */
private fun LazyListScope.todoGroup(
    title: String,
    status: String,
    dot: Color,
    rows: List<TodoItem>,
    onToggle: (TodoItem) -> Unit,
    onDelete: (TodoItem) -> Unit,
) {
    item(key = "head-$status", contentType = "todo-head") {
        Column(
            modifier = Modifier.animateItem(
                fadeInSpec = null,
                placementSpec = TodoPlacementSpec,
                fadeOutSpec = null,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(TodoDotSizeModifier.background(dot, CircleShape))
                Spacer(TodoHeadGapModifier)
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Spacer(TodoCountGapModifier)
                Text(
                    text = "${rows.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(TodoHeadBottomGapModifier)
        }
    }
    // key 里必须带位置：id 由模型自报（TodoTools.kt:79），而 TodoStore 只补空 id、不去重
    // （TodoStore.kt:61 `item.id.ifBlank { "t${index + 1}" }`）——同一个 id 出现两次时
    // LazyColumn 会抛 `Key "t1" was already used`，打开任务页即崩。
    itemsIndexed(
        rows,
        key = { index, row -> "$status#$index#${row.id}" },
        contentType = { _, _ -> "todo-row" },
    ) { _, row ->
        val useMiuix = LocalUseMiuix.current
        val indication = if (useMiuix) LocalIndication.current else remember { ripple() }
        val handleToggle = remember(row, onToggle) { { onToggle(row) } }
        val handleDelete = remember(row, onDelete) { { onDelete(row) } }
        SuixingCard(
            modifier = Modifier.animateItem(
                fadeInSpec = TodoFadeInSpec,
                placementSpec = TodoPlacementSpec,
                fadeOutSpec = TodoFadeOutSpec,
            ),
            contentPadding = TodoCardPadding,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        interactionSource = null,
                        indication = indication,
                        onClick = handleToggle,
                        // 长按只发请求，真正写回要等确认弹窗点「删除」。
                        onLongClick = handleDelete,
                    )
                    .then(TodoRowPaddingModifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(TodoDotSizeModifier.background(dot, CircleShape))
                Spacer(TodoRowGapModifier)
                Text(
                    text = row.subject,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (status == TODO_COMPLETED) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}

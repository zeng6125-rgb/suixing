package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.ui.components.MiuixCardContainer
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.PageTopBarTextAction
import com.suixing.agent.ui.components.navBarContentPadding
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val SubagentListArrangement = Arrangement.spacedBy(12.dp)
private val SubagentCardContentPadding = PaddingValues(16.dp)
private val SubagentCardDetailsArrangement = Arrangement.spacedBy(6.dp)
private val SubagentCardDetailsModifier = Modifier.padding(16.dp)
private val SubagentCardModifier = Modifier.fillMaxWidth()

@Composable
internal fun SubagentListScreen(chatId: String, onBack: () -> Unit, onOpenChild: (String) -> Unit) {
    LaunchedEffect(chatId) { SubagentRecords.load(chatId) }
    val summaryFlow = remember(chatId) { SubagentRecords.summaries(chatId) }
    val tasks by summaryFlow.collectAsStateWithLifecycle(
        initialValue = remember(summaryFlow) {
            (summaryFlow as? kotlinx.coroutines.flow.StateFlow<List<com.suixing.agent.agent.ChildRunSummary>>)?.value.orEmpty()
        },
    )
    val bottomPadding = navBarContentPadding(16.dp).calculateBottomPadding()
    val listState = rememberLazyListState()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val useMiuix = LocalUseMiuix.current
    PageBackdropScaffold(
        title = "子智能体",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
    ) { contentModifier, topPadding ->
        val listPadding = remember(topPadding, bottomPadding) {
            PaddingValues(start = 16.dp, top = topPadding + 16.dp, end = 16.dp, bottom = bottomPadding)
        }
        LazyColumn(
            state = listState,
            modifier = contentModifier,
            contentPadding = listPadding,
            verticalArrangement = SubagentListArrangement,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (tasks.isEmpty()) item {
                Text("当前会话还没有子智能体记录。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(tasks, key = { it.id }, contentType = { "subagent" }) { child ->
                val openChild = remember(onOpenChild, child.id) { { onOpenChild(child.id) } }
                val details: @Composable ColumnScope.() -> Unit = {
                    Text(child.name, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(subagentStatusLabel(child.status), style = MaterialTheme.typography.bodySmall,
                        color = if (child.status.isActive()) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(child.config.model, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (useMiuix) {
                    MiuixCardContainer(onClick = openChild, contentPadding = SubagentCardContentPadding) {
                        Column(verticalArrangement = SubagentCardDetailsArrangement, content = details)
                    }
                } else {
                    Surface(
                        onClick = openChild,
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = SubagentCardModifier,
                    ) {
                        Column(SubagentCardDetailsModifier, verticalArrangement = SubagentCardDetailsArrangement, content = details)
                    }
                }
            }
        }
    }
}

/** Each navigation destination opens one persistent child conversation. */
@Composable
internal fun SubagentConversationScreen(
    chatId: String,
    id: String,
    readingState: SaveableStateHolder,
    onBack: () -> Unit,
) {
    LaunchedEffect(chatId) { SubagentRecords.load(chatId) }
    val recordFlow = remember(id) { SubagentRecords.record(id) }
    val heading by remember(recordFlow) {
        recordFlow.map { child -> child?.let { it.name to it.status } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = remember(recordFlow) { recordFlow.value?.let { it.name to it.status } },
    )
    var details by remember(id) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val onOpenDetails = remember(id) { { details = true } }
    val onDismissDetails = remember(id) { { details = false } }
    PageBackdropScaffold(
        title = heading?.first ?: "子智能体",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
        subtitle = heading?.second?.let { "子智能体 · ${subagentStatusLabel(it)}" },
        actions = { if (heading != null) PageTopBarTextAction(label = "详情", onClick = onOpenDetails) },
    ) { contentModifier, topPadding ->
        readingState.SaveableStateProvider("child:$id") {
            SubagentConversation(
                chatId,
                id,
                details,
                onDismissDetails = onDismissDetails,
                modifier = contentModifier,
                listState = listState,
                topPadding = topPadding,
            )
        }
    }
}

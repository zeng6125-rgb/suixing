package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.drawer.drawerScrollPriority
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.agent.ChildRunSummary
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Stable
internal class SubagentUiState(private val onOpen: (String?) -> Unit) {
    fun show(id: String? = null) = onOpen(id)
}

internal fun subagentQueueFor(tasks: List<ChildRunSummary>, runId: String, running: Boolean): List<ChildRunSummary> =
    if (!running || runId.isBlank()) emptyList() else tasks.filter { it.parentRunId == runId }

private val SubagentQueueChipShape = RoundedCornerShape(14.dp)

/** Same 36dp capsule language as the existing queue above the input field. */
@Composable
internal fun SubagentInlineQueue(chatId: String, runId: String, running: Boolean, onSelect: (String) -> Unit) {
    val queue by remember(chatId, runId, running) {
        SubagentRecords.summaries(chatId).map { subagentQueueFor(it, runId, running) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    if (queue.isEmpty()) return
    val queueScroll = rememberLazyListState()
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    Column(Modifier.fillMaxWidth().padding(horizontal = STEER_QUEUE_INSET)) {
        LazyRow(state = queueScroll, modifier = Modifier.drawerScrollPriority { delta ->
            if (delta < 0f) queueScroll.canScrollForward else queueScroll.canScrollBackward
        },
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            items(queue, key = { it.id }, contentType = { "subagent-queue" }) { task ->
                val click = remember(task.id, onSelect) { { onSelect(task.id) } }
                val chipModifier = Modifier.height(36.dp).widthIn(max = 220.dp)
                val chipContent: @Composable () -> Unit = {
                    Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(task.name, modifier = Modifier.widthIn(max = 136.dp),
                            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(subagentStatusLabel(task.status), style = MaterialTheme.typography.labelSmall,
                            color = if (task.status.isActive()) scheme.primary else scheme.onSurfaceVariant)
                    }
                }
                if (useMiuix) {
                    MiuixSurfaceContainer(
                        onClick = click,
                        shape = SubagentQueueChipShape,
                        color = scheme.surfaceContainerHigh,
                        modifier = chipModifier,
                        content = chipContent,
                    )
                } else {
                    Surface(
                        onClick = click,
                        shape = SubagentQueueChipShape,
                        color = scheme.surfaceContainerHigh,
                        modifier = chipModifier,
                        content = chipContent,
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
    }
}

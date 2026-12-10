package com.suixing.agent.ui.chat

import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.agent.SubagentStatus
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.drawer.drawerScrollPriority
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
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

/** Optional navigation hook provided inside ChatScreen so tool cards can jump straight to a child run. */
internal val LocalOpenSubagent = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal fun subagentQueueFor(tasks: List<ChildRunSummary>, runId: String, running: Boolean): List<ChildRunSummary> =
    if (!running || runId.isBlank()) emptyList() else tasks.filter { it.parentRunId == runId }

private val SubagentQueueChipShape = RoundedCornerShape(14.dp)
private val SubagentChipModifier = Modifier.height(36.dp).widthIn(max = 240.dp)
private val SubagentChipRowModifier = Modifier.padding(horizontal = 10.dp)
private val SubagentChipNameModifier = Modifier.widthIn(max = 128.dp)
private val SubagentChipStatusModifier = Modifier.widthIn(max = 96.dp)
private val SubagentManageIconModifier = Modifier.size(14.dp)
private val SubagentChipArrangement = Arrangement.spacedBy(8.dp)
private val SubagentManageArrangement = Arrangement.spacedBy(4.dp)
private val SubagentQueueOuterModifier = Modifier.fillMaxWidth().padding(horizontal = STEER_QUEUE_INSET)
private val SubagentQueueGapModifier = Modifier.height(3.dp)
private val SubagentChipPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val SubagentChipFadeInSpec = tween<Float>(180)
private val SubagentChipFadeOutSpec = tween<Float>(120)
private val SubagentQueueArrangement = Arrangement.spacedBy(6.dp)

@Composable
private fun SubagentQueueChipContent(
    task: ChildRunSummary,
    waitingApproval: Boolean,
    activeColor: androidx.compose.ui.graphics.Color,
    approvalColor: androidx.compose.ui.graphics.Color,
    idleColor: androidx.compose.ui.graphics.Color,
) {
    val statusText = when {
        waitingApproval -> "待审批"
        task.status == SubagentStatus.RUNNING && task.currentTool.isNotBlank() -> task.currentTool
        else -> subagentStatusLabel(task.status)
    }
    val statusColor = when {
        waitingApproval -> approvalColor
        task.status.isActive() -> activeColor
        else -> idleColor
    }
    Row(
        SubagentChipRowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = SubagentChipArrangement,
    ) {
        Text(
            task.name,
            modifier = SubagentChipNameModifier,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            statusText,
            modifier = SubagentChipStatusModifier,
            style = MaterialTheme.typography.labelSmall,
            color = statusColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SubagentManageChip(
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val content: @Composable () -> Unit = {
        Row(
            SubagentChipRowModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = SubagentManageArrangement,
        ) {
            Icon(
                suixingIcon(R.drawable.ic_bot),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = SubagentManageIconModifier,
            )
            Text(
                "管理",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
        }
    }
    if (useMiuix) {
        MiuixSurfaceContainer(
            onClick = onClick,
            shape = SubagentQueueChipShape,
            color = scheme.surfaceContainerHigh,
            modifier = modifier,
        ) { content() }
    } else {
        Surface(
            onClick = onClick,
            shape = SubagentQueueChipShape,
            color = scheme.surfaceContainerHigh,
            modifier = modifier,
        ) { content() }
    }
}

/** Same 36dp capsule language as the existing queue above the input field. */
@Composable
internal fun SubagentInlineQueue(
    chatId: String,
    runId: String,
    running: Boolean,
    onSelect: (String) -> Unit,
    onOpenList: (() -> Unit)? = null,
) {
    val summaryFlow = remember(chatId) { SubagentRecords.summaries(chatId) }
    val queue by remember(summaryFlow, runId, running) {
        summaryFlow.map { subagentQueueFor(it, runId, running) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = remember(summaryFlow, runId, running) {
            val initial = (summaryFlow as? kotlinx.coroutines.flow.StateFlow<List<ChildRunSummary>>)?.value.orEmpty()
            subagentQueueFor(initial, runId, running)
        },
    )
    if (queue.isEmpty()) return
    val pendingIds by remember {
        Core.gate.pending.map { it.keys }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember { Core.gate.pending.value.keys })
    val queueScroll = rememberLazyListState()
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    Column(SubagentQueueOuterModifier) {
        LazyRow(state = queueScroll, modifier = Modifier.drawerScrollPriority { delta ->
            if (delta < 0f) queueScroll.canScrollForward else queueScroll.canScrollBackward
        },
            horizontalArrangement = SubagentQueueArrangement, verticalAlignment = Alignment.CenterVertically) {
            items(queue, key = { it.id }, contentType = { "subagent-queue" }) { task ->
                val click = remember(task.id, onSelect) { { onSelect(task.id) } }
                val waitingApproval = task.id in pendingIds
                // Chips glide into place as child runs start and finish instead of snapping.
                val chipModifier = remember(this) {
                    Modifier
                        .animateItem(
                            fadeInSpec = SubagentChipFadeInSpec,
                            placementSpec = SubagentChipPlacementSpec,
                            fadeOutSpec = SubagentChipFadeOutSpec,
                        )
                        .then(SubagentChipModifier)
                }
                if (useMiuix) {
                    MiuixSurfaceContainer(
                        onClick = click,
                        shape = SubagentQueueChipShape,
                        color = scheme.surfaceContainerHigh,
                        modifier = chipModifier,
                    ) {
                        SubagentQueueChipContent(task, waitingApproval, scheme.primary, scheme.error, scheme.onSurfaceVariant)
                    }
                } else {
                    Surface(
                        onClick = click,
                        shape = SubagentQueueChipShape,
                        color = scheme.surfaceContainerHigh,
                        modifier = chipModifier,
                    ) {
                        SubagentQueueChipContent(task, waitingApproval, scheme.primary, scheme.error, scheme.onSurfaceVariant)
                    }
                }
            }
            if (onOpenList != null) {
                item(key = "__manage__", contentType = "subagent-manage") {
                    SubagentManageChip(onClick = onOpenList, modifier = SubagentChipModifier)
                }
            }
        }
        Spacer(SubagentQueueGapModifier)
    }
}

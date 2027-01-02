
package com.suixing.agent.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.agent.SUBAGENT_TOOL_NAMES
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.agent.R
import com.suixing.agent.agent.StreamStats
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.ui.chat.markdown.MarkdownText
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest

private val ExpandChevronBoxModifier = Modifier.size(24.dp)
private val ExpandChevronIconBaseModifier = Modifier.size(16.dp)
private val ExpandChevronRotatedModifier = ExpandChevronIconBaseModifier.graphicsLayer { rotationZ = 180f }
private val ReasoningBlankSpacerModifier = Modifier.height(4.dp)
private val ReasoningChainEndModifier = Modifier.height(0.dp)
private val ProcessMetaGapModifier = Modifier.width(7.dp)
private val ProcessHeaderGapModifier = Modifier.width(8.dp)
private val ProcessHeaderIconModifier = Modifier.size(16.dp)
private val ToolStaticIconModifier = Modifier.size(14.dp)
private val StreamingSpinnerGapModifier = Modifier.width(2.dp)
private val StreamingSpinnerBoxModifier = Modifier.size(14.dp)
private val NestedChainIndentModifier = Modifier.padding(start = 44.dp, top = 0.dp)
private val ToolCopyButtonModifier = Modifier.size(28.dp)
private val ToolCopyIconModifier = Modifier.size(14.dp)
private val FailedToolBarModifier = Modifier.width(3.dp).heightIn(min = 16.dp)
private val FillMaxWidthModifier = Modifier.fillMaxWidth()
private val ToolSpinnerGapModifier = Modifier.width(6.dp)
private val FailedToolOutputLineModifier = FillMaxWidthModifier.padding(start = 11.dp)
private val NestedReasoningModifier = FillMaxWidthModifier.padding(vertical = 4.dp)
private val ReasoningChainArrangement = Arrangement.spacedBy(2.dp)
private val SummaryBodyArrangement = Arrangement.spacedBy(0.dp)
private val SteerPaddedRowModifier = FillMaxWidthModifier.padding(top = 6.dp)

private val ExpandChevronTweenSpec = tween<Float>(durationMillis = 180, easing = FastOutSlowInEasing)

@OptIn(ExperimentalFoundationApi::class)
private val ReasoningCacheWindow = LazyLayoutCacheWindow(aheadFraction = 0.5f, behindFraction = 0.25f)

/** Shared 24dp expand/collapse chevron rotated in [graphicsLayer] (0° ↔ 180°). */
@Composable
internal fun ExpandChevron(expanded: Boolean) {
    val initialExpanded = remember { expanded }
    var animated by remember { mutableStateOf(false) }
    if (!animated && expanded != initialExpanded) {
        animated = true
    }
    val chevronModifier = if (!animated) {
        if (expanded) ExpandChevronRotatedModifier else ExpandChevronIconBaseModifier
    } else {
        val rotation = remember { Animatable(if (initialExpanded) 180f else 0f) }
        LaunchedEffect(expanded) {
            rotation.animateTo(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = ExpandChevronTweenSpec,
            )
        }
        remember(rotation) {
            ExpandChevronIconBaseModifier.graphicsLayer { rotationZ = rotation.value }
        }
    }
    Box(ExpandChevronBoxModifier, contentAlignment = Alignment.Center) {
        Icon(
            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = chevronModifier,
        )
    }
}

/**
 * How wide a process block's own name may get before it starts yielding.
 *
 * A name is short by nature — 「思考过程」 is four characters, `run_shell` nine — so it is never
 * given a share of the row to fill: it takes what it needs and hands the rest to the status and
 * the preview beside it. The cap only stops a long MCP name from eating the whole header.
 */
internal val PROCESS_TITLE_MAX = 160.dp
private val ToolTitleMaxModifier = Modifier.widthIn(max = PROCESS_TITLE_MAX)

/**
 * TranscriptPosition 的手势保护基准；动画本身按内容高度选时长。
 *
 * 180 → 220（用户：「慢一点点，不要太生硬即可」）：180ms 对整块卡片来说收得太急，末尾像"啪"地
 * 停住；不能改这个值，因为 [TranscriptPosition] 用它设置手势保护窗口。RevealHeight 以它为收起
 * 时长曲线的缩放基准，但每次动画仍按 dp 高度选时长，短收起可以短于 220ms。
 */
internal const val PROCESS_EXPAND_MS = 220


/** Read by the reveal coroutine, so dragging does not invalidate transcript rows. */
internal val LocalChatScroll = compositionLocalOf<ChatScroll?> { null }


/**
 * 外观 → 打字机效果（默认开）。只落在**两个**流式渲染点上：正文的 Markdown 与思考块。
 * 用 composition local 而不是逐层传参，是因为这两点离设置有好几层，而参数要穿过折叠卡片、
 * 工具块、轮次渲染器。
 */
internal val LocalTypewriter = compositionLocalOf { true }

/**
 * 卡片级可点块的按下反馈：**整块背景压暗**，不用涟漪。
 *
 * M3 的 `ripple()` 是 bounded 的：半径＝触摸点到本节点**最远角**的距离。放在一个又高又宽的卡片上，
 * 它画出来就是一个大圆（被圆角裁掉一半仍是个圆），与「这一块被按下了」的预期完全不是一回事 ——
 * 用户看到的就是「为什么是个圆形」。这里换成整块 8% 的 onSurface 叠色，形状与可见圆角一致，
 * 松手即恢复。
 *
 * 只给**卡片级**的可点块用（工具行、折叠卡片的表头、检查点卡）；单行小按钮（图标按钮、菜单行、
 * 26dp 的圆形动作）保留 M3 原生涟漪，那才是涟漪本来该有的样子。
 *
 * 没有复用 `suixingClickable`：它的两个重载都把 `indication = ripple()` 写死了，没有留出
 * 「不要涟漪」的入口。
 */
@Stable
internal class BlockPressInteractionSource : MutableInteractionSource {
    private var _interactions: MutableSharedFlow<Interaction>? = null
    override val interactions: Flow<Interaction>
        get() = _interactions ?: MutableSharedFlow<Interaction>(
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        ).also { _interactions = it }

    private var pressedCount = 0
    internal var onPressedChanged: (() -> Unit)? = null
    internal val isPressed: Boolean
        get() = pressedCount > 0

    override suspend fun emit(interaction: Interaction) {
        updatePressed(interaction)
        _interactions?.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        updatePressed(interaction)
        return _interactions?.tryEmit(interaction) ?: true
    }

    private fun updatePressed(interaction: Interaction) {
        val wasPressed = pressedCount > 0
        when (interaction) {
            is PressInteraction.Press -> pressedCount++
            is PressInteraction.Release, is PressInteraction.Cancel ->
                if (pressedCount > 0) pressedCount--
        }
        if (wasPressed != (pressedCount > 0)) {
            onPressedChanged?.invoke()
        }
    }
}

private data class BlockPressOverlayElement(
    val source: BlockPressInteractionSource,
    val color: Color,
) : ModifierNodeElement<BlockPressOverlayNode>() {
    override fun create(): BlockPressOverlayNode = BlockPressOverlayNode(source, color)
    override fun update(node: BlockPressOverlayNode) {
        node.update(source, color)
    }
    override fun InspectorInfo.inspectableProperties() {
        name = "blockPressOverlay"
        properties["color"] = color
    }
}

private class BlockPressOverlayNode(
    private var source: BlockPressInteractionSource,
    private var color: Color,
) : Modifier.Node(), DrawModifierNode {
    private val invalidate = { invalidateDraw() }

    override fun onAttach() {
        source.onPressedChanged = invalidate
    }

    override fun onDetach() {
        if (source.onPressedChanged === invalidate) {
            source.onPressedChanged = null
        }
    }

    fun update(newSource: BlockPressInteractionSource, newColor: Color) {
        if (source !== newSource) {
            if (source.onPressedChanged === invalidate) {
                source.onPressedChanged = null
            }
            source = newSource
            if (isAttached) {
                source.onPressedChanged = invalidate
            }
            invalidateDraw()
        }
        if (color != newColor) {
            color = newColor
            if (source.isPressed) invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        if (source.isPressed) {
            drawRect(color)
        }
        drawContent()
    }
}

@Composable
internal fun Modifier.blockPress(shape: Shape, expanded: Boolean? = null, label: String? = null, onClick: () -> Unit): Modifier {
    val position = LocalTranscriptPosition.current
    val interaction = remember { BlockPressInteractionSource() }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val pressOverlay = remember(onSurface) { onSurface.copy(alpha = 0.08f) }
    val clickLabel = remember(label, expanded) {
        label?.let { (if (expanded == true) "折叠" else "展开") + it }
    }
    val handleClick = remember(position, onClick) {
        {
            position?.pauseForUserChange()
            onClick()
        }
    }
    val pressModifier = remember(shape, expanded, clickLabel, interaction, pressOverlay, handleClick) {
        Modifier
            .semantics(mergeDescendants = true) {
                if (expanded != null) stateDescription = if (expanded) "已展开" else "已折叠"
            }
            .clip(shape)
            .then(BlockPressOverlayElement(interaction, pressOverlay))
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = androidx.compose.ui.semantics.Role.Button,
                onClickLabel = clickLabel,
                onClick = handleClick,
            )
    }
    return this.then(pressModifier)
}

/** Keep the accepted 36dp row at normal sizes; grow only when scaled text needs it. */
@Composable
internal fun processHeaderHeight(): Dp {
    val style = MaterialTheme.typography.labelMedium
    val required = with(LocalDensity.current) { style.lineHeight.toDp() } + 12.dp
    return if (required <= 36.dp) 36.dp else maxOf(48.dp, required)
}


/** One monotonic height animation; the transcript owns scrolling and anchoring. */

/**
 * Which thinking blocks the user has opened or closed, for the conversation on screen.
 *
 * A block's state cannot live inside the block: the live think and the stored one it turns
 * into are two different call sites, so a `remember` there started from scratch the moment
 * the reply was saved (and with 思考过程默认展开 on, that meant a think never folded). The
 * conversation is part of every key, so two chats never share a block's switch.
 */
@Stable
internal class ReasoningExpansion(
    private val conversationId: String,
    private val entries: MutableMap<String, Boolean>,
) {
    // Live and stored bubbles are different composition groups. Protect this run's
    // viewports through hand-over, plus 16 recent historical viewports. An arbitrary
    // cap on the active run would lose the first positions when 17+ blocks remount.
    // Entries contain state only, never a job, composable, or Activity.
    private val viewports = LinkedHashMap<String, ReasoningViewport>(16, 0.75f, true)
    // Fine-grained per-key snapshot slots so toggling or settling one row never invalidates
    // unrelated visible rows sharing the conversation's backing expansion table.
    private val slotStates = HashMap<String, MutableState<Boolean?>>()
    // Per-run revision counter so summary hasOpenFold checks observe only that run's mutations
    // without eagerly allocating a MutableState slot for every collapsed child tool call.
    private val runRevisions = HashMap<String, MutableIntState>()
    private var protectedPrefix: String? = null
    private var historicalViewports = 0
    /** The screen supplies only interaction/visibility, never the engine's running state. */
    var holdCompletion: (String) -> Boolean = { false }
    private var settledPresentationRun: String? = null

    fun protectRun(runId: String) {
        val prefix = "$runId:"
        if (protectedPrefix == prefix) return
        protectedPrefix = prefix
        settledPresentationRun = null
        historicalViewports = viewports.keys.count { !isProtected(it) }
        trimHistoricalViewports()
    }

    fun isProtectedRun(runId: String): Boolean = protectedPrefix == "$runId:"

    fun viewport(blockId: String): ReasoningViewport {
        viewports[blockId]?.let { return it }
        val state = ReasoningViewport()
        viewports[blockId] = state
        if (!isProtected(blockId)) historicalViewports++
        trimHistoricalViewports()
        return state
    }

    fun retainedViewport(blockId: String): ReasoningViewport? = viewports[blockId]

    fun retainedProse(blockId: String): TextRevealState? = viewports[blockId]?.prose

    private fun isProtected(blockId: String): Boolean = protectedPrefix?.let { blockId.startsWith(it) } == true

    private fun trimHistoricalViewports() {
        if (historicalViewports <= 16) return
        val oldest = viewports.entries.iterator()
        while (historicalViewports > 16 && oldest.hasNext()) {
            if (!isProtected(oldest.next().key)) {
                oldest.remove()
                historicalViewports--
            }
        }
    }

    private fun slotState(fullKey: String): MutableState<Boolean?> =
        slotStates.getOrPut(fullKey) {
            mutableStateOf(Snapshot.withoutReadObservation { entries[fullKey] })
        }

    private fun runRevision(scopeKey: String): MutableIntState =
        runRevisions.getOrPut(scopeKey) { mutableIntStateOf(0) }

    /** Read without snapshot subscription or slot allocation. */
    fun peek(blockId: String): Boolean? = Snapshot.withoutReadObservation { entries["$conversationId:$blockId"] }

    /** Null while this block has no opinion of its own. */
    fun stored(blockId: String): Boolean? = slotState("$conversationId:$blockId").value

    fun set(blockId: String, expanded: Boolean) {
        val fullKey = "$conversationId:$blockId"
        val previous = Snapshot.withoutReadObservation { entries[fullKey] }
        entries[fullKey] = expanded
        slotStates[fullKey]?.let { slot ->
            if (slot.value != expanded) slot.value = expanded
        }
        if (previous != expanded) {
            val scopeKey = blockId.substringBefore(':')
            runRevisions[scopeKey]?.let { it.intValue++ }
        }
    }

    fun completionDeferred(runId: String): Boolean =
        protectedPrefix == "$runId:" && settledPresentationRun != runId && holdCompletion(runId)

    /** Commit only the expansion actually presented, after the reader's gesture has ended. */
    fun settleSummary(runId: String, expanded: Boolean, deferred: Boolean) {
        if (deferred) return
        if (protectedPrefix == "$runId:") settledPresentationRun = runId
        if (peek(summarySlot(runId)) == null) set(summarySlot(runId), expanded)
    }

    fun hasOpenFold(parts: List<Part>, runId: String,
                    slots: List<String?> = processFoldSlots(parts, runId),
                    indices: IntRange = parts.indices): Boolean {
        runRevision(runId).intValue
        var lastScope = runId
        var skipUntil = indices.first
        for (index in indices) {
            if (index < skipUntil) continue
            val slot = slots[index] ?: continue
            val scope = slot.substringBefore(':')
            if (scope != lastScope) {
                runRevision(scope).intValue
                lastScope = scope
            }
            if (parts[index] is Part.Thinking) {
                val group = peek("$slot:steps")
                if (group != null) {
                    val end = earlierStepsEnd(parts, index, indices.last + 1)
                    if (end > index) {
                        if (group) return true
                        skipUntil = end
                        continue
                    }
                }
            }
            val slotState = peek(slot)
            if (slotState == true) return true
            val tool = parts[index] as? Part.Tools ?: continue
            if (slotState != false) {
                for (callIndex in tool.calls.indices) {
                    if (peek("$slot:call:$callIndex") == true) return true
                }
            }
        }
        return false
    }

    fun summaryExpanded(parts: List<Part>, runId: String, streaming: Boolean,
                        slots: List<String?> = processFoldSlots(parts, runId),
                        deferred: Boolean = completionDeferred(runId)): Boolean =
        stored(summarySlot(runId)) ?: (streaming || deferred || hasOpenFold(parts, runId, slots))


}

@Stable
internal class ReasoningViewport {
    private val tableChildren = HashMap<Int, ReasoningViewport>()
    fun table(index: Int): ReasoningViewport = tableChildren.getOrPut(index) { ReasoningViewport() }
    private var segmentChildren: HashMap<Int, ReasoningViewport>? = null
    fun segment(index: Int): ReasoningViewport =
        (segmentChildren ?: HashMap<Int, ReasoningViewport>(4).also { segmentChildren = it })
            .getOrPut(index) { ReasoningViewport() }
    fun retainedSegment(index: Int): ReasoningViewport? = segmentChildren?.get(index)
    val prose = TextRevealState()
    private var liveMarkdown: com.suixing.agent.ui.chat.markdown.LiveBlocks? = null
    fun growingMarkdown(): com.suixing.agent.ui.chat.markdown.LiveBlocks =
        liveMarkdown ?: com.suixing.agent.ui.chat.markdown.LiveBlocks().also { liveMarkdown = it }
    fun retainedMarkdown(): com.suixing.agent.ui.chat.markdown.LiveBlocks? = liveMarkdown
    fun releaseMarkdown(expected: com.suixing.agent.ui.chat.markdown.LiveBlocks? = null) {
        if (expected != null && liveMarkdown !== expected) return
        liveMarkdown?.releaseInline()
        liveMarkdown = null
        if (expected == null) {
            segmentChildren?.values?.forEach { it.releaseMarkdown() }
        }
    }
    val listState by lazy { LazyListState() }
    val scrollState by lazy { ScrollState(0) }
    var follow by mutableStateOf(true)
}

internal fun summarySlot(runId: String): String = "$runId:summary"

/** Last prose and anything that arrived after it stay in source order outside the process card. */
internal fun processTailStart(parts: List<Part>): Int =
    parts.indexOfLast { it is Part.Text }.takeIf { it >= 0 } ?: parts.size

internal fun processSteerTopPadding(previous: Part?): Dp = if (previous is Part.Steer) 6.dp else 0.dp

/** Keep only the index for this row. The renderer always reads text from the current parts. */
internal class ProcessLayoutCache(private val runId: String) {
    private var previous: ProcessLayout? = null

    fun layout(parts: List<Part>): ProcessLayout =
        previous?.takeIf { it.matches(parts) } ?: ProcessLayout(parts, runId).also { previous = it }
}

internal class ProcessLayout(private val source: List<Part>, runId: String) {
    val foldSlots = processFoldSlots(source, runId)
    val textSlots = processTextSlots(source, runId)
    val tailStart = processTailStart(source)
    val pinned = (0 until tailStart).filter { index ->
        val part = source[index]
        part is Part.Prompt || part is Part.Tools && part.calls.any { it.standalone || !it.done || !it.ok || it.preparing }
    }
    val thoughtCount = source.count { it is Part.Thinking }
    val callCount = source.sumOf { (it as? Part.Tools)?.calls?.size ?: 0 }

    fun matches(parts: List<Part>): Boolean {
        if (parts === source) return true
        if (parts.size != source.size || parts.isEmpty()) return false
        val tail = parts.last()
        val before = source.last()
        when (tail) {
            is Part.Thinking -> if (before !is Part.Thinking || before.runId != tail.runId) return false
            is Part.Text -> if (before !is Part.Text || before.text.isBlank() != tail.text.isBlank()) return false
            else -> return false
        }
        for (i in 0 until parts.lastIndex) if (parts[i] !== source[i]) return false
        return true
    }
}

/** Only archive a completed pair when the next thought has actually arrived. */
internal fun earlierStepsEnd(parts: List<Part>, start: Int, until: Int): Int {
    val first = parts[start] as? Part.Thinking ?: return start
    var index = start
    while (index + 2 < until) {
        val tools = parts[index + 1] as? Part.Tools ?: break
        val next = parts[index + 2] as? Part.Thinking ?: break
        if (next.runId != first.runId ||
            tools.calls.any { !it.done || !it.ok || it.preparing || it.standalone }) break
        index += 2
    }
    return index
}

@Composable
internal fun ProcessSteps(
    parts: List<Part>,
    from: Int,
    until: Int,
    slots: List<String?>,
    expansion: ReasoningExpansion,
    showAll: Boolean,
    concise: Boolean = false,
    streaming: Boolean = false,
    item: @Composable (Int) -> Unit,
) {
    var index = from
    while (index < until) {
        val start = index
        val summary = if (concise) remember(IdentityKey(slots), start, streaming) {
            conciseStep(parts, start, streaming)
        } else null
        val end = summary?.end ?: if (showAll || concise || parts[start] !is Part.Thinking) start else {
            remember(IdentityKey(slots), start, until) { earlierStepsEnd(parts, start, until) }
        }
        if (end == start) {
            item(index++)
            continue
        }
        val slot = remember(slots[start], concise) { if (concise) "${slots[start]}:concise" else "${slots[start]}:steps" }
        key(slot) {
            val expanded = expansion.stored(slot) ?: if (concise) false else remember(expansion, IdentityKey(slots), end) {
                derivedStateOf { expansion.hasOpenFold(parts, slot.substringBefore(':'), slots, start until end) }
            }.value
            val preview = if (concise) null else remember(IdentityKey(slots), start, end) {
                val calls = (start + 1 until end step 2).sumOf { (parts[it] as Part.Tools).calls.size }
                "思考 ${(end - start) / 2} 段 · 工具 $calls 个"
            }
            ProcessCard(
                icon = com.suixing.agent.ui.components.suixingIcon(summary?.icon ?: R.drawable.ic_chart_column),
                title = summary?.title ?: "此前步骤",
                preview = preview,
                expanded = expanded,
                onToggle = { expansion.set(slot, !expanded) },
                contentBottomPadding = 0.dp,
            ) {
                for (i in start until end) item(i)
            }
        }
        index = end
    }
}

/** One pass preserves raw-run think ordinals and the preceding tool-call count. */
internal fun processFoldSlots(parts: List<Part>, runId: String): List<String?> {
    val thinks = HashMap<String, Int>()
    var calls = 0
    var prompts = 0
    return parts.map { part ->
        when (part) {
            is Part.Thinking -> {
                val ordinal = thinks[part.runId] ?: 0
                thinks[part.runId] = ordinal + 1
                "${part.runId.ifEmpty { runId }}:$ordinal"
            }
            is Part.Tools -> "$runId:tools:$calls".also { calls += part.calls.size }
            is Part.Prompt -> "$runId:prompt:${prompts++}"
            is Part.Compress -> "$runId:compression:${part.checkpoint.id}"
            else -> null
        }
    }
}

/**
 * One pass assigns stable per-run ordinals to prose parts across live/stored handover.
 * Non-blank prose uses consecutive ordinals so live-only parts (such as Compress or blank
 * fragments omitted by groupRows) never shift a prose block's reading/viewport key.
 */
internal fun processTextSlots(parts: List<Part>, runId: String): List<String?> {
    var textOrdinal = 0
    var blankOrdinal = 0
    return parts.map { part ->
        if (part is Part.Text) {
            if (part.text.isNotBlank()) "$runId:text:${textOrdinal++}"
            else "$runId:text:blank:${blankOrdinal++}"
        } else {
            null
        }
    }
}

internal fun processFoldSlot(parts: List<Part>, index: Int, runId: String): String? = when (val part = parts[index]) {
    is Part.Thinking -> thinkSlot(parts, index, runId)
    is Part.Prompt -> "$runId:prompt:${(0 until index).count { parts[it] is Part.Prompt }}"
    is Part.Tools -> {
        var before = 0
        for (i in 0 until index) before += (parts[i] as? Part.Tools)?.calls?.size ?: 0
        "$runId:tools:$before"
    }
    is Part.Compress -> "$runId:compression:${part.checkpoint.id}"
    else -> null
}

/**
 * Which slot a thinking block occupies in the screen's table of open blocks.
 *
 * The key is the run that produced the think plus how many thinks that run had already
 * produced — not the composable's position, and not the message id, because neither of
 * those is shared by the live block and the stored message that replaces it. The run id is:
 * the engine stamps it on the message it saves, so the same think answers to the same key
 * on both sides of the hand-over. [fallback] covers a message stored before runs were keyed.
 */
internal fun thinkSlot(parts: List<Part>, index: Int, fallback: String): String {
    val part = parts.getOrNull(index) as? Part.Thinking ?: return index.toString()
    // 一次遍历数「同一 run 在这一段之前已经有几段思考」：原来 `parts.take(index)` 每次都分配
    // 一个中间 list —— 卡片里每段思考调一次，展开体里每段再调一次，纯属白分配。
    var before = 0
    for (i in 0 until index) {
        val earlier = parts[i]
        if (earlier is Part.Thinking && earlier.runId == part.runId) before++
    }
    return "${part.runId.ifEmpty { fallback }}:$before"
}

internal fun reasoningPreview(text: String): String {
    val start = text.indexOfFirst { !it.isWhitespace() }
    if (start < 0) return ""
    var end = text.indexOf('\n', start).takeIf { it >= 0 } ?: text.length
    while (end > start && text[end - 1].isWhitespace()) end--
    return text.substring(start, end)
}

/**
 * The model's thinking, folded into the reply's own card.
 *
 * It is drawn in its own [LazyColumn] so a 10k-character chain of thought only ever
 * composes the handful of lines on screen — laying the whole string out as one [Text] is
 * what makes a long think stutter. Whether it is open is not remembered here: it is a row
 * of the screen's [ReasoningExpansion] table, so the choice outlives this composable and
 * survives the hand-over from the live row to the stored message.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ReasoningBlock(
    text: String,
    streaming: Boolean,
    /** The run can still be live after this individual think stopped growing. */
    runStreaming: Boolean = streaming,
    /** Preserve an untouched live block's shape while its completed run is being touched. */
    preserveLiveExpansion: Boolean = false,
    /** This block's slot in the screen's table: see [thinkSlot]. */
    blockId: String,
    expansion: ReasoningExpansion,
    reasoningTokens: Int = 0,
    elapsedMs: Long = 0,
    /**
     * 外观 → 历史思考块默认展开 ([AppSettings.expandReasoning]): what a block does when the
     * user has never touched its header. A block that is still arriving is always open — it is
     * the reason to run a thinking model, and watching it arrive is the point. One that has
     * settled opens only if this is on: with it off, the transcript stays a transcript, and the
     * header tap is the way into any think the reader wants in full.
     */
    expandReasoning: Boolean = true,
    /**
     * Inside an expanded summary card the block is a row of the card's grid, not a
     * card of its own: no surface, no second header height — just the icon slot, the
     * title and the chain, lined up with the tool rows beside it.
     */
    nested: Boolean = false,
    /** How tall the chain's inner scroll may grow; the appearance page owns it. */
    maxHeight: Dp = 180.dp,
    /**
     * 外观 → 思考块跟随最新: whether the chain's own scroll chases its tail while the think
     * streams. A parameter rather than a composition local because this is the one value the
     * nested rows already carry [maxHeight] for, and a second hidden channel for a second
     * boolean is how two sources of the same truth start to disagree. Defaults to true, which
     * is what the block did before the switch existed.
     */
    followReasoning: Boolean = true,
) {
    // Open unless the user closed it. Both halves of the report are answered here: a block used
    // to fold itself the moment its answer landed, and — past 200 lines — to draw only its first
    // 200 with a 「展开全部 N 行」 button, so the chain being read was replaced by a control the
    // moment it grew. The chain is now drawn whole (its height cap below is the bound, not its
    // length), and the only thing that closes a block is a tap on its own header — recorded in
    // the expansion table, which outlives the hand-over from the live row to the stored message.
    //
    // What a block nobody has touched does is the one thing the appearance setting still decides:
    // a think that is still arriving is open (watching it arrive is why the model was asked to
    // think), and one that has settled follows 历史思考块默认展开. Off, a finished think folds to
    // its header — the reader's tap is the way in, and the table remembers it per conversation.
    val expanded = expansion.stored(blockId) ?: (streaming || preserveLiveExpansion || (!runStreaming && expandReasoning))
    val prose = if (streaming) expansion.viewport(blockId).prose else expansion.retainedProse(blockId)
    val shown = if (prose == null) text else rememberTypedText(
        text = text,
        enabled = streaming,
        startAtZero = true,
        retained = prose,
    )
    // **remember 真正的依赖**（原来每帧一个 buildList）：`meta` 只由这两个数决定。
    val meta = remember(reasoningTokens, elapsedMs) {
        buildList<String> {
            if (reasoningTokens > 0) add("$reasoningTokens tokens")
            if (elapsedMs > 0) add(formatDuration(elapsedMs))
        }
    }
    val firstLineCache = remember(blockId) { arrayOfNulls<String>(2) }
    val firstLine = remember(shown) {
        val cachedPrefix = firstLineCache[0]
        val cachedPreview = firstLineCache[1]
        if (cachedPrefix != null && cachedPreview != null && shown.startsWith(cachedPrefix)) {
            cachedPreview
        } else {
            val preview = reasoningPreview(shown)
            val start = shown.indexOfFirst { !it.isWhitespace() }
            val nl = if (start >= 0) shown.indexOf('\n', start) else -1
            if (nl >= 0) {
                firstLineCache[0] = shown.substring(0, nl + 1)
                firstLineCache[1] = preview
            } else {
                firstLineCache[0] = null
                firstLineCache[1] = null
            }
            preview
        }
    }
    // The chain itself, shared by both shapes: a think with no text at all (the
    // endpoint reported time but no chain) must not render as an empty slab, and a
    // monster chain stays bounded at 320dp of lazy list that follows its tail while
    // the think streams.
    val chain: @Composable () -> Unit = {
        if (firstLine.isEmpty()) {
            if (!streaming && text.isBlank()) Text(
                text = "（本段无思考文本）",
                style = thinkingStyle(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val lines = if (streaming || shown !== text) {
                val splitter = remember { IncrementalLines() }
                remember(shown) { splitter.linesFor(shown) }
            } else {
                remember(text) { IndexedTextLines(text, universalNewlines = false) }
            }
            val cursorAt = if (streaming) lines.lastIndex else -1
            // Top-anchored lines keep an already-read wrapped line still while its tail grows.
            val viewport = remember(expansion, blockId) { expansion.viewport(blockId) }
            val inner = viewport.listState
            val lineCount by rememberUpdatedState(lines.size)
            // A completed user scroll away from the bottom stops following; reaching
            // the bottom resumes it. Content growth alone must not disable following.
            LaunchedEffect(inner) {
                inner.interactionSource.interactions.collect { interaction ->
                    if (interaction is DragInteraction.Start) viewport.follow = false
                }
            }
            LaunchedEffect(inner) {
                // This list always has a line once mounted. Stop observing layout after
                // its first measure so each scroll offset cannot wake the follow policy.
                snapshotFlow { inner.layoutInfo.totalItemsCount > 0 }.first { it }
                var wasScrolling = false
                snapshotFlow { if (inner.isScrollInProgress) null else inner.canScrollForward }
                    .collect { canForward ->
                        when {
                            canForward == null -> wasScrolling = true
                            else -> {
                                if (!canForward || wasScrolling) viewport.follow = !canForward
                                wasScrolling = false
                            }
                        }
                    }
            }
            // Follow only while opted in. The ordinary top anchor itself keeps a
            // reader still when a wrapped line or later lines grow below them.
            LaunchedEffect(inner, expanded, followReasoning) {
                if (!expanded || !followReasoning) return@LaunchedEffect
                snapshotFlow {
                    inner.canScrollForward to viewport.follow
                }.collect { (offBottom, follow) ->
                    if (follow && offBottom && !inner.isScrollInProgress) inner.scrollToItem(lineCount)
                }
            }
            val thoughtStyle = thinkingStyle()
            val thoughtColor = MaterialTheme.colorScheme.onSurfaceVariant
            val reasoningListModifier = remember(maxHeight) { FillMaxWidthModifier.heightIn(max = maxHeight) }
            LazyColumn(
                state = inner,
                cacheWindow = ReasoningCacheWindow,
                reverseLayout = false,
                modifier = reasoningListModifier,
                contentPadding = BlockTopContentPadding,
                verticalArrangement = ReasoningChainArrangement,
            ) {
                items(
                    count = lines.size,
                    key = { index -> index },
                    contentType = { index ->
                        val line = lines[index]
                        if (line.isBlank() && !(streaming && index == cursorAt)) "reasoning-blank" else "reasoning-line"
                    },
                ) { index ->
                    val line = lines[index]
                    if (line.isBlank()) {
                        if (streaming && index == cursorAt) {
                            MarkdownText(
                                text = "",
                                style = thoughtStyle,
                                color = thoughtColor,
                                cursor = true,
                            )
                        } else if (index > 0) {
                            Spacer(ReasoningBlankSpacerModifier)
                        }
                    } else {
                        SelectableWhenArmed(enabled = !(streaming && index == cursorAt)) {
                            MarkdownText(
                                text = line,
                                style = thoughtStyle,
                                color = thoughtColor,
                                modifier = Modifier,
                                cursor = streaming && index == cursorAt,
                            )
                        }
                    }
                }
                // Zero-height terminal item provides exact bottom following when the final line wraps.
                item(key = "reasoning-end", contentType = "reasoning-end") { Spacer(ReasoningChainEndModifier) }
            }
        }
    }
    val defaultExpanded = streaming || preserveLiveExpansion || (!runStreaming && expandReasoning)
    val latestDefaultExpanded = rememberUpdatedState(defaultExpanded)
    val toggle = remember(expansion, blockId) {
        {
            val current = expansion.stored(blockId) ?: latestDefaultExpanded.value
            expansion.set(blockId, !current)
        }
    }
    val status: @Composable () -> Unit = {
        meta.forEachIndexed { index, item ->
            if (index > 0) Spacer(ProcessMetaGapModifier)
            ProcessStatus(item)
        }
        if (streaming) {
            // 用户口径三次叠加：先「运行中的 icon 左右间距不一致」⇒ 放进方槽居中；
            // 再「左右边距小一点」⇒ 7dp → 4dp；再「再小一点」⇒ 4dp → 2dp。
            // **这一处故意不跟 meta 项的 7dp 走**：spinner 是图标不是文字，和「256 tokens」读成一组太松。
            Spacer(StreamingSpinnerGapModifier)
            Box(
                modifier = StreamingSpinnerBoxModifier,
                contentAlignment = Alignment.Center,
            ) {
                ProcessSpinner(MaterialTheme.colorScheme.primary)
            }
            Spacer(StreamingSpinnerGapModifier)
        }
    }
    if (nested) {
        // **平铺的折叠块**（用户：「思考块就是折叠块的啊，展开还是虚拟列表啊」+「要的就是平铺」）：
        // 外层不再套卡片底（见 ProcessCard），这一块自己是一条折叠条 —— 表头（图标 + 思考过程 +
        // 段信息 + 箭头）+ 展开后仍是虚拟列表（chain 里的 LazyColumn，逐行虚拟化、高度有上限）。
        Column(NestedReasoningModifier) {
            val nestedHeaderHeight = processHeaderHeight()
            val nestedHeaderBase = remember(nestedHeaderHeight) { FillMaxWidthModifier.height(nestedHeaderHeight) }
            Row(
                modifier = nestedHeaderBase
                    // 整块按下反馈（见 blockPress）：平铺后这一行就是折叠条本体，涟漪是小圆角矩形。
                    .blockPress(MaterialTheme.shapes.small, expanded, "思考过程", onClick = toggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(ExpandChevronBoxModifier, contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_brain),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = ProcessHeaderIconModifier,
                    )
                }
                Spacer(ProcessHeaderGapModifier)
                Text(
                    text = "思考过程",
                    style = processHeaderStyle(),
                    modifier = Modifier.centerProcessLabel(processHeaderStyle()),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (meta.isNotEmpty()) Spacer(ProcessHeaderGapModifier)
                status()
                if (!expanded && firstLine.isNotEmpty()) {
                    Spacer(ProcessHeaderGapModifier)
                    Text(
                        text = firstLine,
                        style = metaStyle(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // The row's one flexible slot, exactly as in [ProcessCard]: the preview
                        // eats the leftover so the chevron sits on the right edge.
                        modifier = Modifier.weight(1f).centerProcessLabel(metaStyle()),
                    )
                }
                ExpandChevron(expanded)
            }
            // 和第一层（ProcessCard）走同一条路径（用户：「第一层折叠能自适应，多个工具展开
            // 就全都往上展」）：`AnimatedVisibility(expandVertically)` 只改高度、不碰列表，
            // 底锚下长出来的那一截只能往上顶；RevealHeight 每帧把增长量反向补进列表，块顶边
            // 才不动。淡入淡出随之取消 —— 第一层本来就没有，两层的观感才一致。
            RevealHeight(visible = expanded, durationMs = PROCESS_EXPAND_MS) {
                // 虚拟列表照旧（用户：「展开还是虚拟列表啊」）：chain 内部就是 LazyColumn，
                // 逐行虚拟化 + heightIn(max = 外观里的思考块高度) 上限。
                // top 归 0：首行边距已经放进 chain 内部列表的 contentPadding（会随滚动消失），
                // 这里再留一层就是固定不动的空白条。
                Column(NestedChainIndentModifier) { chain() }
            }
        }
    } else {
        ProcessCard(
            icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_brain),
            title = "思考过程",
            expanded = expanded,
            onToggle = toggle,
            preview = firstLine.takeIf { it.isNotEmpty() },
            // **折叠条不再挂光标**（用户截图里同一屏出现两个光标）：展开体里已经有那个
            // 跟在末字符后面的光标了，折叠条这个纯属重复。
            previewTail = null,
            trailing = status,
        ) {
            // 思考块**不加**首行间距：正文自带行高，再加一条就是用户看到的那道空白
            // （用户：「思考块分割线下面那个空白」）。工具块仍用 BLOCK_CONTENT_TOP ——
            // 那边是等宽命令/输出，字符本身贴得紧，需要一点 padding。
            chain()
        }
    }
}

/**
 * 折叠块展开后，**内容第一行**与折叠条分割线之间的间距 —— 所有块共用这一个值。
 *
 * 为什么必须是一个常量：思考块（13sp/20sp 行高）、工具块的命令（12sp 等宽）、「输出」行
 * 原本各自用自己的内边距或行高凑间距，于是三个块展开后首行上方的空隙互不相同
 * （用户：「所有块基本的东西都要保持一致」）。现在统一取它。
 */
internal val BLOCK_CONTENT_TOP = 6.dp
private val BlockTopContentPadding = PaddingValues(top = BLOCK_CONTENT_TOP)
private val ToolArgsModifier = Modifier.fillMaxWidth().padding(top = BLOCK_CONTENT_TOP)
private val OutputHeadModifier = Modifier.padding(top = BLOCK_CONTENT_TOP)
private val OutputDividerModifier = Modifier.padding(top = 6.dp)

/** 13sp / 20sp leading, scaled off bodySmall so 字号 still applies to both. */
// 两个补偿是纯配置对象，提为常量（原来每次调用新建 3 个对象）。
private val NoFontPadStyle = PlatformTextStyle(includeFontPadding = false)
private val FirstLineTopTrim = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.FirstLineTop,
)

@Composable
internal fun thinkingStyle(): TextStyle {
    val body = MaterialTheme.typography.bodySmall
    return remember(body) {
        body.copy(
        lineHeight = body.fontSize * (20f / 13f),
        // 两个补偿缺一不可：
        //  · includeFontPadding = false 去掉**字体自带**的上下 padding；
        //  · Trim.FirstLineTop 去掉**首行**分摊到的那半截行距（20sp 行高配 13sp 字号，
        //    首行上方原本还有约 3.5dp）。
        // 少了第二条，思考块的首行空隙就是 BLOCK_CONTENT_TOP + 3.5dp，而工具块只有
        // BLOCK_CONTENT_TOP —— 仍然是「不一致」，只是数值换了。
        platformStyle = NoFontPadStyle,
            lineHeightStyle = FirstLineTopTrim,
        )
    }
}

/**
 * Every tool call of one turn behind one [ProcessCard]: the header is the summary line,
 * so ten calls cost one row until the user asks for more.
 *
 * Two levels on purpose. The header opens the list of calls; a single call opens its own
 * arguments and output. Arguments are the noisy part, so they stay behind the second tap
 * even once the list is open.
 */
private class ToolBundleSummary(
    val failures: Int,
    val preparing: Boolean,
    val title: String,
    val preview: String?,
)

@Composable
internal fun ToolBundle(
    tools: List<ToolLine>,
    expansion: ReasoningExpansion,
    blockId: String,
    streaming: Boolean,
    runningTool: String? = null,
    startExpanded: Boolean = false,
) {
    val expanded = expansion.stored(blockId) ?: startExpanded
    // **每个工具独立展开**（issue #20）：原来是单个 `String?`，展开 B 会覆盖 A ——
    // 想同时对照「第 1 个的输入」和「第 3 个的输出」就得来回点。用 Set 记住所有打开的，
    // 展开新的不影响已开的。
    // 代价（issue #20 自己提的）：多个 `RevealHeight` 会同时跑动画，位置补偿的负载上升，
    // 与 #13 是同一处风险 —— 若实测位置跳动更明显，再考虑限制「最多同时开 N 个」。
    // **摘要只依赖 tools 本身**：count/标题/预览 remember 住，折叠条常驻，
    // 原来每帧都重算一遍（审计 2§A14）。
    // R4：这个 count 也是同一类 —— 它只随 tools 变，而这一行在每次重组都会被求值一遍。
    // **键要包 IdentityKey**：`tools: List<ToolLine>` 里挂着 `StoredMessage.toolOutput`
    // 与 `imagesBase64`（截图 base64），裸 List 当键会逐字符深比较这些内容。
    // 本仓库已有 6 处这么用，这里漏了。重算本体只是 count + 取首行，O(calls)。
    val toolsIdentity = IdentityKey(tools)
    val skill = tools.singleOrNull()?.takeIf { it.isSkill }
    val browser = tools.singleOrNull()?.takeIf { it.name == "browser_open" }
    val openPreview = com.suixing.agent.ui.browser.LocalPreviewBrowser.current
    val page = if (browser?.done == true && openPreview != null) {
        val root = com.suixing.agent.ui.files.LocalChatWorkspace.current
        remember(toolsIdentity, root) { browserPreviewTarget(browser.args, browser.message?.toolOutput, root) }
    } else null
    val summary = remember(toolsIdentity) {
        var failCount = 0
        var anyPreparing = false
        for (i in tools.indices) {
            val item = tools[i]
            if (item.done && !item.ok) failCount++
            if (item.preparing) anyPreparing = true
        }
        val titleText = if (tools.size == 1) {
            tools[0].name.ifBlank { "调用 1 个工具" }
        } else {
            "调用 ${tools.size} 个工具"
        }
        val previewText = tools.lastOrNull()?.let { toolArgumentPreview(it.name, it.args) }
        ToolBundleSummary(failCount, anyPreparing, titleText, previewText)
    }
    val failures = summary.failures
    val preparing = summary.preparing
    val title = when (skill?.name) {
        SKILL_LIST -> "加载技能目录"
        SKILL_READ -> "加载技能"
        else -> if (browser != null) "沙盒预览" else summary.title
    }
    val preview = summary.preview
    // Parallel calls can outlive the most recent ToolFinished event.
    val active = remember(toolsIdentity, runningTool, streaming) {
        if (!streaming) null else {
            var current: String? = null
            for (tool in tools) {
                if (tool.done || tool.preparing) continue
                current = tool.name
                if (current == runningTool) break
            }
            current
        }
    }
    val latestStartExpanded = rememberUpdatedState(startExpanded)
    val onToggle = remember(expansion, blockId) {
        {
            val current = expansion.stored(blockId) ?: latestStartExpanded.value
            expansion.set(blockId, !current)
        }
    }
    ProcessCard(
        icon = com.suixing.agent.ui.components.suixingIcon(when {
            skill != null -> R.drawable.ic_book_open
            browser != null -> R.drawable.ic_globe
            else -> R.drawable.ic_wrench
        }),
        title = title,
        expanded = expanded,
        onToggle = onToggle,
        preview = preview,
        trailing = {
            if (page != null && openPreview != null) {
                Text("小窗预览 · Beta", color = MaterialTheme.colorScheme.primary,
                    style = processHeaderStyle(),
                    modifier = Modifier.clickable { openPreview(page) }.padding(horizontal = 6.dp, vertical = 8.dp)
                        .centerProcessLabel(processHeaderStyle()))
            }
            when {
                // The name of the tool being waited on is the only useful thing the header
                // can say while it is waiting.
                active != null -> {
                    ProcessStatus(if (skill != null) "加载中" else if (browser != null) "后台渲染中" else active, MaterialTheme.colorScheme.primary)
                    Spacer(ToolSpinnerGapModifier)
                    ProcessSpinner(MaterialTheme.colorScheme.primary)
                }

                preparing -> ProcessStatus(if (skill != null) "准备加载" else "准备调用", MaterialTheme.colorScheme.primary)

                skill != null && !skill.done -> ProcessStatus("未完成", MaterialTheme.colorScheme.onSurfaceVariant)

                failures > 0 -> ProcessStatus(
                    text = if (skill != null) "加载失败" else "$failures 个失败",
                    tone = MaterialTheme.colorScheme.error,
                )

                // **「完成」用中性灰**（用户：「折叠后的多个工具的标题颜色还是黑的呀？」）：
                // 上一轮只改了单个工具（ToolDetail）的 tone，漏了「多个工具」这个折叠条的
                // 状态字 —— 它还挂着 primary（深绿 #1F6B4C），与大总结条、思考过程、以及
                // 展开后那些成功的工具行都不一致。仍在跑（runningTool）与失败（failures）保留颜色。
                else -> ProcessStatus(if (skill != null) "已加载" else "完成", MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    ) {
        // One call: the header already IS that call's row, so expanding shows its
        // detail straight away — an inner row repeating the header's own name is
        // what drew one call as two.
        if (tools.size == 1) {
            ToolDetail(
                line = tools.first(),
                listState = remember(expansion, blockId) { expansion.viewport("$blockId:call:0:output").listState },
            )
        } else {
            // **这里不用虚拟列表，也不用高度上限**（用户：3 个工具条里不该有虚拟列表，
            // 具体工具里面设虚拟列表即可，和单个工具一样）。
            // 原来是 `LazyColumn(heightIn(max = 320.dp))`：代价有两个 ——
            //  ① 工具条被 320dp 截断，第 2、3 个工具看不全，只能在条内滑动；
            //  ② 条内一滑，容器里的内容和主列表的滚动就脱节，接着折叠会让位置跳一下。
            // 改成普通 Column 后：工具条高度 == 内容高度（不被截断、不能滑动），
            // 里面的块长高多少，容器就长高多少 ⇒ 补偿和第一层用同一套算法。
            // 具体的工具内容仍然是虚拟列表（ToolDetail 自己的 180dp 上限，没动）。
            //
            // 不再加 8dp 行距：多工具里每个工具点开后的样子必须和「单个工具」一致，
            // 多一层间距就是多一层它没有的边距。
            Column(FillMaxWidthModifier) {
                for (index in tools.indices) {
                    val tool = tools[index]
                    // 每个工具**各自**点开（用户：「不是点击多个工具马上平铺各个工具」），
                    // 但彼此**不互斥**：展开第二个不会收起第一个（issue #20）。
                    // 展开后的内容与单个工具同一套（ToolRow 内部不再加缩进）。
                    key(blockId, index) {
                        val key = remember(blockId, index) { "$blockId:call:$index" }
                        val outputKey = remember(key) { "$key:output" }
                        val onRowToggle = remember(expansion, key) {
                            { expansion.set(key, !(expansion.peek(key) ?: false)) }
                        }
                        val listStateProvider = remember(expansion, outputKey) {
                            { expansion.viewport(outputKey).listState }
                        }
                        ToolRow(
                            line = tool,
                            listStateProvider = listStateProvider,
                            // 只有这一轮还在跑才转圈；历史 done=false 是中断遗留。
                            running = streaming,
                            expanded = expansion.stored(key) ?: false,
                            onToggle = onRowToggle,
                        )
                    }
                }
            }
        }
    }
}

/**
 * What a call actually did: its arguments, then its output behind a copy button, then
 * any screenshot it took. Shared by the two-level row and the single-call bundle, so
 * a live call and a settled one show the same thing.
 */
@Composable
internal fun ToolDetail(line: ToolLine, maxHeight: Dp = 180.dp, listState: LazyListState? = null) {
    val scheme = MaterialTheme.colorScheme
    val args = line.args.takeIf { it.isNotBlank() && it != "{}" }
    val output = line.message?.toolOutput?.takeIf { it.isNotBlank() }
    val rows = remember(output) { output?.let { IndexedTextLines(it, universalNewlines = true) }.orEmpty() }
    // 工具输出的「复制」：写剪贴板 + Toast（用户：「复制后给个提示」）。
    val copyOutput = rememberCopyToClipboard()
    // 与思考块同一套形态：**虚拟列表 + 高度上限**，内容比上限短时按真实高度渲染。
    // 两处刻意的差别（用户要求）：
    //  · 命令**不截断**（原来 maxLines = 2 + Ellipsis，长命令根本读不全）；
    //  · 输出不再用「固定 132dp 的滚动 Text」，而是逐行进入虚拟列表，长输出不会一次性排版。
    // 命令与输出都可选中复制（用户：「确实所有情况都要可复制」）——同上，武装制。
    SelectableWhenArmed {
    // 12sp 等宽正文样式：`MaterialTheme.typography` 是 @Composable 读取，**不能**写在
    // remember 的 lambda 里（编译器报 “@Composable invocations can only happen from …”）。
    // 先取出 typography，再 remember 派生值；下面逐行复用它。
    val bodySmall = MaterialTheme.typography.bodySmall
    val monoStyle = remember(bodySmall) { bodySmall.copy(fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
    val outputLineModifier = if (line.ok) FillMaxWidthModifier else FailedToolOutputLineModifier
    val outputListModifier = remember(maxHeight) { FillMaxWidthModifier.heightIn(max = maxHeight) }
    LazyColumn(
        outputListModifier,
        state = listState ?: rememberLazyListState(),
        cacheWindow = ReasoningCacheWindow,
    ) {
        if (args != null) {
            item(key = "args", contentType = "tool-args") {
                Text(
                    text = args,
                    style = monoStyle,
                    color = scheme.onSurfaceVariant,
                    // 上 6dp：卡片内容区顶部现在是 0，命令直接贴着折叠条分割线太挤
                    // （用户：「输入那个指令就相当于贴边了」）。只给 args 自己留，不给整块内容区留 ——
                    // 这样「只有输出」的卡片上方仍然是干净的 2dp。
                    modifier = ToolArgsModifier,
                )
            }
        }
        if (output != null) {
            if (args != null) {
                // 输入（命令/参数）与输出之间要有一条分割线：两段都是等宽小字，没有这条线
                // 读起来是连续的一大段，分不清哪是让它做的、哪是它返回的。
                item(key = "divider", contentType = "tool-divider") {
                    // 只留上方 6dp：下方再留就成了「分割线与「输出」之间 6+8=14dp」的空白
                    // （用户看出来的「这一行离分割线的间距很大」）。
                    SuixingHorizontalDivider(
                        color = scheme.outlineVariant,
                        modifier = OutputDividerModifier,
                    )
                }
            }
            item(key = "output-head", contentType = "tool-output-head") {
                // 垂直居中对齐：28dp 的复制按钮和「输出」两字的视觉中线必须重合，用 Top 对齐时
                // 图标会显得比文字高一截（用户看出来的）。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    // 卡片内容区上方已经是 0dp，所以这里固定 2dp：有输入时距分割线 2dp、
                    // 只有输出时距卡片分割线也是 2dp —— 两种卡片看起来一样。
                    modifier = OutputHeadModifier,
                ) {
                    if (!line.ok) {
                        // A failed call's output is the evidence; the bar marks it as such.
                        Box(
                            FailedToolBarModifier
                                .clip(FailedToolBarShape)
                                .background(scheme.error),
                        )
                        Spacer(ProcessHeaderGapModifier)
                    }
                    // 左边标出「输出」：复制按钮在右边，左侧空着时那一行看不出是什么区段
                    // （用户：「显得左侧很空，可以在左侧写上输出二字」）。
                    Text(
                        text = "输出",
                        style = metaStyle(),
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    val onCopyOutput = remember(copyOutput, output) { { copyOutput(output) } }
                    SuixingIconButton(
                        onClick = onCopyOutput,
                        modifier = ToolCopyButtonModifier,
                    ) {
                        Icon(
                            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy),
                            contentDescription = "复制输出",
                            tint = scheme.onSurfaceVariant,
                            modifier = ToolCopyIconModifier,
                        )
                    }
                }
            }
            // 逐行进虚拟列表：行数再多也只排版可见的那些。
            items(rows.size, key = { index -> "out-$index" }, contentType = { "tool-output" }) { index ->
                Text(
                    text = rows[index],
                    style = monoStyle,
                    color = scheme.onSurfaceVariant,
                    modifier = outputLineModifier,
                )
            }
        }
    }
    }
    val message = line.message
    if (message != null && message.imageCount > 0) {
        if (message.imagesBase64.isEmpty()) {
            message.imageBase64?.let { ImageBlock(it) }
        } else {
            ImageBlocksGrid(message.imagesBase64)
        }
    }
    val openSubagent = LocalOpenSubagent.current
    if (openSubagent != null) {
        val refs = remember(line.name, output) { extractSubagentRefs(line.name, output) }
        if (refs.isNotEmpty()) {
            SubagentLinksRow(refs = refs, onOpen = openSubagent)
        }
    }
}

private val SubagentRefJson = Json { ignoreUnknownKeys = true }

/** Parse child `(id, name)` references from subagent orchestration tool JSON results. */
internal fun extractSubagentRefs(toolName: String, output: String?): List<Pair<String, String>> {
    if (toolName !in SUBAGENT_TOOL_NAMES || output.isNullOrBlank()) return emptyList()
    val trimmed = output.trim()
    if (!trimmed.startsWith("[")) return emptyList()
    val array = runCatching { SubagentRefJson.parseToJsonElement(trimmed) as? JsonArray }.getOrNull() ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: id
        id to name
    }.distinctBy { it.first }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentLinksRow(
    refs: List<Pair<String, String>>,
    onOpen: (String) -> Unit,
) {
    FlowRow(
        modifier = FillMaxWidthModifier.padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        refs.forEach { (id, name) ->
            val click = remember(id, onOpen) { { onOpen(id) } }
            SuixingTextButton(onClick = click) {
                Text("查看「$name」对话")
            }
        }
    }
}

/**
 * 工具类型 → 图标（任务7）：按工具名关键词归类，让搜索/终端/文件在卡片里一眼可分。
 * 命中不了的一律 [R.drawable.ic_wrench] —— 通用工具保持原样。
 * 顺序敏感：更具体的词放前面（如 `web_fetch` 先命中网页组）。
 */
private val TOOL_ICON_WEB = listOf("web", "search", "browse", "fetch", "url", "http")
private val TOOL_ICON_SHELL = listOf("shell", "bash", "command", "terminal", "exec")
private val TOOL_ICON_EDIT = listOf("edit", "write", "patch")
private val TOOL_ICON_FILE = listOf("file", "read", "dir", "doc")

internal fun toolIconRes(name: String): Int {
    if (name in SUBAGENT_TOOL_NAMES) return R.drawable.ic_bot
    val n = name.lowercase()
    return when {
        // 网页与搜索：web_search / web_fetch / browse / open_url / 插件搜索…
        TOOL_ICON_WEB.any { it in n } ->
            R.drawable.ic_globe
        // 终端与命令：run_shell / bash / exec…
        TOOL_ICON_SHELL.any { it in n } ->
            R.drawable.ic_terminal
        // 文件写入与编辑：edit_file / write / patch
        TOOL_ICON_EDIT.any { it in n } ->
            R.drawable.ic_file_code
        // 文件读取与列目录：read_file / list_dir
        TOOL_ICON_FILE.any { it in n } ->
            R.drawable.ic_file_text
        else -> R.drawable.ic_wrench
    }
}

@Composable
internal fun ToolRow(
    line: ToolLine,
    expanded: Boolean,
    onToggle: () -> Unit,
    /** 这一轮是否还在跑：历史里被中断落盘的 `done=false` 行不是在跑，不能永久转圈。 */
    running: Boolean = false,
    listState: LazyListState? = null,
    listStateProvider: (() -> LazyListState)? = null,
) {
    // Lowercasing the tool name + four keyword lists is pure work; a scroll or a live
    // state change must not redo it for the same row.
    val icon = remember(line.name) { toolIconRes(line.name) }
    val tone = when {
        !line.done -> MaterialTheme.colorScheme.primary
        // **成功用中性灰**（用户：「工具卡 成功改成 灰的对齐上面两个」）：
        // 大总结条与思考过程的表头都是 onSurfaceVariant，成功的工具没理由更显眼；
        // 仍在跑（primary）和失败（error）保留颜色，那两种情况才需要一眼看出来。
        line.ok -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    Column(
        FillMaxWidthModifier
            // 整块按下反馈（见 blockPress）：这一列**展开后包含整段参数与输出**，是有多高就多高
            // 的节点 —— 涟漪的半径按「到最远角的距离」算，于是画出来正是一个大圆，也就是用户
            // 截图里那个「为什么是个圆形」。
            .blockPress(MaterialTheme.shapes.small, expanded, line.name, onClick = onToggle)
            // 折叠块统一：水平 12dp 内边距与另外两处表头一致；行高加在**表头那一行**上（这一列
            // 展开后还有内容，给 Column 定高会把详情裁掉）。
    ) {
        val headerHeight = processHeaderHeight()
        val headerModifier = remember(headerHeight) { FillMaxWidthModifier.height(headerHeight) }
        Row(
            modifier = headerModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Same 24dp slot the thinking rows use, so both icon columns share one
            // left edge inside the expanded card.
            Box(ExpandChevronBoxModifier, contentAlignment = Alignment.Center) {
                if (line.done) {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(icon),
                        contentDescription = null,
                        tint = tone,
                        modifier = ProcessHeaderIconModifier,
                    )
                } else if (running && !line.preparing) {
                    // A call in flight is a spinner, not a dot: the row has to say "still
                    // working" while the model waits on it.
                    SuixingCircularProgressIndicator(
                        size = 12.dp,
                        strokeWidth = 1.5.dp,
                        color = tone,
                    )
                } else {
                    // 历史遗留的 done=false（run 被杀后落盘）：静态类型图标，不再转。
                    // 不定式进度圈按屏幕刷新率重绘，常驻卡片挂着它 = 读历史一直烧帧。
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(icon),
                        contentDescription = null,
                        tint = tone,
                        modifier = ToolStaticIconModifier,
                    )
                }
            }
            Spacer(ProcessHeaderGapModifier)
            Text(
                text = line.name,
                style = processHeaderStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // **标题也要上色**（用户：「调用xx个工具下的次折叠条的工具的标题还是黑色的」）：
                // 这里原来没传 color，于是回落到 `LocalContentColor`（= onSurface #161D19，近黑）。
                // 同一行的图标和状态字早已用 `tone`，只有标题漏了 —— 补上后三个元素同一色系：
                // 成功 = onSurfaceVariant（中性灰，与大总结条/思考过程同色）、运行中 = primary、失败 = error。
                color = tone,
                // The name is short and fixed — it takes what it needs and yields the rest to
                // the argument preview. Holding a half-row share cut it in the middle instead:
                // `run_shell` came back as 「run_sh…」, which is the fragment the user read as
                // 「sh」 sitting in the header.
                modifier = ToolTitleMaxModifier.centerProcessLabel(processHeaderStyle()),
            )
            Spacer(ProcessHeaderGapModifier)
            Text(
                text = when {
                    line.preparing -> "准备调用"
                    !line.done -> if (running) "运行中…" else "未完成"
                    line.elapsedMs > 0 -> (if (line.ok) "✓ " else "✗ ") + formatDuration(line.elapsedMs)
                    line.ok -> "✓"
                    else -> "✗"
                },
                style = metaStyle(),
                color = tone,
                modifier = Modifier.centerProcessLabel(metaStyle()),
                maxLines = 1,
                softWrap = false,
            )
            // What the call is doing, on the row itself: a folded tool row that only
            // says 「完成」 is exactly what the user called 「执行什么内容也没有」.
            // R4：`line.args` 是这一行唯一的相关输入；逐帧 lineSequence + firstOrNull 只为
            // 了拿它的第一行，remember 住（外层 ToolDetail 也是一个常驻分支）。
            val firstArg = remember(line.name, line.args) {
                toolArgumentPreview(line.name, line.args)
            }
            if (firstArg != null) {
                Spacer(ProcessHeaderGapModifier)
                Text(
                    text = firstArg,
                    style = metaStyle(),
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).centerProcessLabel(metaStyle()),
                )
            }
            ExpandChevron(expanded)
        }
        // 同 ReasoningBlock：和第一层一样走 RevealHeight，展开时块顶边不动、内容往下长。
        RevealHeight(visible = expanded, durationMs = PROCESS_EXPAND_MS) {
            // 与「单个工具」同一套边距：这里**不加** 44dp 缩进 —— 那是多工具独有的、用户
            // 明确指出的多余边距（「要像单个工具一样没有边距」）。
            val resolvedListState = listState ?: remember(listStateProvider) { listStateProvider?.invoke() }
            Column(FillMaxWidthModifier) {
                ToolDetail(line = line, listState = resolvedListState)
            }
        }
    }
}
/**
 * The turn's own summary: how much it thought, how many tools it ran, and what it cost,
 * folded into the same card family as the blocks above it.
 *
 * It replaced a bare line of small print under the reply, which read as a footnote rather
 * than as the answer's own record — and it is where the per-segment numbers live, so the
 * thinking and tool blocks above stay one line each.
 */
@Composable
internal fun TurnSummary(
    parts: List<Part>,
    usage: Usage?,
    live: StreamStats?,
    contextWindow: Int,
    reasoningMaxHeight: Dp = 180.dp,
    /** 外观 → 思考块跟随最新; [ReasoningBlock.followReasoning]. */
    followReasoning: Boolean = true,
    /** 外观 → 历史思考块默认展开; passed on to each think in this card. */
    expandReasoning: Boolean = true,
    /** 外观 → 工具块默认展开; 与运行时同一套（[ToolBundle.startExpanded]）。 */
    expandTools: Boolean = false,
    /**
     * The run's own note — the compression line, when there was one. It belongs in this
     * header rather than only in the status line: the status line is gone the moment the run
     * ends, and "the context was folded here" is a fact about this turn. It rides inside the
     * card, so it folds away with the rest of it.
     */
    note: String = "",
    /** The message these blocks belong to; part of every block's key in the table. */
    messageId: String = "",
    reasoningExpansion: ReasoningExpansion,
    runId: String = messageId,
    layout: ProcessLayout,
    streaming: Boolean = false,
    runningTool: String? = null,
    // **删掉 `preserveExpanded`（本轮审计）**：它从这一层一路转传到折叠块，但全仓没有任何
    // 读取点（`grep preserveExpanded` 只剩声明与转传）。而调用处传的是
    // `!scroll.stickToBottom && !scroll.restoring` —— 那是在**每个 item 的组合域里**读两个
    // 滚动状态 ⇒ 它们一翻（用户拖动跨过 8px 阈值、或回底协程置位），所有已组合的行全部失效。
    // 值没人用，代价却是整片重组，因此整条链删除。
    runningElapsed: androidx.compose.runtime.State<Long>? = null,
    runElapsedMs: Long = 0L,
    deferredCompletion: Boolean? = null,
    onEdit: (StoredMessage) -> Unit = {},
) {
    // Metadata only: establish protection before the child viewport lookups compose.
    // Keep it through completion; the next live run releases it into bounded history.
    if (streaming) reasoningExpansion.protectRun(runId)
    val slots = layout.foldSlots
    val resolvedTextSlots = layout.textSlots
    val resolvedDeferredCompletion = deferredCompletion ?: if (reasoningExpansion.isProtectedRun(runId)) {
        remember(reasoningExpansion, runId) {
            derivedStateOf { reasoningExpansion.completionDeferred(runId) }
        }.value
    } else {
        false
    }
    val expanded = reasoningExpansion.summaryExpanded(parts, runId, streaming, slots, resolvedDeferredCompletion)
    SideEffect {
        if (!streaming && (expanded || reasoningExpansion.isProtectedRun(runId))) {
            // Latch the hand-over once. Closing an inner block later must not close
            // the whole process card around the reader as a side effect. A finger down or
            // an active scroll postpones only this default layout hand-over, not completion.
            reasoningExpansion.settleSummary(runId, expanded, resolvedDeferredCompletion)
        }
    }
    val settled = usage?.takeIf { it.known }
    // A newly composed/recreated summary must not restart the run's clock.
    val settledElapsedMs = runElapsedMs.takeIf { it > 0L } ?: live?.elapsedMs ?: settled?.elapsedMs ?: 0L
    val tailStart = layout.tailStart
    val latestSummaryExpanded = rememberUpdatedState(expanded)
    val onSummaryToggle = remember(reasoningExpansion, runId) {
        {
            val current = reasoningExpansion.peek(summarySlot(runId)) ?: latestSummaryExpanded.value
            reasoningExpansion.set(summarySlot(runId), !current)
        }
    }
    TurnSummaryProcessCard(
        thoughtCount = layout.thoughtCount,
        callCount = layout.callCount,
        note = note,
        streaming = streaming,
        runningElapsed = runningElapsed,
        settledElapsedMs = settledElapsedMs,
        expandable = tailStart > layout.pinned.size,
        expanded = expanded,
        onToggle = onSummaryToggle,
        // The elapsed title is the run indicator; no summary spinner (user preference).
    ) {
        // Expanding means the run as it happened: every piece in arrival order —
        // thinking blocks (foldable, full text), tool rows, every stretch of prose
        // including the mid-run transitions, steer bubbles — the same sequence the
        // live bubble draws. Usage details stay below the final prose.
        // The prefix and flat tail form one visual sequence.
        // **第一个折叠条上方不再留内边距**（用户：「完全去掉看看」）：分割线下面直接就是它，
        // 中间的空隙只剩 `spacedBy` 管的「子项之间」，而它对第一个不生效。
        // 原来这里是 `padding(top = if (tailStart > 0) 6.dp else 0.dp)` —— 给「新正文把旧尾段
        // 挪到这儿」的情况留一点空气；现在整块不加，那种情况自然也不会冒出来。
        // **块之间不留空隙**（用户要求 0dp）：思考块与工具块自己带内边距，
        // 再叠 6dp 会让展开后的过程区读成一串松散的分段。
        Column(
            verticalArrangement = SummaryBodyArrangement,
        ) {
            // The answer itself is already drawn by the bubble below this card (the settled
            // path keeps the last stretch of prose). Leaving a second copy in here is what
            // made one reply read as a stack of the same text; the mid-run transitions — the
            // model's "let me check" before a tool — stay, because the bubble does not show
            // those and the card is their only record.
            ProcessSteps(parts, 0, tailStart, slots, reasoningExpansion,
                expandTools || (!streaming && expandReasoning)) { index ->
                val part = parts[index]
                key(index) {
                    when (part) {
                        is Part.Thinking -> ReasoningBlock(
                            text = part.text,
                            streaming = streaming && index == parts.lastIndex,
                            runStreaming = streaming || resolvedDeferredCompletion,
                            preserveLiveExpansion = resolvedDeferredCompletion && index == parts.lastIndex,
                            // One message can hold several thinks (think → tool → think);
                            // the slot is the run plus the think's place inside it.
                            blockId = slots[index]!!,
                            expansion = reasoningExpansion,
                            reasoningTokens = part.tokens,
                            elapsedMs = part.elapsedMs,
                            // A think from an earlier launch is a settled one, so it opens only if
                            // 历史思考块默认展开 is on; a tap on its header decides it per
                            // conversation either way (the expansion table is keyed by chat).
                            expandReasoning = expandReasoning,
                            // *原样展开**（用户：「折叠条只把最后那段最终文本之外的收起，展开时原样
                            nested = false,
                            maxHeight = reasoningMaxHeight,
                            followReasoning = followReasoning,
                        )

                        is Part.Tools -> {
                            // **与运行时同一套渲染**（用户：「展开时原样展开，不对 UI 做任何更改」）：
                            // 这里原来每个调用单独一行，运行时是合并成「调用 N 个工具」的 ToolBundle。
                            ToolBundle(
                                tools = part.calls,
                                expansion = reasoningExpansion,
                                blockId = slots[index]!!,
                                streaming = streaming,
                                runningTool = runningTool,
                                startExpanded = expandTools,
                            )
                        }

                        // Prose keeps the card's own left edge: it is read as the answer's
                        // body, not as a row of the grid, and 2dp of vertical air plus the
                        // column's 8dp keeps it off its neighbours.
                        // This prose already appeared in the flat tail. Reparenting
                        // it here must never replay its typewriter from an empty string.
                        is Part.Text -> {
                            val textKey = resolvedTextSlots[index]!!
                            val needsViewport = streaming || resolvedDeferredCompletion || part.bornAtMs > 0L
                            val textViewport = remember(reasoningExpansion, textKey, needsViewport) {
                                if (needsViewport) {
                                    reasoningExpansion.viewport(textKey)
                                } else {
                                    reasoningExpansion.retainedViewport(textKey)
                                }
                            }
                            AssistantProse(part, streaming, deferSettlement = resolvedDeferredCompletion,
                                readingKey = textKey,
                                viewport = textViewport)
                        }

                        // Earlier steering remains at its actual position in the process.
                        is Part.Steer -> Row(
                            if (processSteerTopPadding(parts.getOrNull(index - 1)) > 0.dp) SteerPaddedRowModifier else FillMaxWidthModifier,
                            horizontalArrangement = Arrangement.End,
                        ) {
                            UserBubble(message = part.message, onEdit = onEdit)
                        }

                        // 重试留痕：与思考块/工具块同一套栅格（见 TraceBlock），留白不再自己加。
                        is Part.Prompt -> PromptCards(part.trace, reasoningExpansion, slots[index]!!)
                        is Part.Trace -> TraceBlock(part.note)

                        // 压缩块：位置就是它发生的地方（思考 → 工具 → 压缩 → 继续）。
                        is Part.Compress -> CompressionBlock(part.checkpoint, reasoningExpansion,
                            slots[index]!!)
                    }
                }
            }
        }
    }
    if (!expanded) for (index in layout.pinned) key(slots[index]) {
        when (val part = parts[index]) {
            is Part.Tools -> ToolBundle(part.calls, reasoningExpansion, slots[index]!!, streaming, runningTool, expandTools)
            is Part.Prompt -> PromptCards(part.trace, reasoningExpansion, slots[index]!!)
            else -> Unit
        }
    }
}

@Composable
internal fun PromptCards(trace: com.suixing.agent.agent.PromptTrace, expansion: ReasoningExpansion, slot: String) {
    val count = trace.skillCount
    if (count != null) {
        val expanded = expansion.stored(slot) ?: false
        ProcessCard(
            icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_book_open),
            title = "加载技能目录",
            expanded = expanded,
            onToggle = { expansion.set(slot, !expanded) },
            trailing = { ProcessStatus("$count 个可用", MaterialTheme.colorScheme.onSurfaceVariant) },
        ) {
            Text(if (count == 0) "当前没有启用的技能" else "仅加载名称和用途，按需读取正文。\n${trace.names}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (trace.change.isNotEmpty()) {
        val id = "$slot:change"
        val expanded = expansion.stored(id) ?: false
        ProcessCard(
            icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file_text),
            title = "系统提示词变更",
            expanded = expanded,
            onToggle = { expansion.set(id, !expanded) },
            trailing = { ProcessStatus("已更新", MaterialTheme.colorScheme.onSurfaceVariant) },
        ) {
            Text("${trace.change}，本次请求已使用新的系统提示词。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val FailedToolBarShape = RoundedCornerShape(2.dp)

/** The run clock invalidates this header card, not the summary's process/state mapping. */
@Composable
private fun TurnSummaryProcessCard(
    thoughtCount: Int,
    callCount: Int,
    note: String,
    streaming: Boolean,
    runningElapsed: androidx.compose.runtime.State<Long>?,
    settledElapsedMs: Long,
    expandable: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val elapsedMs = if (streaming) runningElapsed?.value ?: 0L else settledElapsedMs
    // Keep the existing title, compression note and ellipsis in their shared header slot.
    val header = remember(streaming, elapsedMs, thoughtCount, callCount, note) {
        val hasElapsed = streaming || elapsedMs > 0
        val hasParts = hasElapsed || thoughtCount > 0 || callCount > 0
        buildString {
            if (!hasParts) {
                append(if (streaming) "正在回复" else "本轮用量")
            } else {
                append("本轮：")
                var first = true
                if (hasElapsed) {
                    append("用时 ").append(formatRunElapsed(elapsedMs))
                    first = false
                }
                if (thoughtCount > 0) {
                    if (!first) append(" · ")
                    append("思考 ").append(thoughtCount).append(" 段")
                    first = false
                }
                if (callCount > 0) {
                    if (!first) append(" · ")
                    append("工具 ").append(callCount).append(" 个")
                }
            }
            if (note.isNotBlank()) append(" · ").append(note)
        }
    }
    ProcessCard(
        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chart_column),
        title = header,
        expandable = expandable,
        expanded = expanded,
        contentBottomPadding = 0.dp,
        onToggle = onToggle,
        content = content,
    )
}

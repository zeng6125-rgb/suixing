package com.suixing.agent.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.material3.ripple
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.ui.components.INLINE_ICON_GLYPH
import com.suixing.agent.ui.components.InlineIconAction
import com.suixing.agent.R
import com.suixing.agent.agent.StreamStats
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.FileActivity
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.Tps
import com.suixing.agent.data.TODO_COMPLETED
import com.suixing.agent.data.TodoItem
import com.suixing.agent.data.Transcript
import com.suixing.agent.ui.assistant.AssistantAvatar
import com.suixing.agent.ui.chat.markdown.LocalPathClick
import com.suixing.agent.ui.chat.markdown.MarkdownText
import com.suixing.agent.ui.chat.markdown.MessageSegment
import com.suixing.agent.ui.components.SuixingMark
import com.suixing.agent.ui.chat.markdown.markdownBody
import com.suixing.agent.ui.theme.LocalUserBubbleColor
import java.util.Locale

// 模型层：气泡分组、分页、圆环读数、待办行、跳转轨窗口、附件。纯函数，单测覆盖。

/** Bound child conversations share the renderer, while their parent owns all input. */
internal val LocalChatReadOnly = compositionLocalOf { false }

/**
 * One bubble of the transcript: the message that owns it, the parts of the reply in the
 * order they arrived, and whether it opens a new time bucket.
 *
 * **@Immutable 是为了让 `MessageRow` 能被跳过**（issue #5）：这个类只装值（`List` 由构建处
 * 重新生成、从不原地改），但编译器把 `List` 判成 unstable，`ChatRow` 于是也 unstable，
 * `MessageRow` 的跳过优化就永远不生效 —— 每个可见项每帧都重组。`visible` 是 `remember` 出来的，
 * 行的**实例身份**在输入没变时保持不变，data class 的 equals 首行是 `this === other`，
 * 所以跳过判定是 O(1)。
 */
@Immutable
internal data class ChatRow(
    val message: StoredMessage,
    val showTimeLabel: Boolean,
    val parts: List<Part> = emptyList(),
    val branch: Branch? = null,
    /**
     * Every round the reply took, oldest first.
     *
     * The engine stores one assistant message per round, so a reply that ran a tool
     * arrives as two or three of them. They are one answer to the user, so they are
     * folded into one bubble here; [message] stays the newest round because that is
     * the one the action row and the time label belong to.
     */
    val rounds: List<StoredMessage> = listOf(message),
) {
    /**
     * 这一轮的总用量。**算一次就够**（issue #5）：原来是 `get() = Usage.of(rounds)`，
     * 每次读都跑 1 次 `none` + 4 次 `sumOf` 全量遍历；`MessageRow` 每次重组都读它，
     * 120Hz 滚动时每个可见项每帧都在重算。
     */
    val usage: Usage? by lazy { Usage.of(rounds) }
    val fileActivities: List<FileActivity> by lazy { fileActivitiesFor(parts, rounds) }
}

/**
 * One piece of a reply, in the order it arrived.
 *
 * A single run can think, call tools, think again, call more tools and finally answer.
 * Each of those is its own part and keeps its own block: merging two rounds of thinking
 * into one hides where the model changed its mind, and starting a second bubble for the
 * next round is what used to make one answer arrive as three.
 */
/**
 * One tool call, from either side of the run.
 *
 * The live run and the stored transcript draw the same row, so a call that starts while
 * the model is still working and the same call after it lands are the same widget — which
 * is what stops the tool block from flickering into a different shape when the run ends.
 */
@Immutable
internal data class ToolLine(
    val name: String,
    val args: String,
    val done: Boolean,
    val ok: Boolean,
    val elapsedMs: Long,
    /** The stored result; absent while the call is still running. */
    val message: StoredMessage? = null,
    val preparing: Boolean = false,
) {
    companion object {
        fun of(message: StoredMessage): ToolLine = ToolLine(
            name = message.toolName.orEmpty(),
            args = message.toolArgs.orEmpty(),
            done = true,
            ok = message.toolOk != false,
            elapsedMs = message.elapsedMs,
            message = message,
        )

        fun of(call: LiveTool): ToolLine = ToolLine(
            name = call.name,
            args = call.args,
            done = call.done,
            ok = call.ok,
            elapsedMs = call.elapsedMs,
            message = call.message,
            preparing = call.preparing,
        )
    }
}

// `@Immutable`：`Tools` 里有 `List<ToolLine>`，不标注时 `Part` 被推断成 unstable ⇒
// `AssistantRow(parts: List<Part>)` 不可跳过 ⇒ 每个流式 tick 重跑全部历史卡。
@Immutable
internal sealed interface Part {
    /**
     * One round of thinking, with that round's own numbers.
     *
     * [runId] is the run that produced it, and it is what makes a think the same block
     * before and after it is stored: the live row and the saved message are two different
     * composables, and only the run id is common to both. Blank for a message stored
     * before runs were keyed.
     */
    data class Thinking(
        val text: String,
        val tokens: Int,
        val elapsedMs: Long,
        val runId: String = "",
    ) : Part

    /** The tool calls made after the part before this one. */
    data class Tools(val calls: List<ToolLine>) : Part

    /**
     * The words the model wrote.
     *
     * [bornAtMs] 只有从流式块映射来的才有意义（issue #46）；历史消息一律 0 = 「很久以前」，
     * 打字机据此直接给全文，不重播。
     */
    /**
     * @param sourceVersion 产出这段正文的 `LivePart.Text.version`；-1 表示"没有可信来源"
     *   （历史消息、导出、测试）。它只用来给流式 Markdown 的**追加游标**提供依据，
     *   不参与任何展示逻辑。
     */
    data class Text(
        val text: String,
        val bornAtMs: Long = 0L,
        val sourceVersion: Int = -1,
        /** 来源缓冲的实例标识；0 = 没有可信来源。换缓冲 ⇒ 游标作废。 */
        val sourceId: Int = 0,
        // Live projections run on Default; stored rows keep their detection lazy.
        val hasImageMarker: Boolean? = if (sourceVersion >= 0) text.contains("![") else null,
    ) : Part

    /**
     * A line the user typed mid-answer.
     *
     * It is a part of this turn rather than a turn of its own: that is what keeps the
     * bubble whole while still drawing the line exactly where it landed, and it is why
     * the transcript does not read as though the model volunteered something.
     */
    data class Steer(val message: StoredMessage) : Part

    /**
     * 一条过程留痕：这一轮**成功了**，但中途重试过（「自动重试 1 次 · 服务器限流（429）」）。
     *
     * 画在过程区、和思考块/工具块并排，而不是画成红色回执卡 —— 卡片的意思是"这轮失败了"，
     * 而这一轮恰恰是成功的（用户：「这轮对话是成功的，只是中间触发重试了而已」）。
     */
    data class Trace(val note: String) : Part

    /**
     * 一次上下文压缩，画在它发生的位置（思考 → 工具 → 压缩 → 继续）。
     *
     * 与转录里那张 [CheckpointCard] 是同一件事的两种形态：那张按"被折叠的最后一条消息"定位，
     * 用来回看；这一块属于正在跑的这轮，位置就是它真正发生的那一刻。
     */
    data class Compress(val checkpoint: ContextCheckpoint) : Part
}

/**
 * What a reply cost.
 *
 * Context size is cumulative, so only the newest round knows the real prompt size and
 * only its cache count is meaningful; tokens and time add up across rounds instead.
 */
internal data class Usage(
    val prompt: Int = 0,
    val completion: Int = 0,
    val reasoning: Int = 0,
    val cached: Int = 0,
    val elapsedMs: Long = 0,
    /** Σ各轮 decodeMs（首字之后→结束），TPS 的官方分母。[elapsedMs] 是墙钟和，只给「总用时」显示。 */
    val decodeMs: Long = 0,
) {
    val known: Boolean get() = prompt > 0 || completion > 0

    /**
     * 官方口径 TPS：completion（含推理）÷ decodeMs。用 decodeMs 而非 elapsedMs —— 后者含 TTFT
     * 等待，会系统性低估。不可测（decodeMs≤0 或没有输出）返回 0.0。
     */
    val perSecond: Double
        get() = Tps.of(completion, decodeMs)

    companion object {
        fun of(rounds: List<StoredMessage>): Usage? {
            // **一遍遍历算完**：原来是 `none` + 4 次 `sumOf`，同一份列表扫了 5 遍。
            var known = false
            var completion = 0
            var reasoning = 0
            var elapsed = 0L
            var decode = 0L
            for (round in rounds) {
                if (round.usageKnown) known = true
                completion += round.completionTokens
                reasoning += round.reasoningTokens
                elapsed += round.elapsedMs
                // 官方多轮聚合＝ΣdecodeTokens/ΣdecodeMs：逐轮求 decode 段再相加，不是各轮速率取平均。
                decode += Tps.decodeMs(round.elapsedMs, round.firstTokenMs)
            }
            if (!known) return null
            val newest = rounds.last()
            return Usage(
                prompt = newest.promptTokens,
                completion = completion,
                reasoning = reasoning,
                cached = newest.cachedTokens,
                elapsedMs = elapsed,
                decodeMs = decode,
            )
        }
    }
}

/**
 * The `‹ 2/3 ›` switcher under a reply that has siblings, plus 重新回答.
 *
 * [index] is where [runs] the user is looking at, so the arrows are pure
 * navigation and never rewrite the transcript.
 */
internal data class Branch(
    val turnId: String,
    val runs: List<String>,
    val index: Int,
    /** Only the last question in the transcript is worth answering again. */
    val canRegenerate: Boolean,
)

/**
 * Whether a stored message has anything to draw at all.
 *
 * A turn that only asked for tools stores an assistant message with empty text. It
 * still belongs in the wire history, but drawing its bubble is what produced the
 * stray empty bubbles between tool chips.
 */

/**
 * What the transcript area holds while the conversation to open is still being read.
 *
 * Deliberately almost nothing: the header is already drawn (it is identical in every state)
 * and the body carries one quiet line. Anything more — the empty state, an input field with
 * its hint — is a conversation the user is not in, which is what made a cold start look like
 * it had opened a new chat first and then jumped to the real one.
 */

/**
 * Every model the user ticked used to live in a dropdown here; the 生成设置 sheet
 * owns the list now, so this menu is gone with its last caller.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmptyHero(
    onPick: (String) -> Unit,
    assistant: Assistant? = null,
    modelConfigured: Boolean = true,
    onOpenSettings: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The app's own mark on its gradient disc: the launcher asset is pure white for
        // the home screen, and white on a light canvas would vanish. A persona with an uploaded
        // picture shows that picture instead — this hero is where the user is about to talk to
        // *it*, and an empty chat was the one assistant surface still showing the app's feather.
        if (assistant?.avatarPath.isNullOrBlank()) {
            SuixingMark(size = 92.dp)
        } else {
            AssistantAvatar(assistant = assistant, size = 92.dp)
        }
        Spacer(Modifier.height(6.dp))
        Text("我们开始吧", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "说一句话，它就能读屏、点击、翻文件、跑命令。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        // A short screen with the keyboard up must not let the suggestions push the
        // hero off: the chip column scrolls inside 40% of the display height.
        val chipMax = with(LocalConfiguration.current) { screenHeightDp.dp } * 0.4f
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = chipMax)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
            val outlineColor = MaterialTheme.colorScheme.outlineVariant
            val chipBorder = if (useMiuix) null else remember(outlineColor) { BorderStroke(1.dp, outlineColor) }
            val chipTextStyle = MaterialTheme.typography.labelLarge
            val chipTextColor = MaterialTheme.colorScheme.onSurfaceVariant
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SUGGESTIONS.forEach { suggestion ->
                    val onPickSuggestion = remember(onPick, suggestion) { { onPick(suggestion) } }
                    val label: @Composable () -> Unit = {
                        Text(
                            text = suggestion,
                            modifier = SuggestionChipPaddingModifier,
                            style = chipTextStyle,
                            color = chipTextColor,
                        )
                    }
                    if (useMiuix) {
                        MiuixSurfaceContainer(
                            onClick = onPickSuggestion,
                            shape = CircleShape,
                            content = label,
                        )
                    } else {
                        Surface(
                            onClick = onPickSuggestion,
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = chipBorder,
                            content = label,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = if (modelConfigured) "建议会先填入输入框，手机操作权限按需开启。"
                else "先在设置中添加模型，即可开始聊天。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!modelConfigured && onOpenSettings != null) {
            SuixingTextButton(onClick = onOpenSettings) { Text("打开设置") }
        }
    }
}

private val SuggestionChipPaddingModifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)

@Composable
internal fun MessageRow(
    row: ChatRow,
    assistantName: String,
    assistantFace: String = "",
    /** The persona's uploaded picture, if it has one; see [AssistantAvatar]. */
    assistantAvatarPath: String = "",
    showReasoning: Boolean,
    expandTools: Boolean,
    /** 外观 → 历史思考块默认展开; see [ReasoningBlock.expandReasoning]. */
    expandReasoning: Boolean = true,
    reasoningMaxHeight: Dp,
    /** 外观 → 思考块跟随最新; [ReasoningBlock.followReasoning]. */
    followReasoning: Boolean = true,
    bubbleMaxWidth: Dp,
    /** 外观 → 助手回复样式（卡片 / 扁平）；见 [AssistantRow] 的 `card`。 */
    assistantCard: Boolean = true,
    /** 外观 → 扁平样式下的左右留白；见 [AssistantRow] 的 `flatPad`。 */
    flatPad: Dp = 0.dp,
    contextWindow: Int,
    /** What this row's whole run took; 0 falls back to the message's own round. */
    runElapsedMs: Long = 0L,
    /** 「提供方 / 模型」 of the round this row shows; blank when it cannot be resolved. */
    engineLabel: String = "",
    /** The screen's table of open thinking blocks; see [ReasoningExpansion]. */
    reasoningExpansion: ReasoningExpansion,
    onBranch: (String, String) -> Unit,
    onRegenerate: () -> Unit,
    onEdit: (StoredMessage) -> Unit,
) {
    when (row.message.role) {
        Roles.USER -> Column(
            modifier = Modifier.fillMaxWidth().readingRowContent(),
            horizontalAlignment = Alignment.End,
        ) {
            UserBubble(message = row.message, onEdit = onEdit)
            MessageActions(message = row.message, onEdit = onEdit)
        }

        // 整张卡片包一层 SelectionContainer（用户：「气泡外层没包」）：只包 MarkdownText 时，
        // 从回答拖到思考块/工具块就断在边界上。**只对已落地的行**加 —— 流式行的守卫见
        // AssistantRow 里 Part.Text 分支的注释（实时气泡每帧重测会闪），那一处不动。
        // 按需挂载（#27/#42③）：平时不包（重卡组合减负），长按武装后才可选中。
        Roles.ASSISTANT -> SelectableWhenArmed(
            enabled = !reasoningExpansion.completionDeferred(row.message.runId.orEmpty()),
        ) {
            AssistantRow(
                // The setting hides thinking entirely; everything else keeps its place in
                // the sequence either way.
                //
                // **记住过滤结果**：`List<Part>` 是 unstable 参数，每次重组都 `filterNot` 出新 list
                // ⇒ 下游（每个 Markdown 块、思考列表、工具卡）永远跳不过。`row.parts` 本身跨重组
                // 是稳定的（`groupRows` 按 revision 记忆），所以这个 remember 会命中。
                parts = remember(IdentityKey(row.parts), showReasoning) {
                    if (showReasoning) row.parts else row.parts.filterNot { it is Part.Thinking }
                },
                streaming = false,
                card = assistantCard,
                flatPad = flatPad,
                name = assistantName,
                face = assistantFace,
                avatarPath = assistantAvatarPath,
                branch = row.branch,
                usage = row.usage,
                contextWindow = contextWindow,
                runElapsedMs = runElapsedMs,
                engineLabel = engineLabel,
                message = row.message,
                expandTools = expandTools,
                expandReasoning = expandReasoning,
                reasoningMaxHeight = reasoningMaxHeight,
                followReasoning = followReasoning,
                bubbleMaxWidth = bubbleMaxWidth,
                reasoningExpansion = reasoningExpansion,
                fileActivities = row.fileActivities,
                onBranch = onBranch,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
            )
        }

        // 失败回执：run 最终失败时 VM 落盘的一条 system 消息。它不是模型的回答，所以不带头像、
        // 不带操作行 —— 一条全宽的红色小卡，像气泡一样留在会话里，重开还在。
        Roles.SYSTEM -> FailureReceiptRow(text = row.message.text)

        // A tool result with no bubble above it still renders as one, card only. It is
        // `row.parts` rather than the row's own message: once this card is the run's open
        // bubble, the calls that followed it — and a 插话 typed while they ran — live in the
        // parts, and rebuilding from the message alone would draw only the first of them.
        else -> SelectableWhenArmed {
            AssistantRow(
                parts = row.parts,
                streaming = false,
                message = row.message,
                card = assistantCard,
                flatPad = flatPad,
                name = assistantName,
                face = assistantFace,
                avatarPath = assistantAvatarPath,
                bubbleMaxWidth = bubbleMaxWidth,
                reasoningExpansion = reasoningExpansion,
                fileActivities = row.fileActivities,
            )
        }
    }
}

/**
 * The user's own line, right-aligned.
 *
 * [onEdit] is still what 修改 goes through, but it is reached from the actions row under the
 * bubble — never from a long press: that gesture belongs to text selection, which is what a
 * user reaches for when they want to copy what they wrote.
 */
/** 气泡统一圆角：文件级常量，避免每次组合分配。 */
private val BubbleShape = RoundedCornerShape(24.dp)

@Composable
internal fun UserBubble(message: StoredMessage, onEdit: (StoredMessage) -> Unit) {
    Surface(
        modifier = Modifier
            .widthIn(max = 300.dp),
        shape = BubbleShape,
        // Claude 浅色用截图里的暖米色；其余配色（含深色 Claude）仍走 primaryContainer。
        color = LocalUserBubbleColor.current ?: MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            // 插话 was typed mid-answer, not as a new question; the badge is how the
            // transcript stays honest about that after the run is over.
            if (message.steer) {
                val primary = MaterialTheme.colorScheme.primary
                val steerBg = remember(primary) { primary.copy(alpha = 0.18f) }
                Surface(
                    shape = CircleShape,
                    color = steerBg,
                    contentColor = primary,
                ) {
                    Text(
                        text = "插话",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(5.dp))
            }
            if (message.imageCount > 0) message.allImages.forEach { ImageBlock(it) }
            if (message.text.isNotBlank()) {
                // The user's own words are plain text, never parsed as Markdown — someone typing
                // "1. do this" means the list item, not a heading. The style is still the
                // assistant body's, so the two bubbles agree on size and leading.
                // Selectable: long-press is how a phone copies text, and the bubble used to
                // spend that gesture on the edit dialog instead.
                val highlightColor = MaterialTheme.colorScheme.primary
                val pathClick = LocalPathClick.current
                val annotated = remember(message.text, highlightColor, pathClick) {
                    annotatedUserMessage(message.text, highlightColor, pathClick)
                }
                SelectableWhenArmed {
                    val rowKey = LocalReadingRowKey.current
                    if (rowKey == null || LocalTranscriptPosition.current == null) {
                        Text(annotated, style = markdownBody())
                    } else {
                        val readingKey = remember(rowKey, message.id) { "$rowKey:user:${message.id}" }
                        val layout = remember { arrayOfNulls<TextLayoutResult>(1) }
                        val layoutReader = remember(layout) { { layout[0] } }
                        val onLayout = remember(layout) { { result: TextLayoutResult -> layout[0] = result } }
                        Text(
                            annotated,
                            modifier = Modifier.readingText(layout = layoutReader, key = readingKey),
                            style = markdownBody(),
                            onTextLayout = onLayout,
                        )
                    }
                }
            }
            if (message.edited) {
                Spacer(Modifier.height(4.dp))
                val onPrimaryContainer = MaterialTheme.colorScheme.onPrimaryContainer
                val editedColor = remember(onPrimaryContainer) { onPrimaryContainer.copy(alpha = 0.6f) }
                Text(
                    text = "已修改",
                    style = MaterialTheme.typography.labelSmall,
                    color = editedColor,
                )
            }
        }
    }
}

/** The small 复制 / 编辑 row under a bubble. */
@Composable
internal fun MessageActions(message: StoredMessage, onEdit: (StoredMessage) -> Unit) {
    if (LocalAccessibleChatActions.current || LocalConfiguration.current.screenWidthDp < 360 || LocalDensity.current.fontScale >= 1.3f) {
        ReplyActionsMenu(message, null, onEdit, {}, { _, _ -> })
        return
    }
    // 复制走 [rememberCopyToClipboard]：写剪贴板 + Toast（用户：「复制后给个提示」）。
    val copy = rememberCopyToClipboard()
    Row(
        // **不再自带内边距**：行首/行顶那点内边距由调用方的底部操作行统一给，
        // 否则它与「重新回答」「回答切换箭头」会错开 2dp。见 [AssistantRow] 里那一行。
        // 盒间 1dp：图标已贴盒左（盒内右侧余 11dp），所以**图标之间正好 12dp**（用户：「都改成12dp」）。
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        TinyAction(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy), "复制") {
            copy(message.text)
        }
        if (!LocalChatReadOnly.current) {
            TinyAction(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_square_pen), "修改") { onEdit(message) }
        }
    }
}

@Composable
internal fun TinyAction(icon: ImageVector, label: String, onClick: () -> Unit) =
    InlineIconAction(icon, label, onClick)

/**
 * The reply's own numbers, in the card's bottom row: two buttons, one for the clock and one
 * for the cost.
 *
 * They are two questions — 「它花了多久」 and 「它用了多少」 — so they are two controls rather
 * than one card with everything in it; each opens its own detail. The numbers come off the
 * stored message, so a reopened conversation shows the same figures it showed when the answer
 * arrived, and a field the endpoint never reported is left out rather than filled with a zero.
 *
 * Both cards open upward: the row sits at the bottom of an answer, and a card opening downward
 * would cover the composer.
 */

/** Which of the two detail cards [TurnMetrics] is showing. */
internal enum class MetricCard { TIME, USAGE }

/** One icon + value pair of [TurnMetrics], tappable: it opens that number's detail card. */
private val MetricIconModifier = Modifier.size(15.dp)
private val ReplyFooterActionsModifier = Modifier.padding(top = 2.dp, start = 2.dp)

@Composable
internal fun MetricButton(icon: ImageVector, text: String, label: String, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    val interactionSource = remember { MutableInteractionSource() }
    val rippleIndication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        LocalIndication.current
    } else {
        ripple()
    }
    val buttonModifier = remember(shape, interactionSource, rippleIndication, onClick) {
        Modifier
            .height(40.dp)
            .clip(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = rippleIndication,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp)
    }
    Row(
        modifier = buttonModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            // 15dp, the same as the copy and edit icons beside it: at 14dp these two read as a
            // size smaller than the controls they sit next to.
            modifier = MetricIconModifier,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * 文本选区容器。
 *
 * **曾经做过「按需武装」（长按超时才挂 `SelectionContainer`）—— 已废弃并回退**：
 * 真机反馈长按复制响应变慢、偶尔长按不出菜单、选区出现后滑动卡。原因是挂载时机错了：
 * 武装发生在长按超时**之后**，而选区手势在超时那一刻已经开始，容器在同一手势中途
 * 出现/嵌套重挂会把选区取消掉。选区容器必须在**内容出现时就在**。
 *
 * 滚动成本的账单因此回到「常驻」—— 但这是用户明确选择的取舍：复制是高频手势，
 * 滚动优化不能拿它换。
 */
/**
 * 是否已经在某个 [SelectionContainer] 里了。
 *
 * 为什么需要：卡片是**两层**包的 —— 外层（本文件的角色分支）包整张卡，内层（ChatBlocks 的
 * 气泡 / 分段）又包一次。两层 `SelectionContainer` = 两个选区管理器，各持一个工具栏状态：
 * 点空白处关掉一个时，另一个会把自己的工具栏**再画一次**（真机：菜单消失后别处又冒出一个
 * 同样的「复制 / 全选」菜单再自动消失）。嵌套对跨块选择也没有帮助 —— 跨块靠的正是**外层**
 * 那一个容器。所以这里只允许最外层真正挂载。
 */
internal val LocalInSelectable = androidx.compose.runtime.compositionLocalOf { false }

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun SelectableWhenArmed(enabled: Boolean = true, content: @Composable () -> Unit) {
    if (!enabled || LocalInSelectable.current) {
        // A completing live row waits out the gesture before replacing its selection owner.
        // Descendants share an existing owner instead of nesting another one.
        content()
        return
    }
    val tracker = LocalSelectionFocusTracker.current
    val selectionOwner = remember { Any() }
    val selection = rememberSelectionState()
    val parentToolbar = LocalTextToolbar.current
    val toolbar = remember(selection, parentToolbar) {
        SelectionTextToolbar(parentToolbar) { selection.selectedTexts.any { it.isNotEmpty() } }
    }
    androidx.compose.runtime.DisposableEffect(tracker, selectionOwner) {
        tracker?.register(selectionOwner,
            selected = { selection.selectedTexts.any { it.isNotEmpty() } },
            clear = selection::clear,
        )
        onDispose {
            selection.clear()
            tracker?.remove(selectionOwner)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalInSelectable provides true,
        LocalTextToolbar provides toolbar,
    ) {
        SelectionContainer(
            state = selection,
            modifier = Modifier
                .onFocusChanged { tracker?.update(selectionOwner, it.hasFocus) }
                .filterTextContextMenuComponents {
                    // A released text owner must not reopen a select-all-only toolbar.
                    // New long-press selection repopulates selectedTexts before showing it.
                    selection.selectedTexts.any { it.isNotEmpty() }
                },
        ) { content() }
    }
}

@Composable
internal fun AssistantRow(
    /** The reply's pieces in arrival order: thinking, tools, prose, thinking again… */
    parts: List<Part>,
    streaming: Boolean,
    /** The assistant's name, for the card's own header line. */
    name: String = "JAgent",
    /** The persona's emoji face; blank falls back to the brand feather. */
    face: String = "",
    /** The picture the user uploaded for this persona; blank falls back to [face]. */
    avatarPath: String = "",
    /** The tool this reply is waiting on right now, so its card can say so live. */
    runningTool: String? = null,
    branch: Branch? = null,
    usage: Usage? = null,
    /** The engine's live speed, present only while this bubble is the one streaming. */
    liveStats: StreamStats? = null,
    /** The model's window, for the context readout; 0 means it was never set. */
    contextWindow: Int = 0,
    /** What the whole run took; 0 falls back to the message's own round. */
    runElapsedMs: Long = 0L,
    /** Shared with the status line, including the wait before the first response part. */
    runningElapsed: androidx.compose.runtime.State<Long>? = null,
    /** 「提供方 / 模型」 for the usage card; blank leaves that line out. */
    engineLabel: String = "",
    message: StoredMessage? = null,
    runId: String = message?.runId.orEmpty(),
    expandTools: Boolean = false,
    /** 外观 → 历史思考块默认展开; see [ReasoningBlock.expandReasoning]. */
    expandReasoning: Boolean = true,
    reasoningMaxHeight: Dp = 180.dp,
    /** 外观 → 思考块跟随最新; [ReasoningBlock.followReasoning]. */
    followReasoning: Boolean = true,
    /** 外观 → 气泡宽度: the card's cap. [Dp.Infinity] leaves it at the row's own width. */
    bubbleMaxWidth: Dp = Dp.Infinity,
    /** The screen's table of open thinking blocks; see [ReasoningExpansion]. */
    reasoningExpansion: ReasoningExpansion,
    /**
     * 外观 → 助手回复样式：`true` 画成卡片（圆角 + 底色 + 细描边），`false` 只留头像与名称、
     * 正文直接铺在页面上。见 [com.suixing.agent.data.AppSettings.assistantCard]。
     *
     * 扁平模式拆掉的**只是最外层容器**：内边距、正文宽度上限（[bubbleMaxWidth]）、思考块与
     * 工具块都原样保留 —— 否则会变成另一套布局，而不是同一个布局换个外壳。
     */
    card: Boolean = true,
    /** 外观 → 扁平样式下的左右内边距；卡片模式忽略它（用卡片自己的 16dp）。 */
    flatPad: Dp = 0.dp,
    /** Confirmed file changes/deliveries, shown only after the whole reply has finished. */
    fileActivities: List<FileActivity>? = null,
    onBranch: (String, String) -> Unit = { _, _ -> },
    onRegenerate: () -> Unit = {},
    onEdit: (StoredMessage) -> Unit = {},
) {
    val files = if (streaming) {
        // No footer during the run; do not repeatedly fold invisible tool metadata on token updates.
        emptyList()
    } else {
        fileActivities ?: remember(IdentityKey(parts)) { fileActivitiesFor(parts) }
    }
    val processRun = runId.ifBlank { message?.id ?: "unkeyed" }
    if (streaming) reasoningExpansion.protectRun(processRun)
    val deferredCompletion by remember(reasoningExpansion, processRun) {
        derivedStateOf { reasoningExpansion.completionDeferred(processRun) }
    }
    val foldSlots = remember(IdentityKey(parts), processRun) { processFoldSlots(parts, processRun) }
    // 内容先单独成块：卡片模式把它包进 Surface，扁平模式直接放下。
    //
    // **左右内边距两种模式不同**（用户：「扁平化的时候，左右间距可以小点」）：
    // 列表自己有 16dp 的 contentPadding，卡片模式再叠 16dp（卡内边距）⇒ 正文距屏幕 32dp；
    // 而扁平模式没有卡片边缘了，再留 16dp 就只是白白缩窄正文。收到 0dp 后正文左缘正好落在
    // 列表的 16dp 上，与头像、与页面其它内容对齐 —— 这也是「没有了容器」该有的样子。
    // **扁平模式的上下也设 0**（用户：「扁平模式下的，上边距和下边距统一为 0dp 试试」）：
    // 没有容器之后轮次之间的间隔只剩列表自己的 item 间距，先试 0 看会不会糊成一片。
    // 卡片模式保持 16 / 10 —— 那是卡片内的边距，去掉文字就贴住卡片边了。
    val horizontalPad = if (card) 16.dp else flatPad
    val cardWidthModifier = remember(bubbleMaxWidth) {
        Modifier.widthIn(max = bubbleMaxWidth).fillMaxWidth()
    }
    val bodyPaddingModifier = remember(horizontalPad, card) {
        Modifier.padding(
            start = horizontalPad,
            end = horizontalPad,
            top = if (card) 16.dp else 0.dp,
            bottom = if (card) 10.dp else 0.dp,
        )
    }
    val cardBody: @Composable () -> Unit = {
        Column(bodyPaddingModifier) {
            // The avatar sits in the card's header rather than beside it: the reply is one
            // object, and an avatar floating outside the card made it two.
            Row(verticalAlignment = Alignment.CenterVertically) {
                // One composable for all three faces — the uploaded picture, the persona's
                // emoji, the brand feather — so this card, the assistant sheet and the editor
                // cannot disagree about what a persona looks like.
                AssistantAvatar(
                    face = face,
                    avatarPath = avatarPath,
                    size = 24.dp,
                    running = streaming,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = name,
                    // 与大总结条（ProcessCard）标题同字号：都用 labelMedium（ChatBlocks.kt:292），
                    // 不再走 metaStyle() 的 12/13 缩放 —— 用户要求两者对齐。
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // The same fixed-height process header exists on both sides of hand-over.
            // Completion updates numbers without inserting a new row above the prose.
            Spacer(Modifier.height(6.dp))
            val settled = usage?.takeIf { it.known }
            if (streaming || settled != null || parts.isNotEmpty()) {
                TurnSummary(
                    parts = parts,
                    usage = usage,
                    live = null,
                    streaming = streaming,
                    runningElapsed = runningElapsed,
                    runElapsedMs = runElapsedMs,
                    runningTool = runningTool,
                    runId = processRun,
                    foldSlots = foldSlots,
                    contextWindow = contextWindow,
                    // The run's note, when there was one: it lives on the stats for as long as
                    // the run does, which is exactly the window in which this card is drawn
                    // for a live turn. A settled turn from an earlier launch has no note to
                    // show — the compression record is the separator card's job.
                    note = liveStats?.note.orEmpty(),
                    reasoningMaxHeight = reasoningMaxHeight,
                    followReasoning = followReasoning,
                    // Untouched settled thinks follow the appearance default.
                    expandReasoning = expandReasoning,
                    // 工具块与运行时同一套默认展开设置（用户：「展开时原样展开」）。
                    expandTools = expandTools,
                    // The run identity, not this message id, owns each block's state.
                    messageId = message?.id.orEmpty(),
                    reasoningExpansion = reasoningExpansion,
                    onEdit = onEdit,
                )
                // Keep the seam outside the animation constant. Toggling it
                // immediately made prose move backwards before the height changed.
                Spacer(Modifier.height(6.dp))
            }
            // The last text slot follows the current snapshot; versioned live parts must
            // never be memoized across actual text changes.
            val tailStart = remember(IdentityKey(parts)) { processTailStart(parts) }
            // key(index): without it every part's remembered state was allocated by
            // position, so a new round appearing at the front moved one block's switch onto
            // its neighbour.
            for (index in tailStart until parts.size) {
                // Skip the process prefix before entering any key group, while preserving
                // the source index that owns each part's remembered state.
                val part = parts[index]
                // Each part belongs to exactly one side of the process/tail boundary.
                key(index) {
                    val last = index == parts.lastIndex
                    when (part) {
                        is Part.Thinking -> {
                            // Only the growing block owns the cursor. Earlier thoughts
                            // remain open by default until their whole run settles.
                            val thinkingLive = streaming && last
                            ReasoningBlock(
                                // ReasoningBlock owns its reveal clock, isolating frame updates here.
                                text = part.text,
                                // A live block is the one still growing; a settled round's
                                // thinking is complete even while the run continues.
                                streaming = thinkingLive,
                                runStreaming = streaming || deferredCompletion,
                                preserveLiveExpansion = deferredCompletion && last,
                                // A live block keeps its slot for the whole run, and the
                                // stored copy of the same run answers to the same key.
                                blockId = foldSlots[index]!!,
                                expansion = reasoningExpansion,
                                reasoningTokens = part.tokens,
                                elapsedMs = part.elapsedMs,
                                // Whether a block nobody has touched is open is the appearance
                                // setting's business, and the block owns that rule: live ones are
                                // always open, settled ones follow 历史思考块默认展开. A tap on
                                // the header is the only thing that closes one, and the expansion
                                // table remembers it across the hand-over to the stored message.
                                expandReasoning = expandReasoning,
                                maxHeight = reasoningMaxHeight,
                                followReasoning = followReasoning,
                            )
                            if (!last) Spacer(Modifier.height(0.dp))
                        }

                        is Part.Tools -> {
                            // LivePart and groupRows already group adjacent calls. Drawing
                            // each part once also preserves the source order at hand-over.
                            ToolBundle(
                                tools = part.calls,
                                expansion = reasoningExpansion,
                                blockId = foldSlots[index]!!,
                                // Only the newest block can be the one waiting on a tool.
                                runningTool = runningTool.takeIf { streaming && last },
                                startExpanded = expandTools,
                            )
                            if (!last) Spacer(Modifier.height(0.dp))
                        }

                        is Part.Text -> {
                            AssistantProse(part, streaming, deferSettlement = deferredCompletion,
                                readingKey = "$processRun:text:$index",
                                viewport = reasoningExpansion.viewport("$processRun:text:$index"))
                            if (!last) Spacer(Modifier.height(6.dp))
                        }

                        is Part.Steer -> {
                            // Right-aligned, like any user line, but inside the reply: the
                            // indentation is what says "I said this while it was working".
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                UserBubble(message = part.message, onEdit = onEdit)
                            }
                            if (!last) Spacer(Modifier.height(6.dp))
                        }

                        // 重试留痕：与思考块/工具块同一套栅格（36dp 行高 + 24dp 图标槽 + 8dp +
                        // labelMedium），所以图标与标题左边线和它们对齐；间距只用 part 之间
                        // 那 6dp，不再自己加边距、也不做位移。
                        is Part.Trace -> {
                            TraceBlock(part.note)
                            if (!last) Spacer(Modifier.height(6.dp))
                        }

                        // 压缩块：位置就是它发生的地方。
                        is Part.Compress -> {
                            CompressionBlock(part.checkpoint, reasoningExpansion,
                                foldSlots[index]!!)
                            if (!last) Spacer(Modifier.height(6.dp))
                        }
                    }
                }
            }
            AssistantReplyFooter(
                activities = files,
                streaming = streaming,
                actions = if (message == null) null else { {
                    Row(
                        // **内边距提到整行**：原来只有 [MessageActions] 那组自带
                        // `padding(top = 2.dp, start = 2.dp)`，于是「复制/修改」比「重新回答」
                        // 和「回答切换箭头」低了 2dp、右了 2dp（用户：「重新回答和前面两个没有对齐」）。
                        // 放到行上，整行四个元素共用同一个基准。
                        modifier = ReplyFooterActionsModifier,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // **动作在左、数据在右**（用户：「复制和修改回复的icon移至左侧，如果是最
                        // 新一轮会有个重新回答的话则加在其后面，用时和用量贴右」）。
                        // 顺序：复制 · 修改 · 重新回答（有才画）· 回答切换箭头 —— 箭头放在最后，
                        // 因为它是「这是第几个回答」的导航，跟在同组动作末尾比夹在中间稳。
                        if (LocalAccessibleChatActions.current || LocalConfiguration.current.screenWidthDp < 360 || LocalDensity.current.fontScale >= 1.3f) {
                            ReplyActionsMenu(message, branch, onEdit, onRegenerate, onBranch)
                        } else {
                        MessageActions(message = message, onEdit = onEdit)
                        // 盒间一律 1dp：图标贴盒左以后，盒右内部那 11dp + 这里 1dp = **图标间距 12dp**。
                        if (!LocalChatReadOnly.current && branch?.canRegenerate == true) {
                            Spacer(Modifier.width(1.dp))
                            RegenerateAction(onRegenerate = onRegenerate)
                        }
                        Spacer(Modifier.width(1.dp))
                        if (!LocalChatReadOnly.current) ActionBar(branch = branch, onBranch = onBranch)
                        }
                        Spacer(Modifier.weight(1f))
                        // The round's clock and cost, pinned to the right edge: they are two
                        // questions about the answer, read as one group.
                        TurnMetrics(
                            // The run's own clock when we have it: one round's call is not what
                            // the status line counted while the answer was arriving.
                            elapsedMs = if (runElapsedMs > 0) runElapsedMs else message.elapsedMs,
                            firstTokenMs = message.firstTokenMs,
                            promptTokens = message.promptTokens,
                            completionTokens = message.completionTokens,
                            cachedTokens = message.cachedTokens,
                            engineLabel = engineLabel,
                            // 官方口径 TPS：usage 是这个 run 所有轮的聚合（Σcompletion、ΣdecodeMs），
                            // perSecond 已按 decodeMs 算好。null（端点没报 usage）就不画那一行。
                            tps = usage?.perSecond ?: 0.0,
                        )
                    }
                } },
            )
        }
    }
    // 外观 → 助手回复样式。两种模式共用上面那份内容，只有外层容器不同：
    //   卡片：圆角 + surfaceContainerLow 底色 + 1dp 描边（细线代替阴影，长对话保持平）
    //   扁平：什么都不画，正文直接落在页面上
    // 宽度上限（bubbleMaxWidth）两边都保留，所以「气泡宽度」这个设置在新样式下仍然有效。
    Column(cardWidthModifier.readingRowContent()) {
        if (card) {
            val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
            val cardShape = if (useMiuix) {
                val miuixCorner = com.suixing.agent.ui.theme.miuixScaledCorner(
                    16.dp,
                    com.suixing.agent.ui.theme.LocalMiuixCornerScale.current,
                )
                miuixAssistantCardShape(miuixCorner)
            } else {
                BubbleShape
            }
            Surface(
                // 外观 → 气泡宽度 first, then fillMaxWidth: the cap has to be the outer
                // constraint, or the inner fill would win and the card could never narrow.
                modifier = cardWidthModifier,
                shape = cardShape,
                color = if (useMiuix) {
                    MaterialTheme.colorScheme.surfaceContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                // A hairline instead of a shadow: elevation 0 keeps a long transcript flat, and
                // the outline is what separates a near-white card from a white canvas in light
                // mode, where the two surfaces are 8% apart.
                // 每帧新建 BorderStroke ⇒ remember 住（颜色变才重建；颜色在组合期先读）。
                border = if (useMiuix) {
                    null
                } else {
                    val outline = MaterialTheme.colorScheme.outlineVariant
                    remember(outline) { BorderStroke(1.dp, outline) }
                },
            ) { cardBody() }
        } else {
            Box(cardWidthModifier) { cardBody() }
        }
    }
}

/** Keep typewriter state reads inside the prose rather than the whole reply content. */
@Composable
internal fun AssistantProse(
    part: Part.Text,
    streaming: Boolean,
    typewriter: Boolean = true,
    readingKey: String = "",
    viewport: ReasoningViewport? = null,
    deferSettlement: Boolean = false,
) {
    // History is selectable immediately. A newly mounted live block waits one frame,
    // and selection still waits for streaming and the remaining typed text to finish.
    var selectable by remember { mutableStateOf(!streaming) }
    if (!selectable) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            selectable = true
        }
    }
    val liveText = part.bornAtMs > 0L
    val shown = rememberTypedText(
        text = part.text,
        enabled = typewriter && (streaming || liveText),
        startAtZero = typewriter && liveText,
        retained = viewport?.prose,
        finishing = !streaming,
    )
    val renderingLive = streaming || deferSettlement
    val settled = !renderingLive && shown.length == part.text.length
    val imageSource = part.hasImageMarker ?: remember(part.text) { part.text.contains("![") }
    val segments = if (imageSource) com.suixing.agent.ui.chat.markdown.rememberImageSegments(
        shown, streaming = !settled,
        sourceVersion = part.sourceVersion, sourceId = part.sourceId,
    ) else emptyList()
    // The live and stored rows have different composition owners. Carry the parser along
    // with the typewriter while a gesture holds completion, then release its source/cache.
    val retainParser = !imageSource && !settled
    val parser = if (imageSource) null else if (retainParser) viewport?.growingMarkdown() else viewport?.retainedMarkdown()
    androidx.compose.runtime.SideEffect { if (!retainParser) viewport?.releaseMarkdown() }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalReadingTextKey provides readingKey,
        com.suixing.agent.ui.chat.markdown.LocalRetainedLiveMarkdown provides parser,
    ) {
        val selectionReady = settled && selectable
        SelectableWhenArmed(enabled = selectionReady) {
            if (imageSource) {
                ProseWithImages(segments, streaming = !selectionReady, part = part)
            } else {
                MarkdownText(
                    text = shown,
                    settled = settled,
                    appendFrom = part.sourceVersion,
                    sourceId = part.sourceId,
                )
            }
        }
    }
}

/**
 * 正文按「文字段 / 图片段」逐段画：文字仍交给 MarkdownText（保持原有排版），图片交给
 * [MessageImage]。流式期间图片语法还没写完整时，`splitImageSegments` 会把它当普通文字，
 * 写到 `)` 的那一刻才变成一个图块——不会出现半张图乱跳。
 */
@Composable
private fun ProseWithImages(
    segments: List<MessageSegment>,
    streaming: Boolean,
    part: Part.Text,
) {
    val readingKey = LocalReadingTextKey.current
    Column(Modifier.fillMaxWidth()) {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is MessageSegment.Text -> if (segment.text.isNotBlank()) {
                    val segmentKey = remember(readingKey, index) { readingKey?.let { imageSegmentReadingKey(it, index) } }
                    androidx.compose.runtime.CompositionLocalProvider(LocalReadingTextKey provides segmentKey) {
                        MarkdownText(
                            text = segment.text,
                            settled = !streaming,
                            cursor = false,
                            appendFrom = part.sourceVersion,
                            sourceId = part.sourceId,
                        )
                    }
                }
                is MessageSegment.Image -> MessageImage(segment.url, segment.alt)
            }
        }
    }
}

internal fun imageSegmentReadingKey(partKey: String, index: Int): String = "$partKey:segment:$index"

/**
 * The row under a reply that says "this answer is one of several". Arrows only
 * appear once a second answer exists; re-answering is offered on the newest
 * question alone, because replacing an older answer would orphan everything the
 * conversation built on top of it.
 */

/**
 * 「重新回答」。从 [ActionBar] 里拆出来的：用户要求它跟在**复制/修改**之后、都在行的左侧
 * （「复制和修改回复的icon移至左侧，如果是最新一轮会有个重新回答的话则加在其后面」），
 * 而 [ActionBar] 剩下的只有「这是第几个回答」那组箭头。
 */
@Composable
internal fun RegenerateAction(onRegenerate: () -> Unit) {
    BranchArrow(
        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
        label = "重新回答",
        enabled = true,
        onClick = onRegenerate,
    )
}

private val miuixShapeLock = Any()
private var cachedMiuixCornerDp = Float.NaN
private var cachedMiuixCardShape: RoundedCornerShape? = null

private fun miuixAssistantCardShape(corner: Dp): RoundedCornerShape {
    val value = corner.value
    synchronized(miuixShapeLock) {
        val current = cachedMiuixCardShape
        if (current != null && cachedMiuixCornerDp == value) return current
        return RoundedCornerShape(corner).also {
            cachedMiuixCornerDp = value
            cachedMiuixCardShape = it
        }
    }
}

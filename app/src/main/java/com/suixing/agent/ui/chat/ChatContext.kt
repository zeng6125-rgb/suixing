package com.suixing.agent.ui.chat

import com.suixing.agent.core.formatFixed1
import com.suixing.agent.core.formatGroupedUs
import com.suixing.agent.ui.chat.markdown.MarkdownText
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.theme.LocalUseMiuix
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.ui.components.CircleIconAction
import com.suixing.agent.agent.StreamStats
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.TODO_COMPLETED
import com.suixing.agent.data.TODO_IN_PROGRESS
import com.suixing.agent.data.TodoItem
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingIconPainter
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.suixing.agent.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
/**
 * The context entry on the title capsule's right end (user: 「原圆环的内容移至标题胶囊右侧，
 * 可以换个 icon」): a bar-chart glyph, and a popup that opens **downward** — the bar sits at the
 * screen's top, so the ring's upward-opening card would leave the window here. Its content is
 * the ring's original detail card, unchanged.
 */
@Composable
internal fun TopBarContextEntry(
    readoutState: State<ChatContextReadout>,
) {
    var open by remember { mutableStateOf(false) }
    val openEntry = remember { { open = true } }
    val closeEntry = remember { { open = false } }
    BackHandler(enabled = open, onBack = closeEntry)
    val density = LocalDensity.current
    // 锚定 Box：MenuCard 的 Popup 以它为锚（原 28dp Box 的壳，壳里的按钮统一走
    // [CircleIconAction]：28dp 圆、字形 16dp、有界圆形涟漪 —— 原参数原样收编）。
    // enforceTouchTarget = false：嵌在头部行的既有热区里，不补 48dp（会撑高行）。
    Box {
        CircleIconAction(
            icon = com.suixing.agent.ui.components.suixingIconPainter(R.drawable.ic_chart_column),
            label = "上下文用量明细",
            onClick = openEntry,
            size = 32.dp,
            glyphSize = 20.dp,
            enforceTouchTarget = false,
        )
        // **直接复用 MenuCard**（模型选择等七处同一个组件）：同一个 Popup、同一套卡片外框、
        // 同一套 110ms 进出场。这里需要显式定位，所以传 popupPositionProvider。
        // **provider 必须 remember**（优化清单 chat-P1）：原来每次重组都在组合体里 new 一个
        // 匿名对象 ⇒ `MenuCard` 的参数恒变，弹卡开着时每帧都重跑定位。
        val ringProvider = remember(density) {
            val gap = with(density) { 8.dp.roundToPx() }
            val edge = with(density) { POPUP_EDGE_AIR.roundToPx() }
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize,
                ): IntOffset {
                    val maxLeft = (windowSize.width - edge - popupContentSize.width).coerceAtLeast(edge)
                    val x = anchorBounds.left.coerceIn(edge, maxLeft)
                    val maxTop = (windowSize.height - edge - popupContentSize.height).coerceAtLeast(edge)
                    val y = (anchorBounds.bottom + gap).coerceAtMost(maxTop)
                    return IntOffset(x, y)
                }
            }
        }
        val windowWidth = LocalConfiguration.current.screenWidthDp.dp
        val cardContent: @Composable ColumnScope.() -> Unit = remember(readoutState) {
            {
                val readout = readoutState.value
                Box {
                    ContextRingCard(
                        used = readout.contextUsed,
                        estimated = readout.reading?.estimated == true,
                        window = readout.contextWindow,
                        model = readout.activeModel,
                        sessionTokens = readout.sessionTokens,
                        sessionEstimate = readout.sessionEstimate,
                        sessionSplit = readout.sessionSplit,
                        sessionTurns = readout.sessionTurns,
                        sessionPerSecond = readout.session?.perSecond ?: 0.0,
                        sessionCachePercent = readout.session?.cachePercent ?: 0.0,
                        sessionElapsedMs = readout.sessionElapsedMs,
                    )
                }
            }
        }
        MenuCard(
            visible = open,
            onDismiss = closeEntry,
            // **显式定位**：锚点就是这个 28dp 的图表按钮，卡片顶边 = 按钮下沿 + 8dp（向下长），
            // 右缘 = 按钮右缘，横纵都留 16dp 边距。全程只用 Popup 给的 anchorBounds 与卡片实际
            // 尺寸，不依赖 cardWidth 之类的测量状态 ⇒ 打开后位置不会再变一次。
            alignment = Alignment.TopStart,
            offset = IntOffset.Zero,
            popupPositionProvider = ringProvider,
            focusable = false,
            glassMinWidth = 244.dp,
            glassMaxWidth = popupCap(300.dp, windowWidth),
            glassPreferAbove = false,
            glassAnchorMode = com.suixing.agent.ui.components.GlassPopupAnchorMode.TriggerLeft(),
            content = cardContent,
        )
    }
}

/**
 * One label/value line of the ring's and the metrics' cards.
 *
 * The value is right-aligned on a shared column rather than set beside the label: a stack of
 * 「输入 83.6k / 缓存读取 82.4k / 未缓存输入 1.2k」 reads as a table when the
 * numbers line up on one edge, and as prose when each number starts wherever its label happened
 * to end. The card itself is given a floor width so that column has room to exist.
 */
private val RingDetailRowModifier = Modifier.fillMaxWidth().padding(vertical = 1.5.dp)
private val RingDetailGapModifier = Modifier.width(12.dp)

@Composable
internal fun RingDetail(label: String, value: String) {
    Row(
        // Fills its parent, and the parent is sized to the widest row (see the cards): that is
        // what lines the numbers up. It deliberately does not ask for the screen's width — the
        // first attempt did, and a popup that should hug its content grew to the full screen.
        // 1.5dp top and bottom is the line spacing the user asked for: two rows meet with 3dp
        // between them, and a card's own 12-14dp of padding swallows the outer two halves.
        modifier = RingDetailRowModifier,
        // Centred, and it has to be said: the value is a size smaller than its label, so a
        // Top alignment would hang the number off the label's cap line.
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        Spacer(RingDetailGapModifier)
        val baseValueStyle = MaterialTheme.typography.labelSmall
        val valueStyle = remember(baseValueStyle) { baseValueStyle.copy(fontWeight = FontWeight.SemiBold) }
        val onSurface = MaterialTheme.colorScheme.onSurface
        val valueColor = remember(onSurface) { onSurface.copy(alpha = 0.72f) }
        Text(
            text = value,
            // A size under the label: the numbers are the detail of the line, and at the
            // label's own size they read as a second heading beside it. SemiBold, so that a
            // size down is still the heavier of the two: the number is what the line is for,
            // and the label carries it in the regular weight.
            style = valueStyle,
            // A shade under the label's own tone: the numbers are the detail, and at full
            // onSurface they read heavier than the labels they belong to.
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
}

/**
 * 12.3k / 950 / 1.2M — the short form the context readouts use.
 *
 * Past a million the k form stops being readable (a long conversation's own tally runs to
 * hundreds of millions of tokens, and 「143798.2k」 says nothing); M is the unit a person
 * actually reads.
 */
internal fun shortTokens(tokens: Int): String = when {
    tokens < 1000 -> "$tokens"
    tokens < 1_000_000 -> formatFixed1(tokens / 1000.0, Locale.US, "k")
    else -> formatFixed1(tokens / 1_000_000.0, Locale.US, "M")
}

/**
 * The whole number, thousands separated: 「8,502,144 tok」.
 *
 * [shortTokens] answers "how big is this" at a glance, which is right for a window or a meter.
 * The three rows of the ring's split are read against a bill instead, so they are given in
 * full — a rounded figure cannot be checked against anything.
 */
internal fun fullTokens(tokens: Long): String = formatGroupedUs(tokens)

/** The three parts of a conversation's spend, as the endpoint itself reports them. */
@androidx.compose.runtime.Immutable
data class SessionSplit(val uncached: Long, val cached: Long, val output: Long)

/**
 * Sums [SessionSplit] off the stored usage rows, the same rows [SessionStats] divides its hit
 * rate by, so the parts and the rate are two readings of one measurement.
 */
internal fun sessionSplitOf(messages: List<StoredMessage>): SessionSplit {
    // **一趟扫完**（原先是同一个 list 上三趟 sumOf）：逐条累加，语义与三次 sumOf 等价
    // （整数加法可交换，最后再 coerceAtLeast）。
    var uncached = 0L
    var cached = 0L
    var output = 0L
    for (m in messages) {
        uncached += m.promptTokens.toLong() - m.cachedTokens.toLong()
        cached += m.cachedTokens.toLong()
        output += m.completionTokens.toLong()
    }
    return SessionSplit(
        uncached = uncached.coerceAtLeast(0L),
        cached = cached,
        output = output,
    )
}

/**
 * The messages a compression record covers, or null when this transcript no longer holds
 * both ends of the span — a branch switch, or a conversation trimmed by hand.
 */
internal fun checkpointSpan(
    messages: List<StoredMessage>,
    checkpoint: ContextCheckpoint,
    positions: Map<String, Int>? = null,
): List<StoredMessage>? {
    val from = if (positions == null) messages.indexOfFirst { it.id == checkpoint.fromMessageId } else positions[checkpoint.fromMessageId] ?: -1
    val to = if (positions == null) messages.indexOfFirst { it.id == checkpoint.toMessageId } else positions[checkpoint.toMessageId] ?: -1
    if (from < 0 || to < from) return null
    return messages.subList(from, to + 1)
}

/**
 * One compression the engine made, drawn where it happened.
 *
 * A separator, not a bubble: it is not something either side said, it is a note about the
 * transcript itself. Folded it is a single line; opened it shows the summary the model
 * produced — bounded, because a summary can be long — and, on request, the messages it
 * replaced. Those originals are still on disk, which is the whole point of keeping a record:
 * the conversation is never actually lost, only folded.
 */
/** 压缩卡里所有次要文字的统一字号：标题、meta、按钮、原文表头都走它。 */
@Composable
private fun checkpointMetaStyle() = MaterialTheme.typography.labelMedium

private val CheckpointButtonPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
private val QueueRowShape = RoundedCornerShape(14.dp)
private val QueueThumbShape = RoundedCornerShape(6.dp)
private val FailureReceiptShape = RoundedCornerShape(12.dp)

@Composable
internal fun CheckpointCard(
    checkpoint: ContextCheckpoint,
    originals: List<StoredMessage>,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    val title = remember(checkpoint.at) { "已压缩上下文 · ${formatTime(checkpoint.at)}" }
    val preview = remember(originals.size) { "${originals.size} 条消息 → 摘要" }
    val onToggle = remember { { expanded = !expanded } }
    val onToggleOriginal = remember { { showOriginal = !showOriginal } }
    // *和思考块/工具块同一个折叠壳**（用户：「不要直勾勾显示在卡片下方，像工具块思考块一样
    ProcessCard(
        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_minimize_2),
        title = title,
        expanded = expanded,
        onToggle = onToggle,
        preview = preview,
        modifier = modifier,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            // **按 Markdown 渲染**：摘要是模型写的正文，含 `**粗体**`、有序列表；
            // 用纯 Text 会把星号原样显示（用户截图实证）。
            MarkdownText(
                text = checkpoint.summary,
                style = thinkingStyle(),
                color = scheme.onSurfaceVariant,
            )
        }
        // **一行**：按钮在文案前面，两者同一字号（用户：查看原文应与这些同一行、且在文案前，
        // 按钮不要太高、涟漪用原生）。TextButton 的默认 indication 就是 M3 原生涟漪，
        // 这里只压掉它自带的高度 —— `minHeight = 0` + 极小垂直 padding，点按区仍靠外边距保住。
        // **Row 必须撑满宽度**：它是包裹内容宽度的，给里面的 Text 加 `end` padding 只会把
        // Row 本身撑宽，文案位置一点不动 —— 用户两次说「右边距再大一点点」都没变化的真因。
        // 撑满之后，右侧留白才真的把文字边界往左推。
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SuixingTextButton(
                onClick = onToggleOriginal,
                colors = ButtonDefaults.textButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = scheme.primary,
                ),
                contentPadding = CheckpointButtonPadding,
                modifier = Modifier.heightIn(min = 0.dp),
            ) {
                Text(
                    text = if (showOriginal) "收起原文" else "查看原文",
                    style = checkpointMetaStyle(),
                    color = scheme.primary,
                )
            }
            Text(
                text = remember(checkpoint.promptTokens) { "压缩前约 ${shortTokens(checkpoint.promptTokens)} tokens" },
                style = checkpointMetaStyle(),
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
                // 右侧留白交给上面的 Row（撑满后 padding 才会真的推动文字边界）
            )
        }
        if (showOriginal) {
            val baseLabelSmall = MaterialTheme.typography.labelSmall
            val headerStyle = remember(baseLabelSmall) { baseLabelSmall.copy(fontWeight = FontWeight.SemiBold) }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
            ) {
                item(key = "original-header", contentType = "header") {
                    Text(
                        text = "被压缩的原文（${originals.size} 条）",
                        style = headerStyle,
                        color = scheme.onSurfaceVariant,
                    )
                }
                items(originals, key = { it.id }, contentType = { "original-message" }) { original ->
                    val heading = remember(original.role, original.timestamp) {
                        "${if (original.role == Roles.USER) "我" else "JAgent"} · ${formatTime(original.timestamp)}"
                    }
                    Column {
                        Text(
                            text = heading,
                            style = baseLabelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                        Text(
                            text = original.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** How far a queued line is inset from the pill on each side, so it reads as narrower. */
internal val STEER_QUEUE_INSET = 12.dp
private val SteerQueueModifier = Modifier.fillMaxWidth().padding(horizontal = STEER_QUEUE_INSET)
private val QueueRowModifier = Modifier.fillMaxWidth().height(36.dp)
private val QueueRowSteerPaddingModifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp)
private val QueueRowTodoPaddingModifier = Modifier.fillMaxSize().padding(start = 10.dp, end = 12.dp)
private val QueueIconModifier = Modifier.size(15.dp)
private val QueueGapModifier = Modifier.width(8.dp)
private val QueueThumbModifier = Modifier.size(24.dp).clip(QueueThumbShape)

private val PendingSteer.preview: String
    get() = if (text.isBlank() && imagesBase64.isNotEmpty()) "（图片）" else text

@Composable
internal fun SteerQueue(
    lines: List<PendingSteer>,
    nextTurn: Boolean,
    undelivered: Boolean,
    onSwap: (String, String) -> Unit,
    onPromote: (String) -> Unit,
    onEdit: (PendingSteer) -> Unit,
    onDelete: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val queueScope = rememberCoroutineScope()
    Surface(shape = QueueRowShape, color = scheme.surfaceContainerHigh, modifier = SteerQueueModifier) {
        val head = lines.first()
        if (lines.size == 1) {
            val onHeadPromote = remember(head.id, onPromote) { { onPromote(head.id) } }
            val onHeadEdit = remember(head, onEdit) { { onEdit(head) } }
            val onHeadDelete = remember(head.id, onDelete) { { onDelete(head.id) } }
            SteerQueueRow(
                head, undelivered, nextTurn,
                previewScope = queueScope,
                onPromote = onHeadPromote,
                onEdit = onHeadEdit,
                onDelete = onHeadDelete,
            )
        } else {
            var expanded by remember { mutableStateOf(false) }
            val expansion = updateTransition(expanded, label = "steerQueue")
            val arrowAngle = expansion.animateFloat(
                transitionSpec = { tween(if (targetState) 200 else 140) },
                label = "steerQueueArrow",
            ) { if (it) 180f else 0f }
            val title = when {
                undelivered -> "未送达"
                nextTurn -> "待发送"
                else -> "插话队列"
            }
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clickable(onClickLabel = if (expanded) "收起队列" else "展开队列") { expanded = !expanded }
                        .heightIn(min = 40.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(suixingIcon(R.drawable.ic_clock), null, QueueIconModifier, tint = scheme.primary)
                    Text("$title · ${lines.size} 条", style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                    Box(Modifier.weight(1f)) {
                        expansion.AnimatedVisibility(
                            visible = { !it },
                            enter = fadeIn(tween(110, delayMillis = 30)),
                            exit = fadeOut(tween(90)),
                        ) {
                            Text(
                                head.preview,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        suixingIcon(R.drawable.ic_chevron_down),
                        contentDescription = null,
                        modifier = QueueIconModifier.graphicsLayer { rotationZ = arrowAngle.value },
                        tint = scheme.onSurfaceVariant,
                    )
                }
                expansion.AnimatedVisibility(
                    visible = { it },
                    enter = SuixingMotion.PanelEnter,
                    exit = SuixingMotion.PanelExit,
                ) {
                    Column {
                        HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = scheme.outlineVariant)
                        val listState = rememberLazyListState()
                        LazyColumn(state = listState, modifier = Modifier.heightIn(max = 144.dp)) {
                            itemsIndexed(
                                lines,
                                key = { _, line -> line.id },
                                contentType = { _, _ -> "steer-queue-row" },
                            ) { index, line ->
                                val prevId = if (index > 0) lines[index - 1].id else null
                                val nextId = if (index < lines.lastIndex) lines[index + 1].id else null
                                val onRowPromote = remember(line.id, onPromote) { { onPromote(line.id) } }
                                val onRowEdit = remember(line, onEdit) { { onEdit(line) } }
                                val onRowDelete = remember(line.id, onDelete) { { onDelete(line.id) } }
                                val onRowMoveUp = remember(prevId, line.id, index, onSwap, listState) {
                                    if (prevId == null) null else ({
                                        onSwap(prevId, line.id)
                                        listState.keepQueuePosition(index - 1)
                                    })
                                }
                                val onRowMoveDown = remember(nextId, line.id, index, onSwap, listState) {
                                    if (nextId == null) null else ({
                                        onSwap(line.id, nextId)
                                        listState.keepQueuePosition(index + 1)
                                    })
                                }
                                SteerQueueRow(
                                    line, undelivered, nextTurn,
                                    previewScope = queueScope,
                                    onPromote = onRowPromote,
                                    onEdit = onRowEdit,
                                    onDelete = onRowDelete,
                                    modifier = Modifier.animateItem(),
                                    position = index + 1,
                                    onMoveUp = onRowMoveUp,
                                    onMoveDown = onRowMoveDown,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// Pin the viewport by position during a swap, otherwise a moved first key can hide its neighbour.
private fun LazyListState.keepQueuePosition(target: Int) {
    val info = layoutInfo
    val first = firstVisibleItemIndex
    val lastFull = info.visibleItemsInfo.lastOrNull { it.offset + it.size <= info.viewportEndOffset }
    when {
        target <= first -> requestScrollToItem(target)
        lastFull != null && target > lastFull.index -> requestScrollToItem(first + target - lastFull.index)
        else -> requestScrollToItem(first, firstVisibleItemScrollOffset)
    }
}

@Composable
private fun SteerQueueRow(
    steer: PendingSteer,
    undelivered: Boolean,
    nextTurn: Boolean,
    previewScope: kotlinx.coroutines.CoroutineScope,
    onPromote: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    position: Int? = null,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier.then(QueueRowSteerPaddingModifier).heightIn(min = if (position == null) 36.dp else 42.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (position == null) {
            Icon(suixingIcon(R.drawable.ic_clock), null, QueueIconModifier, tint = scheme.onSurfaceVariant)
        } else {
            Text(
                position.toString(),
                modifier = Modifier.width(20.dp),
                textAlign = TextAlign.Center,
                color = if (position == 1) scheme.primary else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Spacer(QueueGapModifier)
        val label = steer.preview
        steer.imagesBase64.firstOrNull()?.let { firstImage ->
            var thumb by remember(firstImage) { mutableStateOf<ImageBitmap?>(null) }
            LaunchedEffect(firstImage) {
                thumb = decodeAttachment(firstImage, target = THUMB_PX)?.asImageBitmap()
            }
            // Tapping the thumbnail opens the picture at full size. The decode happens on the tap,
            // not in the row: the 24dp copy above is downsampled to [THUMB_PX] and blowing it up
            // would show exactly the blur the user is trying to avoid, so the base64 is decoded
            // again — on IO — at a size worth looking at.
            val rowContext = LocalContext.current
            var fullPicture by remember(firstImage) { mutableStateOf<ImageBitmap?>(null) }
            thumb?.let { picture ->
                val thumbIndication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
                    LocalIndication.current
                } else {
                    remember { ripple() }
                }
                val thumbModifier = remember(thumbIndication, firstImage, previewScope, rowContext) {
                    QueueThumbModifier.clickable(
                        interactionSource = null,
                        indication = thumbIndication,
                    ) {
                        previewScope.launch {
                            val decoded = decodeAttachment(firstImage, target = FULL_PREVIEW_PX)
                            if (decoded == null) {
                                Toast.makeText(rowContext, "这张图片打不开", Toast.LENGTH_SHORT).show()
                            } else {
                                fullPicture = decoded.asImageBitmap()
                            }
                        }
                    }
                }
                Image(
                    bitmap = picture,
                    contentDescription = "查看图片",
                    contentScale = ContentScale.Crop,
                    modifier = thumbModifier,
                )
                Spacer(QueueGapModifier)
            }
            val dismissFullPicture = remember(firstImage) { { fullPicture = null } }
            fullPicture?.let { picture ->
                ImagePreviewDialog(
                    bitmap = picture,
                    contentDescription = "排队中的图片",
                    // 与**对话里的图片预览**一致（用户：我要跟对话那样的图片全屏预览）：
                    // keepKeyboard = false ⇒ 走 Dialog，系统遮罩 + 与气泡里那张同一套交互。
                    keepKeyboard = false,
                    onDismiss = dismissFullPicture,
                )
            }
        }
        Text(
            text = if (undelivered && position == null) "$label（未送达）" else label,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val promoteLabel = when {
            nextTurn -> "立即插入"
            undelivered -> "发送"
            else -> "立即插话"
        }
        if (position == null) {
            QueueAction(icon = R.drawable.ic_arrow_up, label = promoteLabel, onClick = onPromote)
            QueueAction(icon = R.drawable.ic_square_pen, label = "编辑", onClick = onEdit)
            QueueAction(icon = R.drawable.ic_trash, label = "删除", onClick = onDelete)
        } else {
            QueueMoveButton(R.drawable.ic_chevron_up, "上移第 $position 条", onMoveUp)
            QueueMoveButton(R.drawable.ic_chevron_down, "下移第 $position 条", onMoveDown)
            Box {
                var menuOpen by remember { mutableStateOf(false) }
                QueueAction(R.drawable.ic_more_vertical, "第 $position 条的更多操作") { menuOpen = true }
                ActionMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    ActionMenuItem(text = { Text(promoteLabel) }, onClick = { menuOpen = false; onPromote() })
                    ActionMenuItem(text = { Text("编辑") }, onClick = { menuOpen = false; onEdit() })
                    ActionMenuItem(text = { Text("删除") }, destructive = true, onClick = { menuOpen = false; onDelete() })
                }
            }
        }
    }
}

@Composable
private fun QueueMoveButton(icon: Int, label: String, action: (() -> Unit)?) {
    CircleIconAction(
        suixingIconPainter(icon), label, action ?: {}, size = 36.dp,
        enabled = action != null, enforceTouchTarget = false,
    )
}

/**
 * One line of the agent's board, above the composer.
 *
 * The same body as [SteerQueueRow] on purpose — 36dp, the same radius and container — because
 * the two stacks sit one above the other and a different shape would read as a different app's
 * card. What differs is the content: the glyph is the item's status (a tick once it is done,
 * the list glyph while it is still ahead), the row being worked on is tinted with the brand
 * colour, and a finished line is dimmed rather than removed mid-drag of the eye.
 *
 * [tally] is 「已完成/总数」, drawn on the board's first row alone.
 */
@Composable
internal fun TodoQueueRow(
    item: TodoItem,
    tally: String?,
    /** 点这一行看完整清单；null 时不可点（只作展示用）。 */
    onClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val done = item.status == TODO_COMPLETED
    val active = item.status == TODO_IN_PROGRESS
    val doneColor = remember(scheme.onSurfaceVariant) { scheme.onSurfaceVariant.copy(alpha = 0.6f) }
    val ink = when {
        active -> scheme.primary
        done -> doneColor
        else -> scheme.onSurfaceVariant
    }
    // Surface 的 onClick 重载：可点时它自己带 ripple 与语义，不用另加 clickable。
    val shape = QueueRowShape
    val modifier = QueueRowModifier
    val body: @Composable () -> Unit = {
        Row(
            modifier = QueueRowTodoPaddingModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(
                    if (done) R.drawable.ic_circle_check else R.drawable.ic_list_checks,
                ),
                contentDescription = null,
                tint = if (active) scheme.primary else scheme.onSurfaceVariant,
                modifier = QueueIconModifier,
            )
            Spacer(QueueGapModifier)
            Text(
                text = item.subject,
                style = MaterialTheme.typography.labelMedium,
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (tally != null) {
                Spacer(QueueGapModifier)
                Text(
                    text = tally,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
    if (LocalUseMiuix.current) {
        MiuixSurfaceContainer(
            onClick = onClick,
            shape = shape,
            color = scheme.surfaceContainerHigh,
            modifier = modifier,
            content = body,
        )
    } else if (onClick == null) {
        Surface(shape = shape, color = scheme.surfaceContainerHigh, modifier = modifier) { body() }
    } else {
        // 可点：整行就是「看完整清单」的入口，形状/颜色/高度与不可点时完全一致。
        Surface(
            onClick = onClick,
            shape = shape,
            color = scheme.surfaceContainerHigh,
            modifier = modifier,
        ) { body() }
    }
}

/**
 * 卡片底部的一行原因：中断、上游截断、失败。
 *
 * 属于这一轮的回答，所以跟着卡片走 —— 用户看到「连接中断」时，它就该长在那条半截回答的下面，
 * 而不是屏幕顶上一条与内容无关的浮层。样式用卡片里既有的一档小字（labelSmall）加错误色，
 * 不再新造一种提示形态。
 */
/**
 * 错误提示里的「复制」图标按钮：**涟漪是一个贴着图标大小的圆**。
 *
 * 原来两处都不对（用户：「错误条的复制的涟漪和实际控件大小不符且还是正方形的」）：
 *  · 回执卡那枚是 `Box(26.dp).clickable{}` —— 没 clip，Material 的 bounded 涟漪被方框切住，
 *    看起来是**方的**；而可见图标只有 14dp，涟漪比图标大了一圈。
 *  · 瞬时那行用的是 Material 的 `IconButton(24.dp)`：涟漪是圆的，但仍是 24dp 包着 13dp 的图标。
 *
 * 做法照本项目既有的写法（`Buttons.kt` 的 `FlatIconButton`、`SettingControls.kt` 的滑块拇指）：
 * **无界圆涟漪，半径 = 可见图标的半径** ⇒ 涟漪就是图标那么大、且是圆的。
 *
 * 可点区大小沿用原值（回执 26dp、瞬时那行 24dp），因此布局与之前逐像素一致。
 */
private val ErrorIconSizeModifier = Modifier.size(14.dp)
private val ErrorRowGapModifier = Modifier.width(6.dp)
private val RunReasonRowModifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp, end = 4.dp)
private val FailureReceiptRowPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)

@Composable
private fun CopyGlyphIcon(
    tint: Color,
    /** 可见图标的大小。 */
    glyphSize: Dp,
    contentDescription: String,
    onClick: () -> Unit,
    /** 可点区（也是涟漪那个圆）的直径。 */
    touchSize: Dp = 24.dp,
    /**
     * 按钮整体上移多少 —— 用来把**居中**的图标落到调用方指定的那条基线上
     * （回执那枚要与左边告警图标同高）。
     */
    lift: Dp = 0.dp,
) {
    val indication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        LocalIndication.current
    } else {
        remember { ripple() }
    }
    val density = LocalDensity.current
    val liftPx = remember(density, lift) { with(density) { (-lift).roundToPx() } }
    val boxModifier = remember(touchSize, liftPx, indication, onClick) {
        Modifier
            .size(touchSize)
            .offset { IntOffset(0, liftPx) }
            // **圆**：涟漪被这个圆裁住（用户：「还是正方形的」）。
            .clip(CircleShape)
            .clickable(
                interactionSource = null,
                // **有界涟漪**：画在按钮范围内、被上面的圆裁住。
                // 上一版用的是**无界**涟漪（跟着手指走的小圆，半径只有图标的一半）——
                // 于是它既小、又和图标对不上（用户：「涟漪和icon位置没不上…涟漪很小」）。
                // 有界涟漪 + 图标居中 ⇒ 按在图标上时，涟漪的圆心就是图标的圆心。
                indication = indication,
                onClick = onClick,
            )
    }
    val glyphModifier = remember(glyphSize) { Modifier.size(glyphSize) }
    Box(
        modifier = boxModifier,
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy),
            contentDescription = contentDescription,
            tint = tint,
            modifier = glyphModifier,
        )
    }
}

@Composable
internal fun RunReasonLine(reason: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = RunReasonRowModifier,
        // 垂直居中而不是顶对齐：顶对齐 + 图标自己再 padding(top = 1dp) 会把 14dp 的图标
        // 压成 12dp 并整条偏上 —— 用户看到的「错误提示和 icon 没有对齐」。
        // 居中之后图标、文字行、右侧复制按钮在同一条中线上。
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_alert),
            contentDescription = null,
            tint = scheme.error,
            modifier = ErrorIconSizeModifier,
        )
        Spacer(ErrorRowGapModifier)
        Text(
            text = reason,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.error,
            modifier = Modifier.weight(1f),
        )
        // 错误提醒可复制（用户：「错误提醒怎么还不能复制」）：排查要的就是这段原文。
        val copyReason = rememberCopyAction()
        val onCopyReason = remember(copyReason, reason) { { copyReason(reason) } }
        CopyGlyphIcon(
            tint = scheme.error,
            glyphSize = 13.dp,
            contentDescription = "复制错误提醒",
            onClick = onCopyReason,
            touchSize = 24.dp,
        )
    }
}

/**
 * 失败回执：run 最终失败时 VM 落盘的一条 system 消息画成的红色小卡。
 *
 * 与 [RunReasonLine] 的分工：那条是**进行中/刚结束**时挂在最后一张卡片里的小红字（会随横幅
 * 计时消失）；这一条是**留在会话记录里**的那一份 —— 用户原话「如果最终确实是失败了，需要把
 * 失败的提示类似气泡那样作为回复」。全宽、可换行、不截断，重开会话还在。
 */
@Composable
internal fun FailureReceiptRow(text: String) {
    val scheme = MaterialTheme.colorScheme
    val receiptColor = remember(scheme.errorContainer) { scheme.errorContainer.copy(alpha = 0.5f) }
    Surface(
        modifier = Modifier.fillMaxWidth().readingRowContent(),
        shape = FailureReceiptShape,
        color = receiptColor,
    ) {
        // 图标要与**正文第一行的中线**对齐（用户：「我要你让icon和正文第一行对齐」）。
        // 图标 14dp、正文行高比它高 ⇒ 直接顶对齐会让图标整体偏上；写死一个上边距也只是
        // 让两枚图标互相对齐（上一版就错在这），跟第一行的中线还是差一截。
        // 这里按行高算：图标中心 = 行高的一半 = 第一行的中线。
        val bodySmall = MaterialTheme.typography.bodySmall
        val density = LocalDensity.current
        val iconTop = remember(density, bodySmall) {
            with(density) {
                val lineHeight = bodySmall.lineHeight.toDp()
                val inkShift = (bodySmall.fontSize.value * 0.06f).sp.toDp()
                ((lineHeight - 14.dp) / 2 + inkShift).coerceAtLeast(0.dp)
            }
        }
        val iconTopPx = remember(density, iconTop) { with(density) { iconTop.roundToPx() } }
        val alertIconModifier = remember(iconTopPx) {
            ErrorIconSizeModifier.offset { IntOffset(0, iconTopPx) }
        }
        Row(
            modifier = FailureReceiptRowPaddingModifier,
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_alert),
                contentDescription = null,
                tint = scheme.error,
                // **用 offset 而不是 padding**：padding 会把 14dp 的图标**压扁**成
                // 14−iconTop 高（墨迹中心也随之偏上），两枚图标因此不等大。offset 只挪位置、
                // 不改尺寸 ⇒ 告警图标与右边那枚复制图标都是完整的 14dp，墨迹中心都在
                // 「正文第一行的中线 + inkShift」上（这本来就是上面那段注释的意图）。
                modifier = alertIconModifier,
            )
            Spacer(ErrorRowGapModifier)
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            // 同 [RunReasonLine]：回执也要能复制（排查要原文）。
            //
            // **图标与左边那枚同高**（用户：「这两个icon要跟第一行垂直居中啊，你这样都没有对齐」）：
            // 早先是 Material 的 `IconButton`，它把图标在 26dp 的方框里**居中**，于是它比左边的
            // 告警图标低了 6dp —— 文字换行成两行时，两枚图标更不在同一条中线上。现在是 26dp 的
            // 可点区域 + 顶部对齐，图标自己补上边距（与左边那枚一致，正文第一行的中线就在那儿）。
            val copyError = rememberCopyAction()
            val onCopyError = remember(copyError, text) { { copyError(text) } }
            CopyGlyphIcon(
                tint = scheme.error,
                glyphSize = 14.dp,
                contentDescription = "复制错误提醒",
                onClick = onCopyError,
                touchSize = 24.dp,
                // 图标在按钮里**居中**（涟漪的圆心因此就是图标的圆心），所以按钮整体要上移
                // 「按钮半径 − 图标半径 − iconTop」，好让图标落到左边告警图标那条基线上。
                lift = (24.dp / 2 - 14.dp / 2) - iconTop,
            )
        }
    }
}






/**
 * The glyph for an approval mode, from the drawables the app already ships.
 *
 * A tick when tools run on their own, a person-with-shield while every call is put to the user,
 * an alert shield when they are refused. The icon is the state, which is what makes the row's
 * button readable without opening it.
 */
internal fun approvalIcon(mode: ApprovalMode): Int = when (mode) {
    ApprovalMode.AUTO -> R.drawable.ic_circle_check
    ApprovalMode.ASK -> R.drawable.ic_shield_user
    ApprovalMode.DENY -> R.drawable.ic_shield_alert
}

/** The reading for the four sources above; 0 means there is nothing to draw at all. */

/** True while the last item is on screen — the state that lets a reply auto-scroll. */
internal fun LazyListState.atEnd(slack: Int = 24): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    return last.index >= info.totalItemsCount - 1 &&
        last.offset + last.size <= info.viewportEndOffset + slack
}

/**
 * 抬手后守护窗还开多久。选择手柄在抬手那一刻才出现、框架的 bringIntoView 跟着落在抬手后，
 * 400ms 够盖住它那次程序滚动，又短到不会跟用户随后的正常滚动打架。
 */
internal val LONG_PRESS_SETTLE_MS = 400L

/**
 * The air the composer leaves under its pill, in dp.
 *
 * Named because two places have to agree on it: the composer's own bottom padding, and the room
 * the transcript leaves for the stack (the caller's stackFootprint). They were a literal 12.dp
 * in one of them and a measured number in the other, which is how the two drifted a frame apart.
 */
internal val COMPOSER_BOTTOM_PAD = 12.dp

/**
 * The size of a viewport change that is a jump rather than a frame of an animation.
 *
 * The platform animates the IME inset frame by frame where it can — deltas of a few pixels, and
 * the list follows them one for one, which is what makes the motion match the keyboard. A ROM
 * that hands the whole inset over at once produces one delta of several hundred pixels instead,
 * and that is the one worth animating.
 */
internal const val KEYBOARD_JUMP_PX = 40f

/** Matches the platform's own keyboard animation, so the two read as one motion. */
internal const val KEYBOARD_ANIM_MS = 220



/**
 * 折叠类卡片（压缩卡）与助手卡对齐时需要的**左右内缩**。
 *
 * 与 `AssistantRow` 同一套口径：
 * - **卡片模式**：卡片自己的 16dp 内边距（列表另有 16dp contentPadding）；
 * - **扁平模式**：用「设置 → 外观」里的左右留白 `flatPad`。
 *
 * 抽成纯函数是为了可测：宽度这条用户已经反复提过三次，每次都是"看起来差几 dp"，
 * 而这几个数字此前没有任何单元测试保护。
 */
internal fun checkpointInsetDp(cardMode: Boolean, flatPad: Float): Float =
    if (cardMode) 16f else flatPad.coerceAtLeast(0f)

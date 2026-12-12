package com.suixing.agent.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.data.*
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.LocalDate

@androidx.compose.runtime.Immutable
internal data class UsageViewData(
    val snapshot: UsageSnapshot, val today: LocalDate, val windows: Map<Int, UsageWindow>,
    val heatmap: UsageWindow, val all: UsageBucket,
    val deleted: UsageBucket,
)

internal fun prepareUsageViewData(
    snapshot: UsageSnapshot, today: LocalDate, previous: UsageViewData?,
): UsageViewData {
    if (previous?.snapshot === snapshot && previous.today == today) return previous
    val windows = usageWindows(snapshot, listOf(7, 30, 90), today)
    return UsageViewData(snapshot, today, windows, windows.getValue(90), snapshot.coverage, snapshot.deletedCoverage)
}

private const val COLLAPSED_MODEL_COUNT = 5
private val UsageRangeLabels = listOf("近 7 天", "近 30 天", "近 90 天")
private val UsageRangeValues = listOf(7, 30, 90)
private val UsageModelPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val UsageModelFadeInSpec = tween<Float>(180)
private val UsageModelFadeOutSpec = tween<Float>(120)
private val UsageChevronTween = tween<Float>(220)
private val UsageToggleSizeSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 560f)
private val UsageListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val UsageListSpacing = Arrangement.spacedBy(10.dp)
private val UsageLoadingRowModifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)
private val UsageLoadingRowSpacing = Arrangement.spacedBy(12.dp)
private val UsageSectionHeaderModifier = Modifier.fillMaxWidth().padding(top = SettingsStyle.SectionTop)
private val UsageToggleButtonSizeModifier = Modifier.fillMaxWidth().heightIn(min = SettingsStyle.ControlHeight)
private val UsageNoteTopPaddingModifier = Modifier.padding(top = 8.dp)
private val UsageSummarySpacerModifier = Modifier.height(12.dp)
private val UsageBreakdownSpacing = Arrangement.spacedBy(6.dp)
private val UsageBreakdownCompactModifier = Modifier.fillMaxWidth().padding(top = 10.dp)
private val UsageBreakdownFullModifier = Modifier.fillMaxWidth()
private val UsageStatRowSpacing = Arrangement.spacedBy(8.dp)
private val UsageStatCardPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp)
private val UsageStatCardGapModifier = Modifier.height(4.dp)
private val UsageToggleIconGapModifier = Modifier.width(4.dp)
private val UsageToggleChevronSizeModifier = Modifier.size(18.dp).preferredFrameRate(FrameRateCategory.High)

@Composable
fun UsageScreen(onBack: () -> Unit) {
    var data by remember { mutableStateOf<UsageViewData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    var range by rememberSaveable { mutableIntStateOf(30) }
    var modelsExpanded by rememberSaveable(range) { mutableStateOf(false) }
    var inspectedModel by remember { mutableStateOf<ModelUsage?>(null) }
    LaunchedEffect(reload) {
        loading = true
        error = null
        try {
            val fresh = Core.usage.refresh()
            val previous = data
            data = withContext(Dispatchers.Default) {
                prepareUsageViewData(fresh, LocalDate.now(), previous)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "用量读取失败，请重试。" }
        finally { loading = false }
    }
    val haptic = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    val infoCardColor = if (LocalUseMiuix.current) {
        scheme.surfaceContainer
    } else {
        scheme.surfaceContainerLow
    }
    SettingsListScaffold(
        title = "用量",
        onBack = onBack,
        actions = {
            PageTopBarAction(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
                contentDescription = "刷新用量",
                onClick = { reload++ },
                enabled = !loading,
            )
        },
    ) { listModifier, listPadding, listState ->
        val current = data
        val activeWindow = remember(current, range) { current?.windows?.getValue(range) }
        val visibleModels = remember(activeWindow, modelsExpanded) {
            activeWindow?.let { if (modelsExpanded) it.models else it.models.take(COLLAPSED_MODEL_COUNT) }.orEmpty()
        }
        LazyColumn(
            state = listState,
            modifier = listModifier.then(UsageListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = UsageListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (error != null) item(key = "error", contentType = "usage-error") {
                SuixingCard {
                    Text(if (current == null) "无法读取用量" else "刷新失败，当前显示上次结果",
                        style = SettingsStyle.cardTitle, color = scheme.error)
                    Text(error.orEmpty(), style = SettingsStyle.description)
                    SuixingTextButton(onClick = { reload++ }, enabled = !loading) { Text("重试") }
                }
            }
            if (current == null) {
                if (loading) item(key = "loading", contentType = "usage-loading") {
                    Row(UsageLoadingRowModifier,
                        horizontalArrangement = UsageLoadingRowSpacing, verticalAlignment = Alignment.CenterVertically) {
                        SuixingCircularProgressIndicator(size = 20.dp, strokeWidth = 2.dp)
                        Text("正在汇总用量…", style = SettingsStyle.body)
                    }
                }
            } else {
                val window = current.windows.getValue(range)
                if (current.snapshot.issues.isNotEmpty()) item(key = "partial", contentType = "usage-notice") {
                    Text("部分记录未能刷新，统计可能不完整。可点右上角刷新重试。",
                        color = scheme.error, style = SettingsStyle.description)
                }
                item(key = "range", contentType = "usage-range") {
                    SegmentedPill(
                        UsageRangeLabels,
                        UsageRangeValues.indexOf(range),
                        onSelect = { range = UsageRangeValues[it] },
                    )
                }
                item(key = "summary", contentType = "usage-summary") {
                    UsageSummary(window, range)
                }
                item(key = "heatmap", contentType = "usage-heatmap") {
                    UsageHeatmap(current.heatmap.days)
                }
                item(key = "daily-chart", contentType = "usage-chart") {
                    UsageDailyChart(window.days, range)
                }
                item(key = "models-title", contentType = "section-header") {
                    Row(
                        modifier = UsageSectionHeaderModifier,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("模型用量", style = SettingsStyle.cardTitle, modifier = Modifier.weight(1f))
                        Text("近 ${range} 天", style = SettingsStyle.metadata, color = scheme.onSurfaceVariant)
                    }
                }
                if (window.models.isEmpty()) item(key = "empty-models", contentType = "empty-models") {
                    SuixingCard(containerColor = infoCardColor) {
                        Text(
                            text = "这段时间没有已记录的模型响应。",
                            style = SettingsStyle.description,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                items(visibleModels, key = { "model:${it.model}" }, contentType = { "model-usage" }) { model ->
                    val onInspect = remember(model) { { inspectedModel = model } }
                    val itemModifier = remember(this) {
                        Modifier.animateItem(
                            fadeInSpec = UsageModelFadeInSpec,
                            placementSpec = UsageModelPlacementSpec,
                            fadeOutSpec = UsageModelFadeOutSpec,
                        )
                    }
                    UsageModelBar(
                        model = model,
                        total = window.usage.tokens.total,
                        onClick = onInspect,
                        modifier = itemModifier,
                    )
                }
                if (window.models.size > COLLAPSED_MODEL_COUNT) item(key = "models-toggle", contentType = "action") {
                    val chevronRotation = animateFloatAsState(
                        targetValue = if (modelsExpanded) 180f else 0f,
                        animationSpec = UsageChevronTween,
                        label = "usage-models-chevron",
                    )
                    val toggleModifier = remember(this) {
                        Modifier
                            .animateItem(
                                fadeInSpec = null,
                                placementSpec = UsageModelPlacementSpec,
                                fadeOutSpec = null,
                            )
                            .then(UsageToggleButtonSizeModifier)
                    }
                    SuixingOutlinedButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            modelsExpanded = !modelsExpanded
                        },
                        modifier = toggleModifier,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Row(
                            modifier = Modifier.animateContentSize(animationSpec = UsageToggleSizeSpec),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AnimatedContent(
                                targetState = if (modelsExpanded) "收起" else "展开全部 ${window.models.size} 个模型",
                                transitionSpec = { SuixingMotion.IconSwapTransition },
                                label = "usage-models-toggle-label",
                            ) { label ->
                                Text(text = label, style = SettingsStyle.metadata)
                            }
                            Spacer(UsageToggleIconGapModifier)
                            Icon(
                                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
                                contentDescription = null,
                                modifier = UsageToggleChevronSizeModifier.graphicsLayer {
                                    rotationZ = chevronRotation.value
                                },
                            )
                        }
                    }
                }
                item(key = "all-time", contentType = "usage-all-time") {
                    val allTimeModifier = remember(this) {
                        Modifier.animateItem(
                            fadeInSpec = null,
                            placementSpec = UsageModelPlacementSpec,
                            fadeOutSpec = null,
                        )
                    }
                    SuixingCard(modifier = allTimeModifier) {
                        Text("全部历史用量", style = SettingsStyle.cardTitle)
                        Text("${usageExact(current.all.tokens.total)} tokens · ${usageExact(current.all.requests)} 次已记录响应",
                            style = SettingsStyle.body)
                        val children = remember(current.snapshot.chats) {
                            current.snapshot.chats.keys.count { it.startsWith("child/") }
                        }
                        Text("包含 ${current.snapshot.chats.size - children} 个主会话、${children} 个子对话的历史记录。删除会话后用量继续保留。",
                            style = SettingsStyle.description, color = scheme.onSurfaceVariant)
                        if (current.deleted.requests > 0) Text(
                            "其中已删除会话：${usageExact(current.deleted.tokens.total)} tokens · ${usageExact(current.deleted.requests)} 次响应",
                            style = SettingsStyle.description, color = scheme.onSurfaceVariant,
                            modifier = UsageNoteTopPaddingModifier,
                        )
                        Text("按已保存的模型响应累计输入与输出；缓存、推理单独展示，不重复加进总量。未保存或未上报的用量无法还原，计费以服务商账单为准。",
                            style = SettingsStyle.description, color = scheme.onSurfaceVariant,
                            modifier = UsageNoteTopPaddingModifier)
                    }
                }
            }
        }
    }
    inspectedModel?.let { model ->
        SuixingDialog(onDismissRequest = { inspectedModel = null }, title = { Text(model.model) },
            text = { UsageBreakdown(model.tokens, model.reported, model.unreported) },
            confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { inspectedModel = null } }) { Text("关闭") } })
    }
}

private val USAGE_SUMMARY_TITLES = listOf("输入", "输出", "已记录响应")
private val USAGE_BREAKDOWN_LABELS = listOf("输入", "输出", "缓存输入（单列）", "推理（单列）", "已报告用量", "未报告用量")

private val USAGE_INTEGER_FORMAT = object : ThreadLocal<Pair<java.util.Locale, NumberFormat>>() {
    override fun initialValue(): Pair<java.util.Locale, NumberFormat> {
        val locale = java.util.Locale.getDefault()
        return locale to NumberFormat.getIntegerInstance(locale)
    }
}

@Composable
private fun UsageSummary(window: UsageWindow, range: Int) {
    val usage = window.usage
    val activeDays = remember(window.days) { window.days.count { it.reported + it.unreported > 0 } }
    val compactTotal = remember(usage.tokens.total) { compact(usage.tokens.total) }
    val exactTotal = remember(usage.tokens.total) { "${usageExact(usage.tokens.total)} tokens" }
    SuixingCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("近 ${range} 天已报告用量", style = SettingsStyle.metadata, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text("$activeDays 天有活动", style = SettingsStyle.metadata)
        }
        Text(compactTotal, style = MaterialTheme.typography.headlineLarge)
        Text(exactTotal, style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(UsageSummarySpacerModifier)
        val values = remember(usage) { listOf(compact(usage.tokens.prompt), compact(usage.tokens.completion), compact(usage.requests)) }
        StatCards(USAGE_SUMMARY_TITLES, values)
        if (usage.unreported > 0) Text("其中 ${usageExact(usage.unreported)} 次响应未报告用量，以上 tokens 仅为已报告部分。",
            style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = UsageBreakdownCompactModifier)
        UsageBreakdown(usage.tokens, usage.reported, usage.unreported, compact = true)
    }
}

@Composable
internal fun UsageBreakdown(tokens: TokenTally, reported: Long, unreported: Long, compact: Boolean = false) {
    val values = remember(tokens, reported, unreported) {
        listOf(tokens.prompt, tokens.completion, tokens.cached, tokens.reasoning, reported, unreported).map { usageExact(it) }
    }
    Column(if (compact) UsageBreakdownCompactModifier else UsageBreakdownFullModifier,
        verticalArrangement = UsageBreakdownSpacing) {
        USAGE_BREAKDOWN_LABELS.forEachIndexed { index, label ->
            Row(UsageBreakdownFullModifier) {
                Text(label, modifier = Modifier.weight(1f), style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(values[index], style = SettingsStyle.description)
            }
        }
    }
}

internal fun usageExact(value: Long): String {
    val locale = java.util.Locale.getDefault()
    var cached = USAGE_INTEGER_FORMAT.get()
    if (cached == null || cached.first != locale) {
        cached = locale to NumberFormat.getIntegerInstance(locale)
        USAGE_INTEGER_FORMAT.set(cached)
    }
    return cached.second.format(value)
}
/** 数值字号的下限：再小就不如让用户去别处看完整数字，但三张卡的数值都必须单行放下。 */
private const val MIN_STAT_VALUE_SP = 13f

/** Three equal-width stat cards sharing the largest single-line font size that fits all three values. */
@Composable
private fun StatCards(titles: List<String>, values: List<String>) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val base = MaterialTheme.typography.titleLarge
    val defaultRowWidthPx = with(density) {
        (LocalConfiguration.current.screenWidthDp.dp - 32.dp).roundToPx().coerceAtLeast(0)
    }
    var measuredWidthPx by remember { mutableIntStateOf(defaultRowWidthPx) }
    val effectiveWidthPx = if (measuredWidthPx > 0) measuredWidthPx else defaultRowWidthPx
    val room = with(density) { ((effectiveWidthPx.toDp() - 16.dp) / 3 - 24.dp).toPx() }
    val fontSize = remember(room, values, base, measurer) {
        fun sizeAt(step: Int): TextUnit {
            var size = base.fontSize
            repeat(step) { size = (size.value - 0.5f).sp }
            return size
        }

        fun tooWide(size: TextUnit): Boolean =
            values.any { measurer.measure(it, style = base.copy(fontSize = size)).size.width > room }

        var floorStep = 0
        var cursor = base.fontSize
        while (cursor.value > MIN_STAT_VALUE_SP) {
            cursor = (cursor.value - 0.5f).sp
            floorStep++
        }
        if (floorStep == 0) return@remember base.fontSize

        val widths = values.map { measurer.measure(it, style = base).size.width }
        if (widths.all { it <= room }) return@remember base.fontSize

        val widest = widths.max().toFloat()
        val target = base.fontSize.value * (room / widest)
        var step = ((base.fontSize.value - target) / 0.5f).toInt().coerceIn(1, floorStep)

        if (tooWide(sizeAt(step))) {
            while (step < floorStep) {
                step++
                if (!tooWide(sizeAt(step))) break
            }
        } else {
            while (step > 1 && !tooWide(sizeAt(step - 1))) step--
        }
        sizeAt(step)
    }
    val resolvedValueStyle = remember(base, fontSize) { base.copy(fontSize = fontSize) }
    Row(
        modifier = UsageBreakdownFullModifier
            .onSizeChanged { if (measuredWidthPx != it.width) measuredWidthPx = it.width },
        horizontalArrangement = UsageStatRowSpacing,
    ) {
        titles.forEachIndexed { index, title ->
            StatCard(title, values[index], resolvedValueStyle, Modifier.weight(1f))
        }
    }
}

@Composable
private fun StatCard(
    title: String,
    value: String,
    valueStyle: TextStyle,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val border = remember(scheme.outlineVariant) { BorderStroke(1.dp, scheme.outlineVariant) }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = scheme.surfaceContainer,
        border = border,
    ) {
        Column(UsageStatCardPaddingModifier) {
            Text(
                text = title,
                style = SettingsStyle.badge,
                color = scheme.onSurfaceVariant,
                // 标签也必须单行：它一折行，这一张卡就比旁边两张高，三张卡又回到"不齐"。
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(UsageStatCardGapModifier)
            Text(
                text = value,
                style = valueStyle,
                // 数值永远单行：断行会把「256.5M」拆成「256.5」+「M」。字号已由 [StatCards]
                // 统一挑好，这里的 Ellipsis 只是极端字体缩放下的兜底，正常情况下用不到。
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** `1234567` → `1.2M`; `12345` → `12.3k`; small numbers stay as they are. */
internal fun compact(value: Long): String = when {
    value >= 1_000_000 -> formatFixed1(value / 1_000_000.0, java.util.Locale.US, "M")
    value >= 1_000 -> formatFixed1(value / 1_000.0, java.util.Locale.US, "k")
    else -> "$value"
}

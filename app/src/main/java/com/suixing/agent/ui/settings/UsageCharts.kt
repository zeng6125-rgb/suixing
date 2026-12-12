package com.suixing.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.data.DayUsage
import com.suixing.agent.data.ModelUsage
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.actionIconButtonColors
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingCard
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.roundToInt

internal fun usageHeatLevel(value: Long, peak: Long): Int =
    if (value <= 0 || peak <= 0) 0 else ceil(value.toDouble() / peak * 4).toInt().coerceIn(1, 4)

internal fun usageHeatWeeks(days: List<DayUsage>): List<List<DayUsage?>> {
    if (days.isEmpty()) return emptyList()
    val leading = LocalDate.parse(days.first().date).dayOfWeek.value - 1
    val cells = List<DayUsage?>(leading) { null } + days
    return (cells + List<DayUsage?>((7 - cells.size % 7) % 7) { null }).chunked(7)
}

@androidx.compose.runtime.Immutable
internal data class UsageHeatWeekColumn(
    val monthLabel: String,
    val days: List<DayUsage?>,
)

private fun parseIsoMonthDay(date: String): Int {
    if (date.length == 10 && date[4] == '-' && date[7] == '-') {
        val m1 = date[5] - '0'
        val m2 = date[6] - '0'
        val d1 = date[8] - '0'
        val d2 = date[9] - '0'
        if (m1 in 0..9 && m2 in 0..9 && d1 in 0..9 && d2 in 0..9) {
            return (m1 * 10 + m2) * 100 + (d1 * 10 + d2)
        }
    }
    val parsed = LocalDate.parse(date)
    return parsed.monthValue * 100 + parsed.dayOfMonth
}

internal fun usageHeatColumns(days: List<DayUsage>): List<UsageHeatWeekColumn> {
    val weeks = usageHeatWeeks(days)
    return weeks.mapIndexed { index, week ->
        val firstDate = week.firstNotNullOfOrNull { it }?.date
        val monthLabel = if (firstDate != null) {
            val md = parseIsoMonthDay(firstDate)
            val month = md / 100
            val dayOfMonth = md % 100
            if (index == 0 || dayOfMonth <= 7) month.toString() else ""
        } else {
            ""
        }
        UsageHeatWeekColumn(monthLabel = monthLabel, days = week)
    }
}

@androidx.compose.runtime.Immutable
private class PreparedHeatGrid(
    val columns: List<UsageHeatWeekColumn>,
    val levels: IntArray,
    val hollow: BooleanArray,
    val dates: Array<String?>,
    val cellIndexByDate: Map<String, Int>,
)

@androidx.compose.runtime.Immutable
internal class PreparedDailyBars(
    val totalRatios: FloatArray,
    val promptRatios: FloatArray,
)

internal fun prepareDailyBars(days: List<DayUsage>, peak: Long): PreparedDailyBars {
    val count = days.size
    val totalRatios = FloatArray(count)
    val promptRatios = FloatArray(count)
    if (peak > 0L) {
        val peakDouble = peak.toDouble()
        for (i in 0 until count) {
            val total = days[i].tokens.total
            if (total > 0L) {
                totalRatios[i] = (total.toDouble() / peakDouble).toFloat()
                promptRatios[i] = (days[i].tokens.prompt.toDouble() / total.toDouble()).toFloat()
            }
        }
    }
    return PreparedDailyBars(totalRatios, promptRatios)
}

private val HeatLegendShape = RoundedCornerShape(2.dp)
private val HeatBarShape = RoundedCornerShape(3.dp)
private val HeatWeekLabels = listOf("一", "", "三", "", "五", "", "日")
private val HeatGap = 4.dp
private val HeatLabelWidth = 18.dp
private val HeatTopSpacerModifier = Modifier.height(12.dp)
private val HeatLegendRowModifier = Modifier.fillMaxWidth().padding(top = 8.dp)
private val HeatLegendDotBaseModifier = Modifier.padding(start = 4.dp).size(10.dp)
private val HeatLegendLabelModifier = Modifier.padding(start = 4.dp)
private val HeatDailyLegendRowModifier = Modifier.padding(top = 10.dp)
private val HeatDailyLegendSpacing = Arrangement.spacedBy(14.dp)
private val HeatDailyCanvasBaseModifier = Modifier.fillMaxWidth().height(148.dp).padding(top = 12.dp)
private val HeatDailyAxisRowModifier = Modifier.fillMaxWidth().padding(top = 6.dp)
private val HeatDayDetailRowModifier = Modifier.fillMaxWidth().padding(top = 8.dp)
private val HeatLegendSpacing = Arrangement.spacedBy(5.dp)
private val HeatLegendDotSizeModifier = Modifier.size(8.dp)
private val UsageModelCardPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
private val UsageModelGapModifier = Modifier.width(10.dp)
private val UsageModelTrackBaseModifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(5.dp)
private val UsageModelMetaModifier = Modifier.padding(top = 6.dp)

@Composable
internal fun UsageHeatmap(days: List<DayUsage>) {
    val scheme = MaterialTheme.colorScheme
    val grid = remember(days) {
        val columns = usageHeatColumns(days)
        var peak = 0L
        for (day in days) {
            if (day.tokens.total > peak) peak = day.tokens.total
        }
        val cellCount = columns.size * 7
        val levels = IntArray(cellCount)
        val hollow = BooleanArray(cellCount)
        val dates = arrayOfNulls<String>(cellCount)
        val cellIndexByDate = HashMap<String, Int>(days.size * 2)
        columns.forEachIndexed { col, week ->
            val base = col * 7
            for (row in 0 until 7) {
                val day = week.days[row]
                if (day != null) {
                    val idx = base + row
                    levels[idx] = usageHeatLevel(day.tokens.total, peak)
                    hollow[idx] = day.unreported > 0 && day.reported == 0L
                    dates[idx] = day.date
                    cellIndexByDate[day.date] = idx
                }
            }
        }
        PreparedHeatGrid(columns, levels, hollow, dates, cellIndexByDate)
    }
    val firstDateKey = days.firstOrNull()?.date
    var selected by rememberSaveable(firstDateKey) { mutableStateOf(days.lastOrNull()?.date.orEmpty()) }
    val dayIndexByDate = remember(days) {
        HashMap<String, Int>(days.size * 2).apply {
            days.forEachIndexed { i, day -> put(day.date, i) }
        }
    }
    val selectedIndex = dayIndexByDate[selected] ?: days.lastIndex
    val selectedCellIndexState = rememberUpdatedState(grid.cellIndexByDate[selected] ?: -1)
    val current = days.getOrNull(selectedIndex)
    val density = LocalDensity.current
    val lineHeight = MaterialTheme.typography.labelSmall.lineHeight
    val headerHeight = with(density) { lineHeight.toDp() }.coerceAtLeast(16.dp)
    val palette = remember(scheme.surfaceContainerHighest, scheme.primary) {
        listOf(
            scheme.surfaceContainerHighest,
            scheme.primary.copy(alpha = .22f),
            scheme.primary.copy(alpha = .45f),
            scheme.primary.copy(alpha = .7f),
            scheme.primary,
        )
    }
    val textMeasurer = rememberTextMeasurer(cacheSize = 16)
    val badgeStyle = SettingsStyle.badge
    val badgeColor = scheme.onSurfaceVariant
    val labelTextStyle = remember(badgeStyle, badgeColor) { badgeStyle.copy(color = badgeColor) }
    val weekLabelLayouts = remember(textMeasurer, labelTextStyle) {
        Array(HeatWeekLabels.size) { row ->
            val label = HeatWeekLabels[row]
            if (label.isNotEmpty()) textMeasurer.measure(label, style = labelTextStyle) else null
        }
    }
    val monthLabelLayouts = remember(textMeasurer, labelTextStyle, grid) {
        Array(grid.columns.size) { col ->
            val monthLabel = grid.columns[col].monthLabel
            if (monthLabel.isNotEmpty()) {
                textMeasurer.measure(
                    text = monthLabel,
                    style = labelTextStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            } else {
                null
            }
        }
    }
    val thinStroke = remember(density) { with(density) { Stroke(width = 1.dp.toPx()) } }
    val selStroke = remember(density) { with(density) { Stroke(width = 2.dp.toPx()) } }
    val onSelectDate = remember(firstDateKey) { { date: String -> selected = date } }
    val colCount = grid.columns.size
    val gridDescription = current?.let {
        "活动热力图：${it.date}，已报告 ${usageExact(it.tokens.total)} tokens，${it.unreported} 次未报告用量"
    } ?: "活动热力图：暂无记录"
    SuixingCard {
        Text("活动热力图", style = SettingsStyle.cardTitle)
        Text("近 90 个自然日 · 按已报告 tokens 着色", style = SettingsStyle.description, color = scheme.onSurfaceVariant)
        Spacer(HeatTopSpacerModifier)
        Spacer(
            Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val gapPx = HeatGap.roundToPx()
                    val labelWidthPx = HeatLabelWidth.roundToPx()
                    val headerHeightPx = headerHeight.roundToPx()
                    val cellPx = if (colCount == 0) {
                        16.dp.roundToPx()
                    } else {
                        ((constraints.maxWidth - labelWidthPx - gapPx * colCount) / colCount).coerceAtLeast(0)
                    }
                    val totalHeightPx = headerHeightPx + gapPx + cellPx * 7 + gapPx * 6
                    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, totalHeightPx))
                    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                }
                .semantics { contentDescription = gridDescription }
                .pointerInput(grid, headerHeight) {
                    detectTapGestures { tap ->
                        if (colCount == 0) return@detectTapGestures
                        val gapInt = HeatGap.roundToPx()
                        val labelInt = HeatLabelWidth.roundToPx()
                        val headerInt = headerHeight.roundToPx()
                        val cellPx = ((size.width - labelInt - gapInt * colCount) / colCount).coerceAtLeast(0).toFloat()
                        if (cellPx <= 0f) return@detectTapGestures
                        val localX = tap.x - (labelInt + gapInt)
                        val localY = tap.y - (headerInt + gapInt)
                        if (localX < 0f || localY < 0f) return@detectTapGestures
                        val step = cellPx + gapInt
                        val col = (localX / step).toInt()
                        val row = (localY / step).toInt()
                        if (col !in 0 until colCount || row !in 0 until 7) return@detectTapGestures
                        if (localX - col * step > cellPx || localY - row * step > cellPx) return@detectTapGestures
                        grid.dates[col * 7 + row]?.let { tappedDate -> selected = tappedDate }
                    }
                }
                .drawWithCache {
                    val gapInt = HeatGap.roundToPx()
                    val gapPx = gapInt.toFloat()
                    val labelWidthInt = HeatLabelWidth.roundToPx()
                    val headerHeightInt = headerHeight.roundToPx()
                    val cellPx = if (colCount == 0) {
                        0f
                    } else {
                        ((size.width.roundToInt() - labelWidthInt - gapInt * colCount) / colCount).coerceAtLeast(0).toFloat()
                    }
                    val originX = labelWidthInt + gapPx
                    val originY = headerHeightInt + gapPx
                    val step = cellPx + gapPx
                    val cornerPx = 3.dp.toPx()
                    val strokeThinPx = thinStroke.width
                    val strokeSelectedPx = selStroke.width
                    val headerBottom = headerHeightInt.toFloat()
                    val fillSize = Size(cellPx, cellPx)
                    val fillCorner = CornerRadius(cornerPx, cornerPx)
                    val thinInset = strokeThinPx * 0.5f
                    val thinSize = Size((cellPx - strokeThinPx).coerceAtLeast(0f), (cellPx - strokeThinPx).coerceAtLeast(0f))
                    val thinCorner = CornerRadius((cornerPx - thinInset).coerceAtLeast(0f))
                    val selInset = strokeSelectedPx * 0.5f
                    val selSize = Size((cellPx - strokeSelectedPx).coerceAtLeast(0f), (cellPx - strokeSelectedPx).coerceAtLeast(0f))
                    val selCorner = CornerRadius((cornerPx - selInset).coerceAtLeast(0f))
                    val colXs = FloatArray(colCount) { col -> originX + col * step }
                    val rowYs = FloatArray(7) { row -> originY + row * step }
                    val weekOffsets = Array(weekLabelLayouts.size) { row ->
                        val measured = weekLabelLayouts[row]
                        if (measured != null) {
                            Offset(
                                x = (labelWidthInt - measured.size.width) * 0.5f,
                                y = rowYs[row] + (cellPx - measured.size.height) * 0.5f,
                            )
                        } else {
                            Offset.Zero
                        }
                    }
                    val selectedStrokeColor = scheme.onSurface
                    val hollowStrokeColor = scheme.primary
                    onDrawBehind {
                        for (row in weekLabelLayouts.indices) {
                            val measured = weekLabelLayouts[row] ?: continue
                            drawText(textLayoutResult = measured, topLeft = weekOffsets[row])
                        }
                        if (colCount > 0 && cellPx > 0f) {
                            for (col in monthLabelLayouts.indices) {
                                val measured = monthLabelLayouts[col] ?: continue
                                val x = colXs[col]
                                clipRect(left = x, top = 0f, right = x + cellPx, bottom = headerBottom) {
                                    drawText(textLayoutResult = measured, topLeft = Offset(x, 0f))
                                }
                            }
                        }
                        val selIdx = selectedCellIndexState.value
                        for (col in 0 until colCount) {
                            val x = colXs[col]
                            val base = col * 7
                            for (row in 0 until 7) {
                                val idx = base + row
                                if (grid.dates[idx] == null) continue
                                val y = rowYs[row]
                                drawRoundRect(
                                    color = palette[grid.levels[idx]],
                                    topLeft = Offset(x, y),
                                    size = fillSize,
                                    cornerRadius = fillCorner,
                                )
                                if (idx != selIdx && grid.hollow[idx]) {
                                    drawRoundRect(
                                        color = hollowStrokeColor,
                                        topLeft = Offset(x + thinInset, y + thinInset),
                                        size = thinSize,
                                        cornerRadius = thinCorner,
                                        style = thinStroke,
                                    )
                                }
                            }
                        }
                        if (selIdx in grid.dates.indices && grid.dates[selIdx] != null) {
                            val selCol = selIdx / 7
                            val selRow = selIdx % 7
                            drawRoundRect(
                                color = selectedStrokeColor,
                                topLeft = Offset(colXs[selCol] + selInset, rowYs[selRow] + selInset),
                                size = selSize,
                                cornerRadius = selCorner,
                                style = selStroke,
                            )
                        }
                    }
                },
        )
        Row(HeatLegendRowModifier, verticalAlignment = Alignment.CenterVertically) {
            Text("少", style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
            for (i in palette.indices) {
                Box(HeatLegendDotBaseModifier.background(palette[i], HeatLegendShape))
            }
            Text("多", modifier = HeatLegendLabelModifier, style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text("空心：仅未报告", style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
        }
        current?.let { day ->
            UsageDayDetail(day, selectedIndex, days, onSelect = onSelectDate)
        }
    }
}

@Composable
internal fun UsageDailyChart(days: List<DayUsage>, range: Int) {
    val scheme = MaterialTheme.colorScheme
    val peak = remember(days) { days.maxOfOrNull { it.tokens.total } ?: 0L }
    val bars = remember(days, peak) { prepareDailyBars(days, peak) }
    val firstDateKey = days.firstOrNull()?.date
    var selected by rememberSaveable(firstDateKey) { mutableStateOf(days.lastOrNull()?.date.orEmpty()) }
    val dayIndexByDate = remember(days) {
        HashMap<String, Int>(days.size * 2).apply {
            days.forEachIndexed { i, day -> put(day.date, i) }
        }
    }
    val selectedIndex = dayIndexByDate[selected] ?: days.lastIndex
    val selectedIndexState = rememberUpdatedState(selectedIndex)
    val current = days.getOrNull(selectedIndex)
    val gridLineColor = remember(scheme.outlineVariant) { scheme.outlineVariant.copy(alpha = .5f) }
    val selectedLineColor = remember(scheme.onSurface) { scheme.onSurface.copy(alpha = .35f) }
    val firstDateLabel = remember(days) { days.firstOrNull()?.date?.drop(5).orEmpty() }
    val lastDateLabel = remember(days) { days.lastOrNull()?.date?.drop(5).orEmpty() }
    val onSelectDate = remember(firstDateKey) { { date: String -> selected = date } }
    SuixingCard {
        Text("每日用量", style = SettingsStyle.cardTitle)
        Text("近 $range 天 · 峰值 ${usageExact(peak)} tokens", style = SettingsStyle.description, color = scheme.onSurfaceVariant)
        Row(HeatDailyLegendRowModifier, horizontalArrangement = HeatDailyLegendSpacing) {
            UsageLegend("输入", scheme.primary)
            UsageLegend("输出", scheme.tertiary)
        }
        Spacer(
            HeatDailyCanvasBaseModifier
                .semantics { contentDescription = "近 $range 天输入输出堆叠条形图；下方可逐日查看精确值" }
                .pointerInput(days) {
                    detectTapGestures { tap ->
                        if (days.isNotEmpty() && size.width > 0) {
                            selected = days[(tap.x / size.width * days.size).toInt().coerceIn(days.indices)].date
                        }
                    }
                }
                .drawWithCache {
                    val strokePx = 1.dp.toPx()
                    val count = bars.totalRatios.size
                    val chartHeight = size.height
                    val chartWidth = size.width
                    val slot = if (count > 0) chartWidth / count else 0f
                    val barWidth = (slot * .68f).coerceAtLeast(1f)
                    val barOffset = (slot - barWidth) / 2f
                    val barX = FloatArray(count) { i -> slot * i + barOffset }
                    val barTotalH = FloatArray(count) { i -> bars.totalRatios[i] * chartHeight }
                    val barPromptH = FloatArray(count) { i -> bars.promptRatios[i] * barTotalH[i] }
                    val inputColor = scheme.primary
                    val outputColor = scheme.tertiary
                    onDrawBehind {
                        for (step in 1..3) {
                            val y = chartHeight * step / 3f
                            drawLine(gridLineColor, Offset(0f, y), Offset(chartWidth, y), strokePx)
                        }
                        for (index in 0 until count) {
                            val height = barTotalH[index]
                            if (height > 0f) {
                                val x = barX[index]
                                val input = barPromptH[index]
                                drawRect(inputColor, Offset(x, chartHeight - input), Size(barWidth, input))
                                drawRect(outputColor, Offset(x, chartHeight - height), Size(barWidth, height - input))
                            }
                        }
                        val selIdx = selectedIndexState.value
                        if (selIdx in 0 until count) {
                            val centerX = slot * (selIdx + 0.5f)
                            drawLine(selectedLineColor, Offset(centerX, 0f), Offset(centerX, chartHeight), strokePx)
                        }
                    }
                },
        )
        Row(HeatDailyAxisRowModifier) {
            Text(firstDateLabel, style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(lastDateLabel, style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
        }
        current?.let { UsageDayDetail(it, selectedIndex, days, onSelect = onSelectDate) }
    }
}

@Composable
private fun UsageDayDetail(day: DayUsage, index: Int, days: List<DayUsage>, onSelect: (String) -> Unit) {
    val onPrev = remember(index, days, onSelect) { { if (index > 0) onSelect(days[index - 1].date) } }
    val onNext = remember(index, days, onSelect) { { if (index >= 0 && index < days.lastIndex) onSelect(days[index + 1].date) } }
    Row(HeatDayDetailRowModifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(day.date, style = SettingsStyle.metadata)
            Text("${usageExact(day.tokens.total)} tokens", style = SettingsStyle.body)
            Text("输入 ${usageExact(day.tokens.prompt)} · 输出 ${usageExact(day.tokens.completion)}",
                style = SettingsStyle.badge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("${day.reported + day.unreported} 次响应 · ${day.unreported} 次未报告用量",
                style = SettingsStyle.badge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SuixingIconButton(enabled = index > 0, onClick = onPrev, colors = actionIconButtonColors()) {
            Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_left), "前一天")
        }
        SuixingIconButton(enabled = index >= 0 && index < days.lastIndex, onClick = onNext, colors = actionIconButtonColors()) {
            Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_right), "后一天")
        }
    }
}

@Composable
private fun UsageLegend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = HeatLegendSpacing) {
        Box(HeatLegendDotSizeModifier.background(color, HeatLegendShape))
        Text(label, style = SettingsStyle.badge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun UsageModelBar(
    model: ModelUsage,
    total: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0]
    val fraction = if (total > 0) (model.tokens.total.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
    val compactLabel = remember(model.tokens.total) { compact(model.tokens.total) }
    val exactLabel = remember(model.tokens.total) { "${usageExact(model.tokens.total)} tokens" }
    val shareLabel = remember(total, fraction, locale) {
        if (total > 0) formatFixed1(fraction * 100.0, locale, "%") else "—"
    }
    SuixingCard(modifier = modifier, onClick = onClick, contentPadding = UsageModelCardPadding) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(model.model, modifier = Modifier.weight(1f), style = SettingsStyle.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(UsageModelGapModifier)
            Text(compactLabel, style = SettingsStyle.metadata)
        }
        Box(UsageModelTrackBaseModifier.background(scheme.surfaceContainerHighest, HeatBarShape)) {
            if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(scheme.primary, HeatBarShape))
        }
        Row(UsageModelMetaModifier) {
            Text(exactLabel, modifier = Modifier.weight(1f), style = SettingsStyle.badge,
                color = scheme.onSurfaceVariant)
            Text(shareLabel, style = SettingsStyle.badge, color = scheme.onSurfaceVariant)
        }
    }
}

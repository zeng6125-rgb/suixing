package com.suixing.agent.ui.settings

import android.view.Choreographer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.suixing.agent.core.Core
import com.suixing.agent.core.appendFixed2
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.core.formatFixed2
import com.suixing.agent.data.LiveMetrics
import com.suixing.agent.data.LiveSampler
import com.suixing.agent.data.PerfHealth
import com.suixing.agent.data.PerfRecord
import com.suixing.agent.data.PerfSummary
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * 设置 → 性能：三段。
 *
 * 1. **设备实时** —— CPU（本进程/整机）、GPU、帧率、内存、线程，进页面每秒采一次，离开就停。
 * 2. **会话健康** —— 最近若干轮的 p50/p90、抖动、缓存命中、无 usage 回报与慢轮计数。
 * 3. **每轮明细** —— 有界 200 条、落盘，跨重启可看（见 [com.suixing.agent.data.PerfMonitor]）。
 *
 * **只显示真的测到的数字**：GPU 利用率在 Android 上没有公开 API、部分机型的 sysfs 也不给读，
 * 所以它显示为「—」而不是 0 —— 0 会被读成"测得是零"，那是另一种撒谎。
 */

private val PerfListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val PerfListSpacing = Arrangement.spacedBy(10.dp)
private val PerfCardColumnModifier = Modifier.fillMaxWidth()
private val PerfCardSpacing = Arrangement.spacedBy(8.dp)
private val PerfMetricRowModifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
private val PerfMetricLabelEndPadding = Modifier.padding(end = 12.dp)
private val PerfRecordSpacerModifier = Modifier.height(6.dp)
private val PerfRecordMetricsSpacing = Arrangement.spacedBy(8.dp)
private val PerfPssLabel = "内存（PSS · ${LiveSampler.PSS_INTERVAL_SECONDS} 秒一采）"
private val PerfSlowRunsLabel = "慢轮（>${PerfHealth.SLOW_MS / 1000}s）"

@Composable
internal fun PerfScreen(onBack: () -> Unit) {
    // 进页面读一次，退出再进就是最新数据 —— 但**读盘与算分位数都不在主线程**：那是几十 KB 的
    // JSON 加一次排序，放在主线程会让刚进页面的那一帧掉帧，而这页恰恰是拿来量掉帧的。
    var snapshot by remember { mutableStateOf(PerfScreenSnapshot()) }
    LaunchedEffect(Unit) {
        snapshot = withContext(Dispatchers.IO) {
            val records = Core.perf.recent(limit = 20)
            PerfScreenSnapshot(records, PerfSummary.fromRecent(records), PerfHealth.of(records))
        }
    }
    val (records, summary, health) = snapshot
    val infoCardColor = if (LocalUseMiuix.current) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    SettingsListScaffold(
        title = "性能",
        onBack = onBack,
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(PerfListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = PerfListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "summary-header", contentType = "section-header") {
                SectionHeader("最近 ${summary.count} 轮", first = true)
            }
            item(key = "summary", contentType = "card") {
                PerfSummaryCard(summary)
            }
            item(key = "live-header", contentType = "section-header") {
                SectionHeader("设备实时")
            }
            item(key = "live", contentType = "card") {
                DeviceMetrics()
            }
            item(key = "health-header", contentType = "section-header") {
                SectionHeader("会话健康（最近 ${health.runs} 轮）")
            }
            item(key = "health", contentType = "card") {
                PerfHealthCard(health)
            }
            item(key = "records-header", contentType = "section-header") {
                SectionHeader(if (records.isEmpty()) "每轮明细" else "每轮明细（${records.size} 轮）")
            }
            if (records.isEmpty()) {
                item(key = "empty", contentType = "empty-state") {
                    SuixingCard(containerColor = infoCardColor) {
                        Text(
                            "还没有记录。跑一轮对话后再回来，这里会出现那一轮的实测数字。",
                            style = SettingsStyle.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                // Combine timestamp with list index so duplicate millisecond timestamps remain unique
                // while still giving LazyColumn stable keys for item recycling.
                itemsIndexed(
                    records,
                    key = { index, record -> "${record.at}#$index" },
                    contentType = { _, _ -> "perf-record" },
                ) { _, record ->
                    RecordRow(record)
                }
            }
        }
    }
}

@androidx.compose.runtime.Immutable
private data class PerfScreenSnapshot(
    val records: List<PerfRecord> = emptyList(),
    val summary: PerfSummary = PerfSummary(),
    val health: PerfHealth = PerfHealth(),
)

@Composable
private fun PerfSummaryCard(summary: PerfSummary) {
    val speedText = remember(summary.avgTokensPerSecond) {
        if (summary.avgTokensPerSecond <= 0.0) "—" else formatFixed1(summary.avgTokensPerSecond, java.util.Locale.getDefault(), " tok/s")
    }
    val cacheAvgText = remember(summary.avgCachePercent) { cacheText(summary.avgCachePercent) }
    SuixingCard {
        Column(
            modifier = PerfCardColumnModifier,
            verticalArrangement = PerfCardSpacing,
        ) {
            MetricRow("首字延迟（均值）", dashIfZero(summary.avgTtftMs))
            SuixingHorizontalDivider()
            MetricRow("整轮耗时（均值）", dashIfZero(summary.avgTotalMs))
            SuixingHorizontalDivider()
            MetricRow("缓存命中（均值）", cacheAvgText)
            SuixingHorizontalDivider()
            MetricRow("输出速度（均值）", speedText)
        }
    }
}

@Composable
private fun PerfHealthCard(health: PerfHealth) {
    val jitterText = remember(health.jitter) {
        if (health.jitter <= 0.0) "—" else formatFixed2(health.jitter, java.util.Locale.getDefault(), "×")
    }
    val cacheAvgText = remember(health.cachePercent) { cacheText(health.cachePercent) }
    val speedText = remember(health.tokensPerSecond) {
        if (health.tokensPerSecond <= 0.0) "—" else formatFixed1(health.tokensPerSecond, java.util.Locale.getDefault(), " tok/s")
    }
    SuixingCard {
        Column(
            modifier = PerfCardColumnModifier,
            verticalArrangement = PerfCardSpacing,
        ) {
            MetricRow("首字延迟 p50 / p90", pairText(health.ttftP50, health.ttftP90))
            SuixingHorizontalDivider()
            MetricRow("整轮耗时 p50 / p90", pairText(health.totalP50, health.totalP90))
            SuixingHorizontalDivider()
            MetricRow("抖动（p90/p50）", jitterText)
            SuixingHorizontalDivider()
            MetricRow("缓存命中（均值）", cacheAvgText)
            SuixingHorizontalDivider()
            MetricRow("输出速度（均值）", speedText)
            SuixingHorizontalDivider()
            MetricRow("无 usage 回报", "${health.noUsageRuns} 轮")
            SuixingHorizontalDivider()
            MetricRow(PerfSlowRunsLabel, "${health.slowRuns} 轮")
        }
    }
}

/** Sampling invalidates only this visible item; scrolling record rows does not sample the device. */
@Composable
private fun DeviceMetrics() {
    val sampler = remember { LiveSampler() }
    val owner = LocalLifecycleOwner.current
    var visible by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf<LiveMetrics?>(null) }
    LaunchedEffect(sampler, owner, visible) {
        if (!visible) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                live = withContext(Dispatchers.IO) { sampler.sample() }
                delay(1000)
            }
        }
    }
    val frame = rememberFrameStat(visible)
    // 委派属性（by remember）不能智能转换，先落到局部变量；顺带保证这一帧读的是同一份采样。
    val metrics = live
    val heap = metrics?.javaHeapMb
    val heapMax = metrics?.javaHeapMaxMb
    val visibilityModifier = remember {
        Modifier.onVisibilityChanged(minFractionVisible = 0f) { visible = it }
    }
    SuixingCard(modifier = visibilityModifier) {
        Column(
            modifier = PerfCardColumnModifier,
            verticalArrangement = PerfCardSpacing,
        ) {
            MetricRow("CPU（本进程）", percentText(metrics?.processCpuPercent))
            SuixingHorizontalDivider()
            MetricRow("CPU（整机）", percentText(metrics?.systemCpuPercent))
            SuixingHorizontalDivider()
            MetricRow("GPU", gpuText(metrics))
            SuixingHorizontalDivider()
            MetricRow("帧率", frame?.let { "${it.fps} fps · p90 ${it.p90Ms} ms" } ?: "采样中…")
            SuixingHorizontalDivider()
            // PSS 的间隔读常量（见 LiveSampler.PSS_INTERVAL_SECONDS）：标签写死"5 秒"，
            // 而间隔以后一改就变成一句假话。
            MetricRow(
                PerfPssLabel,
                metrics?.pssMb?.let { "$it MB" } ?: "—",
            )
            SuixingHorizontalDivider()
            MetricRow("Java 堆", if (heap != null && heapMax != null) "$heap / $heapMax MB" else "—")
            SuixingHorizontalDivider()
            MetricRow("线程", metrics?.threads?.toString() ?: "—")
        }
    }
}

/** 0 在这里的含义是「没有采集到」，不是「测得为零」。 */
private fun dashIfZero(value: Long): String = if (value <= 0) "—" else "$value ms"

/**
 * 缓存命中率：两位小数，与聊天页标题里的「缓存命中」同一口径。
 * 0 同样是「没采到」（端点没报 usage），画成「—」而不是 0.00%。
 */
private fun cacheText(percent: Double): String =
    if (percent <= 0.0) "—" else formatFixed2(percent, java.util.Locale.getDefault(), "%")

private fun percentText(value: Int?): String = if (value == null) "—" else "$value%"

private fun pairText(p50: Long, p90: Long): String =
    if (p50 <= 0 && p90 <= 0) "—" else "${dashIfZero(p50)} / ${dashIfZero(p90)}"

/**
 * GPU 这一行要把"没有这个数"和"这个数很小"分开：利用率读不到时只说频率，
 * 频率也读不到就说该机型不提供，绝不画 0%。
 */
private fun gpuText(live: LiveMetrics?): String {
    val busy = live?.gpuPercent
    val mhz = live?.gpuFreqMhz
    return when {
        busy != null && mhz != null -> "$busy% · $mhz MHz"
        busy != null -> "$busy%"
        mhz != null -> "$mhz MHz · 利用率不提供"
        else -> "— · 该机型不提供"
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    val baseBody = SettingsStyle.body
    val monoValueStyle = remember(baseBody) {
        baseBody.copy(fontFamily = FontFamily.Monospace, textAlign = TextAlign.End)
    }
    Row(
        modifier = PerfMetricRowModifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = baseBody,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).then(PerfMetricLabelEndPadding),
        )
        Text(
            text = value,
            style = monoValueStyle,
        )
    }
}

/** 帧间隔统计：fps 取最近 60 帧均值，p90 取最近秩。 */
/** One native callback per sampling burst, reused across frames; hidden items do not sample. */
@Composable
private fun rememberFrameStat(visible: Boolean): FrameStat? {
    var stat by remember { mutableStateOf<FrameStat?>(null) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, visible) {
        if (!visible) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val choreographer = Choreographer.getInstance()
            val samples = FrameSamples()
            while (true) {
                samples.reset()
                val measured = suspendCancellableCoroutine<FrameStat?> { continuation ->
                    var start = 0L
                    var last = 0L
                    val callback = object : Choreographer.FrameCallback {
                        override fun doFrame(now: Long) {
                            if (!continuation.isActive) return
                            if (start == 0L) start = now
                            if (last > 0L) samples.add(now - last)
                            last = now
                            if (now - start >= 1_000_000_000L) continuation.resume(samples.summary())
                            else choreographer.postFrameCallback(this)
                        }
                    }
                    continuation.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
                    choreographer.postFrameCallback(callback)
                }
                if (measured != null) stat = measured
                delay(1000)
            }
        }
    }
    return stat
}

@Composable
private fun RecordRow(record: PerfRecord) {
    val atText = remember(record.at) { clock(record.at) }
    val durationText = remember(record.totalMs) { if (record.totalMs > 0) "${record.totalMs} ms" else "—" }
    val tpsText = remember(record.tokensPerSecond) {
        if (record.tokensPerSecond > 0.0) formatFixed1(record.tokensPerSecond, java.util.Locale.getDefault(), " tok/s") else ""
    }
    val summaryText = remember(record) { buildRecordSummary(record) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val baseMeta = SettingsStyle.metadata
    val monoMetaStyle = remember(baseMeta) { baseMeta.copy(fontFamily = FontFamily.Monospace) }
    SuixingCard {
        Row(
            modifier = PerfCardColumnModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = atText,
                style = monoMetaStyle,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = PerfRecordMetricsSpacing,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = durationText,
                    style = monoMetaStyle,
                    color = muted,
                )
                if (tpsText.isNotEmpty()) {
                    Text(
                        text = tpsText,
                        style = monoMetaStyle,
                        color = muted,
                    )
                }
            }
        }
        Spacer(PerfRecordSpacerModifier)
        Text(
            text = summaryText,
            style = SettingsStyle.description,
            color = muted,
        )
    }
}

private fun buildRecordSummary(record: PerfRecord): String = buildString {
    append("prompt ")
    append(if (record.promptTokens > 0) record.promptTokens.toString() else "—")
    append(" · completion ")
    append(if (record.completionTokens > 0) record.completionTokens.toString() else "—")
    if (record.cachePercent > 0) {
        append(" · 缓存 ").appendFixed2(record.cachePercent, java.util.Locale.getDefault()).append('%')
    }
    if (record.toolRounds > 0) append(" · 工具 ${record.toolRounds} 轮")
}

// SimpleDateFormat 的构造很贵（解析 pattern），而这里是**列表每一行**都在调。
// 非线程安全 ⇒ ThreadLocal 各持一个；输出与「每次新建」逐字节相同。
private val CLOCK_FORMAT = object : ThreadLocal<java.text.SimpleDateFormat>() {
    override fun initialValue() =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
}
private val CLOCK_DATE = object : ThreadLocal<java.util.Date>() {
    override fun initialValue() = java.util.Date(0L)
}

private fun clock(at: Long): String {
    if (at <= 0) return "—"
    val date = CLOCK_DATE.get()!!
    date.time = at
    return CLOCK_FORMAT.get()!!.format(date)
}

/** 供页面之外（例如诊断日志）复用同一份摘要形状。 */
internal fun PerfSummary.isEmpty(): Boolean = count <= 0

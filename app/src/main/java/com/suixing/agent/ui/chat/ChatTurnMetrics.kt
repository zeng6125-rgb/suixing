package com.suixing.agent.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.suixing.agent.R
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.core.formatFixed2
import com.suixing.agent.data.Tps
import com.suixing.agent.ui.components.GlassPopupAnchorMode
import com.suixing.agent.ui.components.MenuCard
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.theme.LocalMiuixGlass
import java.util.Locale

private val TurnMetricsRowArrangement = Arrangement.spacedBy(4.dp)
private val TurnMetricsGlassAnchorMode = GlassPopupAnchorMode.TriggerLeft()

@Composable
internal fun TurnMetrics(
    elapsedMs: Long,
    firstTokenMs: Long,
    promptTokens: Int,
    completionTokens: Int,
    cachedTokens: Int,
    engineLabel: String = "",
    tps: Double = 0.0,
) {
    val total = promptTokens + completionTokens
    if (elapsedMs <= 0 && total <= 0) return
    var open by remember { mutableStateOf<MetricCard?>(null) }
    var popupMounted by remember { mutableStateOf(false) }
    val onDismiss = remember { { open = null } }
    if (open != null) {
        BackHandler(enabled = true, onBack = onDismiss)
    }
    var shown by remember { mutableStateOf(MetricCard.TIME) }
    val elapsed = remember(elapsedMs) {
        formatFixed1(elapsedMs / 1000.0, Locale.getDefault(), "秒")
    }
    val useGlass = LocalMiuixGlass.current
    val coords = if (useGlass) remember { arrayOfNulls<LayoutCoordinates>(3) } else null
    val activeAnchorProvider = remember(coords) {
        if (coords == null) null else {
            {
                when (shown) {
                    MetricCard.TIME -> coords[1]
                    MetricCard.USAGE -> coords[2]
                } ?: coords[0]
            }
        }
    }
    val rowModifier = remember(coords) {
        if (coords == null) Modifier else Modifier.onPlaced { coords[0] = it }
    }
    val timeModifier = remember(coords) {
        if (coords == null) Modifier else Modifier.onPlaced { coords[1] = it }
    }
    val usageModifier = remember(coords) {
        if (coords == null) Modifier else Modifier.onPlaced { coords[2] = it }
    }
    val onTimeClick = remember {
        {
            popupMounted = true
            shown = MetricCard.TIME
            open = MetricCard.TIME
        }
    }
    val onUsageClick = remember {
        {
            popupMounted = true
            shown = MetricCard.USAGE
            open = MetricCard.USAGE
        }
    }
    Box {
        Row(
            modifier = rowModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = TurnMetricsRowArrangement,
        ) {
            if (elapsedMs > 0) {
                MetricButton(
                    icon = suixingIcon(R.drawable.ic_clock),
                    text = elapsed,
                    label = "用时详情",
                    onClick = onTimeClick,
                    modifier = timeModifier,
                )
            }
            if (total > 0) {
                MetricButton(
                    icon = suixingIcon(R.drawable.ic_database),
                    text = remember(total) { "用量 ${shortTokens(total)} tok" },
                    label = "用量详情",
                    onClick = onUsageClick,
                    modifier = usageModifier,
                )
            }
        }
        // Mount MenuCard + PopupPositionProvider only once a metric chip is actually tapped
        // so scrolled historical AssistantRows pay zero popup/BackHandler/Configuration cost.
        if (popupMounted) Box(Modifier.align(Alignment.TopStart)) {
            val density = LocalDensity.current
            val topBarCardProvider = remember(density) {
                val gap = with(density) { 8.dp.roundToPx() }
                val edge = with(density) { 8.dp.roundToPx() }
                object : PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: IntRect,
                        windowSize: IntSize,
                        layoutDirection: LayoutDirection,
                        popupContentSize: IntSize,
                    ): IntOffset {
                        val x = anchorBounds.left.coerceIn(
                            edge,
                            (windowSize.width - edge - popupContentSize.width).coerceAtLeast(edge),
                        )
                        val y = anchorBounds.top - popupContentSize.height - gap
                        return IntOffset(x, y)
                    }
                }
            }

            val windowWidth = LocalConfiguration.current.screenWidthDp.dp
            val cardContentModifier = remember(windowWidth) {
                Modifier
                    .width(IntrinsicSize.Max)
                    .widthIn(
                        min = 208.dp,
                        max = popupCap(264.dp, windowWidth),
                    )
            }
            MenuCard(
                visible = open != null,
                onDismiss = onDismiss,
                alignment = Alignment.TopStart,
                popupPositionProvider = topBarCardProvider,
                offset = IntOffset.Zero,
                focusable = false,
                glassMinWidth = 244.dp,
                glassMaxWidth = popupCap(300.dp, windowWidth),
                glassPreferAbove = true,
                glassAnchorMode = TurnMetricsGlassAnchorMode,
                glassAnchorProvider = activeAnchorProvider,
                glassRemeasureKey = shown,
            ) {
                Column(cardContentModifier) {
                when (shown) {
                    MetricCard.TIME -> {
                        if (elapsedMs > 0) RingDetail("总用时", elapsed)
                        if (firstTokenMs > 0) {
                            RingDetail(
                                "首 token 平均（TTFT）",
                                remember(firstTokenMs) {
                                    formatFixed1(firstTokenMs / 1000.0, Locale.getDefault(), "秒")
                                },
                            )
                        }
                        if (tps > 0) {
                            // 官方口径由调用方从 Usage.perSecond（Σcompletion ÷ ΣdecodeMs）算好传进来 ——
                            // 不在这里现算，因为 elapsedMs 是整轮 run 墙钟、completionTokens 是单轮，
                            // 口径错配会把 200 算成 40。显示用官方取整（≥10 整数、<10 一位小数）。
                            val tpsLabel = remember(tps) { "${Tps.format(tps)} tok/s" }
                            RingDetail("输出速度（TPS）", tpsLabel)
                        }
                    }

                    MetricCard.USAGE -> {
                        // Which endpoint answered, and which of its models: the two things every
                        // figure below is read against, and the only line here that is not a
                        // number. Left out when the id matches no endpoint on this device.
                        if (engineLabel.isNotBlank()) RingDetail("提供方 / 模型", engineLabel)
                        if (total > 0) RingDetail("本轮用量", remember(total) { "${shortTokens(total)} tok" })
                        if (promptTokens > 0) {
                            RingDetail("输入", remember(promptTokens) { "${shortTokens(promptTokens)} tok" })
                            RingDetail("缓存读取", remember(cachedTokens) { "${shortTokens(cachedTokens)} tok" })
                            RingDetail(
                                "未缓存输入",
                                remember(promptTokens, cachedTokens) {
                                    "${shortTokens((promptTokens - cachedTokens).coerceAtLeast(0))} tok"
                                },
                            )
                            if (cachedTokens > 0) {
                                RingDetail(
                                    "缓存命中",
                                    remember(promptTokens, cachedTokens) {
                                        formatFixed2(
                                            cachedTokens * 100.0 / promptTokens,
                                            Locale.getDefault(),
                                            "%",
                                        )
                                    },
                                )
                            }
                        }
                        if (completionTokens > 0) {
                            RingDetail("输出", remember(completionTokens) { "${shortTokens(completionTokens)} tok" })
                        }
                    }
                }
                }
            }
        }
    }
}

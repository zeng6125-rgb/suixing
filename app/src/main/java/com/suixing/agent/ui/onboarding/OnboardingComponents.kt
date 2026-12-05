package com.suixing.agent.ui.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.agent.R
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.theme.LocalUseMiuix
import kotlinx.coroutines.delay

private val OnboardingStaggerSpring = spring<Float>(dampingRatio = 0.84f, stiffness = 420f)
private val HeaderPillIconModifier = Modifier.size(14.dp)
private val HeaderPillPaddingModifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
private val HeaderPillSpacing = Arrangement.spacedBy(5.dp)
private val HeaderTitleGapModifier = Modifier.height(10.dp)
private val HeaderSubtitleGapModifier = Modifier.height(6.dp)
private val NoticeRowPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
private val NoticeIconModifier = Modifier.padding(top = 1.dp).size(16.dp)
private val NoticeIconGapModifier = Modifier.width(8.dp)
private val BadgeRowPaddingModifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
private val BadgeRowSpacing = Arrangement.spacedBy(4.dp)
private val BadgeIconModifier = Modifier.size(12.dp)
private val SelectionCheckModifier = Modifier.size(18.dp)
private val SelectionCheckSpring = spring<Float>(dampingRatio = 0.78f, stiffness = 540f)

internal val OnboardingFillWidthModifier = Modifier.fillMaxWidth()
internal val OnboardingTopGapModifier = Modifier.height(8.dp)
internal val OnboardingHeaderGapModifier = Modifier.height(16.dp)
internal val OnboardingSectionGapModifier = Modifier.height(14.dp)
internal val OnboardingCardGapModifier = Modifier.height(12.dp)
internal val OnboardingSmallGapModifier = Modifier.height(10.dp)
internal val OnboardingTinyGapModifier = Modifier.height(6.dp)
internal val OnboardingTightLineGapModifier = Modifier.height(3.dp)
internal val OnboardingRowGap6Modifier = Modifier.width(6.dp)
internal val OnboardingRowGap8Modifier = Modifier.width(8.dp)
internal val OnboardingRowGap10Modifier = Modifier.width(10.dp)
internal val OnboardingRowGap12Modifier = Modifier.width(12.dp)
internal val OnboardingButtonIconModifier = Modifier.size(16.dp)

/** 引导页交错进场延迟：每段递增 45ms，最多封顶 220ms，避免末尾等待感。 */
internal fun onboardingStaggerDelayMs(index: Int): Long =
    (index.coerceAtLeast(0) * 45L).coerceAtMost(220L)

/**
 * 纯 GPU 物理弹簧交错入场：只在 `graphicsLayer` 读取动画进度，切页入场期间零布局重排。
 */
@Composable
internal fun Modifier.onboardingStaggeredEnter(index: Int): Modifier {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        val delayMs = onboardingStaggerDelayMs(index)
        if (delayMs > 0L) delay(delayMs)
        progress.animateTo(1f, OnboardingStaggerSpring)
    }
    return graphicsLayer {
        val p = progress.value
        alpha = p.coerceIn(0f, 1f)
        translationY = (1f - p) * 14.dp.toPx()
        val s = 0.975f + 0.025f * p
        scaleX = s
        scaleY = s
    }
}

/**
 * 统一的面板展开/收起容器：复用全站 [SuixingMotion.PanelEnter] 与 [SuixingMotion.PanelExit]。
 */
@Composable
internal fun OnboardingRevealPanel(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = SuixingMotion.PanelEnter,
        exit = SuixingMotion.PanelExit,
    ) {
        content()
    }
}

/**
 * 引导页共用的顶部标题区：主题色小标签 + 大标题 + 一句解释。
 *
 * 视觉节奏对齐全局 Settings / Tools：Material 3 保持 16dp、MIUIX 保持 12dp 页边距。
 */
@Composable
internal fun OnboardingPageHeader(
    icon: ImageVector,
    eyebrow: String,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val pillBg = remember(primary) { primary.copy(alpha = 0.12f) }
    val pillBorder = remember(primary) { BorderStroke(1.dp, primary.copy(alpha = 0.16f)) }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(pillBg)
                .border(pillBorder, CircleShape)
                .then(HeaderPillPaddingModifier),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = HeaderPillSpacing,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = primary,
                modifier = HeaderPillIconModifier,
            )
            Text(
                text = eyebrow,
                style = MaterialTheme.typography.labelMedium,
                color = primary,
            )
        }
        Spacer(HeaderTitleGapModifier)
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.3).sp,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(HeaderSubtitleGapModifier)
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 引导页内的分组标题，对齐全局 `SettingsStyle.sectionIndent` 与双主题色彩规范。
 */
@Composable
internal fun OnboardingSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    val color = if (LocalUseMiuix.current) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.primary
    }
    Text(
        text = text,
        style = SettingsStyle.sectionTitle,
        color = color,
        modifier = modifier.padding(start = SettingsStyle.sectionIndent, bottom = 8.dp),
    )
}

/**
 * 带语义图标与平滑过渡色板的提示条：用于连接测试结果、权限引导提示与配置说明。
 */
@Composable
internal fun OnboardingNoticeBanner(
    text: String,
    failed: Boolean = false,
    info: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val (targetBg, targetFg, targetBorder, iconRes) = when {
        failed -> Quadruple(
            scheme.error.copy(alpha = 0.12f),
            scheme.error,
            scheme.error.copy(alpha = 0.18f),
            R.drawable.ic_circle_alert,
        )
        info -> Quadruple(
            scheme.surfaceContainerHigh,
            scheme.onSurfaceVariant,
            scheme.outlineVariant,
            R.drawable.ic_info,
        )
        else -> Quadruple(
            scheme.primary.copy(alpha = 0.12f),
            scheme.primary,
            scheme.primary.copy(alpha = 0.18f),
            R.drawable.ic_circle_check,
        )
    }
    val bg = animateColorAsState(targetBg, SuixingMotion.ColorTween, label = "notice-bg")
    val fg by animateColorAsState(targetFg, SuixingMotion.ColorTween, label = "notice-fg")
    val borderColor = animateColorAsState(targetBorder, SuixingMotion.ColorTween, label = "notice-border")
    val shape = MaterialTheme.shapes.small

    Row(
        modifier = modifier
            .fillMaxWidth()
            .drawWithCache {
                val cornerPx = shape.topStart.toPx(size, this)
                val strokePx = 1.dp.toPx()
                val half = strokePx / 2f
                val radius = CornerRadius(cornerPx, cornerPx)
                val strokeRadius = CornerRadius(
                    (cornerPx - half).coerceAtLeast(0f),
                    (cornerPx - half).coerceAtLeast(0f),
                )
                val strokeSize = Size(
                    (size.width - strokePx).coerceAtLeast(0f),
                    (size.height - strokePx).coerceAtLeast(0f),
                )
                val strokeStyle = Stroke(width = strokePx)
                onDrawBehind {
                    drawRoundRect(color = bg.value, cornerRadius = radius)
                    drawRoundRect(
                        color = borderColor.value,
                        topLeft = Offset(half, half),
                        size = strokeSize,
                        cornerRadius = strokeRadius,
                        style = strokeStyle,
                    )
                }
            }
            .then(NoticeRowPaddingModifier),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = suixingIcon(iconRes),
            contentDescription = null,
            tint = fg,
            modifier = NoticeIconModifier,
        )
        Spacer(NoticeIconGapModifier)
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = fg,
            modifier = Modifier.weight(1f),
        )
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

/**
 * 紧凑信息徽章：支持可选前置微图标，用于欢迎页信任角标与预览状态标签。
 */
@Composable
internal fun OnboardingBadge(
    text: String,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(BadgeRowPaddingModifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = BadgeRowSpacing,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = BadgeIconModifier,
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 固定 18dp 选中指示器：仅在 `graphicsLayer` 读取弹簧进度完成缩放与淡入淡出，
 * 避免 `AnimatedContent` 子组合切换与尺寸抖动。
 */
@Composable
internal fun OnboardingSelectionCheck(
    selected: Boolean,
    selectedColor: Color,
    unselectedColor: Color,
    contentDescription: String? = null,
    modifier: Modifier = SelectionCheckModifier,
) {
    val checkProgress = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = SelectionCheckSpring,
        label = "selection-check",
    )
    val boxModifier = if (contentDescription != null) {
        modifier.semantics { this.contentDescription = contentDescription }
    } else {
        modifier
    }
    Box(
        modifier = boxModifier,
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = suixingIcon(R.drawable.ic_circle),
            contentDescription = null,
            tint = unselectedColor,
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    val p = checkProgress.value.coerceIn(0f, 1f)
                    alpha = 1f - p
                    val s = 1f - 0.14f * p
                    scaleX = s
                    scaleY = s
                },
        )
        Icon(
            imageVector = suixingIcon(R.drawable.ic_circle_check),
            contentDescription = null,
            tint = selectedColor,
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    val raw = checkProgress.value
                    alpha = raw.coerceIn(0f, 1f)
                    val s = (0.68f + 0.32f * raw).coerceAtLeast(0.5f)
                    scaleX = s
                    scaleY = s
                },
        )
    }
}

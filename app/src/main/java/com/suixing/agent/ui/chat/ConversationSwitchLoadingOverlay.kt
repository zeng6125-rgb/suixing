package com.suixing.agent.ui.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.LocalMiuixGlass
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
internal data class SwitchLoadingState(
    val token: Int,
    val title: String,
    val hasFrozenSource: Boolean,
)

private val FullFillModifier = Modifier.fillMaxSize()
private val TopChromeRowModifier = Modifier
    .fillMaxWidth()
    .statusBarsPadding()
    .padding(top = 4.dp)
    .height(56.dp)
    .padding(horizontal = 16.dp)
private val TopChromeArrangement = Arrangement.spacedBy(8.dp)
private val CapsuleShape = RoundedCornerShape(50)
private val ComposerSkeletonShape = RoundedCornerShape(26.dp)
private val TitlePlatformStyle = PlatformTextStyle(includeFontPadding = false)
private val ShimmerTweenSpec = infiniteRepeatable<Float>(
    animation = tween(durationMillis = 1150, easing = LinearEasing),
    repeatMode = RepeatMode.Restart,
)

/**
 * Pure draw-phase GPU shimmer skeleton mimicking a conversation transcript (staggered user pills
 * and assistant message lines). Reads [phaseState] only inside `onDrawBehind` so every 120fps
 * animation frame triggers zero recompositions and zero Brush allocations.
 */
@Composable
internal fun TranscriptShimmerSkeleton(
    modifier: Modifier = Modifier,
    topOffset: Dp = 84.dp,
    bottomOffset: Dp = 96.dp,
) {
    val dark = LocalDarkTheme.current
    val onSurface = MaterialTheme.colorScheme.onSurface
    val primary = MaterialTheme.colorScheme.primary
    val baseColor = remember(onSurface, dark) {
        onSurface.copy(alpha = if (dark) 0.085f else 0.065f)
    }
    val userBubbleColor = remember(primary, onSurface, dark) {
        if (dark) primary.copy(alpha = 0.16f) else primary.copy(alpha = 0.10f)
    }
    val highlightColor = remember(onSurface, dark) {
        if (dark) Color.White.copy(alpha = 0.085f) else Color.White.copy(alpha = 0.58f)
    }

    val transition = rememberInfiniteTransition(label = "transcript-shimmer")
    val phaseState = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = ShimmerTweenSpec,
        label = "transcript-shimmer-phase",
    )

    val drawModifier = remember(baseColor, userBubbleColor, highlightColor, phaseState, topOffset, bottomOffset) {
        Modifier.drawWithCache {
            val hPad = 18.dp.toPx()
            val usableWidth = (size.width - hPad * 2f).coerceAtLeast(120f)
            val topY = topOffset.toPx()
            val maxBottomY = (size.height - bottomOffset.toPx()).coerceAtLeast(topY + 120f)
            val lineH = 14.dp.toPx()
            val lineGap = 10.dp.toPx()
            val blockGap = 24.dp.toPx()
            val lineRadius = CornerRadius(7.dp.toPx(), 7.dp.toPx())
            val userPillRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx())

            val userPath = Path()
            val assistantPath = Path()
            val allPath = Path()
            var y = topY

            fun addUserBubble(widthFraction: Float, heightDp: Float) {
                val h = heightDp.dp.toPx()
                if (y + h > maxBottomY) return
                val w = (usableWidth * widthFraction).coerceAtLeast(96.dp.toPx())
                val left = size.width - hPad - w
                val rect = androidx.compose.ui.geometry.RoundRect(
                    left = left,
                    top = y,
                    right = left + w,
                    bottom = y + h,
                    cornerRadius = userPillRadius,
                )
                userPath.addRoundRect(rect)
                allPath.addRoundRect(rect)
                y += h + blockGap
            }

            fun addAssistantLines(fractions: FloatArray) {
                for (i in fractions.indices) {
                    if (y + lineH > maxBottomY) return
                    val w = usableWidth * fractions[i]
                    val rect = androidx.compose.ui.geometry.RoundRect(
                        left = hPad,
                        top = y,
                        right = hPad + w,
                        bottom = y + lineH,
                        cornerRadius = lineRadius,
                    )
                    assistantPath.addRoundRect(rect)
                    allPath.addRoundRect(rect)
                    y += lineH + if (i == fractions.lastIndex) blockGap else lineGap
                }
            }

            addUserBubble(widthFraction = 0.48f, heightDp = 38f)
            addAssistantLines(floatArrayOf(0.86f, 0.92f, 0.62f))
            addUserBubble(widthFraction = 0.62f, heightDp = 42f)
            addAssistantLines(floatArrayOf(0.90f, 0.78f, 0.84f, 0.44f))
            addUserBubble(widthFraction = 0.40f, heightDp = 38f)
            addAssistantLines(floatArrayOf(0.82f, 0.56f))

            val bandWidth = (size.width * 0.52f).coerceAtLeast(180f)
            val shimmerBrush = Brush.linearGradient(
                colors = listOf(Color.Transparent, highlightColor, Color.Transparent),
                start = Offset(0f, 0f),
                end = Offset(bandWidth, bandWidth * 0.35f),
            )

            onDrawBehind {
                drawPath(assistantPath, color = baseColor)
                drawPath(userPath, color = userBubbleColor)
                val travel = size.width + bandWidth * 2f
                val sweepX = -bandWidth + phaseState.value * travel
                clipPath(allPath) {
                    withTransform({ translate(left = sweepX) }) {
                        drawRect(
                            brush = shimmerBrush,
                            topLeft = Offset.Zero,
                            size = Size(bandWidth, size.height),
                        )
                    }
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(drawModifier)
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                contentDescription = "正在加载会话"
            },
    )
}

/**
 * Full-card switch overlay rendered inside the home card during cold (or over-budget) switches.
 * Reading [state] inside this leaf keeps [SuixingApp] free from recomposition, while [overlayAlpha]
 * and [sourceFadeAlpha] are read solely in draw/graphicsLayer phases for locked 120fps motion.
 */
@Composable
internal fun ConversationSwitchLoadingHost(
    state: State<SwitchLoadingState?>,
    overlayAlpha: () -> Float,
    sourceFadeAlpha: () -> Float,
    homeFreezeLayer: () -> GraphicsLayer,
) {
    val current = state.value ?: return
    val useMiuix = LocalUseMiuix.current
    val useGlass = LocalMiuixGlass.current
    val dark = LocalDarkTheme.current
    val pageBackground = MaterialTheme.colorScheme.background
    val canvasColor = if (useMiuix) pageBackground else MaterialTheme.colorScheme.surface
    val tint = MaterialTheme.colorScheme.primary
    val canvasBrush = remember(useMiuix, dark, canvasColor, tint) {
        if (!useMiuix && !dark) {
            Brush.verticalGradient(listOf(canvasColor, tint.copy(alpha = 0.06f)))
        } else {
            null
        }
    }
    val chromeColor = if (useMiuix && !useGlass) {
        MiuixTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val barControlHeight = if (useGlass) 44.dp else 40.dp
    val titleColor = MaterialTheme.colorScheme.onSurface
    val spinnerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.78f)
    val baseStyle = titleBarStyle()
    val titleStyle = remember(baseStyle) {
        baseStyle.copy(
            lineHeight = baseStyle.fontSize,
            platformStyle = TitlePlatformStyle,
        )
    }

    val containerModifier = remember(overlayAlpha) {
        FullFillModifier.graphicsLayer { alpha = overlayAlpha() }
    }
    val sourceLayerModifier = remember(sourceFadeAlpha, homeFreezeLayer, current.hasFrozenSource) {
        FullFillModifier
            .graphicsLayer {
                alpha = if (current.hasFrozenSource) sourceFadeAlpha() else 0f
            }
            .drawWithContent {
                if (current.hasFrozenSource && sourceFadeAlpha() > 0.001f) {
                    drawLayer(homeFreezeLayer())
                }
            }
    }

    Box(modifier = containerModifier) {
        // Opaque canvas matching ChatScreen so the crossfade exit has zero background seam.
        Box(
            modifier = FullFillModifier.then(
                if (canvasBrush != null) Modifier.background(canvasBrush) else Modifier.background(canvasColor),
            ),
        ) {
            TranscriptShimmerSkeleton(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
                topOffset = 78.dp,
                bottomOffset = 88.dp,
            )

            // Header chrome aligned with ChatTopBar: shows the target conversation title immediately.
            Row(
                modifier = TopChromeRowModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = TopChromeArrangement,
            ) {
                Box(
                    modifier = Modifier
                        .size(barControlHeight)
                        .clip(CircleShape)
                        .background(chromeColor.copy(alpha = if (dark) 0.75f else 0.90f)),
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(barControlHeight)
                        .clip(CapsuleShape)
                        .background(chromeColor.copy(alpha = if (dark) 0.88f else 0.96f))
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = current.title,
                        modifier = Modifier.weight(1f),
                        style = titleStyle,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SuixingCircularProgressIndicator(
                        size = 14.dp,
                        strokeWidth = 1.8.dp,
                        color = spinnerColor,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(82.dp)
                        .height(barControlHeight)
                        .clip(CapsuleShape)
                        .background(chromeColor.copy(alpha = if (dark) 0.75f else 0.90f)),
                )
            }

            // Quiet bottom composer silhouette aligned with ChatComposerPanel.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .height(54.dp)
                    .clip(ComposerSkeletonShape)
                    .background(chromeColor.copy(alpha = if (dark) 0.78f else 0.92f)),
            )
        }

        // Smoothly dissolves the old conversation snapshot into the shimmer skeleton during drawer close.
        if (current.hasFrozenSource) {
            Box(modifier = sourceLayerModifier)
        }
    }
}

package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator

private val FullFillModifier = Modifier.fillMaxSize()
private val LoadingColumnArrangement = Arrangement.spacedBy(10.dp)

/**
 * Minimal, theme-native centered loading indicator for conversation transcripts.
 * Leaves the real TopBar, page canvas, and Composer completely untouched.
 */
@Composable
internal fun ConversationLoadingIndicator(
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val spinnerColor = remember(primary) { primary.copy(alpha = 0.85f) }
    val labelColor = remember(onSurfaceVariant) { onSurfaceVariant.copy(alpha = 0.72f) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = LoadingColumnArrangement,
        ) {
            SuixingCircularProgressIndicator(
                size = 24.dp,
                strokeWidth = 2.4.dp,
                color = spinnerColor,
            )
            Text(
                text = "正在加载会话…",
                style = MaterialTheme.typography.bodySmall,
                color = labelColor,
            )
        }
    }
}

/**
 * Transparent centered loading micro-animation layered over the real home card during a parallel
 * cold switch. Reading [activeToken] inside this leaf keeps [SuixingApp] out of recomposition and
 * reads [alphaProvider] solely in graphicsLayer so the drawer glide stays locked at 120fps.
 */
@Composable
internal fun SwitchLoadingIndicatorHost(
    activeToken: State<Int?>,
    alphaProvider: () -> Float,
) {
    if (activeToken.value == null) return
    val animatedModifier = remember(alphaProvider) {
        FullFillModifier.graphicsLayer {
            val a = alphaProvider().coerceIn(0f, 1f)
            alpha = a
            val scale = 0.94f + 0.06f * a
            scaleX = scale
            scaleY = scale
        }
    }
    ConversationLoadingIndicator(modifier = animatedModifier)
}

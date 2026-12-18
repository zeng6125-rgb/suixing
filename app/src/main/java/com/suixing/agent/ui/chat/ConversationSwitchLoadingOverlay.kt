package com.suixing.agent.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator

private val FullFillModifier = Modifier.fillMaxSize()

/**
 * Minimal, theme-native centered loading micro-indicator for conversation transcripts.
 * Leaves the real TopBar, page canvas, and Composer completely untouched.
 */
@Composable
internal fun ConversationLoadingIndicator(
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val spinnerColor = remember(primary) { primary.copy(alpha = 0.85f) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                contentDescription = "正在加载会话"
            },
        contentAlignment = Alignment.Center,
    ) {
        SuixingCircularProgressIndicator(
            size = 24.dp,
            strokeWidth = 2.4.dp,
            color = spinnerColor,
        )
    }
}

/**
 * Transparent centered loading micro-animation layered over the real home card during a parallel
 * cold switch. Hard invariant: as soon as the live ChatScreen is unfrozen ([chatFrozen] == false)
 * and the target conversation has been presented ([presentedConversation] == targetId), this leaf
 * immediately unmounts so the spinner can never linger over visible messages.
 */
@Composable
internal fun SwitchLoadingIndicatorHost(
    target: State<Pair<Int, String>?>,
    chatFrozen: State<Boolean>,
    presentedConversation: State<String?>,
    alphaProvider: () -> Float,
) {
    val active = target.value ?: return
    val targetId = active.second
    if (!chatFrozen.value && targetId.isNotEmpty() && presentedConversation.value == targetId) return
    val animatedModifier = remember(alphaProvider) {
        FullFillModifier.graphicsLayer {
            val a = alphaProvider().coerceIn(0f, 1f)
            alpha = a
            val scale = 0.92f + 0.08f * a
            scaleX = scale
            scaleY = scale
        }
    }
    ConversationLoadingIndicator(modifier = animatedModifier)
}

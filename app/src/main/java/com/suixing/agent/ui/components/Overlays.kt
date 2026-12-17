package com.suixing.agent.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.Composable
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import com.suixing.agent.ui.PageMotion
import com.suixing.agent.ui.chat.REVEAL_EASING

private val OverlayHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val FullScreenOverlayEnter = slideInHorizontally(
    animationSpec = PageMotion.spec(entering = true),
) { fullWidth -> fullWidth }
private val FullScreenOverlayExit = slideOutHorizontally(
    animationSpec = PageMotion.spec(entering = false),
) { fullWidth -> fullWidth }
private val OnboardingOverlayEnter = fadeIn(tween(240, easing = REVEAL_EASING)) +
    scaleIn(initialScale = 0.96f, animationSpec = tween(320, easing = REVEAL_EASING)) +
    slideInVertically(tween(320, easing = REVEAL_EASING)) { (it * 0.04f).toInt() }
private val OnboardingOverlayExit = fadeOut(tween(260, easing = REVEAL_EASING)) +
    scaleOut(targetScale = 1.06f, animationSpec = tween(380, easing = REVEAL_EASING)) +
    slideOutVertically(tween(380, easing = REVEAL_EASING)) { -(it * 0.04f).toInt() }

/**
 * 主窗口里的全屏覆盖层：进出场与导航页使用同一套 [PageMotion]。
 *
 * 退场期间 [content] 仍然在组合里（AnimatedVisibility 的语义），所以宿主要把「最后一次的
 * 内容」留到退场结束（见各宿主的 lastId 写法），避免退出过程中变成空白页。
 */
@Composable
fun FullScreenOverlay(
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = OverlayHighFrameRateModifier,
        enter = FullScreenOverlayEnter,
        exit = FullScreenOverlayExit,
    ) {
        content()
    }
}

/**
 * 首次启动引导的专属覆盖层：
 * - 进入引导时轻盈浮现（微缩放大 + 淡入）；
 * - 跳过时放大消散；「开始使用」的虹膜已完成揭幕，直接移除覆盖层。
 */
@Composable
fun OnboardingOverlay(
    visible: Boolean,
    viaPortal: Boolean,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = OverlayHighFrameRateModifier,
        enter = OnboardingOverlayEnter,
        exit = if (viaPortal) ExitTransition.None else OnboardingOverlayExit,
    ) {
        content()
    }
}

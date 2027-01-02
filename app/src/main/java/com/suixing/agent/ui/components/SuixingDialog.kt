package com.suixing.agent.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/**
 * 对话框统一入口：**官方尺寸与遮罩 + 自己控制的进出场**。
 *
 * 关键在 [DialogProperties] 用**默认值**（`usePlatformDefaultWidth = true`）：窗口宽度、外边距、
 * 系统遮罩都还是官方的 —— 之前为了自绘遮罩把窗口改成铺满，结果卡片被内容撑到整屏宽，用户看到
 * 的就是「对话框贴着屏幕」。这里不再碰窗口，只在官方卡片内部做 alpha/scale 动画。
 *
 * 进场与小浮层共用轻抬升与缓收束，退场140ms；退场**先播完再 dismiss**，所以按钮走
 * [DialogScope.closeThen]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SuixingDialog(
    onDismissRequest: () -> Unit,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    confirmButton: @Composable (DialogScope) -> Unit = {},
    dismissButton: (@Composable (DialogScope) -> Unit)? = null,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixDialog(
            onDismissRequest = onDismissRequest,
            title = title,
            text = text,
            icon = icon,
            properties = properties,
            confirmButton = confirmButton,
            dismissButton = dismissButton,
        )
        return
    }
    val motion = remember { PopupMotionState() }
    val coroutines = rememberCoroutineScope()
    val latestDismiss by rememberUpdatedState(onDismissRequest)
    val scope = remember {
        DialogScope { after ->
            coroutines.launch {
                motion.hide(DIALOG_ANIM_MS)
                after()
            }
        }
    }

    val dismissRequest = remember(scope) { { scope.closeThen { latestDismiss() } } }

    LaunchedEffect(Unit) {
        // 等两帧：第 1 帧完成 Dialog 窗口创建，第 2 帧以不可见微透明度完成首帧子组合与 GPU 渲染上传，
        // 避免冷启动卡顿挤占进场曲线。
        try {
            withFrameNanos { }
            motion.prewarming = true
            withFrameNanos { }
        } finally {
            motion.prewarming = false
        }
        motion.show()
    }

    val surfaceModifier = remember(motion) { DialogHighFrameRateModifier.popupMotion(motion) }

    BasicAlertDialog(
        onDismissRequest = dismissRequest,
        properties = properties,
    ) {
        Surface(
            modifier = surfaceModifier,
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            MenuRippleHost {
            Column {
                icon?.let {
                    CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.iconContentColor) {
                        Box(
                            DialogBlockTop24Modifier,
                            contentAlignment = Alignment.Center,
                        ) { it() }
                    }
                }
                title?.let {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                        ProvideTextStyle(MaterialTheme.typography.titleMedium) {
                            Box(if (icon == null) DialogBlockTop24Modifier else DialogBlockTop16Modifier) { it() }
                        }
                    }
                }
                text?.let {
                    val bodyInk = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f)
                    CompositionLocalProvider(LocalContentColor provides bodyInk) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                            Box(Modifier.weight(1f, fill = false).then(
                                if (title == null) DialogBlockTop24Modifier else DialogBlockTop16Modifier,
                            )) { it() }
                        }
                    }
                }
                Row(
                    modifier = DialogActionsRowModifier,
                    horizontalArrangement = DialogActionsArrangement,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dismissButton != null) {
                        CompositionLocalProvider(LocalDialogSecondaryAction provides true) {
                            dismissButton.invoke(scope)
                        }
                    }
                    confirmButton(scope)
                }
            }
            }
        }
    }
}

/** 让按钮能「先播完退场再关」。 */
internal class DialogScope(
    private var onClose: ((() -> Unit) -> Unit)? = null,
) {
    fun closeThen(after: () -> Unit) {
        val close = onClose
        if (close != null) close(after) else after()
    }
}

private const val DIALOG_ANIM_MS = 140
private val DialogHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val DialogBlockTop24Modifier = Modifier.padding(start = PopupContentInset, end = PopupContentInset, top = 24.dp)
private val DialogBlockTop16Modifier = Modifier.padding(start = PopupContentInset, end = PopupContentInset, top = 16.dp)
private val DialogActionsRowModifier = Modifier
    .fillMaxWidth()
    .padding(start = PopupContentInset, end = 8.dp, top = 8.dp, bottom = 8.dp)
private val DialogActionsArrangement = Arrangement.spacedBy(8.dp, Alignment.End)

package com.suixing.agent.ui.chat

import android.content.ClipData
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Shared transcript-level copy handlers so individual rows do not each create a CoroutineScope. */
internal val LocalCopyToClipboard = staticCompositionLocalOf<((String) -> Unit)?> { null }
internal val LocalCopyAction = staticCompositionLocalOf<((String) -> Unit)?> { null }

/**
 * 「复制」按钮的统一入口：写剪贴板 + 一条 Toast。
 *
 * 用户：「点击复制 icon 的按钮，复制后，给用户来个 toast 提示」—— 复制是**没有视觉反馈**的动作，
 * 点完屏幕毫无变化，用户分不清是没点上还是复制了。Toast 是最轻的确认方式（不占布局、不需要状态）。
 *
 * 用 `applicationContext`：`MessageActions` 这类地方没有 Activity，长按后立刻切走也不该因为
 * Context 失效而吞掉提示。
 */
@Composable
internal fun rememberCopyToClipboard(): (String) -> Unit {
    LocalCopyToClipboard.current?.let { return it }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(clipboard, scope, context) {
        { text ->
            scope.launchPlainTextCopy(clipboard, text)
            Toast.makeText(context.applicationContext, "已复制", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
internal fun rememberCopyAction(): (String) -> Unit {
    LocalCopyAction.current?.let { return it }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { text -> scope.launchPlainTextCopy(clipboard, text) }
    }
}

internal fun CoroutineScope.launchPlainTextCopy(clipboard: Clipboard, text: String) {
    launch {
        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Suixing", text)))
    }
}

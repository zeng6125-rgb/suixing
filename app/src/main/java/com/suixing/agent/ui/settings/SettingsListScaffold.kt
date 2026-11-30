package com.suixing.agent.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.suixing.agent.ui.components.PageListBackdropScaffold
import com.suixing.agent.ui.components.PageTopBar
import top.yukonga.miuix.kmp.blur.Backdrop

/**
 * Shared scaffold for Settings pages (`SettingsScreen`, sub-pages, `UsageScreen`, `PerfScreen`,
 * `ConversationManagerPage`).
 *
 * Delegates to [PageListBackdropScaffold] so every MIUIX Glass page uses the same progressive
 * blur band and top-bar button backdrop behavior.
 */
@Composable
internal fun SettingsListScaffold(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (Modifier, PaddingValues, LazyListState) -> Unit,
) {
    PageListBackdropScaffold(
        title = title,
        onBack = onBack,
        actions = actions,
        snackbarHost = snackbarHost,
        bottomBar = bottomBar,
        content = content,
    )
}

@Composable
internal fun SettingsPageTopBar(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    backdrop: Backdrop? = null,
    isContentScrolled: Boolean = false,
    bottomContent: (@Composable () -> Unit)? = null,
) {
    PageTopBar(
        title = title,
        onBack = onBack,
        backdrop = backdrop,
        isContentScrolled = isContentScrolled,
        bottomContent = bottomContent,
        actions = actions,
    )
}

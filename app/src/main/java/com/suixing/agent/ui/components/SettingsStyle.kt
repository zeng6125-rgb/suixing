package com.suixing.agent.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Shared roles for settings and its destination pages; typography follows the app font scale. */
object SettingsStyle {
    val PageMargin = 16.dp
    val CardPadding = 16.dp
    val SectionGap = 12.dp
    val RowGap = 4.dp
    val RowPadding = 12.dp
    val ControlGap = 12.dp
    val FieldGap = 8.dp
    // Editing surfaces and action buttons share a minimum, while large text may grow.
    val ControlHeight = 48.dp
    // 分组标题上下的呼吸：8dp 贴得略紧（用户：「上下的间距再大一点点」）。
    // 各加 2dp（10/10）；行内与卡片内边距一概不动。
    val SectionTop = 10.dp
    val SectionBottom = 10.dp
    // 0dp：分组标题与卡片左缘对齐（用户：「恢复之前间距，对齐卡片左侧」）。
    val SectionIndent = 0.dp

    val rowTitle: TextStyle @Composable get() =
        if (LocalUseMiuix.current) MiuixTheme.textStyles.headline1 else MaterialTheme.typography.bodyLarge
    val description: TextStyle @Composable get() =
        if (LocalUseMiuix.current) MiuixTheme.textStyles.footnote1 else MaterialTheme.typography.bodySmall
    val metadata: TextStyle @Composable get() = MaterialTheme.typography.labelMedium
    val sectionTitle: TextStyle @Composable get() =
        if (LocalUseMiuix.current) MiuixTheme.textStyles.subtitle else MaterialTheme.typography.labelLarge
    val cardTitle: TextStyle @Composable get() =
        if (LocalUseMiuix.current) MiuixTheme.textStyles.title4 else MaterialTheme.typography.titleMedium
    val fieldText: TextStyle @Composable get() = MaterialTheme.typography.bodyMedium
    val body: TextStyle @Composable get() = MaterialTheme.typography.bodyMedium
    val badge: TextStyle @Composable get() = MaterialTheme.typography.labelSmall
    val controlLabel: TextStyle @Composable get() = MaterialTheme.typography.labelLarge
}

private val DefaultSectionTitlePadding = PaddingValues(
    start = SettingsStyle.SectionIndent,
    top = SettingsStyle.SectionTop,
    bottom = SettingsStyle.SectionBottom,
)

/** PageTopBar owns the top gap. Keep navigation-bar clearance inside the scroll content. */
@Composable
fun settingsPagePadding(top: Dp = 0.dp): PaddingValues {
    val bottom = navBarContentPadding().calculateBottomPadding()
    return remember(top, bottom) {
        PaddingValues(
            start = SettingsStyle.PageMargin,
            end = SettingsStyle.PageMargin,
            top = top,
            bottom = bottom,
        )
    }
}

@Composable
fun SettingSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = DefaultSectionTitlePadding,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixSmallSectionTitle(
            text = text,
            modifier = modifier,
            contentPadding = contentPadding,
        )
        return
    }
    Text(
        text = text,
        style = SettingsStyle.sectionTitle,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(contentPadding),
    )
}

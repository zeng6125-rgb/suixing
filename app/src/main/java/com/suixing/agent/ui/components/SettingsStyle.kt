package com.suixing.agent.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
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
    val MiuixPageMargin = 12.dp
    val CardPadding = 16.dp
    val SectionGap = 12.dp
    val RowGap = 4.dp
    val SubtitleGap = 2.dp
    val SubtitleSpacerModifier = Modifier.height(SubtitleGap)
    val RowPadding = 12.dp
    val MiuixRowPadding = 16.dp
    val ControlGap = 12.dp
    val FieldGap = 8.dp
    // Editing surfaces and action buttons share a minimum, while large text may grow.
    val ControlHeight = 48.dp
    // 分组标题上下的呼吸：8dp 贴得略紧（用户：「上下的间距再大一点点」）。
    // 各加 2dp（10/10）；行内与卡片内边距一概不动。
    val SectionTop = 10.dp
    val SectionBottom = 10.dp
    val MiuixSectionVertical = 8.dp
    // Material 保持 0dp（与卡片外左缘对齐）；MIUIX 对齐库原生 28dp（12dp 页边距 + 16dp 缩进 = 卡片文字左缘）。
    val SectionIndent = 0.dp
    val MiuixSectionIndent = 16.dp

    val pageMargin: Dp @Composable get() = if (LocalUseMiuix.current) MiuixPageMargin else PageMargin
    val sectionIndent: Dp @Composable get() = if (LocalUseMiuix.current) MiuixSectionIndent else SectionIndent
    val rowPadding: Dp @Composable get() = if (LocalUseMiuix.current) MiuixRowPadding else RowPadding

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
private val DefaultMiuixSectionTitlePadding = PaddingValues(
    horizontal = SettingsStyle.MiuixSectionIndent,
    vertical = SettingsStyle.MiuixSectionVertical,
)

/** PageTopBar owns the top gap. Keep navigation-bar clearance inside the scroll content. */
@Composable
fun settingsPagePadding(top: Dp = 0.dp): PaddingValues {
    val margin = SettingsStyle.pageMargin
    val bottom = navBarContentPadding().calculateBottomPadding()
    return remember(margin, top, bottom) {
        PaddingValues(
            start = margin,
            end = margin,
            top = top,
            bottom = bottom,
        )
    }
}

@Composable
fun SettingSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues? = null,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        MiuixSmallSectionTitle(
            text = text,
            modifier = modifier,
            contentPadding = contentPadding ?: DefaultMiuixSectionTitlePadding,
        )
        return
    }
    Text(
        text = text,
        style = SettingsStyle.sectionTitle,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(contentPadding ?: DefaultSectionTitlePadding),
    )
}

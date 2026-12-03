package com.suixing.agent.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.Tone
import com.suixing.agent.ui.theme.color
import top.yukonga.miuix.kmp.theme.MiuixTheme
private val DefaultCardPadding = PaddingValues(SettingsStyle.CardPadding)

/**
 * The one panel shape used everywhere. A hairline border instead of a drop
 * shadow keeps stacked surfaces legible in both schemes.
 */
@Composable
fun SuixingCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = if (LocalUseMiuix.current) MiuixTheme.colorScheme.surfaceContainer
    else MaterialTheme.colorScheme.surfaceContainer,
    contentPadding: PaddingValues = DefaultCardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalUseMiuix.current) {
        MiuixCardContainer(
            modifier = modifier,
            onClick = onClick,
            containerColor = containerColor,
            contentPadding = contentPadding,
            content = content,
        )
        return
    }
    val shape = MaterialTheme.shapes.large
    // 全站每张卡都走这里：BorderStroke 每次新建（值相等类型，可直接 remember）。
    // `MaterialTheme.colorScheme` 是 @Composable 读取，必须先取值再 remember。
    val outline = MaterialTheme.colorScheme.outlineVariant
    val border = remember(outline) { BorderStroke(1.dp, outline) }
    if (onClick == null) {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(Modifier.padding(contentPadding), content = content)
        }
    } else {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(Modifier.padding(contentPadding), content = content)
        }
    }
}

/** A card that announces its own topic: tinted icon, title, optional subtitle. */
@Composable
fun SectionCard(
    title: String,
    icon: ImageVector? = null,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = DefaultCardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    SuixingCard(modifier = modifier, contentPadding = contentPadding) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                SoftIcon(icon)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = SettingsStyle.cardTitle)
                if (subtitle != null) {
                    Spacer(SettingsStyle.SubtitleSpacerModifier)
                    Text(
                        text = subtitle,
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            trailing?.invoke()
        }
        Spacer(Modifier.height(16.dp))
        content()
    }
}

/** A rounded square holding an icon, tinted so cards get a colour anchor. */
@Composable
fun SoftIcon(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    tint: Color = MaterialTheme.colorScheme.primary,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(remember(size) { RoundedCornerShape(size / 3.2f) })
            .background(remember(tint) { tint.copy(alpha = 0.14f) }),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.52f))
    }
}

@Composable
fun StatusPill(
    text: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val dark = LocalDarkTheme.current
    val color = tone.color(dark)
    val pillBg = remember(color) { color.copy(alpha = 0.15f) }
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(pillBg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
        }
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = color,
        )
    }
}

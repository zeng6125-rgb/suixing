package com.suixing.agent.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonElevation
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.miuixScaledCorner
import top.yukonga.miuix.kmp.basic.Button as MiuixButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults as MiuixButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButtonDefaults as MiuixIconButtonDefaults
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun resolveThemedColor(override: Color?, fallback: Color): Color =
    (override ?: Color.Unspecified).takeOrElse { fallback }

internal fun resolveTextButtonContainerColor(
    override: Color?,
    disabledOverride: Color?,
    enabled: Boolean,
): Color = resolveThemedColor(if (enabled) override else disabledOverride, Color.Transparent)

internal fun resolveTextButtonContentColor(
    override: Color?,
    disabledOverride: Color?,
    enabled: Boolean,
    defaultInk: Color,
    disabledInk: Color,
): Color = resolveThemedColor(
    if (enabled) override else disabledOverride,
    if (enabled) defaultInk else disabledInk,
)

/** Marks secondary/dismiss dialog buttons so their default ink stays calm and muted vs confirm. */
internal val LocalDialogSecondaryAction = staticCompositionLocalOf { false }

private val MiuixTextButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)

@Composable
internal fun SuixingTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape? = null,
    colors: ButtonColors? = null,
    elevation: ButtonElevation? = null,
    border: BorderStroke? = null,
    contentPadding: PaddingValues? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val resolvedInteraction = interactionSource ?: remember { MutableInteractionSource() }
    val scaledModifier = if (interactionSource == null) {
        modifier.suixingPressScale(resolvedInteraction, enabled = enabled, pressedScale = 0.95f)
    } else {
        modifier
    }
    if (LocalUseMiuix.current) {
        val corner = miuixScaledCorner(MIUIX_UNIFIED_BUTTON_CORNER_DP.dp, LocalMiuixCornerScale.current)
        val scheme = MiuixTheme.colorScheme
        val container = resolveTextButtonContainerColor(
            override = colors?.containerColor,
            disabledOverride = colors?.disabledContainerColor,
            enabled = enabled,
        )
        val secondary = LocalDialogSecondaryAction.current
        val ink = resolveTextButtonContentColor(
            override = colors?.contentColor,
            disabledOverride = colors?.disabledContentColor,
            enabled = enabled,
            defaultInk = if (secondary) scheme.onBackground.copy(alpha = 0.72f) else scheme.primary,
            disabledInk = scheme.disabledOnSurface,
        )
        val compact = contentPadding != null
        if (shape == null && border == null) {
            MiuixButton(
                onClick = onClick,
                modifier = scaledModifier,
                enabled = enabled,
                cornerRadius = corner,
                minWidth = if (compact) 0.dp else 48.dp,
                minHeight = if (compact) 0.dp else MiuixButtonDefaults.MinHeight,
                insideMargin = contentPadding ?: MiuixTextButtonPadding,
                colors = MiuixButtonDefaults.buttonColors(
                    color = container,
                    disabledColor = container,
                    contentColor = ink,
                    disabledContentColor = ink,
                ),
                interactionSource = resolvedInteraction,
            ) {
                ProvideDualContentColor(ink) {
                    ProvideTextStyle(MiuixTheme.textStyles.button) { content() }
                }
            }
        } else {
            val buttonShape = shape ?: RoundedCornerShape(corner)
            Row(
                modifier = scaledModifier
                    .defaultMinSize(
                        minWidth = if (compact) 0.dp else 48.dp,
                        minHeight = if (compact) 0.dp else MiuixButtonDefaults.MinHeight,
                    )
                    .clip(buttonShape)
                    .background(container)
                    .let { if (border != null) it.border(border, buttonShape) else it }
                    .clickable(
                        enabled = enabled,
                        role = Role.Button,
                        interactionSource = resolvedInteraction,
                        indication = LocalIndication.current,
                        onClick = onClick,
                    )
                    .padding(contentPadding ?: MiuixTextButtonPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                ProvideDualContentColor(ink) {
                    ProvideTextStyle(MiuixTheme.textStyles.button) { content() }
                }
            }
        }
        return
    }
    val secondary = LocalDialogSecondaryAction.current
    val resolvedColors = colors ?: if (secondary) {
        ButtonDefaults.textButtonColors(
            contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
        )
    } else {
        ButtonDefaults.textButtonColors()
    }
    TextButton(
        onClick = onClick,
        modifier = scaledModifier,
        enabled = enabled,
        shape = shape ?: ButtonDefaults.textShape,
        colors = resolvedColors,
        elevation = elevation,
        border = border,
        contentPadding = contentPadding ?: ButtonDefaults.TextButtonContentPadding,
        interactionSource = resolvedInteraction,
        content = content,
    )
}

@Composable
internal fun SuixingIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: IconButtonColors? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) {
    val resolvedInteraction = interactionSource ?: remember { MutableInteractionSource() }
    val scaledModifier = if (interactionSource == null) {
        modifier.suixingPressScale(resolvedInteraction, enabled = enabled, pressedScale = 0.90f)
    } else {
        modifier
    }
    if (LocalUseMiuix.current) {
        val scheme = MiuixTheme.colorScheme
        val background = resolveThemedColor(
            if (enabled) colors?.containerColor else colors?.disabledContainerColor,
            Color.Transparent,
        )
        val ink = resolveThemedColor(
            if (enabled) colors?.contentColor else colors?.disabledContentColor,
            if (enabled) scheme.onSurfaceVariantActions else scheme.disabledOnSurface,
        )
        val corner = miuixScaledCorner(MiuixIconButtonDefaults.CornerRadius, LocalMiuixCornerScale.current)
        val isCircle = corner * 2 >= minOf(MiuixIconButtonDefaults.MinWidth, MiuixIconButtonDefaults.MinHeight)
        val surface = if (isCircle) {
            Modifier.clip(CircleShape).background(background)
        } else {
            Modifier.squircleSurface(background, corner)
        }
        Box(
            modifier = scaledModifier
                .defaultMinSize(
                    minWidth = MiuixIconButtonDefaults.MinWidth,
                    minHeight = MiuixIconButtonDefaults.MinHeight,
                )
                .then(surface)
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    interactionSource = resolvedInteraction,
                    indication = LocalIndication.current,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            ProvideDualContentColor(ink, content)
        }
        return
    }
    IconButton(
        onClick = onClick,
        modifier = scaledModifier,
        enabled = enabled,
        colors = colors ?: IconButtonDefaults.iconButtonColors(),
        interactionSource = resolvedInteraction,
        content = content,
    )
}

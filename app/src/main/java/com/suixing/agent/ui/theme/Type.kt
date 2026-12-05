package com.suixing.agent.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp

/** 小 / 标准 / 大 / 特大 → the multiplier applied to every length in the type ramp. */
internal val FONT_SCALES = listOf(0.88f, 1f, 1.12f, 1.26f)

/** 方正 / 标准 / 圆润 → the multiplier applied to the card-sized corners. */
internal val CORNER_SCALES = listOf(0.55f, 1f, 1.5f)

private val Sans = FontFamily.Default
private val ThemeScaleCacheLock = Any()
private val ShapesTierCache = arrayOfNulls<Shapes>(CORNER_SCALES.size)
private val TypographyTierCache = arrayOfNulls<Typography>(FONT_SCALES.size * 2)

/**
 * 圆角比 Material 默认略大（卡片 20dp），但没有大到「胶囊化」——
 * Aether 用的就是 Material 默认圆角，靠的是配色与留白而不是圆角堆出来的可爱感。
 *
 * `extraSmall` 不跟档位走：它是 chip 那一级的发丝圆角，放大会把控件撑成胶囊。
 */
fun suixingShapes(cornerScale: Int): Shapes {
    val tier = if (cornerScale in CORNER_SCALES.indices) cornerScale else 1
    ShapesTierCache[tier]?.let { return it }
    return synchronized(ThemeScaleCacheLock) {
        ShapesTierCache[tier] ?: run {
            val scale = CORNER_SCALES[tier]
            Shapes(
                extraSmall = RoundedCornerShape(8.dp),
                small = RoundedCornerShape(12.dp * scale),
                medium = RoundedCornerShape(16.dp * scale),
                large = RoundedCornerShape(20.dp * scale),
                extraLarge = RoundedCornerShape(28.dp * scale),
            ).also { ShapesTierCache[tier] = it }
        }
    }
}

/** The 标准 shape set; [SuixingTheme] builds its own from the 圆角 setting. */
val SuixingShapes = suixingShapes(1)

/**
 * 行高按 Aether 的取值放大（正文 15/24、17/28），标题给负字距。
 * Material 默认行高在手机上偏挤，中文尤其容易糊成一团。
 */
private val BaseTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.9).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 29.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 31.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 18.sp,
        lineHeight = 25.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 28.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 24.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.4.sp,
    ),
)

/**
 * The whole ramp for one 字号 tier. Scaling runs over every role, not just the body
 * styles: leaving the headings alone would flatten the hierarchy at 特大.
 */
fun suixingTypography(fontScale: Int, serif: Boolean = false): Typography {
    val tier = if (fontScale in FONT_SCALES.indices) fontScale else 1
    val cacheIdx = (tier shl 1) or if (serif) 1 else 0
    TypographyTierCache[cacheIdx]?.let { return it }
    return synchronized(ThemeScaleCacheLock) {
        TypographyTierCache[cacheIdx] ?: run {
            val scale = FONT_SCALES[tier]
            fun TextStyle.prose(): TextStyle {
                val sized = if (scale == 1f) this else scaled(scale)
                return if (serif) sized.copy(fontFamily = FontFamily.Serif) else sized
            }
            Typography(
                displayLarge = BaseTypography.displayLarge.prose(),
                displayMedium = BaseTypography.displayMedium.prose(),
                displaySmall = BaseTypography.displaySmall.prose(),
                headlineLarge = BaseTypography.headlineLarge.prose(),
                headlineMedium = BaseTypography.headlineMedium.prose(),
                headlineSmall = BaseTypography.headlineSmall.prose(),
                titleLarge = BaseTypography.titleLarge.prose(),
                titleMedium = BaseTypography.titleMedium.prose(),
                titleSmall = BaseTypography.titleSmall.prose(),
                bodyLarge = BaseTypography.bodyLarge.prose(),
                bodyMedium = BaseTypography.bodyMedium.prose(),
                bodySmall = BaseTypography.bodySmall.prose(),
                labelLarge = BaseTypography.labelLarge.prose(),
                labelMedium = BaseTypography.labelMedium.prose(),
                labelSmall = BaseTypography.labelSmall.prose(),
            ).also { TypographyTierCache[cacheIdx] = it }
        }
    }
}

/** The 标准 ramp, which is what the app shipped with. */
val SuixingTypography = suixingTypography(1)

/**
 * Every length in [this] times [scale]. A role the ramp leaves unset has no length
 * to scale, so it stays unset rather than snapping to some default size.
 */
private fun TextStyle.scaled(scale: Float): TextStyle = copy(
    fontSize = fontSize.scaled(scale),
    lineHeight = lineHeight.scaled(scale),
    letterSpacing = letterSpacing.scaled(scale),
)

private fun TextUnit.scaled(scale: Float): TextUnit =
    if (isUnspecified) this else (value * scale).sp

/** Used for tool arguments, file contents and anything the model produced verbatim. */
val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 19.sp,
)

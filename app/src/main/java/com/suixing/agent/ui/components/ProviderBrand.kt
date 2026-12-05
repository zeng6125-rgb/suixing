package com.suixing.agent.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suixing.agent.R
import com.suixing.agent.ui.theme.LocalDarkTheme

/**
 * 模型服务商的品牌视觉定义：官方 lobe-icons 矢量图标、浅/深色品牌主色与一句话场景标签。
 */
@Immutable
internal data class ProviderBrand(
    val id: String,
    @DrawableRes val iconRes: Int,
    val lightAccent: Color,
    val darkAccent: Color,
    val subtitleTag: String,
) {
    fun accent(dark: Boolean): Color = if (dark) darkAccent else lightAccent
}

private val BrandDeepSeek = ProviderBrand(
    id = "deepseek",
    iconRes = R.drawable.ic_brand_deepseek,
    lightAccent = Color(0xFF4D6BFE),
    darkAccent = Color(0xFF7B96FF),
    subtitleTag = "国内直连",
)

private val BrandZhipu = ProviderBrand(
    id = "zhipu",
    iconRes = R.drawable.ic_brand_zhipu,
    lightAccent = Color(0xFF3859FF),
    darkAccent = Color(0xFF7C93FF),
    subtitleTag = "国内直连",
)

private val BrandOpenAiCompatible = ProviderBrand(
    id = "openai-compatible",
    iconRes = R.drawable.ic_brand_openai,
    lightAccent = Color(0xFF10A37F),
    darkAccent = Color(0xFF4FD1AE),
    subtitleTag = "自由兼容",
)

private val BrandOllama = ProviderBrand(
    id = "ollama",
    iconRes = R.drawable.ic_brand_ollama,
    lightAccent = Color(0xFF18181B),
    darkAccent = Color(0xFFE4E4E7),
    subtitleTag = "本机隐私",
)

private val BrandMoonshot = ProviderBrand(
    id = "moonshot",
    iconRes = R.drawable.ic_brand_kimi,
    lightAccent = Color(0xFF1783FF),
    darkAccent = Color(0xFF60A5FA),
    subtitleTag = "长上下文",
)

private val BrandDashScope = ProviderBrand(
    id = "dashscope",
    iconRes = R.drawable.ic_brand_qwen,
    lightAccent = Color(0xFF4F46E5),
    darkAccent = Color(0xFF8B85FF),
    subtitleTag = "通义千问",
)

private val BrandSiliconFlow = ProviderBrand(
    id = "siliconflow",
    iconRes = R.drawable.ic_brand_siliconflow,
    lightAccent = Color(0xFF6E29F6),
    darkAccent = Color(0xFFA78BFA),
    subtitleTag = "模型聚合",
)

private val BrandAnthropic = ProviderBrand(
    id = "anthropic",
    iconRes = R.drawable.ic_brand_claude,
    lightAccent = Color(0xFFD97757),
    darkAccent = Color(0xFFE89275),
    subtitleTag = "Anthropic",
)

private val BrandsById: Map<String, ProviderBrand> = listOf(
    BrandDeepSeek,
    BrandZhipu,
    BrandOpenAiCompatible,
    BrandOllama,
    BrandMoonshot,
    BrandDashScope,
    BrandSiliconFlow,
    BrandAnthropic,
).associateBy { it.id }

/**
 * 根据预设 id、服务商名称（含中英文）或接口地址解析官方品牌视觉；
 * 对 OpenRouter 等未内置官方图标的服务商及未知自定义端点返回 `null`，以便上层保留首字母标识。
 */
internal fun resolveProviderBrandOrNull(
    nameOrId: String,
    baseUrl: String = "",
): ProviderBrand? {
    val normalizedName = nameOrId.trim().lowercase()
    if (normalizedName.isNotEmpty()) {
        BrandsById[normalizedName]?.let { return it }
    }
    val normalizedUrl = baseUrl.trim().lowercase()
    return when {
        normalizedName.contains("deepseek") || normalizedName.contains("深度求索") ||
            normalizedUrl.contains("deepseek") -> BrandDeepSeek
        normalizedName.contains("zhipu") || normalizedName.contains("智谱") ||
            normalizedName.contains("bigmodel") || normalizedUrl.contains("bigmodel") ||
            normalizedUrl.contains("zhipu") -> BrandZhipu
        normalizedName.contains("moonshot") || normalizedName.contains("kimi") ||
            normalizedName.contains("月之暗面") || normalizedUrl.contains("moonshot") ||
            normalizedUrl.contains("kimi") -> BrandMoonshot
        normalizedName.contains("dashscope") || normalizedName.contains("qwen") ||
            normalizedName.contains("通义") || normalizedName.contains("千问") ||
            normalizedUrl.contains("dashscope") || normalizedUrl.contains("aliyun") -> BrandDashScope
        normalizedName.contains("siliconflow") || normalizedName.contains("硅基") ||
            normalizedUrl.contains("siliconflow") -> BrandSiliconFlow
        normalizedName.contains("anthropic") || normalizedName.contains("claude") ||
            normalizedUrl.contains("anthropic") -> BrandAnthropic
        normalizedName.contains("ollama") || normalizedUrl.contains("11434") ||
            normalizedUrl.contains("ollama") -> BrandOllama
        normalizedName.contains("openai") || normalizedUrl.contains("openai.com") -> BrandOpenAiCompatible
        else -> null
    }
}

/**
 * 根据预设 id 或接口地址解析服务商品牌视觉；未知自填端点统一回落到「OpenAI 兼容」。
 */
internal fun resolveProviderBrand(
    presetId: String,
    baseUrl: String = "",
): ProviderBrand = resolveProviderBrandOrNull(presetId, baseUrl) ?: BrandOpenAiCompatible

/**
 * 返回自定义或未内置官方 logo 的服务商紧凑字母/汉字标识（纯函数，可用于单测）。
 */
internal fun providerMonogram(name: String): String {
    val trimmed = name.trim()
    return when (trimmed.lowercase()) {
        "openai", "openai-responses" -> "AI"
        "openrouter" -> "OR"
        "deepseek" -> "DS"
        "anthropic" -> "A"
        "" -> "+"
        else -> String(Character.toChars(trimmed.codePointAt(0))).uppercase()
    }
}

private val OpenRouterLightAccent = Color(0xFF6366F1)
private val OpenRouterDarkAccent = Color(0xFF818CF8)

private val CustomProviderLightAccents = arrayOf(
    Color(0xFF5B6AF0), // indigo-slate
    Color(0xFF0D9488), // teal
    Color(0xFFD95375), // rose
    Color(0xFFC27803), // amber-ochre
    Color(0xFF8B5CF6), // plum-violet
    Color(0xFF2563EB), // cerulean
)

private val CustomProviderDarkAccents = arrayOf(
    Color(0xFF8B98FF), // indigo-slate
    Color(0xFF4FD1C5), // teal
    Color(0xFFF48AA4), // rose
    Color(0xFFF0B45A), // amber-ochre
    Color(0xFFB394FF), // plum-violet
    Color(0xFF6FA3FF), // cerulean
)

private val ProviderMonogramBaseStyle = TextStyle(
    fontWeight = FontWeight.SemiBold,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

/**
 * 为未内置官方 logo 的服务商（如 OpenRouter 或自定义代理）提供与官方品牌徽章和谐一致的
 * 确定性强调色；空名称且空地址（「+」添加槽位）返回 `null` 以保持中性色。
 */
internal fun resolveCustomProviderAccent(
    name: String,
    baseUrl: String = "",
    dark: Boolean = false,
): Color? {
    val normalizedName = name.trim().lowercase()
    val normalizedUrl = baseUrl.trim().lowercase()
    if (normalizedName.isEmpty() && normalizedUrl.isEmpty()) return null
    if (normalizedName.contains("openrouter") || normalizedUrl.contains("openrouter")) {
        return if (dark) OpenRouterDarkAccent else OpenRouterLightAccent
    }
    val key = normalizedName.ifEmpty { normalizedUrl }
    var hash = 0
    for (i in 0 until key.length) {
        hash = hash * 31 + key[i].code
    }
    val index = (hash and 0x7FFFFFFF) % CustomProviderLightAccents.size
    return if (dark) CustomProviderDarkAccents[index] else CustomProviderLightAccents[index]
}

/**
 * 带品牌色柔和底板与轻描边的超椭圆图标徽章，选中时以弹性弹簧微幅弹出；
 * 颜色状态仅在 draw 相位读取，动画帧零重组。
 */
@Composable
internal fun ProviderBrandBadge(
    brand: ProviderBrand,
    selected: Boolean = false,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
) {
    val dark = LocalDarkTheme.current
    val accent = brand.accent(dark)
    val bgColor = animateColorAsState(
        targetValue = accent.copy(alpha = if (selected) 0.20f else 0.12f),
        animationSpec = SuixingMotion.ColorTween,
        label = "brand-badge-bg",
    )
    val borderColor = animateColorAsState(
        targetValue = accent.copy(alpha = if (selected) 0.45f else 0.18f),
        animationSpec = SuixingMotion.ColorTween,
        label = "brand-badge-border",
    )
    val popScale = animateFloatAsState(
        targetValue = if (selected) 1.06f else 1f,
        animationSpec = SuixingMotion.ToggleSpring,
        label = "brand-badge-pop",
    )

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val s = popScale.value
                scaleX = s
                scaleY = s
            }
            .drawWithCache {
                val strokePx = 1.dp.toPx()
                val half = strokePx / 2f
                val cornerPx = size.toPx() * 0.30f
                val radius = CornerRadius(cornerPx, cornerPx)
                val strokeRadius = CornerRadius(
                    (cornerPx - half).coerceAtLeast(0f),
                    (cornerPx - half).coerceAtLeast(0f),
                )
                val strokeSize = Size(
                    (this.size.width - strokePx).coerceAtLeast(0f),
                    (this.size.height - strokePx).coerceAtLeast(0f),
                )
                val strokeStyle = Stroke(width = strokePx)
                onDrawBehind {
                    drawRoundRect(color = bgColor.value, cornerRadius = radius)
                    drawRoundRect(
                        color = borderColor.value,
                        topLeft = Offset(half, half),
                        size = strokeSize,
                        cornerRadius = strokeRadius,
                        style = strokeStyle,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = suixingIconPainter(brand.iconRes),
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(size * 0.58f),
        )
    }
}

/**
 * 统一的供应商身份徽章：识别为内置厂商时渲染官方矢量 logo，未内置或自定义端点则以同尺寸、
 * 同圆角比例与柔和品牌色底板的超椭圆首字母徽章对齐展示，确保 24dp/30dp 下与官方图标和谐共处。
 */
@Composable
internal fun ProviderIdentityBadge(
    name: String,
    baseUrl: String = "",
    size: Dp = 30.dp,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val brand = remember(name, baseUrl) { resolveProviderBrandOrNull(name, baseUrl) }
    if (brand != null) {
        ProviderBrandBadge(
            brand = brand,
            selected = selected,
            size = size,
            modifier = modifier,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    val dark = LocalDarkTheme.current
    val mark = remember(name) { providerMonogram(name) }
    val accent = remember(name, baseUrl, dark) { resolveCustomProviderAccent(name, baseUrl, dark) }
    val targetBg = accent?.copy(alpha = if (selected) 0.20f else 0.12f) ?: scheme.surfaceContainerHigh
    val targetBorder = accent?.copy(alpha = if (selected) 0.45f else 0.20f) ?: scheme.outlineVariant.copy(alpha = 0.55f)
    val inkColor = accent ?: scheme.onSurfaceVariant

    val bgColor = animateColorAsState(
        targetValue = targetBg,
        animationSpec = SuixingMotion.ColorTween,
        label = "identity-badge-bg",
    )
    val borderColor = animateColorAsState(
        targetValue = targetBorder,
        animationSpec = SuixingMotion.ColorTween,
        label = "identity-badge-border",
    )
    val popScale = animateFloatAsState(
        targetValue = if (selected) 1.06f else 1f,
        animationSpec = SuixingMotion.ToggleSpring,
        label = "identity-badge-pop",
    )
    val compact = size <= 26.dp
    val multiChar = mark.length > 1
    val fontSize = when {
        compact && multiChar -> 9.5.sp
        compact -> 11.sp
        multiChar -> 11.sp
        else -> 13.sp
    }

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val s = popScale.value
                scaleX = s
                scaleY = s
            }
            .drawWithCache {
                val strokePx = 1.dp.toPx()
                val half = strokePx / 2f
                val cornerPx = size.toPx() * 0.30f
                val radius = CornerRadius(cornerPx, cornerPx)
                val strokeRadius = CornerRadius(
                    (cornerPx - half).coerceAtLeast(0f),
                    (cornerPx - half).coerceAtLeast(0f),
                )
                val strokeSize = Size(
                    (this.size.width - strokePx).coerceAtLeast(0f),
                    (this.size.height - strokePx).coerceAtLeast(0f),
                )
                val strokeStyle = Stroke(width = strokePx)
                onDrawBehind {
                    drawRoundRect(color = bgColor.value, cornerRadius = radius)
                    drawRoundRect(
                        color = borderColor.value,
                        topLeft = Offset(half, half),
                        size = strokeSize,
                        cornerRadius = strokeRadius,
                        style = strokeStyle,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = mark,
            style = ProviderMonogramBaseStyle,
            fontSize = fontSize,
            lineHeight = if (compact) 11.sp else 14.sp,
            letterSpacing = if (multiChar) (-0.3).sp else 0.sp,
            color = inkColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}

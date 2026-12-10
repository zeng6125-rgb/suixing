package com.suixing.agent.ui.onboarding

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.LlmChoice
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.PROTOCOL_RESPONSES
import com.suixing.agent.data.withResolvedChoice
import com.suixing.agent.llm.ChatMessage
import com.suixing.agent.llm.describeError
import com.suixing.agent.ui.chat.REVEAL_EASING
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.MaskPasswordTransformation
import com.suixing.agent.ui.components.ProviderBrandBadge
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.resolveProviderBrand
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingIconPainter
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.settings.providerEndpointLabel
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.Tone
import com.suixing.agent.ui.theme.miuixScaledCorner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val ProtocolOptions = listOf("OpenAI 兼容", "Anthropic", "Responses")
private val ProtocolWires = listOf(PROTOCOL_OPENAI, PROTOCOL_ANTHROPIC, PROTOCOL_RESPONSES)
private val PresetNoteTransition = fadeIn(tween(180)).togetherWith(fadeOut(tween(110)))
private val ConnectPulseSpec = infiniteRepeatable<Float>(
    animation = tween(1100, easing = REVEAL_EASING),
    repeatMode = RepeatMode.Restart,
)
private val PresetBorderWidthTween = tween<Float>(160, easing = REVEAL_EASING)
private val PresetGlowAlphaTween = tween<Float>(200, easing = REVEAL_EASING)
private val ProviderEyeIconModifier = Modifier.size(18.dp)
private val ProviderGlobeIconModifier = Modifier.size(15.dp)

/**
 * 选中一家预设并生成新的引导草稿。
 *
 * **换了地址就把 Key 清空**：DeepSeek 的 Key 绝不能被顺手带到 Kimi 去。
 * 自填那条保留已有地址与协议；同一个端点保留用户自己改过的模型名。
 */
internal fun OnboardingDraft.applyPreset(preset: ProviderPreset): OnboardingDraft {
    val endpointChanged = preset.baseUrl.isNotBlank() && !sameEndpoint(preset.baseUrl, baseUrl)
    val firstRun = apiKey.isBlank() && !touched
    return copy(
        presetId = preset.id,
        presetName = preset.name,
        baseUrl = if (preset.baseUrl.isNotBlank()) preset.baseUrl else baseUrl,
        apiKey = if (endpointChanged) "" else apiKey,
        model = if (endpointChanged || firstRun) preset.model else model,
        protocol = if (preset.baseUrl.isBlank()) protocol else preset.protocol,
        touched = true,
    )
}

/**
 * 引导页第三页：挑一家模型服务，填上地址与 Key，并支持当场测试连通性。
 */
@Composable
fun ProviderPage(
    draft: OnboardingDraft,
    stored: AppSettings,
    scroll: ScrollState,
    onChange: (OnboardingDraft) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client = remember { Core.llm }
    var testing by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var revealKey by remember { mutableStateOf(false) }

    val selected = PROVIDER_PRESETS.firstOrNull { it.id == draft.presetId }
    val activeBrand = resolveProviderBrand(draft.presetId, draft.baseUrl)
    val presetRows = remember { PROVIDER_PRESETS.chunked(2) }

    val (statusLabel, statusTone) = when {
        outcome != null && !failed -> "已连通" to Tone.OK
        outcome != null && failed -> "连接异常" to Tone.WARN
        draft.baseUrl.isNotBlank() && draft.apiKey.isNotBlank() -> "已就绪" to Tone.OK
        else -> "待填 Key" to Tone.OFF
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
    ) {
        Spacer(OnboardingTopGapModifier)
        OnboardingPageHeader(
            icon = suixingIcon(R.drawable.ic_server),
            eyebrow = "模型服务",
            title = "挑一家模型服务",
            subtitle = "内置常见国内外厂商与本地引擎，填好 Key 即可聊，也可以先跳过稍后再配。",
            modifier = Modifier.onboardingStaggeredEnter(0),
        )
        Spacer(OnboardingHeaderGapModifier)

        Column(modifier = Modifier.onboardingStaggeredEnter(1)) {
            OnboardingSectionLabel("服务商目录")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                presetRows.forEach { pair ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        pair.forEach { preset ->
                            PresetTile(
                                preset = preset,
                                selected = preset.id == draft.presetId,
                                onClick = {
                                    onChange(draft.applyPreset(preset))
                                    outcome = null
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .heightIn(min = 110.dp),
                            )
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            OnboardingRevealPanel(visible = selected != null && selected.note.isNotBlank()) {
                Column {
                    Spacer(OnboardingSmallGapModifier)
                    AnimatedContent(
                        targetState = selected,
                        transitionSpec = { PresetNoteTransition },
                        label = "preset-note",
                    ) { currentPreset ->
                        if (currentPreset != null && currentPreset.note.isNotBlank()) {
                            OnboardingNoticeBanner(
                                text = "${currentPreset.name}：${currentPreset.note}",
                                info = true,
                            )
                        }
                    }
                }
            }
        }

        Spacer(OnboardingHeaderGapModifier)
        Column(modifier = Modifier.onboardingStaggeredEnter(2)) {
            OnboardingSectionLabel("接口与密钥")
            SuixingCard {
                Column(
                    modifier = OnboardingFillWidthModifier,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 活跃服务商身份栏：带柔和品牌洗色，并在测试连接时驱动脉冲握手波纹
                    val darkTheme = LocalDarkTheme.current
                    val identityAccent = activeBrand.accent(darkTheme)
                    val washColor = remember(identityAccent) { identityAccent.copy(alpha = 0.08f) }
                    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
                    val pulsePhase = if (shouldRunProviderConnectPulse(testing = testing, lifecycleState = lifecycleState)) {
                        rememberInfiniteTransition(label = "connect-pulse").animateFloat(
                            initialValue = 0f,
                            targetValue = 1f,
                            animationSpec = ConnectPulseSpec,
                            label = "connect-wave",
                        )
                    } else {
                        null
                    }
                    val pulsePhaseState = rememberUpdatedState(pulsePhase)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .drawWithCache {
                                val wash = Brush.radialGradient(
                                    colors = listOf(washColor, Color.Transparent),
                                    center = Offset(22.dp.toPx(), size.height / 2f),
                                    radius = size.width * 0.55f,
                                )
                                onDrawBehind { drawRect(brush = wash) }
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .drawWithCache {
                                    val c = Offset(size.width / 2f, size.height / 2f)
                                    val baseR = size.minDimension * 0.36f
                                    val travelR = size.minDimension * 0.30f
                                    val stroke = Stroke(width = 1.6.dp.toPx())
                                    onDrawBehind {
                                        val p = pulsePhaseState.value?.value ?: return@onDrawBehind
                                        drawCircle(
                                            color = identityAccent.copy(alpha = (1f - p) * 0.45f),
                                            radius = baseR + travelR * p,
                                            center = c,
                                            style = stroke,
                                        )
                                        val p2 = (p + 0.5f) % 1f
                                        drawCircle(
                                            color = identityAccent.copy(alpha = (1f - p2) * 0.32f),
                                            radius = baseR + travelR * p2,
                                            center = c,
                                            style = stroke,
                                        )
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            AnimatedContent(
                                targetState = activeBrand,
                                transitionSpec = { SuixingMotion.IconSwapTransition },
                                label = "active-provider-badge",
                            ) { brand ->
                                ProviderBrandBadge(
                                    brand = brand,
                                    selected = true,
                                    size = 40.dp,
                                )
                            }
                        }
                        Spacer(OnboardingRowGap10Modifier)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = selected?.name ?: if (draft.baseUrl.isNotBlank()) "自定义兼容服务" else "未选择服务商",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(SettingsStyle.SubtitleSpacerModifier)
                            Text(
                                text = if (draft.baseUrl.isNotBlank()) {
                                    providerEndpointLabel(draft.baseUrl)
                                } else {
                                    "填写接口地址与 API Key"
                                },
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(OnboardingRowGap8Modifier)
                        AnimatedContent(
                            targetState = statusLabel to statusTone,
                            transitionSpec = { SuixingMotion.IconSwapTransition },
                            label = "provider-status-pill",
                        ) { (label, tone) ->
                            StatusPill(text = label, tone = tone)
                        }
                    }

                    SuixingHorizontalDivider()

                    OutlinedTextField(
                        value = draft.baseUrl,
                        onValueChange = { value ->
                            val preset = PROVIDER_PRESETS.firstOrNull { it.id == draft.presetId }
                            val stillSame = preset != null && sameEndpoint(preset.baseUrl, value)
                            onChange(
                                draft.copy(
                                    baseUrl = value,
                                    touched = true,
                                    presetId = if (stillSame) draft.presetId else "",
                                    presetName = if (stillSame) draft.presetName else "",
                                ),
                            )
                        },
                        label = { Text("接口地址") },
                        placeholder = { Text("https://api.deepseek.com/v1") },
                        supportingText = {
                            Text(
                                if (draft.baseUrl.startsWith("http://")) {
                                    "http 开头会以明文传 Key，仅建议在你自己的局域网里使用"
                                } else {
                                    "填到 /v1 即可"
                                },
                            )
                        },
                        singleLine = true,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = draft.apiKey,
                        onValueChange = { onChange(draft.copy(apiKey = it, touched = true)) },
                        label = { Text("API Key") },
                        placeholder = { Text("输入 API Key，如 sk-...") },
                        supportingText = {
                            Text(
                                when {
                                    draft.apiKey.isNotBlank() -> "已经填好了。测试连接会真实发送一次测试请求。"
                                    draft.touched -> "还没填 Key —— 现在还不能聊天，之后在设置里补上也行"
                                    else -> selected?.keyHint
                                        ?: "厂商给你的密钥；不填也能往下走，只是还不能聊天"
                                },
                            )
                        },
                        singleLine = true,
                        shape = MaterialTheme.shapes.small,
                        visualTransformation = if (revealKey) {
                            VisualTransformation.None
                        } else {
                            MaskPasswordTransformation
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            SuixingIconButton(onClick = { revealKey = !revealKey }) {
                                Icon(
                                    painter = suixingIconPainter(
                                        if (revealKey) R.drawable.ic_eye_off else R.drawable.ic_eye,
                                    ),
                                    contentDescription = if (revealKey) "隐藏 Key" else "显示 Key",
                                    modifier = ProviderEyeIconModifier,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    SuixingHorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("协议", style = SettingsStyle.rowTitle)
                        SegmentedPill(
                            options = ProtocolOptions,
                            selectedIndex = ProtocolWires.indexOf(draft.protocol).coerceAtLeast(0),
                            onSelect = { idx ->
                                onChange(draft.copy(protocol = ProtocolWires[idx], touched = true))
                            },
                        )
                        Text(
                            text = "挑预设时已经替你选好协议；只有自填端点且不是 OpenAI 兼容时才需要修改。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    SuixingHorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "发一句「你好」验证连通性",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(OnboardingRowGap12Modifier)
                        SuixingOutlinedButton(
                            enabled = !testing && draft.baseUrl.isNotBlank() && draft.apiKey.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    testing = true
                                    outcome = null
                                    val probe = stored.mergeOnboarding(draft)
                                    val resolvedProbe = probe.withResolvedChoice(
                                        LlmChoice(probe.activeProvider()?.id, probe.baseUrl, probe.apiKey, probe.model, probe.protocol),
                                    )
                                    outcome = runCatching {
                                        client.complete(
                                            settings = resolvedProbe,
                                            messages = listOf(ChatMessage.user("你好，请只回复两个字：可用")),
                                            tools = emptyList(),
                                        )
                                    }.fold(
                                        onSuccess = { "连上了，模型回复：${it.text.trim().take(40)}" },
                                        onFailure = {
                                            if (it is CancellationException) throw it
                                            describeError(it)
                                        },
                                    )
                                    failed = !outcome.orEmpty().startsWith("连上了")
                                    testing = false
                                }
                            },
                        ) {
                            if (testing) {
                                SuixingCircularProgressIndicator(size = 14.dp, strokeWidth = 2.dp)
                            } else {
                                Icon(
                                    imageVector = suixingIcon(R.drawable.ic_globe),
                                    contentDescription = null,
                                    modifier = ProviderGlobeIconModifier,
                                )
                            }
                            Spacer(OnboardingRowGap6Modifier)
                            Text(if (testing) "测试中" else "测试连接")
                        }
                    }

                    OnboardingRevealPanel(visible = outcome != null) {
                        OnboardingNoticeBanner(
                            text = outcome.orEmpty(),
                            failed = failed,
                        )
                    }
                }
            }

            Spacer(OnboardingSmallGapModifier)
            Text(
                text = "测不通也没关系：地址、Key 或模型名稍后都能在设置页修改，不会阻挡继续使用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(OnboardingHeaderGapModifier)
    }
}

@Composable
private fun PresetTile(
    preset: ProviderPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = LocalDarkTheme.current
    val useMiuix = LocalUseMiuix.current
    val cornerScale = LocalMiuixCornerScale.current
    val shape = if (useMiuix) {
        val r = miuixScaledCorner(16.dp, cornerScale)
        remember(r) { RoundedCornerShape(r) }
    } else {
        MaterialTheme.shapes.large
    }

    val brand = remember(preset.id, preset.baseUrl) { resolveProviderBrand(preset.id, preset.baseUrl) }
    val brandAccent = brand.accent(dark)
    val interactionSource = remember { MutableInteractionSource() }

    val container = animateColorAsState(
        targetValue = if (selected) scheme.surfaceContainerHigh else scheme.surfaceContainer,
        animationSpec = SuixingMotion.ColorTween,
        label = "preset-bg",
    )
    val borderColor = animateColorAsState(
        targetValue = if (selected) brandAccent else scheme.outlineVariant,
        animationSpec = SuixingMotion.ColorTween,
        label = "preset-border",
    )
    val borderWidthDp = animateFloatAsState(
        targetValue = if (selected) 1.8f else 1f,
        animationSpec = PresetBorderWidthTween,
        label = "preset-width",
    )
    val glowAlpha = animateFloatAsState(
        targetValue = if (selected) 0.14f else 0.045f,
        animationSpec = PresetGlowAlphaTween,
        label = "preset-glow",
    )
    val tagBg = remember(brandAccent) { brandAccent.copy(alpha = 0.12f) }

    Surface(
        onClick = onClick,
        modifier = modifier
            .suixingPressScale(interactionSource, pressedScale = 0.965f)
            .semantics { this.selected = selected },
        shape = shape,
        color = Color.Transparent,
        contentColor = scheme.onSurface,
        interactionSource = interactionSource,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val cornerPx = shape.topStart.toPx(size, this)
                    val fillRadius = CornerRadius(cornerPx, cornerPx)
                    val glowBrush = Brush.radialGradient(
                        colors = listOf(brandAccent, Color.Transparent),
                        center = Offset(24.dp.toPx(), 24.dp.toPx()),
                        radius = size.maxDimension * 0.85f,
                    )
                    val strokeIdle = Stroke(width = 1.dp.toPx())
                    val strokeSelected = Stroke(width = 1.8.dp.toPx())
                    onDrawBehind {
                        drawRoundRect(color = container.value, cornerRadius = fillRadius)
                        drawRect(brush = glowBrush, alpha = glowAlpha.value)
                        val widthVal = borderWidthDp.value
                        val strokePx = widthVal.dp.toPx()
                        val half = strokePx * 0.5f
                        val r = (cornerPx - half).coerceAtLeast(0f)
                        val style = when (widthVal) {
                            1f -> strokeIdle
                            1.8f -> strokeSelected
                            else -> Stroke(width = strokePx)
                        }
                        drawRoundRect(
                            color = borderColor.value,
                            topLeft = Offset(half, half),
                            size = Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            ),
                            cornerRadius = CornerRadius(r, r),
                            style = style,
                        )
                    }
                }
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ProviderBrandBadge(
                    brand = brand,
                    selected = selected,
                    size = 36.dp,
                )
                OnboardingSelectionCheck(
                    selected = selected,
                    selectedColor = brandAccent,
                    unselectedColor = scheme.outline,
                    contentDescription = if (selected) "已选" else "未选",
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(tagBg)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = brand.subtitleTag,
                            style = MaterialTheme.typography.labelSmall,
                            color = brandAccent,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = preset.model.ifBlank { "手动填写" },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Provider test pulse animation only ticks while testing and the lifecycle is at least STARTED. */
internal fun shouldRunProviderConnectPulse(
    testing: Boolean,
    lifecycleState: Lifecycle.State,
): Boolean = testing && shouldAnimateOnboardingTransition(lifecycleState)

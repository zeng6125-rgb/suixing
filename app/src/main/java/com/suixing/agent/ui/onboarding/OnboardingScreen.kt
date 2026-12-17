package com.suixing.agent.ui.onboarding

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.SecretBox
import com.suixing.agent.ui.chat.REVEAL_EASING
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.ProviderBrandBadge
import com.suixing.agent.ui.components.REASONING_LEVELS
import com.suixing.agent.ui.components.resolveProviderBrand
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingButton
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingMark
import com.suixing.agent.ui.components.SuixingOrb
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.imePaddingBottom
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.components.suixingPressScale
import com.suixing.agent.ui.settings.withAddedModelLimits
import com.suixing.agent.ui.settings.withUpstreamDefaults
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.Tone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 引导页的六页，顺序即推进顺序。 */
enum class OnboardingStep(val label: String) {
    WELCOME("欢迎"),
    APPEARANCE("外观"),
    PROVIDER("服务"),
    MODEL("模型"),
    PERMISSION("权限"),
    READY("完成"),
}

private const val PAGE_MS = 320
private const val PAGE_EXIT_MS = 240
internal const val LAUNCH_CEREMONY_MS = 800
private const val IRIS_START = 0.54f

private const val LAUNCH_RAY_COUNT = 12
private const val GOLDEN_ANGLE_RAD = 2.39996323
private val LaunchRayCos = FloatArray(LAUNCH_RAY_COUNT) { i -> cos(i * GOLDEN_ANGLE_RAD).toFloat() }
private val LaunchRaySin = FloatArray(LAUNCH_RAY_COUNT) { i -> sin(i * GOLDEN_ANGLE_RAD).toFloat() }
private val MedallionSparkCos = FloatArray(4) { i -> cos((45.0 + i * 90.0) * (PI / 180.0)).toFloat() }
private val MedallionSparkSin = FloatArray(4) { i -> sin((45.0 + i * 90.0) * (PI / 180.0)).toFloat() }

private val PortalIrisEasing = CubicBezierEasing(0.32f, 0f, 0.36f, 1f)
private val OrbPopOvershootEasing = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
private const val WAVE_STROKE_BUCKETS = 32
private val OnboardingPageSlideSpec = spring<IntOffset>(
    dampingRatio = 0.92f,
    stiffness = 480f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val OnboardingPageForwardTransition =
    (slideInHorizontally(animationSpec = OnboardingPageSlideSpec) { full -> (full * 0.28f).toInt() } +
        fadeIn(tween(200, delayMillis = 30, easing = REVEAL_EASING)) +
        scaleIn(initialScale = 0.96f, animationSpec = tween(280, easing = REVEAL_EASING)))
        .togetherWith(
            slideOutHorizontally(animationSpec = OnboardingPageSlideSpec) { full -> -(full * 0.18f).toInt() } +
                fadeOut(tween(140, easing = REVEAL_EASING)) +
                scaleOut(targetScale = 0.975f, animationSpec = tween(220, easing = REVEAL_EASING)),
        )
private val OnboardingPageBackwardTransition =
    (slideInHorizontally(animationSpec = OnboardingPageSlideSpec) { full -> -(full * 0.28f).toInt() } +
        fadeIn(tween(200, delayMillis = 30, easing = REVEAL_EASING)) +
        scaleIn(initialScale = 0.96f, animationSpec = tween(280, easing = REVEAL_EASING)))
        .togetherWith(
            slideOutHorizontally(animationSpec = OnboardingPageSlideSpec) { full -> (full * 0.18f).toInt() } +
                fadeOut(tween(140, easing = REVEAL_EASING)) +
                scaleOut(targetScale = 0.975f, animationSpec = tween(220, easing = REVEAL_EASING)),
        )
private val OnboardingFooterBackEnter = fadeIn(tween(200)) + expandHorizontally(
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 560f),
)
private val OnboardingFooterBackExit = fadeOut(tween(130)) + shrinkHorizontally(
    animationSpec = tween(180, easing = REVEAL_EASING),
)
private val OnboardingFooterCtaTransition =
    (fadeIn(tween(180, easing = REVEAL_EASING)) + slideInVertically { it / 4 })
        .togetherWith(fadeOut(tween(110)) + slideOutVertically { -it / 4 })
private val OnboardingStepCounterForward =
    (fadeIn(tween(180, easing = REVEAL_EASING)) + slideInVertically { 10 })
        .togetherWith(fadeOut(tween(110)) + slideOutVertically { -10 })
private val OnboardingStepCounterBackward =
    (fadeIn(tween(180, easing = REVEAL_EASING)) + slideInVertically { -10 })
        .togetherWith(fadeOut(tween(110)) + slideOutVertically { 10 })
private val OnboardingHeaderSkipEnter = fadeIn(tween(180))
private val OnboardingHeaderSkipExit = fadeOut(tween(120))
private val OnboardingHeaderTopRowModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
private val OnboardingStepGapModifier = Modifier.height(2.dp)
private val OnboardingWelcomeFeatureListSpacing = Arrangement.spacedBy(14.dp)
private val OnboardingReadyCardListSpacing = Arrangement.spacedBy(10.dp)
private val OnboardingWelcomeBadgeSpacing = Arrangement.spacedBy(8.dp)
private val OnboardingWelcomeEndGapModifier = Modifier.height(20.dp)
private val OnboardingWelcomeHeroGapModifier = Modifier.height(22.dp)
private val OnboardingReadyLabelWidthModifier = Modifier.width(88.dp)
private val OnboardingReadyArrowModifier = Modifier.size(14.dp)
private val AmbientFocusSpec = tween<Float>(520, easing = REVEAL_EASING)
private val AmbientColorSpec = tween<Color>(420, easing = REVEAL_EASING)
private val WelcomeBreathSpec = infiniteRepeatable<Float>(
    animation = tween(durationMillis = 3600, easing = FastOutSlowInEasing),
    repeatMode = RepeatMode.Reverse,
)
private val WelcomeOrbitSpec = infiniteRepeatable<Float>(
    animation = tween(durationMillis = 18000, easing = LinearEasing),
    repeatMode = RepeatMode.Restart,
)
private val ReadyMedallionPopSpec = spring<Float>(dampingRatio = 0.62f, stiffness = 420f)
private val ReadyMedallionHaloSpec = tween<Float>(760, easing = REVEAL_EASING)

/**
 * 「开始使用」三拍式传送门入场仪式的逐帧参数，全部由单一进度 `0..1` 确定，纯计算可单测。
 */
@androidx.compose.runtime.Immutable
internal data class LaunchCeremonyFrame(
    val contentAlpha: Float,
    val orbAlpha: Float,
    val orbScale: Float,
    val captionAlpha: Float,
    val ring1Progress: Float,
    val ring2Progress: Float,
    val rayProgress: Float,
    val irisProgress: Float,
)

internal fun evaluateLaunchCeremony(raw: Float): LaunchCeremonyFrame {
    val t = raw.coerceIn(0f, 1f)

    val contentEase = REVEAL_EASING.transform((t / 0.28f).coerceIn(0f, 1f))
    val contentAlpha = 1f - contentEase

    val orbAppear = REVEAL_EASING.transform(((t - 0.06f) / 0.20f).coerceIn(0f, 1f))
    val orbVanish = FastOutSlowInEasing.transform(((t - 0.42f) / (IRIS_START - 0.42f)).coerceIn(0f, 1f))
    val orbAlpha = (orbAppear * (1f - orbVanish)).coerceIn(0f, 1f)
    val orbPop = OrbPopOvershootEasing.transform(((t - 0.06f) / 0.34f).coerceIn(0f, 1f))
    val orbScale = (0.42f + 0.58f * orbPop) + 0.18f * orbVanish

    val capIn = REVEAL_EASING.transform(((t - 0.16f) / 0.16f).coerceIn(0f, 1f))
    val capOut = FastOutSlowInEasing.transform(((t - 0.39f) / (IRIS_START - 0.39f)).coerceIn(0f, 1f))
    val captionAlpha = (capIn * (1f - capOut)).coerceIn(0f, 1f)

    val ring1 = ((t - 0.14f) / 0.30f).coerceIn(0f, 1f)
    val ring2 = ((t - 0.24f) / (IRIS_START - 0.24f)).coerceIn(0f, 1f)
    val rays = ((t - 0.14f) / (IRIS_START - 0.14f)).coerceIn(0f, 1f)
    val iris = PortalIrisEasing.transform(((t - IRIS_START) / (1f - IRIS_START)).coerceIn(0f, 1f))

    return LaunchCeremonyFrame(
        contentAlpha = contentAlpha,
        orbAlpha = orbAlpha,
        orbScale = orbScale,
        captionAlpha = captionAlpha,
        ring1Progress = ring1,
        ring2Progress = ring2,
        rayProgress = rays,
        irisProgress = iris,
    )
}

/** 将顶栏胶囊进度条上的点击位置映射到对应引导步骤下标。 */
internal fun onboardingStepIndexAt(
    tapX: Float,
    totalWidth: Float,
    totalSteps: Int,
    rtl: Boolean = false,
): Int {
    if (totalSteps <= 1 || totalWidth <= 0f || !totalWidth.isFinite() || !tapX.isFinite()) return 0
    val fraction = (tapX / totalWidth).coerceIn(0f, 0.9999f)
    val visualFraction = if (rtl) 1f - fraction else fraction
    return (visualFraction * totalSteps).toInt().coerceIn(0, totalSteps - 1)
}

/** Infinite decorative animations in onboarding only run while at least STARTED. */
internal fun shouldAnimateOnboardingTransition(lifecycleState: Lifecycle.State): Boolean =
    lifecycleState.isAtLeast(Lifecycle.State.STARTED)

/**
 * 引导页这一趟里用户填过的东西。
 *
 * 它是**引导页自己的草稿**，不是 [AppSettings]：AppSettings 有上百个字段，而引导页只碰
 * 接口、Key、模型、思考强度这四样。离开这一页时由 [mergeOnboarding] 一次性并回去。
 */
@androidx.compose.runtime.Immutable
data class OnboardingDraft(
    /** 选中的预设 id；空＝自定义（自己填的地址）。 */
    val presetId: String = "",
    /** 预设的名字（自定义时是用户自己起的名字或空）。 */
    val presetName: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val protocol: String = PROTOCOL_OPENAI,
    /** 思考强度（全局档位；空＝交给模型自己决定）。 */
    val reasoningEffort: String = "",
    /** 上游 /models 报出来的上下文窗口与最大输出（按模型名）。没报就不写。 */
    val modelContexts: Map<String, Int> = emptyMap(),
    val modelMaxTokens: Map<String, Int> = emptyMap(),
    /** 用户动过没有。没动过＝这一页看到的东西就是存着的那些，退出时一个字也不写。 */
    val touched: Boolean = false,
)

private data class OnboardingSeed(val settings: AppSettings, val apiKey: String)

private object OnboardingCache {
    var seed: OnboardingSeed? = null
}

/**
 * 首次启动引导：六页，从「这是什么」到「外观定制」再到「开始用」。
 *
 * 插在**导航宿主之外、盖在它上面**（见 SuixingApp 里的 [com.suixing.agent.ui.components.FullScreenOverlay]
 * 用法），所以它不占一条路由、也不进返回栈——它是盖在应用上面的一层，不是应用里的一页。
 *
 * 三条规矩：
 *  - **可跳过**：任何一页都能跳过。没配 Key 就不能聊天，这是正常状态，不是错误。
 *  - **不拦人**：Key 连不上只提示，不挡住「开始使用」。
 *  - **不覆盖**：用户什么都没改就退出 ⇒ 模型配置一个字也不写盘（[OnboardingDraft.touched]）。
 */
@Composable
fun OnboardingHost(
    onClose: () -> Unit,
    onLaunchStart: () -> Unit = {},
    onReadyForReveal: () -> Unit = {},
    portalReveal: MutableFloatState? = null,
) {
    var step by remember { mutableStateOf(OnboardingStep.WELCOME) }
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    var saved by remember { mutableStateOf(false) }
    var launching by remember { mutableStateOf(false) }
    val ceremonyFrame = remember { mutableStateOf(evaluateLaunchCeremony(0f)) }
    val pageAlpha = remember { mutableFloatStateOf(1f) }
    val irisReveal = portalReveal ?: remember { mutableFloatStateOf(0f) }

    LaunchedEffect(step) {
        focusManager.clearFocus(force = true)
        if (step == OnboardingStep.READY) onReadyForReveal()
    }

    val welcomeScroll = rememberScrollState()
    val appearanceScroll = rememberScrollState()
    val providerScroll = rememberScrollState()
    val modelScroll = rememberScrollState()
    val permissionScroll = rememberScrollState()
    val readyScroll = rememberScrollState()

    val liveSettings by Core.settings.flow.collectAsStateWithLifecycle(
        initialValue = remember { Core.settings.peekOrDefault() },
    )
    val updateAppearance: ((AppSettings) -> AppSettings) -> Unit = remember {
        { transform ->
            Core.appScope.launch {
                Core.settings.update { latest -> transform(latest) }
            }
        }
    }

    val cached = OnboardingCache.seed
    var stored by remember { mutableStateOf(cached?.settings) }
    var draft by remember { mutableStateOf(cached?.let { seedOf(it) }) }

    LaunchedEffect(Unit) {
        val seed = withContext(Dispatchers.IO) {
            val s = Core.settings.current()
            OnboardingSeed(s, SecretBox.decrypt(s.apiKey))
        }
        OnboardingCache.seed = seed
        stored = seed.settings
        val fresh = seedOf(seed)
        val mine = draft
        if (mine == null || !mine.touched) draft = fresh
    }

    val current = draft

    fun persistAndMarkSeen() {
        if (saved) return
        saved = true
        val snapshot = current
        Core.appScope.launch {
            Core.settings.update { latest ->
                val merged = if (snapshot != null && snapshot.touched) {
                    latest.mergeOnboarding(snapshot)
                } else {
                    latest
                }
                merged.copy(onboardingSeen = true)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (launching && !saved) persistAndMarkSeen()
            OnboardingCache.seed = null
        }
    }

    LaunchedEffect(launching) {
        if (!launching) return@LaunchedEffect
        animate(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = tween(durationMillis = LAUNCH_CEREMONY_MS, easing = LinearEasing),
        ) { progress, _ ->
            val frame = evaluateLaunchCeremony(progress)
            if (frame.irisProgress == 0f) {
                pageAlpha.floatValue = frame.contentAlpha
                ceremonyFrame.value = frame
            } else {
                irisReveal.floatValue = frame.irisProgress
            }
        }
        persistAndMarkSeen()
        onClose()
    }

    // 跳过保持干脆直达；「开始使用」触发三拍式传送门仪式后揭开真实主页。
    val skip: () -> Unit = {
        if (!launching) {
            persistAndMarkSeen()
            onClose()
        }
    }
    val finish: () -> Unit = {
        if (!launching) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onLaunchStart()
            launching = true
        }
    }

    BackHandler {
        if (launching) return@BackHandler
        if (step != OnboardingStep.WELCOME) step = step.previous() else skip()
    }

    val backgroundColor = MaterialTheme.colorScheme.background
    val scheme = MaterialTheme.colorScheme
    val bottomFadeBrush = remember(backgroundColor) {
        Brush.verticalGradient(listOf(Color.Transparent, backgroundColor))
    }

    Box(
        Modifier
            .fillMaxSize()
            .preferredFrameRate(FrameRateCategory.High)
            .drawWithCache {
                val outer = Stroke(width = 12.dp.toPx())
                val main = Stroke(width = 3.dp.toPx())
                val inner = Stroke(width = 1.5.dp.toPx())
                val inset = 2.dp.toPx()
                val maxRadius = hypot(size.width, size.height) / 2f + outer.width / 2f
                val cover = Stroke(width = maxRadius)
                onDrawWithContent {
                    val iris = irisReveal.floatValue
                    if (iris <= 0f) {
                        drawContent()
                        return@onDrawWithContent
                    }
                    if (iris >= 1f) return@onDrawWithContent

                    // 宽圆环的内缘是揭幕半径，外缘始终越过四角，无需反向裁剪整棵引导页。
                    val radius = maxRadius * iris
                    drawCircle(backgroundColor, radius = radius + cover.width / 2f, style = cover)
                    val fade = 1f - iris * 0.45f
                    drawCircle(scheme.primary, radius = radius, alpha = 0.34f * fade, style = outer)
                    drawCircle(scheme.primary, radius = radius, alpha = 0.92f * fade, style = main)
                    drawCircle(
                        color = scheme.tertiary,
                        radius = (radius - inset).coerceAtLeast(0f),
                        alpha = 0.55f * fade,
                        style = inner,
                    )
                }
            }
            .background(backgroundColor)
            // 吃掉落在空白处的点击，防止触及下层常驻的聊天页输入区或抽屉边缘手势。
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        OnboardingAmbientBackdrop(step = step, draft = current, pageAlpha = pageAlpha)

        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val a = pageAlpha.floatValue
                    alpha = a
                    scaleX = 0.93f + 0.07f * a
                    scaleY = scaleX
                    compositingStrategy = if (a in 0.001f..0.999f) {
                        CompositingStrategy.Offscreen
                    } else {
                        CompositingStrategy.Auto
                    }
                }
                .imePaddingBottom(LocalHeldImePx.current),
        ) {
            OnboardingHeader(
                step = step,
                onSelectStep = { step = it },
                onSkip = if (step == OnboardingStep.READY) null else skip,
            )
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                AnimatedContent(
                    targetState = step,
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                    transitionSpec = {
                        if (targetState.ordinal >= initialState.ordinal) {
                            OnboardingPageForwardTransition
                        } else {
                            OnboardingPageBackwardTransition
                        }
                    },
                    label = "onboarding-page",
                ) { target ->
                    val d = draft
                    val b = stored
                    when (target) {
                        OnboardingStep.WELCOME -> WelcomePage(scroll = welcomeScroll)
                        OnboardingStep.APPEARANCE -> OnboardingAppearancePage(
                            settings = liveSettings,
                            scroll = appearanceScroll,
                            onUpdate = updateAppearance,
                        )
                        OnboardingStep.PROVIDER -> if (d != null && b != null) {
                            ProviderPage(
                                draft = d,
                                stored = b,
                                scroll = providerScroll,
                                onChange = { draft = it },
                            )
                        } else {
                            PendingPage()
                        }
                        OnboardingStep.MODEL -> if (d != null && b != null) {
                            ModelPage(
                                draft = d,
                                stored = b,
                                scroll = modelScroll,
                                onChange = { draft = it },
                            )
                        } else {
                            PendingPage()
                        }
                        OnboardingStep.PERMISSION -> PermissionPage(scroll = permissionScroll)
                        OnboardingStep.READY -> if (d != null) {
                            ReadyPage(
                                draft = d,
                                settings = liveSettings,
                                scroll = readyScroll,
                                onJumpTo = { target ->
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    step = target
                                },
                            )
                        } else {
                            PendingPage()
                        }
                    }
                }
                // 底部 14dp 柔化渐变：让滚动内容贴近页脚时顺滑溶出，不生硬截断。
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(14.dp)
                        .background(bottomFadeBrush),
                )
            }
            OnboardingFooter(
                step = step,
                canGoBack = step != OnboardingStep.WELCOME,
                onBack = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    step = step.previous()
                },
                onNext = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    step = step.next()
                },
                onFinish = finish,
            )
        }

        // 仅在“完成”页预挂载且初始 alpha=0：点「开始使用」首帧直接进动画，避免触发子组合卡顿。
        if (step == OnboardingStep.READY || launching) {
            OnboardingLaunchCeremonyOverlay(ceremonyFrame)
        }
    }
}

/**
 * 「开始使用」中心星环汇聚 + 双重冲击波 + 金角流光射线覆盖层，所有动效仅在 draw/graphicsLayer 读取。
 */
@Composable
private fun OnboardingLaunchCeremonyOverlay(ceremonyFrame: State<LaunchCeremonyFrame>) {
    val scheme = MaterialTheme.colorScheme
    val badgeSize = 96.dp
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer()
            .preferredFrameRate(FrameRateCategory.High)
            .drawWithCache {
                val center = Offset(size.width / 2f, size.height / 2f)
                val minDim = size.minDimension
                val maxRayLen = minDim * 0.42f
                val bloomRadius = (minDim * 0.48f).coerceAtLeast(1f)
                val bloomBrush = Brush.radialGradient(
                    colors = listOf(
                        scheme.primary.copy(alpha = 0.28f),
                        scheme.tertiary.copy(alpha = 0.12f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = bloomRadius,
                )
                val ringBaseR = 24.dp.toPx()
                val ringTravelR = minDim * 0.44f
                val ring1BaseStroke = 3.dp.toPx()
                val ring2BaseStroke = 2.dp.toPx()
                val ring1Strokes = Array(WAVE_STROKE_BUCKETS + 1) { bucket ->
                    val eased = bucket.toFloat() / WAVE_STROKE_BUCKETS
                    Stroke(width = ring1BaseStroke * (1.2f - 0.6f * eased))
                }
                val ring2Strokes = Array(WAVE_STROKE_BUCKETS + 1) { bucket ->
                    val eased = bucket.toFloat() / WAVE_STROKE_BUCKETS
                    Stroke(width = ring2BaseStroke * (1.2f - 0.6f * eased))
                }
                val baseDist = 34.dp.toPx()
                val baseLen = 10.dp.toPx()
                val rayStrokeW = 2.2.dp.toPx()
                val baseDotR = 2.4.dp.toPx()
                onDrawBehind {
                    val frame = ceremonyFrame.value
                    if (frame.orbAlpha > 0.01f) {
                        withTransform({
                            scale(scaleX = frame.orbScale, scaleY = frame.orbScale, pivot = center)
                        }) {
                            drawCircle(
                                brush = bloomBrush,
                                radius = bloomRadius,
                                center = center,
                                alpha = frame.orbAlpha,
                            )
                        }
                    }

                    fun drawWave(p: Float, color: Color, strokes: Array<Stroke>) {
                        if (p <= 0.001f || p >= 0.999f) return
                        val eased = REVEAL_EASING.transform(p)
                        val r = ringBaseR + ringTravelR * eased
                        val fade = (1f - eased).coerceIn(0f, 1f)
                        val strokeIndex = (eased * WAVE_STROKE_BUCKETS).toInt().coerceIn(0, WAVE_STROKE_BUCKETS)
                        drawCircle(
                            color = color,
                            radius = r,
                            center = center,
                            alpha = 0.55f * fade,
                            style = strokes[strokeIndex],
                        )
                    }
                    drawWave(frame.ring1Progress, scheme.primary, ring1Strokes)
                    drawWave(frame.ring2Progress, scheme.tertiary, ring2Strokes)

                    val rays = frame.rayProgress
                    if (rays in 0.001f..0.999f) {
                        val rayEase = REVEAL_EASING.transform(rays)
                        val rayFade = sin(rays * PI).toFloat()
                        val len = baseLen * (1f - 0.5f * rayEase)
                        val dotR = baseDotR * (1f - 0.4f * rayEase + 0.1f)
                        val lineAlpha = 0.72f * rayFade
                        val dotAlpha = 0.85f * rayFade
                        for (i in 0 until LAUNCH_RAY_COUNT) {
                            val dist = baseDist + maxRayLen * (0.45f + (i % 3) * 0.18f) * rayEase
                            val dx = LaunchRayCos[i]
                            val dy = LaunchRaySin[i]
                            val p1 = Offset(center.x + dx * (dist - len), center.y + dy * (dist - len))
                            val p2 = Offset(center.x + dx * dist, center.y + dy * dist)
                            val dotColor = if (i % 2 == 0) scheme.primary else scheme.tertiary
                            drawLine(
                                color = dotColor,
                                start = p1,
                                end = p2,
                                strokeWidth = rayStrokeW,
                                cap = StrokeCap.Round,
                                alpha = lineAlpha,
                            )
                            drawCircle(
                                color = dotColor,
                                radius = dotR,
                                center = p2,
                                alpha = dotAlpha,
                            )
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(badgeSize)
                .graphicsLayer {
                    val f = ceremonyFrame.value
                    scaleX = f.orbScale
                    scaleY = f.orbScale
                    alpha = f.orbAlpha
                }
                .clip(CircleShape)
                .background(scheme.primaryContainer.copy(alpha = 0.35f))
                .border(1.5.dp, scheme.primary.copy(alpha = 0.38f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            SuixingMark(size = 64.dp)
        }
        Text(
            text = "开启随行之旅",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onBackground,
            modifier = Modifier.graphicsLayer {
                alpha = ceremonyFrame.value.captionAlpha
                translationY = (badgeSize.toPx() + size.height) / 2f + 16.dp.toPx() + (1f - alpha) * 8.dp.toPx()
            },
        )
    }
}

/**
 * 随步骤与活跃厂商平滑飘移的氛围光幕：
 * 焦点坐标与颜色均在 drawBehind 中读取，整屏切页期间保持 120Hz 零额外布局开销。
 */
@Composable
private fun OnboardingAmbientBackdrop(
    step: OnboardingStep,
    draft: OnboardingDraft?,
    pageAlpha: FloatState,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = LocalDarkTheme.current
    val (targetX, targetY) = when (step) {
        OnboardingStep.WELCOME -> 0.50f to 0.22f
        OnboardingStep.APPEARANCE -> 0.82f to 0.14f
        OnboardingStep.PROVIDER -> 0.22f to 0.16f
        OnboardingStep.MODEL -> 0.74f to 0.15f
        OnboardingStep.PERMISSION -> 0.28f to 0.16f
        OnboardingStep.READY -> 0.50f to 0.17f
    }
    val targetColor = if (
        (step == OnboardingStep.PROVIDER || step == OnboardingStep.MODEL) && draft != null
    ) {
        resolveProviderBrand(draft.presetId, draft.baseUrl).accent(dark)
    } else {
        scheme.primary
    }

    val focusX = animateFloatAsState(
        targetValue = targetX,
        animationSpec = AmbientFocusSpec,
        label = "ambient-x",
    )
    val focusY = animateFloatAsState(
        targetValue = targetY,
        animationSpec = AmbientFocusSpec,
        label = "ambient-y",
    )
    val ambientAccent = animateColorAsState(
        targetValue = targetColor,
        animationSpec = AmbientColorSpec,
        label = "ambient-color",
    )
    val primaryAlpha = if (dark) 0.14f else 0.095f
    val brushCache = remember { AmbientBrushCache() }

    Box(
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val radius = (size.maxDimension * 0.65f).coerceAtLeast(1f)
                val tertiaryColor = scheme.tertiary.copy(alpha = 0.04f)
                onDrawBehind {
                    val opacity = pageAlpha.floatValue
                    if (opacity == 0f) return@onDrawBehind
                    val accent = ambientAccent.value
                    val brush = brushCache.brush?.takeIf {
                        brushCache.color == accent &&
                            brushCache.tertiary == tertiaryColor &&
                            brushCache.radius == radius &&
                            brushCache.primaryAlpha == primaryAlpha
                    } ?: Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = primaryAlpha),
                            tertiaryColor,
                            Color.Transparent,
                        ),
                        center = Offset.Zero,
                        radius = radius,
                    ).also {
                        brushCache.color = accent
                        brushCache.tertiary = tertiaryColor
                        brushCache.radius = radius
                        brushCache.primaryAlpha = primaryAlpha
                        brushCache.brush = it
                    }
                    val cx = size.width * focusX.value
                    val cy = size.height * focusY.value
                    withTransform({ translate(left = cx, top = cy) }) {
                        drawCircle(brush = brush, radius = radius, center = Offset.Zero, alpha = opacity)
                    }
                }
            },
    )
}

private class AmbientBrushCache {
    var color: Color = Color.Unspecified
    var tertiary: Color = Color.Unspecified
    var radius: Float = 0f
    var primaryAlpha: Float = 0f
    var brush: Brush? = null
}

@Composable
private fun PendingPage() {
    Box(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "正在读取设置…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun seedOf(seed: OnboardingSeed): OnboardingDraft {
    val s = seed.settings
    val provider = s.activeProvider()
    return OnboardingDraft(
        presetId = presetFor(s.baseUrl)?.id ?: "",
        presetName = provider?.name.orEmpty(),
        baseUrl = s.baseUrl,
        apiKey = seed.apiKey,
        model = s.model,
        protocol = s.protocol.ifBlank { provider?.protocol ?: PROTOCOL_OPENAI },
        reasoningEffort = s.reasoningEffort,
    )
}

@Composable
private fun OnboardingFooter(
    step: OnboardingStep,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onFinish: () -> Unit,
) {
    val margin = SettingsStyle.pageMargin
    val primaryLabel = when (step) {
        OnboardingStep.WELCOME -> "开始配置"
        OnboardingStep.READY -> "开始使用"
        else -> "下一步"
    }
    val primaryIcon = if (step == OnboardingStep.READY) R.drawable.ic_check else R.drawable.ic_chevron_right
    val primaryAction = if (step == OnboardingStep.READY) onFinish else onNext

    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.94f))
            .navBarPaddingExcludingIme()
            .padding(horizontal = margin, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SuixingHorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedVisibility(
                visible = canGoBack,
                enter = OnboardingFooterBackEnter,
                exit = OnboardingFooterBackExit,
            ) {
                Row {
                    SuixingOutlinedButton(
                        onClick = onBack,
                        modifier = Modifier
                            .width(120.dp)
                            .heightIn(min = SettingsStyle.ControlHeight),
                    ) {
                        Text("上一步")
                    }
                    Spacer(OnboardingRowGap10Modifier)
                }
            }
            SuixingButton(
                onClick = primaryAction,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = SettingsStyle.ControlHeight),
            ) {
                AnimatedContent(
                    targetState = Pair(primaryLabel, primaryIcon),
                    transitionSpec = { OnboardingFooterCtaTransition },
                    label = "footer-cta",
                ) { (label, iconRes) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(label)
                        Icon(
                            imageVector = suixingIcon(iconRes),
                            contentDescription = null,
                            modifier = OnboardingButtonIconModifier,
                        )
                    }
                }
            }
        }
    }
}

private val OnboardingProgressSpec = spring<Float>(
    dampingRatio = 0.82f,
    stiffness = 460f,
    visibilityThreshold = 0.001f,
)

/**
 * 灵动展开式胶囊进度条：当前所在步骤胶囊自动拉长到 2.2 倍，仅在 draw 相位重绘，支持点击直达任意步。
 */
@Composable
private fun OnboardingSegmentedProgress(
    activePosition: State<Float>,
    currentIndex: Int,
    totalSteps: Int,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val fillColor = MaterialTheme.colorScheme.primary
    val glowColor = remember(fillColor) { fillColor.copy(alpha = 0.24f) }
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latestCurrentIndex by rememberUpdatedState(currentIndex)
    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)

    Box(
        modifier
            .fillMaxWidth()
            .height(14.dp)
            .pointerInput(totalSteps, rtl) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var lastIndex = latestCurrentIndex
                    val downIndex = onboardingStepIndexAt(
                        tapX = down.position.x,
                        totalWidth = size.width.toFloat(),
                        totalSteps = totalSteps,
                        rtl = rtl,
                    )
                    if (downIndex != lastIndex) {
                        lastIndex = downIndex
                        latestOnSelectIndex(downIndex)
                    }
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        if (!change.pressed) {
                            if (change.positionChanged()) change.consume()
                            break
                        }
                        if (change.positionChanged()) {
                            change.consume()
                            val nextIndex = onboardingStepIndexAt(
                                tapX = change.position.x,
                                totalWidth = size.width.toFloat(),
                                totalSteps = totalSteps,
                                rtl = rtl,
                            )
                            if (nextIndex != lastIndex) {
                                lastIndex = nextIndex
                                latestOnSelectIndex(nextIndex)
                            }
                        }
                    }
                }
            }
            .drawWithCache {
                val barH = 4.dp.toPx()
                val haloH = 6.dp.toPx()
                val topY = (size.height - barH) / 2f
                val haloTopY = (size.height - haloH) / 2f
                val gapPx = 4.dp.toPx()
                val barCorner = CornerRadius(barH / 2f, barH / 2f)
                val haloCorner = CornerRadius(haloH / 2f, haloH / 2f)
                val usableW = (size.width - gapPx * (totalSteps - 1)).coerceAtLeast(totalSteps.toFloat())
                onDrawBehind {
                    if (totalSteps <= 0) return@onDrawBehind
                    val activePos = activePosition.value.coerceIn(0f, (totalSteps - 1).toFloat())

                    var totalWeight = 0f
                    for (i in 0 until totalSteps) {
                        val proximity = (1f - abs(i - activePos)).coerceIn(0f, 1f)
                        totalWeight += 1f + 1.2f * proximity
                    }
                    val unitW = usableW / totalWeight

                    var cursor = if (rtl) size.width else 0f
                    for (i in 0 until totalSteps) {
                        val proximity = (1f - abs(i - activePos)).coerceIn(0f, 1f)
                        val segW = unitW * (1f + 1.2f * proximity)
                        val left = if (rtl) cursor - segW else cursor

                        drawRoundRect(
                            color = trackColor,
                            topLeft = Offset(left, topY),
                            size = Size(segW, barH),
                            cornerRadius = barCorner,
                        )
                        val fillFraction = (activePos + 1f - i).coerceIn(0f, 1f)
                        if (fillFraction > 0f) {
                            val activeW = segW * fillFraction
                            val activeLeft = if (rtl) left + (segW - activeW) else left
                            if (proximity > 0.05f) {
                                drawRoundRect(
                                    color = glowColor.copy(alpha = 0.24f * proximity),
                                    topLeft = Offset(activeLeft, haloTopY),
                                    size = Size(activeW, haloH),
                                    cornerRadius = haloCorner,
                                )
                            }
                            drawRoundRect(
                                color = fillColor,
                                topLeft = Offset(activeLeft, topY),
                                size = Size(activeW, barH),
                                cornerRadius = barCorner,
                            )
                        }
                        cursor = if (rtl) left - gapPx else left + segW + gapPx
                    }
                }
            },
    )
}

@Composable
private fun OnboardingHeader(
    step: OnboardingStep,
    onSelectStep: (OnboardingStep) -> Unit,
    onSkip: (() -> Unit)?,
) {
    // 不 `by` 解包：把 State<Float> 直接交给 drawBehind 读取，避免页头整块逐帧重组。
    val activePosition = animateFloatAsState(
        targetValue = step.ordinal.toFloat(),
        animationSpec = OnboardingProgressSpec,
        label = "onboarding-progress",
    )
    val scheme = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val pillBg = remember(scheme.primary) { scheme.primary.copy(alpha = 0.12f) }
    val margin = SettingsStyle.pageMargin

    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = margin, end = (margin - 8.dp).coerceAtLeast(4.dp), top = 8.dp, bottom = 6.dp),
    ) {
        Row(
            modifier = OnboardingHeaderTopRowModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    if (targetState.ordinal >= initialState.ordinal) {
                        OnboardingStepCounterForward
                    } else {
                        OnboardingStepCounterBackward
                    }
                },
                label = "step-counter",
            ) { s ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = "${s.ordinal + 1}/${OnboardingStep.entries.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = s.label,
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            AnimatedVisibility(
                visible = onSkip != null,
                enter = OnboardingHeaderSkipEnter,
                exit = OnboardingHeaderSkipExit,
            ) {
                SuixingTextButton(onClick = { onSkip?.invoke() }) { Text("跳过") }
            }
        }
        Spacer(OnboardingStepGapModifier)
        Box(Modifier.padding(end = 8.dp)) {
            val onScrubStep: (Int) -> Unit = remember(onSelectStep, haptic) {
                { idx ->
                    val target = OnboardingStep.entries[idx]
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectStep(target)
                }
            }
            OnboardingSegmentedProgress(
                activePosition = activePosition,
                currentIndex = step.ordinal,
                totalSteps = OnboardingStep.entries.size,
                onSelectIndex = onScrubStep,
            )
        }
    }
}

/** 第一页：呼吸感星环与公转光点主视觉 + 交错入场说明。 */
@Composable
private fun WelcomePage(scroll: ScrollState) {
    val scheme = MaterialTheme.colorScheme
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val breath: State<Float>?
    val orbitAngle: State<Float>?
    if (shouldAnimateOnboardingTransition(lifecycleState)) {
        val infiniteTransition = rememberInfiniteTransition(label = "welcome-breath")
        // 保持 State<Float> 不拆箱，只在 drawBehind 与 graphicsLayer 里读取，120Hz 下零重组开销。
        breath = infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = WelcomeBreathSpec,
            label = "breath-phase",
        )
        orbitAngle = infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = WelcomeOrbitSpec,
            label = "orbit-angle",
        )
    } else {
        breath = null
        orbitAngle = null
    }
    val breathState = rememberUpdatedState(breath)
    val orbitAngleState = rememberUpdatedState(orbitAngle)

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(OnboardingSmallGapModifier)
        Box(
            modifier = Modifier
                .onboardingStaggeredEnter(0)
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 12.dp)
                .drawWithCache {
                    val c = Offset(size.width / 2f, size.height * 0.48f)
                    val baseR = size.minDimension * 0.56f
                    val ringStroke = Stroke(width = 0.85.dp.toPx())
                    val sat1Dot = 3.2.dp.toPx()
                    val sat2Dot = 2.4.dp.toPx()
                    val primaryAuraColor = scheme.primary.copy(alpha = 0.22f)
                    val tertiaryAuraColor = scheme.tertiary.copy(alpha = 0.07f)
                    val sat1Glow = scheme.primary.copy(alpha = 0.24f)
                    val sat2Glow = scheme.tertiary.copy(alpha = 0.22f)
                    val auraBrush = Brush.radialGradient(
                        colors = listOf(primaryAuraColor, tertiaryAuraColor, Color.Transparent),
                        center = c,
                        radius = baseR.coerceAtLeast(1f),
                    )
                    onDrawBehind {
                        val phase = breathState.value?.value ?: 0f
                        val angleDeg = orbitAngleState.value?.value ?: 0f
                        val auraScale = 0.94f + phase * 0.14f
                        withTransform({
                            scale(scaleX = auraScale, scaleY = auraScale, pivot = c)
                        }) {
                            drawCircle(
                                brush = auraBrush,
                                radius = baseR,
                                center = c,
                                alpha = 0.72f + phase * 0.28f,
                            )
                        }

                        val r1 = baseR * (0.58f + phase * 0.05f)
                        val r2 = baseR * (0.80f + (1f - phase) * 0.05f)
                        val r3 = baseR * 0.96f
                        drawCircle(
                            color = scheme.primary.copy(alpha = 0.14f + phase * 0.08f),
                            radius = r1,
                            center = c,
                            style = ringStroke,
                        )
                        drawCircle(
                            color = scheme.outlineVariant.copy(alpha = 0.46f - phase * 0.12f),
                            radius = r2,
                            center = c,
                            style = ringStroke,
                        )
                        drawCircle(
                            color = scheme.outlineVariant.copy(alpha = 0.22f),
                            radius = r3,
                            center = c,
                            style = ringStroke,
                        )

                        val rad1 = angleDeg * (PI / 180.0)
                        val sat1 = Offset(
                            x = c.x + r1 * cos(rad1).toFloat(),
                            y = c.y + r1 * sin(rad1).toFloat(),
                        )
                        drawCircle(color = sat1Glow, radius = sat1Dot * 2.5f, center = sat1)
                        drawCircle(color = scheme.primary, radius = sat1Dot, center = sat1)

                        val rad2 = (-angleDeg * 0.7f + 120f) * (PI / 180.0)
                        val sat2 = Offset(
                            x = c.x + r2 * cos(rad2).toFloat(),
                            y = c.y + r2 * sin(rad2).toFloat(),
                        )
                        drawCircle(color = sat2Glow, radius = sat2Dot * 2.5f, center = sat2)
                        drawCircle(color = scheme.tertiary, radius = sat2Dot, center = sat2)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            SuixingOrb(
                size = 156.dp,
                modifier = Modifier.graphicsLayer {
                    val phase = breathState.value?.value ?: 0f
                    translationY = (phase - 0.5f) * -6.dp.toPx()
                    val s = 1f + phase * 0.024f
                    scaleX = s
                    scaleY = s
                },
            )
        }

        Column(
            modifier = Modifier
                .onboardingStaggeredEnter(1)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "JAgent",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(OnboardingTinyGapModifier)
            Text(
                text = "你自己的 AI 助手，住在你自己的手机里。",
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(OnboardingCardGapModifier)
            Row(
                horizontalArrangement = OnboardingWelcomeBadgeSpacing,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OnboardingBadge(
                    text = "本地加密",
                    leadingIcon = suixingIcon(R.drawable.ic_shield_user),
                )
                OnboardingBadge(
                    text = "双主题",
                    leadingIcon = suixingIcon(R.drawable.ic_palette),
                )
                OnboardingBadge(
                    text = "零注册",
                    leadingIcon = suixingIcon(R.drawable.ic_stat_spark),
                )
            }
        }

        Spacer(OnboardingWelcomeHeroGapModifier)
        SuixingCard(modifier = Modifier.onboardingStaggeredEnter(2)) {
            Column(
                modifier = OnboardingFillWidthModifier,
                verticalArrangement = OnboardingWelcomeFeatureListSpacing,
            ) {
                WelcomeFeatureRow(
                    icon = suixingIcon(R.drawable.ic_server),
                    title = "自带模型接口",
                    body = "给它一个 OpenAI 兼容或 Anthropic 地址和 Key，就能替你对话、查资料与处理文件；暂时不填也可以先体验界面。",
                )
                SuixingHorizontalDivider()
                WelcomeFeatureRow(
                    icon = suixingIcon(R.drawable.ic_shield_user),
                    title = "数据留在本地",
                    body = "聊天记录、记忆与文件保存在应用私有目录，无账号绑定、无中转上传；API Key 使用系统 Keystore 加密存储。",
                )
                SuixingHorizontalDivider()
                WelcomeFeatureRow(
                    icon = suixingIcon(R.drawable.ic_wrench),
                    title = "能力按需开启",
                    body = "屏幕控制、终端、技能与定时任务都在这里，但开不开、开到哪一档，完全由你在权限页与设置页决定。",
                )
            }
        }
        Spacer(OnboardingWelcomeEndGapModifier)
    }
}

@Composable
private fun WelcomeFeatureRow(
    icon: ImageVector,
    title: String,
    body: String,
) {
    Row(
        modifier = OnboardingFillWidthModifier,
        verticalAlignment = Alignment.Top,
    ) {
        SoftIcon(icon = icon, size = 36.dp)
        Spacer(OnboardingRowGap12Modifier)
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(OnboardingTightLineGapModifier)
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun OnboardingReadyMedallion() {
    val pop = remember { Animatable(0.82f) }
    val halo = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        launch { pop.animateTo(1f, ReadyMedallionPopSpec) }
        launch { halo.animateTo(1f, ReadyMedallionHaloSpec) }
    }
    val primary = MaterialTheme.colorScheme.primary
    val bgTint = remember(primary) { primary.copy(alpha = 0.14f) }
    val ringTint = remember(primary) { primary.copy(alpha = 0.24f) }
    Box(
        modifier = Modifier
            .size(54.dp)
            .drawWithCache {
                val center = Offset(size.width / 2f, size.height / 2f)
                val minDim = size.minDimension
                val haloStroke = Stroke(width = 1.6.dp.toPx())
                val baseDotR = 2.dp.toPx()
                onDrawBehind {
                    val p = halo.value
                    if (p in 0.01f..0.99f) {
                        val expandR = minDim * (0.5f + 0.55f * p)
                        val fade = 1f - p
                        drawCircle(
                            color = primary.copy(alpha = fade * 0.35f),
                            radius = expandR,
                            center = center,
                            style = haloStroke,
                        )
                        val sparkAlpha = sin(p * PI).toFloat() * 0.8f
                        val sparkR = minDim * (0.52f + 0.26f * p)
                        val dotR = baseDotR * (1f - 0.4f * p)
                        val sparkColor = primary.copy(alpha = sparkAlpha)
                        for (i in 0 until 4) {
                            drawCircle(
                                color = sparkColor,
                                radius = dotR,
                                center = Offset(
                                    center.x + sparkR * MedallionSparkCos[i],
                                    center.y + sparkR * MedallionSparkSin[i],
                                ),
                            )
                        }
                    }
                }
            }
            .graphicsLayer {
                val s = pop.value
                scaleX = s
                scaleY = s
                alpha = ((s - 0.82f) / 0.18f).coerceIn(0f, 1f)
            }
            .clip(CircleShape)
            .background(bgTint)
            .border(1.5.dp, ringTint, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = suixingIcon(R.drawable.ic_badge_check),
            contentDescription = null,
            tint = primary,
            modifier = Modifier.size(26.dp),
        )
    }
}

/**
 * 最后一页：把外观、模型与 Key 状态汇总摊开，并支持点击卡片快速跳回修改。
 */
@Composable
private fun ReadyPage(
    draft: OnboardingDraft,
    settings: AppSettings,
    scroll: ScrollState,
    onJumpTo: (OnboardingStep) -> Unit,
) {
    val glassSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val readyToChat = draft.baseUrl.isNotBlank() && draft.apiKey.isNotBlank()
    val appearanceSummary = remember(settings, glassSupported) { formatAppearanceSummary(settings, glassSupported) }
    val typographySummary = remember(settings) { formatTypographySummary(settings) }
    val reasoningLabel = remember(draft.reasoningEffort) {
        if (draft.reasoningEffort.isBlank()) {
            "默认（交给模型自己决定）"
        } else {
            REASONING_LEVELS.firstOrNull { it.first == draft.reasoningEffort }?.second ?: draft.reasoningEffort
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(OnboardingTopGapModifier)
        Row(
            modifier = Modifier
                .onboardingStaggeredEnter(0)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            OnboardingReadyMedallion()
            Column(Modifier.weight(1f)) {
                Text(
                    text = "一切就绪",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(OnboardingTightLineGapModifier)
                Text(
                    text = "轻点任意总览卡片即可跳回修改，也可以现在就开始使用。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SuixingCard(
            modifier = Modifier
                .onboardingStaggeredEnter(1)
                .onboardingCardPressFeedback(),
            onClick = { onJumpTo(OnboardingStep.APPEARANCE) },
        ) {
            Column(
                modifier = OnboardingFillWidthModifier,
                verticalArrangement = OnboardingReadyCardListSpacing,
            ) {
                Row(
                    modifier = OnboardingFillWidthModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SoftIcon(icon = suixingIcon(R.drawable.ic_palette), size = 32.dp)
                    Spacer(OnboardingRowGap10Modifier)
                    Text(
                        text = "外观配置",
                        style = SettingsStyle.cardTitle,
                        modifier = Modifier.weight(1f),
                    )
                    StatusPill(text = "已生效", tone = Tone.OK)
                    Spacer(OnboardingRowGap8Modifier)
                    ReadyAdjustHint()
                }
                SuixingHorizontalDivider()
                ReadyRow("主题与配色", appearanceSummary)
                SuixingHorizontalDivider()
                ReadyRow("文字与布局", typographySummary)
            }
        }

        SuixingCard(
            modifier = Modifier
                .onboardingStaggeredEnter(2)
                .onboardingCardPressFeedback(),
            onClick = { onJumpTo(OnboardingStep.PROVIDER) },
        ) {
            Column(
                modifier = OnboardingFillWidthModifier,
                verticalArrangement = OnboardingReadyCardListSpacing,
            ) {
                Row(
                    modifier = OnboardingFillWidthModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProviderBrandBadge(
                        brand = resolveProviderBrand(draft.presetId, draft.baseUrl),
                        selected = readyToChat,
                        size = 34.dp,
                    )
                    Spacer(OnboardingRowGap10Modifier)
                    Text(
                        text = "模型与服务",
                        style = SettingsStyle.cardTitle,
                        modifier = Modifier.weight(1f),
                    )
                    StatusPill(
                        text = if (readyToChat) "可开始聊天" else "待填 Key",
                        tone = if (readyToChat) Tone.OK else Tone.OFF,
                    )
                    Spacer(OnboardingRowGap8Modifier)
                    ReadyAdjustHint()
                }
                SuixingHorizontalDivider()
                ReadyRow("模型接口", draft.baseUrl.ifBlank { "暂未填写" })
                SuixingHorizontalDivider()
                ReadyRow("模型", draft.model.ifBlank { "暂未填写" })
                SuixingHorizontalDivider()
                ReadyRow("思考强度", reasoningLabel)
                SuixingHorizontalDivider()
                ReadyRow(
                    "API Key",
                    if (draft.apiKey.isBlank()) "未填写（暂时无法对话）" else "已填写（Keystore 加密）",
                )
            }
        }

        OnboardingNoticeBanner(
            text = "没配 Key 也能进入应用：外观、记忆、技能与定时任务都已准备就绪，填上 Key 后随时可以开始聊。",
            info = true,
            modifier = Modifier.onboardingStaggeredEnter(3),
        )
        Spacer(OnboardingSectionGapModifier)
    }
}

@Composable
private fun Modifier.onboardingCardPressFeedback(): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .suixingPressScale(interactionSource, pressedScale = 0.975f)
        .pointerInput(interactionSource) {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val press = PressInteraction.Press(down.position)
                    interactionSource.tryEmit(press)
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.all { !it.pressed }) break
                    }
                    interactionSource.tryEmit(PressInteraction.Release(press))
                }
            }
        }
}

@Composable
private fun ReadyAdjustHint() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "调整",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = suixingIcon(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = OnboardingReadyArrowModifier,
        )
    }
}

@Composable
private fun ReadyRow(label: String, value: String) {
    Row(
        OnboardingFillWidthModifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = OnboardingReadyLabelWidthModifier,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 把引导页的草稿并进设置。
 *
 * 两条规矩：
 *  - **没动过就不写**（[OnboardingDraft.touched]）：从设置里「重新看一遍引导」的人只是走个过场，
 *    他存着的地址与 Key 不能被预设的默认值盖掉。
 *  - **同一个端点只留一条**：地址相同的旧 provider 就地改，不新建——否则每走一遍引导就多一条
 *    重复的 provider，模型切换器会越列越长。
 */
internal fun AppSettings.mergeOnboarding(draft: OnboardingDraft): AppSettings {
    val mergedDraftLimits = copy(
        modelContexts = modelContexts.withUpstreamDefaults(draft.modelContexts),
        modelMaxTokens = modelMaxTokens.withUpstreamDefaults(draft.modelMaxTokens),
    )
    if (draft.baseUrl.isBlank()) {
        return mergedDraftLimits.copy(reasoningEffort = draft.reasoningEffort)
    }
    val modelId = draft.model.trim()
    val existing = providers.firstOrNull { sameEndpoint(it.baseUrl, draft.baseUrl) }
    val id = existing?.id ?: freshProviderId(draft, providers.map { it.id }.toSet())
    val isNewToProvider = modelId.isNotBlank() &&
        (existing?.let { modelId !in it.enabled } ?: !(providers.isEmpty() && model.trim() == modelId))
    val picked = listOfNotNull(modelId.takeIf { it.isNotBlank() })
    val models = (existing?.models.orEmpty() + picked).distinct()
    val enabled = (existing?.enabled.orEmpty() + picked).distinct()
    val provider = (existing ?: ProviderConfig(id = id)).copy(
        name = draft.presetName.ifBlank { existing?.name.orEmpty() },
        baseUrl = draft.baseUrl,
        apiKey = draft.apiKey,
        models = models,
        enabled = enabled,
        protocol = draft.protocol,
    )
    return mergedDraftLimits.copy(
        baseUrl = draft.baseUrl,
        apiKey = draft.apiKey,
        model = modelId,
        protocol = draft.protocol,
        reasoningEffort = draft.reasoningEffort,
        providers = providers.filterNot { it.id == id } + provider,
    ).withAddedModelLimits(
        model = modelId,
        isNewModel = isNewToProvider,
    )
}

private fun freshProviderId(draft: OnboardingDraft, taken: Set<String>): String {
    val base = "onb-" + draft.presetId.ifBlank { "custom" }
    if (base !in taken) return base
    var n = 2
    while ("$base-$n" in taken) n++
    return "$base-$n"
}

internal fun OnboardingStep.next(): OnboardingStep =
    OnboardingStep.entries.getOrElse(ordinal + 1) { OnboardingStep.READY }

internal fun OnboardingStep.previous(): OnboardingStep =
    OnboardingStep.entries.getOrElse(ordinal - 1) { OnboardingStep.WELCOME }

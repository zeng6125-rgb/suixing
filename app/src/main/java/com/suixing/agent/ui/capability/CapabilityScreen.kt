package com.suixing.agent.ui.capability

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingSectionTitle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SettingsStyle
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.suixing.agent.ui.components.SuixingButton
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.suixing.agent.ui.components.SuixingOutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.capability.allFilesAccessIntents
import com.suixing.agent.capability.CapabilityState
import com.suixing.agent.capability.ShizukuManager
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.service.FloatConsoleService
import com.suixing.agent.tools.TIER_ACCESSIBILITY
import com.suixing.agent.tools.TIER_NONE
import com.suixing.agent.tools.TIER_ROOT
import com.suixing.agent.tools.TIER_SHELL
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.PageListBackdropScaffold
import com.suixing.agent.ui.components.SectionCard
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.Tone
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun CapabilityScreen(onBack: () -> Unit, onOpen: (String) -> Unit = {}) {
    val state by Core.capabilities.state.collectAsStateWithLifecycle()
    // **只投影本页真正读的四个字段**（issue #68 P1-C）：原来整份 AppSettings 任何字段变化
    // （改模型、改温度…）都会让整棵能力页子树重组。distinctUntilChanged 再挡一层：投影值
    // 相同就不发射。
    val settings by remember {
        Core.settings.flow
            .map { capabilityUiSettings(it) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember { capabilityUiSettings(Core.settings.peekOrDefault()) })
    val scope = rememberCoroutineScope()
    var probing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var explainerOpen by remember { mutableStateOf(false) }
    val supportsAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    // Overlay permission lives in the system settings app, not in our process, so it has
    // to be re-read when the user comes back rather than remembered in state.
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var overlayGranted by remember { mutableStateOf(false) }
    var batteryExempt by remember { mutableStateOf(false) }
    var allFilesGranted by remember { mutableStateOf(false) }
    val refreshPermissions: suspend () -> Unit = {
        val (overlay, battery, allFiles) = withContext(Dispatchers.IO) {
            Triple(
                FloatConsoleService.canDrawOverlays(context),
                isIgnoringBatteryOptimizations(context),
                supportsAllFiles && Environment.isExternalStorageManager(),
            )
        }
        overlayGranted = overlay
        batteryExempt = battery
        allFilesGranted = allFiles
    }
    val overlayLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { scope.launch { refreshPermissions() } }

    val allFiles = supportsAllFiles && allFilesGranted
    val allFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { scope.launch { refreshPermissions() } }

    // refresh() 不是 suspend，里面是同步的 PackageManager 查询加两次 binder 调用：直接在这里
    // 调用就是主线程等 IPC，冷启动进这一页会顿一下。它没有回调可等，所以只是挪走，不改成异步。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { Core.capabilities.refresh() }
        refreshPermissions()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { refreshPermissions() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    PageListBackdropScaffold(
        title = "能力",
        onBack = onBack,
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier,
            contentPadding = listPadding,
            verticalArrangement = CapabilityListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "capability-0", contentType = "capability-hero") {
                CapabilityHero(state)
            }

            if (notice != null) item(key = "capability-1", contentType = "capability-notice") {
                notice?.let { text ->
                    Surface(
                        modifier = Modifier.animateItem(
                            fadeInSpec = CapabilityFadeInSpec,
                            placementSpec = CapabilityPlacementSpec,
                            fadeOutSpec = CapabilityFadeOutSpec,
                        ),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_alert),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(text, style = SettingsStyle.description)
                        }
                    }
                }
            }

            // 自选档位：Hero 说的是「机器现在给到了哪一档」，这一块说的是「用户想要哪一档」。
            // 想要的档还没开出来时照样记下来，等它可用就生效。放在提示条之后，是为了让
            // 下面那些卡片触发的提示条留在原来的位置上。
            item(key = "capability-2", contentType = "capability-tier-picker") {
                CapabilityTierPicker(
                    preferred = settings.preferredCapability,
                    state = state,
                    rootCheckedAt = settings.rootCheckedAt,
                    onPick = { key ->
                        scope.launch { Core.settings.update { it.copy(preferredCapability = key) } }
                    },
                )
            }

            item(key = "section-tiers", contentType = "capability-section") {
                val sectionTitlePadding = if (LocalUseMiuix.current) MiuixCapabilitySectionTitlePadding else CapabilitySectionTitlePadding
                SettingSectionTitle("权限档位", contentPadding = sectionTitlePadding)
            }

            // 第一档不是「还没开的权限」，而是这个应用本身：装上就有，其余三档都是它的叠加。
            item(key = "capability-3", contentType = "capability-card") {
                CapabilityCard(
                    title = "标准档（默认）",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_bot),
                    summary = "装上就有，不需要任何授权",
                    granted = true,
                    lines = tierLines(TIER_NONE, state, settings.rootCheckedAt),
                    actionLabel = "无需开启",
                    actionEnabled = false,
                    onAction = {},
                )
            }

            item(key = "capability-4", contentType = "capability-card") {
                CapabilityCard(
                    title = "无障碍",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_pointer),
                    summary = "读屏、点击、滑动、输入文字、截图",
                    granted = state.accessibility,
                    lines = tierLines(TIER_ACCESSIBILITY, state, settings.rootCheckedAt),
                    actionLabel = if (state.accessibility) "打开设置" else "去开启",
                    onAction = { Core.capabilities.openAccessibilitySettings() },
                )
            }

            item(key = "capability-5", contentType = "capability-card") {
                CapabilityCard(
                    title = "Shizuku（ADB 级）",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_terminal),
                    summary = "am / pm / input / dumpsys，读写 /sdcard 与 Android/data",
                    granted = state.shellReady,
                    lines = tierLines(TIER_SHELL, state, settings.rootCheckedAt),
                    actionLabel = shizukuActionLabel(state),
                    onAction = {
                        when {
                            !state.shizukuInstalled -> {
                                val opened = openShizukuStore(context)
                                notice = if (opened) {
                                    null
                                } else {
                                    "本机没有能打开商店页的应用，请手动搜索安装 Shizuku" +
                                        "（包名 moe.shizuku.privileged.api）。"
                                }
                            }

                            Core.capabilities.requestShizuku() -> notice = null
                            else -> {
                                // 服务没起来时，用户下一步只有一件事可做：去 Shizuku 应用里把它启动。
                                Core.capabilities.openShizukuApp()
                                notice = "Shizuku 服务未运行，已为你打开 Shizuku 应用：" +
                                    "在里面启动服务，再回来点「请求授权」。"
                            }
                        }
                    },
                )
            }

            item(key = "capability-6", contentType = "capability-card") {
                CapabilityCard(
                    title = "Root",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_shield_user),
                    summary = "最高权限，可直接读写系统文件",
                    granted = state.rootReady,
                    lines = tierLines(TIER_ROOT, state, settings.rootCheckedAt),
                    actionLabel = if (probing) "检测中…" else "检测",
                    // 探测要跑几秒，期间按钮必须点不动：否则连点会叠起多次 probeRoot()。
                    actionEnabled = !probing,
                    onAction = {
                        scope.launch {
                            probing = true
                            try {
                                Core.capabilities.probeRoot()
                            } finally {
                                probing = false
                            }
                        }
                    },
                )
            }

            item(key = "section-runtime", contentType = "capability-section") {
                val sectionTitlePadding = if (LocalUseMiuix.current) MiuixCapabilitySectionTitlePadding else CapabilitySectionTitlePadding
                SettingSectionTitle("运行与文件权限", contentPadding = sectionTitlePadding)
            }

            item(key = "capability-7", contentType = "capability-card") {
                CapabilityCard(
                    title = "悬浮窗控制台",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_picture_in_picture_2),
                    summary = "agent 跑起来时，屏幕上有个能停止、能插话的悬浮球",
                    granted = overlayGranted,
                    lines = if (overlayGranted) {
                        listOf(
                            "已授权：系统权限已就绪",
                            if (settings.floatingConsole) {
                                "抽屉开关（常驻）：已打开，不在前台时球一直在"
                            } else {
                                "抽屉开关（常驻）：已关闭，去左侧抽屉底部的「悬浮窗控制台」那一行打开"
                            },
                        )
                    } else {
                        listOf(
                            "未授权：任务跑起来后，屏幕上不会有悬浮球和停止按钮",
                            "这个开关在系统设置里，只有你能打开",
                        )
                    },
                    actionLabel = if (overlayGranted) "打开系统设置" else "去授权",
                    onAction = {
                        overlayLauncher.launch(FloatConsoleService.overlayPermissionIntent(context))
                    },
                    footer = {
                        ConsoleRunningSwitch(
                            checked = settings.consoleWhileRunning,
                            onChange = { on ->
                                scope.launch { Core.settings.update { it.copy(consoleWhileRunning = on) } }
                            },
                        )
                    },
                )
            }

            item(key = "capability-8", contentType = "capability-card") {
                CapabilityCard(
                    title = "后台运行",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_shield_user),
                    summary = "息屏或切到别的应用时，长任务与流式回答继续跑",
                    granted = batteryExempt,
                    lines = if (batteryExempt) {
                        listOf(
                            "已豁免电池优化：息屏后也能继续接收回答",
                            "run 期间持有唤醒锁，任务结束即释放",
                        )
                    } else {
                        listOf(
                            "未豁免：系统可能在息屏后冻结本应用，回答会卡住直到你点亮屏幕",
                            "点右侧「允许后台运行」，在系统弹框里选允许",
                        )
                    },
                    actionLabel = if (batteryExempt) "去系统设置确认" else "允许后台运行",
                    onAction = {
                        val launched = requestIgnoreBatteryOptimizations(context)
                        batteryExempt = isIgnoringBatteryOptimizations(context)
                        if (!launched) {
                            notice = "本机无法打开电池优化设置，请到系统设置里手动允许JAgent自启动。"
                        }
                    },
                    footer = {
                        KeepScreenOnSwitch(
                            checked = settings.keepScreenOn,
                            onChange = { on ->
                                scope.launch { Core.settings.update { it.copy(keepScreenOn = on) } }
                            },
                        )
                    },
                )
            }

            item(key = "capability-9", contentType = "capability-files-card") {
                SuixingCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SoftIcon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_folder_cog), tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("所有文件访问权限", style = SettingsStyle.cardTitle)
                            Text(
                                text = when {
                                    !supportsAllFiles ->
                                        "安卓 10 及以下没有这个开关，改用 Shizuku 或 root 访问 /sdcard"
                                    allFiles -> "已授予，文件工具可直接读写 /sdcard"
                                    else -> "未授予，文件工具只能访问应用私有目录"
                                },
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        StatusPill(
                            text = when {
                                !supportsAllFiles -> "不支持"
                                allFiles -> "已授予"
                                else -> "未授予"
                            },
                            tone = when {
                                !supportsAllFiles -> Tone.OFF
                                allFiles -> Tone.OK
                                else -> Tone.WARN
                            },
                            icon = if (allFiles) com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_check) else null,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SuixingOutlinedButton(
                            onClick = {
                                // Started through the launcher, not through the hub: the launcher
                                // is what reports that the user came back. The global list is the
                                // fallback for ROMs that only ship that one.
                                val opened = allFilesAccessIntents(context).any { intent ->
                                    runCatching { allFilesLauncher.launch(intent) }.isSuccess
                                }
                                notice = if (opened) {
                                    null
                                } else {
                                    "本机无法打开「所有文件访问权限」设置，请改用 Shizuku 或 root 获取全盘访问。"
                                }
                            },
                            modifier = Modifier.height(CapabilityButtonHeight),
                            contentPadding = CapabilityCardButtonPadding,
                        ) { Text("打开设置") }
                        SuixingTextButton(
                            onClick = { scope.launch { withContext(Dispatchers.IO) { Core.capabilities.refresh() } } },
                        ) {
                            Icon(
                                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("刷新状态")
                        }
                    }
                }
            }

            item(key = "capability-10", contentType = "capability-explainer") {
                val explainerChevronRotation = animateFloatAsState(
                    targetValue = if (explainerOpen) 180f else 0f,
                    animationSpec = CapabilityChevronTween,
                    label = "capability-explainer-chevron",
                )
                SectionCard(
                    title = "这四档权限分别能做什么",
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_question_mark),
                    subtitle = if (explainerOpen) "点右侧按钮收起" else "点右侧按钮展开",
                    modifier = Modifier
                        .animateItem(
                            fadeInSpec = null,
                            placementSpec = CapabilityPlacementSpec,
                            fadeOutSpec = null,
                        )
                        .animateContentSize(animationSpec = CapabilityExplainerSizeSpec),
                    trailing = {
                        SuixingTextButton(onClick = { explainerOpen = !explainerOpen }) {
                            Text(if (explainerOpen) "收起" else "展开")
                            Spacer(CapabilityChevronGapModifier)
                            Icon(
                                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_down),
                                contentDescription = null,
                                modifier = CapabilityChevronIconModifier.graphicsLayer {
                                    rotationZ = explainerChevronRotation.value
                                },
                            )
                        }
                    },
                ) {
                    AnimatedContent(
                        targetState = explainerOpen,
                        transitionSpec = { SuixingMotion.IconSwapTransition },
                        label = "capability-explainer-body",
                    ) { expanded ->
                        if (expanded) {
                            Column {
                                ExplainerRow("标准档", "默认就在这一档：聊天、记忆与文件工具，只能碰应用私有目录。")
                                SuixingHorizontalDivider()
                                ExplainerRow("无障碍", "看得见屏幕、点得动按钮，但碰不到命令与系统目录。")
                                SuixingHorizontalDivider()
                                ExplainerRow("Shizuku", "相当于把手机连上电脑用 adb：能执行 shell、装卸应用、读写 Android/data，重启后要重新启动服务。")
                                SuixingHorizontalDivider()
                                ExplainerRow("Root", "最稳也最危险，系统分区可写。不开也能正常用。")
                            }
                        } else {
                            Text(
                                text = "四档权限是叠加的：标准档人人都有，拿到 Shizuku 就自动拥有无障碍的能力，root 又覆盖前两档。",
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "capability-11", contentType = "spacer") {
                Spacer(
                    Modifier
                        .animateItem(
                            fadeInSpec = null,
                            placementSpec = CapabilityPlacementSpec,
                            fadeOutSpec = null,
                        )
                        .height(10.dp),
                )
            }
        }
    }
}

private val CapabilityListSpacing = Arrangement.spacedBy(10.dp)
private val CapabilityPlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val CapabilityFadeInSpec = tween<Float>(180)
private val CapabilityFadeOutSpec = tween<Float>(120)
private val CapabilityChevronTween = tween<Float>(220)
private val CapabilityExplainerSizeSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 560f)
private val CapabilityChevronGapModifier = Modifier.width(2.dp)
private val CapabilityChevronIconModifier = Modifier.size(16.dp)
private val CapabilityHeroIconModifier = Modifier.size(42.dp)
private val CapabilityHeroGlyphModifier = Modifier.size(22.dp)
private val CapabilityHeroGapModifier = Modifier.width(12.dp)
private val CapabilitySectionTitlePadding = PaddingValues(
    start = SettingsStyle.SectionIndent,
    top = SettingsStyle.SectionTop,
    bottom = 0.dp,
)
private val MiuixCapabilitySectionTitlePadding = PaddingValues(
    start = SettingsStyle.MiuixSectionIndent,
    top = SettingsStyle.MiuixSectionVertical,
    end = SettingsStyle.MiuixSectionIndent,
    bottom = 0.dp,
)
private val CapabilityHeroIconShape = RoundedCornerShape(14.dp)
private val CapabilityBarShape = RoundedCornerShape(3.dp)
private val CapabilityButtonHeight = 36.dp
private val CapabilityCardButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp)

@Composable
private fun CapabilityHero(state: CapabilityState) {
    val scheme = MaterialTheme.colorScheme
    val miuixScheme = if (LocalUseMiuix.current) MiuixTheme.colorScheme else null
    val heroBackground = if (miuixScheme != null) {
        remember(miuixScheme.primaryContainer) { Modifier.background(miuixScheme.primaryContainer) }
    } else {
        remember(scheme.primary, scheme.secondary) {
            Modifier.background(
                Brush.linearGradient(
                    listOf(scheme.primary.copy(alpha = 0.85f), scheme.secondary.copy(alpha = 0.45f)),
                ),
            )
        }
    }
    val heroInk = miuixScheme?.onPrimaryContainer ?: scheme.onPrimary
    val iconSurfaceBg = remember(heroInk) { heroInk.copy(alpha = 0.18f) }
    val captionColor = remember(heroInk) { heroInk.copy(alpha = 0.75f) }
    val stepColor = remember(heroInk) { heroInk.copy(alpha = 0.85f) }
    val inactiveBarColor = remember(heroInk) { heroInk.copy(alpha = 0.25f) }
    val detailColor = remember(heroInk) { heroInk.copy(alpha = 0.9f) }
    val level = when {
        state.rootReady -> 3
        state.shellReady -> 2
        state.accessibility -> 1
        else -> 0
    }
    val label = when (level) {
        3 -> "最高权限（root）"
        2 -> "标准档 + ADB"
        1 -> "标准档 + 无障碍"
        else -> "标准档"
    }
    val detail = when (level) {
        3 -> "系统文件可写，自动化最稳"
        2 -> "能跑 shell、装卸应用、读 Android/data"
        1 -> "能读屏点击，但不能执行命令"
        else -> "无需授权：聊天、记忆、待办与文件工具（应用私有目录）"
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = Color.Transparent,
    ) {
        Box(heroBackground) {
            Column(Modifier.padding(SettingsStyle.CardPadding)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = CapabilityHeroIconModifier,
                        shape = CapabilityHeroIconShape,
                        color = iconSurfaceBg,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_shield_alert),
                                contentDescription = null,
                                tint = heroInk,
                                modifier = CapabilityHeroGlyphModifier,
                            )
                        }
                    }
                    Spacer(CapabilityHeroGapModifier)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "当前权限",
                            style = SettingsStyle.metadata,
                            color = captionColor,
                        )
                        Text(
                            text = label,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = heroInk,
                        )
                    }
                    Text(
                        text = "${level + 1} / 4",
                        style = SettingsStyle.cardTitle,
                        color = stepColor,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(4) { index ->
                        Box(
                            Modifier
                                .weight(1f)
                                .height(5.dp)
                                .clip(CapabilityBarShape)
                                .background(if (index <= level) heroInk else inactiveBarColor),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = detail,
                    style = SettingsStyle.body,
                    color = detailColor,
                )
            }
        }
    }
}

private val CapabilityTierLabels = listOf("标准档", "无障碍", "Shizuku", "Root")

/** 自选档位的一格：[key] 存进 [AppSettings.preferredCapability]，[ready] 决定它是否置灰。 */
private data class TierOption(val key: String, val label: String, val ready: Boolean)

/**
 * 用户自选执行档。
 *
 * 四档的可用性用的是和下面四张卡片同一套判据（[CapabilityState]），置灰只说明「现在
 * 还用不了」，不是禁用：点下去仍然记下这个选择，并说清该去下面哪张卡片点哪个按钮——
 * 手指落在这一档上必须有回音。旧版未固定档次的设置显示当前可用档，点击后固定。
 */
@Composable
private fun CapabilityTierPicker(
    preferred: String,
    state: CapabilityState,
    rootCheckedAt: Long,
    onPick: (String) -> Unit,
) {
    val options = remember(state.accessibility, state.shellReady, state.rootReady) {
        listOf(
            // 标准档装上就有，永远可用；另外三档的判定与下面三张卡片的 granted 一一对应。
            TierOption(TIER_NONE, "标准档", true),
            TierOption(TIER_ACCESSIBILITY, "无障碍", state.accessibility),
            TierOption(TIER_SHELL, "Shizuku", state.shellReady),
            TierOption(TIER_ROOT, "Root", state.rootReady),
        )
    }
    // Preserve legacy unfixed routing without a fifth slot or an unsolicited settings write.
    val shown = options.firstOrNull { it.key == preferred }?.key ?: when {
        state.rootReady -> TIER_ROOT
        state.shellReady -> TIER_SHELL
        state.accessibility -> TIER_ACCESSIBILITY
        else -> TIER_NONE
    }
    val fixed = options.any { it.key == preferred }
    val missing = options.any { it.key == preferred && !it.ready }
    val lines = remember(shown, state, rootCheckedAt) { tierLines(shown, state, rootCheckedAt) }
    SuixingCard {
        Text("执行档次", style = SettingsStyle.cardTitle)
        Text(
            text = "选择JAgent执行操作的权限档次。更高的档位能做的事更多，需要先开启。",
            style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        // 统一用共享的 SegmentedPill（与设置页同一形状/配色/拖动反馈）：
        // 未开启档位仍可选；点击当前显示档也会固定旧版未指定的设置。
        SegmentedPill(
            options = CapabilityTierLabels,
            selectedIndex = options.indexOfFirst { it.key == shown },
            onSelect = { index -> onPick(options[index].key) },
            optionEnabled = { index -> options[index].ready },
            onReselect = { onPick(shown) },
            // 只在这一页加深一档（用户定 0.10）：四格常带置灰，默认 0.08 的边界偏弱。
            trackTint = 0.10f,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = if (fixed) tierSummary(preferred, state)
            else "当前使用${options.first { it.key == shown }.label}，点击任意一档可固定执行档次。",
            style = SettingsStyle.description,
            // 选中的那一档还没开出来时用 error 说话：点了有反应这件事得看得见。
            color = if (missing) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        // 「选一档看这一档解锁了什么」：条目和下面四张卡片读同一份 tierLines，不另写一套文案。
        // 条目、选中态与摘要使用同一档。
        Spacer(Modifier.height(6.dp))
        lines.forEach { line ->
            Row(Modifier.padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(5.dp)
                        .clip(CapabilityBarShape)
                        .background(MaterialTheme.colorScheme.outline),
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    text = line,
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 一档权限解锁了什么，按档取。
 *
 * 上面选择器的明细和下面四张卡片都读这一份，两处不会再各说各的。[settings] 只有 Root 那一条
 * 用得上（上次检测时间），其余条目只看 [state]。
 */
private fun tierLines(key: String, state: CapabilityState, rootCheckedAt: Long): List<String> = when (key) {
    TIER_NONE -> listOf(
        "聊天、记忆、待办、定时、技能、网络与文件工具都在这一档",
        "文件只能读写应用私有目录，碰不到 /sdcard 的其它目录",
        "要操作别的应用、执行命令或改系统文件，再往下开一档",
    )
    TIER_ACCESSIBILITY -> listOf(
        if (state.accessibility) {
            "已连接，ui_* 系列工具可用"
        } else if (state.shellReady || state.rootReady) {
            "未连接。ui_* 会走 Shizuku / root 的 input、screencap 兜底，但打不了中文"
        } else {
            "未连接，且没有 Shizuku / root 兜底，ui_* 系列工具会被拒绝执行"
        },
    )
    TIER_SHELL -> listOf(
        if (state.shizukuInstalled) "Shizuku 已安装" else "未检测到 Shizuku",
        if (state.shizukuAlive) "服务正在运行" else "服务未运行，需先启动 Shizuku",
        if (state.shizukuGranted) "JAgent已获授权" else "JAgent未获授权",
    )
    TIER_ROOT -> listOfNotNull(
        when {
            !state.rootProbed -> "尚未检测"
            state.root -> "检测到 su 可用"
            else -> "未检测到 su"
        },
        "这一档要靠 KernelSU / Magisk 给 su 授权，没装就没有",
        if (state.rootProbed && rootCheckedAt > 0L) {
            "上次检测：${formatAgo(rootCheckedAt)}（结果已记住，下次打开自动复核）"
        } else {
            "检测一次即可，之后每次打开都会自动复核"
        },
    )
    else -> listOf("自动：按当前能用的最高档执行。")
}

/** 选中的那一档现在意味着什么；不可用时直接说清去下面哪张卡片点哪个按钮。 */
private fun tierSummary(preferred: String, state: CapabilityState): String = when (preferred) {
    TIER_NONE -> "已选标准档：只用应用自身权限，不需要任何授权。"
    TIER_ACCESSIBILITY -> if (state.accessibility) {
        "已选无障碍：ui_* 系列工具走无障碍服务。"
    } else {
        "无障碍还没开：先在下面「无障碍」卡片点「去开启」。"
    }
    TIER_SHELL -> if (state.shellReady) {
        "已选 Shizuku：shell 类操作走 ADB。"
    } else {
        "Shizuku 还没就绪：先在下面「Shizuku（ADB 级）」卡片点「${shizukuActionLabel(state)}」。"
    }
    TIER_ROOT -> if (state.rootReady) {
        "已选 Root：需要最高权限的操作走 su。"
    } else {
        "Root 还没就绪：先在下面「Root」卡片点「检测」，用 KernelSU / Magisk 给JAgent授权。"
    }
    else -> "自动：按当前已开启的最高档执行。点下面任意一档可以固定它。"
}

/** Shizuku 卡片的按钮文案，也是「先去哪开」那句话里引用的那一个：两处必须是同一个。 */
private fun shizukuActionLabel(state: CapabilityState): String = when {
    !state.shizukuInstalled -> "去安装"
    !state.shizukuGranted -> "请求授权"
    else -> "重新授权"
}

@Composable
private fun ExplainerRow(title: String, body: String) {
    Column(Modifier.padding(vertical = 6.dp)) {
        Text(title, style = SettingsStyle.sectionTitle)
        Text(
            text = body,
            style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CapabilityCard(
    title: String,
    icon: ImageVector,
    summary: String,
    granted: Boolean,
    lines: List<String>,
    actionLabel: String,
    onAction: () -> Unit,
    /** False for a tier with nothing to open (标准档): the button is shown, but inert. */
    actionEnabled: Boolean = true,
    /** 卡片底部的额外内容：目前只有悬浮窗那张卡片用它放自己的第二个开关。 */
    footer: (@Composable () -> Unit)? = null,
) {
    SuixingCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SoftIcon(
                icon = icon,
                tint = if (granted) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = SettingsStyle.cardTitle)
                Text(
                    text = summary,
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusPill(
                text = if (granted) "已就绪" else "未就绪",
                tone = if (granted) Tone.OK else Tone.WARN,
                icon = if (granted) com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_check) else null,
            )
        }
        Spacer(Modifier.height(8.dp))
        lines.forEach { line ->
            Row(Modifier.padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(5.dp)
                        .clip(CapabilityBarShape)
                        .background(MaterialTheme.colorScheme.outline),
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    text = line,
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        if (!actionEnabled) {
            SuixingOutlinedButton(
                onClick = {},
                enabled = false,
                modifier = Modifier.height(CapabilityButtonHeight),
                contentPadding = CapabilityCardButtonPadding,
            ) { Text(actionLabel) }
        } else if (granted) {
            SuixingOutlinedButton(
                onClick = onAction,
                modifier = Modifier.height(CapabilityButtonHeight),
                contentPadding = CapabilityCardButtonPadding,
            ) { Text(actionLabel) }
        } else {
            SuixingButton(
                onClick = onAction,
                modifier = Modifier.height(CapabilityButtonHeight),
                contentPadding = CapabilityCardButtonPadding,
            ) { Text(actionLabel) }
        }
        footer?.let {
            Spacer(Modifier.height(12.dp))
            SuixingHorizontalDivider()
            Spacer(Modifier.height(4.dp))
            it()
        }
    }
}

/**
 * 悬浮窗的第二个开关：运行时显示。
 *
 * 与抽屉那行分开写，因为两者问的不是同一件事：抽屉那一个是「常驻」（不在前台就一直在），
 * 这一个只在常驻关掉时才有话说 —— 不在前台且正在跑任务才出现，跑完自动收起。三句话必须一次
 * 说全，否则很容易被读成常驻的加强版。
 */
@Composable
private fun ConsoleRunningSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingRow(
        title = "运行时显示",
        subtitle = "不在前台时，只有正在跑任务才显示悬浮球，跑完自动收起。" +
            "常驻打开时球一直都在，不看这个开关；两个都关，后台完全不显示。前台一律不显示。",
        verticalPadding = 4.dp,
        control = { SettingsSwitch(checked = checked, onCheckedChange = onChange) },
    )
}

/** 屏幕常亮：只在 JAgent 前台时生效，切到后台由 MainActivity 清掉窗口标志。 */
@Composable
private fun KeepScreenOnSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingRow(
        title = "使用时保持屏幕常亮",
        subtitle = "在 JAgent 里操作时屏幕不自动熄灭；切到后台恢复系统息屏，回来按这个选择生效。" +
            "不改系统息屏时间，也不会阻止你主动锁屏。",
        verticalPadding = 4.dp,
        control = { SettingsSwitch(checked = checked, onCheckedChange = onChange) },
    )
}

/**
 * The store page for Shizuku, with the browser as the fallback for a device without a
 * market app. [CapabilityHub.openShizukuApp] launches the app itself and falls back to our
 * own app-details page — which is a dead end when Shizuku is not installed yet, so the
 * "not installed" case goes here instead.
 */
private fun openShizukuStore(context: Context): Boolean {
    val id = ShizukuManager.SHIZUKU_PACKAGE
    val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(market) }.isSuccess) return true
    val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$id"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(web) }.isSuccess
}

/** 「刚刚 / N 分钟前 / N 小时前 / N 天前」for the remembered root probe. */
private fun formatAgo(timestamp: Long): String {
    val delta = (System.currentTimeMillis() - timestamp).coerceAtLeast(0L)
    return when {
        delta < 60_000L -> "刚刚"
        delta < 3_600_000L -> "${delta / 60_000L} 分钟前"
        delta < 86_400_000L -> "${delta / 3_600_000L} 小时前"
        else -> "${delta / 86_400_000L} 天前"
    }
}

/** 本应用是否已豁免电池优化（「允许后台运行」）。 */
private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val power = context.getSystemService(PowerManager::class.java) ?: return false
    return power.isIgnoringBatteryOptimizations(context.packageName)
}

/**
 * 请求豁免电池优化。
 *
 * 优先用 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 直接弹系统确认框；个别 ROM 不认这个
 * action，就退回「电池优化设置列表」让用户自己找。返回是否成功打开了某个界面。
 */
private fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:" + context.packageName),
    )
    if (runCatching { context.startActivity(direct) }.isSuccess) return true
    return runCatching {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }.isSuccess
}

/**
 * 能力页真正依赖的设置子集（issue #68 P1-C）。
 *
 * 抽成小类型是**为了重组边界**：`AppSettings` 任何字段变化都会让这批子组件重组，
 * 而这一页只读这几个值。函数独立出来也便于断言"无关字段变化不改变投影"。
 */
internal data class CapabilityUiSettings(
    val preferredCapability: String = "",
    val floatingConsole: Boolean = false,
    val consoleWhileRunning: Boolean = true,
    val keepScreenOn: Boolean = false,
    val rootCheckedAt: Long = 0L,
)

internal fun capabilityUiSettings(settings: AppSettings): CapabilityUiSettings =
    CapabilityUiSettings(
        preferredCapability = settings.preferredCapability,
        floatingConsole = settings.floatingConsole,
        consoleWhileRunning = settings.consoleWhileRunning,
        keepScreenOn = settings.keepScreenOn,
        rootCheckedAt = settings.rootCheckedAt,
    )

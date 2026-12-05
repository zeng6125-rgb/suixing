package com.suixing.agent.ui.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.service.FloatConsoleService
import com.suixing.agent.ui.components.SectionCard
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingMotion
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.theme.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PermissionTopGapModifier = Modifier.height(8.dp)
private val PermissionHeaderGapModifier = Modifier.height(16.dp)
private val PermissionNoticeGapModifier = Modifier.height(10.dp)
private val PermissionCardActionGapModifier = Modifier.height(12.dp)
private val PermissionActionRowSpacing = Arrangement.spacedBy(5.dp)
private val PermissionCheckIconModifier = Modifier.size(14.dp)
private val PermissionButtonSizeSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 560f)

/**
 * 引导页第五页：权限与可选能力——按用户旅程解释「想做什么 → 需要什么 → 不开会怎样」。
 */
@Composable
fun PermissionPage(scroll: ScrollState) {
    val state by Core.capabilities.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var probing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    var overlayGranted by remember { mutableStateOf(FloatConsoleService.canDrawOverlays(context)) }
    val overlayLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { overlayGranted = FloatConsoleService.canDrawOverlays(context) }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { Core.capabilities.refresh() } }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = SettingsStyle.pageMargin),
    ) {
        Spacer(PermissionTopGapModifier)
        OnboardingPageHeader(
            icon = suixingIcon(R.drawable.ic_shield_user),
            eyebrow = "可选能力",
            title = "让它能替你做事",
            subtitle = "聊天只需一个 Key。下面这些用于操作屏幕或执行命令，每一项都能以后按需再开。",
            modifier = Modifier.onboardingStaggeredEnter(0),
        )
        Spacer(PermissionHeaderGapModifier)

        PermissionCard(
            icon = suixingIcon(R.drawable.ic_pointer),
            want = "想让它看着屏幕动手",
            need = "无障碍服务：读屏、点按钮、滑动、打字与截图",
            without = "不开就只保留对话——它看不见屏幕，也不会点任何按钮。",
            granted = state.accessibility,
            actionLabel = if (state.accessibility) "已开启" else "去开启",
            actionEnabled = !state.accessibility,
            onAction = { Core.capabilities.openAccessibilitySettings() },
            modifier = Modifier.onboardingStaggeredEnter(1),
        )

        PermissionCard(
            icon = suixingIcon(R.drawable.ic_terminal),
            want = "想让它执行命令、管别的应用",
            need = "Shizuku：免 Root 调用 adb 能力（shell / input / 应用目录）",
            without = "不开它就只在应用自己的工作目录里活动，碰不到其它应用。",
            granted = state.shellReady,
            actionLabel = if (state.shellReady) "已就绪" else "去开启",
            actionEnabled = !state.shellReady,
            onAction = {
                when {
                    !state.shizukuInstalled -> notice =
                        "本机没装 Shizuku。先装好（包名 moe.shizuku.privileged.api），再回来看这一项。"
                    Core.capabilities.requestShizuku() -> notice = null
                    else -> {
                        Core.capabilities.openShizukuApp()
                        notice = "Shizuku 服务没在跑，已为你打开它的应用：在里面启动服务，再回来点一次「去开启」。"
                    }
                }
            },
            modifier = Modifier.onboardingStaggeredEnter(2),
        )

        PermissionCard(
            icon = suixingIcon(R.drawable.ic_shield_user),
            want = "想让它碰系统文件",
            need = "Root：系统级读写与完整环境能力",
            without = "不开照样能用——只是它到不了受限的系统目录。",
            granted = state.rootReady,
            actionLabel = if (state.rootReady) "已就绪" else "检测",
            actionEnabled = !probing,
            onAction = {
                scope.launch {
                    probing = true
                    Core.capabilities.probeRoot()
                    probing = false
                }
            },
            modifier = Modifier.onboardingStaggeredEnter(3),
        )

        PermissionCard(
            icon = suixingIcon(R.drawable.ic_picture_in_picture_2),
            want = "想在任务运行时随时叫停、插话",
            need = "悬浮窗：在屏幕上保持一个迷你控制台球",
            without = "不开就没有悬浮控制台——需要切回应用查看与中断任务。",
            granted = overlayGranted,
            actionLabel = if (overlayGranted) "已授权" else "去授权",
            actionEnabled = !overlayGranted,
            onAction = {
                overlayLauncher.launch(FloatConsoleService.overlayPermissionIntent(context))
            },
            modifier = Modifier.onboardingStaggeredEnter(4),
        )

        OnboardingRevealPanel(visible = notice != null) {
            Column {
                OnboardingNoticeBanner(
                    text = notice.orEmpty(),
                    info = true,
                )
                Spacer(PermissionNoticeGapModifier)
            }
        }

        Text(
            text = "这些开关与执行档位（仅应用内 / 无障碍 / Shizuku / Root）随时都能在「设置 → 权限」里调整。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(PermissionHeaderGapModifier)
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    want: String,
    need: String,
    without: String,
    granted: Boolean,
    actionLabel: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(
        title = want,
        icon = icon,
        subtitle = need,
        modifier = modifier,
    ) {
        Text(
            text = without,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(PermissionCardActionGapModifier)
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(
                targetState = granted,
                transitionSpec = { SuixingMotion.IconSwapTransition },
                label = "permission-status",
            ) { isGranted ->
                StatusPill(
                    text = if (isGranted) "已就绪" else "未开启",
                    tone = if (isGranted) Tone.OK else Tone.OFF,
                )
            }
            Spacer(Modifier.weight(1f))
            SuixingOutlinedButton(
                enabled = actionEnabled,
                onClick = onAction,
                modifier = Modifier.animateContentSize(animationSpec = PermissionButtonSizeSpec),
            ) {
                AnimatedContent(
                    targetState = Pair(granted, actionLabel),
                    transitionSpec = { SuixingMotion.IconSwapTransition },
                    label = "permission-action",
                ) { (isGranted, label) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = PermissionActionRowSpacing,
                    ) {
                        if (isGranted) {
                            Icon(
                                imageVector = suixingIcon(R.drawable.ic_check),
                                contentDescription = null,
                                modifier = PermissionCheckIconModifier,
                            )
                        }
                        Text(label)
                    }
                }
            }
        }
    }
    Spacer(PermissionNoticeGapModifier)
}

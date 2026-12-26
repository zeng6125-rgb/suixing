package com.suixing.agent.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.data.AppLinks
import com.suixing.agent.data.AppUpdateCoordinator
import com.suixing.agent.data.AppUpdateDownloadState
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.RowChevron
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.settingsPagePadding
import com.suixing.agent.ui.theme.Tone
import kotlin.math.roundToInt

/**
 * 关于：版本、这个应用是什么、密钥放在哪、以及用到的开源件与参考项目。
 *
 * 单独一页而不是塞在数据页末尾：这些是「读一次就够」的说明文字，和数据页那些
 * 「点进去要动手」的入口不是一回事。图标许可声明按 ISC 的要求必须留在应用里，
 * 这一页就是它唯一的出处。
 */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { AppUpdateCoordinator.ensureInitialized(context) }
    val updateState by AppUpdateCoordinator.state.collectAsStateWithLifecycle()
    val version = updateState.currentVersion.ifBlank { "?" }
    val checking = updateState.checking
    val download = updateState.download
    val availableUpdate = updateState.availableUpdate

    val scrollState = rememberScrollState()
    val isScrolledProvider = remember(scrollState) { { scrollState.canScrollBackward } }
    PageBackdropScaffold(
        title = "关于",
        onBack = onBack,
        isContentScrolledProvider = isScrolledProvider,
    ) { contentModifier, topPadding ->
        Column(
            modifier = contentModifier
                .then(AboutScrollModifier)
                .verticalScroll(scrollState)
                .padding(settingsPagePadding(topPadding)),
            verticalArrangement = AboutListSpacing,
        ) {
            SuixingCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 与桌面图标同一张脸（圆形版同一张品牌位图）。
                    com.suixing.agent.ui.components.SuixingMark(size = 44.dp, animateIdle = true)
                    Spacer(AboutHeaderIconGap)
                    Column(Modifier.weight(1f)) {
                        Text("JAgent", style = SettingsStyle.cardTitle)
                        Text(
                            text = "v$version",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(AboutSectionGap)
                Text(
                    text = "纯本地手机端 AI Agent：支持多轮对话、屏幕理解与 UI 自动化、文件读写、交互终端与实验性 SSH，并可通过插件、技能与 MCP 自由扩展。",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 横向内边距从卡片挪到行里：涟漪可铺满卡片宽度，文字仍在 16dp 缩进处。
            SuixingCard(contentPadding = AboutLinksCardPadding) {
                val onCheckUpdates = remember(context) {
                    {
                        val current = AppUpdateCoordinator.state.value
                        if (current.download is AppUpdateDownloadState.Downloading ||
                            current.download is AppUpdateDownloadState.ReadyToInstall
                        ) {
                            AppUpdateCoordinator.openDialogIfUpdateAvailable()
                        } else {
                            AppUpdateCoordinator.checkNow(context)
                        }
                    }
                }
                val updateSubtitle = when {
                    checking -> "正在查询最新正式版本…"
                    download is AppUpdateDownloadState.Downloading -> {
                        val pct = download.fraction?.let { "（${(it * 100f).roundToInt()}%）" }.orEmpty()
                        "正在下载新版本$pct，点击查看进度"
                    }
                    download is AppUpdateDownloadState.ReadyToInstall ->
                        "新版本 ${download.version} 已下载完成，点击安装"
                    availableUpdate != null ->
                        "发现新版本 ${availableUpdate.version}，点击查看与更新"
                    else -> "查看最新正式版本与更新说明"
                }
                val updateControl = when {
                    checking || download is AppUpdateDownloadState.Downloading -> AboutCheckControl
                    availableUpdate != null || download is AppUpdateDownloadState.ReadyToInstall -> AboutUpdateBadgeControl
                    else -> AboutChevronControl
                }
                SettingRow(
                    title = "检查更新",
                    subtitle = updateSubtitle,
                    onClick = onCheckUpdates,
                    shape = MaterialTheme.shapes.large,
                    contentPadding = AboutRowHorizontalPadding,
                    control = updateControl,
                )
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                val onToggleAutoCheck = remember(context) {
                    { enabled: Boolean -> AppUpdateCoordinator.setAutoCheckEnabled(context, enabled) }
                }
                val autoCheckSubtitle = updateState.ignoredVersion?.let { ignored ->
                    "已忽略 $ignored，下次新版本将自动提醒"
                } ?: "启动应用时自动检查 GitHub 正式版本"
                SettingRow(
                    title = "自动检查更新",
                    subtitle = autoCheckSubtitle,
                    onClick = { onToggleAutoCheck(!updateState.autoCheckEnabled) },
                    shape = MaterialTheme.shapes.large,
                    contentPadding = AboutRowHorizontalPadding,
                    control = {
                        SettingsSwitch(
                            checked = updateState.autoCheckEnabled,
                            onCheckedChange = onToggleAutoCheck,
                        )
                    },
                )
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink("问题反馈", "填写复现步骤，提交前可自行检查内容", AppLinks.feedback(version))
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink("源代码仓库", "源码、构建说明与项目文档", AppLinks.REPOSITORY)
            }

            SuixingCard {
                Text("隐私", style = SettingsStyle.cardTitle)
                Spacer(AboutParagraphGap)
                Text(
                    text = "回答由你自己配置的模型服务提供；对话、记忆与密钥都只留在这台手机上。",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(AboutParagraphGap)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_badge_check),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = AboutBadgeIconModifier,
                    )
                    Spacer(AboutBadgeGap)
                    Text(
                        text = "API Key 只保存在本机应用私有目录，不会上传到任何第三方服务。",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 说明文字保留 16dp 缩进；下面的链接行铺满卡片，涟漪不再停在左右内边距里。
            SuixingCard(contentPadding = AboutCardVerticalPadding) {
                Text(
                    "许可协议与致谢",
                    style = SettingsStyle.cardTitle,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutParagraphGap)
                Text(
                    text = "自有代码：MITNC-1.0（MIT + NO CLAUDE License，Source-Available）\n" +
                        "图标：Lucide（ISC License） · lobe-icons（MIT License）",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutSectionFooterGap)
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink(
                    title = "许可协议原文（MITNC-1.0）",
                    subtitle = "LicenseRef-MITNC-1.0 · 查看完整条款",
                    url = "${AppLinks.REPOSITORY}/blob/main/LICENSE",
                )
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink(
                    title = "Aether 扶摇",
                    subtitle = "配色与排版的参考",
                    url = "https://github.com/Zhou-Shilin/Aether",
                )
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink(
                    title = "Operit",
                    subtitle = "能力清单与交互约定的参考",
                    url = "https://github.com/AAswordman/Operit",
                )
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink(
                    title = "Model Context Protocol",
                    subtitle = "MCP 协议规范",
                    url = "https://modelcontextprotocol.io/",
                )
            }

            // 随包分发的 GPL 组件（自带 shell）。GPL 要求分发二进制时给出对应源码的获取途径，
            // 这一页就是那个"书面承诺"的落点：组件、版本、许可、以及**本应用的源码仓库**
            // （仓库里 app/src/main/jniLibs/arm64-v8a/ 下的两个文件就是这两个二进制的原样拷贝，
            // 上游源码与构建方式一并写在下面）。
            SuixingCard(contentPadding = AboutCardVerticalPadding) {
                Text(
                    text = "随包分发的开源组件（GPL）",
                    style = SettingsStyle.cardTitle,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutParagraphGap)
                Text(
                    text = "为了在手机上有一个完整的 shell，本应用自带两个静态编译的 AArch64 二进制" +
                        "（随 APK 分发，不是下载的）：",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutParagraphGap)
                Text(
                    text = "· bash 5.3 —— GPL-3.0-or-later（来自 Debian bash-static）\n" +
                        "· BusyBox 1.38.0 —— GPL-2.0-only（来自 Debian busybox-static）",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutParagraphGap)
                Text(
                    text = "对应源码：https://salsa.debian.org/debian/bash 与 " +
                        "https://salsa.debian.org/debian/busybox（或任一 Debian 镜像的 " +
                        "bash-static / busybox-static 源码包）。如需书面提供源码，按仓库里的 " +
                        "issue 或邮件索取即可。",
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = AboutHorizontalTextModifier,
                )
                Spacer(AboutSectionFooterGap)
                SuixingHorizontalDivider(modifier = AboutDividerModifier)
                AboutLink(
                    title = "构建说明与文档",
                    subtitle = "如何从源码自己编译出这个应用",
                    url = "https://github.com/zeng6125-rgb/suixing#readme",
                )
            }

        }
    }
}

private val AboutScrollModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val AboutListSpacing = Arrangement.spacedBy(10.dp)
private val AboutHeaderIconGap = Modifier.width(12.dp)
private val AboutSectionGap = Modifier.height(12.dp)
private val AboutParagraphGap = Modifier.height(8.dp)
private val AboutSectionFooterGap = Modifier.height(10.dp)
private val AboutBadgeGap = Modifier.width(8.dp)
private val AboutLinksCardPadding = PaddingValues(vertical = 4.dp)
private val AboutCardVerticalPadding = PaddingValues(top = SettingsStyle.CardPadding, bottom = 4.dp)
private val AboutRowHorizontalPadding = PaddingValues(horizontal = SettingsStyle.CardPadding)
private val AboutHorizontalTextModifier = Modifier.padding(horizontal = SettingsStyle.CardPadding)
private val AboutDividerModifier = Modifier.padding(horizontal = SettingsStyle.CardPadding)
private val AboutBadgeIconModifier = Modifier.size(15.dp)
private val AboutCheckControl: @Composable () -> Unit = {
    SuixingCircularProgressIndicator(size = 18.dp, strokeWidth = 2.dp)
}
private val AboutUpdateBadgeControl: @Composable () -> Unit = {
    StatusPill(text = "有更新", tone = Tone.INFO)
}
private val AboutChevronControl: @Composable () -> Unit = { RowChevron() }

/** 一行外链：点开交给系统浏览器，打不开就明说。 */
@Composable
private fun AboutLink(title: String, subtitle: String, url: String) {
    val context = LocalContext.current
    val onOpen = remember(context, url) { { openExternalReleaseUrl(context, url) } }
    // 行本身只有一份实现（Common.SettingRow）：几何、字号、行高都在那里。
    SettingRow(
        title = title,
        subtitle = subtitle,
        onClick = onOpen,
        shape = MaterialTheme.shapes.large,
        contentPadding = AboutRowHorizontalPadding,
        control = AboutChevronControl,
    )
}

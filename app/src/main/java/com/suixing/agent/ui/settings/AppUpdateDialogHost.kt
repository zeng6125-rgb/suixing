package com.suixing.agent.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.data.AppUpdateCoordinator
import com.suixing.agent.data.AppUpdateDownloadState
import com.suixing.agent.data.AppUpdateState
import com.suixing.agent.data.formatUpdateBytes
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingLinearProgressIndicator
import com.suixing.agent.ui.components.SuixingTextButton
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val STARTUP_UPDATE_CHECK_DELAY_MS = 2_500L

/**
 * Global host mounted at the app shell level so startup auto-checks and manual checks from
 * [AboutScreen] share one update dialog, download progress bar, and install permission flow.
 */
@Composable
internal fun AppUpdateHost(onboardingVisible: Boolean) {
    val context = LocalContext.current
    val onboardingNow by rememberUpdatedState(onboardingVisible)
    LaunchedEffect(onboardingVisible) {
        AppUpdateCoordinator.ensureInitialized(context)
        if (!onboardingVisible) {
            delay(STARTUP_UPDATE_CHECK_DELAY_MS)
            AppUpdateCoordinator.maybeAutoCheck(context)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, context) {
        var sawInitialStart = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                if (!sawInitialStart) {
                    sawInitialStart = true
                } else if (!onboardingNow) {
                    AppUpdateCoordinator.maybeAutoCheck(context)
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val state by AppUpdateCoordinator.state.collectAsStateWithLifecycle()
    if (state.dialogVisible) {
        AppUpdateDialog(state = state)
    }
}

@Composable
private fun AppUpdateDialog(state: AppUpdateState) {
    val context = LocalContext.current
    var pendingInstallPath by remember { mutableStateOf<String?>(null) }
    var autoLaunchedPath by remember { mutableStateOf<String?>(null) }

    fun installOrRequestPermission(filePath: String) {
        if (AppUpdateCoordinator.canRequestPackageInstalls(context)) {
            if (!AppUpdateCoordinator.launchApkInstaller(context, filePath)) {
                Toast.makeText(context, "无法拉起系统安装器，请前往发布页手动安装", Toast.LENGTH_SHORT).show()
            }
        } else {
            pendingInstallPath = filePath
            try {
                context.startActivity(AppUpdateCoordinator.unknownSourcesSettingsIntent(context))
            } catch (_: Throwable) {
                Toast.makeText(context, "请在系统设置中允许 JAgent 安装应用", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val path = pendingInstallPath
        pendingInstallPath = null
        if (path != null && AppUpdateCoordinator.canRequestPackageInstalls(context)) {
            if (!AppUpdateCoordinator.launchApkInstaller(context, path)) {
                Toast.makeText(context, "无法拉起系统安装器，请前往发布页手动安装", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun requestInstallWithLauncher(filePath: String) {
        if (AppUpdateCoordinator.canRequestPackageInstalls(context)) {
            if (!AppUpdateCoordinator.launchApkInstaller(context, filePath)) {
                Toast.makeText(context, "无法拉起系统安装器，请前往发布页手动安装", Toast.LENGTH_SHORT).show()
            }
        } else {
            pendingInstallPath = filePath
            try {
                installPermissionLauncher.launch(AppUpdateCoordinator.unknownSourcesSettingsIntent(context))
            } catch (_: Throwable) {
                installOrRequestPermission(filePath)
            }
        }
    }

    val download = state.download
    LaunchedEffect(download) {
        if (download is AppUpdateDownloadState.ReadyToInstall && autoLaunchedPath != download.filePath) {
            autoLaunchedPath = download.filePath
            if (AppUpdateCoordinator.canRequestPackageInstalls(context)) {
                AppUpdateCoordinator.launchApkInstaller(context, download.filePath)
            }
        }
    }

    val update = state.availableUpdate
    val latest = state.latestRelease
    val selectedAsset = state.selectedAsset
    val titleText = when (download) {
        is AppUpdateDownloadState.Downloading -> "正在下载更新"
        is AppUpdateDownloadState.ReadyToInstall -> "安装包已就绪"
        else -> if (update != null) "发现新版本 ${update.version}" else "检查更新"
    }

    SuixingDialog(
        onDismissRequest = { AppUpdateCoordinator.dismissDialog() },
        title = { Text(titleText) },
        text = {
            Column(
                modifier = UpdateDialogScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = UpdateDialogSpacing,
            ) {
                if (state.message.isNotBlank()) {
                    Text(state.message, style = SettingsStyle.body)
                }
                if (update != null && selectedAsset != null) {
                    val sizeLabel = if (selectedAsset.sizeBytes > 0L) {
                        " · ${formatUpdateBytes(selectedAsset.sizeBytes)}"
                    } else {
                        ""
                    }
                    Text(
                        text = "适配安装包：${selectedAsset.name}$sizeLabel",
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                when (download) {
                    is AppUpdateDownloadState.Downloading -> {
                        val fraction = download.fraction
                        val progressLabel = if (fraction != null) {
                            val pct = (fraction * 100f).roundToInt()
                            "${formatUpdateBytes(download.downloadedBytes)} / ${formatUpdateBytes(download.totalBytes)}（$pct%）"
                        } else {
                            "已下载 ${formatUpdateBytes(download.downloadedBytes)}"
                        }
                        SuixingLinearProgressIndicator(
                            progress = fraction?.let { value -> { value } },
                            modifier = UpdateProgressBarModifier,
                        )
                        Text(
                            text = progressLabel,
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is AppUpdateDownloadState.ReadyToInstall -> {
                        val canInstall = AppUpdateCoordinator.canRequestPackageInstalls(context)
                        Text(
                            text = if (canInstall) {
                                "已下载 ${download.fileName}，点击下方按钮立即拉起系统安装器。"
                            } else {
                                "已下载 ${download.fileName}。首次应用内更新需要先授予「安装未知应用」权限，授权后将自动继续安装。"
                            },
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is AppUpdateDownloadState.Failed -> {
                        Text(
                            text = "下载失败：${download.message}",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    AppUpdateDownloadState.Idle -> Unit
                }

                if (update != null && update.notes.isNotBlank()) {
                    val headingColor = MaterialTheme.colorScheme.onSurface
                    val bodyColor = MaterialTheme.colorScheme.onSurfaceVariant
                    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
                    val formattedNotes = remember(update.notes, headingColor, bodyColor, codeBg) {
                        formatReleaseNotesAnnotated(update.notes.take(3000), headingColor, bodyColor, codeBg)
                    }
                    Text(
                        text = formattedNotes,
                        style = SettingsStyle.description,
                        color = bodyColor,
                    )
                }

                if (update != null && download !is AppUpdateDownloadState.Downloading) {
                    Row(
                        modifier = UpdateSecondaryRowModifier,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SuixingTextButton(onClick = { AppUpdateCoordinator.ignoreCurrentUpdate(context) }) {
                            Text("忽略此版本")
                        }
                        Spacer(Modifier.weight(1f))
                        if (selectedAsset != null) {
                            SuixingTextButton(onClick = { openExternalReleaseUrl(context, update.url) }) {
                                Text("发布页")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { dialog ->
            when (download) {
                is AppUpdateDownloadState.Downloading -> {
                    SuixingTextButton(onClick = { dialog.closeThen { AppUpdateCoordinator.dismissDialog() } }) {
                        Text("后台下载")
                    }
                }

                is AppUpdateDownloadState.ReadyToInstall -> {
                    val canInstall = AppUpdateCoordinator.canRequestPackageInstalls(context)
                    SuixingTextButton(onClick = { requestInstallWithLauncher(download.filePath) }) {
                        Text(if (canInstall) "立即安装" else "授权并安装")
                    }
                }

                else -> {
                    when {
                        update != null && selectedAsset != null -> {
                            SuixingTextButton(onClick = { AppUpdateCoordinator.startDownload(context) }) {
                                Text(if (download is AppUpdateDownloadState.Failed) "重试下载" else "立即更新")
                            }
                        }

                        update != null -> {
                            SuixingTextButton(onClick = {
                                dialog.closeThen {
                                    AppUpdateCoordinator.dismissDialog()
                                    openExternalReleaseUrl(context, update.url)
                                }
                            }) {
                                Text("前往下载")
                            }
                        }

                        latest != null -> {
                            SuixingTextButton(onClick = {
                                dialog.closeThen {
                                    AppUpdateCoordinator.dismissDialog()
                                    openExternalReleaseUrl(context, latest.url)
                                }
                            }) {
                                Text("查看发布页")
                            }
                        }

                        else -> {
                            SuixingTextButton(onClick = { dialog.closeThen { AppUpdateCoordinator.dismissDialog() } }) {
                                Text("知道了")
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { dialog ->
            when (download) {
                is AppUpdateDownloadState.Downloading -> {
                    SuixingTextButton(onClick = {
                        dialog.closeThen {
                            AppUpdateCoordinator.cancelDownload()
                            AppUpdateCoordinator.dismissDialog()
                        }
                    }) {
                        Text("取消下载")
                    }
                }

                is AppUpdateDownloadState.ReadyToInstall -> {
                    SuixingTextButton(onClick = { dialog.closeThen { AppUpdateCoordinator.dismissDialog() } }) {
                        Text("稍后")
                    }
                }

                else -> {
                    if (latest != null) {
                        SuixingTextButton(onClick = { dialog.closeThen { AppUpdateCoordinator.dismissDialog() } }) {
                            Text(if (update != null) "稍后" else "关闭")
                        }
                    }
                }
            }
        },
    )
}

internal fun openExternalReleaseUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: Throwable) {
        Toast.makeText(context, "打不开链接：设备上没有可用的浏览器", Toast.LENGTH_SHORT).show()
    }
}

internal fun formatReleaseNotesPlain(raw: String): String =
    parseReleaseNoteLines(raw).joinToString("\n") { line ->
        val body = stripInlineMarkdown(line.content)
        if (line.bullet) "• $body" else body
    }

internal data class ReleaseNoteLine(
    val content: String,
    val isHeading: Boolean = false,
    val bullet: Boolean = false,
    val blank: Boolean = false,
)

internal fun parseReleaseNoteLines(raw: String): List<ReleaseNoteLine> {
    val result = ArrayList<ReleaseNoteLine>()
    var previousBlank = true
    for (rawLine in raw.replace("\r\n", "\n").split('\n')) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed == "---" || trimmed == "***" || trimmed == "___") {
            if (!previousBlank) {
                result += ReleaseNoteLine("", blank = true)
                previousBlank = true
            }
            continue
        }
        previousBlank = false
        var hashCount = 0
        while (hashCount < trimmed.length && trimmed[hashCount] == '#') hashCount++
        if (hashCount in 1..6 && (hashCount == trimmed.length || trimmed[hashCount] == ' ')) {
            val title = trimmed.substring(hashCount).trim()
            if (title.isNotEmpty()) {
                result += ReleaseNoteLine(title, isHeading = true)
            }
            continue
        }
        if ((trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")) && trimmed.length > 2) {
            result += ReleaseNoteLine(trimmed.substring(2).trim(), bullet = true)
            continue
        }
        result += ReleaseNoteLine(trimmed)
    }
    while (result.isNotEmpty() && result.last().blank) result.removeAt(result.lastIndex)
    return result
}

private fun stripInlineMarkdown(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    val n = text.length
    while (i < n) {
        when {
            text.startsWith("**", i) -> {
                val close = text.indexOf("**", i + 2)
                if (close > i + 2) {
                    out.append(text, i + 2, close)
                    i = close + 2
                } else {
                    i += 2
                }
            }
            text[i] == '`' -> {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    out.append(text, i + 1, close)
                    i = close + 1
                } else {
                    i++
                }
            }
            text[i] == '[' -> {
                val mid = text.indexOf("](", i + 1)
                val end = if (mid > i + 1) text.indexOf(')', mid + 2) else -1
                if (end > mid + 2) {
                    out.append(text, i + 1, mid)
                    i = end + 1
                } else {
                    out.append('[')
                    i++
                }
            }
            else -> {
                out.append(text[i])
                i++
            }
        }
    }
    return out.toString()
}

private fun formatReleaseNotesAnnotated(
    raw: String,
    headingColor: Color,
    bodyColor: Color,
    codeBg: Color,
): AnnotatedString = buildAnnotatedString {
    val lines = parseReleaseNoteLines(raw)
    val headingStyle = SpanStyle(fontWeight = FontWeight.SemiBold, color = headingColor)
    val boldStyle = SpanStyle(fontWeight = FontWeight.SemiBold, color = headingColor)
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg, color = headingColor)
    lines.forEachIndexed { index, line ->
        if (index > 0) append('\n')
        if (line.blank) return@forEachIndexed
        if (line.isHeading) {
            withStyle(headingStyle) { append(stripInlineMarkdown(line.content)) }
        } else {
            if (line.bullet) {
                withStyle(SpanStyle(color = bodyColor)) { append("• ") }
            }
            appendInlineMarkdown(line.content, boldStyle, codeStyle)
        }
    }
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    text: String,
    boldStyle: SpanStyle,
    codeStyle: SpanStyle,
) {
    var i = 0
    val n = text.length
    while (i < n) {
        when {
            text.startsWith("**", i) -> {
                val close = text.indexOf("**", i + 2)
                if (close > i + 2) {
                    withStyle(boldStyle) { append(text.substring(i + 2, close)) }
                    i = close + 2
                } else {
                    i += 2
                }
            }
            text[i] == '`' -> {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    withStyle(codeStyle) { append(text.substring(i + 1, close)) }
                    i = close + 1
                } else {
                    i++
                }
            }
            text[i] == '[' -> {
                val mid = text.indexOf("](", i + 1)
                val end = if (mid > i + 1) text.indexOf(')', mid + 2) else -1
                if (end > mid + 2) {
                    append(text.substring(i + 1, mid))
                    i = end + 1
                } else {
                    append('[')
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}

private val UpdateDialogScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 380.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val UpdateDialogSpacing = Arrangement.spacedBy(10.dp)
private val UpdateProgressBarModifier = Modifier.fillMaxWidth()
private val UpdateSecondaryRowModifier = Modifier.fillMaxWidth()

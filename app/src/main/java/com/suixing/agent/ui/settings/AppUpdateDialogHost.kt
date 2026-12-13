package com.suixing.agent.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import com.suixing.agent.data.ReleaseAsset
import com.suixing.agent.data.ReleaseInfo
import com.suixing.agent.data.formatUpdateBytes
import com.suixing.agent.data.formatUpdateSpeed
import com.suixing.agent.ui.components.LocalDialogSecondaryAction
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingLinearProgressIndicator
import com.suixing.agent.ui.components.SuixingTextButton
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val STARTUP_UPDATE_CHECK_DELAY_MS = 2_500L
private val UpdateNotesCardShape = RoundedCornerShape(12.dp)

private enum class UpdateDownloadPhase { IDLE, DOWNLOADING, READY, FAILED }

@Immutable
private data class UpdateDialogChrome(
    val message: String,
    val availableUpdate: ReleaseInfo?,
    val latestRelease: ReleaseInfo?,
    val selectedAsset: ReleaseAsset?,
    val phase: UpdateDownloadPhase,
    val readyFilePath: String? = null,
    val readyFileName: String? = null,
    val failedMessage: String? = null,
)

private fun AppUpdateState.toDialogChrome(): UpdateDialogChrome {
    val dl = download
    return UpdateDialogChrome(
        message = message,
        availableUpdate = availableUpdate,
        latestRelease = latestRelease,
        selectedAsset = selectedAsset,
        phase = when (dl) {
            AppUpdateDownloadState.Idle -> UpdateDownloadPhase.IDLE
            is AppUpdateDownloadState.Downloading -> UpdateDownloadPhase.DOWNLOADING
            is AppUpdateDownloadState.ReadyToInstall -> UpdateDownloadPhase.READY
            is AppUpdateDownloadState.Failed -> UpdateDownloadPhase.FAILED
        },
        readyFilePath = (dl as? AppUpdateDownloadState.ReadyToInstall)?.filePath,
        readyFileName = (dl as? AppUpdateDownloadState.ReadyToInstall)?.fileName,
        failedMessage = (dl as? AppUpdateDownloadState.Failed)?.message,
    )
}

/**
 * Global host mounted at the app shell level. Observes ONLY `dialogVisible` so background checks
 * and background downloads never recompose the shell when the dialog is closed.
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
    val dialogVisible by remember {
        AppUpdateCoordinator.state
            .map { it.dialogVisible }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    if (dialogVisible) {
        AppUpdateDialog()
    }
}

@Composable
private fun AppUpdateDialog() {
    val context = LocalContext.current
    val chrome by remember {
        AppUpdateCoordinator.state
            .map { it.toDialogChrome() }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember { AppUpdateCoordinator.state.value.toDialogChrome() })

    var pendingInstallPath by remember { mutableStateOf<String?>(null) }
    var autoLaunchedPath by remember { mutableStateOf<String?>(null) }
    var permissionTick by remember { mutableIntStateOf(0) }

    // Offload PackageManager Binder IPC to IO so opening/recomposing the dialog never blocks Main.
    val canInstall by produceState(initialValue = true, context, permissionTick, chrome.phase) {
        if (chrome.phase == UpdateDownloadPhase.READY) {
            value = withContext(Dispatchers.IO) {
                AppUpdateCoordinator.canRequestPackageInstalls(context)
            }
        }
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        permissionTick++
        val path = pendingInstallPath
        pendingInstallPath = null
        if (path != null && AppUpdateCoordinator.canRequestPackageInstalls(context)) {
            if (!AppUpdateCoordinator.launchApkInstaller(context, path)) {
                Toast.makeText(context, "无法拉起系统安装器，请前往发布页手动安装", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val requestInstall = remember(context, installPermissionLauncher) {
        { filePath: String ->
            if (AppUpdateCoordinator.canRequestPackageInstalls(context)) {
                if (!AppUpdateCoordinator.launchApkInstaller(context, filePath)) {
                    Toast.makeText(context, "无法拉起系统安装器，请前往发布页手动安装", Toast.LENGTH_SHORT).show()
                }
            } else {
                pendingInstallPath = filePath
                try {
                    installPermissionLauncher.launch(AppUpdateCoordinator.unknownSourcesSettingsIntent(context))
                } catch (_: Throwable) {
                    try {
                        context.startActivity(AppUpdateCoordinator.unknownSourcesSettingsIntent(context))
                    } catch (_: Throwable) {
                        Toast.makeText(context, "请在系统设置中允许 JAgent 安装应用", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    val readyPath = chrome.readyFilePath
    LaunchedEffect(chrome.phase, readyPath) {
        if (chrome.phase == UpdateDownloadPhase.READY && readyPath != null && autoLaunchedPath != readyPath) {
            autoLaunchedPath = readyPath
            val allowed = withContext(Dispatchers.IO) {
                AppUpdateCoordinator.canRequestPackageInstalls(context)
            }
            if (allowed) {
                AppUpdateCoordinator.launchApkInstaller(context, readyPath)
            }
        }
    }

    val update = chrome.availableUpdate
    val latest = chrome.latestRelease
    val selectedAsset = chrome.selectedAsset
    val titleText = when (chrome.phase) {
        UpdateDownloadPhase.DOWNLOADING -> "正在下载更新"
        UpdateDownloadPhase.READY -> "安装包已就绪"
        else -> if (update != null) "发现新版本 ${update.version}" else "检查更新"
    }
    val onDismissDialog = remember { { AppUpdateCoordinator.dismissDialog() } }
    val onIgnoreUpdate = remember(context) { { AppUpdateCoordinator.ignoreCurrentUpdate(context) } }
    val onStartDownload = remember(context) { { AppUpdateCoordinator.startDownload(context) } }

    SuixingDialog(
        onDismissRequest = onDismissDialog,
        title = { Text(titleText) },
        text = {
            Column(
                modifier = UpdateDialogScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = UpdateDialogSpacing,
            ) {
                val bodyInk = LocalContentColor.current
                val headingInk = MaterialTheme.colorScheme.onSurface
                if (chrome.message.isNotBlank()) {
                    Text(chrome.message, color = headingInk)
                }
                if (update != null && selectedAsset != null) {
                    val assetLabel = remember(selectedAsset) {
                        val sizeLabel = if (selectedAsset.sizeBytes > 0L) {
                            " · ${formatUpdateBytes(selectedAsset.sizeBytes)}"
                        } else {
                            ""
                        }
                        "适配安装包：${selectedAsset.name}$sizeLabel"
                    }
                    Text(
                        text = assetLabel,
                        style = SettingsStyle.description,
                        color = bodyInk,
                    )
                }

                when (chrome.phase) {
                    UpdateDownloadPhase.DOWNLOADING -> AppUpdateDownloadProgress()

                    UpdateDownloadPhase.READY -> {
                        val fileName = chrome.readyFileName.orEmpty()
                        Text(
                            text = if (canInstall) {
                                "已下载 $fileName，点击下方按钮立即拉起系统安装器。"
                            } else {
                                "已下载 $fileName。首次应用内更新需要先授予「安装未知应用」权限，授权后将自动继续安装。"
                            },
                            style = SettingsStyle.description,
                            color = bodyInk,
                        )
                    }

                    UpdateDownloadPhase.FAILED -> {
                        Text(
                            text = "下载失败：${chrome.failedMessage.orEmpty()}",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    UpdateDownloadPhase.IDLE -> Unit
                }

                if (update != null && update.notes.isNotBlank()) {
                    val notesContainerColor = headingInk.copy(alpha = 0.045f)
                    val codeBg = headingInk.copy(alpha = 0.08f)
                    val formattedNotes = remember(update.notes, headingInk, bodyInk, codeBg) {
                        formatReleaseNotesAnnotated(update.notes.take(3000), headingInk, bodyInk, codeBg)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(notesContainerColor, UpdateNotesCardShape)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = formattedNotes,
                            style = SettingsStyle.description,
                            color = bodyInk,
                        )
                    }
                }

                if (update != null && chrome.phase != UpdateDownloadPhase.DOWNLOADING) {
                    val onOpenRelease = remember(context, update.url) {
                        { openExternalReleaseUrl(context, update.url) }
                    }
                    CompositionLocalProvider(LocalDialogSecondaryAction provides true) {
                        Row(
                            modifier = UpdateSecondaryRowModifier,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SuixingTextButton(onClick = onIgnoreUpdate) {
                                Text("忽略此版本")
                            }
                            Spacer(Modifier.weight(1f))
                            if (selectedAsset != null) {
                                SuixingTextButton(onClick = onOpenRelease) {
                                    Text("发布页")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { dialog ->
            when (chrome.phase) {
                UpdateDownloadPhase.DOWNLOADING -> {
                    SuixingTextButton(onClick = { dialog.closeThen(onDismissDialog) }) {
                        Text("后台下载")
                    }
                }

                UpdateDownloadPhase.READY -> {
                    SuixingTextButton(onClick = { readyPath?.let(requestInstall) }) {
                        Text(if (canInstall) "立即安装" else "授权并安装")
                    }
                }

                else -> {
                    when {
                        update != null && selectedAsset != null -> {
                            SuixingTextButton(onClick = onStartDownload) {
                                Text(if (chrome.phase == UpdateDownloadPhase.FAILED) "重试下载" else "立即更新")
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
                            SuixingTextButton(onClick = { dialog.closeThen(onDismissDialog) }) {
                                Text("知道了")
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { dialog ->
            when (chrome.phase) {
                UpdateDownloadPhase.DOWNLOADING -> {
                    SuixingTextButton(onClick = {
                        dialog.closeThen {
                            AppUpdateCoordinator.cancelDownload()
                            AppUpdateCoordinator.dismissDialog()
                        }
                    }) {
                        Text("取消下载")
                    }
                }

                UpdateDownloadPhase.READY -> {
                    SuixingTextButton(onClick = { dialog.closeThen(onDismissDialog) }) {
                        Text("稍后")
                    }
                }

                else -> {
                    if (latest != null) {
                        SuixingTextButton(onClick = { dialog.closeThen(onDismissDialog) }) {
                            Text(if (update != null) "稍后" else "关闭")
                        }
                    }
                }
            }
        },
    )
}

/** Leaf subscriber for live APK download bytes so progress ticks never recompose the dialog shell. */
@Composable
private fun AppUpdateDownloadProgress() {
    val downloadState = remember {
        AppUpdateCoordinator.state
            .map { it.download as? AppUpdateDownloadState.Downloading }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = AppUpdateCoordinator.state.value.download as? AppUpdateDownloadState.Downloading)
    val dl = downloadState.value ?: return
    val fraction = dl.fraction
    val progressProvider = remember(downloadState) { { downloadState.value?.fraction ?: 0f } }
    val speedText = formatUpdateSpeed(dl.speedBytesPerSec)
    val routeText = dl.routeLabel
    val progressLabel = when {
        dl.downloadedBytes <= 0L -> if (routeText.isNotBlank()) "正在连接（$routeText）…" else "正在连接下载源…"
        fraction != null -> buildString {
            val pct = (fraction * 100f).roundToInt()
            append(formatUpdateBytes(dl.downloadedBytes))
            append(" / ")
            append(formatUpdateBytes(dl.totalBytes))
            append("（").append(pct).append("%）")
            if (speedText.isNotEmpty()) append(" · ").append(speedText)
            if (routeText.isNotBlank()) append(" · ").append(routeText)
        }
        else -> buildString {
            append("已下载 ").append(formatUpdateBytes(dl.downloadedBytes))
            if (speedText.isNotEmpty()) append(" · ").append(speedText)
            if (routeText.isNotBlank()) append(" · ").append(routeText)
        }
    }
    SuixingLinearProgressIndicator(
        progress = if (fraction != null) progressProvider else null,
        modifier = UpdateProgressBarModifier,
    )
    Text(
        text = progressLabel,
        style = SettingsStyle.description,
        color = LocalContentColor.current,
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

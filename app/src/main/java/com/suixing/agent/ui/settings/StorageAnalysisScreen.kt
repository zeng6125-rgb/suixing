package com.suixing.agent.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppUpdateCoordinator
import com.suixing.agent.data.AppUpdateDownloadState
import com.suixing.agent.data.StorageAnalysisReport
import com.suixing.agent.data.StorageAnalyzer
import com.suixing.agent.data.StorageCategory
import com.suixing.agent.data.StorageCategoryReport
import com.suixing.agent.data.formatStorageBytes
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingButton
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.suixingIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val StorageZeroPadding = PaddingValues(0.dp)
private val StorageListModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val StorageListSpacing = Arrangement.spacedBy(12.dp)
private val StorageFullWidthModifier = Modifier.fillMaxWidth()
private val StorageHeroInnerModifier = Modifier.fillMaxWidth().padding(16.dp)
private val StorageLoadingModifier = Modifier.fillMaxWidth().padding(vertical = 36.dp)
private val StorageBarShape = RoundedCornerShape(6.dp)
private val StorageBarModifier = Modifier.fillMaxWidth().height(10.dp).clip(StorageBarShape)
private val StorageMicroBarModifier = Modifier.fillMaxWidth().height(3.dp)
private val StorageLegendDotModifier = Modifier.size(7.dp).clip(CircleShape)
private val StorageLegendFlowH = Arrangement.spacedBy(12.dp)
private val StorageLegendFlowV = Arrangement.spacedBy(6.dp)
private val StoragePillBadgeShape = RoundedCornerShape(999.dp)
private val StoragePillBadgePadding = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
private val StorageInlineChipShape = RoundedCornerShape(8.dp)
private val StorageInlineChipPadding = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
private val StorageIconBoxShape = RoundedCornerShape(11.dp)
private val StorageIconBoxModifier = Modifier.size(36.dp).clip(StorageIconBoxShape)
private val StorageIconSizeModifier = Modifier.size(18.dp)
private val StorageChevronSizeModifier = Modifier.size(14.dp)
private val StorageRowPaddingModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)
private val StorageTrailingColumnModifier = Modifier.width(80.dp)
private val StorageTrailingActionSlotModifier = Modifier.heightIn(min = 24.dp)
private val StorageCleanAllButtonModifier = Modifier.fillMaxWidth().heightIn(min = SettingsStyle.ControlHeight)
private val StorageSectionTitleModifier = Modifier.padding(start = 4.dp, top = 4.dp)
private val StorageDividerModifier = Modifier.padding(start = 64.dp, end = 16.dp)
private val StorageSpacer2 = Modifier.height(2.dp)
private val StorageSpacer4 = Modifier.height(4.dp)
private val StorageSpacer6 = Modifier.height(6.dp)
private val StorageSpacer10 = Modifier.height(10.dp)
private val StorageSpacer14 = Modifier.height(14.dp)
private val StorageWidthGap6 = Modifier.width(6.dp)
private val StorageWidthGap10 = Modifier.width(10.dp)
private val StorageWidthGap12 = Modifier.width(12.dp)

private val StorageColorAttachments = Color(0xFF4F7CFF)
private val StorageColorChats = Color(0xFF8B6CF6)
private val StorageColorToolLogs = Color(0xFFE59436)
private val StorageColorCache = Color(0xFFE55D5D)
private val StorageColorWorkspace = Color(0xFF27A87D)
private val StorageColorSystem = Color(0xFF7A8699)
private val StorageColorCleanBadge = Color(0xFF27A87D)

private fun StorageCategory.accentColor(): Color = when (this) {
    StorageCategory.ATTACHMENTS -> StorageColorAttachments
    StorageCategory.CHATS -> StorageColorChats
    StorageCategory.TOOL_OUTPUTS_LOGS -> StorageColorToolLogs
    StorageCategory.APP_CACHE -> StorageColorCache
    StorageCategory.WORKSPACE -> StorageColorWorkspace
    StorageCategory.SYSTEM_DATA -> StorageColorSystem
}

private fun StorageCategory.iconRes(): Int = when (this) {
    StorageCategory.ATTACHMENTS -> R.drawable.ic_image
    StorageCategory.CHATS -> R.drawable.ic_book_open
    StorageCategory.TOOL_OUTPUTS_LOGS -> R.drawable.ic_wrench
    StorageCategory.APP_CACHE -> R.drawable.ic_download
    StorageCategory.WORKSPACE -> R.drawable.ic_folder_open
    StorageCategory.SYSTEM_DATA -> R.drawable.ic_terminal
}

private fun StorageCategory.shortLegendLabel(): String = when (this) {
    StorageCategory.ATTACHMENTS -> "附件"
    StorageCategory.CHATS -> "对话"
    StorageCategory.TOOL_OUTPUTS_LOGS -> "输出/日志"
    StorageCategory.APP_CACHE -> "缓存"
    StorageCategory.WORKSPACE -> "工作区"
    StorageCategory.SYSTEM_DATA -> "终端/配置"
}

private fun downloadingUpdate() = AppUpdateCoordinator.state.value.download is AppUpdateDownloadState.Downloading

private fun isRootAvailableNow(): Boolean =
    runCatching { Core.capabilities.state.value.root }.getOrDefault(false)

@Composable
internal fun StorageAnalysisScreen(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var report by remember { mutableStateOf(StorageAnalyzer.lastReport) }
    var scanning by remember { mutableStateOf(report == null) }
    var busy by remember { mutableStateOf(false) }
    var scanEpoch by remember { mutableIntStateOf(0) }
    var confirmCategory by remember { mutableStateOf<StorageCategoryReport?>(null) }
    var confirmCleanAll by remember { mutableStateOf(false) }

    val downloading by remember {
        AppUpdateCoordinator.state
            .map { it.download is AppUpdateDownloadState.Downloading }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = remember { downloadingUpdate() })

    LaunchedEffect(scanEpoch, busy, downloading) {
        if (busy) return@LaunchedEffect
        val visibleScan = report == null || scanEpoch > 0
        scanning = visibleScan
        try {
            val next = StorageAnalyzer.analyze(
                context = context,
                protectedPaths = Core.jobs.runningLogPaths(),
                canUseRoot = isRootAvailableNow(),
                skipActiveUpdateDownloads = downloading,
            )
            if (next.categories != report?.categories) report = next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            if (visibleScan) scope.launch { snackbar.showSnackbar("扫描存储失败：${err.message ?: "未知错误"}") }
        } finally {
            scanning = false
        }
    }

    fun runCleanup(category: StorageCategory?) {
        if (busy) return
        busy = true
        scope.launch {
            val message = try {
                val skipUpdates = downloadingUpdate()
                val protectedPaths = Core.jobs.runningLogPaths()
                val hasRoot = isRootAvailableNow()
                val result = if (category == null) {
                    StorageAnalyzer.clearAllReclaimable(
                        context = context,
                        skipActiveUpdateDownloads = skipUpdates,
                        protectedPaths = protectedPaths,
                        allowRootFallback = hasRoot,
                    )
                } else {
                    StorageAnalyzer.clearCategory(
                        context = context,
                        category = category,
                        skipActiveUpdateDownloads = skipUpdates,
                        protectedPaths = protectedPaths,
                        allowRootFallback = hasRoot,
                    )
                }
                when {
                    result.deletedFiles > 0 && result.skippedFiles > 0 ->
                        "已释放 ${formatStorageBytes(result.freedBytes)}，另有 ${result.skippedFiles} 项未能清理"
                    result.deletedFiles > 0 ->
                        "已释放 ${formatStorageBytes(result.freedBytes)}（清理 ${result.deletedFiles} 个文件）"
                    result.skippedFiles > 0 ->
                        "部分文件权限受限未能删除，请检查 Root 授权后重试"
                    else ->
                        "当前没有可清理的临时文件"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                "清理失败：${err.message ?: "未知错误"}"
            } finally {
                busy = false
                scanning = true
                scanEpoch++
            }
            snackbar.showSnackbar(message)
        }
    }

    val refreshClick: () -> Unit = remember { { scanEpoch++ } }
    val openCleanAllDialog = remember { { confirmCleanAll = true } }
    val dismissCleanAllDialog = remember { { confirmCleanAll = false } }
    val dismissCategoryDialog = remember { { confirmCategory = null } }

    SettingsListScaffold(
        title = SettingsPage.STORAGE.title,
        onBack = onBack,
        actions = {
            PageTopBarAction(
                icon = suixingIcon(R.drawable.ic_rotate_cw),
                contentDescription = "重新扫描",
                onClick = refreshClick,
                enabled = !scanning && !busy,
            )
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.navBarPaddingExcludingIme(),
            )
        },
    ) { listModifier, listPadding, listState ->
        val current = report
        val (cleanableItems, protectedItems) = remember(current) {
            current?.categories.orEmpty().partition { it.category.cleanable }
        }

        LazyColumn(
            state = listState,
            modifier = listModifier.then(StorageListModifier),
            contentPadding = listPadding,
            verticalArrangement = StorageListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (current == null && scanning) {
                item(key = "storage-loading", contentType = "loading") {
                    Row(
                        modifier = StorageLoadingModifier,
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SuixingCircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(StorageWidthGap10)
                        Text(
                            text = "正在分析应用存储占用…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (current != null) {
                item(key = "storage-summary", contentType = "summary") {
                    StorageSummaryCard(
                        report = current,
                        scanning = scanning,
                        busy = busy,
                        onCleanAll = openCleanAllDialog,
                    )
                }

                item(key = "storage-cleanable-title", contentType = "section-header") {
                    Text(
                        text = "可安全清理",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = StorageSectionTitleModifier,
                    )
                }

                item(key = "storage-cleanable-card", contentType = "category-card") {
                    StorageCategoryGroupCard(
                        items = cleanableItems,
                        totalBytes = current.totalBytes,
                        busy = scanning || busy,
                        onClean = { confirmCategory = it },
                        onOpen = onOpen,
                    )
                }

                item(key = "storage-protected-title", contentType = "section-header") {
                    Text(
                        text = "对话与用户数据",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = StorageSectionTitleModifier,
                    )
                }

                item(key = "storage-protected-card", contentType = "category-card") {
                    StorageCategoryGroupCard(
                        items = protectedItems,
                        totalBytes = current.totalBytes,
                        busy = busy,
                        onClean = {},
                        onOpen = onOpen,
                    )
                }
            }
        }
    }

    if (confirmCleanAll) {
        val reclaimable = report?.reclaimableBytes ?: 0L
        val reclaimableCount = report?.reclaimableFiles ?: 0
        SuixingDialog(
            onDismissRequest = dismissCleanAllDialog,
            title = { Text("一键清理可回收空间") },
            text = {
                Text(
                    "将清理附件暂存区、工具输出与日志、缓存与更新包，共 $reclaimableCount 个临时文件" +
                        "（预计释放 ${formatStorageBytes(reclaimable)}）。\n\n" +
                        "对话记录、工作区文件、记忆、用户画像及 Linux 终端环境不会被删除。",
                )
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen(dismissCleanAllDialog) }) {
                    Text("取消")
                }
            },
            confirmButton = { dialog ->
                SuixingTextButton(
                    onClick = {
                        dialog.closeThen {
                            confirmCleanAll = false
                            runCleanup(category = null)
                        }
                    },
                ) {
                    Text("确认清理")
                }
            },
        )
    }

    val pending = confirmCategory
    if (pending != null) {
        SuixingDialog(
            onDismissRequest = dismissCategoryDialog,
            title = { Text("清理${pending.category.title}") },
            text = {
                val extra = if (pending.category == StorageCategory.ATTACHMENTS) {
                    "\n\n已发送并保存进历史消息的图片不受影响。"
                } else {
                    ""
                }
                Text(
                    "将删除「${pending.category.title}」中的 ${pending.fileCount} 个临时文件" +
                        "（约 ${formatStorageBytes(pending.bytes)}）。$extra",
                )
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen(dismissCategoryDialog) }) {
                    Text("取消")
                }
            },
            confirmButton = { dialog ->
                SuixingTextButton(
                    onClick = {
                        dialog.closeThen {
                            confirmCategory = null
                            runCleanup(category = pending.category)
                        }
                    },
                ) {
                    Text("清理")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StorageSummaryCard(
    report: StorageAnalysisReport,
    scanning: Boolean,
    busy: Boolean,
    onCleanAll: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val trackColor = scheme.surfaceContainerHighest
    val hasReclaimable = report.reclaimableBytes > 0L || report.reclaimableFiles > 0
    val reclaimableSize = remember(report.reclaimableBytes) { formatStorageBytes(report.reclaimableBytes) }
    val badgeBg = if (hasReclaimable) {
        scheme.primary.copy(alpha = 0.12f)
    } else {
        StorageColorCleanBadge.copy(alpha = 0.12f)
    }
    val badgeInk = if (hasReclaimable) scheme.primary else StorageColorCleanBadge
    val nonEmptyCategories = remember(report.categories) {
        report.categories.filter { it.bytes > 0L }
    }

    SuixingCard(
        modifier = StorageFullWidthModifier,
        contentPadding = StorageZeroPadding,
    ) {
        Column(StorageHeroInnerModifier) {
            Row(
                modifier = StorageFullWidthModifier,
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "应用总占用",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(StorageSpacer2)
                    Text(
                        text = remember(report.totalBytes) { formatStorageBytes(report.totalBytes) },
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface,
                    )
                }
                Box(
                    modifier = Modifier
                        .background(badgeBg, StoragePillBadgeShape)
                        .then(StoragePillBadgePadding),
                ) {
                    Text(
                        text = if (hasReclaimable) {
                            "可清理 $reclaimableSize"
                        } else {
                            "空间清爽"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeInk,
                    )
                }
            }

            Spacer(StorageSpacer14)

            StorageStackedBar(
                categories = nonEmptyCategories,
                totalBytes = report.totalBytes,
                trackColor = trackColor,
            )

            if (nonEmptyCategories.isNotEmpty() && report.totalBytes > 0L) {
                Spacer(StorageSpacer10)
                FlowRow(
                    modifier = StorageFullWidthModifier,
                    horizontalArrangement = StorageLegendFlowH,
                    verticalArrangement = StorageLegendFlowV,
                ) {
                    for (item in nonEmptyCategories) {
                        val pct = (item.bytes * 100.0 / report.totalBytes).toInt()
                        val share = if (pct == 0) "<1%" else "$pct%"
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = StorageLegendDotModifier.background(item.category.accentColor()),
                            )
                            Spacer(StorageWidthGap6)
                            Text(
                                text = "${item.category.shortLegendLabel()} $share",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Spacer(StorageSpacer14)

            SuixingButton(
                onClick = onCleanAll,
                enabled = hasReclaimable && !scanning && !busy,
                cornerRadius = 13.dp,
                modifier = StorageCleanAllButtonModifier,
            ) {
                Text(
                    text = when {
                        busy -> "正在清理…"
                        scanning -> "正在重新扫描…"
                        hasReclaimable -> "一键清理 · ${report.reclaimableFiles} 个文件"
                        else -> "暂无需清理的缓存或临时文件"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StorageStackedBar(
    categories: List<StorageCategoryReport>,
    totalBytes: Long,
    trackColor: Color,
) {
    Canvas(modifier = StorageBarModifier) {
        drawRect(color = trackColor, topLeft = Offset.Zero, size = size)
        if (totalBytes <= 0L || size.width <= 0f) return@Canvas
        val gapPx = 2.dp.toPx()
        val totalGaps = (categories.size - 1).coerceAtLeast(0) * gapPx
        val usableWidth = (size.width - totalGaps).coerceAtLeast(0f)
        val minWidth = minOf(3.dp.toPx(), usableWidth / categories.size)
        var x = 0f
        for (i in categories.indices) {
            val item = categories[i]
            val remaining = categories.lastIndex - i
            val maxWidth = (size.width - x - remaining * (gapPx + minWidth)).coerceAtLeast(0f)
            val w = if (remaining == 0) maxWidth else {
                (usableWidth * item.bytes / totalBytes).coerceAtLeast(minWidth).coerceAtMost(maxWidth)
            }
            if (w > 0f) {
                drawRect(
                    color = item.category.accentColor(),
                    topLeft = Offset(x, 0f),
                    size = Size(w, size.height),
                )
                x += w + gapPx
            }
        }
    }
}

@Composable
private fun StorageCategoryGroupCard(
    items: List<StorageCategoryReport>,
    totalBytes: Long,
    busy: Boolean,
    onClean: (StorageCategoryReport) -> Unit,
    onOpen: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SuixingCard(
        modifier = StorageFullWidthModifier,
        contentPadding = StorageZeroPadding,
    ) {
        Column(StorageFullWidthModifier) {
            for (i in items.indices) {
                val item = items[i]
                StorageCategoryRow(
                    item = item,
                    totalBytes = totalBytes,
                    busy = busy,
                    onClean = onClean,
                    onOpen = onOpen,
                )
                if (i < items.lastIndex) {
                    HorizontalDivider(
                        modifier = StorageDividerModifier,
                        color = scheme.outlineVariant.copy(alpha = 0.35f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageCategoryRow(
    item: StorageCategoryReport,
    totalBytes: Long,
    busy: Boolean,
    onClean: (StorageCategoryReport) -> Unit,
    onOpen: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val accent = item.category.accentColor()
    val iconBoxModifier = remember(accent) {
        StorageIconBoxModifier.background(accent.copy(alpha = 0.13f))
    }
    val hasContent = item.bytes > 0L || item.fileCount > 0
    val shareFraction = if (totalBytes > 0L && item.bytes > 0L) {
        (item.bytes.toFloat() / totalBytes.toFloat()).coerceIn(0.02f, 1f)
    } else {
        0f
    }
    val subtitle = if (item.detail.isNotBlank()) item.detail else item.category.description
    val trackColor = scheme.surfaceContainerHighest
    val route = item.category.managementRoute
    val routeLabel = item.category.managementLabel

    val rowClickModifier = when {
        !item.category.cleanable && route != null && !busy -> {
            val openClick = remember(onOpen, route) { { onOpen(route) } }
            Modifier.clickable(onClick = openClick)
        }
        else -> Modifier
    }

    Row(
        modifier = rowClickModifier.then(StorageRowPaddingModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = iconBoxModifier,
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = suixingIcon(item.category.iconRes()),
                contentDescription = null,
                tint = accent,
                modifier = StorageIconSizeModifier,
            )
        }
        Spacer(StorageWidthGap12)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.category.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(StorageSpacer2)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (shareFraction > 0f) {
                Spacer(StorageSpacer6)
                Canvas(modifier = StorageMicroBarModifier) {
                    val radius = CornerRadius(size.height / 2f, size.height / 2f)
                    drawRoundRect(color = trackColor, size = size, cornerRadius = radius)
                    drawRoundRect(
                        color = accent,
                        size = Size(size.width * shareFraction, size.height),
                        cornerRadius = radius,
                    )
                }
            }
        }
        Spacer(StorageWidthGap12)
        Column(
            modifier = StorageTrailingColumnModifier,
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = remember(item.bytes) { formatStorageBytes(item.bytes) },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (hasContent) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
            Spacer(StorageSpacer4)
            Box(
                modifier = StorageTrailingActionSlotModifier,
                contentAlignment = Alignment.CenterEnd,
            ) {
                if (item.category.cleanable) {
                    if (hasContent) {
                        val cleanClick = remember(onClean, item) { { onClean(item) } }
                        val chipBg = remember(scheme.primary) { scheme.primary.copy(alpha = 0.12f) }
                        Box(
                            modifier = Modifier
                                .clip(StorageInlineChipShape)
                                .background(chipBg)
                                .clickable(enabled = !busy, onClick = cleanClick)
                                .then(StorageInlineChipPadding),
                        ) {
                            Text(
                                text = "清理",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = scheme.primary,
                            )
                        }
                    } else {
                        Text(
                            text = "已清爽",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                        )
                    }
                } else if (route != null && routeLabel != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = routeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = scheme.primary,
                        )
                        Icon(
                            imageVector = suixingIcon(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = StorageChevronSizeModifier,
                        )
                    }
                } else if (item.fileCount > 0) {
                    Text(
                        text = "${item.fileCount} 项",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                }
            }
        }
    }
}

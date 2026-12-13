package com.suixing.agent.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.suixingIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val StorageListModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val StorageListSpacing = Arrangement.spacedBy(12.dp)
private val StorageFullWidthModifier = Modifier.fillMaxWidth()
private val StorageCardInnerModifier = Modifier.fillMaxWidth().padding(16.dp)
private val StorageLoadingModifier = Modifier.fillMaxWidth().padding(vertical = 32.dp)
private val StorageBarShape = RoundedCornerShape(6.dp)
private val StorageBarModifier = Modifier.fillMaxWidth().height(10.dp).clip(StorageBarShape)
private val StorageDotModifier = Modifier.size(9.dp).clip(CircleShape)
private val StorageRowModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp)
private val StorageActionButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
private val StorageActionButtonModifier = Modifier.heightIn(min = 32.dp)
private val StorageCleanAllButtonModifier = Modifier.fillMaxWidth().heightIn(min = SettingsStyle.ControlHeight)
private val StorageSectionTitleModifier = Modifier.padding(start = 4.dp, top = 4.dp)
private val StorageDividerModifier = Modifier.padding(horizontal = 16.dp)
private val StorageSpacer4 = Modifier.height(4.dp)
private val StorageSpacer14 = Modifier.height(14.dp)
private val StorageWidthGap8 = Modifier.width(8.dp)
private val StorageWidthGap10 = Modifier.width(10.dp)

private val StorageColorAttachments = Color(0xFF3B82F6)
private val StorageColorChats = Color(0xFF8B5CF6)
private val StorageColorToolLogs = Color(0xFFF59E0B)
private val StorageColorCache = Color(0xFFEF4444)
private val StorageColorWorkspace = Color(0xFF10B981)
private val StorageColorSystem = Color(0xFF64748B)

private fun StorageCategory.accentColor(): Color = when (this) {
    StorageCategory.ATTACHMENTS -> StorageColorAttachments
    StorageCategory.CHATS -> StorageColorChats
    StorageCategory.TOOL_OUTPUTS_LOGS -> StorageColorToolLogs
    StorageCategory.APP_CACHE -> StorageColorCache
    StorageCategory.WORKSPACE -> StorageColorWorkspace
    StorageCategory.SYSTEM_DATA -> StorageColorSystem
}

@Composable
internal fun StorageAnalysisScreen(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var report by remember { mutableStateOf<StorageAnalysisReport?>(null) }
    var scanning by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var scanEpoch by remember { mutableIntStateOf(0) }
    var confirmCategory by remember { mutableStateOf<StorageCategoryReport?>(null) }
    var confirmCleanAll by remember { mutableStateOf(false) }

    LaunchedEffect(scanEpoch) {
        scanning = true
        try {
            report = StorageAnalyzer.analyze(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            snackbar.showSnackbar("扫描存储失败：${err.message ?: "未知错误"}")
        } finally {
            scanning = false
        }
    }

    fun runCleanup(category: StorageCategory?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val skipUpdates = AppUpdateCoordinator.state.value.download is AppUpdateDownloadState.Downloading
                val skipJobs = runCatching { Core.engine.runsFlow.value.isNotEmpty() }.getOrDefault(false)
                val result = if (category == null) {
                    StorageAnalyzer.clearAllReclaimable(
                        context = context,
                        skipActiveUpdateDownloads = skipUpdates,
                        skipActiveJobs = skipJobs,
                    )
                } else {
                    StorageAnalyzer.clearCategory(
                        context = context,
                        category = category,
                        skipActiveUpdateDownloads = skipUpdates,
                        skipActiveJobs = skipJobs,
                    )
                }
                report = StorageAnalyzer.analyze(context)
                val msg = if (result.deletedFiles > 0) {
                    "已释放 ${formatStorageBytes(result.freedBytes)}（清理 ${result.deletedFiles} 个文件）"
                } else {
                    "当前没有可清理的临时文件"
                }
                snackbar.showSnackbar(msg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                snackbar.showSnackbar("清理失败：${err.message ?: "未知错误"}")
            } finally {
                busy = false
            }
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
        val cleanableItems = remember(current) {
            current?.categories?.filter { it.category.cleanable }.orEmpty()
        }
        val protectedItems = remember(current) {
            current?.categories?.filter { !it.category.cleanable }.orEmpty()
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
                        busy = scanning || busy,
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
                        text = "对话与用户数据（不会自动清理）",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = StorageSectionTitleModifier,
                    )
                }

                item(key = "storage-protected-card", contentType = "category-card") {
                    StorageCategoryGroupCard(
                        items = protectedItems,
                        totalBytes = current.totalBytes,
                        busy = scanning || busy,
                        onClean = {},
                        onOpen = onOpen,
                    )
                }
            }
        }
    }

    if (confirmCleanAll) {
        val reclaimable = report?.reclaimableBytes ?: 0L
        SuixingDialog(
            onDismissRequest = dismissCleanAllDialog,
            title = { Text("一键清理可回收空间") },
            text = {
                Text(
                    "将清理附件暂存区、工具输出与日志、缓存与更新包（预计释放 ${formatStorageBytes(reclaimable)}）。\n\n" +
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

@Composable
private fun StorageSummaryCard(
    report: StorageAnalysisReport,
    busy: Boolean,
    onCleanAll: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val trackColor = scheme.surfaceContainerHighest
    SuixingCard(modifier = StorageFullWidthModifier) {
        Column(StorageCardInnerModifier) {
            Row(
                modifier = StorageFullWidthModifier,
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Column {
                    Text(
                        text = "应用总占用",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(StorageSpacer4)
                    Text(
                        text = formatStorageBytes(report.totalBytes),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "可安全清理",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(StorageSpacer4)
                    Text(
                        text = formatStorageBytes(report.reclaimableBytes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (report.reclaimableBytes > 0L) scheme.primary else scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(StorageSpacer14)

            StorageStackedBar(
                categories = report.categories,
                totalBytes = report.totalBytes,
                trackColor = trackColor,
            )

            Spacer(StorageSpacer14)

            SuixingButton(
                onClick = onCleanAll,
                enabled = report.reclaimableBytes > 0L && !busy,
                modifier = StorageCleanAllButtonModifier,
            ) {
                Text(
                    text = if (busy) {
                        "处理中…"
                    } else if (report.reclaimableBytes > 0L) {
                        "一键清理可回收空间（${formatStorageBytes(report.reclaimableBytes)}）"
                    } else {
                        "暂无需清理的缓存或暂存文件"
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
        val nonEmpty = categories.filter { it.bytes > 0L }
        val totalGaps = (nonEmpty.size - 1).coerceAtLeast(0) * gapPx
        val usableWidth = (size.width - totalGaps).coerceAtLeast(0f)
        var x = 0f
        for (i in nonEmpty.indices) {
            val item = nonEmpty[i]
            val fraction = item.bytes.toFloat() / totalBytes.toFloat()
            val w = if (i == nonEmpty.lastIndex) {
                (size.width - x).coerceAtLeast(0f)
            } else {
                (usableWidth * fraction).coerceAtLeast(2.dp.toPx()).coerceAtMost((size.width - x).coerceAtLeast(0f))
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
    SuixingCard(modifier = StorageFullWidthModifier) {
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
                        color = scheme.outlineVariant.copy(alpha = 0.4f),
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
    val dotModifier = remember(item.category) {
        StorageDotModifier.background(item.category.accentColor())
    }
    val pct = if (totalBytes > 0L && item.bytes > 0L) {
        ((item.bytes * 100.0) / totalBytes.toDouble()).toInt().coerceIn(1, 100)
    } else {
        0
    }
    val sizeSummary = buildString {
        append(formatStorageBytes(item.bytes))
        if (pct > 0) append(" · ").append(pct).append('%')
        if (item.fileCount > 0) append(" · ").append(item.fileCount).append(" 项")
    }
    Row(
        modifier = StorageRowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(dotModifier)
        Spacer(StorageWidthGap10)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.category.title,
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(StorageSpacer4)
            Text(
                text = sizeSummary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(StorageSpacer4)
            Text(
                text = if (item.detail.isNotBlank()) item.detail else item.category.description,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val route = item.category.managementRoute
        val routeLabel = item.category.managementLabel
        if (item.category.cleanable) {
            Spacer(StorageWidthGap8)
            val cleanClick = remember(onClean, item) { { onClean(item) } }
            SuixingOutlinedButton(
                onClick = cleanClick,
                enabled = item.bytes > 0L && !busy,
                modifier = StorageActionButtonModifier,
                contentPadding = StorageActionButtonPadding,
            ) {
                Text("清理", style = MaterialTheme.typography.labelMedium)
            }
        } else if (route != null && routeLabel != null) {
            Spacer(StorageWidthGap8)
            val openClick = remember(onOpen, route) { { onOpen(route) } }
            SuixingOutlinedButton(
                onClick = openClick,
                enabled = !busy,
                modifier = StorageActionButtonModifier,
                contentPadding = StorageActionButtonPadding,
            ) {
                Text(routeLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

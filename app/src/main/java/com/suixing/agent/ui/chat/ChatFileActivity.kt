package com.suixing.agent.ui.chat

import android.content.ActivityNotFoundException
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.suixing.agent.R
import com.suixing.agent.data.FileActivity
import com.suixing.agent.data.FileActivityKind
import com.suixing.agent.tools.humanSize
import com.suixing.agent.ui.components.MenuRippleSurface
import com.suixing.agent.ui.components.MenuRippleTextButton
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.files.LocalFilePreview
import com.suixing.agent.ui.browser.LocalOpenBrowser
import com.suixing.agent.ui.browser.browserDocument
import com.suixing.agent.ui.files.launchDeliveryFile
import com.suixing.agent.ui.files.loadFilePreview
import com.suixing.agent.ui.files.prepareDeliveryFile
import com.suixing.agent.ui.theme.MonoStyle
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class FileCardAction { PREVIEW, OPEN, SHARE }
private data class FileCardTotals(val title: String, val lineSummary: String?)
private val FileHeaderGapModifier = Modifier.width(8.dp)
private val FileHeaderPaddingModifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
private val FileHeaderIconModifier = Modifier.size(18.dp)
private val FileActivityListModifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
private val FileActivityListSpacing = Arrangement.spacedBy(2.dp)
private val FileCountNoteModifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
private val FileEntryPaddingModifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
private val FileEntryDescTopModifier = Modifier.padding(top = 4.dp)
private val FileEntryActionsGap = Arrangement.spacedBy(0.dp)
private val FilePreviewImageModifier = Modifier.fillMaxWidth().height(300.dp)
private val FilePreviewTextModifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)

/** Only tool-reported metadata is rendered here. Every file read starts with an explicit click. */
@Composable
internal fun ChatFileActivity(activities: List<FileActivity>, modifier: Modifier = Modifier) {
    if (activities.isEmpty()) return
    val totals = remember(IdentityKey(activities)) { fileCardTotals(activities) }
    val collapsible = fileActivityCanCollapse(activities.size)
    var expanded by rememberSaveable(collapsible) {
        mutableStateOf(fileActivityInitiallyExpanded(activities))
    }
    var preview by remember { mutableStateOf<LocalFilePreview?>(null) }
    var busyPath by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copyPath = rememberCopyToClipboard()
    val openBrowser = LocalOpenBrowser.current
    val previewBrowser = com.suixing.agent.ui.browser.LocalPreviewBrowser.current
    val request = remember { intArrayOf(0) }
    var actionJob by remember { mutableStateOf<Job?>(null) }
    fun act(path: String, action: FileCardAction) {
        actionJob?.cancel()
        val mine = ++request[0]
        busyPath = path
        notice = ""
        if (action != FileCardAction.SHARE) {
            val document = browserDocument(path)
            if (document != null && openBrowser != null) {
                busyPath = null
                if (action == FileCardAction.PREVIEW && previewBrowser != null) previewBrowser(document)
                else openBrowser(document)
                return
            }
        }
        actionJob = scope.launch {
            try {
                if (action == FileCardAction.PREVIEW) {
                    val result = loadFilePreview(context, path)
                    ensureActive()
                    if (mine == request[0]) preview = result
                } else {
                    val file = prepareDeliveryFile(context, path)
                    ensureActive()
                    if (mine == request[0]) launchDeliveryFile(context, file, share = action == FileCardAction.SHARE)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ActivityNotFoundException) {
                if (mine == request[0]) notice = "没有可打开此文件的应用，可预览或分享给其它应用"
            } catch (_: SecurityException) {
                if (mine == request[0]) notice = "当前无权读取或打开这个文件"
            } catch (failure: Exception) {
                if (mine == request[0]) notice = failure.message ?: "文件操作失败，请重试"
            } finally {
                if (mine == request[0]) busyPath = null
            }
        }
    }
    val shape = MaterialTheme.shapes.medium
    val outline = MaterialTheme.colorScheme.outlineVariant
    Column(modifier.fillMaxWidth()) {
        val header: @Composable () -> Unit = {
            Row(FileHeaderPaddingModifier, verticalAlignment = Alignment.CenterVertically) {
                Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file), contentDescription = null,
                    modifier = FileHeaderIconModifier, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(FileHeaderGapModifier)
                Column(Modifier.weight(1f)) {
                    Text(totals.title, style = MaterialTheme.typography.labelLarge)
                    totals.lineSummary?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (collapsible) {
                    Spacer(FileHeaderGapModifier)
                    ExpandChevron(expanded = expanded)
                }
            }
        }
        val headerModifier = remember(outline, shape, collapsible, expanded) {
            val base = Modifier.fillMaxWidth().border(1.dp, outline, shape)
            if (!collapsible) base else base.semantics {
                stateDescription = if (expanded) "已展开" else "已收起"
            }
        }
        val onToggleExpand = remember { { expanded = !expanded } }
        if (collapsible) {
            MenuRippleSurface(
                onClick = onToggleExpand,
                shape = shape,
                color = Color.Transparent,
                modifier = headerModifier,
                content = header,
            )
        } else {
            Surface(
                shape = shape,
                color = Color.Transparent,
                modifier = headerModifier,
                content = header,
            )
        }
        // Coordinate height reveal with TranscriptPosition so toggling file cards never unanchors chat scroll.
        RevealHeight(visible = !collapsible || expanded, durationMs = 180) {
            val listState = rememberLazyListState()
            val position = LocalTranscriptPosition.current
            val canScroll by remember(listState) {
                derivedStateOf { listState.canScrollBackward || listState.canScrollForward }
            }
            if (canScroll && position != null) {
                DisposableEffect(position, listState) {
                    position.registerNestedScroll(listState)
                    onDispose { position.unregisterNestedScroll(listState) }
                }
                LaunchedEffect(position, listState) {
                    snapshotFlow { listState.isScrollInProgress }.collect { position.interactionChanged() }
                }
            }
            LazyColumn(
                state = listState,
                userScrollEnabled = canScroll,
                overscrollEffect = null,
                modifier = FileActivityListModifier,
                verticalArrangement = FileActivityListSpacing,
                cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
            ) {
                items(activities, key = { it.path }, contentType = { "file-activity" }) { file ->
                    val onPreview = remember(file.path) { { act(file.path, FileCardAction.PREVIEW) } }
                    val onOpen = remember(file.path) { { act(file.path, FileCardAction.OPEN) } }
                    val onShare = remember(file.path) { { act(file.path, FileCardAction.SHARE) } }
                    val onCopy = remember(copyPath, file.path) { { copyPath(file.path) } }
                    ChatFileActivityEntry(
                        file = file,
                        busy = busyPath == file.path,
                        enabled = busyPath == null,
                        onPreview = onPreview,
                        onOpen = onOpen,
                        onShare = onShare,
                        onCopy = onCopy,
                    )
                }
                if (totals.lineSummary != null) item(key = "line-count-note", contentType = "file-count-note") {
                    Text(
                        "多次编辑的替换行数累计显示",
                        modifier = FileCountNoteModifier,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (notice.isNotBlank()) Text(notice, modifier = Modifier.padding(top = 6.dp), style = SettingsStyle.description,
            color = MaterialTheme.colorScheme.error)
    }
    preview?.let { value ->
        ChatFilePreviewDialog(
            preview = value,
            onDismiss = { preview = null },
            onCopyPath = { copyPath(value.path) },
            onCopyContent = if (value.imagePath == null && value.content.isNotBlank()) {
                { copyPath(value.content) }
            } else null,
            onOpen = { preview = null; act(value.path, FileCardAction.OPEN) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatFileActivityEntry(
    file: FileActivity,
    busy: Boolean,
    enabled: Boolean,
    onPreview: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    val name = remember(file.path) { file.path.substringAfterLast('/').substringAfterLast('\\').ifBlank { file.path } }
    val type = remember(name) { name.substringAfterLast('.', "").uppercase(Locale.ROOT).ifBlank { "文件" } }
    Column(FileEntryPaddingModifier) {
        Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val metadata = remember(file) { buildList {
            add(type)
            file.sizeBytes?.let { add(humanSize(it)) }
            add(when (file.kind) {
                FileActivityKind.CREATED -> "已新建"
                FileActivityKind.MODIFIED -> "已修改"
                FileActivityKind.DOWNLOADED -> "已下载"
                FileActivityKind.DELIVERED -> "可查看"
                FileActivityKind.DELETED -> "已删除"
                FileActivityKind.MOVED -> "已移动"
            })
            file.addedLines?.let { add("+$it") }
            file.removedLines?.let { add("−$it") }
        }.joinToString(" · ") }
        Text(metadata, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(file.path, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        file.previousPath?.let { Text("原路径：$it", style = MaterialTheme.typography.labelSmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (file.description.isNotBlank()) Text(file.description, style = SettingsStyle.description,
            modifier = FileEntryDescTopModifier, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (busy) Text("正在准备文件…", style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = FileEntryActionsGap) {
            if (file.kind != FileActivityKind.DELETED) {
                MenuRippleTextButton(onClick = onPreview, enabled = enabled) { Text("预览", style = MaterialTheme.typography.labelMedium) }
                MenuRippleTextButton(onClick = onOpen, enabled = enabled) { Text("打开", style = MaterialTheme.typography.labelMedium) }
                MenuRippleTextButton(onClick = onShare, enabled = enabled) { Text("分享", style = MaterialTheme.typography.labelMedium) }
            }
            MenuRippleTextButton(onClick = onCopy) { Text("复制路径", style = MaterialTheme.typography.labelMedium) }
        }
        SuixingHorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun ChatFilePreviewDialog(
    preview: LocalFilePreview,
    onDismiss: () -> Unit,
    onCopyPath: () -> Unit,
    onCopyContent: (() -> Unit)?,
    onOpen: () -> Unit,
) {
    val context = LocalContext.current
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(preview.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(preview.size, style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        text = {
            if (preview.imagePath != null) {
                val request = remember(context, preview.imageKey) {
                    ImageRequest.Builder(context).data(File(preview.imagePath)).memoryCacheKey(preview.imageKey).build()
                }
                AsyncImage(request, contentDescription = preview.name, contentScale = ContentScale.Fit,
                    modifier = FilePreviewImageModifier)
            } else SelectionContainer {
                Text(preview.content, modifier = FilePreviewTextModifier
                    .verticalScroll(rememberScrollState()), style = MonoStyle)
            }
        },
        confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("关闭") } },
        dismissButton = { dialog ->
            Row {
                if (onCopyContent != null) {
                    SuixingTextButton(onClick = onCopyContent) { Text("复制内容") }
                } else {
                    SuixingTextButton(onClick = onCopyPath) { Text("复制路径") }
                }
                SuixingTextButton(onClick = { dialog.closeThen(onOpen) }) { Text("打开") }
            }
        },
    )
}

private fun fileCardTotals(files: List<FileActivity>): FileCardTotals {
    var changeCount = 0
    var downloaded = 0
    var addedPresent = 0
    var removedPresent = 0
    var addedSum = 0L
    var removedSum = 0L
    for (i in 0 until files.size) {
        val file = files[i]
        when (file.kind) {
            FileActivityKind.CREATED,
            FileActivityKind.MODIFIED,
            FileActivityKind.DELETED,
            FileActivityKind.MOVED -> {
                changeCount++
                file.addedLines?.let {
                    addedPresent++
                    addedSum += it.toLong()
                }
                file.removedLines?.let {
                    removedPresent++
                    removedSum += it.toLong()
                }
            }
            FileActivityKind.DOWNLOADED -> downloaded++
            else -> Unit
        }
    }
    val title = when {
        changeCount == files.size -> "${files.size} 个文件已更改"
        downloaded == files.size -> "${files.size} 个文件已下载"
        changeCount > 0 -> "${files.size} 个文件 · $changeCount 个已更改"
        else -> "${files.size} 个文件可查看"
    }
    val lineSummary = if (addedPresent == 0 && removedPresent == 0) null else buildString {
        append(if (addedPresent < changeCount || removedPresent < changeCount) "已知累计替换行" else "累计替换行")
        if (addedPresent > 0) append(" · +").append(addedSum)
        if (removedPresent > 0) append(" · −").append(removedSum)
    }
    return FileCardTotals(title, lineSummary)
}

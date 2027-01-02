package com.suixing.agent.ui.files

import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import com.suixing.agent.ui.components.SettingsStyle
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.SuixingCircularProgressIndicator
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.suixingClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.capability.allFilesAccessIntents
import com.suixing.agent.tools.humanSize
import com.suixing.agent.tools.workspaceDir
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.browser.BrowserTarget
import com.suixing.agent.ui.browser.LocalOpenBrowser
import com.suixing.agent.ui.browser.browserDocument
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.RowChevron
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.navBarContentPadding
import com.suixing.agent.ui.theme.FileTypeColors
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.MonoStyle
import com.suixing.agent.ui.theme.miuixScaledCorner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold

@androidx.compose.runtime.Immutable
internal class FileListingEntry(
    val file: File,
    private val metadata: FileListingMetadata,
) {
    val name = file.name
    val path: String = file.absolutePath
    @Volatile
    private var cachedSortName: String? = null
    val sortName: String
        get() = cachedSortName ?: name.lowercase().also { cachedSortName = it }
    val isDirectory get() = metadata.directory
    fun sizeLabel(): String = if (isDirectory) "文件夹" else humanSize(metadata.size)
    fun modifiedLabel(): String = formatFileModified(metadata.modified)
}

@androidx.compose.runtime.Immutable
internal class FileListing(
    val entries: List<FileListingEntry>,
)

internal data class FileListingMetadata(val directory: Boolean, val size: Long, val modified: Long)

internal fun File.readListingMetadata(): FileListingMetadata = try {
    val attributes = Files.readAttributes(toPath(), BasicFileAttributes::class.java)
    FileListingMetadata(attributes.isDirectory, attributes.size(), attributes.lastModifiedTime().toMillis())
} catch (_: IOException) {
    // Keep the listing usable when an entry disappears between enumeration and attribute lookup.
    val directory = isDirectory
    FileListingMetadata(directory, if (directory) 0L else length(), lastModified())
}

private const val FILE_ATTRIBUTE_WORKERS = 4
private const val PARALLEL_LISTING_MIN_FILES = 512
private val fileAttributeDispatcher = Dispatchers.IO.limitedParallelism(FILE_ATTRIBUTE_WORKERS)
private val FILE_TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("M月d日 HH:mm", Locale.getDefault())
}
private val FILE_TIME_DATE = object : ThreadLocal<Date>() {
    override fun initialValue(): Date = Date(0L)
}

private fun formatFileModified(modifiedMillis: Long): String {
    val date = FILE_TIME_DATE.get()!!
    date.time = modifiedMillis
    return FILE_TIME_FORMAT.get()!!.format(date)
}

internal suspend fun readFileListing(directory: File): FileListing? {
    if (directory.javaClass == File::class.java) {
        NativeFileList.listDirectory(directory)?.let { listed ->
            if (!listed.sorted) sortFileListingEntries(listed.entries)
            return FileListing(listed.entries)
        }
    }
    val files = directory.listFiles() ?: return null
    if (files.isEmpty()) return FileListing(emptyList())
    suspend fun readRange(start: Int, end: Int): ArrayList<FileListingEntry> {
        val context = currentCoroutineContext()
        val entries = ArrayList<FileListingEntry>(end - start)
        for (index in start until end) {
            context.ensureActive()
            val file = files[index]
            entries.add(FileListingEntry(file, file.readListingMetadata()))
        }
        return entries
    }
    val entries = if (files.size < PARALLEL_LISTING_MIN_FILES) readRange(0, files.size) else coroutineScope {
        val ranges = List(FILE_ATTRIBUTE_WORKERS) { worker ->
            async(fileAttributeDispatcher) {
                readRange(
                    files.size * worker / FILE_ATTRIBUTE_WORKERS,
                    files.size * (worker + 1) / FILE_ATTRIBUTE_WORKERS,
                )
            }
        }.awaitAll()
        ArrayList<FileListingEntry>(files.size).apply { ranges.forEach { addAll(it) } }
    }
    currentCoroutineContext().ensureActive()
    // A stable sort keeps the original enumeration order of equal names.
    sortFileListingEntries(entries)
    return FileListing(entries)
}

internal fun sortFileListingEntries(entries: MutableList<FileListingEntry>) {
    entries.sortWith(FileListingOrder)
}

private val FileListingOrder = Comparator<FileListingEntry> { first, second ->
    val directoryOrder = second.isDirectory.compareTo(first.isDirectory)
    if (directoryOrder == 0) first.sortName.compareTo(second.sortName) else directoryOrder
}

internal val LocalChatWorkspace = androidx.compose.runtime.compositionLocalOf<File?> { null }
internal val LocalOpenFolder = androidx.compose.runtime.compositionLocalOf<((File?, Boolean) -> Unit)?> { null }

internal fun directoryRoot(directory: File, app: File, external: File, plugins: File): File =
    when {
        directory.startsWith(app) -> app
        directory.startsWith(external) -> external
        directory.startsWith(plugins) -> plugins
        else -> directory
    }

@Composable
fun FilesScreen(
    onBack: () -> Unit,
    onReference: (File) -> Unit,
    initialDirectory: File? = null,
    onSelectDirectory: (suspend (File?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val openBrowser = LocalOpenBrowser.current
    // Two roots, and the app's own working directory stays the default: it is where the model
    // reads and writes by relative path. /sdcard is the second one, and it only opens after the
    // user grants 「所有文件访问权限」 — without it the listing above it is invisible to us.
    val appRoot = remember { workspaceDir(context) }
    val externalRoot = remember { Environment.getExternalStorageDirectory() }
    // 第三个根：插件目录（filesDir/plugins）。它在应用私有目录里，**文件页本来就能读**，
    // 不需要「所有文件访问权限」—— 那条闸门只属于 /sdcard。
    val pluginRoot = remember { File(context.filesDir, "plugins") }
    val supportsAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    var allFilesGranted by remember { mutableStateOf(false) }
    LaunchedEffect(supportsAllFiles) {
        if (supportsAllFiles) {
            allFilesGranted = withContext(Dispatchers.IO) { Environment.isExternalStorageManager() }
        }
    }
    val start = initialDirectory ?: appRoot
    var root by remember(start) { mutableStateOf(directoryRoot(start, appRoot, externalRoot, pluginRoot)) }
    var current by remember(start) { mutableStateOf(start) }
    var notice by remember { mutableStateOf<String?>(null) }
    val rootMenuState = remember { mutableStateOf(false) }
    var rootMenu by rootMenuState
    val listState = rememberLazyListState()
    val allFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        allFilesGranted = supportsAllFiles && Environment.isExternalStorageManager()
        // Coming back with the grant lands straight in /sdcard: that is what the button was for.
        if (allFilesGranted) {
            root = externalRoot
            current = externalRoot
        }
    }
    // 三个根了，所以标签要认三支；`when` 而不是二选一，免得第四个根再加时又漏一个。
    val rootLabel = when (root) {
        appRoot -> "工作目录"
        externalRoot -> "/sdcard"
        pluginRoot -> "插件目录"
        else -> root.name
    }
    var fileListing by remember { mutableStateOf<FileListing?>(null) }
    val entries = fileListing?.entries.orEmpty()
    var query by remember { mutableStateOf("") }
    var listError by remember { mutableStateOf<String?>(null) }
    var listing by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<Pair<FileListingEntry, String>?>(null) }
    var loading by remember { mutableStateOf(false) }
    // 预览读取是异步的，连点两个文件会起两个协程；只认最后一次点击，否则先点的那次
    // 晚回来会把弹窗改成不是用户最后选的文件。
    var previewRequest by remember { mutableIntStateOf(0) }
    // **唯一预览 Job**（issue #68 P1-A）：新的预览先取消前一次，页面离开时一并取消。
    var previewJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun select(directory: File?) {
        if (onSelectDirectory == null || saving) return
        saving = true
        scope.launch {
            try {
                onSelectDirectory(directory)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { notice = failure.message ?: "无法设置工作目录" }
            finally { saving = false }
        }
    }

    // The toolbar exits the page. System/edge back walks the selected root's hierarchy first.
    val parentDirectory = remember(root, current) { parentFileDirectory(root, current) }
    val filteredEntries = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) entries else entries.filter { it.name.contains(q, ignoreCase = true) }
    }

    // Directory listing and per-entry sizes are disk IO, so they run off the main
    // thread and land in state; doing it inside composition stutters the list.
    LaunchedEffect(current, reload) {
        // Includes breadcrumbs/root tabs/back navigation, not just directory rows.
        query = ""
        previewRequest++
        previewJob?.cancel()
        previewJob = null
        preview = null
        loading = false
        listing = true
        val listed = withContext(Dispatchers.IO) {
            // 插件根是应用私有目录，首次进入时创建；文件操作也留在 IO 线程。
            if (current == pluginRoot) pluginRoot.mkdirs()
            readFileListing(current)
        }
        listError = if (listed == null) "无法读取该目录，可能缺少「所有文件访问权限」" else null
        fileListing = listed
        listing = false
    }

    val bottomPadding = navBarContentPadding().calculateBottomPadding()
    val scheme = MaterialTheme.colorScheme
    val useMiuix = LocalUseMiuix.current
    val infoCardColor = if (useMiuix) scheme.surfaceContainer else scheme.surfaceContainerLow
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val onNavigateParent = remember { { parent: File -> current = parent } }
    val openRootMenu = remember { { rootMenu = true } }
    val closeRootMenu = remember { { rootMenu = false } }
    val selectAppRoot = remember(appRoot) {
        {
            rootMenu = false
            root = appRoot
            current = appRoot
            notice = null
        }
    }
    val selectExternalRoot = remember(supportsAllFiles, externalRoot, context, allFilesLauncher) {
        {
            rootMenu = false
            if (allFilesGranted) {
                root = externalRoot
                current = externalRoot
                notice = null
            } else {
                // The grant lives in the system settings app, so it is reached
                // through the launcher and re-read on the way back. Only a ROM
                // without either page falls through to the message.
                val opened = allFilesAccessIntents(context).any { intent ->
                    runCatching { allFilesLauncher.launch(intent) }.isSuccess
                }
                if (!opened) {
                    notice = "本机打不开「所有文件访问权限」设置，可以改用 Shizuku 或 root 拿全盘访问。"
                }
            }
        }
    }
    val selectPluginRoot = remember(pluginRoot) {
        {
            rootMenu = false
            // 先确保它存在。目录还没建过时 listFiles() 返回 null，而那条
            // 失败文案说的是「可能缺少所有文件访问权限」—— 对一个我们自己拥有的
            // 私有目录，那是误导。PluginStore 自己也是先 mkdirs() 再列。
            root = pluginRoot
            current = pluginRoot
            notice = null
        }
    }
    val onRefresh: () -> Unit = remember { { reload++ } }
    val onNavigateUp = remember(parentDirectory, root) { { current = parentDirectory ?: root } }
    val onBreadcrumbJump = remember { { target: File -> current = target } }
    FilesPageLayout(
        rootMenu = rootMenuState,
        parentDirectory = parentDirectory,
        onNavigateParent = onNavigateParent,
        onDismissRootMenu = closeRootMenu,
    ) { pageModifier ->
        PageBackdropScaffold(
            title = if (onSelectDirectory == null) "文件" else "选择工作目录",
            // 副标题（当前路径）去掉：顶栏不带副标题，而**面包屑就在下面**（同一屏可见），
            // 路径信息一点没丢。
            onBack = onBack,
            isContentScrolledProvider = isContentScrolled,
            modifier = pageModifier,
            actions = {
                // 三个根 ⇒ 菜单，而不是继续循环。二态时那颗按钮的语义是"切到另一个"，一眼就懂；
                // 三态之后循环按钮必须用文案说明"下一次点会去哪"，而其中一支还带权限闸门（/sdcard），
                // 一个按钮承担不了这些。菜单把三个根一次列全，被闸门挡住的那支也能就地说明。
                Box {
                    PageTopBarAction(
                        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_folder_open),
                        glyphSize = if (useMiuix) 22.dp else 18.dp,
                        contentDescription = "切换目录根（当前：$rootLabel）",
                        onClick = openRootMenu,
                    )
                    ActionMenu(
                        expanded = rootMenu,
                        onDismissRequest = closeRootMenu,
                        overlayPaneTitle = "切换目录根",
                    ) {
                        ActionMenuItem(
                            text = { Text("工作目录") },
                            onClick = selectAppRoot,
                        )
                        ActionMenuItem(
                            text = {
                                Text(if (allFilesGranted) "/sdcard" else "/sdcard（需要所有文件访问权限）")
                            },
                            onClick = selectExternalRoot,
                        )
                        // 插件目录没有闸门：filesDir 是应用自己的目录，文件页本来就能读。
                        if (onSelectDirectory == null) {
                            ActionMenuItem(
                                text = { Text("插件目录") },
                                onClick = selectPluginRoot,
                            )
                        }
                    }
                }
                PageTopBarAction(
                    icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
                    contentDescription = "刷新",
                    onClick = onRefresh,
                )
                if (current != root) {
                    // 夹在当前根之内：/sdcard 的上一级是 /storage/emulated，走出去之后面包屑就
                    // 不是一条祖先链了。
                    PageTopBarAction(
                        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_arrow_up),
                        contentDescription = "上一级",
                        glyphSize = 22.dp,
                        onClick = onNavigateUp,
                    )
                }
            },
        ) { contentModifier, topPadding ->
            val visibleListing = fileListing
            val listPadding = remember(topPadding, bottomPadding) {
                PaddingValues(top = topPadding, bottom = bottomPadding)
            }
            val cardMarginModifier = if (useMiuix) MiuixFilesCardMarginModifier else FilesCardMarginModifier
            LazyColumn(
                state = listState,
                modifier = contentModifier.then(FilesListFrameRateModifier),
                contentPadding = listPadding,
                verticalArrangement = FilesListArrangement,
                cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
            ) {
                item(key = "breadcrumbs", contentType = "files-breadcrumbs") {
                    Breadcrumbs(root = root, current = current, rootLabel = rootLabel, onJump = onBreadcrumbJump)
                }
                if (onSelectDirectory != null) item(key = "choose-workspace", contentType = "files-workspace") {
                    Column(cardMarginModifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Text(current.absolutePath, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        Text("仅对本会话生效，正在运行的任务保留原目录", style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            SuixingTextButton(onClick = { select(null) }, enabled = !saving) { Text("恢复默认") }
                            SuixingTextButton(onClick = { select(current) }, enabled = !saving && !listing && listError == null) {
                                Text("使用此目录")
                            }
                        }
                    }
                }
                if (entries.size >= 8 || query.isNotBlank()) {
                    item(key = "files-search", contentType = "files-search") {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = cardMarginModifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("过滤当前目录（${entries.size} 项）") },
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    SuixingIconButton(onClick = { query = "" }) {
                                        Icon(
                                            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_x),
                                            contentDescription = "清除搜索",
                                            modifier = FilesClearIconModifier,
                                        )
                                    }
                                }
                            } else null,
                        )
                    }
                }
                if (current == root) {
                    item(key = "root-hint", contentType = "files-hint") {
                        SuixingCard(
                            modifier = cardMarginModifier,
                            containerColor = infoCardColor,
                        ) {
                            Text(
                                text = when (root) {
                                    appRoot -> if (allFilesGranted) {
                                        "这里是JAgent的默认工作目录，模型用相对路径读写的文件都在这里。" +
                                            "顶栏的文件夹按钮可以切到 /sdcard。"
                                    } else {
                                        "这里是JAgent的默认工作目录，模型用相对路径读写的文件都在这里。" +
                                            "顶栏的文件夹按钮会带你去开「所有文件访问权限」，开完就能看 /sdcard。"
                                    }

                                    externalRoot ->
                                        "正在浏览 /sdcard：共享存储里的文件都能进。顶栏的文件夹按钮可以回到应用目录。"

                                    // 只读的说明写在这里：这个根是给"看"用的，插件由插件页管理，免得两条写入路径。
                                    else ->
                                        "这是已安装插件所在的目录（应用私有）。每个插件一个子目录，里面的 manifest.json " +
                                            "就是它的说明书；这里只能查看，装卸与开关都在「设置 → 插件与技能」页。"
                                },
                                style = SettingsStyle.description,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (listing || loading) {
                    item(key = "files-loading", contentType = "files-loading") {
                        Box(FilesLoadingBoxModifier, contentAlignment = Alignment.Center) {
                            SuixingCircularProgressIndicator(size = 20.dp, strokeWidth = 2.dp)
                        }
                    }
                }

                listError?.let { message ->
                    item(key = "files-error", contentType = "files-error") {
                        SuixingCard(
                            modifier = cardMarginModifier,
                            containerColor = scheme.errorContainer,
                        ) {
                            Text(
                                text = message,
                                style = SettingsStyle.description,
                                color = scheme.onErrorContainer,
                            )
                        }
                    }
                }

                notice?.let { message ->
                    item(key = "files-notice", contentType = "files-notice") {
                        SuixingCard(
                            modifier = cardMarginModifier,
                            containerColor = scheme.errorContainer,
                        ) {
                            Text(
                                text = message,
                                style = SettingsStyle.description,
                                color = scheme.onErrorContainer,
                            )
                        }
                    }
                }

                if (!listing && entries.isEmpty() && listError == null) {
                    item(key = "files-empty", contentType = "files-empty") {
                        SuixingCard(
                            modifier = cardMarginModifier,
                            containerColor = infoCardColor,
                        ) {
                            Text(
                                text = "这个目录是空的",
                                style = SettingsStyle.sectionTitle,
                            )
                            Spacer(FilesEmptyGapModifier)
                            Text(
                                text = "当前目录下还没有文件；模型创建的文件会显示在这里，也可以点右上角文件夹按钮切换目录。",
                                style = SettingsStyle.description,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (!listing && entries.isNotEmpty() && filteredEntries.isEmpty() && listError == null) {
                    item(key = "files-no-match", contentType = "files-empty") {
                        SuixingCard(
                            modifier = cardMarginModifier,
                            containerColor = infoCardColor,
                        ) {
                            Text(
                                text = "没有匹配的文件",
                                style = SettingsStyle.sectionTitle,
                            )
                            Spacer(FilesEmptyGapModifier)
                            Text(
                                text = "当前目录下没有包含「${query.trim()}」的文件或文件夹。",
                                style = SettingsStyle.description,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (visibleListing != null) items(
                    filteredEntries,
                    key = { it.path },
                    contentType = { if (it.isDirectory) "file-dir" else "file-row" },
                ) { entry ->
                    val onEntryClick = remember(entry, openBrowser) {
                        {
                            if (entry.isDirectory) {
                                // 换目录：旧预览的结果不再有意义，取消在途读取
                                previewJob?.cancel()
                                previewJob = null
                                loading = false
                                current = entry.file
                            } else if (openBrowser != null && browserDocument(entry.path) != null) {
                                previewRequest++
                                previewJob?.cancel()
                                previewJob = null
                                loading = false
                                openBrowser(BrowserTarget.Document(entry.path))
                            } else {
                                val mine = ++previewRequest
                                // 连点 A/B/A：只有最后一次显示，且 loading 只会被**当前**请求清掉
                                // （原来后到的旧请求会把 loading 提前置 false）。
                                previewJob?.cancel()
                                previewJob = scope.launch {
                                    loading = true
                                    try {
                                        val text = withContext(Dispatchers.IO) { readPreview(entry.file) }
                                        if (mine == previewRequest && isActive) preview = entry to text
                                    } finally {
                                        if (mine == previewRequest) loading = false
                                    }
                                }
                            }
                        }
                    }
                    EntryRow(entry, onEntryClick, modifier = Modifier.animateItem())
                }
                item(key = "files-tail", contentType = "files-spacer") { Spacer(FilesTailSpacerModifier) }
            }
        }
    }

    preview?.let { (entry, content) ->
        PreviewDialog(
            name = entry.name,
            // 大小是列目录时算好的那一份：弹窗里再问一次 `File.length()` 又是一次主线程 stat。
            size = remember(entry) { entry.sizeLabel() },
            content = content,
            onDismiss = {
                previewJob?.cancel()
                previewJob = null
                loading = false
                preview = null
            },
            // 复制按钮不关弹窗，而 notice 渲染在弹窗下面的页面里，此刻看不见；
            // 所以失败必须用 Toast 当场告诉用户，notice 只是关窗后还留着的痕迹。
            onCopy = {
                if (!copyToClipboard(context, content)) {
                    val message = "复制失败：系统未允许写入剪贴板"
                    notice = message
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            onReference = { onReference(entry.file) },
        )
    }
}

@Composable
private fun FilesPageLayout(
    rootMenu: State<Boolean>,
    parentDirectory: File?,
    onNavigateParent: (File) -> Unit,
    onDismissRootMenu: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val useMiuix = LocalUseMiuix.current
    val overlayOpen = useMiuix && rootMenu.value
    BackHandler(enabled = overlayOpen) {
        onDismissRootMenu()
    }
    BackHandler(enabled = parentDirectory != null && !overlayOpen) {
        parentDirectory?.let(onNavigateParent)
    }

    // 页面转场需要不透明底，状态栏和导航栏的占位由内层 Scaffold / LazyColumn 处理。
    val accessibility = if (overlayOpen) {
        Modifier.clearAndSetSemantics { hideFromAccessibility() }
    } else Modifier
    if (useMiuix) {
        MiuixScaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { content(accessibility) }
    } else {
        content(accessibility)
    }
}

/** Path segments as tappable chips, so any ancestor is one tap away. */
private val BreadcrumbChipShape = RoundedCornerShape(10.dp)
private val EntryRowContentPadding = PaddingValues(horizontal = SettingsStyle.CardPadding)
private val EntryChevronSlot: @Composable () -> Unit = { RowChevron() }
private val FilesListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val FilesClearIconModifier = Modifier.size(16.dp)
private val FilesListArrangement = Arrangement.spacedBy(10.dp)
private val FilesCardMarginModifier = Modifier.padding(horizontal = SettingsStyle.PageMargin)
private val MiuixFilesCardMarginModifier = Modifier.padding(horizontal = SettingsStyle.MiuixPageMargin)
private val FilesEmptyGapModifier = Modifier.height(6.dp)
private val FilesLoadingBoxModifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
private val FilesTailSpacerModifier = Modifier.height(2.dp)
private val BreadcrumbsRowBaseModifier = Modifier.fillMaxWidth()
private val BreadcrumbChipPaddingModifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
private val BreadcrumbChevronModifier = Modifier.size(16.dp)
private val PreviewTextModifier = Modifier.heightIn(max = 320.dp).preferredFrameRate(FrameRateCategory.High)
private val PreviewTextPaddingModifier = Modifier.padding(12.dp)
private val PreviewCopyIconModifier = Modifier.size(16.dp)
private val PreviewCopyGapModifier = Modifier.width(6.dp)

@Composable
private fun Breadcrumbs(root: File, current: File, rootLabel: String, onJump: (File) -> Unit) {
    val segments = remember(root, current, rootLabel) {
        val tail = ArrayDeque<File>()
        var walk = current
        while (walk != root) {
            val parent = walk.parentFile ?: break
            tail.addFirst(walk)
            walk = parent
        }
        ArrayList<Pair<String, File>>(tail.size + 1).apply {
            add(rootLabel to root)
            for (segment in tail) add(segment.name to segment)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val selectedBg = remember(scheme.primary) { scheme.primary.copy(alpha = 0.14f) }
    val chipShape = if (LocalUseMiuix.current) {
        val corner = miuixScaledCorner(10.dp, LocalMiuixCornerScale.current)
        remember(corner) { RoundedCornerShape(corner) }
    } else {
        BreadcrumbChipShape
    }
    val scrollState = rememberScrollState()
    LaunchedEffect(segments.size, current) {
        if (scrollState.maxValue > 0) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    val pageMargin = SettingsStyle.pageMargin
    val rowModifier = remember(scrollState, pageMargin) {
        BreadcrumbsRowBaseModifier
            .horizontalScroll(scrollState)
            .padding(horizontal = pageMargin)
    }
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        segments.forEachIndexed { index, (label, file) ->
            val last = index == segments.lastIndex
            val click = remember(file, onJump) { { onJump(file) } }
            Box(
                modifier = Modifier
                    .background(if (last) selectedBg else Color.Transparent, chipShape)
                    .suixingClickable(
                        shape = chipShape,
                        onClick = click,
                    )
                    .then(BreadcrumbChipPaddingModifier),
            ) {
                Text(
                    text = label,
                    style = SettingsStyle.controlLabel,
                    maxLines = 1,
                    color = if (last) scheme.primary else scheme.onSurfaceVariant,
                )
            }
            if (!last) {
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = BreadcrumbChevronModifier,
                    tint = scheme.outline,
                )
            }
        }
    }
}

@Composable
private fun EntryRow(entry: FileListingEntry, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val (iconRes, tint) = remember(entry) { iconFor(entry.isDirectory, entry.file.extension) }
    val subtitle = remember(entry) {
        "${entry.sizeLabel()} · ${entry.modifiedLabel()}"
    }
    val icon = com.suixing.agent.ui.components.suixingIcon(iconRes)
    val leadingIcon: @Composable () -> Unit = remember(icon, tint) {
        { SoftIcon(icon, size = 36.dp, tint = tint) }
    }
    // 行本身只有一份实现（Common.SettingRow）。横向 16dp 放进点击区内的 contentPadding，
    // 保留图标和文字的缩进，同时让涟漪铺到列表左右边缘；纵向 12dp、标题 bodyLarge、
    // 副标题 bodySmall 都是全站统一值。
    SettingRow(
        title = entry.name,
        subtitle = subtitle,
        leading = leadingIcon,
        control = if (entry.isDirectory) EntryChevronSlot else null,
        onClick = onClick,
        modifier = modifier,
        contentPadding = EntryRowContentPadding,
        titleMaxLines = 1,
    )
}

@Composable
private fun PreviewDialog(
    name: String,
    size: String,
    content: String,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onReference: () -> Unit,
) {
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = size,
                    style = SettingsStyle.badge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            val previewScroll = rememberScrollState()
            val textModifier = remember(previewScroll) {
                PreviewTextModifier
                    .verticalScroll(previewScroll)
                    .then(PreviewTextPaddingModifier)
            }
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                SelectionContainer {
                    Text(
                        text = content,
                        modifier = textModifier,
                        style = MonoStyle,
                    )
                }
            }
        },
        confirmButton = { scope -> SuixingTextButton(onClick = { scope.closeThen(onDismiss) }) { Text("关闭") } },
        dismissButton = { scope ->
            Row {
                SuixingTextButton(onClick = {
                    scope.closeThen {
                        onDismiss()
                        onReference()
                    }
                }) {
                    Text("引用")
                }
                SuixingTextButton(onClick = onCopy) {
                    Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_copy), contentDescription = null, modifier = PreviewCopyIconModifier)
                    Spacer(PreviewCopyGapModifier)
                    Text("复制")
                }
            }
        },
    )
}

/** Extension-driven icon and colour for file-list rows. */
internal fun iconFor(isDirectory: Boolean, extension: String): Pair<Int, Color> {
    if (isDirectory) return R.drawable.ic_folder to FileTypeColors.folder
    return when (extension.lowercase(Locale.ROOT)) {
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic" -> R.drawable.ic_image to FileTypeColors.image
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "cpp", "h", "rs", "go", "sh",
        "json", "yml", "yaml", "xml", "toml", "gradle", "html", "css", "sql",
        -> R.drawable.ic_file_code to FileTypeColors.code
        "md", "txt", "log", "csv", "ini", "conf", "properties" -> R.drawable.ic_file_text to FileTypeColors.text
        "zip", "tar", "gz", "rar", "7z", "apk", "jar" -> R.drawable.ic_file_archive to FileTypeColors.archive
        "mp3", "wav", "ogg", "flac", "m4a", "aac" -> R.drawable.ic_music to FileTypeColors.audio
        "mp4", "mkv", "mov", "avi", "webm" -> R.drawable.ic_film to FileTypeColors.video
        else -> R.drawable.ic_file to FileTypeColors.other
    }
}

private fun copyToClipboard(context: Context, text: String): Boolean =
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Suixing", text))
    }.isSuccess

internal suspend fun readPreview(file: File): String {
    if (file.length() > MAX_PREVIEW_BYTES) return "（文件超过 ${humanSize(MAX_PREVIEW_BYTES)}，不在预览范围内）"
    return try {
        val bytes = file.inputStream().use { boundedPreviewBytes(it, MAX_PREVIEW_BYTES.toInt()) }
            ?: return "（文件超过 ${humanSize(MAX_PREVIEW_BYTES)}，不在预览范围内）"
        if ((0 until minOf(bytes.size, 4096)).any { bytes[it] == 0.toByte() }) "（二进制文件）" else String(bytes, Charsets.UTF_8)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        "（读取失败：${failure.message ?: failure::class.java.simpleName}）"
    }
}

/** Kept small: every byte ends up in a single Text, and a big blob freezes layout. */
private const val MAX_PREVIEW_BYTES = 20L * 1024L

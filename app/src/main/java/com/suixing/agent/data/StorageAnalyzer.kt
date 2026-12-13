package com.suixing.agent.data

import android.content.Context
import androidx.compose.runtime.Immutable
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Logical storage buckets covering the app's private files, caches, and workspace without overlap. */
internal enum class StorageCategory(
    val title: String,
    val description: String,
    val cleanable: Boolean,
    val managementRoute: String? = null,
    val managementLabel: String? = null,
) {
    ATTACHMENTS(
        title = "附件暂存区",
        description = "选中的文件暂存（inbox）与拍照临时原图",
        cleanable = true,
    ),
    CHATS(
        title = "对话记录",
        description = "聊天消息、历史图片与子任务记录",
        cleanable = false,
        managementRoute = "settings/chats",
        managementLabel = "管理会话",
    ),
    TOOL_OUTPUTS_LOGS(
        title = "工具输出与日志",
        description = "超长工具输出、自动化截图、任务日志与诊断文件",
        cleanable = true,
    ),
    APP_CACHE(
        title = "缓存与更新包",
        description = "下载的安装包、图片缓存与临时运行缓存",
        cleanable = true,
    ),
    WORKSPACE(
        title = "工作区文件",
        description = "Agent 读写的工作区文件（不影响聊天记录）",
        cleanable = false,
        managementRoute = "files",
        managementLabel = "查看文件",
    ),
    SYSTEM_DATA(
        title = "终端环境与配置",
        description = "Linux 终端环境、插件、记忆、画像与设置",
        cleanable = false,
    ),
}

@Immutable
internal data class StorageCategoryReport(
    val category: StorageCategory,
    val bytes: Long,
    val fileCount: Int,
    val detail: String = "",
)

@Immutable
internal data class StorageAnalysisReport(
    val totalBytes: Long,
    val reclaimableBytes: Long,
    val categories: List<StorageCategoryReport>,
    val scannedAtMillis: Long,
)

@Immutable
internal data class StorageCleanupResult(
    val freedBytes: Long,
    val deletedFiles: Int,
)

internal data class StorageRoots(
    val filesDir: File,
    val cacheDir: File,
    val externalFilesDir: File? = null,
    val externalCacheDir: File? = null,
)

internal object StorageAnalyzer {
    private val DIAGNOSTIC_FILE_NAMES = setOf(
        "last-http-error.json",
        "http-dump-full",
        "plugin-trace.log",
        "retry-trace.log",
    )

    private val CHAT_SUBDIRS = setOf("chats", "subagent_records", "deleted-usage")
    private val CHAT_FILES = setOf("usage.json", "conversation-viewports.json", "conversation-reads.json")
    private val TOOL_OUTPUT_SUBDIRS = setOf("toolout", "shots", "jobs")

    fun roots(context: Context): StorageRoots = StorageRoots(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        externalFilesDir = context.getExternalFilesDir(null),
        externalCacheDir = context.externalCacheDir,
    )

    suspend fun analyze(context: Context): StorageAnalysisReport = withContext(Dispatchers.IO) {
        analyze(roots(context))
    }

    internal fun analyze(
        roots: StorageRoots,
        nowMillis: Long = System.currentTimeMillis(),
    ): StorageAnalysisReport {
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalFiles = roots.externalFilesDir?.takeUnless { samePath(it, roots.filesDir) }
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }

        val inboxDir = File(workspaceRoot, "inbox")
        val cameraDir = File(roots.cacheDir, "camera_captures")
        val appUpdatesDir = File(roots.cacheDir, "app_updates")

        // 1. Attachments staging (inbox + camera_captures)
        val inboxStats = measurePath(inboxDir)
        val cameraStats = measurePath(cameraDir)
        val attachmentBytes = inboxStats.bytes + cameraStats.bytes
        val attachmentFiles = inboxStats.files + cameraStats.files
        val attachmentDetail = buildDetail(
            if (inboxStats.bytes > 0L) "暂存文件 ${formatStorageBytes(inboxStats.bytes)}" else null,
            if (cameraStats.bytes > 0L) "拍照临时 ${formatStorageBytes(cameraStats.bytes)}" else null,
        )

        // 2. Chats & subagent transcripts
        var chatBytes = 0L
        var chatFiles = 0
        for (name in CHAT_SUBDIRS) {
            val s = measurePath(File(roots.filesDir, name))
            chatBytes += s.bytes
            chatFiles += s.files
        }
        for (name in CHAT_FILES) {
            val s = measurePath(File(roots.filesDir, name))
            chatBytes += s.bytes
            chatFiles += s.files
        }
        val chatCount = countConversations(File(roots.filesDir, "chats"))
        val chatDetail = if (chatCount > 0) "共 $chatCount 个会话" else ""

        // 3. Tool outputs, automation shots, shell job logs, diagnostic logs
        var toolBytes = 0L
        var toolFiles = 0
        val tooloutStats = measurePath(File(roots.filesDir, "toolout"))
        val shotsStats = measurePath(File(roots.filesDir, "shots"))
        val jobsStats = measurePath(File(roots.filesDir, "jobs"))
        toolBytes += tooloutStats.bytes + shotsStats.bytes + jobsStats.bytes
        toolFiles += tooloutStats.files + shotsStats.files + jobsStats.files
        val diagFiles = listDiagnosticFiles(roots.filesDir)
        for (file in diagFiles) {
            val s = measurePath(file)
            toolBytes += s.bytes
            toolFiles += s.files
        }
        val toolDetail = buildDetail(
            if (tooloutStats.bytes > 0L) "输出 ${formatStorageBytes(tooloutStats.bytes)}" else null,
            if (shotsStats.bytes > 0L) "截图 ${formatStorageBytes(shotsStats.bytes)}" else null,
            if (jobsStats.bytes > 0L) "任务日志 ${formatStorageBytes(jobsStats.bytes)}" else null,
        )

        // 4. App cache + downloaded APK updates (excluding camera_captures already counted above)
        val updatesStats = measurePath(appUpdatesDir)
        val internalCacheStats = measureChildrenExcluding(roots.cacheDir, excludedNames = setOf("camera_captures"))
        val externalCacheStats = distinctExternalCache?.let { measurePath(it) } ?: DirStats.ZERO
        val cacheBytes = internalCacheStats.bytes + externalCacheStats.bytes
        val cacheFiles = internalCacheStats.files + externalCacheStats.files
        val cacheDetail = buildDetail(
            if (updatesStats.bytes > 0L) "安装包 ${formatStorageBytes(updatesStats.bytes)}" else null,
            if (cacheBytes - updatesStats.bytes > 0L) "图片与运行缓存 ${formatStorageBytes(cacheBytes - updatesStats.bytes)}" else null,
        )

        // 5. Workspace files (externalFilesDir excluding inbox)
        val workspaceStats = distinctExternalFiles?.let {
            measureChildrenExcluding(it, excludedNames = setOf("inbox"))
        } ?: DirStats.ZERO

        // 6. Remaining filesDir contents (Linux rootfs, plugins, skills, settings, memory, profile, etc.)
        val excludedFromSystem = buildSet {
            addAll(CHAT_SUBDIRS)
            addAll(CHAT_FILES)
            addAll(TOOL_OUTPUT_SUBDIRS)
            addAll(DIAGNOSTIC_FILE_NAMES)
            if (distinctExternalFiles == null) add("inbox")
        }
        val systemStats = measureChildrenExcluding(
            roots.filesDir,
            excludedNames = excludedFromSystem,
            excludeLogFiles = true,
        )
        val linuxStats = measurePath(File(roots.filesDir, "linux"))
        val systemDetail = if (linuxStats.bytes > 0L) {
            "含 Linux 终端环境 ${formatStorageBytes(linuxStats.bytes)}"
        } else {
            ""
        }

        val reports = listOf(
            StorageCategoryReport(StorageCategory.ATTACHMENTS, attachmentBytes, attachmentFiles, attachmentDetail),
            StorageCategoryReport(StorageCategory.CHATS, chatBytes, chatFiles, chatDetail),
            StorageCategoryReport(StorageCategory.TOOL_OUTPUTS_LOGS, toolBytes, toolFiles, toolDetail),
            StorageCategoryReport(StorageCategory.APP_CACHE, cacheBytes, cacheFiles, cacheDetail),
            StorageCategoryReport(StorageCategory.WORKSPACE, workspaceStats.bytes, workspaceStats.files),
            StorageCategoryReport(StorageCategory.SYSTEM_DATA, systemStats.bytes, systemStats.files, systemDetail),
        )
        val totalBytes = reports.sumOf { it.bytes }
        val reclaimableBytes = reports.filter { it.category.cleanable }.sumOf { it.bytes }
        return StorageAnalysisReport(
            totalBytes = totalBytes,
            reclaimableBytes = reclaimableBytes,
            categories = reports,
            scannedAtMillis = nowMillis,
        )
    }

    suspend fun clearCategory(
        context: Context,
        category: StorageCategory,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearCategory(
            roots = roots(context),
            category = category,
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
        )
    }

    suspend fun clearAllReclaimable(
        context: Context,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearAllReclaimable(
            roots = roots(context),
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
        )
    }

    internal fun clearAllReclaimable(
        roots: StorageRoots,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
    ): StorageCleanupResult {
        var freed = 0L
        var deleted = 0
        for (category in StorageCategory.entries) {
            if (!category.cleanable) continue
            val res = clearCategory(roots, category, skipActiveUpdateDownloads, skipActiveJobs)
            freed += res.freedBytes
            deleted += res.deletedFiles
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted)
    }

    internal fun clearCategory(
        roots: StorageRoots,
        category: StorageCategory,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
    ): StorageCleanupResult {
        if (!category.cleanable) return StorageCleanupResult(0L, 0)
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }
        var freed = 0L
        var deleted = 0

        fun add(stats: DirStats) {
            freed += stats.bytes
            deleted += stats.files
        }

        when (category) {
            StorageCategory.ATTACHMENTS -> {
                add(deleteChildren(File(workspaceRoot, "inbox")))
                add(deleteChildren(File(roots.cacheDir, "camera_captures")))
            }
            StorageCategory.TOOL_OUTPUTS_LOGS -> {
                add(deleteChildren(File(roots.filesDir, "toolout")))
                add(deleteChildren(File(roots.filesDir, "shots")))
                if (!skipActiveJobs) {
                    add(deleteChildren(File(roots.filesDir, "jobs")))
                }
                for (file in listDiagnosticFiles(roots.filesDir)) {
                    val len = if (file.isFile) file.length().coerceAtLeast(0L) else 0L
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        freed += len
                        deleted++
                    }
                }
            }
            StorageCategory.APP_CACHE -> {
                val excluded = buildSet {
                    add("camera_captures")
                    if (skipActiveUpdateDownloads) add("app_updates")
                }
                add(deleteChildrenExcluding(roots.cacheDir, excludedNames = excluded))
                if (distinctExternalCache != null) {
                    add(deleteChildren(distinctExternalCache))
                }
            }
            StorageCategory.CHATS,
            StorageCategory.WORKSPACE,
            StorageCategory.SYSTEM_DATA,
            -> Unit
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted)
    }

    private fun countConversations(chatsDir: File): Int {
        if (!chatsDir.isDirectory) return 0
        val storeDir = File(chatsDir, "store")
        if (storeDir.isDirectory) {
            val ids = HashSet<String>()
            storeDir.listFiles()?.forEach { file ->
                val name = file.name
                if (name.endsWith(".jsonl") || name.endsWith(".meta.json")) {
                    val id = name.substringBefore('.')
                    if (id.isNotEmpty()) ids.add(id)
                }
            }
            if (ids.isNotEmpty()) return ids.size
        }
        return chatsDir.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
    }

    private fun listDiagnosticFiles(filesDir: File): List<File> {
        if (!filesDir.isDirectory) return emptyList()
        val children = filesDir.listFiles() ?: return emptyList()
        return children.filter { file ->
            file.isFile && (file.name in DIAGNOSTIC_FILE_NAMES || file.name.endsWith(".log"))
        }
    }

    private fun samePath(a: File, b: File): Boolean =
        runCatching { a.canonicalPath == b.canonicalPath }.getOrDefault(a.absolutePath == b.absolutePath)

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun measureChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        excludeLogFiles: Boolean = false,
    ): DirStats {
        if (!dir.isDirectory) return DirStats.ZERO
        val children = dir.listFiles() ?: return DirStats.ZERO
        var bytes = 0L
        var files = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            if (excludeLogFiles && child.isFile && child.name.endsWith(".log")) continue
            val s = measurePath(child)
            bytes += s.bytes
            files += s.files
        }
        return DirStats(bytes, files)
    }

    private fun measurePath(root: File): DirStats {
        if (!root.exists() || isSymlink(root)) return DirStats.ZERO
        if (root.isFile) return DirStats(root.length().coerceAtLeast(0L), 1)
        var bytes = 0L
        var files = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (isSymlink(child)) continue
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    bytes += child.length().coerceAtLeast(0L)
                    files++
                }
            }
        }
        return DirStats(bytes, files)
    }

    private fun deleteChildren(dir: File): DirStats = deleteChildrenExcluding(dir, emptySet())

    private fun deleteChildrenExcluding(dir: File, excludedNames: Set<String>): DirStats {
        if (!dir.isDirectory) return DirStats.ZERO
        val children = dir.listFiles() ?: return DirStats.ZERO
        var bytes = 0L
        var files = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            val s = deleteTree(child)
            bytes += s.bytes
            files += s.files
        }
        return DirStats(bytes, files)
    }

    private fun deleteTree(target: File): DirStats {
        if (!target.exists()) return DirStats.ZERO
        if (isSymlink(target) || target.isFile) {
            val len = if (target.isFile && !isSymlink(target)) target.length().coerceAtLeast(0L) else 0L
            return if (runCatching { target.delete() }.getOrDefault(false)) DirStats(len, 1) else DirStats.ZERO
        }
        var bytes = 0L
        var files = 0
        val children = target.listFiles()
        if (children != null) {
            for (child in children) {
                val s = deleteTree(child)
                bytes += s.bytes
                files += s.files
            }
        }
        try {
            target.delete()
        } catch (_: Throwable) {
        }
        return DirStats(bytes, files)
    }

    private fun buildDetail(vararg parts: String?): String =
        parts.filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")

    private data class DirStats(val bytes: Long, val files: Int) {
        companion object {
            val ZERO = DirStats(0L, 0)
        }
    }
}

internal fun formatStorageBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe < 1024L) return "$safe B"
    val kb = safe / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

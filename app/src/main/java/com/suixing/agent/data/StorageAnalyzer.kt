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
        description = "超长工具输出、截图、任务日志与临时诊断文件",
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
    val reclaimableFiles: Int,
    val categories: List<StorageCategoryReport>,
    val scannedAtMillis: Long,
)

@Immutable
internal data class StorageCleanupResult(
    val freedBytes: Long,
    val deletedFiles: Int,
    val skippedFiles: Int = 0,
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
        "plugin-trace.log.1",
        "retry-trace.log",
        "profile.md.bak",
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

    suspend fun analyze(
        context: Context,
        protectedPaths: Set<String> = emptySet(),
    ): StorageAnalysisReport = withContext(Dispatchers.IO) {
        analyze(roots(context), protectedPaths = protectedPaths)
    }

    internal fun analyze(
        roots: StorageRoots,
        nowMillis: Long = System.currentTimeMillis(),
        protectedPaths: Set<String> = emptySet(),
    ): StorageAnalysisReport {
        val canonicalProtected = canonicalizePaths(protectedPaths)
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalFiles = roots.externalFilesDir?.takeUnless { samePath(it, roots.filesDir) }
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }

        val inboxDir = File(workspaceRoot, "inbox")
        val cameraDir = File(roots.cacheDir, "camera_captures")
        val appUpdatesDir = File(roots.cacheDir, "app_updates")

        // 1. Attachments staging (inbox + camera_captures)
        val inboxStats = measurePath(inboxDir, canonicalProtected)
        val cameraStats = measurePath(cameraDir, canonicalProtected)
        val attachmentBytes = inboxStats.bytes + cameraStats.bytes
        val attachmentFiles = inboxStats.files + cameraStats.files
        val attachmentDetail = buildDetail(
            if (inboxStats.files > 0) "暂存文件 ${formatStorageBytes(inboxStats.bytes)}" else null,
            if (cameraStats.files > 0) "拍照临时 ${formatStorageBytes(cameraStats.bytes)}" else null,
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

        // 3. Tool outputs, automation shots, finished shell job logs, diagnostic/temp files
        val tooloutStats = measurePath(File(roots.filesDir, "toolout"), canonicalProtected)
        val shotsStats = measurePath(File(roots.filesDir, "shots"), canonicalProtected)
        val jobsStats = measurePath(File(roots.filesDir, "jobs"), canonicalProtected)
        val diagFiles = listDiagnosticFiles(roots.filesDir)
        var diagBytes = 0L
        var diagCount = 0
        for (file in diagFiles) {
            if (canonicalPathOf(file) in canonicalProtected) continue
            val s = measurePath(file)
            diagBytes += s.bytes
            diagCount += s.files
        }
        val toolBytes = tooloutStats.bytes + shotsStats.bytes + jobsStats.bytes + diagBytes
        val toolFiles = tooloutStats.files + shotsStats.files + jobsStats.files + diagCount
        val toolDetail = buildDetail(
            if (tooloutStats.files > 0) "输出 ${formatStorageBytes(tooloutStats.bytes)}" else null,
            if (shotsStats.files > 0) "截图 ${formatStorageBytes(shotsStats.bytes)}" else null,
            if (jobsStats.files > 0) "任务日志 ${formatStorageBytes(jobsStats.bytes)}" else null,
            if (diagCount > 0) "日志与临时 ${formatStorageBytes(diagBytes)}" else null,
        )

        // 4. App cache + downloaded APK updates (excluding camera_captures already counted above)
        val updatesStats = measurePath(appUpdatesDir, canonicalProtected)
        val internalCacheStats = measureChildrenExcluding(
            roots.cacheDir,
            excludedNames = setOf("camera_captures"),
            protectedPaths = canonicalProtected,
        )
        val externalCacheStats = distinctExternalCache?.let { measurePath(it, canonicalProtected) } ?: DirStats.ZERO
        val cacheBytes = internalCacheStats.bytes + externalCacheStats.bytes
        val cacheFiles = internalCacheStats.files + externalCacheStats.files
        val otherCacheBytes = (cacheBytes - updatesStats.bytes).coerceAtLeast(0L)
        val cacheDetail = buildDetail(
            if (updatesStats.files > 0) "安装包 ${formatStorageBytes(updatesStats.bytes)}" else null,
            if (otherCacheBytes > 0L || (cacheFiles - updatesStats.files) > 0) {
                "图片与运行缓存 ${formatStorageBytes(otherCacheBytes)}"
            } else {
                null
            },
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
            excludeDiagnosticTempFiles = true,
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
        val cleanableReports = reports.filter { it.category.cleanable }
        val reclaimableBytes = cleanableReports.sumOf { it.bytes }
        val reclaimableFiles = cleanableReports.sumOf { it.fileCount }
        return StorageAnalysisReport(
            totalBytes = totalBytes,
            reclaimableBytes = reclaimableBytes,
            reclaimableFiles = reclaimableFiles,
            categories = reports,
            scannedAtMillis = nowMillis,
        )
    }

    suspend fun clearCategory(
        context: Context,
        category: StorageCategory,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearCategory(
            roots = roots(context),
            category = category,
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
            protectedPaths = protectedPaths,
        )
    }

    suspend fun clearAllReclaimable(
        context: Context,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearAllReclaimable(
            roots = roots(context),
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
            protectedPaths = protectedPaths,
        )
    }

    internal fun clearAllReclaimable(
        roots: StorageRoots,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
    ): StorageCleanupResult {
        var freed = 0L
        var deleted = 0
        var skipped = 0
        for (category in StorageCategory.entries) {
            if (!category.cleanable) continue
            val res = clearCategory(roots, category, skipActiveUpdateDownloads, skipActiveJobs, protectedPaths)
            freed += res.freedBytes
            deleted += res.deletedFiles
            skipped += res.skippedFiles
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted, skippedFiles = skipped)
    }

    internal fun clearCategory(
        roots: StorageRoots,
        category: StorageCategory,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
    ): StorageCleanupResult {
        if (!category.cleanable) return StorageCleanupResult(0L, 0, 0)
        val canonicalProtected = canonicalizePaths(protectedPaths)
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }
        var freed = 0L
        var deleted = 0
        var skipped = 0

        fun add(stats: DeleteStats) {
            freed += stats.bytes
            deleted += stats.files
            skipped += stats.skipped
        }

        when (category) {
            StorageCategory.ATTACHMENTS -> {
                add(deleteChildren(File(workspaceRoot, "inbox"), canonicalProtected))
                add(deleteChildren(File(roots.cacheDir, "camera_captures"), canonicalProtected))
            }
            StorageCategory.TOOL_OUTPUTS_LOGS -> {
                add(deleteChildren(File(roots.filesDir, "toolout"), canonicalProtected))
                add(deleteChildren(File(roots.filesDir, "shots"), canonicalProtected))
                if (!skipActiveJobs) {
                    add(deleteChildren(File(roots.filesDir, "jobs"), canonicalProtected))
                }
                for (file in listDiagnosticFiles(roots.filesDir)) {
                    if (canonicalPathOf(file) in canonicalProtected) {
                        skipped++
                        continue
                    }
                    val len = if (file.isFile) file.length().coerceAtLeast(0L) else 0L
                    if (forceDeleteFile(file)) {
                        freed += len
                        deleted++
                    } else {
                        skipped++
                    }
                }
            }
            StorageCategory.APP_CACHE -> {
                val excluded = buildSet {
                    add("camera_captures")
                    if (skipActiveUpdateDownloads) add("app_updates")
                }
                add(deleteChildrenExcluding(roots.cacheDir, excludedNames = excluded, protectedPaths = canonicalProtected))
                if (distinctExternalCache != null) {
                    add(deleteChildren(distinctExternalCache, canonicalProtected))
                }
            }
            StorageCategory.CHATS,
            StorageCategory.WORKSPACE,
            StorageCategory.SYSTEM_DATA,
            -> Unit
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted, skippedFiles = skipped)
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

    private fun isDiagnosticOrTempFile(file: File): Boolean {
        if (!file.isFile) return false
        val name = file.name
        return name in DIAGNOSTIC_FILE_NAMES ||
            name.endsWith(".log") ||
            name.contains(".log.") ||
            name.endsWith(".tmp") ||
            name.endsWith(".part") ||
            name.endsWith(".bak")
    }

    private fun listDiagnosticFiles(filesDir: File): List<File> {
        if (!filesDir.isDirectory) return emptyList()
        val children = filesDir.listFiles() ?: return emptyList()
        return children.filter(::isDiagnosticOrTempFile)
    }

    private fun canonicalPathOf(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun canonicalizePaths(paths: Set<String>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        return paths.mapTo(HashSet(paths.size)) { canonicalPathOf(File(it)) }
    }

    private fun samePath(a: File, b: File): Boolean =
        canonicalPathOf(a) == canonicalPathOf(b)

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun forceDeleteFile(file: File): Boolean {
        if (runCatching { file.delete() }.getOrDefault(false)) return true
        return runCatching {
            file.setWritable(true)
            file.delete()
        }.getOrDefault(false)
    }

    private fun measureChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        excludeDiagnosticTempFiles: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
    ): DirStats {
        if (!dir.isDirectory) return DirStats.ZERO
        val children = dir.listFiles() ?: return DirStats.ZERO
        var bytes = 0L
        var files = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            if (excludeDiagnosticTempFiles && isDiagnosticOrTempFile(child)) continue
            val s = measurePath(child, protectedPaths)
            bytes += s.bytes
            files += s.files
        }
        return DirStats(bytes, files)
    }

    private fun measurePath(root: File, protectedPaths: Set<String> = emptySet()): DirStats {
        if (!root.exists() || isSymlink(root)) return DirStats.ZERO
        if (protectedPaths.isNotEmpty() && canonicalPathOf(root) in protectedPaths) return DirStats.ZERO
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
                if (protectedPaths.isNotEmpty() && canonicalPathOf(child) in protectedPaths) continue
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

    private fun deleteChildren(dir: File, protectedPaths: Set<String> = emptySet()): DeleteStats =
        deleteChildrenExcluding(dir, emptySet(), protectedPaths)

    private fun deleteChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        protectedPaths: Set<String> = emptySet(),
    ): DeleteStats {
        if (!dir.isDirectory) return DeleteStats.ZERO
        val children = dir.listFiles() ?: return DeleteStats.ZERO
        var bytes = 0L
        var files = 0
        var skipped = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            val s = deleteTree(child, protectedPaths)
            bytes += s.bytes
            files += s.files
            skipped += s.skipped
        }
        return DeleteStats(bytes, files, skipped)
    }

    private fun deleteTree(target: File, protectedPaths: Set<String> = emptySet()): DeleteStats {
        if (!target.exists()) return DeleteStats.ZERO
        if (protectedPaths.isNotEmpty() && canonicalPathOf(target) in protectedPaths) {
            return DeleteStats(0L, 0, skipped = 1)
        }
        if (isSymlink(target) || target.isFile) {
            val len = if (target.isFile && !isSymlink(target)) target.length().coerceAtLeast(0L) else 0L
            return if (forceDeleteFile(target)) {
                DeleteStats(len, 1, 0)
            } else {
                DeleteStats(0L, 0, 1)
            }
        }
        var bytes = 0L
        var files = 0
        var skipped = 0
        val children = target.listFiles()
        if (children != null) {
            for (child in children) {
                val s = deleteTree(child, protectedPaths)
                bytes += s.bytes
                files += s.files
                skipped += s.skipped
            }
        }
        if (skipped == 0) {
            try {
                target.delete()
            } catch (_: Throwable) {
            }
        }
        return DeleteStats(bytes, files, skipped)
    }

    private fun buildDetail(vararg parts: String?): String =
        parts.filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")

    private data class DirStats(val bytes: Long, val files: Int) {
        companion object {
            val ZERO = DirStats(0L, 0)
        }
    }

    private data class DeleteStats(val bytes: Long, val files: Int, val skipped: Int) {
        companion object {
            val ZERO = DeleteStats(0L, 0, 0)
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

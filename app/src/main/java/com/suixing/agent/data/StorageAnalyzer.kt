package com.suixing.agent.data

import android.content.Context
import androidx.compose.runtime.Immutable
import com.suixing.agent.capability.Shell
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
        description = "已选文件暂存与拍照临时原图",
        cleanable = true,
    ),
    CHATS(
        title = "对话记录",
        description = "聊天消息、历史图片与子任务记录",
        cleanable = false,
        managementRoute = "settings/chats",
        managementLabel = "管理",
    ),
    TOOL_OUTPUTS_LOGS(
        title = "工具输出与日志",
        description = "工具输出、截图、任务日志与临时文件",
        cleanable = true,
    ),
    APP_CACHE(
        title = "缓存与更新包",
        description = "下载的安装包、图片与运行缓存",
        cleanable = true,
    ),
    WORKSPACE(
        title = "工作区文件",
        description = "Agent 读写的工作区文件",
        cleanable = false,
        managementRoute = "files",
        managementLabel = "查看",
    ),
    SYSTEM_DATA(
        title = "终端环境与配置",
        description = "Linux 终端环境、插件、记忆与设置",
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

    @Volatile
    internal var lastReport: StorageAnalysisReport? = null
        private set

    fun roots(context: Context): StorageRoots = StorageRoots(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        externalFilesDir = context.getExternalFilesDir(null),
        externalCacheDir = context.externalCacheDir,
    )

    suspend fun analyze(
        context: Context,
        protectedPaths: Set<String> = emptySet(),
        canUseRoot: Boolean = false,
    ): StorageAnalysisReport = withContext(Dispatchers.IO) {
        analyze(roots(context), protectedPaths = protectedPaths, canUseRoot = canUseRoot).also {
            lastReport = it
        }
    }

    internal fun analyze(
        roots: StorageRoots,
        nowMillis: Long = System.currentTimeMillis(),
        protectedPaths: Set<String> = emptySet(),
        canUseRoot: Boolean = false,
    ): StorageAnalysisReport {
        val canonicalProtected = canonicalizePaths(protectedPaths)
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalFiles = roots.externalFilesDir?.takeUnless { samePath(it, roots.filesDir) }
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }

        val inboxDir = File(workspaceRoot, "inbox")
        val cameraDir = File(roots.cacheDir, "camera_captures")
        val appUpdatesDir = File(roots.cacheDir, "app_updates")

        var unremovableBytes = 0L
        var unremovableFiles = 0

        fun absorbUnremovable(stats: CleanableMeasureStats) {
            unremovableBytes += stats.unremovableBytes
            unremovableFiles += stats.unremovableFiles
        }

        // 1. Attachments staging (inbox + camera_captures)
        val inboxStats = measureCleanablePath(inboxDir, canonicalProtected, canUseRoot)
        val cameraStats = measureCleanablePath(cameraDir, canonicalProtected, canUseRoot)
        absorbUnremovable(inboxStats)
        absorbUnremovable(cameraStats)
        val attachmentBytes = inboxStats.cleanableBytes + cameraStats.cleanableBytes
        val attachmentFiles = inboxStats.cleanableFiles + cameraStats.cleanableFiles
        val attachmentDetail = buildDetail(
            if (inboxStats.cleanableFiles > 0) "暂存 ${formatStorageBytes(inboxStats.cleanableBytes)}" else null,
            if (cameraStats.cleanableFiles > 0) "拍照临时 ${formatStorageBytes(cameraStats.cleanableBytes)}" else null,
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
        val tooloutStats = measureCleanablePath(File(roots.filesDir, "toolout"), canonicalProtected, canUseRoot)
        val shotsStats = measureCleanablePath(File(roots.filesDir, "shots"), canonicalProtected, canUseRoot)
        val jobsStats = measureCleanablePath(File(roots.filesDir, "jobs"), canonicalProtected, canUseRoot)
        absorbUnremovable(tooloutStats)
        absorbUnremovable(shotsStats)
        absorbUnremovable(jobsStats)
        val diagFiles = listDiagnosticFiles(roots.filesDir)
        var diagBytes = 0L
        var diagCount = 0
        for (file in diagFiles) {
            val s = measureCleanablePath(file, canonicalProtected, canUseRoot)
            absorbUnremovable(s)
            diagBytes += s.cleanableBytes
            diagCount += s.cleanableFiles
        }
        val toolBytes = tooloutStats.cleanableBytes + shotsStats.cleanableBytes + jobsStats.cleanableBytes + diagBytes
        val toolFiles = tooloutStats.cleanableFiles + shotsStats.cleanableFiles + jobsStats.cleanableFiles + diagCount
        val toolDetail = buildDetail(
            if (tooloutStats.cleanableFiles > 0) "输出 ${formatStorageBytes(tooloutStats.cleanableBytes)}" else null,
            if (shotsStats.cleanableFiles > 0) "截图 ${formatStorageBytes(shotsStats.cleanableBytes)}" else null,
            if (jobsStats.cleanableFiles > 0) "任务日志 ${formatStorageBytes(jobsStats.cleanableBytes)}" else null,
            if (diagCount > 0) "日志与临时 ${formatStorageBytes(diagBytes)}" else null,
        )

        // 4. App cache + downloaded APK updates (excluding camera_captures already counted above)
        val updatesStats = measureCleanablePath(appUpdatesDir, canonicalProtected, canUseRoot)
        val internalCacheStats = measureCleanableChildrenExcluding(
            roots.cacheDir,
            excludedNames = setOf("camera_captures"),
            protectedPaths = canonicalProtected,
            canUseRoot = canUseRoot,
        )
        val externalCacheStats = distinctExternalCache?.let {
            measureCleanablePath(it, canonicalProtected, canUseRoot)
        } ?: CleanableMeasureStats.ZERO
        absorbUnremovable(internalCacheStats)
        absorbUnremovable(externalCacheStats)
        val cacheBytes = internalCacheStats.cleanableBytes + externalCacheStats.cleanableBytes
        val cacheFiles = internalCacheStats.cleanableFiles + externalCacheStats.cleanableFiles
        val otherCacheBytes = (cacheBytes - updatesStats.cleanableBytes).coerceAtLeast(0L)
        val cacheDetail = buildDetail(
            if (updatesStats.cleanableFiles > 0) "安装包 ${formatStorageBytes(updatesStats.cleanableBytes)}" else null,
            if (otherCacheBytes > 0L || (cacheFiles - updatesStats.cleanableFiles) > 0) {
                "图片与缓存 ${formatStorageBytes(otherCacheBytes)}"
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
        val totalSystemBytes = systemStats.bytes + unremovableBytes
        val totalSystemFiles = systemStats.files + unremovableFiles
        val systemDetail = buildDetail(
            if (linuxStats.bytes > 0L) "Linux 环境 ${formatStorageBytes(linuxStats.bytes)}" else null,
            if (unremovableBytes > 0L) "受限/占用 ${formatStorageBytes(unremovableBytes)}" else null,
        )

        val reports = listOf(
            StorageCategoryReport(StorageCategory.ATTACHMENTS, attachmentBytes, attachmentFiles, attachmentDetail),
            StorageCategoryReport(StorageCategory.CHATS, chatBytes, chatFiles, chatDetail),
            StorageCategoryReport(StorageCategory.TOOL_OUTPUTS_LOGS, toolBytes, toolFiles, toolDetail),
            StorageCategoryReport(StorageCategory.APP_CACHE, cacheBytes, cacheFiles, cacheDetail),
            StorageCategoryReport(StorageCategory.WORKSPACE, workspaceStats.bytes, workspaceStats.files),
            StorageCategoryReport(StorageCategory.SYSTEM_DATA, totalSystemBytes, totalSystemFiles, systemDetail),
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
        allowRootFallback: Boolean = false,
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearCategory(
            roots = roots(context),
            category = category,
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
            protectedPaths = protectedPaths,
            privilegedDeleter = if (allowRootFallback) ::deleteViaRootShell else null,
        )
    }

    suspend fun clearAllReclaimable(
        context: Context,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
        allowRootFallback: Boolean = false,
    ): StorageCleanupResult = withContext(Dispatchers.IO) {
        clearAllReclaimable(
            roots = roots(context),
            skipActiveUpdateDownloads = skipActiveUpdateDownloads,
            skipActiveJobs = skipActiveJobs,
            protectedPaths = protectedPaths,
            privilegedDeleter = if (allowRootFallback) ::deleteViaRootShell else null,
        )
    }

    internal suspend fun clearAllReclaimable(
        roots: StorageRoots,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
        privilegedDeleter: (suspend (List<File>) -> Unit)? = null,
    ): StorageCleanupResult {
        var freed = 0L
        var deleted = 0
        var skipped = 0
        for (category in StorageCategory.entries) {
            if (!category.cleanable) continue
            val res = clearCategory(
                roots = roots,
                category = category,
                skipActiveUpdateDownloads = skipActiveUpdateDownloads,
                skipActiveJobs = skipActiveJobs,
                protectedPaths = protectedPaths,
                privilegedDeleter = privilegedDeleter,
            )
            freed += res.freedBytes
            deleted += res.deletedFiles
            skipped += res.skippedFiles
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted, skippedFiles = skipped)
    }

    internal suspend fun clearCategory(
        roots: StorageRoots,
        category: StorageCategory,
        skipActiveUpdateDownloads: Boolean = false,
        skipActiveJobs: Boolean = false,
        protectedPaths: Set<String> = emptySet(),
        privilegedDeleter: (suspend (List<File>) -> Unit)? = null,
    ): StorageCleanupResult {
        if (!category.cleanable) return StorageCleanupResult(0L, 0, 0)
        val canonicalProtected = canonicalizePaths(protectedPaths)
        val workspaceRoot = roots.externalFilesDir ?: roots.filesDir
        val distinctExternalCache = roots.externalCacheDir?.takeUnless { samePath(it, roots.cacheDir) }
        var freed = 0L
        var deleted = 0
        var skipped = 0
        val failedTargets = ArrayList<File>()

        fun add(stats: DeleteStats) {
            freed += stats.bytes
            deleted += stats.files
            skipped += stats.skipped
        }

        val allowedParentDirs = ArrayList<File>(4)
        when (category) {
            StorageCategory.ATTACHMENTS -> {
                val inbox = File(workspaceRoot, "inbox")
                val camera = File(roots.cacheDir, "camera_captures")
                allowedParentDirs.add(inbox)
                allowedParentDirs.add(camera)
                add(deleteChildren(inbox, canonicalProtected, failedTargets))
                add(deleteChildren(camera, canonicalProtected, failedTargets))
            }
            StorageCategory.TOOL_OUTPUTS_LOGS -> {
                val toolout = File(roots.filesDir, "toolout")
                val shots = File(roots.filesDir, "shots")
                val jobs = File(roots.filesDir, "jobs")
                allowedParentDirs.add(toolout)
                allowedParentDirs.add(shots)
                allowedParentDirs.add(roots.filesDir)
                add(deleteChildren(toolout, canonicalProtected, failedTargets))
                add(deleteChildren(shots, canonicalProtected, failedTargets))
                if (!skipActiveJobs) {
                    allowedParentDirs.add(jobs)
                    add(deleteChildren(jobs, canonicalProtected, failedTargets))
                }
                for (file in listDiagnosticFiles(roots.filesDir)) {
                    if (canonicalPathOf(file) in canonicalProtected) continue
                    val len = if (file.isFile) file.length().coerceAtLeast(0L) else 0L
                    if (forceDeleteFile(file)) {
                        freed += len
                        deleted++
                    } else {
                        failedTargets.add(file)
                        skipped++
                    }
                }
            }
            StorageCategory.APP_CACHE -> {
                val excluded = buildSet {
                    add("camera_captures")
                    if (skipActiveUpdateDownloads) add("app_updates")
                }
                allowedParentDirs.add(roots.cacheDir)
                add(deleteChildrenExcluding(roots.cacheDir, excludedNames = excluded, protectedPaths = canonicalProtected, failedTargets = failedTargets))
                if (distinctExternalCache != null) {
                    allowedParentDirs.add(distinctExternalCache)
                    add(deleteChildren(distinctExternalCache, canonicalProtected, failedTargets))
                }
            }
            StorageCategory.CHATS,
            StorageCategory.WORKSPACE,
            StorageCategory.SYSTEM_DATA,
            -> Unit
        }

        // If normal app-UID deletion hit root-owned subdirectories (e.g. legacy root tool leftovers inside toolout/),
        // safely remove those exact strictly-scoped children via root shell and recalculate actual freed bytes.
        if (failedTargets.isNotEmpty() && privilegedDeleter != null) {
            val safeTargets = deduplicateTopmostTargets(failedTargets)
                .filter { target -> isStrictlyInsideAny(target, allowedParentDirs) && canonicalPathOf(target) !in canonicalProtected }
            if (safeTargets.isNotEmpty()) {
                val beforeStats = safeTargets.map { it to measurePath(it) }
                try {
                    privilegedDeleter(safeTargets)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                }
                var privFreed = 0L
                var privDeleted = 0
                for ((target, before) in beforeStats) {
                    val after = if (target.exists()) measurePath(target) else DirStats.ZERO
                    privFreed += (before.bytes - after.bytes).coerceAtLeast(0L)
                    privDeleted += (before.files - after.files).coerceAtLeast(0)
                }
                freed += privFreed
                deleted += privDeleted
                skipped = (skipped - privDeleted).coerceAtLeast(0)
            }
        }
        return StorageCleanupResult(freedBytes = freed, deletedFiles = deleted, skippedFiles = skipped)
    }

    private suspend fun deleteViaRootShell(targets: List<File>) {
        if (targets.isEmpty()) return
        val quoted = targets.joinToString(" ") { singleQuotePosix(it.absolutePath) }
        Shell.root("rm -rf -- $quoted")
    }

    private fun singleQuotePosix(path: String): String =
        "'" + path.replace("'", "'\"'\"'") + "'"

    private fun isStrictlyInsideAny(target: File, allowedParents: List<File>): Boolean {
        val targetCanon = canonicalPathOf(target)
        for (parent in allowedParents) {
            val parentCanon = canonicalPathOf(parent)
            if (targetCanon != parentCanon && targetCanon.startsWith("$parentCanon${File.separator}")) {
                return true
            }
        }
        return false
    }

    private fun deduplicateTopmostTargets(targets: List<File>): List<File> {
        val unique = targets.distinctBy(::canonicalPathOf).sortedBy { canonicalPathOf(it).length }
        val result = ArrayList<File>(unique.size)
        for (candidate in unique) {
            val candidateCanon = canonicalPathOf(candidate)
            val coveredByParent = result.any { existing ->
                val existingCanon = canonicalPathOf(existing)
                candidateCanon == existingCanon || candidateCanon.startsWith("$existingCanon${File.separator}")
            }
            if (!coveredByParent) result.add(candidate)
        }
        return result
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

    private fun isParentWritable(file: File): Boolean =
        runCatching { file.parentFile?.canWrite() == true }.getOrDefault(false)

    private fun measureCleanableChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        protectedPaths: Set<String>,
        canUseRoot: Boolean,
    ): CleanableMeasureStats {
        if (!dir.isDirectory) return CleanableMeasureStats.ZERO
        val children = dir.listFiles() ?: return CleanableMeasureStats.ZERO
        var cBytes = 0L
        var cFiles = 0
        var uBytes = 0L
        var uFiles = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            val s = measureCleanablePath(child, protectedPaths, canUseRoot)
            cBytes += s.cleanableBytes
            cFiles += s.cleanableFiles
            uBytes += s.unremovableBytes
            uFiles += s.unremovableFiles
        }
        return CleanableMeasureStats(cBytes, cFiles, uBytes, uFiles)
    }

    private fun measureCleanablePath(
        root: File,
        protectedPaths: Set<String>,
        canUseRoot: Boolean,
    ): CleanableMeasureStats {
        NativeStorageScan.measureCleanable(root, protectedPaths, canUseRoot)?.let { stats ->
            return CleanableMeasureStats(
                cleanableBytes = stats[0].coerceAtLeast(0L),
                cleanableFiles = stats[1].coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                unremovableBytes = stats[2].coerceAtLeast(0L),
                unremovableFiles = stats[3].coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            )
        }
        if (!root.exists() || isSymlink(root)) return CleanableMeasureStats.ZERO
        if (root.isFile) {
            val len = root.length().coerceAtLeast(0L)
            val isProtected = protectedPaths.isNotEmpty() && canonicalPathOf(root) in protectedPaths
            val deletable = !isProtected && (canUseRoot || isParentWritable(root))
            return if (deletable) {
                CleanableMeasureStats(len, 1, 0L, 0)
            } else {
                CleanableMeasureStats(0L, 0, len, 1)
            }
        }
        var cBytes = 0L
        var cFiles = 0
        var uBytes = 0L
        var uFiles = 0
        val stack = ArrayDeque<Pair<File, Boolean>>()
        stack.addLast(root to (canUseRoot || runCatching { root.canWrite() }.getOrDefault(false)))
        while (stack.isNotEmpty()) {
            val (current, dirWritable) = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (isSymlink(child)) continue
                val childProtected = protectedPaths.isNotEmpty() && canonicalPathOf(child) in protectedPaths
                if (child.isDirectory) {
                    val subWritable = !childProtected && dirWritable &&
                        (canUseRoot || runCatching { child.canWrite() }.getOrDefault(false))
                    stack.addLast(child to subWritable)
                } else if (child.isFile) {
                    val len = child.length().coerceAtLeast(0L)
                    if (!childProtected && dirWritable) {
                        cBytes += len
                        cFiles++
                    } else {
                        uBytes += len
                        uFiles++
                    }
                }
            }
        }
        return CleanableMeasureStats(cBytes, cFiles, uBytes, uFiles)
    }

    private fun measureChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        excludeDiagnosticTempFiles: Boolean = false,
    ): DirStats {
        if (!dir.isDirectory) return DirStats.ZERO
        val children = dir.listFiles() ?: return DirStats.ZERO
        var bytes = 0L
        var files = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            if (excludeDiagnosticTempFiles && isDiagnosticOrTempFile(child)) continue
            val s = measurePath(child)
            bytes += s.bytes
            files += s.files
        }
        return DirStats(bytes, files)
    }

    private fun measurePath(root: File): DirStats {
        NativeStorageScan.measurePath(root)?.let { (bytes, files) ->
            return DirStats(bytes, files)
        }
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

    private fun deleteChildren(
        dir: File,
        protectedPaths: Set<String>,
        failedTargets: MutableList<File>,
    ): DeleteStats = deleteChildrenExcluding(dir, emptySet(), protectedPaths, failedTargets)

    private fun deleteChildrenExcluding(
        dir: File,
        excludedNames: Set<String>,
        protectedPaths: Set<String>,
        failedTargets: MutableList<File>,
    ): DeleteStats {
        if (!dir.isDirectory) return DeleteStats.ZERO
        val children = dir.listFiles() ?: return DeleteStats.ZERO
        var bytes = 0L
        var files = 0
        var skipped = 0
        for (child in children) {
            if (child.name in excludedNames) continue
            val s = deleteTree(child, protectedPaths, failedTargets)
            bytes += s.bytes
            files += s.files
            skipped += s.skipped
        }
        return DeleteStats(bytes, files, skipped)
    }

    private fun deleteTree(
        target: File,
        protectedPaths: Set<String>,
        failedTargets: MutableList<File>,
    ): DeleteStats {
        if (!target.exists()) return DeleteStats.ZERO
        if (protectedPaths.isNotEmpty() && canonicalPathOf(target) in protectedPaths) {
            return DeleteStats.ZERO
        }
        if (isSymlink(target) || target.isFile) {
            val len = if (target.isFile && !isSymlink(target)) target.length().coerceAtLeast(0L) else 0L
            return if (forceDeleteFile(target)) {
                DeleteStats(len, 1, 0)
            } else {
                failedTargets.add(target)
                DeleteStats(0L, 0, 1)
            }
        }
        // Fast path: if this directory itself is not writable by the app UID, avoid walking thousands of failing
        // delete() calls and record the directory itself for privileged fallback (when available).
        if (!runCatching { target.canWrite() }.getOrDefault(false)) {
            val stats = measurePath(target)
            failedTargets.add(target)
            return DeleteStats(0L, 0, stats.files.coerceAtLeast(1))
        }
        var bytes = 0L
        var files = 0
        var skipped = 0
        val children = target.listFiles()
        if (children != null) {
            for (child in children) {
                val s = deleteTree(child, protectedPaths, failedTargets)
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

    private data class CleanableMeasureStats(
        val cleanableBytes: Long,
        val cleanableFiles: Int,
        val unremovableBytes: Long,
        val unremovableFiles: Int,
    ) {
        companion object {
            val ZERO = CleanableMeasureStats(0L, 0, 0L, 0)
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

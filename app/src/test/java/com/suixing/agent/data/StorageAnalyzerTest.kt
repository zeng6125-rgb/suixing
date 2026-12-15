package com.suixing.agent.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageAnalyzerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `active downloads count towards total but not the cleanup estimate`() {
        val roots = StorageRoots(folder.newFolder("files"), folder.newFolder("cache"))
        writeBytes(File(roots.cacheDir, "app_updates/pending.apk.part"), 4000)
        writeBytes(File(roots.cacheDir, "coil/picture"), 300)
        val report = StorageAnalyzer.analyze(roots, skipActiveUpdateDownloads = true)
        val cache = report.categories.single { it.category == StorageCategory.APP_CACHE }
        assertEquals(4300L, report.totalBytes)
        assertEquals(300L, report.reclaimableBytes)
        assertEquals(1, report.reclaimableFiles)
        assertEquals(300L, cache.bytes)
        assertFalse(cache.detail.contains("安装包"))
        assertEquals(4300L, StorageAnalyzer.analyze(roots).reclaimableBytes)
    }

    @Test fun `chat count includes metadata only chats and counts log generations once`() {
        val roots = StorageRoots(folder.newFolder("files"), folder.newFolder("cache"))
        for (name in listOf("empty.meta", "a.meta", "a.1.jsonl", "a.2.jsonl", "b.meta")) {
            writeBytes(File(roots.filesDir, "chats/store/$name"), 1)
        }
        val chats = StorageAnalyzer.analyze(roots).categories.single { it.category == StorageCategory.CHATS }
        assertEquals("共 3 个会话", chats.detail)
        assertEquals(5L, chats.bytes)
    }

    private fun writeBytes(file: File, size: Int) {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(size) { (it % 251).toByte() })
    }

    @Test
    fun `analyze partitions all storage buckets accurately without double counting`() {
        val sandbox = Files.createTempDirectory("storage-analyzer-test").toFile()
        try {
            val filesDir = File(sandbox, "files").apply { mkdirs() }
            val cacheDir = File(sandbox, "cache").apply { mkdirs() }
            val extFiles = File(sandbox, "ext-files").apply { mkdirs() }
            val extCache = File(sandbox, "ext-cache").apply { mkdirs() }

            // 1. Attachments staging: inbox (in extFiles) + camera_captures (in cacheDir)
            writeBytes(File(extFiles, "inbox/picked.pdf"), 1_000)
            writeBytes(File(cacheDir, "camera_captures/photo.jpg"), 2_000)

            // 2. Chats & subagent records
            writeBytes(File(filesDir, "chats/store/chat-1.1.jsonl"), 4_000)
            writeBytes(File(filesDir, "chats/store/chat-2.1.jsonl"), 3_000)
            writeBytes(File(filesDir, "subagent_records/chat-1/sub.json"), 500)
            writeBytes(File(filesDir, "usage.json"), 200)

            // 3. Tool outputs, shots, jobs, diagnostic logs
            writeBytes(File(filesDir, "toolout/out1.txt"), 600)
            writeBytes(File(filesDir, "shots/shot1.png"), 700)
            writeBytes(File(filesDir, "jobs/job1.log"), 800)
            writeBytes(File(filesDir, "last-http-error.json"), 100)
            writeBytes(File(filesDir, "custom.log"), 50)

            // 4. App cache + updates + ext cache (must exclude camera_captures)
            writeBytes(File(cacheDir, "app_updates/JAgent-0.9.18.apk"), 5_000)
            writeBytes(File(cacheDir, "image_cache/coil1"), 1_200)
            writeBytes(File(extCache, "web/cache.bin"), 300)

            // 5. Workspace (must exclude inbox)
            writeBytes(File(extFiles, "project/notes.md"), 2_500)

            // 6. System data (Linux + memory + settings)
            writeBytes(File(filesDir, "linux/rootfs.img"), 9_000)
            writeBytes(File(filesDir, "memory.json"), 400)

            val roots = StorageRoots(filesDir, cacheDir, extFiles, extCache)
            val report = StorageAnalyzer.analyze(roots, nowMillis = 1234L)
            val byCategory = report.categories.associateBy { it.category }

            assertEquals(3_000L, byCategory.getValue(StorageCategory.ATTACHMENTS).bytes)
            assertEquals(2, byCategory.getValue(StorageCategory.ATTACHMENTS).fileCount)

            assertEquals(7_700L, byCategory.getValue(StorageCategory.CHATS).bytes)
            assertEquals("共 2 个会话", byCategory.getValue(StorageCategory.CHATS).detail)

            assertEquals(2_250L, byCategory.getValue(StorageCategory.TOOL_OUTPUTS_LOGS).bytes)
            assertEquals(6_500L, byCategory.getValue(StorageCategory.APP_CACHE).bytes)
            assertEquals(2_500L, byCategory.getValue(StorageCategory.WORKSPACE).bytes)
            assertEquals(9_400L, byCategory.getValue(StorageCategory.SYSTEM_DATA).bytes)
            assertTrue(byCategory.getValue(StorageCategory.SYSTEM_DATA).detail.contains("Linux"))

            val expectedTotal = 3_000L + 7_700L + 2_250L + 6_500L + 2_500L + 9_400L
            val expectedReclaimable = 3_000L + 2_250L + 6_500L
            assertEquals(expectedTotal, report.totalBytes)
            assertEquals(expectedReclaimable, report.reclaimableBytes)
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun `cleanup deletes only cleanable buckets and respects active download and job guards`() = runBlocking {
        val sandbox = Files.createTempDirectory("storage-cleanup-test").toFile()
        try {
            val filesDir = File(sandbox, "files").apply { mkdirs() }
            val cacheDir = File(sandbox, "cache").apply { mkdirs() }
            val extFiles = File(sandbox, "ext-files").apply { mkdirs() }

            val inboxFile = File(extFiles, "inbox/temp.bin").also { writeBytes(it, 1_500) }
            val cameraFile = File(cacheDir, "camera_captures/cap.jpg").also { writeBytes(it, 2_500) }
            val apkFile = File(cacheDir, "app_updates/update.apk").also { writeBytes(it, 4_000) }
            val imageCache = File(cacheDir, "image_cache/img.0").also { writeBytes(it, 1_000) }
            val jobLog = File(filesDir, "jobs/j1.log").also { writeBytes(it, 900) }
            val shotFile = File(filesDir, "shots/s1.png").also { writeBytes(it, 600) }
            val chatFile = File(filesDir, "chats/store/c1.1.jsonl").also { writeBytes(it, 3_000) }
            val workspaceFile = File(extFiles, "readme.txt").also { writeBytes(it, 1_200) }
            val memoryFile = File(filesDir, "memory.json").also { writeBytes(it, 300) }

            val roots = StorageRoots(filesDir, cacheDir, extFiles, null)

            // Guarded cleanup preserves active APK downloads and active job logs, plus all protected data.
            val guarded = StorageAnalyzer.clearAllReclaimable(
                roots = roots,
                skipActiveUpdateDownloads = true,
                skipActiveJobs = true,
            )
            assertEquals(5_600L, guarded.freedBytes)
            assertFalse(inboxFile.exists())
            assertFalse(cameraFile.exists())
            assertFalse(imageCache.exists())
            assertFalse(shotFile.exists())
            assertTrue("active update APK must be preserved", apkFile.exists())
            assertTrue("active job log must be preserved", jobLog.exists())
            assertTrue("chat history must never be deleted", chatFile.exists())
            assertTrue("workspace file must never be deleted", workspaceFile.exists())
            assertTrue("memory must never be deleted", memoryFile.exists())

            // Full reclaimable cleanup removes remaining APK and job log while still keeping protected data.
            val full = StorageAnalyzer.clearAllReclaimable(roots = roots)
            assertEquals(4_900L, full.freedBytes)
            assertFalse(apkFile.exists())
            assertFalse(jobLog.exists())
            assertTrue(chatFile.exists())
            assertTrue(workspaceFile.exists())
            assertTrue(memoryFile.exists())

            // Attempting to clear non-cleanable categories is a strict no-op.
            assertEquals(0L, StorageAnalyzer.clearCategory(roots, StorageCategory.CHATS).freedBytes)
            assertEquals(0L, StorageAnalyzer.clearCategory(roots, StorageCategory.WORKSPACE).freedBytes)
            assertEquals(0L, StorageAnalyzer.clearCategory(roots, StorageCategory.SYSTEM_DATA).freedBytes)
            assertTrue(chatFile.exists())
            assertTrue(workspaceFile.exists())
            assertTrue(memoryFile.exists())
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun `formatStorageBytes renders human readable units accurately`() {
        assertEquals("0 B", formatStorageBytes(-5L))
        assertEquals("0 B", formatStorageBytes(0L))
        assertEquals("512 B", formatStorageBytes(512L))
        assertEquals("1.0 KB", formatStorageBytes(1024L))
        assertEquals("2.5 MB", formatStorageBytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", formatStorageBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun `protectedPaths only excludes running job log while finished jobs, rotated logs, and 0-byte temps clean`() = runBlocking {
        val sandbox = Files.createTempDirectory("storage-protected-test").toFile()
        try {
            val filesDir = File(sandbox, "files").apply { mkdirs() }
            val cacheDir = File(sandbox, "cache").apply { mkdirs() }

            val activeJobLog = File(filesDir, "jobs/running.log").also { writeBytes(it, 1_000) }
            val finishedJobLog = File(filesDir, "jobs/done.log").also { writeBytes(it, 800) }
            val rotatedLog = File(filesDir, "plugin-trace.log.1").also { writeBytes(it, 400) }
            val zeroTemp = File(filesDir, "stale.tmp").also { writeBytes(it, 0) }
            val bakFile = File(filesDir, "profile.md.bak").also { writeBytes(it, 200) }

            val roots = StorageRoots(filesDir, cacheDir, null, null)
            val protected = setOf(activeJobLog.absolutePath)

            val report = StorageAnalyzer.analyze(roots, protectedPaths = protected)
            val toolReport = report.categories.first { it.category == StorageCategory.TOOL_OUTPUTS_LOGS }
            assertEquals(1_400L, toolReport.bytes)
            assertEquals(4, toolReport.fileCount)
            assertEquals(4, report.reclaimableFiles)
            // Protected active job log is not counted as cleanable; total still reflects full disk usage.
            assertEquals(2_400L, report.totalBytes)

            val result = StorageAnalyzer.clearCategory(
                roots = roots,
                category = StorageCategory.TOOL_OUTPUTS_LOGS,
                protectedPaths = protected,
            )
            assertEquals(1_400L, result.freedBytes)
            assertEquals(4, result.deletedFiles)
            assertEquals(0, result.skippedFiles)
            assertTrue("active job log must survive", activeJobLog.exists())
            assertFalse(finishedJobLog.exists())
            assertFalse(rotatedLog.exists())
            assertFalse(zeroTemp.exists())
            assertFalse(bakFile.exists())
        } finally {
            sandbox.deleteRecursively()
        }
    }
}

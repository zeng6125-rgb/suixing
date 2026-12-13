package com.suixing.agent.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReleaseUpdatesTest {
    @Test fun `numeric version comparison does not confuse patch digits`() {
        assertEquals(ReleaseRelation.UPDATE_AVAILABLE, releaseRelation("0.8.99", "v0.8.545"))
        assertEquals(ReleaseRelation.LOCAL_AHEAD, releaseRelation("0.8.545", "v0.8.532"))
        assertEquals(ReleaseRelation.CURRENT, releaseRelation("0.8.545", "v0.8.545.0"))
        assertEquals(ReleaseRelation.UPDATE_AVAILABLE, releaseRelation("0.8.545", "1.0.0"))
    }

    @Test fun `missing or malformed release versions do not become an update`() {
        for (bad in listOf("", "vnext", "0..1", "0.8.-1", "999999999999.0.0")) {
            assertTrue(bad, runCatching { releaseRelation("0.8.545", bad) }.isFailure)
        }
    }

    private fun release(url: String = "${AppLinks.RELEASES}/tag/v0.8.546", extra: String = "") =
        """{"tag_name":"v0.8.546","html_url":"$url","body":"changes"$extra}"""

    @Test fun `official release parses while foreign download links and prereleases are rejected`() {
        assertEquals("v0.8.546", parseReleaseInfo(release()).version)
        assertTrue(runCatching { parseReleaseInfo(release("https://example.com/download")) }.isFailure)
        assertTrue(runCatching { parseReleaseInfo(release("https://github.com/other/repo/releases/tag/x")) }.isFailure)
        assertTrue(runCatching { parseReleaseInfo(release(extra = ",\"prerelease\":true")) }.isFailure)
    }

    @Test fun `release assets filter non-official URLs and match device ABI with universal fallback`() {
        val raw = release(
            url = "${AppLinks.RELEASES}/tag/v0.9.17",
            extra = ""","assets":[
                {"name":"JAgent-0.9.17-arm64-v8a.apk","browser_download_url":"https://github.com/zeng6125-rgb/suixing/releases/download/v0.9.17/JAgent-0.9.17-arm64-v8a.apk","size":9015244},
                {"name":"JAgent-0.9.17.apk","browser_download_url":"https://github.com/zeng6125-rgb/suixing/releases/download/v0.9.17/JAgent-0.9.17.apk","size":15932404},
                {"name":"evil.apk","browser_download_url":"https://evil.example.com/JAgent.apk","size":1234},
                {"name":"checksums.txt","browser_download_url":"https://github.com/zeng6125-rgb/suixing/releases/download/v0.9.17/checksums.txt","size":128}
            ]""",
        )
        val info = parseReleaseInfo(raw)
        assertEquals(2, info.assets.size)
        assertEquals("JAgent-0.9.17-arm64-v8a.apk", selectReleaseApk(info.assets, listOf("arm64-v8a", "armeabi-v7a"))?.name)
        assertEquals("JAgent-0.9.17.apk", selectReleaseApk(info.assets, listOf("armeabi-v7a"))?.name)
        assertEquals("JAgent-0.9.17.apk", selectReleaseApk(info.assets, listOf("x86_64"))?.name)
        assertTrue(isOfficialDownloadRedirectHost("objects.githubusercontent.com"))
        assertTrue(isOfficialDownloadRedirectHost("release-assets.githubusercontent.com"))
        assertFalse(isOfficialDownloadRedirectHost("evilgithubusercontent.com"))
    }

    @Test fun `redirect fallback parses official release tag and rejects foreign hosts`() {
        val parsed = parseReleaseTagFromRedirectLocation("https://github.com/zeng6125-rgb/suixing/releases/tag/v0.9.17")
        assertNotNull(parsed)
        assertEquals("v0.9.17", parsed?.version)
        assertEquals("${AppLinks.RELEASES}/tag/v0.9.17", parsed?.url)
        assertNull(parseReleaseTagFromRedirectLocation("https://github.com/other/repo/releases/tag/v0.9.17"))
        assertNull(parseReleaseTagFromRedirectLocation("https://evil.com/zeng6125-rgb/suixing/releases/tag/v0.9.17"))
    }

    @Test fun `auto check cooldown and ignored version gating behave predictably`() {
        assertTrue(shouldRunAutoUpdateCheck(autoCheckEnabled = true, lastCheckMs = 0L, nowMs = 1_000L))
        assertFalse(shouldRunAutoUpdateCheck(autoCheckEnabled = false, lastCheckMs = 0L, nowMs = 1_000L))
        assertFalse(shouldRunAutoUpdateCheck(autoCheckEnabled = true, lastCheckMs = 1_000L, nowMs = 1_000L + 10_000L))
        assertTrue(shouldRunAutoUpdateCheck(autoCheckEnabled = true, lastCheckMs = 1_000L, nowMs = 1_000L + AUTO_UPDATE_COOLDOWN_MS))

        assertTrue(shouldPromptForUpdate(ReleaseRelation.UPDATE_AVAILABLE, "v0.9.17", ignoredVersion = null))
        assertFalse(shouldPromptForUpdate(ReleaseRelation.UPDATE_AVAILABLE, "v0.9.17", ignoredVersion = "v0.9.17"))
        assertTrue(shouldPromptForUpdate(ReleaseRelation.UPDATE_AVAILABLE, "v0.9.18", ignoredVersion = "v0.9.17"))
        assertFalse(shouldPromptForUpdate(ReleaseRelation.CURRENT, "v0.9.16", ignoredVersion = null))
    }

    @Test fun `apk file validator checks zip magic header and expected size`() {
        val temp = File.createTempFile("jagent-apk-test", ".apk")
        try {
            temp.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00))
            assertTrue(isValidApkFile(temp, expectedSizeBytes = 6L))
            assertTrue(isValidApkFile(temp, expectedSizeBytes = 0L))
            assertFalse(isValidApkFile(temp, expectedSizeBytes = 10L))
            temp.writeBytes("not-a-zip".toByteArray())
            assertFalse(isValidApkFile(temp, expectedSizeBytes = 0L))
        } finally {
            temp.delete()
        }
        assertEquals("9.0 MB", formatUpdateBytes(9L * 1024L * 1024L))
        assertEquals("512 KB", formatUpdateBytes(512L * 1024L))
    }

    @Test fun `release notes formatter strips markdown headings bold and backticks cleanly`() {
        val raw = """
            ## 更新内容
            ### 问题修复
            - **自动更新弹窗**：修复 `ETag` 与前台恢复检查
            - 查看 [说明](https://example.com)
            ---
            普通行
        """.trimIndent()
        val formatted = com.suixing.agent.ui.settings.formatReleaseNotesPlain(raw)
        assertFalse(formatted.contains("##"))
        assertFalse(formatted.contains("**"))
        assertFalse(formatted.contains("`"))
        assertTrue(formatted.contains("更新内容"))
        assertTrue(formatted.contains("• 自动更新弹窗：修复 ETag 与前台恢复检查"))
        assertTrue(formatted.contains("• 查看 说明"))
        assertTrue(formatted.contains("普通行"))
    }

    @Test fun `downloadCandidateRoutes orders direct and mirrors with preferred route promotion`() {
        val official = "https://github.com/zeng6125-rgb/suixing/releases/download/v0.9.19/JAgent-0.9.19-arm64-v8a.apk"
        val defaultRoutes = downloadCandidateRoutes(official)
        assertTrue(defaultRoutes.size >= 3)
        assertTrue(defaultRoutes[0].isDirect)
        assertEquals(official, defaultRoutes[0].url)
        assertFalse(defaultRoutes[1].isDirect)
        assertTrue(defaultRoutes[1].url.endsWith(official))

        val promoted = downloadCandidateRoutes(official, preferredRouteIndex = 1)
        assertEquals(defaultRoutes[1], promoted[0])
        assertEquals(defaultRoutes[0], promoted[1])

        // Mirror-wrapped redirect Location still parses cleanly to the official GitHub tag URL.
        val mirroredTag = parseReleaseTagFromRedirectLocation(
            "https://gh-proxy.com/https://github.com/zeng6125-rgb/suixing/releases/tag/v0.9.19",
        )
        assertEquals("v0.9.19", mirroredTag?.version)
        assertEquals("${AppLinks.RELEASES}/tag/v0.9.19", mirroredTag?.url)

        assertEquals("", formatUpdateSpeed(0L))
        assertEquals("2.0 MB/s", formatUpdateSpeed(2L * 1024L * 1024L))
    }
}

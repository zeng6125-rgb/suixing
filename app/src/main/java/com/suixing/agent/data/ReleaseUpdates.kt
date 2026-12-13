package com.suixing.agent.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Immutable
import com.suixing.agent.core.parseCoreValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object AppLinks {
    const val REPOSITORY = "https://github.com/zeng6125-rgb/suixing"
    const val RELEASES = "$REPOSITORY/releases"
    const val ISSUES = "$REPOSITORY/issues"
    fun feedback(version: String): String = "$ISSUES/new?body=" + URLEncoder.encode(
        "版本：$version\n\n问题描述：\n\n复现步骤：\n1. \n\n期望表现：\n\n实际表现：\n", "UTF-8",
    )
}

internal enum class ReleaseRelation { UPDATE_AVAILABLE, CURRENT, LOCAL_AHEAD }

@Immutable
internal data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
)

@Immutable
internal data class ReleaseInfo(
    val version: String,
    val title: String,
    val notes: String,
    val url: String,
    val assets: List<ReleaseAsset> = emptyList(),
)

internal data class ReleaseFetchOutcome(
    val info: ReleaseInfo?,
    val etag: String? = null,
    val rawJson: String? = null,
    val notModified: Boolean = false,
)

internal data class DownloadRoute(
    val label: String,
    val url: String,
    val isDirect: Boolean,
)

private val KNOWN_ABI_SUFFIXES = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
private const val LATEST_API_URL = "https://api.github.com/repos/zeng6125-rgb/suixing/releases/latest"
private val RELEASE_MIRROR_PREFIXES = listOf(
    "加速节点 1" to "https://gh-proxy.com/",
    "加速节点 2" to "https://ghfast.top/",
    "加速节点 3" to "https://ghproxy.net/",
)

/** Prefer IPv4 addresses so broken IPv6 routes to GitHub do not stall TCP connect for 5–15s. */
internal object Ipv4FirstDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val all = Dns.SYSTEM.lookup(hostname)
        if (all.size <= 1) return all
        return all.sortedBy { if (it is Inet4Address) 0 else 1 }
    }
}

internal fun downloadCandidateRoutes(
    officialUrl: String,
    preferredRouteIndex: Int = 0,
): List<DownloadRoute> {
    val ordered = buildList {
        add(DownloadRoute(label = "直连", url = officialUrl, isDirect = true))
        for ((label, prefix) in RELEASE_MIRROR_PREFIXES) {
            add(DownloadRoute(label = label, url = "$prefix$officialUrl", isDirect = false))
        }
    }
    if (preferredRouteIndex !in ordered.indices || preferredRouteIndex == 0) return ordered
    return buildList(ordered.size) {
        add(ordered[preferredRouteIndex])
        for (i in ordered.indices) {
            if (i != preferredRouteIndex) add(ordered[i])
        }
    }
}

internal fun isOfficialReleaseAssetUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    val path = uri.path.orEmpty()
    return host == "github.com" && path.startsWith("/zeng6125-rgb/suixing/releases/download/")
}

internal fun isOfficialDownloadRedirectHost(host: String?): Boolean {
    val normalized = host?.lowercase(Locale.ROOT) ?: return false
    return normalized == "github.com" ||
        normalized == "githubusercontent.com" ||
        normalized.endsWith(".githubusercontent.com")
}

internal fun selectReleaseApk(
    assets: List<ReleaseAsset>,
    supportedAbis: List<String>,
): ReleaseAsset? {
    val apks = assets.filter {
        it.name.endsWith(".apk", ignoreCase = true) && isOfficialReleaseAssetUrl(it.downloadUrl)
    }
    if (apks.isEmpty()) return null
    for (abi in supportedAbis) {
        val needle = "-${abi.lowercase(Locale.ROOT)}.apk"
        apks.firstOrNull { it.name.lowercase(Locale.ROOT).endsWith(needle) }?.let { return it }
    }
    return apks.firstOrNull { asset ->
        val lower = asset.name.lowercase(Locale.ROOT)
        KNOWN_ABI_SUFFIXES.none { abi -> lower.contains("-$abi") }
    }
}

internal fun parseReleaseTagFromRedirectLocation(location: String?): ReleaseInfo? {
    val raw = location?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val unwrapped = stripMirrorPrefix(raw)
    val resolved = if (unwrapped.startsWith("/")) "https://github.com$unwrapped" else unwrapped
    val uri = runCatching { URI(resolved) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) ||
        !uri.host.equals("github.com", ignoreCase = true)
    ) return null
    val prefix = "/zeng6125-rgb/suixing/releases/tag/"
    val path = uri.path.orEmpty()
    if (!path.startsWith(prefix)) return null
    val tag = path.removePrefix(prefix).substringBefore('/').trim()
    if (tag.isEmpty()) return null
    if (runCatching { releaseRelation(tag, tag) }.isFailure) return null
    return ReleaseInfo(
        version = tag,
        title = tag,
        notes = "",
        url = "https://github.com$prefix$tag",
    )
}

private fun stripMirrorPrefix(raw: String): String {
    for ((_, prefix) in RELEASE_MIRROR_PREFIXES) {
        if (raw.startsWith(prefix, ignoreCase = true)) {
            return raw.removePrefix(prefix)
        }
    }
    return raw
}

private fun withFallbackArm64Asset(info: ReleaseInfo): ReleaseInfo {
    if (info.assets.isNotEmpty()) return info
    val cleanVersion = info.version.removePrefix("v").removePrefix("V")
    val fileName = "JAgent-$cleanVersion-arm64-v8a.apk"
    val downloadUrl = "${AppLinks.RELEASES}/download/${info.version}/$fileName"
    if (!isOfficialReleaseAssetUrl(downloadUrl)) return info
    return info.copy(
        assets = listOf(ReleaseAsset(name = fileName, downloadUrl = downloadUrl, sizeBytes = 0L)),
    )
}

internal fun formatUpdateBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

internal fun formatUpdateSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return ""
    return "${formatUpdateBytes(bytesPerSec)}/s"
}

private fun parseVersionParts(value: String): IntArray {
    var start = 0
    var end = value.length
    while (start < end && value[start] <= ' ') start++
    while (end > start && value[end - 1] <= ' ') end--
    if (start < end && (value[start] == 'v' || value[start] == 'V')) start++
    val plus = value.indexOf('+', start)
    if (plus in start until end) end = plus
    val dash = value.indexOf('-', start)
    if (dash in start until end) end = dash

    val out = IntArray(4)
    var count = 0
    var current = 0
    var hasDigit = false
    for (i in start..end) {
        val ch = if (i < end) value[i] else '.'
        if (ch == '.') {
            if (!hasDigit || count == 4) error("无法识别版本号：$value")
            out[count++] = current
            current = 0
            hasDigit = false
        } else {
            if (ch !in '0'..'9') error("无法识别版本号：$value")
            val digit = ch - '0'
            if (current > (Int.MAX_VALUE - digit) / 10) error("无法识别版本号：$value")
            current = current * 10 + digit
            hasDigit = true
        }
    }
    require(count in 2..4) { "无法识别版本号：$value" }
    return out
}

/** Numeric components, rather than lexicographic comparison (e.g. 545 is newer than 99). */
internal fun releaseRelation(current: String, published: String): ReleaseRelation {
    NativeDomainRules.releaseRelation(current, published)?.let { return it }
    val mine = parseVersionParts(current)
    val theirs = parseVersionParts(published)
    for (index in 0 until 4) {
        val comparison = mine[index].compareTo(theirs[index])
        if (comparison < 0) return ReleaseRelation.UPDATE_AVAILABLE
        if (comparison > 0) return ReleaseRelation.LOCAL_AHEAD
    }
    return ReleaseRelation.CURRENT
}

internal fun parseReleaseInfo(raw: String): ReleaseInfo {
    val fields = Json.parseCoreValue(raw).jsonObject
    require(
        fields["draft"]?.jsonPrimitive?.booleanOrNull != true &&
            fields["prerelease"]?.jsonPrimitive?.booleanOrNull != true,
    ) { "没有可用的正式版本" }
    val version = fields["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    releaseRelation(version, version)
    val url = fields["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val uri = URI(url)
    require(
        uri.scheme == "https" && uri.host == "github.com" &&
            uri.path.startsWith("/zeng6125-rgb/suixing/releases/tag/"),
    ) { "发布链接不是官方仓库" }
    val assets = runCatching { fields["assets"]?.jsonArray }.getOrNull().orEmpty().mapNotNull { entry ->
        val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val downloadUrl = obj["browser_download_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        if (name.endsWith(".apk", ignoreCase = true) && isOfficialReleaseAssetUrl(downloadUrl)) {
            ReleaseAsset(name = name, downloadUrl = downloadUrl, sizeBytes = size.coerceAtLeast(0L))
        } else {
            null
        }
    }
    return ReleaseInfo(
        version = version,
        title = fields["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { version } ?: version,
        notes = fields["body"]?.jsonPrimitive?.contentOrNull.orEmpty().take(12_000),
        url = url,
        assets = assets,
    )
}

/** Cancellation closes the call; no Activity or credentials are retained. */
internal class ReleaseChecker {
    @Volatile
    private var preferredDownloadRouteIndex = 0

    private val http by lazy {
        OkHttpClient.Builder()
            .dns(Ipv4FirstDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(11, TimeUnit.SECONDS)
            .build()
    }

    private val noRedirectHttp by lazy {
        http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val downloadHttp by lazy {
        OkHttpClient.Builder()
            .dns(Ipv4FirstDns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun latest(): ReleaseInfo? = fetchLatest(etag = null).info

    suspend fun fetchLatest(etag: String? = null): ReleaseFetchOutcome = withContext(Dispatchers.IO) {
        val apiCandidates = buildList {
            add(LATEST_API_URL to etag)
            for ((_, prefix) in RELEASE_MIRROR_PREFIXES) {
                add("$prefix$LATEST_API_URL" to null)
            }
        }
        var lastError: Throwable? = null
        for ((url, candidateEtag) in apiCandidates) {
            coroutineContext.ensureActive()
            val requestBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "suixing-android")
            if (!candidateEtag.isNullOrBlank()) {
                requestBuilder.header("If-None-Match", candidateEtag)
            }
            val result = try {
                executeApiCall(requestBuilder.build())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                lastError = err
                null
            }
            if (result != null) return@withContext result
        }
        // Fallback: GitHub web redirect (direct + mirrors), consuming zero GitHub API quota.
        val redirectUrls = buildList {
            add("${AppLinks.RELEASES}/latest")
            for ((_, prefix) in RELEASE_MIRROR_PREFIXES) {
                add("$prefix${AppLinks.RELEASES}/latest")
            }
        }
        for (url in redirectUrls) {
            coroutineContext.ensureActive()
            val fallback = fetchLatestViaRedirect(url)
            if (fallback != null) {
                return@withContext ReleaseFetchOutcome(info = withFallbackArm64Asset(fallback))
            }
        }
        throw (lastError as? IOException)
            ?: IOException("无法连接 GitHub 更新服务，请检查网络后重试")
    }

    private suspend fun executeApiCall(request: Request): ReleaseFetchOutcome? =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { res ->
                            if (!continuation.isActive) return
                            when (res.code) {
                                304 -> {
                                    continuation.resume(ReleaseFetchOutcome(info = null, etag = res.header("ETag"), notModified = true))
                                    return
                                }
                                404 -> {
                                    continuation.resume(ReleaseFetchOutcome(info = null))
                                    return
                                }
                                403, 429 -> {
                                    continuation.resume(null)
                                    return
                                }
                            }
                            if (!res.isSuccessful) throw IOException("更新服务返回 HTTP ${res.code}")
                            val source = res.body.source()
                            source.request(1_048_577L)
                            if (source.buffer.size > 1_048_576L) throw IOException("发布信息过大")
                            val raw = source.readUtf8()
                            val info = parseReleaseInfo(raw)
                            continuation.resume(
                                ReleaseFetchOutcome(
                                    info = info,
                                    etag = res.header("ETag"),
                                    rawJson = raw,
                                ),
                            )
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }

    private suspend fun fetchLatestViaRedirect(url: String): ReleaseInfo? =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", "suixing-android")
                .build()
            val call = noRedirectHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { res ->
                            if (!continuation.isActive) return
                            val location = res.header("Location")
                            continuation.resume(parseReleaseTagFromRedirectLocation(location))
                        }
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            })
        }

    suspend fun downloadApk(
        asset: ReleaseAsset,
        destinationDir: File,
        verifySignature: (File) -> Boolean = { true },
        onProgress: (downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long, routeLabel: String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(isOfficialReleaseAssetUrl(asset.downloadUrl)) { "安装包链接不是官方仓库" }
        destinationDir.mkdirs()
        val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "JAgent-update.apk" }
        val targetFile = File(destinationDir, safeName)
        if (targetFile.isFile && isValidApkFile(targetFile, asset.sizeBytes) && verifySignature(targetFile)) {
            val size = targetFile.length()
            onProgress(size, size, 0L, "已缓存")
            return@withContext targetFile
        }
        // Clean stale APK/partial files from older versions.
        destinationDir.listFiles()?.forEach { old ->
            if (old.isFile && old.name != safeName && old.name != "$safeName.part") {
                try {
                    old.delete()
                } catch (_: Throwable) {
                }
            }
        }
        val partFile = File(destinationDir, "$safeName.part")
        if (partFile.isFile && asset.sizeBytes > 0L && partFile.length() > asset.sizeBytes) {
            partFile.delete()
        }

        val canonicalRoutes = downloadCandidateRoutes(asset.downloadUrl, preferredRouteIndex = 0)
        val routes = downloadCandidateRoutes(asset.downloadUrl, preferredRouteIndex = preferredDownloadRouteIndex)
        var lastError: Throwable? = null

        for (route in routes) {
            coroutineContext.ensureActive()
            val resumeFrom = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
            onProgress(resumeFrom, asset.sizeBytes, 0L, route.label)
            try {
                downloadViaRoute(
                    route = route,
                    asset = asset,
                    partFile = partFile,
                    resumeFrom = resumeFrom,
                    onProgress = onProgress,
                )
                if (!isValidApkFile(partFile, asset.sizeBytes) || !verifySignature(partFile)) {
                    partFile.delete()
                    throw IOException("安装包校验或签名不匹配")
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                val canonicalIdx = canonicalRoutes.indexOfFirst { it.label == route.label }
                if (canonicalIdx >= 0) preferredDownloadRouteIndex = canonicalIdx
                val finalSize = targetFile.length()
                onProgress(finalSize, finalSize, 0L, route.label)
                return@withContext targetFile
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                lastError = err
                // Keep partFile if valid ZIP prefix so the next route can resume with HTTP Range.
                if (partFile.isFile && partFile.length() >= 4L && !hasZipMagicHeader(partFile)) {
                    partFile.delete()
                }
            }
        }
        throw (lastError as? IOException) ?: IOException("所有下载节点均不可用，请检查网络或前往发布页下载")
    }

    private suspend fun downloadViaRoute(
        route: DownloadRoute,
        asset: ReleaseAsset,
        partFile: File,
        resumeFrom: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long, routeLabel: String) -> Unit,
    ) {
        val requestBuilder = Request.Builder()
            .url(route.url)
            .header("User-Agent", "suixing-android")
            .header("Accept-Encoding", "identity")
        if (resumeFrom > 0L) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
        }
        val call = downloadHttp.newCall(requestBuilder.build())
        val response = suspendCancellableCoroutine<Response> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }
        response.use { res ->
            if (res.code == 416 && resumeFrom > 0L) {
                // Range not satisfiable: discard partial file and fail to retry cleanly.
                partFile.delete()
                throw IOException("断点范围无效")
            }
            if (!res.isSuccessful) throw IOException("下载失败（HTTP ${res.code}）")
            if (route.isDirect && !isOfficialDownloadRedirectHost(res.request.url.host)) {
                throw IOException("安装包重定向目标不是官方源")
            }
            val append = res.code == 206 && resumeFrom > 0L
            val body = res.body
            val bodyLen = body.contentLength()
            val contentLength = when {
                append && bodyLen > 0L -> resumeFrom + bodyLen
                !append && bodyLen > 0L -> bodyLen
                else -> asset.sizeBytes
            }
            var downloaded = if (append) resumeFrom else 0L
            var lastReportMs = System.currentTimeMillis()
            var windowStartMs = lastReportMs
            var windowBytes = 0L
            var smoothedSpeed = 0L
            val buffer = ByteArray(32 * 1024)
            body.byteStream().use { input ->
                FileOutputStream(partFile, append).use { output ->
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        downloaded += read
                        windowBytes += read
                        val now = System.currentTimeMillis()
                        val windowElapsed = now - windowStartMs
                        if (windowElapsed >= 450L) {
                            val instant = (windowBytes * 1000L) / windowElapsed.coerceAtLeast(1L)
                            smoothedSpeed = if (smoothedSpeed == 0L) instant else (smoothedSpeed * 3L + instant) / 4L
                            windowStartMs = now
                            windowBytes = 0L
                        }
                        if (now - lastReportMs >= 150L || (contentLength > 0L && downloaded >= contentLength)) {
                            lastReportMs = now
                            val speed = if (smoothedSpeed > 0L) {
                                smoothedSpeed
                            } else if (windowElapsed > 0L) {
                                (windowBytes * 1000L) / windowElapsed
                            } else {
                                0L
                            }
                            onProgress(downloaded, contentLength, speed, route.label)
                        }
                    }
                    output.flush()
                }
            }
        }
    }
}

private fun hasZipMagicHeader(file: File): Boolean = runCatching {
    file.inputStream().use { stream ->
        val header = ByteArray(4)
        stream.read(header) == 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }
}.getOrDefault(false)

internal fun isValidApkFile(file: File, expectedSizeBytes: Long): Boolean {
    if (!file.isFile) return false
    val len = file.length()
    if (len < 4L) return false
    if (expectedSizeBytes > 0L && len != expectedSizeBytes) return false
    return hasZipMagicHeader(file)
}

/** Verifies the downloaded APK has the same package name and signing certificate SHA-256 as this app. */
internal fun verifyApkMatchesInstalledApp(context: Context, apkFile: File): Boolean {
    val pm = context.packageManager ?: return false
    val installedDigests = readPackageSigningDigests(pm, context.packageName, isArchive = false)
    if (installedDigests.isEmpty()) return false
    val archiveInfo = readPackageArchiveInfo(pm, apkFile.absolutePath) ?: return false
    if (archiveInfo.packageName != context.packageName) return false
    val archiveDigests = extractSigningDigests(archiveInfo)
    return archiveDigests.isNotEmpty() && archiveDigests == installedDigests
}

@Suppress("DEPRECATION")
private fun readPackageArchiveInfo(pm: PackageManager, archivePath: String) = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageArchiveInfo(
            archivePath,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
        )
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNING_CERTIFICATES)
    } else {
        pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNATURES)
    }
}.getOrNull()

@Suppress("DEPRECATION")
private fun readPackageSigningDigests(
    pm: PackageManager,
    packageName: String,
    isArchive: Boolean,
): Set<String> {
    val info = runCatching {
        if (isArchive) {
            readPackageArchiveInfo(pm, packageName)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    }.getOrNull() ?: return emptySet()
    return extractSigningDigests(info)
}

@Suppress("DEPRECATION")
private fun extractSigningDigests(info: android.content.pm.PackageInfo): Set<String> {
    val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val signingInfo = info.signingInfo
        if (signingInfo != null) {
            if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
        } else {
            null
        }
    } else {
        info.signatures
    } ?: return emptySet()
    val md = MessageDigest.getInstance("SHA-256")
    val out = HashSet<String>(sigs.size)
    for (sig in sigs) {
        val digest = md.digest(sig.toByteArray())
        out.add(digest.joinToString("") { "%02x".format(it) })
    }
    return out
}

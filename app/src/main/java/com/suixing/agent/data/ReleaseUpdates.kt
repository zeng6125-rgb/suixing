package com.suixing.agent.data

import androidx.compose.runtime.Immutable
import com.suixing.agent.core.parseCoreValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object AppLinks {
    const val REPOSITORY = "https://github.com/zeng6125-rgb/suixing"
    const val RELEASES = "$REPOSITORY/releases"
    const val ISSUES = "$REPOSITORY/issues"
    fun feedback(version: String): String = "$ISSUES/new?body=" + URLEncoder.encode(
        "版本：$version\n\n问题描述：\n\n复现步骤：\n1. \n\n期望表现：\n\n实际表现：\n", "UTF-8")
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

private val KNOWN_ABI_SUFFIXES = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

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
    val resolved = if (raw.startsWith("/")) "https://github.com$raw" else raw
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
    require(fields["draft"]?.jsonPrimitive?.booleanOrNull != true &&
        fields["prerelease"]?.jsonPrimitive?.booleanOrNull != true) { "没有可用的正式版本" }
    val version = fields["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    releaseRelation(version, version)
    val url = fields["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host == "github.com" &&
        uri.path.startsWith("/zeng6125-rgb/suixing/releases/tag/")) { "发布链接不是官方仓库" }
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
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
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
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun latest(): ReleaseInfo? = fetchLatest(etag = null).info

    suspend fun fetchLatest(etag: String? = null): ReleaseFetchOutcome = withContext(Dispatchers.IO) {
        val requestBuilder = Request.Builder()
            .url("https://api.github.com/repos/zeng6125-rgb/suixing/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "suixing-android")
        if (!etag.isNullOrBlank()) {
            requestBuilder.header("If-None-Match", etag)
        }
        val apiResult = executeApiCall(requestBuilder.build())
        if (apiResult != null) return@withContext apiResult
        // API rate-limited (403/429): fall back to GitHub web redirect (no API quota consumed).
        val fallback = fetchLatestViaRedirect()
            ?: throw IOException("GitHub 更新接口暂时受限，请稍后再试或直接前往发布页")
        ReleaseFetchOutcome(info = fallback)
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

    private suspend fun fetchLatestViaRedirect(): ReleaseInfo? =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url("${AppLinks.RELEASES}/latest")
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
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(isOfficialReleaseAssetUrl(asset.downloadUrl)) { "安装包链接不是官方仓库" }
        destinationDir.mkdirs()
        val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "JAgent-update.apk" }
        val targetFile = File(destinationDir, safeName)
        if (targetFile.isFile && isValidApkFile(targetFile, asset.sizeBytes)) {
            val size = targetFile.length()
            onProgress(size, size)
            return@withContext targetFile
        }
        // Clean stale APK/partial files so cache doesn't grow across versions.
        destinationDir.listFiles()?.forEach { old ->
            if (old.isFile && old.name != safeName) old.delete()
        }
        val partFile = File(destinationDir, "$safeName.part")
        if (partFile.exists()) partFile.delete()

        val request = Request.Builder()
            .url(asset.downloadUrl)
            .header("User-Agent", "suixing-android")
            .build()
        val call = downloadHttp.newCall(request)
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
        try {
            response.use { res ->
                if (!res.isSuccessful) throw IOException("下载安装包失败（HTTP ${res.code}）")
                if (!isOfficialDownloadRedirectHost(res.request.url.host)) {
                    throw IOException("安装包重定向目标不是官方源")
                }
                val body = res.body
                val contentLength = body.contentLength().takeIf { it > 0L } ?: asset.sizeBytes
                var downloaded = 0L
                var lastReportMs = 0L
                val buffer = ByteArray(32 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L || (contentLength > 0L && downloaded >= contentLength)) {
                                lastReportMs = now
                                onProgress(downloaded, contentLength)
                            }
                        }
                        output.flush()
                    }
                }
                if (!isValidApkFile(partFile, asset.sizeBytes)) {
                    partFile.delete()
                    throw IOException("安装包校验失败，请重试下载")
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(targetFile.length(), targetFile.length())
                targetFile
            }
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }
}

internal fun isValidApkFile(file: File, expectedSizeBytes: Long): Boolean {
    if (!file.isFile) return false
    val len = file.length()
    if (len < 4L) return false
    if (expectedSizeBytes > 0L && len != expectedSizeBytes) return false
    return runCatching {
        file.inputStream().use { stream ->
            val header = ByteArray(4)
            stream.read(header) == 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }
    }.getOrDefault(false)
}

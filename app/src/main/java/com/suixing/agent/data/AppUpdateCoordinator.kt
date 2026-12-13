package com.suixing.agent.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.suixing.agent.service.AppUpdateNotifications
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UPDATE_PREFS_NAME = "suixing_release_updates"
private const val KEY_AUTO_CHECK = "auto_check"
private const val KEY_LAST_CHECK_MS = "last_check_ms"
private const val KEY_IGNORED_VERSION = "ignored_version"
private const val KEY_CACHED_ETAG = "cached_etag"
private const val KEY_CACHED_JSON = "cached_json"
private const val UPDATE_CACHE_SUBDIR = "app_updates"

// Conditional ETag/304 checks do not consume GitHub API rate limit, so a 15-minute cooldown keeps
// users promptly notified of newly published releases without spamming requests.
internal const val AUTO_UPDATE_COOLDOWN_MS = 15L * 60L * 1000L

@Immutable
internal sealed interface AppUpdateDownloadState {
    @Immutable
    data object Idle : AppUpdateDownloadState

    @Immutable
    data class Downloading(
        val fileName: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long = 0L,
        val routeLabel: String = "",
    ) : AppUpdateDownloadState {
        val fraction: Float?
            get() = if (downloadedBytes > 0L && totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
    }

    @Immutable
    data class ReadyToInstall(
        val filePath: String,
        val fileName: String,
        val version: String,
    ) : AppUpdateDownloadState

    @Immutable
    data class Failed(val message: String) : AppUpdateDownloadState
}

@Immutable
internal data class AppUpdateState(
    val currentVersion: String = "",
    val autoCheckEnabled: Boolean = true,
    val checking: Boolean = false,
    val latestRelease: ReleaseInfo? = null,
    val relation: ReleaseRelation? = null,
    val selectedAsset: ReleaseAsset? = null,
    val ignoredVersion: String? = null,
    val dialogVisible: Boolean = false,
    val message: String = "",
    val download: AppUpdateDownloadState = AppUpdateDownloadState.Idle,
) {
    val availableUpdate: ReleaseInfo?
        get() = latestRelease?.takeIf { relation == ReleaseRelation.UPDATE_AVAILABLE }
}

internal fun shouldRunAutoUpdateCheck(
    autoCheckEnabled: Boolean,
    lastCheckMs: Long,
    nowMs: Long,
    cooldownMs: Long = AUTO_UPDATE_COOLDOWN_MS,
): Boolean {
    if (!autoCheckEnabled) return false
    if (lastCheckMs <= 0L) return true
    return nowMs < lastCheckMs || (nowMs - lastCheckMs) >= cooldownMs
}

internal fun shouldPromptForUpdate(
    relation: ReleaseRelation,
    releaseVersion: String,
    ignoredVersion: String?,
): Boolean = relation == ReleaseRelation.UPDATE_AVAILABLE &&
    !releaseVersion.equals(ignoredVersion, ignoreCase = true)

internal object AppUpdateCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checker = ReleaseChecker()
    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    @Volatile
    private var prefsLoaded = false

    @Volatile
    private var cachedVersionName: String? = null

    @Volatile
    private var promptedVersionThisProcess: String? = null

    @Volatile
    private var lastAutoCheckFailed = false

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE)

    suspend fun ensureInitialized(context: Context) {
        if (prefsLoaded && !cachedVersionName.isNullOrBlank()) return
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            val sp = prefs(appContext)
            val autoCheck = sp.getBoolean(KEY_AUTO_CHECK, true)
            val ignored = sp.getString(KEY_IGNORED_VERSION, null)?.takeIf { it.isNotBlank() }
            val version = readVersionName(appContext)
            prefsLoaded = true
            _state.update { current ->
                current.copy(
                    currentVersion = version,
                    autoCheckEnabled = autoCheck,
                    ignoredVersion = ignored,
                )
            }
        }
    }

    fun maybeAutoCheck(context: Context) {
        val appContext = context.applicationContext
        if (checkJob?.isActive == true) return
        checkJob = scope.launch {
            ensureInitialized(appContext)
            val sp = prefs(appContext)
            val autoEnabled = sp.getBoolean(KEY_AUTO_CHECK, true)
            val lastCheckMs = sp.getLong(KEY_LAST_CHECK_MS, 0L)
            val nowMs = System.currentTimeMillis()
            if (!lastAutoCheckFailed && !shouldRunAutoUpdateCheck(autoEnabled, lastCheckMs, nowMs)) {
                restoreCachedUpdateIfNewer(appContext, sp)
                return@launch
            }
            if (!autoEnabled) return@launch
            performCheck(appContext, manual = false)
        }
    }

    fun checkNow(context: Context) {
        val appContext = context.applicationContext
        if (checkJob?.isActive == true) return
        checkJob = scope.launch {
            ensureInitialized(appContext)
            performCheck(appContext, manual = true)
        }
    }

    fun openDialogIfUpdateAvailable() {
        _state.update { current ->
            if (current.availableUpdate != null) current.copy(dialogVisible = true) else current
        }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialogVisible = false) }
    }

    fun ignoreCurrentUpdate(context: Context) {
        val appContext = context.applicationContext
        val version = _state.value.availableUpdate?.version ?: return
        _state.update { it.copy(ignoredVersion = version, dialogVisible = false) }
        scope.launch {
            prefs(appContext).edit().putString(KEY_IGNORED_VERSION, version).apply()
        }
    }

    fun clearIgnoredVersion(context: Context) {
        val appContext = context.applicationContext
        _state.update { it.copy(ignoredVersion = null) }
        scope.launch {
            prefs(appContext).edit().remove(KEY_IGNORED_VERSION).apply()
        }
    }

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        _state.update { it.copy(autoCheckEnabled = enabled) }
        scope.launch {
            prefs(appContext).edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
        }
    }

    @Volatile
    private var lastContext: Context? = null

    fun startDownload(context: Context) {
        val appContext = context.applicationContext
        lastContext = appContext
        val snapshot = _state.value
        val release = snapshot.availableUpdate ?: return
        val asset = snapshot.selectedAsset ?: return
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            _state.update {
                it.copy(
                    dialogVisible = true,
                    download = AppUpdateDownloadState.Downloading(
                        fileName = asset.name,
                        downloadedBytes = 0L,
                        totalBytes = asset.sizeBytes,
                        speedBytesPerSec = 0L,
                        routeLabel = "直连",
                    ),
                )
            }
            AppUpdateNotifications.showProgress(
                context = appContext,
                version = release.version,
                downloadedBytes = 0L,
                totalBytes = asset.sizeBytes,
                speedBytesPerSec = 0L,
                routeLabel = "直连",
                force = true,
            )
            try {
                val dir = File(appContext.cacheDir, UPDATE_CACHE_SUBDIR)
                val apkFile = checker.downloadApk(
                    asset = asset,
                    destinationDir = dir,
                    verifySignature = { file -> verifyApkMatchesInstalledApp(appContext, file) },
                ) { downloaded, total, speed, routeLabel ->
                    _state.update { current ->
                        if (current.download is AppUpdateDownloadState.Downloading) {
                            current.copy(
                                download = AppUpdateDownloadState.Downloading(
                                    fileName = asset.name,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                    speedBytesPerSec = speed,
                                    routeLabel = routeLabel,
                                ),
                            )
                        } else {
                            current
                        }
                    }
                    AppUpdateNotifications.showProgress(
                        context = appContext,
                        version = release.version,
                        downloadedBytes = downloaded,
                        totalBytes = total,
                        speedBytesPerSec = speed,
                        routeLabel = routeLabel,
                    )
                }
                _state.update {
                    it.copy(
                        download = AppUpdateDownloadState.ReadyToInstall(
                            filePath = apkFile.absolutePath,
                            fileName = apkFile.name,
                            version = release.version,
                        ),
                    )
                }
                AppUpdateNotifications.showReady(appContext, release.version, apkFile.name)
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(download = AppUpdateDownloadState.Idle) }
                AppUpdateNotifications.cancel(appContext)
                throw cancelled
            } catch (error: Exception) {
                val reason = error.message ?: "下载安装包失败，请检查网络或前往发布页下载"
                _state.update {
                    it.copy(
                        download = AppUpdateDownloadState.Failed(reason),
                    )
                }
                AppUpdateNotifications.showFailed(appContext, release.version, reason)
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.update { it.copy(download = AppUpdateDownloadState.Idle) }
        lastContext?.let { AppUpdateNotifications.cancel(it) }
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }

    fun launchApkInstaller(context: Context, filePath: String): Boolean {
        val file = File(filePath)
        if (!file.isFile) {
            _state.update { it.copy(download = AppUpdateDownloadState.Idle) }
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.filedelivery", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            AppUpdateNotifications.cancel(context)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun restoreCachedUpdateIfNewer(appContext: Context, sp: SharedPreferences) {
        val cachedJson = sp.getString(KEY_CACHED_JSON, null) ?: return
        val info = runCatching { parseReleaseInfo(cachedJson) }.getOrNull() ?: return
        val version = readVersionName(appContext)
        if (version == "?") return
        val relation = runCatching { releaseRelation(version, info.version) }.getOrNull() ?: return
        if (relation != ReleaseRelation.UPDATE_AVAILABLE) return
        val ignored = sp.getString(KEY_IGNORED_VERSION, null)?.takeIf { it.isNotBlank() }
        val asset = selectReleaseApk(info.assets, supportedDeviceAbis())
        val shouldAutoPrompt = shouldPromptForUpdate(relation, info.version, ignored) &&
            !info.version.equals(promptedVersionThisProcess, ignoreCase = true)
        if (shouldAutoPrompt) {
            promptedVersionThisProcess = info.version
        }
        _state.update { current ->
            current.copy(
                currentVersion = version,
                latestRelease = info,
                relation = relation,
                selectedAsset = asset,
                ignoredVersion = ignored,
                message = "当前版本 v$version，可更新至 ${info.version}。",
                dialogVisible = current.dialogVisible || shouldAutoPrompt,
            )
        }
    }

    private suspend fun performCheck(appContext: Context, manual: Boolean) {
        val version = readVersionName(appContext)
        if (version == "?") return
        _state.update { current ->
            current.copy(
                currentVersion = version,
                checking = true,
                download = if (current.download is AppUpdateDownloadState.Failed) {
                    AppUpdateDownloadState.Idle
                } else {
                    current.download
                },
            )
        }
        val sp = prefs(appContext)
        val cachedEtag = sp.getString(KEY_CACHED_ETAG, null)
        val cachedJson = sp.getString(KEY_CACHED_JSON, null)
        val ignored = sp.getString(KEY_IGNORED_VERSION, null)?.takeIf { it.isNotBlank() }
        try {
            val outcome = checker.fetchLatest(etag = if (cachedJson != null) cachedEtag else null)
            val nowMs = System.currentTimeMillis()
            val editor = sp.edit().putLong(KEY_LAST_CHECK_MS, nowMs)
            val info = when {
                outcome.notModified -> cachedJson?.let { runCatching { parseReleaseInfo(it) }.getOrNull() }
                else -> {
                    if (!outcome.etag.isNullOrBlank()) editor.putString(KEY_CACHED_ETAG, outcome.etag)
                    if (!outcome.rawJson.isNullOrBlank()) editor.putString(KEY_CACHED_JSON, outcome.rawJson)
                    outcome.info
                }
            }
            editor.apply()
            lastAutoCheckFailed = false

            if (info == null) {
                _state.update {
                    it.copy(
                        checking = false,
                        latestRelease = null,
                        relation = null,
                        selectedAsset = null,
                        message = "暂时没有可供检查的正式版本。",
                        dialogVisible = manual,
                    )
                }
                return
            }
            val relation = releaseRelation(version, info.version)
            val asset = if (relation == ReleaseRelation.UPDATE_AVAILABLE) {
                selectReleaseApk(info.assets, supportedDeviceAbis())
            } else {
                null
            }
            val msg = when (relation) {
                ReleaseRelation.UPDATE_AVAILABLE -> "当前版本 v$version，可更新至 ${info.version}。"
                ReleaseRelation.CURRENT -> "当前已是最新正式版本 v$version。"
                ReleaseRelation.LOCAL_AHEAD -> "当前 v$version，已领先最新正式版 ${info.version}。"
            }
            val shouldAutoPrompt = !manual &&
                shouldPromptForUpdate(relation, info.version, ignored) &&
                !info.version.equals(promptedVersionThisProcess, ignoreCase = true)
            if (shouldAutoPrompt || (manual && relation == ReleaseRelation.UPDATE_AVAILABLE)) {
                promptedVersionThisProcess = info.version
            }
            val shouldShow = manual || shouldAutoPrompt
            _state.update { current ->
                val resetDownload = current.download is AppUpdateDownloadState.ReadyToInstall &&
                    current.download.version != info.version
                current.copy(
                    currentVersion = version,
                    checking = false,
                    latestRelease = info,
                    relation = relation,
                    selectedAsset = asset,
                    ignoredVersion = ignored,
                    message = msg,
                    dialogVisible = current.dialogVisible || shouldShow,
                    download = if (resetDownload) AppUpdateDownloadState.Idle else current.download,
                )
            }
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(checking = false) }
            throw cancelled
        } catch (error: Exception) {
            if (!manual) lastAutoCheckFailed = true
            _state.update { current ->
                current.copy(
                    checking = false,
                    message = if (manual) {
                        "检查更新失败：${error.message ?: "请检查网络后重试"}"
                    } else {
                        current.message
                    },
                    dialogVisible = current.dialogVisible || manual,
                )
            }
        }
    }

    private fun readVersionName(context: Context): String {
        cachedVersionName?.let { return it }
        val resolved = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "?" }
        if (resolved != "?") cachedVersionName = resolved
        return resolved
    }

    private fun supportedDeviceAbis(): List<String> =
        Build.SUPPORTED_ABIS?.toList().orEmpty()
}

package com.suixing.agent.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.suixing.agent.MainActivity
import com.suixing.agent.R
import com.suixing.agent.data.AppUpdateCoordinator
import com.suixing.agent.data.formatUpdateBytes
import com.suixing.agent.data.formatUpdateSpeed
import kotlin.math.roundToInt

/** Silent progress & completion notifications for in-app APK update downloads. */
internal object AppUpdateNotifications {
    private const val PROGRESS_CHANNEL_ID = "suixing_app_update_progress"
    private const val RESULT_CHANNEL_ID = "suixing_app_update_result"
    private const val NOTIFICATION_ID = 1408
    private const val MIN_PROGRESS_NOTIFY_INTERVAL_MS = 500L
    const val EXTRA_OPEN_UPDATE = "com.suixing.agent.extra.OPEN_UPDATE"

    @Volatile
    private var lastNotifyUptimeMs = 0L

    @Volatile
    private var lastRouteLabel = ""

    private fun managerIfAllowed(context: Context): NotificationManager? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return null
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (!manager.areNotificationsEnabled()) return null
        return manager
    }

    private fun ensureChannels(manager: NotificationManager) {
        if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(PROGRESS_CHANNEL_ID, "应用更新下载", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "后台下载新版本安装包时显示实时进度"
                    setShowBadge(false)
                },
            )
        }
        if (manager.getNotificationChannel(RESULT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(RESULT_CHANNEL_ID, "应用更新就绪", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "新版本下载完成或失败时提醒"
                },
            )
        }
    }

    private fun openUpdateIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIFICATION_ID,
        Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_OPEN_UPDATE, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun showProgress(
        context: Context,
        version: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speedBytesPerSec: Long,
        routeLabel: String,
        force: Boolean = false,
    ) {
        val now = SystemClock.uptimeMillis()
        val routeChanged = routeLabel != lastRouteLabel
        if (!force && !routeChanged && now - lastNotifyUptimeMs < MIN_PROGRESS_NOTIFY_INTERVAL_MS) return
        val manager = managerIfAllowed(context) ?: return
        ensureChannels(manager)
        lastNotifyUptimeMs = now
        lastRouteLabel = routeLabel

        val indeterminate = downloadedBytes <= 0L || totalBytes <= 0L
        val percent = if (!indeterminate) {
            ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
        val speedText = formatUpdateSpeed(speedBytesPerSec)
        val contentText = when {
            downloadedBytes <= 0L -> if (routeLabel.isNotBlank()) "正在连接（$routeLabel）…" else "正在连接下载源…"
            totalBytes > 0L -> buildString {
                append(formatUpdateBytes(downloadedBytes))
                append(" / ")
                append(formatUpdateBytes(totalBytes))
                append("（").append(percent).append("%）")
                if (speedText.isNotEmpty()) append(" · ").append(speedText)
                if (routeLabel.isNotBlank()) append(" · ").append(routeLabel)
            }
            else -> buildString {
                append("已下载 ").append(formatUpdateBytes(downloadedBytes))
                if (speedText.isNotEmpty()) append(" · ").append(speedText)
                if (routeLabel.isNotBlank()) append(" · ").append(routeLabel)
            }
        }
        val notification = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spark)
            .setContentTitle("正在下载 JAgent $version")
            .setContentText(contentText)
            .setContentIntent(openUpdateIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(if (indeterminate) 0 else 100, percent, indeterminate)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    fun showReady(context: Context, version: String, fileName: String) {
        val manager = managerIfAllowed(context) ?: return
        ensureChannels(manager)
        lastNotifyUptimeMs = 0L
        lastRouteLabel = ""
        val notification = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spark)
            .setContentTitle("JAgent $version 已下载完成")
            .setContentText("点击安装 $fileName")
            .setContentIntent(openUpdateIntent(context))
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    fun showFailed(context: Context, version: String, reason: String) {
        val manager = managerIfAllowed(context) ?: return
        ensureChannels(manager)
        lastNotifyUptimeMs = 0L
        lastRouteLabel = ""
        val notification = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spark)
            .setContentTitle("JAgent $version 下载失败")
            .setContentText(reason.ifBlank { "点击打开应用重试下载" })
            .setContentIntent(openUpdateIntent(context))
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    fun cancel(context: Context) {
        lastNotifyUptimeMs = 0L
        lastRouteLabel = ""
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    fun consumeIntent(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_OPEN_UPDATE, false)) return
        intent.removeExtra(EXTRA_OPEN_UPDATE)
        AppUpdateCoordinator.openDialogIfUpdateAvailable()
    }
}

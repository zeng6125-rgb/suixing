package com.suixing.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.suixing.agent.R
import com.suixing.agent.core.Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Only hold CPU wake lock while at least one run is actively executing (not parked on approval/question),
 * or briefly during the startup grace window between `startForegroundService` and `runsFlow` registration.
 */
internal fun shouldHoldRunWakeLock(
    runIds: Set<String>,
    pendingGateIds: Set<String>,
    inStartupGrace: Boolean,
): Boolean = if (runIds.isNotEmpty()) {
    runIds.any { it !in pendingGateIds }
} else {
    inStartupGrace
}

/** Keeps the process alive (and visible) while a long agent task is running. */
class AgentForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "Suixing_agent"
        private const val NOTIFICATION_ID = 1201
        private const val GRANT_REQUEST = 1203
        internal const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L
        internal const val WAKE_LOCK_RENEW_MS = 8L * 60L * 1000L
        internal const val WAKE_LOCK_STARTUP_GRACE_MS = 10_000L

        /** Shown instead of the usual line when the console could not start for lack of the grant. */
        private const val CONSOLE_BLOCKED_TEXT = "悬浮窗权限未开启，悬浮球无法显示：点此开启"

        fun start(context: Context, text: String = "正在执行任务") {
            val intent = Intent(context, AgentForegroundService::class.java).putExtra(EXTRA_TEXT, text)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            // Two conversations can run at once and each one stops the service when it ends, so
            // the stop is declined while any run is still live: otherwise the first run to
            // finish would take the notification, the process's foreground protection and the
            // console down while the other was still working.
            if (Core.engine.runsFlow.value.isNotEmpty()) return
            try {
                context.stopService(Intent(context, AgentForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }

        private const val EXTRA_TEXT = "text"
    }

    /**
     * Settings live in DataStore, which only reads suspendingly, and `onStartCommand`
     * is a synchronous callback — so the console's gate is read on this scope. The
     * answer arrives milliseconds later, long before the run has anything to show.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 一次 run 期间持有的 partial wakelock —— **息屏后 CPU 不休眠**。
     *
     * 前台服务只保证进程不被杀，**不阻止 CPU 休眠**：息屏一段时间后设备进 doze，socket 被冻结，
     * 表现就是"切后台/息屏后回答卡住，点亮屏幕才继续"。
     *
     * 采用带超时的 `acquire(WAKE_LOCK_TIMEOUT_MS)` 并在真实运行期每 [WAKE_LOCK_RENEW_MS] 续期，
     * 全部任务进入等待用户审批/提问或空闲后立即释放，避免异常/遗漏路径长时间常驻持锁。
     */
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockJob: Job? = null
    private var observedRun = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Core.startup.backgroundStarting()
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在执行任务"
        ensureChannel()
        observedRun = false
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification(text))
        ensureWakeLockObserver()
        // Started after startForeground, not in onCreate: a process that is already
        // running a foreground service may start another one on Android 12+, and one
        // that is merely about to is not.
        // The console appears when either switch could show it: 常驻, or 「运行时显示」, which is
        // the one that needs it most — the drawer switch is off, the user is in another app, and
        // this run is the only reason a ball should be on their screen at all. With both off a run
        // is silent, as before.
        scope.launch {
            val settings = Core.settings.current()
            if (!settings.floatingConsole && !settings.consoleWhileRunning) return@launch
            // The console declines to start without the overlay grant, and a run that quietly
            // shows no ball is indistinguishable from a broken switch: say why in the
            // notification the run already has, with the one tap that fixes it. Any other
            // reason a start failed leaves the notification alone.
            if (FloatConsoleService.start(this@AgentForegroundService) ||
                FloatConsoleService.canDrawOverlays(this@AgentForegroundService)
            ) {
                return@launch
            }
            startForeground(NOTIFICATION_ID, buildNotification(CONSOLE_BLOCKED_TEXT, overlayGrantIntent()))
        }
        return START_NOT_STICKY
    }

    /**
     * The run is over; the console follows only when it was there for the run.
     *
     * This is where 「常驻」 used to die: a run ending took the console service down with it, so a
     * switch that says ON kept its setting while there was nothing left to draw the ball — and
     * nothing started it again until the next run. 常驻 means the service outlives every run, so
     * the stop now happens only when the drawer's switch is off.
     *
     * The settings are read on [Core.appScope] because DataStore only reads suspendingly and
     * `onDestroy` is a synchronous callback; the value is the one this run ended under.
     */
    override fun onDestroy() {
        wakeLockJob?.cancel()
        wakeLockJob = null
        releaseWakeLock()
        scope.cancel()
        Core.appScope.launch {
            if (!Core.settings.current().floatingConsole) {
                FloatConsoleService.stop(this@AgentForegroundService)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureWakeLockObserver() {
        wakeLockJob?.cancel()
        wakeLockJob = scope.launch {
            combine(Core.engine.runsFlow, Core.gate.pending) { runs, pending ->
                runs.keys to pending.keys
            }
                .distinctUntilChanged()
                .collectLatest { (runIds, pendingIds) ->
                    if (runIds.isNotEmpty()) {
                        observedRun = true
                        if (shouldHoldRunWakeLock(runIds, pendingIds, inStartupGrace = false)) {
                            while (isActive) {
                                acquireWakeLock()
                                delay(WAKE_LOCK_RENEW_MS)
                            }
                        } else {
                            releaseWakeLock()
                        }
                    } else if (!observedRun) {
                        acquireWakeLock()
                        delay(WAKE_LOCK_STARTUP_GRACE_MS)
                        if (Core.engine.runsFlow.value.isEmpty()) {
                            releaseWakeLock()
                        }
                    } else {
                        releaseWakeLock()
                    }
                }
        }
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: run {
            val power = getSystemService(PowerManager::class.java) ?: return
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "suixing:run").apply {
                // 不计数：避免 acquire/release 次数不配对导致永远不释放
                setReferenceCounted(false)
                wakeLock = this
            }
        }
        try {
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            try {
                if (lock.isHeld) lock.release()
            } catch (_: Throwable) {
            }
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "任务执行", NotificationManager.IMPORTANCE_LOW).apply {
            description = "JAgent执行任务时的常驻通知"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, open: PendingIntent? = null): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spark)
            .setContentTitle("JAgent")
            .setContentText(text)
            .apply { open?.let { setContentIntent(it) } }
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    /** The system's overlay-grant page: the one tap that turns the switch back into a ball. */
    private fun overlayGrantIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        GRANT_REQUEST,
        FloatConsoleService.overlayPermissionIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

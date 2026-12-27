package com.suixing.agent

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.suixing.agent.core.Core
import kotlinx.coroutines.launch

class SuixingApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Core.init(this)
        // MCP servers are reconnected after first frame/content readiness so their tools are
        // warmed in the background without competing with first-frame startup IO.
        Core.appScope.launch {
            Core.startup.awaitMaintenance()
            Core.mcp.load()
        }
        // Pre-build lazily parsed MIUIX menu/overlay ImageVectors off the main thread once
        // startup finishes so the first popup/menu open does zero vector path parsing.
        Core.appScope.launch {
            Core.startup.awaitMaintenance()
            try {
                com.suixing.agent.ui.components.warmOverlayIcons()
            } catch (_: Throwable) {
            }
        }
        // 老文件里的 API Key 是**明文**躺在 settings_json 里的：启动维护期一次性换成 Keystore
        // 密文（顺带把明文从文件里抹掉）。之后每次落盘都自动加密（见 SettingsRepository）。
        Core.appScope.launch {
            Core.startup.maintenance { Core.settings.migrateSecrets() }
        }
        // **诊断残留过期清理**（issue #58）：`last-http-error.json` 只在出错时覆盖写，
        // 没有下一次错误就会一直留在私有目录里（含模型名与时间）。完整转储开关已限制 15 分钟，
        // 文件本身也按同一窗口过期。只认这两个固定名字，绝不碰会话与工具输出。
        Core.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            Core.startup.maintenance {
                try {
                    com.suixing.agent.llm.expireDiagnosticFiles(filesDir)
                } catch (_: Throwable) {
                }
            }
        }
        // **会话落盘自愈**（0.8.308）：0.8.307 那版误把会话写进了新格式（`chats/store/`），
        // 并把旧文件改名成 `<id>.json.migrated` ⇒ 对旧版本不可见、导出与文件详情也读不到。
        // 这里在启动后（不是 load() 的锁内）做一次性修复：能改名的改名回来、只有新格式副本的
        // 读出来重新落成 `<id>.json`（校验通过才删副本），失败则什么都不删、下次再试。
        // 可中断可重入：任何时刻被杀都留着一份完整的数据。
        //
        // **异常必须在这里吃掉**：`Core.appScope` 是 `SupervisorJob() + Dispatchers.Default`，
        // 协程里逃出去的异常会走默认未捕获处理器 ⇒ Android 上直接崩进程。自愈失败（坏文件、
        // 磁盘满、权限）绝不能变成"打开就闪退"，所以整段 runCatching + 只记日志。
        // **repair 与 migrate 必须串行**（issue #33 根因 3）。
        //
        // **旧格式兼容层已整段删除**（issue #40）：写路径自 0.8.317 起全在 `store/`，
        // 而 repair/migrate 是反向操作（把 store 拆回 `.json`）—— 那正是 #33 数据丢失的
        // 触发条件之一。删掉之后，**启动不再遍历 `chats/` 目录**，也不再有任何反方向的写操作。
        // 若机器上仍有未迁移的旧文件，`load()` 会打一条 ERROR 日志说明它们不会出现在列表里。
        observeForeground()
    }

    /**
     * Re-reads the cheap capability facts every time the app comes back to the front.
     *
     * The user toggles the accessibility service or grants Shizuku in *another* app,
     * so the state this one shows is stale by the time they return; without this the
     * card would claim the service is off until they leave the page and come back.
     * Root is deliberately not re-probed here — that would put a superuser prompt in
     * front of someone who only switched apps.
     */
    private fun observeForeground() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    Core.appScope.launch { Core.capabilities.refresh() }
                }
            },
        )
    }
}

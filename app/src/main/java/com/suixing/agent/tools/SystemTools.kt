package com.suixing.agent.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.service.TouchFx
import com.suixing.agent.service.uiOperationLabel
import com.suixing.agent.virtualscreen.VirtualScreenControl
import com.suixing.agent.virtualscreen.VirtualScreenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Things every phone agent needs and that need no extra privilege: what device
 * this is, what is installed, launching apps, the clipboard and long-term notes.
 */
private const val APPS_CACHE_TTL_MS = 60_000L

/** 主线程 Handler：进程内复用，避免每次调用都 new（见 [SystemTools.onMainThread]）。 */
private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
private val deviceInfoTimeFormat = ThreadLocal.withInitial {
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE", Locale.CHINA)
}

/** Pending tool operations belong to the caller, including their queued closures. */
internal suspend fun <T> awaitToolCallback(
    post: (Runnable) -> Boolean,
    remove: (Runnable) -> Unit,
    block: () -> T,
): T = suspendCancellableCoroutine { continuation ->
    val action = Runnable {
        // Removal can lose a race with dequeueing; a canceled tool must still skip the action.
        if (!continuation.isActive) return@Runnable
        val result = runCatching { block() }
        if (continuation.isActive) continuation.resumeWith(result)
    }
    val accepted = post(action)
    // Register after posting: if cancellation happened during post(), registration invokes
    // removal immediately, instead of removing an action that has not been queued yet.
    continuation.invokeOnCancellation { remove(action) }
    if (!accepted && continuation.isActive) {
        continuation.resumeWith(Result.failure(IllegalStateException("工具操作未执行：主线程消息队列已关闭")))
    }
}

class SystemTools(
    private val context: Context,
    private val memory: MemoryStore,
    private val profile: UserProfileStore,
) : ToolGroup() {

    override val group: String = "系统"

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "device_info",
            "Device information: model, Android version, screen resolution, current time, battery, " +
                "storage and this app's version.",
            Schema.objectOf(emptyList()),
        ),
        ToolSpec(
            "list_apps",
            "List the launchable apps installed on the phone (name + package); query filters them.",
            Schema.objectOf(
                properties = listOf(
                    "query" to Schema.string("Filter by name or package; optional"),
                    "limit" to Schema.integer("Maximum results, default 80", default = 80, minimum = 1, maximum = 300),
                ),
            ),
        ),
        ToolSpec(
            "open_app",
            "Open an app: by package name first, or by its display name (e.g. WeChat).",
            Schema.objectOf(
                properties = listOf("target" to Schema.string("Package name or app name")),
                required = listOf("target"),
            ),
        ),
        ToolSpec(
            "open_url",
            "Open a URL with the system browser or the matching app.",
            Schema.objectOf(
                properties = listOf("url" to Schema.string("URL to open")),
                required = listOf("url"),
            ),
        ),
        ToolSpec(
            "clipboard_read",
            "Read the clipboard text. Note: on Android 10+ this only works while this app is in the foreground.",
            Schema.objectOf(emptyList()),
        ),
        ToolSpec(
            "clipboard_write",
            "Write to the clipboard — the reliable way to get long or Chinese text into another app's input field.",
            Schema.objectOf(
                properties = listOf("text" to Schema.string("Text to put on the clipboard")),
                required = listOf("text"),
            ),
        ),
        ToolSpec(
            "memory_write",
            "Save a long-term note to local memory (kept across sessions), e.g. the user's preferences " +
                "or frequently used paths.",
            Schema.objectOf(
                properties = listOf(
                    "key" to Schema.string("Key of the note"),
                    "value" to Schema.string("Note content"),
                ),
                required = listOf("key", "value"),
            ),
        ),
        ToolSpec(
            "memory_read",
            "Read local long-term notes; without key it returns all of them.",
            Schema.objectOf(properties = listOf("key" to Schema.string("Key to read; optional"))),
        ),
        ToolSpec(
            "profile_write",
            "Overwrite the whole user profile: the long-term picture of this user — communication style " +
                "and tone, personality, long-term goals, interests, work and life background, explicit " +
                "preferences and taboos. Do not put one-off task details here. Read it with profile_read " +
                "first so still-valid content is not lost.",
            Schema.objectOf(
                properties = listOf("text" to Schema.string("The whole profile; replaces the old one")),
                required = listOf("text"),
            ),
        ),
        ToolSpec(
            "profile_read",
            "Read the whole user profile. It already rides along with every request; read it when you " +
                "need to quote it verbatim or are about to overwrite it.",
            Schema.objectOf(emptyList()),
        ),
    )

    override suspend fun execute(name: String, args: JsonObject): ToolResult = when (name) {
        "device_info" -> deviceInfo()
        "list_apps" -> listApps(args)
        "open_app" -> openApp(args)
        "open_url" -> openUrl(args)
        "clipboard_read" -> clipboardRead()
        "clipboard_write" -> clipboardWrite(args)
        "memory_write" -> memoryWrite(args)
        "memory_read" -> memoryRead(args)
        "profile_write" -> profileWrite(args)
        "profile_read" -> profileRead()
        else -> ToolResult.failure("Unknown tool: $name")
    }

    private suspend fun deviceInfo(): ToolResult = withContext(Dispatchers.IO) { readDeviceInfo() }

    private fun readDeviceInfo(): ToolResult = try {
        val metrics = context.resources.displayMetrics
        val versionName = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        val freeGb = stat.availableBytes / 1024.0 / 1024.0 / 1024.0
        val totalGb = stat.totalBytes / 1024.0 / 1024.0 / 1024.0
        val battery = context.getSystemService(android.os.BatteryManager::class.java)
            ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val time = deviceInfoTimeFormat.get()!!.format(Date())
        ToolResult.success(buildString {
            appendLine("厂商/型号: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("安卓版本: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("屏幕: ${metrics.widthPixels} x ${metrics.heightPixels}, 密度 ${metrics.densityDpi}dpi")
            appendLine("当前时间: $time")
            if (battery >= 0) appendLine("电量: $battery%")
            appendLine("内部存储: 可用 ${formatFixed1(freeGb, Locale.US)} GB / 共 ${formatFixed1(totalGb, Locale.US)} GB")
            appendLine("本应用: ${context.packageName} v$versionName")
        }.trim())
    } catch (error: Exception) {
        ToolResult.failure("读取设备信息失败：${error.message ?: error.javaClass.simpleName}")
    }

    private data class CachedAppEntry(val packageName: String, val label: String)
    private data class CachedAppsSnapshot(val apps: List<CachedAppEntry>, val loadedAtMs: Long)

    @Volatile
    private var cachedApps: CachedAppsSnapshot? = null

    private fun loadLaunchableApps(forceRefresh: Boolean = false): List<CachedAppEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedApps?.takeIf { now - it.loadedAtMs < APPS_CACHE_TTL_MS }?.let { return it.apps }
        }
        val manager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = LinkedHashMap<String, String>()
        for (info in manager.queryIntentActivities(intent, 0)) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (seen.containsKey(pkg)) continue
            val label = runCatching { info.loadLabel(manager).toString() }.getOrDefault(pkg)
            seen[pkg] = label
        }
        val sorted = seen.entries
            .map { CachedAppEntry(it.key, it.value) }
            .sortedBy { it.label }
        cachedApps = CachedAppsSnapshot(sorted, now)
        return sorted
    }

    private suspend fun listApps(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val query = args.str("query")?.trim()?.lowercase()
            val limit = args.int("limit", 80).coerceIn(1, 300)
            val apps = loadLaunchableApps()
            val filtered = if (query.isNullOrEmpty()) {
                apps
            } else {
                apps.filter { entry ->
                    entry.label.contains(query, ignoreCase = true) || entry.packageName.contains(query, ignoreCase = true)
                }
            }
            if (filtered.isEmpty()) {
                ToolResult.success("没有匹配的应用（共扫描到 ${apps.size} 个可启动应用）")
            } else {
                val text = filtered.take(limit).joinToString("\n") { entry -> "${entry.label}  (${entry.packageName})" }
                val suffix = if (filtered.size > limit) "\n…共 ${filtered.size} 个，已截断" else ""
                ToolResult.success("共 ${filtered.size} 个：\n$text$suffix")
            }
        } catch (error: Exception) {
            ToolResult.failure("列出应用失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private suspend fun openApp(args: JsonObject): ToolResult {
        val target = args.str("target")?.trim().orEmpty()
        if (target.isEmpty()) return ToolResult.failure("缺少参数 target")
        // Bind the destination before lookup suspends; closing it must not redirect this call to the main screen.
        val display = VirtualScreenManager.state.value
        return TouchFx.withUiOperation(context, uiOperationLabel("open_app", if (display.running) display.displayId else -1)) {
            // The lookup scans every installed app (queryIntentActivities + loadLabel), which is a
            // visible stall on the main thread; only the launch itself stays there.
            val found = withContext(Dispatchers.IO) { runCatching { resolveLaunchIntent(target) } }
            val intent = found.getOrElse { error ->
                return@withUiOperation ToolResult.failure(error.message ?: "打开应用失败：${error.javaClass.simpleName}")
            }
            if (display.running) {
                return@withUiOperation try {
                    val id = VirtualScreenControl.launchIntent(context, intent, display.displayId)
                    ToolResult.success("已在虚拟屏 $id 打开 ${intent.component?.packageName ?: target}")
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ToolResult.failure(error.message ?: "虚拟屏应用启动失败")
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            // The screen is about to belong to another app. There is no touch point to draw a ring
            // around, so the edge flash is the whole signal that the agent did this.
            TouchFx.handoff(context)
            ToolResult.success("已打开 ${intent.component?.packageName ?: target}")
        }
    }

    /** PackageManager lookups only, off the main thread; throws when nothing matches. */
    private fun resolveLaunchIntent(target: String): Intent {
        val manager = context.packageManager
        manager.getLaunchIntentForPackage(target)?.let { return it }
        fun findMatch(apps: List<CachedAppEntry>): CachedAppEntry? = apps.firstOrNull { entry ->
            entry.label.equals(target, ignoreCase = true) ||
                entry.label.contains(target, ignoreCase = true) ||
                entry.packageName.equals(target, ignoreCase = true)
        }
        val wasCached = cachedApps != null
        val match = findMatch(loadLaunchableApps(forceRefresh = false))
            ?: (if (wasCached) findMatch(loadLaunchableApps(forceRefresh = true)) else null)
            ?: throw IllegalStateException("找不到应用「$target」，可以先用 list_apps 查包名")
        return manager.getLaunchIntentForPackage(match.packageName)
            ?: throw IllegalStateException("找到应用但没有启动入口：${match.packageName}")
    }

    private suspend fun openUrl(args: JsonObject): ToolResult {
        val url = args.str("url")?.trim().orEmpty()
        if (url.isEmpty()) return ToolResult.failure("缺少参数 url")
        return TouchFx.withUiOperation(context, "正在打开应用") {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                // A URL usually lands in a browser, which is the same handoff as launching an app.
                TouchFx.handoff(context)
                ToolResult.success("已打开 $url")
            }.getOrElse { ToolResult.failure("打开网址失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }

    private suspend fun clipboardRead(): ToolResult {
        val manager = context.getSystemService(ClipboardManager::class.java)
            ?: return ToolResult.failure("无法访问剪贴板服务")
        val text = onMainThread {
            runCatching {
                val clip = manager.primaryClip
                if (clip == null || clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(context).toString()
            }.getOrDefault("")
        }
        return if (text.isNullOrEmpty()) {
            ToolResult.failure("剪贴板为空，或本应用不在前台（安卓 10 以上限制）")
        } else {
            ToolResult.success(text)
        }
    }

    private suspend fun clipboardWrite(args: JsonObject): ToolResult {
        val text = args.str("text").orEmpty()
        if (text.isEmpty()) return ToolResult.failure("缺少参数 text")
        val manager = context.getSystemService(ClipboardManager::class.java)
            ?: return ToolResult.failure("无法访问剪贴板服务")
        val (done, readBack) = onMainThread {
            val ok = runCatching { manager.setPrimaryClip(ClipData.newPlainText("Suixing", text)) }.isSuccess
            if (!ok) {
                false to null
            } else {
                // **读回核验**（issue #44 第一条）：同一次主线程投递里直接同步读回，省去二次 Handler 往返。
                val verified = runCatching {
                    manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                }.getOrNull()
                true to verified
            }
        }
        if (!done) return ToolResult.failure("写入剪贴板失败")
        return when {
            readBack == text -> ToolResult.success("已写入剪贴板（${text.length} 字，已读回校验）")
            readBack == null -> ToolResult.failure(
                "剪贴板写入后读不回内容（写入 ${text.length} 字，读回为空）—— " +
                    "这台设备可能禁止了剪贴板读取，请改用其它方式把文本送过去",
            )
            else -> ToolResult.failure(
                "剪贴板内容与写入不一致（写入 ${text.length} 字，读回 ${readBack.length} 字）—— 写入未生效",
            )
        }
    }

    private suspend fun memoryWrite(args: JsonObject): ToolResult {
        val key = args.str("key")?.trim().orEmpty()
        val value = args.str("value").orEmpty()
        if (key.isEmpty()) return ToolResult.failure("缺少参数 key")
        // Checked here instead of leaving it to the store: `put` can only answer false, and the
        // generic "write failed, check storage" would send the model looking in the wrong place
        // for a note that is merely too long.
        if (value.length > MemoryStore.MAX_VALUE_LENGTH) {
            return ToolResult.failure(
                "内容过长（${value.length}/${MemoryStore.MAX_VALUE_LENGTH} 字），请精简后再记",
            )
        }
        val ok = memory.put(key, value)
        if (!ok) return ToolResult.failure("写入记忆失败，检查应用存储空间")
        // **读回核验**（issue #44 第一条）：`put` 返回 true 只代表写文件成功，
        // 读回来比一次才知道模型下次能不能取到同样的内容。
        val stored = memory.entries.value[key]?.value
        return when {
            stored == value -> ToolResult.success("已记住「$key」（已读回校验）")
            stored == null -> ToolResult.failure("写入记忆后读不回「$key」—— 本次未记住")
            else -> ToolResult.failure(
                "记忆内容与写入不一致（写入 ${value.length} 字，读回 ${stored.length} 字）—— 本次未记住",
            )
        }
    }

    private suspend fun memoryRead(args: JsonObject): ToolResult {
        val key = args.str("key")?.trim()
        val map = memory.entries.value
        if (map.isEmpty()) return ToolResult.success("（还没有任何备忘）")
        if (!key.isNullOrEmpty()) {
            val entry = map[key] ?: return ToolResult.success("没有找到「$key」")
            return ToolResult.success("$key = ${entry.value}")
        }
        return ToolResult.success(
            map.entries.joinToString("\n") { "${it.key} = ${it.value.value}" },
        )
    }

    private suspend fun profileWrite(args: JsonObject): ToolResult {
        val text = args.str("text").orEmpty()
        // Checked here instead of leaving it to the store: `write` can only answer false, and
        // the generic "写入失败" would send the model looking in the wrong place for a profile
        // that is merely too long.
        if (text.length > UserProfileStore.MAX_LENGTH) {
            return ToolResult.failure(
                "内容过长（${text.length}/${UserProfileStore.MAX_LENGTH} 字），请精简后再写",
            )
        }
        // 模型整篇重写时最容易发生的事：没把旧条目抄全 ⇒ 旧信息被抹掉。闸门在 store 里，
        // 这里只把拒绝原因原样交给模型，让它重写一份带着旧条目的完整版。
        val refused = profile.writeGuarded(text)
        if (refused != null) return ToolResult.failure("未写入：$refused")
        // **读回核验**（issue #44 第一条）：画像每轮请求都会带上，写坏了影响的是之后所有对话，
        // 所以这里必须确认存进去的就是刚写的那份，而不是"调用没报错"。
        val stored = profile.text.value
        return if (stored == text) {
            ToolResult.success("已更新用户画像（${text.length} 字，已读回校验）")
        } else {
            ToolResult.failure(
                "画像写入后读回不一致（写入 ${text.length} 字，读回 ${stored.length} 字）—— 本次未生效",
            )
        }
    }

    private suspend fun profileRead(): ToolResult {
        val text = profile.text.value
        return ToolResult.success(text.ifBlank { "（用户画像还是空的）" })
    }

    private suspend fun <T> onMainThread(block: () -> T): T = awaitToolCallback(
        post = { mainHandler.post(it) },
        remove = { mainHandler.removeCallbacks(it) },
        block = block,
    )
}

package com.suixing.agent.core

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.suixing.agent.agent.AgentEngine
import com.suixing.agent.agent.ApprovalGate
import com.suixing.agent.agent.SubagentRecords
import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.capability.Shell
import com.suixing.agent.data.ChatRepository
import com.suixing.agent.data.ConversationReads
import com.suixing.agent.data.ConversationViewports
import com.suixing.agent.data.GoalStore
import com.suixing.agent.data.JobStore
import com.suixing.agent.data.McpStore
import com.suixing.agent.data.MemoryStore
import com.suixing.agent.data.PerfMonitor
import com.suixing.agent.data.ScheduleStore
import com.suixing.agent.data.ScheduleWriter
import com.suixing.agent.data.SettingsRepository
import com.suixing.agent.data.TodoStore
import com.suixing.agent.data.UsageStore
import com.suixing.agent.plugins.PluginStore
import com.suixing.agent.data.UserProfileStore
import com.suixing.agent.mcp.McpManager
import com.suixing.agent.service.SchedulerService
import com.suixing.agent.service.ChatCompletionNotifications
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.tools.ToolRegistry
import com.suixing.agent.voice.Speaker
import com.suixing.agent.llm.LlmClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Process-wide service locator. The app is small enough that a hand-rolled
 * container keeps things readable; every field is created once in [init].
 */
object Core {
    @Volatile
    private var initialized = false

    /**
     * 主题模式的同步快照：1＝浅、2＝深、其它＝跟系统（与 `MainActivity` 里那份 when 同一套语义）。
     *
     * `settings.current()` 是挂起的，而 `MainActivity.onCreate` 必须在 `setContentView` **之前**
     * 决定用哪套启动主题 —— 那一刻没有协程可以等。所以这里只同步读独立的主题快照，
     * DataStore 由 IO 收集器异步读取并更新快照。读不到时保持 0＝跟系统，
     * 也就是资源系统本来的默认行为（不会崩，只是那一帧仍按系统 uiMode 画）。
     */
    @Volatile
    var themeMode: Int = 0
        private set

    @Volatile
    var initDurationNanos: Long = 0L
        private set

    lateinit var appContext: Context
        private set

    /** 性能记录（有界落盘）。设置里的「性能」页与调试都读它，见 [PerfMonitor]。 */
    lateinit var perf: PerfMonitor
        private set
    lateinit var settings: SettingsRepository
        private set
    lateinit var chats: ChatRepository
        private set
    internal lateinit var conversationReads: ConversationReads
        private set
    internal lateinit var conversationViewports: ConversationViewports
        private set

    /** The agent's long-term notes: `filesDir/memory.json`, shared with the UI. */
    lateinit var memory: MemoryStore
        private set

    /** 用户画像：`filesDir/profile.md`，纯文本，每次请求都注入系统提示词。 */
    lateinit var profile: UserProfileStore
        private set

    lateinit var capabilities: CapabilityHub
        private set
    lateinit var skills: SkillStore
        private set
    val speaker: Speaker by lazy { Speaker(appContext) }

    /** Background shell jobs; their logs live under `filesDir/jobs`. */
    val jobs: JobStore by lazy {
        JobStore(File(appContext.filesDir, "jobs"), appScope) { listOf(com.suixing.agent.tools.workspaceDir(appContext)) }
    }

    internal val linux: com.suixing.agent.terminal.LinuxInstaller by lazy {
        com.suixing.agent.terminal.LinuxInstaller(appContext, appScope)
    }
    internal val ssh: com.suixing.agent.ssh.SshStore by lazy {
        com.suixing.agent.ssh.SshStore(File(appContext.noBackupFilesDir, "ssh-config.json"))
    }
    internal val terminals: com.suixing.agent.terminal.TerminalSessionManager by lazy {
        com.suixing.agent.terminal.TerminalSessionManager(appContext, appScope, linux, ssh = ssh)
    }

    /** The task board: `filesDir/todos.json`, shared with the UI. */
    val todos: TodoStore by lazy { TodoStore(File(appContext.filesDir, "todos.json")) }

    /** The persistent objective: `filesDir/goal.json`, shared with the UI and the prompt. */
    lateinit var goals: GoalStore
        private set

    /** Reminders: `filesDir/schedules.json`. */
    val schedules: ScheduleStore by lazy { ScheduleStore(File(appContext.filesDir, "schedules.json")) }

    /** Serialized reminder mutation + arm, shared by UI, tools and SchedulerService. */
    internal val scheduleWriter: ScheduleWriter by lazy {
        ScheduleWriter(schedules) { SchedulerService.arm(appContext) }
    }

    /**
     * Installed plugins: one folder per plugin under `filesDir/plugins`.
     *
     * A store rather than a live registry: M1 installs, validates and shows what a package *would*
     * do. Nothing here is wired into the tool table or the prompt yet, which is why the UI is a
     * white-box view of the manifest rather than a switch that changes behaviour.
     */
    val plugins: PluginStore by lazy { PluginStore(File(appContext.filesDir, "plugins")) }

    /** Token usage aggregated from the chat transcripts; shared so one watermark serves all readers. */
    lateinit var usage: UsageStore
        private set

    val tools: ToolRegistry by lazy {
        ToolRegistry(
            appContext, capabilities, skills, speaker, settings, memory, profile, jobs, todos,
            goals, schedules, scheduleWriter,
        )
    }
    val mcp: McpManager by lazy { McpManager(McpStore(appContext), tools) }

    /** Outlives any screen: MCP servers keep running while the UI is gone. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val startup = StartupReadiness()
    internal val usageRefreshPolicy = UsageRefreshPolicy()

    /** One lazily prepared network owner for runs, setup and model metadata. */
    val llm: LlmClient by lazy { LlmClient() }

    /**
     * Shared on purpose: an approval prompt must be visible no matter which tab
     * the user is on, so the gate lives here and the dialog is rendered above the
     * navigation host rather than inside the chat screen.
     */
    lateinit var gate: ApprovalGate
        private set

    /**
     * Shared for the same reason as [gate]: the floating console drives the run that
     * the chat screen started, so both need the same instance to call `cancel()` and
     * `steer()` on. One engine, one run per conversation, many conversations at once.
     */
    lateinit var engine: AgentEngine
        private set

    internal fun showToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        if (!initialized || message.isBlank()) return
        val context = appContext
        appScope.launch(Dispatchers.Main.immediate) {
            Toast.makeText(context, message, duration).show()
        }
    }

    internal suspend fun beforeConversationDeleted(id: String) {
        check(!engine.isRunning(id)) { "这个会话正在执行任务，先停止或等当前任务结束再删除" }
        check(!engine.hasActiveStandaloneSubagent(id)) { "这个会话仍有子任务正在运行，先停止或等结束后再删除" }
        usage.preserveBeforeDeletion(id)
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val initStartNanos = System.nanoTime()
            appContext = context.applicationContext
            // 自带 bash/busybox 的目录（见 Shell.initBinaries 的注释）：只读一次，工具里同步取用。
            Shell.initBinaries(appContext.applicationInfo.nativeLibraryDir)
            settings = SettingsRepository(appContext)
            conversationReads = ConversationReads.create(
                appContext,
                appScope,
                onUnreadCompletion = { id ->
                    val title = chats.conversations.value.firstOrNull { it.id == id }?.title.orEmpty()
                    ChatCompletionNotifications.show(appContext, id, title)
                },
                onViewed = { id -> ChatCompletionNotifications.cancel(appContext, id) },
            )
            conversationViewports = ConversationViewports.create(appContext, appScope)
            chats = ChatRepository(appContext, onDeleted = { id ->
                conversationReads.forget(id)
                conversationViewports.forget(id)
                SubagentRecords.delete(id)
                usageRefreshPolicy.markDirty()
            }, beforeDeleted = ::beforeConversationDeleted)
            usage = UsageStore(appContext, chats.store)
            memory = MemoryStore(appContext)
            profile = UserProfileStore(appContext)
            capabilities = CapabilityHub(appContext, settings, beforeInitialProbe = startup::awaitMaintenance)
            skills = SkillStore(appContext)
            goals = GoalStore(File(appContext.filesDir, "goal.json"))
            perf = PerfMonitor(File(appContext.filesDir, "perf.json"))
            appScope.launch(Dispatchers.IO) {
                startup.maintenance { perf.load() }
            }
            gate = ApprovalGate(settings, appScope)
            engine = AgentEngine(
                llm = llm,
                scope = appScope,
                workspaceForChat = chats::workspace,
                onCompleted = { id ->
                    conversationReads.completed(id)
                    usageRefreshPolicy.markDirty()
                },
                goals = goals,
            )
            appScope.launch(Dispatchers.IO) {
                // Construct TLS in the background before the usual first send; no network request.
                startup.maintenance { try { llm.prepare() } catch (_: Throwable) {} }
            }
            val appearance = appContext.getSharedPreferences("startup_appearance", Context.MODE_PRIVATE)
            themeMode = appearance.getInt("theme_mode", 0)
            appScope.launch {
                settings.flow.collect {
                    themeMode = it.themeMode
                    if (appearance.getInt("theme_mode", -1) != it.themeMode) {
                        appearance.edit().putInt("theme_mode", it.themeMode).apply()
                    }
                }
            }
            appScope.launch(Dispatchers.Main.immediate) {
                try {
                    val lifecycle = ProcessLifecycleOwner.get().lifecycle
                    usageRefreshPolicy.onForegroundChanged(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    lifecycle.addObserver(
                        object : DefaultLifecycleObserver {
                            override fun onStart(owner: LifecycleOwner) {
                                usageRefreshPolicy.onForegroundChanged(true)
                            }

                            override fun onStop(owner: LifecycleOwner) {
                                usageRefreshPolicy.onForegroundChanged(false)
                            }
                        },
                    )
                } catch (_: Throwable) {
                }
            }
            appScope.launch(Dispatchers.IO) {
                startup.maintenance {
                    memory.load()
                    profile.load()
                }
            }
            // **用量缓存的周期刷新**（issue #41）：`refresh()` 原来只在用量页的
            // LaunchedEffect 里调 —— 页面不开就永远不写盘，实测 usage.json 三天没更新，
            // 用量页一打开才补算。这里开机先跑一次，之后每 30 分钟按前台态或完成/删除脏标记门控，
            // 避免纯后台静默且无新任务时唤醒扫盘；内部是水位增量，只扫新落盘的 meta。
            appScope.launch {
                while (true) {
                    if (usageRefreshPolicy.shouldRefresh()) {
                        val observedEpoch = usageRefreshPolicy.snapshotDirtyEpoch()
                        runCatching { startup.maintenance { usage.refresh() } }
                            .onSuccess { usageRefreshPolicy.markRefreshed(observedEpoch) }
                            .onFailure {
                                if (it is CancellationException) throw it
                                android.util.Log.w("suixing-usage", "periodic refresh failed", it)
                            }
                    }
                    kotlinx.coroutines.delay(30L * 60L * 1000L)
                }
            }
            // Alarms are dropped when the app is updated or force-stopped, so aiming the next
            // one on every launch is what keeps a reminder set weeks ago from going quiet.
            appScope.launch(Dispatchers.IO) {
                startup.maintenance { SchedulerService.arm(appContext) }
            }
            // 插件链路 clinit 探针（FEEDBACK v0.8.112 P0#1 / 真机 ExceptionInInitializerError）：
            // 启动时主动碰一次两个门面类，clinit 炸就把 cause 链写进 plugin-trace.log —— 这台真机
            // logcat 读不出来，不主动记就永远拿不到真凶。探针只读不写业务状态，失败也只落日志。
            appScope.launch {
                startup.maintenance {
                  for (probe in listOf(
                    { com.suixing.agent.plugins.ManifestValidator.rank("low") },
                    { com.suixing.agent.plugins.PluginRuntime.probeClinit() },
                )) {
                    val error = runCatching { probe() }.exceptionOrNull()
                    if (error is CancellationException) throw error
                    if (error != null) {
                        val chain = buildString {
                            append(error::class.java.simpleName)
                            error.message?.let { append("(").append(it).append(")") }
                            var cause = error.cause
                            var depth = 0
                            while (cause != null && depth < 4) {
                                append(" ← ").append(cause::class.java.simpleName)
                                cause.message?.let { append("(").append(it).append(")") }
                                cause = cause.cause
                                depth++
                            }
                        }
                        try { com.suixing.agent.plugins.appendPluginTrace("clinit 探针失败：$chain") } catch (_: Throwable) {}
                    }
                  }
                }
            }
            initDurationNanos = (System.nanoTime() - initStartNanos).coerceAtLeast(0L)
            initialized = true
        }
    }
}

/** Pure predicate governing whether the periodic background usage refresh should execute. */
internal fun shouldRunPeriodicUsageRefresh(
    initialDone: Boolean,
    inForeground: Boolean,
    dirty: Boolean,
): Boolean = !initialDone || inForeground || dirty

/** Tracks startup completion, process foreground state, and completed/deleted conversation epochs. */
internal class UsageRefreshPolicy(
    initialForeground: Boolean = false,
) {
    @Volatile
    private var initialDone: Boolean = false

    @Volatile
    private var foreground: Boolean = initialForeground

    @Volatile
    private var dirtyEpoch: Long = 0L

    @Volatile
    private var lastRefreshedEpoch: Long = -1L

    fun onForegroundChanged(inForeground: Boolean) {
        foreground = inForeground
    }

    @Synchronized
    fun markDirty() {
        dirtyEpoch++
    }

    @Synchronized
    fun snapshotDirtyEpoch(): Long = dirtyEpoch

    @Synchronized
    fun shouldRefresh(): Boolean = shouldRunPeriodicUsageRefresh(
        initialDone = initialDone,
        inForeground = foreground,
        dirty = dirtyEpoch != lastRefreshedEpoch,
    )

    @Synchronized
    fun markRefreshed(observedEpoch: Long) {
        initialDone = true
        if (observedEpoch > lastRefreshedEpoch) {
            lastRefreshedEpoch = observedEpoch
        }
    }
}

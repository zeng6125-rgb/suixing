package com.suixing.agent.terminal

import android.content.Context
import com.suixing.agent.core.AtomicFiles
import com.suixing.agent.data.NativeRuntimeWire
import com.suixing.agent.ssh.SshClient
import com.suixing.agent.ssh.SshStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
internal data class TerminalInfo(
    val id: String,
    val name: String,
    val kind: String,
    val shell: String,
    val cwd: String,
    val pid: Int? = null,
    val phase: String = "running",
    val ownerChatId: String? = null,
    val exitCode: Int? = null,
    val note: String? = null,
)

internal data class TerminalEntry(val info: TerminalInfo, val session: TerminalSession? = null)

/** Process owner, independent of a screen or chat run. No PTY handle is restored after process death. */
internal class TerminalSessionManager(
    private val context: Context,
    appScope: CoroutineScope,
    private val linux: LinuxInstaller,
    private val runtime: TerminalSessionRuntime = AndroidTerminalSessionRuntime,
    private val ssh: SshStore? = null,
) {
    private val scope = CoroutineScope(SupervisorJob(appScope.coroutineContext[Job]) + runtime.main)
    private val mutex = Mutex()
    private var pendingSsh = 0
    private val _entries = MutableStateFlow<List<TerminalEntry>>(emptyList())
    val entries = _entries.asStateFlow()
    val openRequested = MutableStateFlow(false)
    private val _backgroundWarning = MutableStateFlow<String?>(null)
    val backgroundWarning = _backgroundWarning.asStateFlow()
    private var loaded = false
    var selectedId: String? = null
    private val metadataFile = File(context.noBackupFilesDir, "terminal-sessions.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val logs = File(context.noBackupFilesDir, "terminal-logs")

    suspend fun load() = mutex.withLock { loadLocked() }
    private suspend fun loadLocked() {
        if (loaded) return
        _entries.value = withContext(runtime.io) {
            runCatching {
                val decoded = when (val native = NativeRuntimeWire.readTerminalSessions(metadataFile)) {
                    is NativeRuntimeWire.ReadResult.Loaded -> native.value
                    NativeRuntimeWire.ReadResult.Missing -> return@runCatching emptyList()
                    NativeRuntimeWire.ReadResult.Fallback -> {
                        if (!metadataFile.isFile) return@runCatching emptyList()
                        json.decodeFromString<List<TerminalInfo>>(metadataFile.readBytes().toString(Charsets.UTF_8))
                    }
                }
                decoded.takeLast(16).map { info ->
                    TerminalEntry(if (info.phase in listOf("starting", "running", "stopping"))
                        info.copy(phase = "interrupted", pid = null, note = "应用进程已结束，请新建会话") else info.copy(pid = null))
                }
            }.getOrDefault(emptyList())
        }
        loaded = true
    }

    private fun checkCapacityLocked() {
        check(pendingSsh + _entries.value.count { it.info.phase == "running" } < 4) {
            "最多同时运行 4 个终端会话，请先停止一个"
        }
    }

    suspend fun open(kind: String = "android", caller: TerminalCaller? = null): TerminalEntry = mutex.withLock {
      withContext(NonCancellable) {
        loadLocked()
        checkCapacityLocked()
        val plan = if (kind == "android") {
            val base = runtime.androidPlan(context)
            val cwd = kotlin.coroutines.coroutineContext[com.suixing.agent.tools.ToolWorkspace]?.directory?.absolutePath
            if (cwd == null || cwd == base.cwd) base else base.copy(cwd = cwd, environment = base.environment + ("HOME" to cwd))
        } else {
            linux.load()
            linux.launch(kind)
        }
        val native = withContext(runtime.io) { runtime.openProcess(plan) }
        val retained = _entries.value
        val previousSelectedId = selectedId
        var ownedSession: TerminalSession? = null
        var publishedId: String? = null
        try {
            val id = UUID.randomUUID().toString()
            val info = TerminalInfo(id, plan.label, kind, plan.label, plan.cwd, native[1].toInt(),
                ownerChatId = caller?.chatId, note = plan.note)
            val session = withContext(runtime.main) {
                runtime.createSession(id, native[0].toInt(), native[1].toInt(), plan, TerminalPolicy(caller?.chatId),
                    scope, TerminalLog(logs, id)) { code, failure ->
                    scope.launch {
                        mutex.withLock {
                            _entries.value = _entries.value.map { entry ->
                                if (entry.info.id == id) entry.copy(info = entry.info.copy(phase = "exited",
                                    pid = null, exitCode = code, note = failure ?: entry.info.note)) else entry
                            }
                            saveLocked()
                        }
                    }
                }
            }
            ownedSession = session
            val entry = TerminalEntry(info, session)
            publishedId = id
            _entries.value = (retained.filter { it.info.phase == "running" } +
                retained.filter { it.info.phase != "running" }.takeLast(11) + entry).distinctBy { it.info.id }
            selectedId = id
            withContext(runtime.main) { session.start() }
            _backgroundWarning.value = runtime.ensureForeground(context)
            saveLocked()
            val activeIds = _entries.value.mapTo(HashSet()) { it.info.id }
            retained.forEach { if (it.info.id !in activeIds) closeSessionResources(it.session) }
            entry
        } catch (failure: Throwable) {
            if (publishedId != null) {
                _entries.value = retained
                // A different selection made while startup suspended still belongs to the user.
                if (selectedId == publishedId) selectedId = previousSelectedId
            }
            withContext(NonCancellable + runtime.io) {
                try {
                    val owner = ownedSession
                    if (owner == null) runtime.releaseUnclaimed(native) else {
                        try { owner.stop() } finally { closeSessionResources(owner) }
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
      }
    }

    /** Opens an experimental interactive SSH PTY session reusing the shared 4-session terminal shell. */
    suspend fun openSsh(hostId: String, caller: TerminalCaller? = null): TerminalEntry {
        val store = ssh ?: error("SSH 模块未初始化")
        val config = store.load()
        check(config.enabled) { "请先在「设置 → SSH 远程连接」开启实验性 SSH 功能" }
        val host = config.hosts.firstOrNull { it.id == hostId } ?: error("找不到指定的 SSH 主机")
        // Reserve capacity without holding the session list lock across network I/O.
        mutex.withLock {
            loadLocked()
            checkCapacityLocked()
            pendingSsh += 1
        }
        val request = currentCoroutineContext()
        val connection = runCatching {
            SshClient.openShell(host) { fp -> store.recordFingerprint(host.id, fp) }
        }
        return withContext(NonCancellable) { mutex.withLock {
            pendingSsh--
            val transport = SshShellTransport(connection.getOrThrow())
            val retained = _entries.value
            val previousSelectedId = selectedId
            var ownedSession: TerminalSession? = null
            var publishedId: String? = null
            try {
                request.ensureActive()
                val id = UUID.randomUUID().toString()
                val label = "SSH · ${host.displayName}"
                val plan = TerminalLaunch(
                    argv = listOf("ssh", host.endpointLabel),
                    cwd = host.endpointLabel,
                    environment = emptyMap(),
                    label = label,
                    note = "实验性 SSH · ${host.endpointLabel}",
                )
                val info = TerminalInfo(
                    id = id,
                    name = label,
                    kind = "ssh:${host.id}",
                    shell = label,
                    cwd = host.endpointLabel,
                    pid = null,
                    ownerChatId = caller?.chatId,
                    note = plan.note,
                )
                val session = withContext(runtime.main) {
                    TerminalSession(
                        id = id,
                        masterFd = -1,
                        pid = -1,
                        launch = plan,
                        policy = TerminalPolicy(caller?.chatId),
                        scope = scope,
                        log = TerminalLog(logs, id),
                        onEnded = { code, failure ->
                            scope.launch {
                                mutex.withLock {
                                    _entries.value = _entries.value.map { entry ->
                                        if (entry.info.id == id) {
                                            entry.copy(
                                                info = entry.info.copy(
                                                    phase = "exited",
                                                    pid = null,
                                                    exitCode = code,
                                                    note = failure ?: entry.info.note,
                                                ),
                                            )
                                        } else {
                                            entry
                                        }
                                    }
                                    saveLocked()
                                }
                            }
                        },
                        remoteTransport = transport,
                    )
                }
                ownedSession = session
                val entry = TerminalEntry(info, session)
                publishedId = id
                _entries.value = (retained.filter { it.info.phase == "running" } +
                    retained.filter { it.info.phase != "running" }.takeLast(11) + entry).distinctBy { it.info.id }
                selectedId = id
                withContext(runtime.main) { session.start() }
                _backgroundWarning.value = runtime.ensureForeground(context)
                saveLocked()
                val activeIds = _entries.value.mapTo(HashSet()) { it.info.id }
                retained.forEach { if (it.info.id !in activeIds) closeSessionResources(it.session) }
                entry
            } catch (failure: Throwable) {
                if (publishedId != null) {
                    _entries.value = retained
                    if (selectedId == publishedId) selectedId = previousSelectedId
                }
                withContext(NonCancellable + runtime.io) {
                    try {
                        val owner = ownedSession
                        if (owner == null) transport.close() else {
                            try { owner.stop() } finally { closeSessionResources(owner) }
                        }
                    } catch (cleanup: Throwable) {
                        if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
        } }
    }

    fun session(id: String): TerminalSession =
        _entries.value.firstOrNull { it.info.id == id }?.session ?: error("会话不存在或已断开，请重新创建")

    fun forCaller(caller: TerminalCaller): List<TerminalEntry> =
        _entries.value.filter { it.session?.policy?.allow(caller) == true }

    fun authorized(id: String, caller: TerminalCaller): TerminalSession =
        session(id).also { check(it.policy.allow(caller)) { "终端未授权当前任务，或已由用户接管" } }

    suspend fun stop(id: String) { session(id).stop() }
    suspend fun stopAll() {
        _entries.value.filter { it.info.phase == "running" }.mapNotNull { it.session }
            .map { session -> scope.async { session.stop() } }.awaitAll()
    }
    suspend fun remove(id: String) = mutex.withLock {
        check(_entries.value.none { it.info.id == id && it.info.phase == "running" }) {
            "请先停止该终端会话，再移除记录"
        }
        val removed = _entries.value.filter { it.info.id == id }
        _entries.value = _entries.value.filterNot { it.info.id == id }
        saveLocked()
        removed.forEach { entry -> closeSessionResources(entry.session) }
    }

    private fun closeSessionResources(session: TerminalSession?) {
        session ?: return
        try {
            session.releaseOutput()
        } finally {
            try { session.display.emulator.close() } catch (_: Throwable) {}
        }
    }

    suspend fun removeLinux(distro: LinuxDistro) = mutex.withLock {
        check(_entries.value.none { it.info.kind == distro.id && it.info.phase == "running" }) {
            "请先停止该环境的终端会话"
        }
        linux.remove(distro)
    }

    private suspend fun saveLocked() = withContext(runtime.io) {
        val infos = _entries.value.map { it.info }
        val bytes = NativeRuntimeWire.encodeTerminalSessions(infos)
            ?: json.encodeToString(infos).toByteArray()
        runCatching {
            AtomicFiles.writeBytes(metadataFile, bytes)
        }.onFailure { _backgroundWarning.value = "终端状态保存失败：" + it.message }
        Unit
    }
}

package com.suixing.agent.capability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import rikka.shizuku.Shizuku
import java.io.File
import java.io.Reader
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** seccomp 杀死进程时的退出码：128 + SIGSYS(31)。 */
internal const val SECCOMP_SIGSYS_EXIT = 159

/**
 * 自带 bash 被 seccomp 拦下、自动改用系统 sh 时写在输出最前面的一行。
 *
 * 不列举"哪些特性不可用"：Android 的系统 sh 是 mksh，`[[ ]]`、`set -A` 这些其实有，
 * 列清单只会让模型据此猜错。只陈述已经发生的事，让模型自己验证。
 */
internal const val SECCOMP_FALLBACK_NOTE =
    "[JAgent] 自带 bash 被系统的 seccomp 过滤器拦下（exit 159 / SIGSYS），这条命令已改用系统 sh 执行；" +
        "bash 专有语法在这条命令里可能不可用，需要时请改用 POSIX 写法。\n"

/** 这个退出码是不是「被 seccomp 杀掉」的信号。 */
internal fun looksLikeSeccompKill(exitCode: Int): Boolean = exitCode == SECCOMP_SIGSYS_EXIT

/** POSIX 单引号内遇到单引号时，先闭合，再转义并重新打开。 */
internal fun quotePosix(text: String): String {
    var quote = text.indexOf('\'')
    if (quote < 0) return "'$text'"
    return buildString(text.length + 2) {
        append('\'')
        var start = 0
        while (quote >= 0) {
            append(text, start, quote).append("'\\''")
            start = quote + 1
            quote = text.indexOf('\'', start)
        }
        append(text, start, text.length).append('\'')
    }
}

data class ShellResult(
    val ok: Boolean,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
) {
    fun render(limit: Int = 8000, prefix: String = "", suffix: String = ""): String {
        val outBounds = trimmedRange(stdout)
        val errBounds = trimmedRange(stderr)
        val outLen = outBounds.second - outBounds.first
        val errLen = errBounds.second - errBounds.first
        if (outLen == 0 && errLen == 0) {
            return prefix + (if (ok) "(无输出)" else "命令失败，退出码 $exitCode") + suffix
        }
        if (errLen == 0 && outLen <= limit && prefix.isEmpty() && suffix.isEmpty()) {
            return stdout.substring(outBounds.first, outBounds.second)
        }
        val errPrefix = when {
            errLen == 0 -> ""
            outLen == 0 -> "[stderr] "
            else -> "\n[stderr] "
        }
        val totalLen = outLen + errPrefix.length + errLen
        val cap = minOf(totalLen, limit)
        val builder = StringBuilder(prefix.length + cap + suffix.length + if (totalLen > limit) 48 else 0)
        builder.append(prefix)
        var remaining = cap
        if (outLen > 0 && remaining > 0) {
            val takeOut = minOf(outLen, remaining)
            builder.append(stdout, outBounds.first, outBounds.first + takeOut)
            remaining -= takeOut
        }
        if (errLen > 0 && remaining > 0) {
            val takePrefix = minOf(errPrefix.length, remaining)
            builder.append(errPrefix, 0, takePrefix)
            remaining -= takePrefix
            if (remaining > 0) {
                val takeErr = minOf(errLen, remaining)
                builder.append(stderr, errBounds.first, errBounds.first + takeErr)
            }
        }
        // The length goes in the marker so a cut answer cannot be read as a short one. It is
        // deliberately "本条输出" and not "完整输出": the number here is what the collector kept
        // (at most MAX_OUTPUT_CHARS), not the length of the command's raw output, so calling it
        // the complete output would be a lie. Past 32K the true total is stated by the cap's own
        // tail marker instead — do not "fix" this wording back to 完整输出.
        if (totalLen > limit) {
            builder.append("\n…（输出过长已截断：仅显示前 ")
                .append(limit)
                .append(" 字，本条输出共 ")
                .append(totalLen)
                .append(" 字符）")
        }
        return builder.append(suffix).toString()
    }
}

private fun trimmedRange(text: String): Pair<Int, Int> {
    var start = 0
    var end = text.length
    while (start < end && text[start].isWhitespace()) start++
    while (end > start && text[end - 1].isWhitespace()) end--
    return start to end
}

/**
 * Three ways to reach a shell, in ascending order of privilege:
 *  - [local]   the app's own uid, no extra capability
 *  - [shizuku] the shell uid (2000) through the Shizuku service
 *  - [root]    uid 0 through `su`
 */
object Shell {
    private const val DEFAULT_TIMEOUT_MS = 45_000L
    private const val ROOT_PROBE_TIMEOUT_MS = 8_000L

    /**
     * 随 APK 分发的 Bash、动态依赖和 BusyBox 所在目录（由 `Core.init` 写入）。
     *
     * 为什么放 nativeLibraryDir 而不是 filesDir：Android 10 起 targetSdk≥29 的 app **不能执行**
     * 自己数据目录里的文件（W^X），而 nativeLibraryDir 里的 `lib*.so` 是可执行的。所以两个二进制
     * 以 `jniLibs/arm64-v8a/libbash.so`、`libbusybox.so` 的形式随包分发，并由
     * `packaging.jniLibs.useLegacyPackaging = true` 保证它们被**解压到磁盘**（AGP 默认把 .so
     * 直接 mmap 在 APK 里，那样 execve 拿不到路径，只能给链接器加载）。
     */
    @Volatile
    private var binDir: String = ""

    @Volatile
    private var cachedBashPath: String? = null

    @Volatile
    private var cachedBusyboxPath: String? = null

    @Volatile
    private var cachedLocalEnv: Map<String, String> = emptyMap()

    @Volatile
    private var cachedBashPrefix: String? = null

    @Volatile
    private var cachedBashInteractiveCmd: String? = null

    @Volatile
    private var binariesCachedForDir: String? = null

    private val streamReadBuffer = ThreadLocal.withInitial { CharArray(8192) }

    private val localBashSlot = PersistentBashSlot(
        name = "local+bash",
        spawn = {
            val bash = bundledBash() ?: return@PersistentBashSlot null
            ProcessBuilder(bash, "--noprofile", "--norc", "-s")
                .apply { environment().putAll(cachedLocalEnv) }
                .start()
        },
        submitDrain = ::submitStreamDrain,
    )

    private val shizukuBashSlot = PersistentBashSlot(
        name = "shizuku+bash",
        spawn = {
            val method = newProcess ?: return@PersistentBashSlot null
            val cmd = cachedBashInteractiveCmd ?: return@PersistentBashSlot null
            method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
        },
        submitDrain = ::submitStreamDrain,
    )

    private val rootBashSlot = PersistentBashSlot(
        name = "root+bash",
        spawn = {
            val cmd = cachedBashInteractiveCmd ?: return@PersistentBashSlot null
            ProcessBuilder("su", "-c", cmd).start()
        },
        submitDrain = ::submitStreamDrain,
    )

    fun closeWarmWorkers() {
        localBashSlot.close()
        shizukuBashSlot.close()
        rootBashSlot.close()
    }

    private val streamThreadCounter = AtomicInteger(1)
    private val streamExecutor = ThreadPoolExecutor(
        0,
        32,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "shell-io-${streamThreadCounter.getAndIncrement()}").apply { isDaemon = true }
        },
    )

    fun initBinaries(nativeLibraryDir: String) {
        closeWarmWorkers()
        binDir = nativeLibraryDir
        binariesCachedForDir = null
        refreshBinaryCache(nativeLibraryDir)
    }

    private fun refreshBinaryCache(dir: String) {
        if (dir.isEmpty()) {
            cachedBashPath = null
            cachedBusyboxPath = null
            cachedLocalEnv = emptyMap()
            cachedBashPrefix = null
            cachedBashInteractiveCmd = null
            binariesCachedForDir = dir
            return
        }
        val bash = File(dir, "libbash.so").takeIf { it.canExecute() }?.absolutePath
        val busybox = File(dir, "libbusybox.so").takeIf { it.canExecute() }?.absolutePath
        cachedBashPath = bash
        cachedBusyboxPath = busybox
        cachedLocalEnv = buildMap(3) {
            busybox?.let { put("BB", it) }
            put("PATH", "$dir:/system/bin:/system/xbin")
            put("TERM", "dumb")
        }
        cachedBashPrefix = bash?.let { bashPath ->
            buildString(160) {
                append("PATH=").append(quotePosix("$dir:/system/bin:/system/xbin")).append(' ')
                busybox?.let { append("BB=").append(quotePosix(it)).append(' ') }
                append("TERM=dumb ").append(quotePosix(bashPath)).append(" --noprofile --norc -c ")
            }
        }
        cachedBashInteractiveCmd = bash?.let { bashPath ->
            buildString(160) {
                append("export PATH=").append(quotePosix("$dir:/system/bin:/system/xbin")).append("; ")
                busybox?.let { append("export BB=").append(quotePosix(it)).append("; ") }
                append("export TERM=dumb; exec ").append(quotePosix(bashPath)).append(" --noprofile --norc -s")
            }
        }
        binariesCachedForDir = dir
    }

    private fun ensureBinaryCache() {
        val dir = binDir
        if (binariesCachedForDir != dir) refreshBinaryCache(dir)
    }

    /** 自带的 bash 路径；没打包或不可执行时返回 null（调用方退回系统 sh）。 */
    fun bundledBash(): String? {
        ensureBinaryCache()
        return cachedBashPath
    }

    /** 自带的 busybox 路径。它按 `argv[0]` 分派 applet，所以要用 `"$BB" <applet>` 调。 */
    fun bundledBusybox(): String? {
        ensureBinaryCache()
        return cachedBusyboxPath
    }

    /** How often a wait re-checks: short enough that a stop is noticed almost immediately. */
    private const val POLL_MS = 50L

    /**
     * How much of a command's output is kept. `yes`, a full `logcat` or a broad `dumpsys` all
     * produce megabytes, and a tool that can be killed by its own output is worse than one that
     * admits it truncated.
     */
    private const val MAX_OUTPUT_CHARS = 32 * 1024

    /**
     * Shizuku 13.x 把 `Shizuku.newProcess` 收成了 private（公开 API 只剩 binder 与 user service），
     * 但它仍是唯一能直接以 shell 身份起进程的入口，所以按签名反射取用；签名不对就返回 null，
     * 调用方会给出明确报错而不是静默降级。
     */
    private val newProcess: Method? by lazy {
        runCatching {
            Shizuku::class.java
                .getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java,
                )
                .apply { isAccessible = true }
        }.getOrNull()
    }

    suspend fun local(
        command: String,
        shell: String = "auto",
        /**
         * 工作目录。**有它就省掉 `cd X &&` 前缀**：命令直接交给 shell，
         * 目录由 ProcessBuilder 设定 —— 插件调用因此少一层命令拼接。
         */
        cwd: java.io.File? = null,
        autoNeedsBash: Boolean? = null,
    ): ShellResult {
        val bash = bundledBash()
        val wantBash = shell == "bash"
        if (bash == null) {
            return if (wantBash) {
                ShellResult(false, "", "这个构建没有随包 bash，无法按 shell=bash 执行", -1)
            } else {
                run(arrayOf("sh", "-c", command), cwd = cwd)
            }
        }
        if (shell == "sh" || (shell == "auto" && !needsBash(command, autoNeedsBash))) {
            return run(arrayOf("sh", "-c", command), cachedLocalEnv, cwd = cwd)
        }
        localBashSlot.tryExecute(command, cwd)?.let { return it }
        val env = cachedLocalEnv
        val result = run(arrayOf(bash, "--noprofile", "--norc", "-c", command), env, cwd = cwd)
        // 自带 bash 在本进程里可能被系统的 seccomp 过滤器杀掉（exit 159 = 128+SIGSYS）：app 派生的
        // 子进程**继承**那份过滤器，而 su 起的是另一棵进程树、不继承，所以只有 local 档会中招。
        //
        // **只对这一条命令回退，不做进程级永久降级**：被拦的往往是 bash 用到的某个新 syscall，
        // 哪些命令会踩到无法事先知道 —— 永久降级会让本来能跑的命令也无故失去 bash 能力。
        // 代价只是失败时多一个瞬间退出的子进程（毫秒级）。
        if (!looksLikeSeccompKill(result.exitCode)) return result
        if (wantBash) {
            return ShellResult(
                false,
                "",
                "自带 bash 被系统的 seccomp 过滤器拦下（exit 159 / SIGSYS），而调用方要求 shell=bash，" +
                    "所以没有改用 sh 重试。可用 run_shell 的自动模式执行兼容的系统 sh 命令。",
                result.exitCode,
            )
        }
        val retry = run(arrayOf("sh", "-c", command), cwd = cwd)
        return retry.copy(stdout = SECCOMP_FALLBACK_NOTE + retry.stdout)
    }

    suspend fun shizuku(command: String, shell: String = "sh"): ShellResult {
        val method = newProcess
            ?: return ShellResult(false, "", "当前 Shizuku 版本不提供 newProcess（需要 13.x）", -1)
        val line = if (shell == "bash") {
            val bash = bundledBash()
                ?: return ShellResult(false, "", "这个构建没有可执行的随包 Bash", -1)
            shizukuBashSlot.tryExecute(command)?.let { return it }
            bashCommand(bash, command)
        } else command
        return runCatching {
            val process = method.invoke(null, arrayOf("sh", "-c", line), null, null) as Process
            collect(process)
        }.getOrElse { error ->
            // A stop has to travel as a stop: without this, runCatching would turn the
            // cancellation into an ordinary "command failed" result and the run would carry on.
            if (error is CancellationException) throw error
            val cause = error.cause ?: error
            ShellResult(false, "", "Shizuku 不可用：${cause.message ?: cause.javaClass.simpleName}", -1)
        }
    }

    suspend fun root(
        command: String,
        shell: String = "auto",
        autoNeedsBash: Boolean? = null,
    ): ShellResult = runCatching {
        val bash = bundledBash()
        if (bash == null && shell == "bash") {
            return@runCatching ShellResult(false, "", "这个构建没有可执行的随包 Bash", -1)
        }
        if (bash != null && shell != "sh") {
            rootBashSlot.tryExecute(command)?.let { return@runCatching it }
        }
        val line = if (bash != null && (shell == "bash" || (shell == "auto" && needsBash(command, autoNeedsBash)))) {
            bashCommand(bash, command)
        } else {
            command
        }
        withContext(Dispatchers.IO) { collect(ProcessBuilder("su", "-c", line).start()) }
    }.getOrElse { error ->
        if (error is CancellationException) throw error
        ShellResult(false, "", "无法获取 root：${error.message ?: error.javaClass.simpleName}", -1)
    }

    private fun needsBash(command: String, inspected: Boolean?): Boolean =
        inspected ?: com.suixing.agent.tools.shellNeedsBash(command)

    private fun bashCommand(bash: String, command: String): String {
        val prefix = cachedBashPrefix?.takeIf { bash == cachedBashPath }
        if (prefix != null) {
            return prefix + quotePosix(command)
        }
        return buildString(160 + command.length) {
            append("PATH=").append(quotePosix("$binDir:/system/bin:/system/xbin")).append(' ')
            bundledBusybox()?.let { append("BB=").append(quotePosix(it)).append(' ') }
            append("TERM=dumb ").append(quotePosix(bash)).append(" --noprofile --norc -c ").append(quotePosix(command))
        }
    }

    suspend fun rootAvailable(): Boolean = runCatching {
        val process = ProcessBuilder("su", "-c", "id").start()
        // Polled for the same reason as [collect]: `su` can sit on a prompt, and a stop during
        // the probe should not have to wait out the whole window.
        var finished = false
        val deadline = System.currentTimeMillis() + ROOT_PROBE_TIMEOUT_MS
        while (true) {
            if (process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                finished = true
                break
            }
            if (!currentCoroutineContext().isActive) {
                process.killAndReap()
                currentCoroutineContext().ensureActive()
            }
            if (System.currentTimeMillis() >= deadline) break
        }
        if (!finished) {
            process.killAndReap()
            false
        } else {
            try {
                val text = process.inputStream.bufferedReader().use { it.readText() }
                process.exitValue() == 0 && text.contains("uid=0")
            } finally {
                try { process.errorStream.close() } catch (_: Throwable) {}
                try { process.outputStream.close() } catch (_: Throwable) {}
            }
        }
    }.getOrElse { error ->
        if (error is CancellationException) throw error
        false
    }

    private suspend fun run(
        command: Array<String>,
        env: Map<String, String> = emptyMap(),
        /** 工作目录：直接交给 ProcessBuilder，省掉命令里的 `cd X &&` 前缀（少一层 shell）。 */
        cwd: java.io.File? = null,
    ): ShellResult =
        // **必须切到 IO**（issue #34 缺陷 2）：`collect()` 里是 `process.waitFor(POLL_MS)`
        // 的阻塞轮询，`ProcessBuilder.start()` 本身也是阻塞的。原来这里没有 `withContext`，
        // 整段就占着调用方的 dispatcher —— 调用方若是 `Dispatchers.Main`，插件工具一跑
        // 界面就卡，而且会一直卡到 `DEFAULT_TIMEOUT_MS`。
        //
        // 同文件里 `http()` 早就切了 IO，两个分支不该不一致。
        // 取消仍然有效：`collect()` 每轮 `waitFor` 之后都查 `currentCoroutineContext().isActive`。
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = ProcessBuilder(*command).apply { environment().putAll(env) }
                if (cwd != null && cwd.isDirectory) builder.directory(cwd)
                collect(builder.start())
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                ShellResult(false, "", error.message ?: error.javaClass.simpleName, -1)
            }
        }

    internal suspend fun collect(process: Process): ShellResult {
        // Commands arrive through -c; this API has no stdin writer. Send EOF now so
        // commands (or login profiles) reading stdin cannot wait until the timeout.
        try { process.outputStream.close() } catch (_: Throwable) {}
        val stdout = OutputCapture()
        val stderr = OutputCapture()
        val drainedLatch = CountDownLatch(2)
        submitStreamDrain {
            try {
                readInto(process.inputStream.reader(Charsets.UTF_8), stdout)
            } finally {
                drainedLatch.countDown()
            }
        }
        submitStreamDrain {
            try {
                readInto(process.errorStream.reader(Charsets.UTF_8), stderr)
            } finally {
                drainedLatch.countDown()
            }
        }
        try {
            val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
            var finished = false
            while (true) {
                if (process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
                if (!currentCoroutineContext().isActive) {
                    process.killAndReap()
                    currentCoroutineContext().ensureActive()
                }
                if (System.currentTimeMillis() >= deadline) break
            }
            if (!finished) process.killAndReap()
            // 读者线程没 drain 完 ⇒ stdout/stderr 可能只读了一半，这时不能报成功（issue #54 A-6）。
            val drained = drainedLatch.await(if (finished) 1500L else 500L, TimeUnit.MILLISECONDS)
            val exitCode = if (finished) process.exitValue() else -1
            return ShellResult(
                finished && drained && exitCode == 0,
                stdout.snapshot(),
                if (finished) stderr.snapshot() else "命令超时（${DEFAULT_TIMEOUT_MS / 1000}s）已终止",
                exitCode,
            )
        } finally {
            try { process.inputStream.close() } catch (_: Throwable) {}
            try { process.errorStream.close() } catch (_: Throwable) {}
            try { process.outputStream.close() } catch (_: Throwable) {}
        }
    }

    private fun submitStreamDrain(task: () -> Unit) {
        try {
            streamExecutor.execute(task)
        } catch (_: Throwable) {
            Thread(task, "shell-io-fallback").apply { isDaemon = true }.start()
        }
    }

    /** Reader threads and timeout snapshots share one lock, including the truncation counter. */
    internal class OutputCapture(private val limit: Int = MAX_OUTPUT_CHARS) {
        private val text = StringBuilder()
        private var total = 0L

        @Synchronized fun append(buffer: CharArray, count: Int): Boolean {
            total += count
            if (text.length < limit) {
                text.append(buffer, 0, minOf(count, limit - text.length))
            }
            return text.length >= limit
        }

        @Synchronized fun append(chunk: String): Boolean {
            total += chunk.length
            text.append(chunk, 0, minOf(chunk.length, limit - text.length))
            return text.length >= limit
        }

        @Synchronized fun addOverflowChars(count: Long) {
            if (count > 0L) total += count
        }

        @Synchronized fun snapshot(): String = if (total <= text.length) text.toString() else
            buildString(text.length + 48) {
                append(text).append("\n…（输出过长已截断：只保留前 ").append(limit)
                append(" 字符，完整输出共 ").append(total).append(" 字符）")
            }
    }

    /**
     * 杀掉并**回收**一个子进程（issue #9）。
     *
     * `destroy()` 只是发 SIGTERM：不 `waitFor()` 就拿不到退出码，三个管道也不会关闭 ——
     * 每次超时/取消泄漏 3 个 fd + 1 个进程句柄，长期跑自动化会耗光 fd。
     * 先等 2 秒，不走就 `destroyForcibly()`，最后无论如何把三条流关掉。
     */
    private fun Process.killAndReap() {
        try { destroy() } catch (_: Throwable) {}
        val reaped = runCatching { waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!reaped) try { destroyForcibly() } catch (_: Throwable) {}
        try { inputStream.close() } catch (_: Throwable) {}
        try { errorStream.close() } catch (_: Throwable) {}
        try { outputStream.close() } catch (_: Throwable) {}
    }

    /**
     * Drains [reader] into [target], keeping at most [MAX_OUTPUT_CHARS] characters, and returns
     * how many the command produced in total.
     *
     * The stream is still read to the end after the cap: abandoning it would leave the process
     * blocked on a full pipe, which would turn a chatty command into a hanging one.
     */
    private fun readInto(reader: Reader, target: OutputCapture) {
        try {
            reader.use { source ->
                val buffer = streamReadBuffer.get() ?: CharArray(8192)
                var capped = false
                var overflowCount = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    if (!capped) {
                        capped = target.append(buffer, read)
                    } else {
                        overflowCount += read
                    }
                }
                if (overflowCount > 0L) target.addOverflowChars(overflowCount)
            }
        } catch (_: Throwable) {}
    }
}

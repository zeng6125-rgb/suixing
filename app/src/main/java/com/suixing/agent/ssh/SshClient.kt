package com.suixing.agent.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val SSH_CONNECT_TIMEOUT_MS = 12_000
private const val SSH_MAX_OUTPUT_BYTES = 64 * 1024
private const val SSH_DEFAULT_EXEC_TIMEOUT_SEC = 30
private const val SSH_MAX_EXEC_TIMEOUT_SEC = 120

/** Live interactive SSH PTY shell backed by JSch ChannelShell. */
class SshShellConnection internal constructor(
    private val session: Session,
    private val channel: ChannelShell,
    val input: InputStream,
    val output: OutputStream,
    val fingerprint: String,
) : Closeable {
    private val closed = AtomicBoolean(false)

    val isOpen: Boolean
        get() = !closed.get() && session.isConnected && !channel.isClosed

    val exitStatus: Int
        get() = channel.exitStatus

    fun resize(columns: Int, rows: Int) {
        if (closed.get() || !channel.isConnected) return
        val cols = columns.coerceIn(20, 500)
        val r = rows.coerceIn(5, 200)
        try {
            channel.setPtySize(cols, r, cols * 8, r * 16)
        } catch (_: Throwable) {
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { output.close() } catch (_: Throwable) {}
        try { input.close() } catch (_: Throwable) {}
        try { channel.disconnect() } catch (_: Throwable) {}
        try { session.disconnect() } catch (_: Throwable) {}
    }
}

/**
 * Pure-JVM experimental SSH engine built on modern mwiede JSch.
 * Enforces TOFU (Trust On First Use) SHA-256 host-key pinning on every connection.
 */
object SshClient {
    fun sha256Fingerprint(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
        val encoded = Base64.getEncoder().withoutPadding().encodeToString(digest)
        return "SHA256:$encoded"
    }

    suspend fun testConnection(
        host: SshHostConfig,
        onTrustFingerprint: (suspend (String) -> Unit)? = null,
    ): SshTestResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        var session: Session? = null
        try {
            val opened = connectSession(host)
            session = opened.session
            if (host.knownHostFingerprint.isBlank() && opened.fingerprint.isNotBlank()) {
                onTrustFingerprint?.invoke(opened.fingerprint)
            }
            val banner = runCatching {
                runChannelExec(opened.session, "uname -srm 2>/dev/null || hostname", timeoutSec = 8).stdout.trim()
            }.getOrDefault("")
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            val trustNote = if (host.knownHostFingerprint.isBlank()) "（已首次记录主机指纹）" else "（主机指纹已校验）"
            val summary = buildString {
                append("连接成功 · ${elapsed}ms $trustNote")
                if (banner.isNotBlank()) append("\n远端：$banner")
            }
            SshTestResult(
                ok = true,
                message = summary,
                elapsedMs = elapsed,
                fingerprint = opened.fingerprint,
                remoteBanner = banner,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            SshTestResult(
                ok = false,
                message = describeSshError(t),
                elapsedMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
            )
        } finally {
            try { session?.disconnect() } catch (_: Throwable) {}
        }
    }

    suspend fun exec(
        host: SshHostConfig,
        command: String,
        timeoutSec: Int = SSH_DEFAULT_EXEC_TIMEOUT_SEC,
        onTrustFingerprint: (suspend (String) -> Unit)? = null,
    ): SshExecResult = withContext(Dispatchers.IO) {
        val boundedTimeout = timeoutSec.coerceIn(1, SSH_MAX_EXEC_TIMEOUT_SEC)
        val started = System.currentTimeMillis()
        var session: Session? = null
        try {
            val opened = connectSession(host)
            session = opened.session
            if (host.knownHostFingerprint.isBlank() && opened.fingerprint.isNotBlank()) {
                onTrustFingerprint?.invoke(opened.fingerprint)
            }
            val outcome = runChannelExec(opened.session, command, boundedTimeout)
            outcome.copy(
                elapsedMs = (System.currentTimeMillis() - started).coerceAtLeast(1L),
                fingerprint = opened.fingerprint,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            SshExecResult(
                ok = false,
                exitCode = -1,
                stdout = "",
                stderr = describeSshError(t),
                elapsedMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
            )
        } finally {
            try { session?.disconnect() } catch (_: Throwable) {}
        }
    }

    suspend fun openShell(
        host: SshHostConfig,
        columns: Int = 80,
        rows: Int = 24,
        onTrustFingerprint: (suspend (String) -> Unit)? = null,
    ): SshShellConnection = withContext(Dispatchers.IO) {
        val opened = connectSession(host)
        var channel: ChannelShell? = null
        try {
            if (host.knownHostFingerprint.isBlank() && opened.fingerprint.isNotBlank()) {
                onTrustFingerprint?.invoke(opened.fingerprint)
            }
            val shell = opened.session.openChannel("shell") as ChannelShell
            channel = shell
            val cols = columns.coerceIn(20, 500)
            val r = rows.coerceIn(5, 200)
            shell.setPty(true)
            shell.setPtyType("xterm-256color")
            shell.setPtySize(cols, r, cols * 8, r * 16)
            val input = shell.inputStream
            val output = shell.outputStream
            shell.connect(SSH_CONNECT_TIMEOUT_MS)
            SshShellConnection(
                session = opened.session,
                channel = shell,
                input = input,
                output = output,
                fingerprint = opened.fingerprint,
            )
        } catch (t: Throwable) {
            try { channel?.disconnect() } catch (_: Throwable) {}
            try { opened.session.disconnect() } catch (_: Throwable) {}
            if (t is CancellationException) throw t
            throw IllegalStateException(describeSshError(t), t)
        }
    }

    private data class ConnectedSession(
        val session: Session,
        val fingerprint: String,
    )

    private fun connectSession(host: SshHostConfig): ConnectedSession {
        SshStore.validateHost(host)
        val jsch = JSch()
        val tofu = TofuHostKeyRepository(host.knownHostFingerprint.trim())
        jsch.hostKeyRepository = tofu
        if (host.authType == SshAuthType.PRIVATE_KEY) {
            val keyText = host.privateKey.trim()
            require(keyText.isNotEmpty()) { "未配置 SSH 私钥" }
            val keyBytes = keyText.toByteArray(Charsets.UTF_8)
            val passBytes = host.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity("suixing-${host.id}", keyBytes, null, passBytes)
        }
        val session = jsch.getSession(host.username, host.host, host.port)
        if (host.authType == SshAuthType.PASSWORD) {
            require(host.password.isNotEmpty()) { "未配置 SSH 密码" }
            session.setPassword(host.password)
        }
        val config = Properties().apply {
            put("StrictHostKeyChecking", "yes")
            put(
                "PreferredAuthentications",
                if (host.authType == SshAuthType.PRIVATE_KEY) {
                    "publickey,keyboard-interactive,password"
                } else {
                    "password,keyboard-interactive,publickey"
                },
            )
            put("MaxAuthTries", "2")
        }
        session.setConfig(config)
        session.serverAliveInterval = 20_000
        session.serverAliveCountMax = 3
        session.timeout = SSH_CONNECT_TIMEOUT_MS
        session.connect(SSH_CONNECT_TIMEOUT_MS)
        val observed = tofu.observedFingerprint.ifBlank {
            val rawKey = session.hostKey?.key
            if (rawKey.isNullOrBlank()) "" else {
                runCatching { sha256Fingerprint(Base64.getDecoder().decode(rawKey)) }.getOrDefault("")
            }
        }
        return ConnectedSession(session, observed)
    }

    private suspend fun runChannelExec(
        session: Session,
        command: String,
        timeoutSec: Int,
    ): SshExecResult = coroutineScope {
        val channel = session.openChannel("exec") as ChannelExec
        try {
            channel.setCommand(command)
            channel.inputStream = null
            val stdoutStream = channel.inputStream
            val stderrStream = channel.errStream
            channel.connect(SSH_CONNECT_TIMEOUT_MS)
            val stdoutTask = async(Dispatchers.IO) { readBounded(stdoutStream, SSH_MAX_OUTPUT_BYTES) }
            val stderrTask = async(Dispatchers.IO) { readBounded(stderrStream, SSH_MAX_OUTPUT_BYTES) }
            val completed = withTimeoutOrNull(timeoutSec * 1000L) {
                val out = stdoutTask.await()
                val err = stderrTask.await()
                // Wait briefly for JSch to populate exit status after EOF without blocking the thread.
                var waited = 0
                while (!channel.isClosed && waited < 50) {
                    delay(20)
                    waited++
                }
                Triple(out, err, channel.exitStatus)
            }
            if (completed == null) {
                try { channel.disconnect() } catch (_: Throwable) {}
                stdoutTask.cancel()
                stderrTask.cancel()
                return@coroutineScope SshExecResult(
                    ok = false,
                    exitCode = -1,
                    stdout = "",
                    stderr = "远程命令执行超时（>${timeoutSec}s）",
                    elapsedMs = timeoutSec * 1000L,
                )
            }
            val (out, err, code) = completed
            SshExecResult(
                ok = code == 0,
                exitCode = code,
                stdout = out.text,
                stderr = err.text,
                elapsedMs = 0L,
                truncated = out.truncated || err.truncated,
            )
        } finally {
            try { channel.disconnect() } catch (_: Throwable) {}
        }
    }

    private data class BoundedText(val text: String, val truncated: Boolean)

    private fun readBounded(stream: InputStream, maxBytes: Int): BoundedText {
        val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
        val buf = ByteArray(4096)
        var truncated = false
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            val remaining = maxBytes - out.size()
            if (remaining > 0) {
                out.write(buf, 0, minOf(n, remaining))
            }
            if (n > remaining) {
                truncated = true
            }
        }
        return BoundedText(out.toString(Charsets.UTF_8.name()), truncated)
    }

    internal fun describeSshError(error: Throwable): String {
        val raw = error.message.orEmpty()
        return when {
            raw.contains("HostKey has been changed", ignoreCase = true) ->
                "主机指纹与上次记录不一致，已拒绝连接。若确认服务器已重装或换钥，请在 SSH 设置中重置该主机指纹。"
            raw.contains("Auth fail", ignoreCase = true) || raw.contains("Auth cancel", ignoreCase = true) ->
                "SSH 认证失败，请检查用户名、密码或私钥及口令。"
            raw.contains("UnknownHostException", ignoreCase = true) ->
                "无法解析主机地址，请检查网络与主机名。"
            raw.contains("ConnectException", ignoreCase = true) || raw.contains("Connection refused", ignoreCase = true) ->
                "连接被拒绝，请确认远端 SSH 服务与端口已开放。"
            raw.contains("timeout", ignoreCase = true) || raw.contains("timed out", ignoreCase = true) ->
                "SSH 连接超时，请检查网络连通性或端口。"
            raw.isNotBlank() -> raw
            else -> error.javaClass.simpleName
        }
    }
}

private class TofuHostKeyRepository(
    private val expectedFingerprint: String,
) : HostKeyRepository {
    @Volatile
    var observedFingerprint: String = ""
        private set

    override fun check(host: String?, key: ByteArray?): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        val actual = SshClient.sha256Fingerprint(key)
        observedFingerprint = actual
        if (expectedFingerprint.isBlank()) {
            return HostKeyRepository.OK
        }
        return if (expectedFingerprint == actual) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "suixing-tofu"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

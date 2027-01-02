package com.suixing.agent.ssh

import android.system.Os
import com.suixing.agent.core.AtomicFiles
import com.suixing.agent.data.SecretBox
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val SSH_MODE_PRIVATE_RW = 384 // 0600

private val SshJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
}

/**
 * Persistent store for experimental SSH settings and host profiles.
 * Secrets (password, private key, passphrase) are encrypted via [SecretBox] before writing
 * to `noBackupFilesDir/ssh-config.json` with mode 0600; plaintext secrets never touch disk.
 */
class SshStore(private val file: File) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(SshConfig())
    val state: StateFlow<SshConfig> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    fun peek(): SshConfig = _state.value

    suspend fun load(): SshConfig = mutex.withLock {
        if (loaded) return@withLock _state.value
        val restored = withContext(Dispatchers.IO) { readFromDisk() }
        _state.value = restored
        loaded = true
        restored
    }

    suspend fun setEnabled(enabled: Boolean): SshConfig = update { it.copy(enabled = enabled) }

    suspend fun setAgentToolsEnabled(enabled: Boolean): SshConfig =
        update { it.copy(agentToolsEnabled = enabled) }

    suspend fun setAlwaysAskApproval(alwaysAsk: Boolean): SshConfig =
        update { it.copy(alwaysAskApproval = alwaysAsk) }

    suspend fun upsertHost(draft: SshHostConfig, enableSsh: Boolean = false): SshHostConfig {
        val cleaned = validateHost(draft)
        var saved = cleaned
        update { current ->
            val existing = current.hosts.firstOrNull { it.id == cleaned.id }
            val endpointChanged = existing != null &&
                (existing.host != cleaned.host || existing.port != cleaned.port)
            saved = cleaned.copy(
                id = cleaned.id.ifBlank { UUID.randomUUID().toString().take(12) },
                knownHostFingerprint = if (endpointChanged) "" else cleaned.knownHostFingerprint,
                updatedAt = System.currentTimeMillis(),
            )
            val nextHosts = if (existing == null) {
                current.hosts + saved
            } else {
                current.hosts.map { if (it.id == saved.id) saved else it }
            }
            current.copy(enabled = current.enabled || enableSsh, hosts = nextHosts)
        }
        return saved
    }

    suspend fun removeHost(id: String): SshConfig =
        update { current -> current.copy(hosts = current.hosts.filterNot { it.id == id }) }

    suspend fun recordFingerprint(id: String, fingerprint: String) {
        if (id.isBlank() || fingerprint.isBlank()) return
        update { current ->
            val changed = current.hosts.any { it.id == id && it.knownHostFingerprint != fingerprint }
            if (!changed) return@update current
            current.copy(
                hosts = current.hosts.map {
                    if (it.id == id) it.copy(knownHostFingerprint = fingerprint) else it
                },
            )
        }
    }

    suspend fun clearFingerprint(id: String) {
        if (id.isBlank()) return
        update { current ->
            current.copy(
                hosts = current.hosts.map {
                    if (it.id == id) it.copy(knownHostFingerprint = "") else it
                },
            )
        }
    }

    suspend fun findHost(idOrName: String): SshHostConfig? {
        val query = idOrName.trim()
        if (query.isEmpty()) return null
        val hosts = load().hosts
        return hosts.firstOrNull { it.id.equals(query, ignoreCase = true) }
            ?: hosts.firstOrNull { it.name.equals(query, ignoreCase = true) }
            ?: hosts.firstOrNull { it.endpointLabel.equals(query, ignoreCase = true) }
    }

    suspend fun update(transform: (SshConfig) -> SshConfig): SshConfig = mutex.withLock {
        if (!loaded) {
            _state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
        val current = _state.value
        val next = transform(current)
        if (next == current) return@withLock current
        withContext(Dispatchers.IO) { writeToDisk(next) }
        _state.value = next
        next
    }

    private fun readFromDisk(): SshConfig {
        if (!file.isFile) return SshConfig()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        if (raw.isBlank()) return SshConfig()
        val decoded = runCatching { SshJson.decodeFromString(SshConfig.serializer(), raw) }.getOrNull()
            ?: return SshConfig()
        return decoded.copy(
            hosts = decoded.hosts.map { host ->
                host.copy(
                    password = SecretBox.decrypt(host.password),
                    privateKey = SecretBox.decrypt(host.privateKey),
                    passphrase = SecretBox.decrypt(host.passphrase),
                )
            },
        )
    }

    private fun writeToDisk(config: SshConfig) {
        file.parentFile?.mkdirs()
        val encrypted = config.copy(
            hosts = config.hosts.map { host ->
                host.copy(
                    password = if (host.password.isEmpty()) "" else SecretBox.requireEncrypted(host.password),
                    privateKey = if (host.privateKey.isEmpty()) "" else SecretBox.requireEncrypted(host.privateKey),
                    passphrase = if (host.passphrase.isEmpty()) "" else SecretBox.requireEncrypted(host.passphrase),
                )
            },
        )
        val bytes = SshJson.encodeToString(SshConfig.serializer(), encrypted).toByteArray(Charsets.UTF_8)
        AtomicFiles.writeBytes(file, bytes) { temp ->
            try {
                Os.chmod(temp.absolutePath, SSH_MODE_PRIVATE_RW)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        fun validateHost(draft: SshHostConfig): SshHostConfig {
            val host = draft.host.trim()
            val username = draft.username.trim()
            require(host.isNotEmpty()) { "主机地址不能为空" }
            require(!host.any { it.isWhitespace() }) { "主机地址不能包含空白字符" }
            require(draft.port in 1..65535) { "端口必须在 1-65535 之间" }
            require(username.isNotEmpty()) { "用户名不能为空" }
            require(!username.any { it.isWhitespace() }) { "用户名不能包含空白字符" }
            return draft.copy(
                name = draft.name.trim(),
                host = host,
                username = username,
                note = draft.note.trim(),
            )
        }
    }
}

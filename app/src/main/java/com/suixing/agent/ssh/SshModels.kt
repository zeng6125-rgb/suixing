package com.suixing.agent.ssh

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Serializable
enum class SshAuthType {
    PASSWORD,
    PRIVATE_KEY,
}

@Immutable
@Serializable
data class SshHostConfig(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val allowAgentTools: Boolean = true,
    val knownHostFingerprint: String = "",
    val note: String = "",
    val updatedAt: Long = 0L,
) {
    val endpointLabel: String
        get() = if (port == 22) "$username@$host" else "$username@$host:$port"

    val displayName: String
        get() = name.trim().ifBlank { endpointLabel }
}

@Immutable
@Serializable
data class SshConfig(
    val enabled: Boolean = false,
    val agentToolsEnabled: Boolean = false,
    val alwaysAskApproval: Boolean = true,
    val hosts: List<SshHostConfig> = emptyList(),
)

@Immutable
data class SshExecResult(
    val ok: Boolean,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val elapsedMs: Long,
    val fingerprint: String = "",
    val truncated: Boolean = false,
)

@Immutable
data class SshTestResult(
    val ok: Boolean,
    val message: String,
    val elapsedMs: Long = 0L,
    val fingerprint: String = "",
    val remoteBanner: String = "",
)

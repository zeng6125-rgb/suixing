package com.suixing.agent.tools

import com.suixing.agent.ssh.SshClient
import com.suixing.agent.ssh.SshStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val SSH_EXEC_TOOL_NAME = "ssh_exec"
internal const val SSH_LIST_HOSTS_TOOL_NAME = "ssh_list_hosts"

/**
 * Experimental SSH tools for the agent:
 * - `ssh_list_hosts`: inspect configured SSH host metadata (never returns credentials).
 * - `ssh_exec`: run a one-shot command on an authorized SSH host (subject to approval gate).
 */
class SshTools(
    private val storeProvider: () -> SshStore,
) : ToolGroup() {
    override val tier: String = TIER_NONE
    override val group: String = "SSH（实验性）"

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            name = SSH_LIST_HOSTS_TOOL_NAME,
            description = "[Experimental] List configured SSH hosts available to the agent (id, name, endpoint, note). Never exposes passwords or private keys.",
            parameters = Schema.objectOf(emptyList()),
        ),
        ToolSpec(
            name = SSH_EXEC_TOOL_NAME,
            description = "[Experimental] Execute a one-shot command on a configured SSH host over SSH. Requires experimental SSH & agent SSH tools enabled in Settings; always asks for confirmation by default.",
            parameters = Schema.objectOf(
                properties = listOf(
                    "host" to Schema.string("Host id, name, or user@host from ssh_list_hosts"),
                    "command" to Schema.string("Shell command to execute on the remote host"),
                    "timeout_sec" to Schema.integer("Command timeout in seconds (1-120, default 30)", default = 30, minimum = 1, maximum = 120),
                ),
                required = listOf("host", "command"),
            ),
        ),
    )

    override suspend fun execute(name: String, args: JsonObject): ToolResult = when (name) {
        SSH_LIST_HOSTS_TOOL_NAME -> listHosts()
        SSH_EXEC_TOOL_NAME -> execRemote(args)
        else -> ToolResult.failure("未知工具：$name")
    }

    private suspend fun listHosts(): ToolResult {
        val store = storeProvider()
        val config = store.load()
        if (!config.enabled) {
            return ToolResult.failure("实验性 SSH 功能未开启，请前往「设置 → SSH 远程连接」开启。")
        }
        if (!config.agentToolsEnabled) {
            return ToolResult.failure("尚未允许 AI 调用 SSH 工具，请前往「设置 → SSH 远程连接」开启「允许 AI 调用 SSH 工具」。")
        }
        val allowed = config.hosts.filter { it.allowAgentTools }
        if (allowed.isEmpty()) {
            return ToolResult.success("当前没有授权给 AI 的 SSH 主机（共配置 ${config.hosts.size} 台）。")
        }
        val payload = buildJsonArray {
            for (host in allowed) {
                add(
                    buildJsonObject {
                        put("id", host.id)
                        put("name", host.displayName)
                        put("endpoint", host.endpointLabel)
                        put("auth", host.authType.name.lowercase())
                        put("fingerprint_pinned", host.knownHostFingerprint.isNotBlank())
                        if (host.note.isNotBlank()) put("note", host.note)
                    },
                )
            }
        }
        return ToolResult.success(payload.toString())
    }

    private suspend fun execRemote(args: JsonObject): ToolResult {
        val store = storeProvider()
        val config = store.load()
        if (!config.enabled) {
            return ToolResult.failure("实验性 SSH 功能未开启，请前往「设置 → SSH 远程连接」开启。")
        }
        if (!config.agentToolsEnabled) {
            return ToolResult.failure("尚未允许 AI 调用 SSH 工具，请前往「设置 → SSH 远程连接」开启「允许 AI 调用 SSH 工具」。")
        }
        val target = args.str("host")?.trim().orEmpty()
        val command = args.str("command")?.trim().orEmpty()
        if (target.isEmpty()) return ToolResult.failure("缺少参数 host")
        if (command.isEmpty()) return ToolResult.failure("缺少参数 command")
        val host = store.findHost(target)
            ?: return ToolResult.failure("找不到 SSH 主机：$target（先调用 ssh_list_hosts 查看可用主机）")
        if (!host.allowAgentTools) {
            return ToolResult.failure("主机「${host.displayName}」未授权给 AI 工具使用，请在 SSH 设置中打开该主机的 AI 授权。")
        }
        val timeout = args.int("timeout_sec", 30).coerceIn(1, 120)
        val result = SshClient.exec(
            host = host,
            command = command,
            timeoutSec = timeout,
            onTrustFingerprint = { fp -> store.recordFingerprint(host.id, fp) },
        )
        val body = buildString {
            append("[ssh:${host.displayName}] exit=${result.exitCode} (${result.elapsedMs}ms)")
            if (result.truncated) append(" [已截断至 64KB]")
            if (result.stdout.isNotEmpty()) {
                append('\n')
                append(result.stdout.trimEnd())
            }
            if (result.stderr.isNotEmpty()) {
                append("\n[stderr]\n")
                append(result.stderr.trimEnd())
            }
            if (result.stdout.isEmpty() && result.stderr.isEmpty()) {
                append("\n（无输出）")
            }
        }
        return ToolResult(result.ok, body)
    }
}

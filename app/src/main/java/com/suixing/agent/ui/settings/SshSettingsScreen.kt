package com.suixing.agent.ui.settings

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.ssh.SshAuthType
import com.suixing.agent.ssh.SshClient
import com.suixing.agent.ssh.SshHostConfig
import com.suixing.agent.ssh.SshStore
import com.suixing.agent.ssh.SshTestResult
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.DefaultListCacheWindow
import com.suixing.agent.ui.components.EmptyState
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.components.suixingIcon
import com.suixing.agent.ui.theme.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SSH_SETTINGS_ROUTE = "settings/ssh"

private val SshListModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val SshListSpacing = Arrangement.spacedBy(12.dp)
private val SshFillWidth = Modifier.fillMaxWidth()
private val SshActionGap = Arrangement.spacedBy(8.dp)
private val SshBadgeGap = Arrangement.spacedBy(6.dp)
private val SshActionButtonModifier = Modifier.height(34.dp)
private val SshActionButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
private val SshActionIconModifier = Modifier.size(15.dp)
private val SshActionSpinnerModifier = Modifier.size(14.dp)
private val SshEyeIconModifier = Modifier.size(18.dp)
private val SshAuthOptions = listOf("密码", "私钥")
private val SshDialogScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 420.dp)
    .preferredFrameRate(FrameRateCategory.High)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SshSettingsScreen(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val snackbar = remember { SnackbarHostState() }
    val config by Core.ssh.state.collectAsStateWithLifecycle()

    var editingHost by remember { mutableStateOf<SshHostConfig?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var deletingHost by remember { mutableStateOf<SshHostConfig?>(null) }
    var testingId by remember { mutableStateOf<String?>(null) }
    var connectingId by remember { mutableStateOf<String?>(null) }
    var testResults by remember { mutableStateOf<Map<String, SshTestResult>>(emptyMap()) }

    LaunchedEffect(Unit) {
        try {
            Core.ssh.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
    }

    val notify: (String) -> Unit = remember(scope, snackbar) {
        { message: String ->
            scope.launch { snackbar.showSnackbar(message) }
        }
    }
    val copyText: (String, String, String) -> Unit = remember(scope, clipboard, notify) {
        { label: String, value: String, toastText: String ->
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, value)))
                notify(toastText)
            }
        }
    }

    SettingsListScaffold(
        title = "SSH 远程连接",
        onBack = onBack,
        actions = {
            PageTopBarAction(
                icon = suixingIcon(R.drawable.ic_plus),
                contentDescription = "添加 SSH 主机",
                onClick = {
                    editingHost = null
                    editorOpen = true
                },
            )
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .navBarPaddingExcludingIme()
                    .padding(bottom = 12.dp),
            )
        },
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(SshListModifier),
            contentPadding = listPadding,
            verticalArrangement = SshListSpacing,
            cacheWindow = DefaultListCacheWindow,
        ) {
            item(key = "ssh-banner", contentType = "ssh-banner") {
                SuixingCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SoftIcon(suixingIcon(R.drawable.ic_terminal), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = SshBadgeGap,
                            ) {
                                Text("实验性 SSH", style = SettingsStyle.cardTitle)
                                StatusPill(text = "实验性", tone = Tone.WARN)
                            }
                            Spacer(SettingsStyle.SubtitleSpacerModifier)
                            Text(
                                text = "内置轻量 SSH 引擎，支持终端交互式会话与 AI 远程执行工具（ssh_exec）。密码与私钥经 Android Keystore AES/GCM 加密存储，首次连接自动记录 SHA-256 主机指纹（TOFU）。",
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    SuixingHorizontalDivider()
                    Spacer(Modifier.height(10.dp))
                    SshToggleRow(
                        title = "启用实验性 SSH",
                        subtitle = "允许在终端页建立 SSH 会话并按需开放远程能力",
                        checked = config.enabled,
                        onCheckedChange = { wanted ->
                            scope.launch {
                                runCatching { Core.ssh.setEnabled(wanted) }
                                    .onFailure { err ->
                                        if (err is CancellationException) throw err
                                        notify("保存失败：${err.message ?: err.javaClass.simpleName}")
                                    }
                            }
                        },
                    )
                    Spacer(Modifier.height(10.dp))
                    SshToggleRow(
                        title = "允许 AI 调用 SSH 工具",
                        subtitle = "向对话开放 ssh_list_hosts 与 ssh_exec（仅限已授权主机）",
                        checked = config.agentToolsEnabled,
                        enabled = config.enabled,
                        onCheckedChange = { wanted ->
                            scope.launch {
                                runCatching { Core.ssh.setAgentToolsEnabled(wanted) }
                                    .onFailure { err ->
                                        if (err is CancellationException) throw err
                                        notify("保存失败：${err.message ?: err.javaClass.simpleName}")
                                    }
                            }
                        },
                    )
                    Spacer(Modifier.height(10.dp))
                    SshToggleRow(
                        title = "AI 执行 SSH 命令每次弹窗确认",
                        subtitle = "默认开启：即使在「自动运行」审批档，ssh_exec 仍会先弹窗展示完整命令",
                        checked = config.alwaysAskApproval,
                        enabled = config.enabled && config.agentToolsEnabled,
                        onCheckedChange = { wanted ->
                            scope.launch {
                                runCatching { Core.ssh.setAlwaysAskApproval(wanted) }
                                    .onFailure { err ->
                                        if (err is CancellationException) throw err
                                        notify("保存失败：${err.message ?: err.javaClass.simpleName}")
                                    }
                            }
                        },
                    )
                }
            }

            if (config.hosts.isEmpty()) {
                item(key = "ssh-empty", contentType = "ssh-empty") {
                    EmptyState(
                        title = "还没有配置 SSH 主机",
                        subtitle = "点击右上角「+」添加你的服务器或开发机，支持密码和 Ed25519 / RSA / ECDSA 私钥认证。",
                    )
                }
            } else {
                items(config.hosts, key = { it.id }, contentType = { "ssh-host" }) { host ->
                    val testing = testingId == host.id
                    val connecting = connectingId == host.id
                    val testOutcome = testResults[host.id]
                    val onConnectHost = remember(host.id, scope, onOpen, notify) {
                        {
                            if (connectingId == null) {
                                connectingId = host.id
                                scope.launch {
                                    try {
                                        if (!Core.ssh.load().enabled) {
                                            Core.ssh.setEnabled(true)
                                        }
                                        Core.terminals.openSsh(host.id)
                                        onOpen("terminal")
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Throwable) {
                                        notify("连接失败：${err.message ?: err.javaClass.simpleName}")
                                    } finally {
                                        connectingId = null
                                    }
                                }
                            }
                            Unit
                        }
                    }
                    val onTestHost = remember(host, scope, notify) {
                        {
                            if (testingId == null) {
                                testingId = host.id
                                scope.launch {
                                    try {
                                        val outcome = SshClient.testConnection(
                                            host = host,
                                            onTrustFingerprint = { fp -> Core.ssh.recordFingerprint(host.id, fp) },
                                        )
                                        testResults = testResults + (host.id to outcome)
                                        if (!outcome.ok) notify(outcome.message)
                                    } finally {
                                        testingId = null
                                    }
                                }
                            }
                            Unit
                        }
                    }
                    val onEditHost = remember(host) {
                        {
                            editingHost = host
                            editorOpen = true
                        }
                    }
                    val onResetHostFingerprint = remember(host.id, host.displayName, scope, notify) {
                        {
                            scope.launch {
                                runCatching { Core.ssh.clearFingerprint(host.id) }
                                    .onSuccess { notify("已重置 ${host.displayName} 的主机指纹") }
                                    .onFailure { err ->
                                        if (err is CancellationException) throw err
                                        notify("重置失败：${err.message ?: err.javaClass.simpleName}")
                                    }
                            }
                            Unit
                        }
                    }
                    val onDeleteHost = remember(host) { { deletingHost = host } }
                    val onCopyEndpoint = remember(host.endpointLabel, copyText) {
                        { copyText("ssh_endpoint", host.endpointLabel, "已复制主机地址") }
                    }
                    val onCopyFingerprint = remember(host.knownHostFingerprint, copyText) {
                        {
                            if (host.knownHostFingerprint.isNotBlank()) {
                                copyText("ssh_fingerprint", host.knownHostFingerprint, "已复制主机 SHA-256 指纹")
                            }
                        }
                    }
                    SshHostCard(
                        host = host,
                        testing = testing,
                        connecting = connecting,
                        testResult = testOutcome,
                        onConnect = onConnectHost,
                        onTest = onTestHost,
                        onEdit = onEditHost,
                        onResetFingerprint = onResetHostFingerprint,
                        onDelete = onDeleteHost,
                        onCopyEndpoint = onCopyEndpoint,
                        onCopyFingerprint = onCopyFingerprint,
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }

    if (editorOpen) {
        SshHostEditorDialog(
            initial = editingHost,
            onDismiss = { editorOpen = false },
            onSave = { draft ->
                scope.launch {
                    runCatching {
                        val saved = Core.ssh.upsertHost(draft)
                        if (!Core.ssh.peek().enabled) {
                            Core.ssh.setEnabled(true)
                        }
                        saved
                    }.onSuccess { saved ->
                        editorOpen = false
                        notify("已保存 ${saved.displayName}")
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        notify("保存失败：${err.message ?: err.javaClass.simpleName}")
                    }
                }
            },
        )
    }

    deletingHost?.let { target ->
        SuixingDialog(
            onDismissRequest = { deletingHost = null },
            title = { Text("删除 SSH 主机？") },
            text = { Text("将移除「${target.displayName}」（${target.endpointLabel}）及其已保存凭据。") },
            confirmButton = { dialog ->
                SuixingTextButton(onClick = {
                    dialog.closeThen {
                        deletingHost = null
                        scope.launch {
                            runCatching { Core.ssh.removeHost(target.id) }
                                .onSuccess { notify("已删除 ${target.displayName}") }
                                .onFailure { err ->
                                    if (err is CancellationException) throw err
                                    notify("删除失败：${err.message ?: err.javaClass.simpleName}")
                                }
                        }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { dialog ->
                SuixingTextButton(onClick = { dialog.closeThen { deletingHost = null } }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SshToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = SshFillWidth,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = SettingsStyle.rowTitle)
            Spacer(SettingsStyle.SubtitleSpacerModifier)
            Text(
                text = subtitle,
                style = SettingsStyle.badge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        SettingsSwitch(
            checked = checked,
            onCheckedChange = { if (enabled) onCheckedChange(it) },
            enabled = enabled,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SshHostCard(
    host: SshHostConfig,
    testing: Boolean,
    connecting: Boolean,
    testResult: SshTestResult?,
    onConnect: () -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onResetFingerprint: () -> Unit,
    onDelete: () -> Unit,
    onCopyEndpoint: () -> Unit,
    onCopyFingerprint: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val baseBadgeStyle = SettingsStyle.badge
    val monoBadgeStyle = remember(baseBadgeStyle) { baseBadgeStyle.copy(fontFamily = FontFamily.Monospace) }
    val fingerprintPreview = remember(host.knownHostFingerprint) {
        val fp = host.knownHostFingerprint
        if (fp.length <= 28) fp else "${fp.take(18)}…${fp.takeLast(8)}"
    }
    SuixingCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = host.displayName,
                    style = SettingsStyle.sectionTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = host.endpointLabel,
                    style = monoBadgeStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(onClickLabel = "复制主机地址", onClick = onCopyEndpoint),
                )
            }
            StatusPill(
                text = if (host.authType == SshAuthType.PRIVATE_KEY) "私钥" else "密码",
                tone = Tone.OK,
            )
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = SshBadgeGap, verticalArrangement = SshBadgeGap) {
            StatusPill(
                text = if (host.knownHostFingerprint.isNotBlank()) "指纹已锁定" else "首次自动记录指纹",
                tone = if (host.knownHostFingerprint.isNotBlank()) Tone.OK else Tone.OFF,
            )
            StatusPill(
                text = if (host.allowAgentTools) "允许 AI 调用" else "仅交互终端",
                tone = if (host.allowAgentTools) Tone.WARN else Tone.OFF,
            )
        }
        if (fingerprintPreview.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "指纹：$fingerprintPreview（点击复制）",
                style = monoBadgeStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClickLabel = "复制主机指纹", onClick = onCopyFingerprint),
            )
        }
        if (host.note.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = host.note,
                style = baseBadgeStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        testResult?.let { outcome ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = outcome.message,
                style = baseBadgeStyle,
                color = if (outcome.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(10.dp))
        SuixingHorizontalDivider()
        Spacer(Modifier.height(8.dp))
        FlowRow(
            modifier = SshFillWidth,
            horizontalArrangement = SshActionGap,
            verticalArrangement = SshActionGap,
        ) {
            SuixingOutlinedButton(
                onClick = onConnect,
                enabled = !connecting && !testing,
                modifier = SshActionButtonModifier,
                contentPadding = SshActionButtonPadding,
            ) {
                if (connecting) {
                    CircularProgressIndicator(modifier = SshActionSpinnerModifier, strokeWidth = 1.8.dp)
                } else {
                    Icon(suixingIcon(R.drawable.ic_terminal), null, modifier = SshActionIconModifier)
                }
                Spacer(Modifier.width(5.dp))
                Text(if (connecting) "连接中…" else "连接终端", style = SettingsStyle.metadata)
            }
            SuixingOutlinedButton(
                onClick = onTest,
                enabled = !testing && !connecting,
                modifier = SshActionButtonModifier,
                contentPadding = SshActionButtonPadding,
            ) {
                if (testing) {
                    CircularProgressIndicator(modifier = SshActionSpinnerModifier, strokeWidth = 1.8.dp)
                    Spacer(Modifier.width(5.dp))
                }
                Text(if (testing) "测试中…" else "测试连接", style = SettingsStyle.metadata)
            }
            SuixingOutlinedButton(
                onClick = onEdit,
                modifier = SshActionButtonModifier,
                contentPadding = SshActionButtonPadding,
            ) { Text("编辑", style = SettingsStyle.metadata) }
            if (host.knownHostFingerprint.isNotBlank()) {
                SuixingOutlinedButton(
                    onClick = onResetFingerprint,
                    modifier = SshActionButtonModifier,
                    contentPadding = SshActionButtonPadding,
                ) { Text("重置指纹", style = SettingsStyle.metadata) }
            }
            SuixingTextButton(onClick = onDelete) {
                Text("删除", color = MaterialTheme.colorScheme.error, style = SettingsStyle.metadata)
            }
        }
    }
}

@Composable
private fun SshHostEditorDialog(
    initial: SshHostConfig?,
    onDismiss: () -> Unit,
    onSave: (SshHostConfig) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var host by remember(initial?.id) { mutableStateOf(initial?.host.orEmpty()) }
    var portText by remember(initial?.id) { mutableStateOf((initial?.port ?: 22).toString()) }
    var username by remember(initial?.id) { mutableStateOf(initial?.username.orEmpty()) }
    var authIndex by remember(initial?.id) {
        mutableIntStateOf(if (initial?.authType == SshAuthType.PRIVATE_KEY) 1 else 0)
    }
    var password by remember(initial?.id) { mutableStateOf("") }
    var showPassword by remember(initial?.id) { mutableStateOf(false) }
    var privateKey by remember(initial?.id) { mutableStateOf("") }
    var passphrase by remember(initial?.id) { mutableStateOf("") }
    var showPassphrase by remember(initial?.id) { mutableStateOf(false) }
    var allowAgent by remember(initial?.id) { mutableStateOf(initial?.allowAgentTools ?: true) }
    var note by remember(initial?.id) { mutableStateOf(initial?.note.orEmpty()) }
    var keyImportMsg by remember(initial?.id) { mutableStateOf<String?>(null) }
    var validationError by remember(initial?.id) { mutableStateOf<String?>(null) }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                        val text = reader.readText()
                        if (text.length > 64 * 1024) error("私钥文件过大（>64 KB）")
                        text
                    }
                }
            }
            loaded.onSuccess { text ->
                if (!text.isNullOrBlank()) {
                    privateKey = text.trim()
                    keyImportMsg = "已载入私钥（${privateKey.length} 字符）"
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                keyImportMsg = "读取失败：${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    val isEdit = initial != null
    val hasExistingPassword = !initial?.password.isNullOrEmpty()
    val hasExistingKey = !initial?.privateKey.isNullOrEmpty()
    val portNum = portText.trim().toIntOrNull()
    val authType = if (authIndex == 1) SshAuthType.PRIVATE_KEY else SshAuthType.PASSWORD
    val credentialReady = when (authType) {
        SshAuthType.PASSWORD -> password.isNotEmpty() || hasExistingPassword
        SshAuthType.PRIVATE_KEY -> privateKey.trim().isNotEmpty() || hasExistingKey
    }
    val canSave = host.trim().isNotEmpty() &&
        username.trim().isNotEmpty() &&
        portNum != null && portNum in 1..65535 &&
        credentialReady

    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) "编辑 SSH 主机" else "添加 SSH 主机") },
        text = {
            Column(
                modifier = SshDialogScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("别名（可选）") },
                    placeholder = { Text("例如 家里 NAS / 开发机") },
                    singleLine = true,
                    modifier = SshFillWidth,
                )
                Row(horizontalArrangement = SshActionGap) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("主机地址") },
                        placeholder = { Text("192.168.1.10") },
                        singleLine = true,
                        modifier = Modifier.weight(2.2f),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("用户名") },
                    placeholder = { Text("root / ubuntu") },
                    singleLine = true,
                    modifier = SshFillWidth,
                )
                SegmentedPill(
                    options = SshAuthOptions,
                    selectedIndex = authIndex,
                    onSelect = { authIndex = it },
                )
                if (authType == SshAuthType.PASSWORD) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; validationError = null },
                        label = { Text("密码") },
                        placeholder = {
                            Text(if (hasExistingPassword) "已保存密码，留空保持不变" else "输入 SSH 登录密码")
                        },
                        trailingIcon = if (password.isNotEmpty()) {
                            {
                                SuixingIconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        suixingIcon(if (showPassword) R.drawable.ic_eye_off else R.drawable.ic_eye),
                                        contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                                        modifier = SshEyeIconModifier,
                                    )
                                }
                            }
                        } else null,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = SshFillWidth,
                    )
                } else {
                    Row(
                        modifier = SshFillWidth,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (hasExistingKey && privateKey.isBlank()) "已保存私钥，留空保持不变" else "粘贴或导入私钥内容",
                            style = SettingsStyle.badge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        SuixingTextButton(onClick = { keyPicker.launch(arrayOf("*/*")) }) {
                            Text("选文件")
                        }
                    }
                    OutlinedTextField(
                        value = privateKey,
                        onValueChange = { privateKey = it; validationError = null },
                        label = { Text("私钥（PEM / OpenSSH）") },
                        placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = SshFillWidth,
                    )
                    keyImportMsg?.let { msg ->
                        Text(msg, style = SettingsStyle.badge, color = MaterialTheme.colorScheme.primary)
                    }
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it; validationError = null },
                        label = { Text("私钥口令（如未加密可留空）") },
                        placeholder = {
                            Text(if (!initial?.passphrase.isNullOrEmpty()) "已保存口令，留空保持不变" else "可选")
                        },
                        trailingIcon = if (passphrase.isNotEmpty()) {
                            {
                                SuixingIconButton(onClick = { showPassphrase = !showPassphrase }) {
                                    Icon(
                                        suixingIcon(if (showPassphrase) R.drawable.ic_eye_off else R.drawable.ic_eye),
                                        contentDescription = if (showPassphrase) "隐藏口令" else "显示口令",
                                        modifier = SshEyeIconModifier,
                                    )
                                }
                            }
                        } else null,
                        visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = SshFillWidth,
                    )
                }
                Row(
                    modifier = SshFillWidth,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "允许 AI 工具访问此主机",
                        style = SettingsStyle.description,
                        modifier = Modifier.weight(1f),
                    )
                    SettingsSwitch(checked = allowAgent, onCheckedChange = { allowAgent = it })
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it; validationError = null },
                    label = { Text("备注（可选，会提供给 AI 识别用途）") },
                    singleLine = true,
                    modifier = SshFillWidth,
                )
                validationError?.let { errText ->
                    Text(
                        text = errText,
                        style = SettingsStyle.badge,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = { dialog ->
            SuixingTextButton(
                enabled = canSave,
                onClick = {
                    val resolvedPassword = if (password.isNotEmpty()) password else initial?.password.orEmpty()
                    val resolvedKey = if (privateKey.trim().isNotEmpty()) privateKey.trim() else initial?.privateKey.orEmpty()
                    val resolvedPass = if (passphrase.isNotEmpty()) passphrase else initial?.passphrase.orEmpty()
                    val draft = SshHostConfig(
                        id = initial?.id.orEmpty(),
                        name = name,
                        host = host,
                        port = portNum ?: 22,
                        username = username,
                        authType = authType,
                        password = resolvedPassword,
                        privateKey = resolvedKey,
                        passphrase = resolvedPass,
                        allowAgentTools = allowAgent,
                        knownHostFingerprint = initial?.knownHostFingerprint.orEmpty(),
                        note = note,
                    )
                    val checked = runCatching { SshStore.validateHost(draft) }.getOrElse { err ->
                        validationError = err.message ?: "配置格式有误，请检查主机地址与用户名"
                        return@SuixingTextButton
                    }
                    validationError = null
                    dialog.closeThen { onSave(checked) }
                },
            ) { Text("保存") }
        },
        dismissButton = { dialog ->
            SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("取消") }
        },
    )
}

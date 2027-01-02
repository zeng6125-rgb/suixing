package com.suixing.agent.ui.terminal

import android.content.ClipData
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.core.Core
import com.suixing.agent.terminal.*
import com.suixing.agent.ui.components.ActionMenu
import com.suixing.agent.ui.components.ActionMenuItem
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.MenuRippleHost
import com.suixing.agent.ui.components.MenuRippleTextButton
import com.suixing.agent.ui.components.menuRippleClickable
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.PageTopBarTextAction
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import com.suixing.agent.ui.theme.LocalMiuixCornerScale
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.ui.theme.miuixScaledCorner
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun TerminalScreen(
    onBack: () -> Unit,
    chatId: String = "",
    onOpenSshSettings: (() -> Unit)? = null,
) {
    val manager = Core.terminals
    val entries by manager.entries.collectAsStateWithLifecycle()
    val warning by manager.backgroundWarning.collectAsStateWithLifecycle()
    val sshConfig by Core.ssh.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableStateOf(manager.selectedId) }
    var error by remember { mutableStateOf<String?>(null) }
    var environments by remember { mutableStateOf(false) }
    var newSession by remember { mutableStateOf(false) }
    var sessions by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf<TerminalEntry?>(null) }
    var preparing by remember { mutableStateOf(true) }
    val sshRequest = remember(scope) { SshRequest(scope) }
    val connectingSsh = sshRequest.target
    val current = entries.firstOrNull { it.info.id == selected } ?: entries.lastOrNull()
    fun select(entry: TerminalEntry) {
        selected = entry.info.id
        manager.selectedId = selected
        error = null
    }
    fun open(kind: String) {
        scope.launch {
            runCatching {
                if (kind == "android" && chatId.isNotEmpty()) {
                    kotlinx.coroutines.withContext(com.suixing.agent.tools.ToolWorkspace(Core.chats.workspace(chatId))) {
                        manager.open(kind)
                    }
                } else manager.open(kind)
            }.onSuccess {
                select(it)
            }.onFailure { error = it.message }
        }
    }
    fun openSshHost(hostId: String, label: String) {
        sshRequest.start(label) {
            error = null
            try {
                val entry = manager.openSsh(hostId)
                select(entry)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                error = t.message ?: "SSH 连接失败"
            }
        }
    }
    fun remove(entry: TerminalEntry) {
        val removingCurrent = current?.info?.id == entry.info.id
        scope.launch {
            runCatching { manager.remove(entry.info.id) }
                .onSuccess {
                    if (removingCurrent) {
                        selected = manager.entries.value.lastOrNull()?.info?.id
                        manager.selectedId = selected
                    }
                }
                .onFailure { error = it.message }
        }
    }
    LaunchedEffect(manager) {
        manager.load()
        Core.linux.load()
        Core.ssh.load()
        preparing = false
        selected = manager.selectedId ?: manager.entries.value.lastOrNull()?.info?.id
        if (manager.entries.value.isEmpty()) open("android")
    }
    BackHandler(onBack = onBack)
    if (newSession) SuixingDialog(
        onDismissRequest = { newSession = false }, title = { Text("新建终端会话") },
        text = {
            MenuRippleHost(horizontalOverflow = 24.dp) {
            Column {
                Text("最多同时运行 4 个会话，退出页面后继续保留。", style = MaterialTheme.typography.bodySmall)
                // Session choices are full-width rows; the host's wider feedback must not leave
                // only each label's intrinsic width tappable.
                MenuRippleTextButton(
                    onClick = { newSession = false; open("android") },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Android · 应用身份", modifier = Modifier.fillMaxWidth()) }
                for (distro in LINUX_DISTRIBUTIONS) MenuRippleTextButton(onClick = {
                    newSession = false
                    if (Core.linux.states.value[distro.id]?.available == true) open(distro.id) else environments = true
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(distro.title + " Linux", modifier = Modifier.fillMaxWidth())
                }
                if (sshConfig.enabled && sshConfig.hosts.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    Text(
                        text = "SSH 远程主机（实验性）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                    for (host in sshConfig.hosts) {
                        MenuRippleTextButton(
                            onClick = {
                                newSession = false
                                openSshHost(host.id, host.displayName)
                            },
                            enabled = connectingSsh == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "SSH · ${host.displayName}（${host.endpointLabel}）",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                if (onOpenSshSettings != null) {
                    MenuRippleTextButton(
                        onClick = {
                            newSession = false
                            onOpenSshSettings()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (sshConfig.enabled) "管理 SSH 主机（实验性）" else "配置 SSH 远程连接（实验性）",
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            }
        }, confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { newSession = false } }) { Text("取消") } },
    )
    if (sessions) TerminalSessionsDialog(
        entries = entries,
        selectedId = current?.info?.id,
        onSelect = { select(it); sessions = false },
        onStop = { sessions = false; closing = it },
        onRemove = { remove(it) },
        onNew = { sessions = false; newSession = true },
        onEnvironments = { sessions = false; environments = true },
        onDismiss = { sessions = false },
    )
    if (environments) LinuxEnvironmentsDialog(
        onDismiss = { environments = false },
        onOpen = { kind -> environments = false; open(kind) },
        onInstallTools = { distro ->
            environments = false
            scope.launch {
                runCatching {
                    val entry = manager.open(distro.id)
                    select(entry)
                    entry.session!!.write(distro.toolsCommand + "\r")
                }.onFailure { error = it.message }
            }
        },
    )
    closing?.let { entry ->
        SuixingDialog(onDismissRequest = { closing = null }, title = { Text("停止这个终端会话？") },
            text = { Text("将终止这个会话中的命令，其它会话继续运行。") },
            confirmButton = { dialog -> SuixingTextButton(onClick = {
                dialog.closeThen {
                    closing = null
                    scope.launch { runCatching { manager.stop(entry.info.id) }.onFailure { error = it.message } }
                }
            }) { Text("停止") } },
            dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { closing = null } }) { Text("取消") } })
    }
    PageBackdropScaffold(
        title = "终端",
        onBack = onBack,
        isContentScrolled = false,
        actions = { PageTopBarTextAction(label = "会话 · ${entries.size}", onClick = { sessions = true }) },
    ) { contentModifier, topPadding ->
        Column(contentModifier.padding(top = topPadding).navBarPaddingExcludingIme()) {
            error?.let {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            connectingSsh?.let { target ->
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                    Text(
                        text = "正在通过 SSH 连接 $target…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SuixingTextButton(onClick = sshRequest::cancel) { Text("取消连接") }
                }
            }
            warning?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            when {
                current == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopStart) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(if (preparing) "正在准备终端…" else "暂无终端会话")
                        if (!preparing) SuixingTextButton(onClick = { newSession = true }) { Text("新建会话") }
                    }
                }
                current.session != null -> key(current.info.id) {
                    val sshHostId = remember(current.info.kind) {
                        current.info.kind.takeIf { it.startsWith("ssh:") }?.removePrefix("ssh:")
                    }
                    val onStopCurrent = remember(current) { { closing = current } }
                    val onRemoveCurrent = remember(current) { { remove(current) } }
                    val onErrorCurrent = remember { { msg: String -> error = msg } }
                    val onReconnectCurrent = remember(sshHostId, current.info.name, connectingSsh) {
                        if (sshHostId != null && connectingSsh == null) {
                            { openSshHost(sshHostId, current.info.name.removePrefix("SSH · ")) }
                        } else {
                            null
                        }
                    }
                    TerminalContent(
                        entry = current,
                        title = "会话 ${entries.indexOf(current) + 1} · ${current.info.name}",
                        chatId = chatId,
                        onStop = onStopCurrent,
                        onRemove = onRemoveCurrent,
                        onReconnect = onReconnectCurrent,
                        onError = onErrorCurrent,
                        modifier = Modifier.weight(1f),
                    )
                }
                else -> Column(
                    modifier = Modifier.weight(1f).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(current.info.note ?: "会话已结束，请新建会话。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (current.info.kind.startsWith("ssh:")) {
                            val hostId = current.info.kind.removePrefix("ssh:")
                            SuixingTextButton(
                                enabled = connectingSsh == null,
                                onClick = { openSshHost(hostId, current.info.name.removePrefix("SSH · ")) },
                            ) { Text("重新连接") }
                        }
                        SuixingTextButton(onClick = { remove(current) }) { Text("移除记录") }
                    }
                }
            }
        }
    }
}

private val TerminalSessionListModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 400.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val TerminalSessionListSpacing = Arrangement.spacedBy(8.dp)
private val TerminalSessionRowPaddingModifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
private val TerminalSessionFadeInSpec = tween<Float>(durationMillis = 180)
private val TerminalSessionFadeOutSpec = tween<Float>(durationMillis = 120)
private val TerminalSessionPlacementSpec = spring(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val TerminalContentHeaderPaddingModifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
private val TerminalNoticePaddingModifier = Modifier.padding(horizontal = 12.dp)
private val TerminalViewportHostModifier = Modifier
    .padding(horizontal = 12.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val TerminalViewportFillModifier = Modifier.fillMaxSize()
private val TerminalViewportRelease: (TerminalView) -> Unit = {
    it.setTerminalCursorBlinkerState(false, true)
}

@Composable
private fun TerminalSessionsDialog(
    entries: List<TerminalEntry>, selectedId: String?, onSelect: (TerminalEntry) -> Unit,
    onStop: (TerminalEntry) -> Unit, onRemove: (TerminalEntry) -> Unit,
    onNew: () -> Unit, onEnvironments: () -> Unit, onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val miuixScheme = if (LocalUseMiuix.current) MiuixTheme.colorScheme else null
    val rowShape = if (miuixScheme != null) {
        val corner = miuixScaledCorner(10.dp, LocalMiuixCornerScale.current)
        remember(corner) { RoundedCornerShape(corner) }
    } else {
        MaterialTheme.shapes.small
    }
    val selectedBackground = miuixScheme?.primaryContainer ?: scheme.primaryContainer
    val idleBackground = miuixScheme?.surface ?: scheme.surface
    SuixingDialog(onDismissRequest = onDismiss, title = { Text("终端会话") },
        text = {
            MenuRippleHost(horizontalOverflow = 24.dp) {
            Column {
                if (entries.isEmpty()) Text("暂无会话", style = MaterialTheme.typography.bodyMedium)
                else LazyColumn(
                    modifier = TerminalSessionListModifier,
                    verticalArrangement = TerminalSessionListSpacing,
                    cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
                ) {
                    itemsIndexed(
                        entries,
                        key = { _, entry -> entry.info.id },
                        contentType = { _, _ -> "terminal-session" },
                    ) { index, entry ->
                        val selected = entry.info.id == selectedId
                        val running = entry.info.phase == "running"
                        val titleColor = if (selected && miuixScheme != null) {
                            miuixScheme.onPrimaryContainer
                        } else {
                            LocalContentColor.current
                        }
                        val onSelectEntry = remember(entry, onSelect) { { onSelect(entry) } }
                        val onStopEntry = remember(entry, onStop) { { onStop(entry) } }
                        val onRemoveEntry = remember(entry, onRemove) { { onRemove(entry) } }
                        val rowBackground = if (selected) selectedBackground else idleBackground
                        val rowBaseModifier = remember(rowBackground, rowShape, selected) {
                            Modifier
                                .fillMaxWidth()
                                .background(rowBackground, rowShape)
                                .semantics { this.selected = selected }
                                .clip(rowShape)
                        }
                        Row(
                            Modifier
                                .animateItem(
                                    fadeInSpec = TerminalSessionFadeInSpec,
                                    placementSpec = TerminalSessionPlacementSpec,
                                    fadeOutSpec = TerminalSessionFadeOutSpec,
                                )
                                .then(rowBaseModifier)
                                .menuRippleClickable(onClick = onSelectEntry)
                                .then(TerminalSessionRowPaddingModifier),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("会话 ${index + 1} · ${entry.info.name}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleSmall, color = titleColor)
                                Text((if (selected) "当前 · " else "") + when (entry.info.phase) {
                                    "running" -> "运行中"
                                    "interrupted" -> "已断开"
                                    else -> "已结束"
                                }, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                            }
                            if (running) MenuRippleTextButton(onClick = onStopEntry) { Text("停止") }
                            else MenuRippleTextButton(onClick = onRemoveEntry) { Text("移除") }
                        }
                    }
                }
            }
            }
        },
        confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("完成") } },
        dismissButton = { dialog ->
            Row {
                SuixingTextButton(onClick = { dialog.closeThen(onEnvironments) }) { Text("Linux 环境") }
                SuixingTextButton(onClick = { dialog.closeThen(onNew) }) { Text("新建") }
            }
        })
}

@Composable
private fun TerminalContent(
    entry: TerminalEntry,
    title: String,
    chatId: String,
    onStop: () -> Unit,
    onRemove: () -> Unit,
    onReconnect: (() -> Unit)?,
    onError: (String) -> Unit,
    modifier: Modifier,
) {
    val session = entry.session!!
    val status by session.status.collectAsStateWithLifecycle()
    val ended by session.ended.collectAsStateWithLifecycle()
    val historyLimited by session.historyLimited.collectAsStateWithLifecycle()
    val running = status == TerminalSession.SessionStatus.RUNNING
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val modifierKeyState = remember { mutableStateOf(TerminalModifier.NONE) }
    val viewRef = remember { arrayOfNulls<TerminalView>(1) }
    var paste by remember { mutableStateOf<String?>(null) }
    var logEnabled by remember { mutableStateOf(session.log.enabled) }
    var details by remember { mutableStateOf(false) }
    val latestRunning = rememberUpdatedState(running)
    val keyboard = remember(context, viewRef, latestRunning) {
        {
            if (latestRunning.value) viewRef[0]?.let { terminal ->
                // Run after a toolbar/menu click has returned focus to the native editor.
                terminal.post {
                    if (terminal.isAttachedToWindow && terminal.requestFocus()) {
                        context.getSystemService(InputMethodManager::class.java)
                            .showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
        }
    }
    val requestPaste = remember(scope, clipboard, context, session, latestRunning, keyboard) {
        {
            scope.launch {
                val clipData = clipboard.getClipEntry()?.clipData
                val text = if (clipData != null && clipData.itemCount > 0) {
                    clipData.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                } else {
                    ""
                }
                if (text.toByteArray().size > 16 * 1024) {
                    Toast.makeText(context, "每次粘贴最多 16 KiB", Toast.LENGTH_SHORT).show()
                } else if (text.any { it < ' ' && it != '\t' || it.code == 127 }) {
                    paste = text
                } else if (latestRunning.value) {
                    session.takeOver()
                    session.display.emulator.paste(text)
                    keyboard()
                }
            }
            Unit
        }
    }
    val currentPaste by rememberUpdatedState(requestPaste)
    DisposableEffect(session, scope, clipboard) {
        session.onCopy = { copied ->
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("terminal", copied)))
            }
        }
        session.onPaste = { currentPaste() }
        onDispose { session.onCopy = null; session.onPaste = null }
    }
    paste?.let { text ->
        SuixingDialog(onDismissRequest = { paste = null }, title = { Text("确认粘贴内容") },
            text = { Column {
                Text("内容包含换行或控制字符，粘贴后可能执行命令。", style = MaterialTheme.typography.bodySmall)
                CompactOutlinedTextField(
                    value = text,
                    onValueChange = { paste = it },
                    placeholder = { Text("确认或编辑要粘贴的命令") },
                    minLines = 2,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            } },
            confirmButton = { dialog -> SuixingTextButton(onClick = {
                dialog.closeThen {
                    if (latestRunning.value && text.toByteArray().size <= 16 * 1024) {
                        session.takeOver()
                        session.display.emulator.paste(text)
                    }
                    paste = null
                    keyboard()
                }
            }) { Text("确认粘贴") } },
            dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { paste = null } }) { Text("取消") } })
    }
    if (details) SuixingDialog(onDismissRequest = { details = false }, title = { Text("会话信息") },
        text = { SelectionContainer {
            val isSsh = entry.info.kind.startsWith("ssh:")
            val isAndroid = entry.info.kind == "android"
            Text(listOfNotNull(
                when {
                    isSsh -> "SSH · 远程终端（实验性）"
                    isAndroid -> "Android · 应用身份"
                    else -> "Linux · 模拟 root"
                },
                "Shell：${session.shell}",
                if (session.pid > 0) "PID：${session.pid}" else null,
                when {
                    isSsh -> "远端：${session.cwd}"
                    isAndroid -> session.cwd
                    else -> "/workspace → ${session.cwd}"
                },
                entry.info.note?.let { "启动说明：$it" },
            ).joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { details = false } }) { Text("完成") } })
    val onInterrupt = remember(session, scope, onError) {
        {
            session.takeOver()
            scope.launch {
                runCatching { session.interrupt() }.onFailure { onError(it.message ?: "中断失败") }
            }
            Unit
        }
    }
    val onCopyAll = remember(session, scope, clipboard, context) {
        {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("terminal", session.transcript())))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }
            Unit
        }
    }
    val onClearOutput = remember(session) { { session.clearOutput() } }
    val onToggleLog = remember(session, scope, onError) {
        {
            val enable = !logEnabled
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { session.log.setEnabled(enable) } }
                    .onSuccess { logEnabled = session.log.enabled }
                    .onFailure { onError(it.message ?: "无法切换日志") }
            }
            Unit
        }
    }
    val onClearLog = remember(session, scope, onError) {
        {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { session.log.clear() } }
                    .onSuccess { logEnabled = false }
                    .onFailure { onError(it.message ?: "无法清除日志") }
            }
            Unit
        }
    }
    val onShowDetails = remember { { details = true } }
    val consumeModifier = remember(modifierKeyState) { { modifierKeyState.value = TerminalModifier.NONE } }
    val onViewAttached = remember(viewRef) { { terminal: TerminalView -> viewRef[0] = terminal } }
    val onKeyPress: (TerminalKey) -> Unit = remember(session, scope, modifierKeyState) {
        { key: TerminalKey ->
            if (isModifier(key)) {
                val next = modifierFor(key)
                modifierKeyState.value = if (modifierKeyState.value == next) TerminalModifier.NONE else next
            } else {
                session.takeOver()
                val bytes = keyBytes(key, modifierKeyState.value)
                modifierKeyState.value = TerminalModifier.NONE
                scope.launch {
                    try {
                        session.writeBytes(bytes)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
    Column(modifier.fillMaxWidth()) {
        TerminalActionToolbar(
            title = title,
            session = session,
            chatId = chatId,
            running = running,
            logEnabled = logEnabled,
            onPaste = requestPaste,
            onInterrupt = onInterrupt,
            onCopyAll = onCopyAll,
            onClearOutput = onClearOutput,
            onToggleLog = onToggleLog,
            onClearLog = onClearLog,
            onShowDetails = onShowDetails,
            onStop = onStop,
            onRemove = onRemove,
        )
        if (!running || ended != null) {
            Row(
                modifier = TerminalContentHeaderPaddingModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ended ?: sessionStatusLabel(status),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (!running && onReconnect != null) {
                    SuixingTextButton(onClick = onReconnect) { Text("重连") }
                }
            }
        }
        if (historyLimited) Text("历史已达到保留上限，较早输出会被替换；开启日志可保存后续输出。",
            style = MaterialTheme.typography.labelSmall, modifier = TerminalNoticePaddingModifier)
        TerminalViewport(
            session = session,
            modifierKeyState = modifierKeyState,
            consume = consumeModifier,
            onView = onViewAttached,
            onTap = keyboard,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Hairline()
        TerminalKeyStripHost(
            enabled = running,
            modifierKeyState = modifierKeyState,
            onKey = onKeyPress,
            onKeyboard = keyboard,
        )
    }
}

@Composable
private fun TerminalActionToolbar(
    title: String,
    session: TerminalSession,
    chatId: String,
    running: Boolean,
    logEnabled: Boolean,
    onPaste: () -> Unit,
    onInterrupt: () -> Unit,
    onCopyAll: () -> Unit,
    onClearOutput: () -> Unit,
    onToggleLog: () -> Unit,
    onClearLog: () -> Unit,
    onShowDetails: () -> Unit,
    onStop: () -> Unit,
    onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val openMenu = remember { { menu = true } }
    val dismissMenu = remember { { menu = false } }
    val copyAllClick = remember(onCopyAll) { { menu = false; onCopyAll() } }
    val clearOutputClick = remember(onClearOutput) { { menu = false; onClearOutput() } }
    val toggleLogClick = remember(onToggleLog) { { menu = false; onToggleLog() } }
    val clearLogClick = remember(onClearLog) { { menu = false; onClearLog() } }
    val detailsClick = remember(onShowDetails) { { menu = false; onShowDetails() } }
    val endActionClick = remember(running, onStop, onRemove) {
        {
            menu = false
            if (running) onStop() else onRemove()
        }
    }
    Row(TerminalContentHeaderPaddingModifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SuixingTextButton(enabled = running, onClick = onPaste) { Text("粘贴") }
        SuixingTextButton(enabled = running, onClick = onInterrupt) { Text("中断") }
        Box {
            SuixingTextButton(onClick = openMenu) { Text("更多") }
            ActionMenu(expanded = menu, onDismissRequest = dismissMenu) {
                ActionMenuItem(text = { Text("复制全部输出") }, onClick = copyAllClick)
                ActionMenuItem(text = { Text("清屏") }, onClick = clearOutputClick)
                TerminalControlMenu(session, chatId, dismissMenu)
                ActionMenuItem(text = { Text(if (logEnabled) "关闭日志" else "开启日志") }, onClick = toggleLogClick)
                ActionMenuItem(text = { Text("清除日志") }, onClick = clearLogClick)
                ActionMenuItem(text = { Text("会话信息") }, onClick = detailsClick)
                ActionMenuItem(text = { Text(if (running) "停止会话" else "移除记录") }, onClick = endActionClick)
            }
        }
    }
}

@Composable
private fun TerminalKeyStripHost(
    enabled: Boolean,
    modifierKeyState: State<TerminalModifier>,
    onKey: (TerminalKey) -> Unit,
    onKeyboard: () -> Unit,
) {
    KeyStrip(
        enabled = enabled,
        activeModifier = modifierKeyState.value,
        onKey = onKey,
        onKeyboard = onKeyboard,
    )
}

@Composable
private fun TerminalControlMenu(session: TerminalSession, chatId: String, onDismiss: () -> Unit) {
    val runs by Core.engine.runsFlow.collectAsStateWithLifecycle()
    val revision by session.policy.revision.collectAsStateWithLifecycle()
    val caller = runs[chatId]?.terminalCaller
    val allowed = remember(revision, caller) { caller != null && session.policy.allow(caller) }
    ActionMenuItem(
        text = { Text(if (allowed) "接管终端 · 暂停 Agent 输入"
            else if (caller != null) "授权当前任务操作" else "用户控制 · 无运行中的任务") },
        enabled = allowed || caller != null && session.policy.canGrant(caller),
        onClick = {
            onDismiss()
            if (allowed) session.takeOver() else if (caller != null) session.policy.grantOrResume(caller)
        },
    )
}

@Composable
private fun TerminalViewport(
    session: TerminalSession, modifierKeyState: State<TerminalModifier>, consume: () -> Unit,
    onView: (TerminalView) -> Unit, onTap: () -> Unit, modifier: Modifier,
) {
    val revisionState = session.revision.collectAsStateWithLifecycle()
    val currentConsume by rememberUpdatedState(consume)
    val currentTap by rememberUpdatedState(onTap)
    val density = LocalDensity.current
    val font = MaterialTheme.typography.bodySmall.fontSize * (14f / 13f)
    val fontSize = with(density) { font.toPx().toInt() }
    val foreground = MaterialTheme.colorScheme.onSurface.toArgb()
    val background = MaterialTheme.colorScheme.background.toArgb()
    val cursor = MaterialTheme.colorScheme.primary.toArgb()
    // Native bookkeeping is not Compose state and belongs to this view/session binding.
    val appliedRevision = remember(session) { longArrayOf(Long.MIN_VALUE) }
    // Native TerminalView owns tap, scroll and selection; a Compose tap detector steals that stream.
    Box(modifier.then(TerminalViewportHostModifier)) {
        AndroidView(modifier = TerminalViewportFillModifier, factory = { context ->
            TerminalView(context, null).apply {
                appliedRevision[0] = Long.MIN_VALUE
                setTerminalViewClient(TerminalViewBridge(
                    { currentTap() }, { modifierKeyState.value == TerminalModifier.CTRL },
                    { modifierKeyState.value == TerminalModifier.ALT }, { currentConsume() }))
                // The upstream XML supplied these flags; this view is created programmatically.
                isFocusable = true
                isFocusableInTouchMode = true
                // Initializes the renderer with MONOSPACE; setTypeface requires an existing renderer.
                setTextSize(fontSize)
                tag = fontSize
                setTerminalCursorBlinkerRate(0)
                contentDescription = "交互式终端，向上滚动查看历史，轻触输入，长按选择文字"
                onView(this)
            }
        }, update = { terminal ->
            val fontChanged = terminal.tag != fontSize
            if (fontChanged) {
                terminal.tag = fontSize
                terminal.setTextSize(fontSize)
            }
            val colors = session.display.emulator.mColors.mCurrentColors
            val paletteChanged = colors[TextStyle.COLOR_INDEX_FOREGROUND] != foreground ||
                colors[TextStyle.COLOR_INDEX_BACKGROUND] != background ||
                colors[TextStyle.COLOR_INDEX_CURSOR] != cursor
            if (paletteChanged) {
                colors[TextStyle.COLOR_INDEX_FOREGROUND] = foreground
                colors[TextStyle.COLOR_INDEX_BACKGROUND] = background
                colors[TextStyle.COLOR_INDEX_CURSOR] = cursor
            }
            val sessionChanged = terminal.attachSession(session.display)
            // Reading State.value inside update refreshes only AndroidView, skipping TerminalViewport recomposition.
            val outputRevision = revisionState.value
            val outputChanged = appliedRevision[0] != outputRevision
            appliedRevision[0] = outputRevision
            if (sessionChanged || outputChanged) {
                // This also invalidates and adjusts history/selection for real terminal output.
                terminal.onScreenUpdated()
            } else if (fontChanged || paletteChanged) {
                // A toolbar or palette update must not rerun output-driven scroll bookkeeping.
                terminal.invalidate()
            }
        }, onRelease = TerminalViewportRelease)
    }
}

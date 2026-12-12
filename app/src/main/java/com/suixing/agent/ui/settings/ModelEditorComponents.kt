package com.suixing.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.theme.LocalUseMiuix
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.hasProviderDetails
import com.suixing.agent.ui.components.CompactOutlinedTextField
import com.suixing.agent.ui.components.MaskPasswordTransformation
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.actionIconButtonColors
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.SuixingTextButton
import com.suixing.agent.ui.components.SuixingDialog

@Composable
internal fun ProviderApiKeyField(
    value: String,
    onValueChange: (String) -> Unit,
    providerId: String? = null,
    optional: Boolean = false,
    supportingText: (@Composable () -> Unit)? = null,
) {
    var revealed by remember(providerId) { mutableStateOf(false) }
    val onToggleReveal = remember(providerId) { { revealed = !revealed } }
    CompactOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(if (optional) "API Key（可选）" else "API Key") },
        placeholder = { Text(if (optional) "可留空，如 sk-..." else "输入 API Key，如 sk-...") },
        supportingText = supportingText,
        singleLine = true,
        modifier = EditorFillWidthModifier,
        keyboardOptions = EditorPasswordKeyboardOptions,
        visualTransformation = if (revealed) VisualTransformation.None else MaskPasswordTransformation,
        trailingIcon = {
            SuixingIconButton(enabled = value.isNotEmpty(), onClick = onToggleReveal, colors = actionIconButtonColors()) {
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(if (revealed) R.drawable.ic_eye_off else R.drawable.ic_eye),
                    if (revealed) "隐藏 API Key" else "显示 API Key",
                    EditorEyeIconModifier,
                )
            }
        },
    )
}

/** Native actions share the settings control height and grow with scaled text. */
@Composable
internal fun ModelActionButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    primary: Boolean = false, enabled: Boolean = true, busy: Boolean = false, icon: Int? = null,
) {
    if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        com.suixing.agent.ui.components.MiuixActionButton(
            text = text,
            onClick = onClick,
            modifier = modifier,
            primary = primary,
            enabled = enabled,
            busy = busy,
            icon = icon,
        )
        return
    }
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick, enabled = enabled && !busy,
        modifier = modifier.heightIn(min = SettingsStyle.ControlHeight), shape = MaterialTheme.shapes.small,
        contentPadding = ModelActionButtonPadding,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) colors.primary else colors.surfaceContainerHigh,
            contentColor = if (primary) colors.onPrimary else colors.onSurface,
        ),
    ) {
        if (busy) {
            CircularProgressIndicator(EditorSpinnerModifier, strokeWidth = 2.dp, color = LocalContentColor.current)
            Spacer(EditorButtonIconGapModifier)
        } else if (icon != null) {
            Icon(com.suixing.agent.ui.components.suixingIcon(icon), null, EditorActionIconModifier)
            Spacer(EditorButtonIconGapModifier)
        }
        Text(text, style = SettingsStyle.controlLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Supplier creation stays local to this dialog until a complete name/address is confirmed. */
@Composable
internal fun AddProviderDialog(onDismiss: () -> Unit, onAdd: (ProviderConfig) -> Unit) {
    var choosing by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(com.suixing.agent.data.PROTOCOL_OPENAI) }
    var protocolMenuOpen by remember { mutableStateOf(false) }
    val templateOptions = remember { providerTemplates + listOf<ProviderTemplate?>(null) }
    val candidate = ProviderConfig(id = "draft", name = name.trim(), baseUrl = address.trim(), apiKey = key, protocol = protocol)
    SuixingDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (choosing) "添加供应商" else "连接配置") },
        text = {
            Column(EditorAddDialogScrollModifier.verticalScroll(rememberScrollState()),
                verticalArrangement = if (choosing) EditorChoosingSpacing else EditorFormSpacing) {
                if (choosing) {
                    Text("选择预设，或连接自己的网关", style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    templateOptions.forEach { template ->
                        val onPickTemplate = remember(template) {
                            {
                                name = template?.name.orEmpty()
                                address = template?.baseUrl.orEmpty()
                                key = ""
                                protocol = template?.protocol ?: com.suixing.agent.data.PROTOCOL_OPENAI
                                choosing = false
                            }
                        }
                        com.suixing.agent.ui.components.MenuRippleSurface(
                            onClick = onPickTemplate,
                            shape = MaterialTheme.shapes.small,
                            color = androidx.compose.ui.graphics.Color.Transparent,
                        ) {
                            Row(EditorTemplateRowModifier, verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = EditorTemplateRowSpacing) {
                                ProviderIdentity(template?.name.orEmpty(), template?.baseUrl.orEmpty())
                                Column(Modifier.weight(1f)) {
                                    Text(template?.name ?: "自定义供应商", style = SettingsStyle.body, fontWeight = FontWeight.Medium)
                                    Text(template?.let { providerEndpointLabel(it.baseUrl) } ?: "局域网服务或兼容网关", style = SettingsStyle.description,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_chevron_right), null, EditorActionIconModifier)
                            }
                        }
                    }
                } else {
                    CompactOutlinedTextField(name, { name = it }, label = { Text("供应商名称") },
                        placeholder = { Text("例如：OpenAI / 本地 Ollama") }, singleLine = true,
                        modifier = EditorFillWidthModifier)
                    CompactProtocolPicker(
                        protocol = protocol,
                        onPick = { protocol = it },
                        expanded = protocolMenuOpen,
                        onExpandedChange = { protocolMenuOpen = it },
                    )
                    CompactOutlinedTextField(address, { address = it }, label = { Text("接口地址") },
                        placeholder = { Text("https://api.example.com/v1") }, singleLine = true,
                        modifier = EditorFillWidthModifier, keyboardOptions = EditorUriKeyboardOptions)
                    ProviderApiKeyField(value = key, onValueChange = { key = it }, optional = true)
                    Text("添加后可获取并启用模型，最后在页面底部保存。", style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { dialog ->
            if (!choosing) ModelActionButton("添加", primary = true, enabled = candidate.hasProviderDetails(), onClick = {
                dialog.closeThen { onAdd(candidate.copy(id = java.util.UUID.randomUUID().toString())) }
            })
        },
        dismissButton = { dialog ->
            Row {
                if (!choosing) SuixingTextButton(onClick = { choosing = true }) { Text("上一步") }
                SuixingTextButton(onClick = { dialog.closeThen(onDismiss) }) { Text("取消") }
            }
        },
    )
}

/** Compact readable token display for model cards (`128K`, `1M`) without mutating stored values. */
internal fun formatModelTokenLimit(tokens: Int): String = when {
    tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
    tokens >= 1_048_576 && tokens % 1_048_576 == 0 -> "${tokens / 1_048_576}M"
    tokens >= 1_000_000 -> "${formatFixed1(tokens / 1_000_000.0)}M"
    tokens >= 1_000 && tokens % 1_000 == 0 -> "${tokens / 1_000}K"
    tokens >= 1_024 && tokens % 1_024 == 0 -> "${tokens / 1_024}K"
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> tokens.toString()
}

/** Enabled entries are already selected; keep their identity and limits in one quiet row. */
@Composable
internal fun EnabledModelCard(
    id: String, alias: String, contextWindow: Int, maxTokens: Int, testModel: Boolean,
    onTest: () -> Unit, onEdit: (String, Int, Int) -> Unit, onRemove: () -> Unit,
) {
    var editing by remember(id) { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    val testBorder = remember(testModel, primary) {
        if (testModel) BorderStroke(1.dp, primary.copy(alpha = 0.45f)) else null
    }
    val badgeBg = remember(primary) { primary.copy(alpha = 0.12f) }
    // 点击区就是整张可见卡片：原来 clickable 挂在内层文字列上，左侧与右侧都留出了
    // 卡片内边距的空档；右侧编辑按钮仍是子节点，不会被整卡点击抢走。
    val cardContent: @Composable () -> Unit = {
        Row(
            EnabledModelRowPaddingModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = EnabledModelSubtitleSpacing,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = EnabledModelTitleSpacing,
                ) {
                    if (testModel) {
                        Icon(
                            com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_circle_check),
                            null,
                            EnabledModelTestIconModifier,
                            tint = primary,
                        )
                    }
                    Text(
                        alias.ifBlank { id },
                        style = SettingsStyle.body,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (testModel) {
                        Text(
                            text = "测试模型",
                            style = SettingsStyle.badge,
                            color = primary,
                            maxLines = 1,
                            modifier = EnabledModelBadgeClipModifier
                                .background(badgeBg)
                                .then(EnabledModelBadgePadModifier),
                        )
                    }
                }
                if (alias.isNotBlank() && alias != id) {
                    Text(
                        id,
                        style = SettingsStyle.description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val limitsText = remember(contextWindow, maxTokens) {
                    "上下文 ${if (contextWindow > 0) formatModelTokenLimit(contextWindow) else "不限"} · " +
                        "输出 ${if (maxTokens > 0) formatModelTokenLimit(maxTokens) else "默认"}"
                }
                Text(
                    limitsText,
                    style = SettingsStyle.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val onOpenEditor = remember(id) { { editing = true } }
            SuixingIconButton(onClick = onOpenEditor) {
                Icon(
                    com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_sliders_horizontal),
                    "编辑模型参数",
                    EditorEyeIconModifier,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (LocalUseMiuix.current) {
        MiuixSurfaceContainer(
            onClick = onTest,
            modifier = EditorFillWidthModifier.semantics { selected = testModel },
            border = testBorder,
            content = cardContent,
        )
    } else {
        Surface(
            onClick = onTest,
            modifier = EditorFillWidthModifier,
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = testBorder,
            content = cardContent,
        )
    }
    if (editing) {
        var aliasText by remember(id) { mutableStateOf(alias) }
        var contextText by remember(id) { mutableStateOf(contextWindow.takeIf { it > 0 }?.toString().orEmpty()) }
        var outputText by remember(id) { mutableStateOf(maxTokens.takeIf { it > 0 }?.toString().orEmpty()) }
        val parsedContext = if (contextText.isBlank()) 0 else parseWindowTokens(contextText)
        val parsedOutput = if (outputText.isBlank()) 0 else parseWindowTokens(outputText)
        SuixingDialog(
            onDismissRequest = { editing = false }, title = { Text("模型参数") },
            text = {
                Column(EnabledModelDialogScrollModifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = EnabledModelDialogSpacing) {
                    Text(id, style = SettingsStyle.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    CompactOutlinedTextField(aliasText, { aliasText = it }, label = { Text("显示名称（可选）") },
                        placeholder = { Text("留空则显示原始模型 ID") }, singleLine = true,
                        modifier = EditorFillWidthModifier)
                    CompactOutlinedTextField(contextText, { contextText = it }, label = { Text("上下文窗口") },
                        placeholder = { Text("如 1m / 256k，留空不限") }, singleLine = true,
                        isError = parsedContext == null, modifier = EditorFillWidthModifier)
                    CompactOutlinedTextField(outputText, { outputText = it }, label = { Text("最大输出 token") },
                        placeholder = { Text("如 128k / 64k，留空默认") }, singleLine = true,
                        isError = parsedOutput == null, modifier = EditorFillWidthModifier)
                    SuixingTextButton(onClick = { editing = false; onRemove() }) {
                        Text("停用此模型", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = { dialog ->
                ModelActionButton("确定", primary = true, enabled = parsedContext != null && parsedOutput != null,
                    onClick = { dialog.closeThen { onEdit(aliasText.trim(), parsedContext ?: 0, parsedOutput ?: 0); editing = false } })
            },
            dismissButton = { dialog -> SuixingTextButton(onClick = { dialog.closeThen { editing = false } }) { Text("取消") } },
        )
    }
}

private val ModelActionButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
private val EditorFillWidthModifier = Modifier.fillMaxWidth()
private val EditorEyeIconModifier = Modifier.size(18.dp)
private val EditorSpinnerModifier = Modifier.size(14.dp)
private val EditorActionIconModifier = Modifier.size(16.dp)
private val EditorButtonIconGapModifier = Modifier.width(6.dp)
private val EditorPasswordKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
private val EditorUriKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
private val EditorAddDialogScrollModifier = Modifier
    .fillMaxWidth()
    .heightIn(max = 420.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val EditorChoosingSpacing = Arrangement.spacedBy(4.dp)
private val EditorFormSpacing = Arrangement.spacedBy(10.dp)
private val EditorTemplateRowModifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)
private val EditorTemplateRowSpacing = Arrangement.spacedBy(10.dp)
private val EnabledModelRowPaddingModifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)
private val EnabledModelSubtitleSpacing = Arrangement.spacedBy(SettingsStyle.SubtitleGap)
private val EnabledModelTitleSpacing = Arrangement.spacedBy(6.dp)
private val EnabledModelTestIconModifier = Modifier.size(15.dp)
private val EnabledModelBadgeClipModifier = Modifier.clip(RoundedCornerShape(6.dp))
private val EnabledModelBadgePadModifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
private val EnabledModelDialogScrollModifier = Modifier
    .heightIn(max = 380.dp)
    .preferredFrameRate(FrameRateCategory.High)
private val EnabledModelDialogSpacing = Arrangement.spacedBy(8.dp)

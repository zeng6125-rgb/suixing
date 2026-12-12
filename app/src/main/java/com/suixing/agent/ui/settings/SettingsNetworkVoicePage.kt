package com.suixing.agent.ui.settings

import com.suixing.agent.data.SecretBox
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.CompletionDot
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.MaskPasswordTransformation
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingIconButton
import com.suixing.agent.ui.components.actionIconButtonColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableFloatStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.SubagentModelSelection
import com.suixing.agent.data.resolve
import com.suixing.agent.data.ChatRepository
import com.suixing.agent.data.decrypted
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.Conversation
import com.suixing.agent.data.label
import com.suixing.agent.data.COMPRESS_MAX_PERCENT
import com.suixing.agent.data.COMPRESS_MIN_PERCENT
import com.suixing.agent.data.COMPRESS_STEP_PERCENT
import com.suixing.agent.llm.MAX_RETRY_ATTEMPTS
import com.suixing.agent.llm.MAX_RETRY_DELAY_SECONDS
import com.suixing.agent.llm.MIN_RETRY_DELAY_SECONDS
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.llm.ChatMessage
import com.suixing.agent.llm.LocalNetworkAccess
import com.suixing.agent.llm.describeError
import com.suixing.agent.ui.drawer.DrawerOrder
import com.suixing.agent.ui.drawer.DrawerOrderStore
import com.suixing.agent.ui.drawer.drawerSections
import com.suixing.agent.ui.components.EmptyState
import com.suixing.agent.ui.components.REASONING_LEVELS
import com.suixing.agent.ui.components.RowChevron
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SoftIcon
import com.suixing.agent.ui.components.StatusPill
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.suixingClickable
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.theme.AppearancePalette
import com.suixing.agent.ui.theme.LocalDarkTheme
import com.suixing.agent.ui.theme.Tone
import com.suixing.agent.ui.theme.color
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop

@androidx.compose.runtime.Immutable
internal data class NetworkVoiceSettingsSlice(
    val searchEndpoint: String,
    val searchApiKey: String,
    val speakReplies: Boolean,
    val voiceInput: Boolean,
    val asrModel: String,
    val asrBaseUrl: String,
    val asrApiKey: String,
)

internal fun AppSettings.toNetworkVoiceSettingsSlice(): NetworkVoiceSettingsSlice =
    NetworkVoiceSettingsSlice(
        searchEndpoint = searchEndpoint,
        searchApiKey = searchApiKey,
        speakReplies = speakReplies,
        voiceInput = voiceInput,
        asrModel = asrModel,
        asrBaseUrl = asrBaseUrl,
        asrApiKey = asrApiKey,
    )

@Composable
internal fun NetworkVoiceSettingsPage(onBack: () -> Unit) {
    val initialStored = remember { Core.settings.peekOrDefault().toNetworkVoiceSettingsSlice() }
    val stored by remember {
        Core.settings.flow.map { it.toNetworkVoiceSettingsSlice() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialStored)
    val scope = rememberCoroutineScope()
    val pendingFields = rememberDebouncedSettingsWrites()
    val initialSearchKeySeed = remember {
        val cipher = initialStored.searchApiKey
        val cached = Core.settings.peekDecryptedPairOrNull()
        when {
            cipher.isBlank() -> "" to ""
            cached != null && cached.first.searchApiKey == cipher -> cached.second.searchApiKey to cipher
            else -> "" to null
        }
    }
    val initialAsrKeySeed = remember {
        val cipher = initialStored.asrApiKey
        val cached = Core.settings.peekDecryptedPairOrNull()
        when {
            cipher.isBlank() -> "" to ""
            cached != null && cached.first.asrApiKey == cipher -> cached.second.asrApiKey to cipher
            else -> "" to null
        }
    }
    var searchEndpoint by remember { mutableStateOf(stored.searchEndpoint) }
    // 输入框里必须是明文（issue #58 #4）：持久化形态是 `enc1:` 密文。
    var searchApiKey by remember { mutableStateOf(initialSearchKeySeed.first) }
    var lastDecodedSearchCipher by remember { mutableStateOf(initialSearchKeySeed.second) }
    var endpointEdited by remember { mutableStateOf(false) }
    var keyEdited by remember { mutableStateOf(false) }
    // 语音转写模型原来逐击键 `persist{}`：一个字符一次「整份 JSON 编码 + Keystore 加密 +
    // 文件重写 + 广播」，而输入框显示的值就来自那条写回 —— 打得快会看到字符回退、光标跳。
    // 与上面两个搜索字段同一套（#54 C-1）：本地态即时显示，**停手 400ms 才落盘**。
    var asrModelText by remember { mutableStateOf(stored.asrModel) }
    var asrModelEdited by remember { mutableStateOf(false) }
    var asrEndpointText by remember { mutableStateOf(stored.asrBaseUrl) }
    var asrEndpointEdited by remember { mutableStateOf(false) }
    var asrKeyText by remember { mutableStateOf(initialAsrKeySeed.first) }
    var lastDecodedAsrCipher by remember { mutableStateOf(initialAsrKeySeed.second) }
    var asrKeyEdited by remember { mutableStateOf(false) }
    LaunchedEffect(stored.searchEndpoint, stored.asrModel, stored.asrBaseUrl) {
        // Seed from the first real repository emission, without a delayed disk echo
        // replacing characters typed after an earlier debounced batch was dispatched.
        if (!endpointEdited && searchEndpoint != stored.searchEndpoint) searchEndpoint = stored.searchEndpoint
        if (!asrModelEdited && asrModelText != stored.asrModel) asrModelText = stored.asrModel
        if (!asrEndpointEdited && asrEndpointText != stored.asrBaseUrl) asrEndpointText = stored.asrBaseUrl
    }
    // Key changes alone trigger decryption; editing a model/URL must not repeat Keystore work.
    LaunchedEffect(stored.searchApiKey) {
        val cipher = stored.searchApiKey
        if (!keyEdited && cipher != lastDecodedSearchCipher) {
            val cached = Core.settings.peekDecryptedPairOrNull()
            val key = when {
                cipher.isBlank() -> ""
                cached != null && cached.first.searchApiKey == cipher -> cached.second.searchApiKey
                else -> withContext(Dispatchers.IO) { SecretBox.decrypt(cipher) }
            }
            if (!keyEdited) {
                if (searchApiKey != key) searchApiKey = key
                lastDecodedSearchCipher = cipher
            }
        }
    }
    LaunchedEffect(stored.asrApiKey) {
        val cipher = stored.asrApiKey
        if (!asrKeyEdited && cipher != lastDecodedAsrCipher) {
            val cached = Core.settings.peekDecryptedPairOrNull()
            val key = when {
                cipher.isBlank() -> ""
                cached != null && cached.first.asrApiKey == cipher -> cached.second.asrApiKey
                else -> withContext(Dispatchers.IO) { SecretBox.decrypt(cipher) }
            }
            if (!asrKeyEdited) {
                if (asrKeyText != key) asrKeyText = key
                lastDecodedAsrCipher = cipher
            }
        }
    }

    var searchKeyRevealed by remember { mutableStateOf(false) }
    var asrKeyRevealed by remember { mutableStateOf(false) }
    val onToggleSearchKey = remember { { searchKeyRevealed = !searchKeyRevealed } }
    val onToggleAsrKey = remember { { asrKeyRevealed = !asrKeyRevealed } }
    val onToggleSpeakReplies: (Boolean) -> Unit = remember(scope) {
        { on -> scope.persist { it.copy(speakReplies = on) } }
    }
    val onToggleVoiceInput: (Boolean) -> Unit = remember(scope) {
        { on -> scope.persist { it.copy(voiceInput = on) } }
    }
    val onSampleSpeak: () -> Unit = remember { { Core.speaker.speak("你好，我是 JAgent。") } }
    val onStopSpeak: () -> Unit = remember { { Core.speaker.stop() } }

    SettingsListScaffold(
        title = SettingsPage.NETWORK.title,
        onBack = onBack,
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(NetworkListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = NetworkListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "sec-search", contentType = "section") { SectionHeader("联网搜索", first = true) }
            item(key = "card-search", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = NetworkCardColumnModifier,
                        verticalArrangement = NetworkCardSpacing12,
                    ) {
                        OutlinedTextField(
                            textStyle = settingsFieldText,
                            value = searchEndpoint,
                            onValueChange = { value ->
                                endpointEdited = true
                                searchEndpoint = value
                                pendingFields.put("search-endpoint") { it.copy(searchEndpoint = value) }
                            },
                            modifier = NetworkFieldModifier,
                            label = { Text("搜索接口（可留空）") },
                            placeholder = { Text("https://api.tavily.com/search") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            supportingText = {
                                Text("留空时用内置的 DuckDuckGo 抓取，容易被限流；填 Tavily 兼容接口更稳。")
                            },
                        )
                        OutlinedTextField(
                            textStyle = settingsFieldText,
                            value = searchApiKey,
                            onValueChange = { value ->
                                keyEdited = true
                                searchApiKey = value
                                pendingFields.put("search-api-key") { it.copy(searchApiKey = value) }
                            },
                            modifier = NetworkFieldModifier,
                            label = { Text("搜索接口 Key（可留空）") },
                            placeholder = { Text("输入搜索服务 API Key") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            keyboardOptions = NetworkPasswordKeyboardOptions,
                            visualTransformation = if (searchKeyRevealed) VisualTransformation.None else MaskPasswordTransformation,
                            trailingIcon = {
                                KeyVisibilityToggle(
                                    revealed = searchKeyRevealed,
                                    enabled = searchApiKey.isNotEmpty(),
                                    onToggle = onToggleSearchKey,
                                )
                            },
                        )
                    }
                }
            }
            item(key = "sec-tts", contentType = "section") { SectionHeader("语音朗读") }
            item(key = "card-tts", contentType = "card") {
                val engineLabel by Core.speaker.engineLabel.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { Core.speaker.prepare() }
                SuixingCard {
                    Column(
                        modifier = NetworkCardColumnModifier,
                        verticalArrangement = NetworkCardSpacing10,
                    ) {
                        SettingRow(
                            title = "朗读回复",
                            subtitle = "用系统语音引擎读出来。引擎状态：${engineLabel}。" +
                                "输入框左边的麦克风按钮负责语音输入。",
                            verticalPadding = 4.dp,
                            control = {
                                SettingsSwitch(
                                    checked = stored.speakReplies,
                                    onCheckedChange = onToggleSpeakReplies,
                                )
                            },
                        )
                        if (stored.speakReplies) {
                            SuixingHorizontalDivider()
                            Row(
                                modifier = NetworkCardColumnModifier,
                                horizontalArrangement = NetworkCardSpacing10,
                            ) {
                                SuixingOutlinedButton(
                                    onClick = onSampleSpeak,
                                    modifier = Modifier.weight(1f).heightIn(min = SettingsStyle.ControlHeight),
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    Text("试听")
                                }
                                SuixingOutlinedButton(
                                    onClick = onStopSpeak,
                                    modifier = Modifier.weight(1f).heightIn(min = SettingsStyle.ControlHeight),
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    Text("停止朗读")
                                }
                            }
                        }
                    }
                }
            }
            item(key = "sec-asr", contentType = "section") { SectionHeader("语音转写") }
            item(key = "card-asr", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = NetworkCardColumnModifier,
                        verticalArrangement = NetworkCardSpacing12,
                    ) {
                        SettingRow(
                            title = "语音输入",
                            subtitle = "开＝输入框右侧显示麦克风，用JAgent自己的录音发给你配置的转写接口（不会再弹系统识别面板）；" +
                                "关＝完全不显示麦克风。",
                            verticalPadding = 4.dp,
                            control = {
                                SettingsSwitch(
                                    checked = stored.voiceInput,
                                    onCheckedChange = onToggleVoiceInput,
                                )
                            },
                        )
                        SuixingHorizontalDivider()
                        // Keep configuration available even while the microphone switch is off.
                        OutlinedTextField(
                            textStyle = settingsFieldText,
                            value = asrEndpointText,
                            onValueChange = { value ->
                                asrEndpointEdited = true
                                asrEndpointText = value
                                pendingFields.put("asr-endpoint") { it.copy(asrBaseUrl = value) }
                            },
                            modifier = NetworkFieldModifier,
                            label = { Text("语音转写接口（可留空）") },
                            placeholder = { Text("https://api.example.com/v1") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            supportingText = { Text("留空沿用当前聊天接口；也可以配置独立的语音服务。") },
                        )
                        OutlinedTextField(
                            textStyle = settingsFieldText,
                            value = asrModelText,
                            onValueChange = { value ->
                                asrModelEdited = true
                                asrModelText = value
                                pendingFields.put("asr-model") { it.copy(asrModel = value) }
                            },
                            modifier = NetworkFieldModifier,
                            label = { Text("语音转写模型") },
                            placeholder = { Text("whisper-1") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            supportingText = {
                                Text("填写语音服务支持的转写模型；开启语音输入前可以先完成配置。")
                            },
                        )
                        OutlinedTextField(
                            textStyle = settingsFieldText,
                            value = asrKeyText,
                            onValueChange = { value ->
                                asrKeyEdited = true
                                asrKeyText = value
                                pendingFields.put("asr-api-key") { it.copy(asrApiKey = value) }
                            },
                            modifier = NetworkFieldModifier,
                            label = { Text("语音转写 Key（可留空）") },
                            placeholder = { Text("留空则沿用当前聊天 Key") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            keyboardOptions = NetworkPasswordKeyboardOptions,
                            visualTransformation = if (asrKeyRevealed) VisualTransformation.None else MaskPasswordTransformation,
                            trailingIcon = {
                                KeyVisibilityToggle(
                                    revealed = asrKeyRevealed,
                                    enabled = asrKeyText.isNotEmpty(),
                                    onToggle = onToggleAsrKey,
                                )
                            },
                            supportingText = {
                                Text("语音接口与聊天接口相同时可沿用聊天 Key；接口不同时请填写独立 Key。")
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyVisibilityToggle(
    revealed: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    SuixingIconButton(
        enabled = enabled,
        onClick = onToggle,
        colors = actionIconButtonColors(),
    ) {
        Icon(
            com.suixing.agent.ui.components.suixingIcon(
                if (revealed) R.drawable.ic_eye_off else R.drawable.ic_eye,
            ),
            contentDescription = if (revealed) "隐藏 Key" else "显示 Key",
            modifier = NetworkEyeIconModifier,
        )
    }
}

private val NetworkListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val NetworkListSpacing = Arrangement.spacedBy(10.dp)
private val NetworkCardColumnModifier = Modifier.fillMaxWidth()
private val NetworkCardSpacing12 = Arrangement.spacedBy(12.dp)
private val NetworkCardSpacing10 = Arrangement.spacedBy(10.dp)
private val NetworkFieldModifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
private val NetworkPasswordKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
private val NetworkEyeIconModifier = Modifier.size(18.dp)

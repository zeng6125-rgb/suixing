package com.suixing.agent.ui.assistant

import com.suixing.agent.core.formatFixed1
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.settingsPagePadding
import android.graphics.Bitmap
// Android 的 Color（`ColorDrawable(Color.TRANSPARENT)` 用它），不是 Compose 的
// androidx.compose.ui.graphics.Color —— 两个同名类，别混。
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import com.suixing.agent.ui.components.SuixingFilterChip
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.components.CompactOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import com.suixing.agent.ui.components.SettingsSwitch
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.ui.components.MiuixSurfaceContainer
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.suixing.agent.data.ASSISTANT_AVATARS
import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.Assistant
import com.suixing.agent.data.AssistantAvatarStore
import com.suixing.agent.data.DEFAULT_SYSTEM_PROMPT
import com.suixing.agent.ui.components.LocalHeldImePx
import com.suixing.agent.ui.components.LocalOpenSidebar
import com.suixing.agent.ui.components.imePaddingBottom
import com.suixing.agent.ui.components.SuixingDialog
import com.suixing.agent.ui.components.SuixingTopBar
import com.suixing.agent.ui.components.PageTopBarTextAction
import com.suixing.agent.ui.components.SectionCard
import com.suixing.agent.ui.components.SettingRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job

/**
 * 对话框窗口里「系统栏到底占多高」。
 *
 * `decorFitsSystemWindows = false` 让窗口铺满屏幕，inset 就该由内容自己吃 —— 但 **Dialog 自己的
 * 窗口**在不少 ROM 上并不把 inset 分发给 Compose：`WindowInsets.statusBars` 读出来是 0，于是顶栏
 * 里那句 `statusBarsPadding()`（Common.kt:415）等于没加，内容就压到状态栏底下 —— 三层里**吃掉的
 * 是第三层**（窗口没把 inset 送到内容，而不是 Scaffold 或 DialogProperties 的错，那两处都已到位）。
 * 这里在 inset 报 0 时退回平台自己的 `status_bar_height` / `navigation_bar_height`：inset 可用的
 * ROM 走 inset（不重复加），不可用的 ROM 也能对齐。
 */
@Composable
internal fun dialogSystemBarPad(bottom: Boolean = false): Dp {
    val density = LocalDensity.current
    val context = LocalContext.current
    val insetPx = if (bottom) {
        WindowInsets.navigationBars.getBottom(density)
    } else {
        WindowInsets.statusBars.getTop(density)
    }
    if (insetPx > 0) return with(density) { insetPx.toDp() }
    val name = if (bottom) "navigation_bar_height" else "status_bar_height"
    val fallbackPx = remember(context, name) {
        val id = context.resources.getIdentifier(name, "dimen", "android")
        if (id > 0) context.resources.getDimensionPixelSize(id) else 0
    }
    return with(density) { fallbackPx.toDp() }
}

/**
 * Create or edit one persona.
 *
 * A full-screen dialog rather than a route, so the chat screen never loses its
 * scroll position while the user fiddles with a prompt.
 */
@Composable
fun AssistantEditor(
    initial: Assistant,
    settings: AppSettings,
    toolNames: List<String>,
    onSave: (Assistant) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
    /**
     * BACK 是否归这一页收。覆盖层退场的那 200ms 里本页仍在组合（AnimatedVisibility 的语义），
     * 那时 BACK 不该再被它吃掉一次 —— 宿主在退场期间传 false。
     */
    backEnabled: Boolean = true,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    // ===== 三个文本字段的本地态（任务4 #4）：击键不再重组整个编辑页 =====
    // 原来 name/description/systemPrompt 逐键 `onDraft(draft.copy(...))`：draft 引用一换，
    // emoji FlowRow（19+ 枚）与工具 FilterChip 行逐键全量重跑。现在：本地态即时显示，
    // 400ms 防抖推回 draft（collectLatest 合帧）；draft 被别处改写（「恢复默认提示词」、
    // initial 重置）时回填本地 —— 用 lastPushed 区分"自己推的"与"外部改的"。
    // 保存（:207）先合成最新值，防抖未落的部分不丢。
    var nameText by remember(initial) { mutableStateOf(initial.name) }
    var descriptionText by remember(initial) { mutableStateOf(initial.description) }
    var promptText by remember(initial) { mutableStateOf(initial.systemPrompt) }
    var lastPushed by remember(initial) {
        mutableStateOf(Triple(initial.name, initial.description, initial.systemPrompt))
    }
    LaunchedEffect(initial) {
        snapshotFlow { Triple(nameText, descriptionText, promptText) }
            .drop(1)
            .collectLatest { triple ->
                if (triple == lastPushed) return@collectLatest
                delay(400)
                lastPushed = triple
                val (n, d, p) = triple
                if (draft.name != n || draft.description != d || draft.systemPrompt != p) {
                    draft = draft.copy(name = n, description = d, systemPrompt = p)
                }
            }
    }
    LaunchedEffect(draft.name, draft.description, draft.systemPrompt) {
        val current = Triple(draft.name, draft.description, draft.systemPrompt)
        if (current != lastPushed) {
            lastPushed = current
            nameText = current.first
            descriptionText = current.second
            promptText = current.third
        }
    }
    val isNew = remember(settings.assistants, initial.id) { settings.assistant(initial.id) == null }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    /** Set when picking a picture fails; cleared on the next successful pick. */
    var notice by remember { mutableStateOf<String?>(null) }
    /** The decoded picture waiting to be framed; null when the crop screen is not up. */
    var cropping by remember { mutableStateOf<Bitmap?>(null) }
    // 删除是不可撤销的：它会把助手连同提示词和头像 PNG 一起从设置里抹掉，所以先问一次。
    var confirmingDelete by remember { mutableStateOf(false) }
    // The picture is written the moment the crop is confirmed, not on save: the pick arrives as a
    // content:// uri that is only readable while the picker's grant lasts, and the draft holds the
    // path to the file we made out of it. A pick that fails leaves the old picture alone.
    //
    // 「换一张」 goes through the crop screen first: the pick is decoded (sampled, never the whole
    // camera roll), the user frames it in the circle, and only 「确定」 writes a file. 「取消」
    // writes nothing at all — the decoded bitmap is the only thing this step holds.
    val pickPicture = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val source = AssistantAvatarStore.decodeForCrop(context, uri)
                if (source == null) {
                    // A pick can fail (huge picture, revoked grant, file already gone). The old
                    // picture is left alone, so without this line the tap would look ignored.
                    notice = "这张图没能打开，头像保持原样。可以换一张，或直接用下面的表情。"
                } else {
                    notice = null
                    cropping = source
                }
            }
        }
    }

    // 结构路（0.8.105）：编辑页**不再是 Dialog 窗口**，而是主窗口里的全屏一层。Dialog 窗口在这台
    // 设备上四道保险丝（decorFits / 清背景 / MATCH_PARENT / 状态栏色透明）全部实测无效，状态栏那
    // 一条始终不对；主窗口的沉浸行为是真机验证过正确的（聊天页/设置页都对）。宿主决定它画在哪：
    // 设置页就地画，聊天页画在根覆盖层（见 AssistantSheet 的 editorHost）。BACK 由 BackHandler 收。
    Box(EditorFillSizeModifier) {
        BackHandler(enabled = backEnabled) { onDismiss() }
        val pageColor = MaterialTheme.colorScheme.background
        val backdrop = com.suixing.agent.ui.components.rememberGlassTopBarBackdrop(pageColor)
        val useGlass = backdrop != null
        val scrollState = rememberScrollState()
        var verticalOverscrolled by remember(useGlass) { mutableStateOf(false) }
        val onOverscrollChange = remember(useGlass) {
            { offset: Float ->
                val floated = com.suixing.agent.ui.components.isVerticalOverscrollFloated(offset)
                if (verticalOverscrolled != floated) {
                    verticalOverscrolled = floated
                }
            }
        }
        val isTopBarScrolledState = remember(useGlass, scrollState) {
            derivedStateOf {
                com.suixing.agent.ui.components.resolveTopBarScrolled(useGlass, verticalOverscrolled) {
                    scrollState.canScrollBackward
                }
            }
        }
        val onNameChange = remember(initial) { { value: String -> nameText = value } }
        val onDescriptionChange = remember(initial) { { value: String -> descriptionText = value } }
        val onPromptChange = remember(initial) { { value: String -> promptText = value } }
        val onPickPicture = remember(pickPicture) {
            {
                pickPicture.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            }
        }
        val onClearPicture = remember(initial, scope, context) {
            {
                val previous = draft.avatarPath
                draft = draft.copy(avatarPath = "")
                scope.launch { AssistantAvatarStore.delete(context, previous) }
                Unit
            }
        }
        val onPickEmoji = remember(initial, scope, context) {
            { emoji: String ->
                val previous = draft.avatarPath
                draft = draft.copy(avatar = emoji, avatarPath = "")
                if (previous.isNotBlank()) {
                    scope.launch { AssistantAvatarStore.delete(context, previous) }
                }
                Unit
            }
        }
        val onRestoreDefaultPrompt = remember(initial) { { draft = draft.copy(systemPrompt = DEFAULT_SYSTEM_PROMPT) } }
        val onTemperatureChange = remember(initial) { { next: Double? -> draft = draft.copy(temperature = next) } }
        val onEnableAllTools = remember(initial) { { draft = draft.copy(disabledTools = emptyList()) } }
        val onToggleTool = remember(initial) {
            { name: String ->
                val current = draft.disabledTools
                draft = draft.copy(
                    disabledTools = if (name in current) current - name else current + name,
                )
            }
        }
        val onRequestDelete = remember { { confirmingDelete = true } }
        Surface(EditorFillSizeModifier, color = pageColor) {
            Scaffold(
                modifier = EditorHighFrameRateModifier
                    .imePaddingBottom(LocalHeldImePx.current),
                containerColor = pageColor,
                // 系统栏内边距交给顶栏自己吃（SuixingTopBar 内部就是 statusBarsPadding()），
                // Scaffold 不再算一份：默认的 contentWindowInsets 会把这套 inset 消费掉，顶栏那句
                // 便读成 0，于是窗口铺到状态栏了、内容却没让开——用户看到的「状态栏不沉浸」。
                // 与设置页各页一致（SettingsScreen 里每页都是 WindowInsets(0,0,0,0)）。
                contentWindowInsets = EditorZeroWindowInsets,
                topBar = {
                    // The shell's drawer handle rides on SuixingTopBar and the composition
                    // local follows the composition into this dialog's window — but the
                    // drawer itself is painted behind the dialog, so the handle was a dead
                    // tap. A dialog is a place with no sidebar: a null local says exactly
                    // that.
                    CompositionLocalProvider(LocalOpenSidebar provides null) {
                        // 主窗口里 inset 是真分发的，SuixingTopBar 自己那句 statusBarsPadding()
                        // （Common.kt:416）就够；Dialog 时代那道 dialogSystemBarPad 补垫已删，
                        // 留着会把顶栏往下推两遍状态栏高度。
                        SuixingTopBar(
                            title = if (isNew) "新建助手" else "编辑助手",
                            subtitle = draft.label,
                            // 没有抽屉手柄的页：头像直接顶到 8dp 会显得比别的页更贴边，
                            // 与页面内容对齐到 16dp（用户：「左边距大一点点」）。
                            startPadding = 16.dp,
                            onBack = onDismiss,
                            backdrop = backdrop,
                            isContentScrolled = isTopBarScrolledState.value,
                            leading = {
                                val primary = MaterialTheme.colorScheme.primary
                                AssistantAvatar(
                                    face = draft.face,
                                    avatarPath = draft.avatarPath,
                                    size = 38.dp,
                                    shape = MaterialTheme.shapes.medium,
                                    containerColor = remember(primary) { primary.copy(alpha = 0.14f) },
                                )
                            },
                            actions = {
                                PageTopBarTextAction(
                                    label = "保存",
                                    primary = true,
                                    onClick = {
                                        // 文本字段的防抖可能还有没推完的部分：保存前合成最新值。
                                        val latest = draft.copy(
                                            name = nameText,
                                            description = descriptionText,
                                            systemPrompt = promptText,
                                        )
                                        lastPushed = Triple(nameText, descriptionText, promptText)
                                        draft = latest
                                        onSave(latest)
                                    },
                                )
                            },
                        )
                    }
                },
            ) { padding ->
                com.suixing.agent.ui.components.GlassBackdropOverscrollHost(
                    backdrop = backdrop,
                    onVerticalOverscrollOffsetChange = onOverscrollChange,
                ) { overscrollBackdropModifier ->
                    val bodyModifier = if (backdrop == null) {
                        EditorFillSizeModifier
                            .padding(padding)
                            .verticalScroll(scrollState)
                            .padding(settingsPagePadding())
                    } else {
                        EditorFillSizeModifier
                            .padding(bottom = padding.calculateBottomPadding())
                            .then(overscrollBackdropModifier)
                            .verticalScroll(scrollState)
                            .padding(settingsPagePadding(padding.calculateTopPadding()))
                    }
                    Column(
                        modifier = bodyModifier.then(EditorBodyTopPaddingModifier),
                        verticalArrangement = EditorBodySpacing,
                    ) {
                        IdentitySection(
                            face = draft.face,
                            selectedEmoji = draft.avatar,
                            avatarPath = draft.avatarPath,
                            nameText = nameText,
                            onNameChange = onNameChange,
                            descriptionText = descriptionText,
                            onDescriptionChange = onDescriptionChange,
                            onPickPicture = onPickPicture,
                            onClearPicture = onClearPicture,
                            onPickEmoji = onPickEmoji,
                        )
                        PromptSection(
                            promptText = promptText,
                            onPromptChange = onPromptChange,
                            onRestoreDefault = onRestoreDefaultPrompt,
                        )
                        TemperatureSection(
                            temperature = draft.temperature,
                            onTemperatureChange = onTemperatureChange,
                        )
                        ToolSection(
                            disabledTools = draft.disabledTools,
                            toolNames = toolNames,
                            onEnableAll = onEnableAllTools,
                            onToggleTool = onToggleTool,
                        )
                        notice?.let { message ->
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ) {
                                Text(
                                    text = message,
                                    style = SettingsStyle.description,
                                    modifier = EditorNoticeTextModifier,
                                )
                            }
                        }
                        if (onDelete != null) {
                            SuixingOutlinedButton(
                                onClick = onRequestDelete,
                                modifier = EditorDeleteButtonModifier,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text("删除这个助手", color = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            // The delete entry is simply absent when there is one assistant left;
                            // saying why is the difference between a rule and a missing button.
                            Text(
                                text = "至少要留一个助手，所以这个删不掉：先新建一个，再回来删它。",
                                style = SettingsStyle.description,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = EditorFootnoteModifier,
                            )
                        }
                        Text(
                            text = "留空的项会跟随「设置」里的当前值，所以只改名字也能用。",
                            style = SettingsStyle.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = EditorFootnoteModifier,
                        )
                    }
                }
            }
        }
    }

    // 名字用 label：空名字的助手在卡片上显示的就是它，弹窗里报一个空引号等于没说是谁。
    if (confirmingDelete && onDelete != null) {
        SuixingDialog(
            onDismissRequest = { confirmingDelete = false },
            title = { Text("删除这个助手") },
            text = { Text("确定要删除「${draft.label}」吗？它的提示词和头像会一起删除，无法恢复。") },
            confirmButton = { scope ->
                SuixingTextButton(onClick = {
                    scope.closeThen {
                        confirmingDelete = false
                        onDelete()
                    }
                }) { Text("删除") }
            },
            dismissButton = { scope ->
                SuixingTextButton(onClick = { scope.closeThen { confirmingDelete = false } }) { Text("取消") }
            },
        )
    }

    // 裁剪是选图与保存之间的一步，自己一个全屏对话框：它要占满屏幕才拖得动，而编辑页还开着，
    // 取消回来时用户看到的正是他离开时的那个编辑页。
    cropping?.let { source ->
        val saveJob = remember(source) { arrayOfNulls<Job>(1) }
        DisposableEffect(source) {
            onDispose {
                // A closing editor may still have an IO crop using this bitmap.
                // Job completion waits for that child before releasing its pixels.
                val release = { if (!source.isRecycled) source.recycle() }
                val saving = saveJob[0]
                if (saving == null) release()
                else saving.invokeOnCompletion { release() }
            }
        }
        AvatarCropper(
            source = source,
            onCancel = {
                // 取消：什么都没写，头像仍是原来那张。把解码出来的位图还给系统。
                cropping = null
            },
            onConfirm = { rect ->
                if (saveJob[0]?.isActive == true) return@AvatarCropper
                val previous = draft.avatarPath
                saveJob[0] = scope.launch(start = CoroutineStart.LAZY) {
                    val path = AssistantAvatarStore.saveCropped(context, draft.id, source, rect, previous)
                    cropping = null
                    if (path != null) {
                        notice = null
                        draft = draft.copy(avatarPath = path)
                    } else {
                        // 写盘失败（空间、权限、位图已经回收）：旧头像原样留着，并说清是保存失败，
                        // 与「打开失败」分开——用户下一步该做的事不一样。
                        notice = "这张图没能保存下来，头像保持原样。可以换一张，或直接用下面的表情。"
                    }
                }.also { it.start() }
            },
        )
    }
}

private val AvatarActionPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
private val EditorFillSizeModifier = Modifier.fillMaxSize()
private val EditorFillWidthModifier = Modifier.fillMaxWidth()
private val EditorHighFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val EditorZeroWindowInsets = WindowInsets(0, 0, 0, 0)
private val EditorBodyTopPaddingModifier = Modifier.padding(top = 10.dp)
private val EditorBodySpacing = Arrangement.spacedBy(10.dp)
private val EditorNoticeTextModifier = Modifier.fillMaxWidth().padding(14.dp)
private val EditorDeleteButtonModifier = Modifier.fillMaxWidth().heightIn(min = SettingsStyle.ControlHeight)
private val EditorFootnoteModifier = Modifier.padding(horizontal = 4.dp)
private val EditorFieldModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
private val EditorPromptFieldModifier = Modifier.fillMaxWidth().heightIn(min = 96.dp)
private val EditorGap8Horizontal = Modifier.width(8.dp)
private val EditorGap8Vertical = Modifier.height(8.dp)
private val EditorGap10Vertical = Modifier.height(10.dp)
private val EditorGap12Vertical = Modifier.height(12.dp)
private val EditorSliderBottomPadding = Modifier.padding(bottom = 4.dp)
private val AvatarActionHorizontalSpacing = Arrangement.spacedBy(2.dp)
private val AvatarActionVerticalSpacing = Arrangement.spacedBy(0.dp)
private val ToolChipSpacing = Arrangement.spacedBy(SettingsStyle.RowGap)

private val AvatarPickerMeasurePolicy = MeasurePolicy { measurables, constraints ->
    val maxWidthDp = constraints.maxWidth.toDp()
    val gap = 8.dp
    val ideal = 48.dp
    val columns = (((maxWidthDp + gap) / (ideal + gap)).toInt()).coerceIn(4, measurables.size.coerceAtLeast(4))
    val cellDp = ((maxWidthDp - gap * (columns - 1)) / columns).coerceIn(40.dp, 56.dp)
    val cellPx = cellDp.roundToPx()
    val gapPx = gap.roundToPx()
    val childConstraints = Constraints.fixed(cellPx, cellPx)
    val placeables = measurables.map { it.measure(childConstraints) }
    val rows = (placeables.size + columns - 1) / columns
    val totalHeight = if (rows == 0) 0 else rows * cellPx + (rows - 1) * gapPx
    layout(constraints.maxWidth, totalHeight) {
        for (r in 0 until rows) {
            val start = r * columns
            val count = minOf(columns, placeables.size - start)
            val rowWidth = count * cellPx + (count - 1) * gapPx
            var x = ((constraints.maxWidth - rowWidth) / 2).coerceAtLeast(0)
            val y = r * (cellPx + gapPx)
            for (c in 0 until count) {
                placeables[start + c].placeRelative(x, y)
                x += cellPx + gapPx
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IdentitySection(
    face: String,
    selectedEmoji: String,
    avatarPath: String,
    /** 名字与描述走本地态（任务4 #4）：击键只重组这两个输入框，不拖动 emoji/工具行。 */
    nameText: String,
    onNameChange: (String) -> Unit,
    descriptionText: String,
    onDescriptionChange: (String) -> Unit,
    onPickPicture: () -> Unit,
    onClearPicture: () -> Unit,
    onPickEmoji: (String) -> Unit,
) {
    SectionCard(title = "身份", icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_id_card), subtitle = "名字与头像") {
        // The picture first, and apart from the emoji grid: the two are the same choice, and a
        // photo is what most users reach for. The emoji below stays the fallback for anyone who
        // does not want to hand over a picture.
        Row(verticalAlignment = Alignment.CenterVertically) {
            AssistantAvatar(
                face = face,
                avatarPath = avatarPath,
                size = 64.dp,
            )
            Spacer(EditorGap8Horizontal)
            // 两个入口并排成一组：竖排时它们各自占满一个 40dp 的按钮框，读起来是「一个在顶、
            // 一个在底」，中间那一大段空白其实是按钮的触控框。并排之后竖向只剩一行，头像右侧的
            // 空档也从 24dp（12dp 间隔 + 12dp 按钮内边距）收到 16dp。
            // FlowRow 而不是 Row：字号放大到一行放不下时它会自己折行，不会把「恢复默认图标」挤出去。
            FlowRow(
                horizontalArrangement = AvatarActionHorizontalSpacing,
                verticalArrangement = AvatarActionVerticalSpacing,
            ) {
                SuixingTextButton(
                    onClick = onPickPicture,
                    contentPadding = AvatarActionPadding,
                ) {
                    Text(if (avatarPath.isBlank()) "上传图片" else "换一张")
                }
                if (avatarPath.isNotBlank()) {
                    SuixingTextButton(
                        onClick = onClearPicture,
                        contentPadding = AvatarActionPadding,
                    ) { Text("恢复默认图标") }
                }
            }
        }
        Spacer(EditorGap10Vertical)
        // Isolate the 16-emoji grid so keystrokes in Name/Description skip re-composing it.
        AvatarPickerGrid(
            selectedEmoji = selectedEmoji,
            hasCustomAvatar = avatarPath.isNotBlank(),
            onPickEmoji = onPickEmoji,
        )
        Spacer(EditorGap12Vertical)
        SuixingHorizontalDivider()
        Spacer(EditorGap12Vertical)
        OutlinedTextField(
            // bodyMedium(14sp)：bodySmall 那次是「为了压高度把字缩了」，用户直接否掉（「字体还
            // 过于小了」）。字号回到正常，高度改由下面那个 heightIn 下限控制。
            //
            // 为什么一个**下限**就能比 M3 默认矮：OutlinedTextField 内部用的是
            // `defaultMinSize(minHeight = 56.dp)`，而 defaultMinSize 只在**外层没给最小约束**
            // 时生效——外面写了 `heightIn(min = 48.dp)`，传入的最小高度就不是 0，内部那句被让位，
            // 于是 48dp 真的落到 48dp（标签行 + 输入行 + 上下 8dp 正好填满）。
            // 反过来，写死 `height(48.dp)` 是**上限**：用户把「外观→字号」调大时字会被裁掉，工具页
            // 搜索框踩过这个坑（ToolsScreen.kt:521-524）。下限不裁：字大了框跟着长高。
            textStyle = SettingsStyle.fieldText,
            value = nameText,
            onValueChange = onNameChange,
            // 下限，不是固定高度：内容需要时它自己长高，字号放大也不会裁字。
            modifier = EditorFieldModifier,
            label = { Text("名字") },
            placeholder = { Text("例如：代码助手") },
            singleLine = true,
        )
        Spacer(EditorGap10Vertical)
        OutlinedTextField(
            // 与「名字」同一个字号、同一个下限：三个框看起来必须是同一种控件。
            textStyle = SettingsStyle.fieldText,
            value = descriptionText,
            onValueChange = onDescriptionChange,
            modifier = EditorFieldModifier,
            label = { Text("一句话说明") },
            placeholder = { Text("例如：只读代码、不改文件") },
            singleLine = true,
        )
    }
}

@Composable
private fun AvatarPickerGrid(
    selectedEmoji: String,
    hasCustomAvatar: Boolean,
    onPickEmoji: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val selectedBorder = remember(scheme.primary) { BorderStroke(1.dp, scheme.primary) }
    val unselectedBorder = remember(scheme.outlineVariant) { BorderStroke(1.dp, scheme.outlineVariant) }
    val face = MaterialTheme.typography.titleLarge
    val emojiStyle = remember(face) { face.copy(fontSize = face.fontSize * (19f / 22f)) }
    val useMiuix = LocalUseMiuix.current
    // Single-pass custom Layout avoids BoxWithConstraints subcomposition on editor open.
    Layout(
        modifier = EditorFillWidthModifier,
        measurePolicy = AvatarPickerMeasurePolicy,
        content = {
            ASSISTANT_AVATARS.forEach { emoji ->
                val selected = !hasCustomAvatar && selectedEmoji == emoji
                val click = remember(emoji, onPickEmoji) { { onPickEmoji(emoji) } }
                val emojiContent: @Composable () -> Unit = remember(emoji, emojiStyle) {
                    {
                        Box(EditorFillSizeModifier, contentAlignment = Alignment.Center) {
                            Text(emoji, style = emojiStyle)
                        }
                    }
                }
                if (useMiuix) {
                    val colors = MiuixTheme.colorScheme
                    MiuixSurfaceContainer(
                        onClick = click,
                        modifier = Modifier.semantics { this.selected = selected },
                        shape = CircleShape,
                        color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
                        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceContainerHigh,
                        border = selectedBorder.takeIf { selected },
                        content = emojiContent,
                    )
                } else {
                    Surface(
                        onClick = click,
                        shape = CircleShape,
                        color = if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh,
                        border = if (selected) selectedBorder else unselectedBorder,
                        content = emojiContent,
                    )
                }
            }
        },
    )
}

@Composable
private fun PromptSection(
    promptText: String,
    onPromptChange: (String) -> Unit,
    /** 「用默认」：父级重置 draft.systemPrompt，本地文本经对账回填。 */
    onRestoreDefault: () -> Unit,
) {
    SectionCard(
        title = "系统提示词",
        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_sliders_horizontal),
        subtitle = "这个助手是谁、该怎么做事",
        trailing = {
            SuixingTextButton(onClick = onRestoreDefault) { Text("用默认") }
        },
    ) {
        OutlinedTextField(
            textStyle = SettingsStyle.fieldText,
            value = promptText,
            onValueChange = onPromptChange,
            // 150 → 120：提示词框也是"太高"被点名的之一，而这里同样用**下限**——写多长它长多高，
            // 永远不会因为框小而把字裁掉。
            modifier = EditorPromptFieldModifier,
            minLines = 3,
            placeholder = { Text("留空则沿用「设置」里的系统提示词") },
        )
    }
}

@Composable
private fun TemperatureSection(
    temperature: Double?,
    onTemperatureChange: (Double?) -> Unit,
) {
    val onToggleCustom = remember(onTemperatureChange) {
        { on: Boolean -> onTemperatureChange(if (on) 0.6 else null) }
    }
    // **助手不再指定模型**（用户：「助手不要指定有模型这种东西，模型只靠用户选，
    // 模型选中会话隔离」）：模型是会话级的选择，人设只管它自己的温度。
    SectionCard(title = "生成参数", icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_cpu), subtitle = "模型在对话里选，这里只定温度") {
        SettingRow(
            title = "单独设置温度",
            subtitle = "关闭则跟随全局温度",
            verticalPadding = 4.dp,
            control = {
                SettingsSwitch(
                    checked = temperature != null,
                    onCheckedChange = onToggleCustom,
                )
            },
        )
        temperature?.let { value ->
            // **拖动期间只改本地态，松手才写 draft**（性能审计 P0.3）：原来 `onValueChange`
            // 每帧都写 draft ⇒ 整个助手编辑器每帧重组（16 格 emoji FlowRow + 全部工具
            // FilterChip + 3 个输入框都跟着重跑）。与 SettingsScreen 的 `LabeledSlider`
            // 同一个修法，那份改了这份没改。
            var local by remember { mutableFloatStateOf(value.toFloat()) }
            // 外部值变化（重置草稿）时同步进来；拖动期间外部不会变。
            LaunchedEffect(value) { local = value.toFloat() }
            Spacer(EditorGap8Vertical)
            SuixingHorizontalDivider()
            Spacer(EditorGap10Vertical)
            Text(
                text = "温度 ${formatFixed1(local.toDouble(), java.util.Locale.getDefault())}",
                style = SettingsStyle.metadata,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val onSliderChange = remember { { v: Float -> local = v } }
            val onSliderFinish = remember(onTemperatureChange) { { onTemperatureChange(local.toDouble()) } }
            if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
                Spacer(EditorGap8Vertical)
                com.suixing.agent.ui.components.MiuixSettingsSlider(
                    value = local,
                    range = 0f..2f,
                    steps = 19,
                    onValueChange = onSliderChange,
                    onValueChangeFinished = onSliderFinish,
                    modifier = EditorSliderBottomPadding,
                )
            } else {
                Slider(
                    value = local,
                    onValueChange = onSliderChange,
                    onValueChangeFinished = onSliderFinish,
                    valueRange = 0f..2f,
                    steps = 19,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
// M3 1.3 把 LocalMinimumInteractiveComponentSize 标成了废弃（替代做法是整组关掉触控框
// enforcement），但关掉会让 pill 掉到 32dp；这里要的是 40dp 这个折中，所以显式压掉那条告警。
@Suppress("DEPRECATION")
@Composable
private fun ToolSection(
    disabledTools: List<String>,
    toolNames: List<String>,
    onEnableAll: () -> Unit,
    onToggleTool: (String) -> Unit,
) {
    val off = remember(disabledTools) { disabledTools.toHashSet() }
    SectionCard(
        title = "工具",
        icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_wrench),
        subtitle = "关掉的工具这个助手不能调用",
        trailing = {
            SuixingTextButton(onClick = onEnableAll) {
                Text("全开")
            }
        },
    ) {
        // 7dp → 4dp：pill 之间的空白由两段组成——这段间距，加上 M3 给每个 chip 的隐形触控框
        // （可见 pill 只有 FilterChipDefaults.Height = 32dp，外面被 minimumInteractiveComponentSize
        // 撑到 48dp）。间距那段收紧了，隐形那段在这里收到 40dp：视觉间距 ~23dp → ~14dp，触控仍
        // 有 40dp。**只作用于这一组 chip**（provider 只包这个 FlowRow），别把它提到页面或主题上——
        // 全站的 48dp 触控下限是刻意的，只有这一屏的 chip 密度值得让 8dp。
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 40.dp) {
            FlowRow(
                modifier = EditorFillWidthModifier,
                horizontalArrangement = ToolChipSpacing,
                verticalArrangement = ToolChipSpacing,
            ) {
                toolNames.forEach { name ->
                    AssistantToolChip(
                        name = name,
                        selected = name !in off,
                        onToggle = onToggleTool,
                    )
                }
            }
        }
        if (toolNames.isEmpty()) {
            Text(
                text = "工具还在加载…",
                style = SettingsStyle.description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AssistantToolChip(
    name: String,
    selected: Boolean,
    onToggle: (String) -> Unit,
) {
    val onClick = remember(name, onToggle) { { onToggle(name) } }
    SuixingFilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(name, style = SettingsStyle.badge) },
    )
}

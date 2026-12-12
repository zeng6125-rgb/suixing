package com.suixing.agent.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.AppSettings
import com.suixing.agent.ui.components.SegmentedPill
import com.suixing.agent.ui.components.SettingRow
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.SuixingHorizontalDivider
import com.suixing.agent.ui.components.SuixingOutlinedButton
import com.suixing.agent.ui.theme.AppearancePalette
import com.suixing.agent.ui.theme.UI_THEME_MIUIX
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@androidx.compose.runtime.Immutable
internal data class AppearanceSettingsSlice(
    val uiTheme: Int,
    val miuixGlass: Boolean,
    val themeMode: Int,
    val paletteMode: Int,
    val fontPreset: Int,
    val fontScale: Int,
    val cornerScale: Int,
    val assistantCard: Boolean,
    val flatPadding: Int,
    val bubbleWidth: Int,
    val typewriter: Boolean,
    val bannerSeconds: Int,
)

internal fun AppSettings.toAppearanceSettingsSlice(): AppearanceSettingsSlice =
    AppearanceSettingsSlice(
        uiTheme = uiTheme,
        miuixGlass = miuixGlass,
        themeMode = themeMode,
        paletteMode = paletteMode,
        fontPreset = fontPreset,
        fontScale = fontScale,
        cornerScale = cornerScale,
        assistantCard = assistantCard,
        flatPadding = flatPadding,
        bubbleWidth = bubbleWidth,
        typewriter = typewriter,
        bannerSeconds = bannerSeconds,
    )

private val UiThemeOptions = listOf("默认", "MIUIX")
private val ThemeModeOptions = listOf("跟随系统", "浅色", "深色")
private val FontPresetOptions = listOf("系统字体", "JAgent 字体")
private val FontScaleOptions = listOf("小", "标准", "大", "特大")
private val CornerScaleOptions = listOf("方正", "标准", "圆润")
private val AssistantStyleOptions = listOf("卡片", "扁平")
private val FlatPaddingOptions = listOf("紧凑", "标准", "宽松")
private val BubbleWidthOptions = listOf("窄", "标准", "宽")
private val TypewriterOptions = listOf("开", "关")
private val BannerSecondsOptions = listOf("5 秒", "10 秒", "30 秒", "不消失")
private val BannerSecondsValues = intArrayOf(5, 10, 30, 0)

@Composable
internal fun AppearanceSettingsPage(onBack: () -> Unit) {
    val initialStored = remember { Core.settings.peekOrDefault().toAppearanceSettingsSlice() }
    val stored by remember {
        Core.settings.flow.map { it.toAppearanceSettingsSlice() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialStored)
    val scope = rememberCoroutineScope()
    val onUiThemeSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(uiTheme = index) } } }
    val onGlassToggle: (Boolean) -> Unit = remember(scope) { { on -> scope.persist { it.copy(miuixGlass = on) } } }
    val onThemeModeSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(themeMode = index) } } }
    val onPaletteSelect: (Int) -> Unit = remember(scope) {
        { index ->
            val palette = AppearancePalette.entries[index]
            scope.persist { it.copy(paletteMode = palette.id) }
        }
    }
    val onFontPresetSelect: (Int) -> Unit = remember(scope) {
        { index ->
            val nextPreset = if (index == 0) {
                com.suixing.agent.data.FONT_PRESET_SYSTEM
            } else {
                com.suixing.agent.data.FONT_PRESET_JAGENT
            }
            scope.persist { it.copy(fontPreset = nextPreset) }
        }
    }
    val onFontScaleSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(fontScale = index) } } }
    val onCornerScaleSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(cornerScale = index) } } }
    val onAssistantStyleSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(assistantCard = index == 0) } } }
    val onFlatPaddingSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(flatPadding = index) } } }
    val onBubbleWidthSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(bubbleWidth = index) } } }
    val onTypewriterSelect: (Int) -> Unit = remember(scope) { { index -> scope.persist { it.copy(typewriter = index == 0) } } }
    val onBannerSecondsSelect: (Int) -> Unit = remember(scope) {
        { index -> scope.persist { it.copy(bannerSeconds = BannerSecondsValues[index]) } }
    }

    SettingsListScaffold(
        title = SettingsPage.APPEARANCE.title,
        onBack = onBack,
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(AppearanceListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = AppearanceListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "section-theme", contentType = "section-header") { SectionHeader("主题与配色", first = true) }
            item(key = "card-theme", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = AppearanceCardColumnModifier,
                        verticalArrangement = AppearanceCardColumnSpacing,
                    ) {
                        LabeledBlock(
                            label = "主题",
                            hint = "「默认」使用 Material 3 组件；「MIUIX」启用第三方 Miuix（HyperOS 风格）组件与图标，两者均支持下方配色与字体。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = UiThemeOptions,
                                selectedIndex = if (stored.uiTheme == UI_THEME_MIUIX) 1 else 0,
                                onSelect = onUiThemeSelect,
                            )
                        }
                        if (stored.uiTheme == UI_THEME_MIUIX) {
                            SuixingHorizontalDivider()
                            val glassSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                            SettingRow(
                                title = "玻璃效果",
                                subtitle = if (!glassSupported) "需要安卓 13 或更高版本" else null,
                                verticalPadding = 2.dp,
                                control = {
                                    SettingsSwitch(
                                        checked = glassSupported && stored.miuixGlass,
                                        onCheckedChange = onGlassToggle,
                                        enabled = glassSupported,
                                    )
                                },
                            )
                        }
                        SuixingHorizontalDivider()
                        LabeledBlock(label = "深浅模式", topPadding = 0.dp) {
                            SegmentedPill(
                                options = ThemeModeOptions,
                                selectedIndex = stored.themeMode.coerceIn(0, 2),
                                onSelect = onThemeModeSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        LabeledBlock(
                            label = "配色",
                            hint = "「跟随壁纸」需要安卓 12 以上，会改用系统动态取色；默认与 MIUIX 主题均同步生效，「MIUIX 默认」即官方 HyperOS 蓝白/纯黑配色。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = AppearancePalette.labels,
                                selectedIndex = AppearancePalette.fromId(stored.paletteMode).ordinal,
                                onSelect = onPaletteSelect,
                            )
                        }
                    }
                }
            }
            item(key = "section-typography", contentType = "section-header") { SectionHeader("文字与布局") }
            item(key = "card-typography", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = AppearanceCardColumnModifier,
                        verticalArrangement = AppearanceCardColumnSpacing,
                    ) {
                        LabeledBlock(
                            label = "字体",
                            hint = "「系统字体」使用系统默认无衬线体；「JAgent 字体」使用衬线正文字体（默认）。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = FontPresetOptions,
                                selectedIndex = if (stored.fontPreset == com.suixing.agent.data.FONT_PRESET_SYSTEM) 0 else 1,
                                onSelect = onFontPresetSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        LabeledBlock(label = "字号", hint = "正文字号，立即生效。", topPadding = 0.dp) {
                            SegmentedPill(
                                options = FontScaleOptions,
                                selectedIndex = stored.fontScale.coerceIn(0, 3),
                                onSelect = onFontScaleSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        LabeledBlock(label = "圆角", hint = "卡片、按钮与输入框的圆角大小。", topPadding = 0.dp) {
                            SegmentedPill(
                                options = CornerScaleOptions,
                                selectedIndex = stored.cornerScale.coerceIn(0, 2),
                                onSelect = onCornerScaleSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        // **助手回复的容器形态**（用户：「去除助手的卡片化设计，也就是不需要气泡，
                        // 保留头像以及助手名称」）。做成开关而不是直接换掉，是因为这是纯观感取舍：
                        // 卡片让每条回复自成一体，扁平让长对话更像一篇文章。
                        // 只影响助手行；用户消息保留自己的气泡。
                        LabeledBlock(
                            label = "助手回复样式",
                            hint = "「卡片」保留圆角、底色与描边；「扁平」只留头像和名称，正文直接铺在页面上。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = AssistantStyleOptions,
                                selectedIndex = if (stored.assistantCard) 0 else 1,
                                onSelect = onAssistantStyleSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        // 只对「扁平」样式生效：卡片模式下的左右留白来自卡片自己的内边距。
                        LabeledBlock(
                            label = "扁平正文留白",
                            hint = "「扁平」样式下正文的左右留白：2 / 6 / 10dp。列表本身还留 16dp，所以正文距屏幕边缘是 18 / 22 / 26dp。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = FlatPaddingOptions,
                                selectedIndex = stored.flatPadding.coerceIn(0, 2),
                                onSelect = onFlatPaddingSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        LabeledBlock(label = "气泡宽度", hint = "助手回复最多占屏幕的宽度比例。", topPadding = 0.dp) {
                            SegmentedPill(
                                options = BubbleWidthOptions,
                                selectedIndex = stored.bubbleWidth.coerceIn(0, 2),
                                onSelect = onBubbleWidthSelect,
                            )
                        }
                    }
                }
            }
            item(key = "section-motion", contentType = "section-header") { SectionHeader("动效与提示") }
            item(key = "card-motion", contentType = "card") {
                SuixingCard {
                    Column(
                        modifier = AppearanceCardColumnModifier,
                        verticalArrangement = AppearanceCardColumnSpacing,
                    ) {
                        LabeledBlock(
                            label = "打字机效果",
                            hint = "正在生成的正文与思考逐字显示；关掉则一收到就整块出现。已结束的回答不受影响。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = TypewriterOptions,
                                selectedIndex = if (stored.typewriter) 0 else 1,
                                onSelect = onTypewriterSelect,
                            )
                        }
                        SuixingHorizontalDivider()
                        // 思考块与「看到什么」的六项搬到了「对话配置」页：它们是对话内容的显示方式，不是
                        // 主题/排版。字段与存储没动。
                        LabeledBlock(
                            label = "提示条自动消失",
                            hint = "屏幕上方那条提示（例如连接中断）几秒后自己消失；「不消失」只能手点 × 关掉。" +
                                "回答卡片里的原因不受这里影响。",
                            topPadding = 0.dp,
                        ) {
                            SegmentedPill(
                                options = BannerSecondsOptions,
                                selectedIndex = when (stored.bannerSeconds) {
                                    5 -> 0
                                    30 -> 2
                                    0 -> 3
                                    else -> 1
                                },
                                onSelect = onBannerSecondsSelect,
                            )
                        }
                    }
                }
            }
            item(key = "reset-appearance", contentType = "action") {
                val resetAppearance = remember(scope) {
                    {
                        val defaults = AppSettings()
                        scope.persist {
                            it.copy(
                                uiTheme = defaults.uiTheme,
                                miuixGlass = defaults.miuixGlass,
                                themeMode = defaults.themeMode,
                                paletteMode = defaults.paletteMode,
                                fontPreset = defaults.fontPreset,
                                fontScale = defaults.fontScale,
                                bubbleWidth = defaults.bubbleWidth,
                                assistantCard = defaults.assistantCard,
                                cornerScale = defaults.cornerScale,
                                // 只重置此页管理的外观参数；边缘光由 UI自动化页管理。
                                bannerSeconds = defaults.bannerSeconds,
                                typewriter = defaults.typewriter,
                            )
                        }
                    }
                }
                SuixingOutlinedButton(
                    onClick = resetAppearance,
                    modifier = AppearanceResetButtonModifier,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
                        contentDescription = null,
                        modifier = AppearanceResetIconModifier,
                    )
                    Spacer(AppearanceResetIconGapModifier)
                    Text("恢复默认外观", style = SettingsStyle.metadata)
                }
            }
        }
    }
}

private val AppearanceListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val AppearanceListSpacing = Arrangement.spacedBy(10.dp)
private val AppearanceCardColumnModifier = Modifier.fillMaxWidth()
private val AppearanceCardColumnSpacing = Arrangement.spacedBy(14.dp)
private val AppearanceResetButtonModifier = Modifier.fillMaxWidth().heightIn(min = SettingsStyle.ControlHeight)
private val AppearanceResetIconModifier = Modifier.size(16.dp)
private val AppearanceResetIconGapModifier = Modifier.width(6.dp)

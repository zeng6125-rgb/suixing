package com.suixing.agent.ui.theme

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.suixing.agent.ui.components.MiuixOverlayHost

/**
 * Whether the *effective* scheme is dark. Screens need this for the few colours
 * that are not Material roles (status tones), and reading the system setting
 * directly would be wrong when the user forces light or dark in settings.
 */
val LocalDarkTheme = staticCompositionLocalOf { false }

/**
 * 用户气泡的底色。默认 null ⇒ 用 Material 的 `primaryContainer`，也就是JAgent / 壁纸 /
 * 跟随壁纸、MIUIX 默认与深色 Claude 的原样。只有 Claude 浅色单独给一个暖米色（用户给的截图色
 * `#EAE4D5`），因为 `primaryContainer` 同时被模型 chip、助手选中态等 5 处复用，
 * 改那个槽位会把它们一起带走。
 */
val LocalUserBubbleColor = staticCompositionLocalOf<Color?> { null }

/** Optional sidebar surface when a palette distinguishes the sidebar from input controls. */
val LocalDrawerSurfaceColor = staticCompositionLocalOf<Color?> { null }
internal val LocalMiuixGlass = staticCompositionLocalOf { false }

@Immutable
internal data class WallpaperPaletteKey(
    val darkTheme: Boolean,
    val accent1: Int,
    val accent2: Int,
    val accent3: Int,
    val neutral1: Int,
    val neutral2: Int,
)

private object WallpaperSchemeCache {
    const val LIMIT = 4
    val lock = Any()
    val entries = ArrayList<Pair<WallpaperPaletteKey, ColorScheme>>(LIMIT)
}

internal fun resolveCachedWallpaperScheme(
    key: WallpaperPaletteKey,
    build: () -> ColorScheme,
): ColorScheme {
    synchronized(WallpaperSchemeCache.lock) {
        for (i in WallpaperSchemeCache.entries.indices) {
            val entry = WallpaperSchemeCache.entries[i]
            if (entry.first == key) return entry.second
        }
    }
    val built = build()
    synchronized(WallpaperSchemeCache.lock) {
        for (i in WallpaperSchemeCache.entries.indices) {
            val entry = WallpaperSchemeCache.entries[i]
            if (entry.first == key) return entry.second
        }
        if (WallpaperSchemeCache.entries.size >= WallpaperSchemeCache.LIMIT) {
            WallpaperSchemeCache.entries.removeAt(0)
        }
        WallpaperSchemeCache.entries.add(key to built)
    }
    return built
}

@RequiresApi(Build.VERSION_CODES.S)
private fun readWallpaperPaletteKey(context: Context, darkTheme: Boolean): WallpaperPaletteKey? =
    runCatching {
        val res = context.resources
        val theme = context.theme
        WallpaperPaletteKey(
            darkTheme = darkTheme,
            accent1 = res.getColor(android.R.color.system_accent1_500, theme),
            accent2 = res.getColor(android.R.color.system_accent2_500, theme),
            accent3 = res.getColor(android.R.color.system_accent3_500, theme),
            neutral1 = res.getColor(android.R.color.system_neutral1_500, theme),
            neutral2 = res.getColor(android.R.color.system_neutral2_500, theme),
        )
    }.getOrNull()

@Composable
fun SuixingTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    uiTheme: Int = UI_THEME_DEFAULT,
    paletteMode: Int = 2,
    fontPreset: Int = com.suixing.agent.data.FONT_PRESET_JAGENT,
    fontScale: Int = 1,
    cornerScale: Int = 1,
    miuixGlass: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    // **配色方案要记住**（性能审计 P0.1）：ColorScheme 有约 50 个 Color，重建一次不便宜；
    // 同一函数里的 `typography`/`shapes` 都 remember 了，只有 scheme 每次重组都重算 ——
    // 而外壳（MainActivity）每次写设置都会重组一次，等于每次改设置都重建整份配色。
    // 仅在使用动态壁纸配色时读取 `LocalConfiguration.current`，避免静态配色因旋转/输入法等配置变化重建整套色板与 Miuix Controller。
    val useMiuix = uiTheme == UI_THEME_MIUIX
    val useGlass = useMiuix && miuixGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val palette = AppearancePalette.fromId(paletteMode)
    val useWallpaperScheme = palette == AppearancePalette.WALLPAPER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val wallpaperConfig = if (useWallpaperScheme) LocalConfiguration.current else null
    val wallpaperKey = if (useWallpaperScheme) {
        remember(context, darkTheme, wallpaperConfig) {
            readWallpaperPaletteKey(context, darkTheme)
        }
    } else {
        null
    }
    val scheme = remember(
        if (useWallpaperScheme && wallpaperKey == null) context else null,
        if (useWallpaperScheme && wallpaperKey == null) wallpaperConfig else null,
        wallpaperKey,
        darkTheme,
        palette,
    ) {
        if (useWallpaperScheme) {
            if (wallpaperKey != null) {
                resolveCachedWallpaperScheme(wallpaperKey) {
                    if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                }
            } else {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }
        } else {
            resolvedScheme(uiTheme, palette.id, darkTheme)
        }
    }
    // Rebuilding the ramp is cheap but not free, and a tier only moves in settings,
    // so the two of them are keyed on the setting instead of running every recomposition.
    val useSerif = fontPreset != com.suixing.agent.data.FONT_PRESET_SYSTEM
    val typography = remember(fontScale, useSerif) { suixingTypography(fontScale, serif = useSerif) }
    val shapes = remember(cornerScale) { suixingShapes(cornerScale) }
    // **选中高亮必须自己给**（用户：「有些地方长按复制没有底色，看不出选了哪儿」）：
    // 全项目此前没有设置 `LocalTextSelectionColors`，用的是 Compose 默认值 ——
    // 它由 primary 派生、透明度很低，浅色画布上几乎看不见。
    val selectionColors = remember(scheme.primary) {
        androidx.compose.foundation.text.selection.TextSelectionColors(
            handleColor = scheme.primary,
            backgroundColor = scheme.primary.copy(alpha = 0.32f),
        )
    }
    val nativeMiuixPalette = palette == AppearancePalette.MIUIX
    val miuixWrapper: @Composable (@Composable () -> Unit) -> Unit = remember(
        if (nativeMiuixPalette) null else scheme,
        darkTheme,
        fontScale,
        useSerif,
        nativeMiuixPalette,
        useGlass,
    ) {
        { inner ->
            MiuixPaletteContainer(
                scheme = scheme,
                darkTheme = darkTheme,
                fontScale = fontScale,
                serif = useSerif,
                nativeMiuixPalette = nativeMiuixPalette,
                content = {
                    MiuixOverlayHost(useGlass = useGlass, content = inner)
                },
            )
        }
    }
    CompositionLocalProvider(
        LocalDarkTheme provides darkTheme,
        LocalUseMiuix provides useMiuix,
        LocalMiuixGlass provides useGlass,
        LocalMiuixCornerScale provides cornerScale,
        LocalUserBubbleColor provides palette.userBubbleColor(darkTheme),
        LocalDrawerSurfaceColor provides palette.drawerSurfaceColor(darkTheme),
        androidx.compose.foundation.text.selection.LocalTextSelectionColors provides selectionColors,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = typography,
            shapes = shapes,
        ) {
            ThemeModeHost(
                useMiuix = useMiuix,
                miuixWrapper = miuixWrapper,
                content = content,
            )
        }
    }
}

/**
 * Keep the wrapped app/navigation subtree mounted when switching between Default and MIUIX themes;
 * moving directly across an if/else branch disposes `SuixingApp()` and resets `NavHost` back to chat.
 */
@Composable
internal fun ThemeModeHost(
    useMiuix: Boolean,
    miuixWrapper: @Composable (@Composable () -> Unit) -> Unit,
    content: @Composable () -> Unit,
) {
    val sharedContent = remember {
        movableContentOf<@Composable () -> Unit> { body -> body() }
    }
    if (useMiuix) {
        miuixWrapper { sharedContent(content) }
    } else {
        sharedContent(content)
    }
}

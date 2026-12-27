package com.suixing.agent.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import com.suixing.agent.R
import com.suixing.agent.ui.theme.LocalUseMiuix
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Background
import top.yukonga.miuix.kmp.icon.symbol.Backup
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Contacts
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.Help
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Mic
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.MoveFile
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Pin
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Report
import top.yukonga.miuix.kmp.icon.symbol.ScreenMirroring
import top.yukonga.miuix.kmp.icon.symbol.SelectAll
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Show
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.icon.symbol.Unpin
import top.yukonga.miuix.kmp.icon.symbol.ZoomOut
import top.yukonga.miuix.kmp.symbol.toImageVector

private fun ImageVector.Builder.appendVectorGroup(group: VectorGroup) {
    addGroup(
        name = group.name,
        rotate = group.rotation,
        pivotX = group.pivotX,
        pivotY = group.pivotY,
        scaleX = group.scaleX,
        scaleY = group.scaleY,
        translationX = group.translationX,
        translationY = group.translationY,
        clipPathData = group.clipPathData,
    )
    for (node in group) {
        when (node) {
            is VectorGroup -> appendVectorGroup(node)
            is VectorPath -> addPath(
                pathData = node.pathData,
                pathFillType = node.pathFillType,
                name = node.name,
                fill = node.fill,
                fillAlpha = node.fillAlpha,
                stroke = node.stroke,
                strokeAlpha = node.strokeAlpha,
                strokeLineWidth = node.strokeLineWidth,
                strokeLineCap = node.strokeLineCap,
                strokeLineJoin = node.strokeLineJoin,
                strokeLineMiter = node.strokeLineMiter,
                trimPathStart = node.trimPathStart,
                trimPathEnd = node.trimPathEnd,
                trimPathOffset = node.trimPathOffset,
            )
        }
    }
    clearGroup()
}

private fun transformedMiuixVector(
    source: ImageVector,
    suffix: String,
    degrees: Float = 0f,
    scale: Float = 1f,
    shiftFractionX: Float = 0f,
    shiftFractionY: Float = 0f,
): ImageVector = ImageVector.Builder(
    name = "${source.name}.$suffix",
    defaultWidth = source.defaultWidth,
    defaultHeight = source.defaultHeight,
    viewportWidth = source.viewportWidth,
    viewportHeight = source.viewportHeight,
    tintColor = source.tintColor,
    tintBlendMode = source.tintBlendMode,
    autoMirror = source.autoMirror,
).apply {
    addGroup(
        rotate = degrees,
        pivotX = source.viewportWidth / 2f,
        pivotY = source.viewportHeight / 2f,
        scaleX = scale,
        scaleY = scale,
        translationX = source.viewportWidth * shiftFractionX,
        translationY = source.viewportHeight * shiftFractionY,
    )
    appendVectorGroup(source.root)
    clearGroup()
}.build()

private object MiuixSymbolVectors {
    val Add: ImageVector by lazy { MiuixIcons.Symbol.Add.toImageVector() }
    val Back: ImageVector by lazy { MiuixIcons.Symbol.Back.toImageVector() }
    val Background: ImageVector by lazy { MiuixIcons.Symbol.Background.toImageVector() }
    val Backup: ImageVector by lazy { MiuixIcons.Symbol.Backup.toImageVector() }
    val ChevronBackward: ImageVector by lazy { MiuixIcons.Symbol.ChevronBackward.toImageVector() }
    val ChevronForward: ImageVector by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector() }
    val Close: ImageVector by lazy { MiuixIcons.Symbol.Close1.toImageVector() }
    val Contacts: ImageVector by lazy { MiuixIcons.Symbol.Contacts.toImageVector() }
    val Copy: ImageVector by lazy { MiuixIcons.Symbol.Copy.toImageVector() }
    val Delete: ImageVector by lazy { MiuixIcons.Symbol.Delete.toImageVector() }
    val Download: ImageVector by lazy { MiuixIcons.Symbol.Download.toImageVector() }
    val Edit: ImageVector by lazy { MiuixIcons.Symbol.Edit.toImageVector() }
    val File: ImageVector by lazy { MiuixIcons.Symbol.File.toImageVector() }
    val Folder: ImageVector by lazy { MiuixIcons.Symbol.Folder.toImageVector() }
    val Help: ImageVector by lazy { MiuixIcons.Symbol.Help.toImageVector() }
    val Hide: ImageVector by lazy { MiuixIcons.Symbol.Hide.toImageVector() }
    val Image: ImageVector by lazy { MiuixIcons.Symbol.Image.toImageVector() }
    val Info: ImageVector by lazy { MiuixIcons.Symbol.Info.toImageVector() }
    val Mic: ImageVector by lazy { MiuixIcons.Symbol.Mic.toImageVector() }
    val More: ImageVector by lazy { MiuixIcons.Symbol.More.toImageVector() }
    val MoveFile: ImageVector by lazy { MiuixIcons.Symbol.MoveFile.toImageVector() }
    val Music: ImageVector by lazy { MiuixIcons.Symbol.Music1.toImageVector() }
    val Notes: ImageVector by lazy { MiuixIcons.Symbol.Notes.toImageVector() }
    val Ok: ImageVector by lazy { MiuixIcons.Symbol.Ok.toImageVector() }
    val Pin: ImageVector by lazy { MiuixIcons.Symbol.Pin.toImageVector() }
    val Refresh: ImageVector by lazy { MiuixIcons.Symbol.Refresh.toImageVector() }
    val Report: ImageVector by lazy { MiuixIcons.Symbol.Report.toImageVector() }
    val ScreenMirroring: ImageVector by lazy { MiuixIcons.Symbol.ScreenMirroring.toImageVector() }
    val SelectAll: ImageVector by lazy { MiuixIcons.Symbol.SelectAll.toImageVector() }
    val Send: ImageVector by lazy { MiuixIcons.Symbol.Send.toImageVector() }
    val Settings: ImageVector by lazy { MiuixIcons.Symbol.Settings.toImageVector() }
    val Show: ImageVector by lazy { MiuixIcons.Symbol.Show.toImageVector() }
    val Tune: ImageVector by lazy { MiuixIcons.Symbol.Tune.toImageVector() }
    val Unpin: ImageVector by lazy { MiuixIcons.Symbol.Unpin.toImageVector() }
    val ZoomOut: ImageVector by lazy { MiuixIcons.Symbol.ZoomOut.toImageVector() }
}

private val miuixChevronDown: ImageVector by lazy {
    transformedMiuixVector(MiuixSymbolVectors.ChevronForward, "Down", degrees = 90f)
}
private val miuixChevronUp: ImageVector by lazy {
    transformedMiuixVector(MiuixSymbolVectors.ChevronForward, "Up", degrees = -90f)
}
private val miuixCenteredSend: ImageVector by lazy {
    // MiuixIcons.Symbol.Send 虽外框接近居中，但箭头右侧实体像素质心偏右约 2dp、最小包围圆偏右上，
    // 在 40dp 圆形实底按钮内采用 (-1.05dp X, +0.15dp Y) 轻度左移以平衡视觉重心且不挤占左边缘。
    transformedMiuixVector(
        MiuixSymbolVectors.Send,
        "Centered",
        scale = 0.94f,
        shiftFractionX = -1.05f / 24f,
        shiftFractionY = 0.15f / 24f,
    )
}

internal object MiuixExtraIcons {
    val Create: ImageVector get() = MiuixSymbolVectors.Edit
    val Send: ImageVector get() = miuixCenteredSend
    val Pin: ImageVector get() = MiuixSymbolVectors.Pin
    val Unpin: ImageVector get() = MiuixSymbolVectors.Unpin
    val More: ImageVector get() = MiuixSymbolVectors.More
}

/**
 * 主题感知的图标解析：
 * - 非 MIUIX 主题下直接走 `ImageVector.vectorResource` / `painterResource`，保持原有 Lucide 矢量与单测兼容；
 * - MIUIX 主题（[LocalUseMiuix] == true）下使用官方 `MiuixIcons.Symbol` 与同笔触/同圆角的
 *   [MiuixHyperIcons]（全套统一 HyperOS 线条与光学校正居中），不再混入细线 Lucide 矢量。
 */
@Composable
internal fun suixingIcon(@DrawableRes resId: Int): ImageVector =
    if (LocalUseMiuix.current) {
        miuixVectorFor(resId) ?: ImageVector.vectorResource(resId)
    } else {
        ImageVector.vectorResource(resId)
    }

@Composable
internal fun suixingIconPainter(@DrawableRes resId: Int): Painter =
    if (LocalUseMiuix.current) {
        miuixVectorFor(resId)?.let { rememberVectorPainter(it) } ?: painterResource(resId)
    } else {
        painterResource(resId)
    }

@Composable
internal fun suixingVector(
    @DrawableRes defaultResId: Int,
    miuix: ImageVector,
): ImageVector =
    if (LocalUseMiuix.current) miuix else ImageVector.vectorResource(defaultResId)

@Composable
internal fun suixingPainter(
    @DrawableRes defaultResId: Int,
    miuix: ImageVector,
): Painter =
    if (LocalUseMiuix.current) rememberVectorPainter(miuix) else painterResource(defaultResId)

internal fun miuixVectorFor(@DrawableRes resId: Int): ImageVector? = when (resId) {
    R.drawable.ic_arrow_down -> MiuixHyperIcons.ArrowDown
    R.drawable.ic_arrow_left -> MiuixSymbolVectors.Back
    R.drawable.ic_arrow_up -> MiuixHyperIcons.ArrowUp
    R.drawable.ic_badge_check -> MiuixHyperIcons.BadgeCheck
    R.drawable.ic_book_open -> MiuixHyperIcons.BookOpen
    R.drawable.ic_bot -> MiuixHyperIcons.Bot
    R.drawable.ic_brain -> MiuixHyperIcons.Brain
    R.drawable.ic_camera -> MiuixHyperIcons.Camera
    R.drawable.ic_chart_column -> MiuixHyperIcons.ChartColumn
    R.drawable.ic_check -> MiuixSymbolVectors.Ok
    R.drawable.ic_chevron_down -> miuixChevronDown
    R.drawable.ic_chevron_left -> MiuixSymbolVectors.ChevronBackward
    R.drawable.ic_chevron_right -> MiuixSymbolVectors.ChevronForward
    R.drawable.ic_chevron_up -> miuixChevronUp
    R.drawable.ic_circle -> MiuixHyperIcons.Circle
    R.drawable.ic_circle_alert -> MiuixHyperIcons.CircleAlert
    R.drawable.ic_circle_check -> MiuixHyperIcons.CircleCheck
    R.drawable.ic_circle_question_mark -> MiuixSymbolVectors.Help
    R.drawable.ic_clock -> MiuixHyperIcons.Clock
    R.drawable.ic_compass -> MiuixHyperIcons.Compass
    R.drawable.ic_compose -> MiuixSymbolVectors.Edit
    R.drawable.ic_copy -> MiuixSymbolVectors.Copy
    R.drawable.ic_cpu -> MiuixHyperIcons.Cpu
    R.drawable.ic_database -> MiuixSymbolVectors.Backup
    R.drawable.ic_download -> MiuixSymbolVectors.Download
    R.drawable.ic_eye -> MiuixSymbolVectors.Show
    R.drawable.ic_eye_off -> MiuixSymbolVectors.Hide
    R.drawable.ic_file -> MiuixSymbolVectors.File
    R.drawable.ic_file_archive -> MiuixSymbolVectors.MoveFile
    R.drawable.ic_file_code -> MiuixHyperIcons.FileCode
    R.drawable.ic_file_text -> MiuixSymbolVectors.Notes
    R.drawable.ic_film -> MiuixHyperIcons.Film
    R.drawable.ic_folder -> MiuixSymbolVectors.Folder
    R.drawable.ic_folder_cog -> MiuixHyperIcons.FolderCog
    R.drawable.ic_folder_open -> MiuixHyperIcons.FolderOpen
    R.drawable.ic_globe -> MiuixHyperIcons.Globe
    R.drawable.ic_id_card -> MiuixSymbolVectors.Contacts
    R.drawable.ic_image -> MiuixSymbolVectors.Image
    R.drawable.ic_info -> MiuixSymbolVectors.Info
    R.drawable.ic_keyboard -> MiuixHyperIcons.Keyboard
    R.drawable.ic_list_checks -> MiuixSymbolVectors.SelectAll
    R.drawable.ic_menu_soft -> MiuixHyperIcons.MenuSoft
    R.drawable.ic_mic -> MiuixSymbolVectors.Mic
    R.drawable.ic_minimize_2 -> MiuixSymbolVectors.ZoomOut
    R.drawable.ic_more_vertical -> MiuixSymbolVectors.More
    R.drawable.ic_music -> MiuixSymbolVectors.Music
    R.drawable.ic_palette -> MiuixSymbolVectors.Background
    R.drawable.ic_picture_in_picture_2 -> MiuixSymbolVectors.ScreenMirroring
    R.drawable.ic_plus -> MiuixSymbolVectors.Add
    R.drawable.ic_pointer -> MiuixHyperIcons.Pointer
    R.drawable.ic_rotate_cw -> MiuixSymbolVectors.Refresh
    R.drawable.ic_server -> MiuixHyperIcons.Server
    R.drawable.ic_settings -> MiuixSymbolVectors.Settings
    R.drawable.ic_shield_alert -> MiuixSymbolVectors.Report
    R.drawable.ic_shield_user -> MiuixHyperIcons.ShieldUser
    R.drawable.ic_sliders_horizontal -> MiuixSymbolVectors.Tune
    R.drawable.ic_square_pen -> MiuixSymbolVectors.Edit
    R.drawable.ic_star -> MiuixHyperIcons.Star
    R.drawable.ic_stat_spark -> MiuixHyperIcons.SparkFilled
    R.drawable.ic_stop_filled -> MiuixHyperIcons.StopFilled
    R.drawable.ic_terminal -> MiuixHyperIcons.Terminal
    R.drawable.ic_trash -> MiuixSymbolVectors.Delete
    R.drawable.ic_wrench -> MiuixHyperIcons.Wrench
    R.drawable.ic_x -> MiuixSymbolVectors.Close
    else -> null
}

/**
 * Pre-builds lazily constructed MIUIX overlay/menu vectors off the main thread during post-startup
 * maintenance so opening the first action menu, model sheet, or dialog never parses paths on Frame 1.
 */
internal fun warmOverlayIcons() {
    MiuixSymbolVectors.Add
    MiuixSymbolVectors.Back
    MiuixSymbolVectors.Backup
    MiuixSymbolVectors.ChevronBackward
    MiuixSymbolVectors.ChevronForward
    MiuixSymbolVectors.Close
    MiuixSymbolVectors.Copy
    MiuixSymbolVectors.Delete
    MiuixSymbolVectors.Download
    MiuixSymbolVectors.Edit
    MiuixSymbolVectors.File
    MiuixSymbolVectors.Folder
    MiuixSymbolVectors.Help
    MiuixSymbolVectors.Image
    MiuixSymbolVectors.Info
    MiuixSymbolVectors.More
    MiuixSymbolVectors.Notes
    MiuixSymbolVectors.Ok
    MiuixSymbolVectors.Pin
    MiuixSymbolVectors.Refresh
    MiuixSymbolVectors.Report
    MiuixSymbolVectors.SelectAll
    MiuixSymbolVectors.Settings
    MiuixSymbolVectors.Unpin
    MiuixSymbolVectors.ZoomOut
    miuixChevronDown
    miuixChevronUp
    MiuixHyperIcons.Bot
    MiuixHyperIcons.Camera
    MiuixHyperIcons.ChartColumn
    MiuixHyperIcons.CircleCheck
    MiuixHyperIcons.Clock
    MiuixHyperIcons.Compass
    MiuixHyperIcons.FolderOpen
    MiuixHyperIcons.Globe
    MiuixHyperIcons.ShieldUser
    MiuixHyperIcons.Terminal
    MiuixHyperIcons.Wrench
}

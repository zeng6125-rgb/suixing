package com.suixing.agent.service

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SweepGradient
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.suixing.agent.MainActivity
import com.suixing.agent.core.Core
import com.suixing.agent.tools.NativeShellInspect
import com.suixing.agent.ui.theme.AppearancePalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 触摸特效的全部可调参数与几条纯策略函数（尺寸、时长、光环档位、边缘光阈值）。
 * 从 TouchFx 搬出来：它们只描述「多大、多久、多亮」，不碰窗口与状态。
 */

/**
 * dp, not px: the effects sit next to touches, which the system reports in px, but their sizes
 * belong to the panel's own scale. These were raw pixels — a 96px ring is 48dp on a 2x phone and
 * 24dp on a 4x one — so the same gesture read as a different gesture from one device to the next.
 */
internal const val FX_RING_MAX_RADIUS_DP = 32f
internal const val FX_RING_HOLD_RADIUS_DP = 8f
internal const val FX_RING_DURATION_MS = 260L
internal const val FX_LONG_PRESS_HOLD_MS = 600L
internal const val FX_SWIPE_DURATION_MS = 320L
/**
 * 边缘光此刻该不该亮（纯函数，便于单测）。
 *
 * 两条门：
 *  1. **总开关** [masterOn] —— 关掉就一律不显示（用户：「关了之后一律不显示」）。
 *  2. **前台开关** [showInForeground] —— 关掉时，JAgent自己在前台就不亮（后台照常亮）。
 *
 * 第二个开关**不独立**：总开关为 false 时，它无论怎么设都不亮。
 */
internal fun edgeLightVisible(
    masterOn: Boolean,
    showInForeground: Boolean,
    inForeground: Boolean,
): Boolean = masterOn && (showInForeground || !inForeground)

/** Untouchable fallback windows share an opacity budget; touchable controls stay opaque. */
internal fun feedbackOverlayAlpha(host: Context, accessibility: Boolean, touchable: Boolean = false): Float {
    if (touchable || accessibility || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 1f
    val maximum = host.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.8f
    return floor((1f - sqrt(1f - maximum)) * 100f) / 100f
}

internal const val FX_EDGE_DURATION_MS = 350L

/**
 * A gesture lasts a fraction of a second, so without this a burst of taps leaves the edge
 * lit continuously and the flash stops meaning "something just happened".
 */
internal const val FX_EDGE_THROTTLE_MS = 800L

// 边缘光的墨色不再写死旧墨绿：由 TouchFx 按当前配色刷新。文件级字段是因为绘制它的
// FxView 是另一个类，读不到 object TouchFx 的私有成员。
internal const val FX_COLOR_BRAND_FALLBACK = 0xFF1F6B4C.toInt()
@Volatile
internal var fxBrandColor = FX_COLOR_BRAND_FALLBACK
internal const val FX_RING_STROKE_DP = 2f
internal const val FX_TRAIL_STROKE_DP = 1.5f

/**
 * The edge light is a halo that fades inward, and these are its numbers — Operit's, which is the
 * app the user pointed at.
 *
 * It used to be a stroke: one line of a fixed width laid around the screen. A stroke is a rule
 * drawn on the panel, and that is how it read (「像一个框」). What the user asked for is light
 * coming off the edge, so the band is filled from the screen's own edge inward over
 * [FX_HALO_WIDTH_FRACTION] of the short side, in [FX_HALO_BANDS] steps whose alpha follows
 * `(1 - t)^FX_HALO_FALLOFF`: brightest at the edge, gone by the time the fade ends.
 *
 * [FX_HALO_BANDS] is the one number to touch by eye. 72 is what Operit uses and 16 is the cheap
 * end of the same curve, so if the steps read as rings rather than as a fade, raise it.
 */
internal const val FX_HALO_WIDTH_FRACTION = 0.06f
internal const val FX_HALO_BANDS = 16
internal const val FX_HALO_FALLOFF = 1.1f
// Each band's falloff is constant; only the overall alpha changes during drawing.
internal val FX_HALO_LEVELS = FloatArray(FX_HALO_BANDS) { band ->
    (1f - band / FX_HALO_BANDS.toFloat()).pow(FX_HALO_FALLOFF)
}

/**
 * Ceiling for the band above, in dp.
 *
 * The fraction alone scales with the short side, which is right on a phone and wrong on anything
 * wider: a tablet's short side hands the band a width no phone ever showed, and the light stops
 * reading as a glow and starts reading as a bar. The cap is the widest band worth drawing.
 */
internal const val FX_HALO_MAX_WIDTH_DP = 24f

/**
 * 彩虹环的颜色：绕屏幕中心一圈的角度渐变，**首尾同色**，所以 0° 那里没有接缝。
 *
 * 天蓝 → 紫 → 玫瑰 → 金 → 薄荷 → 水青 → 天蓝，六段等分。
 * 颜色不透明，亮度由 `Paint.alpha` 调（shader 的输出会被 paint 的 alpha 调制，所以呼吸与闪光
 * 的 alpha 仍然有效）。
 */
internal val FX_RAINBOW = intArrayOf(
    0xFF56A8FF.toInt(),
    0xFFAC7BFA.toInt(),
    0xFFFF71B0.toInt(),
    0xFFFFC264.toInt(),
    0xFF54DBA5.toInt(),
    0xFF46D9E6.toInt(),
    0xFF56A8FF.toInt(),
)

/**
 * 色相转一圈的时间为 6s。
 *
 * 取模之后再算角度，避免开机时间增长后的 float 精度损失。
 */
internal const val FX_HUE_PERIOD_MS = 6000L

/** A slow, shallow breath keeps an active operation visibly lit through the whole cycle. */
internal const val FX_BREATH_PERIOD_MS = 4800L

/** Active brightness breathes between 94% and 100%, then eases to zero when the run ends. */
internal const val FX_ALPHA_HOT = 1f
internal const val FX_BREATH_DEPTH = 0.06f

/**
 * 边缘光的语义（v3，会话制）：**亮 = 一次 UI 控制会话还活着**。
 *
 * 会话由任意 UI 操作（含读屏）开启/续期；**非 UI 工具开始 = 显式结束会话**（灯灭）；整轮 run
 * 结束也收尾。这一版取代了 v2 的「全亮 / 暗呼吸」两档 + 3 秒静默：两档让控制序列每 3 秒降一档
 * （看着像中断），而「驱动过手机且 run 没结束就挂暗光」让灯在 agent 转去跑 shell / 思考的几分钟里
 * 一直亮（用户报的「一直显示」）。会话制下：控制就亮、不控制就灭、一轮控制内不中断 —— 与 Operit
 * 把光绑在「接管会话」生命周期上的思路一致（它是模式状态机加/移除光窗口，我们用会话 latch）。
 *
 * 桥接窗 [EPISODE_QUIET_MS] 只用来划日志里的回合边界（真机实测 UI→UI 间隔 p50=18.9s、
 * 最长 191.7s —— 任何超时窗都追不上这条长尾，所以它**不再决定灯亮不亮**，见 [apply]）。
 */
internal const val EPISODE_QUIET_MS = 20000L

/** 开启/续期回合的工具（仅包含真实驱动屏幕的控制工具，读屏不计入自动返回）。 */
internal val FX_UI_EPISODE_TOOLS = setOf(
    "ui_tap", "ui_long_press", "ui_swipe", "ui_click_text",
    "ui_type", "ui_type_into", "ui_key",
    "open_app", "app_action",
)

internal const val FX_INPUT_COMMAND =
    """input(?:\s+(?:keyboard|dpad|gamepad|touchscreen|mouse|stylus|trackball|touchpad|touchnavigation|joystick|rotaryencoder))?"""

private val FX_SHELL_UI_RE by lazy {
    Regex(
        """(?:$FX_INPUT_COMMAND(?:\s+-d\s+(-?\d+))?\s+(?:tap|swipe|text|keyevent|longpress|draganddrop|drag|roll)(?=\s|$)|am\s+start(?:-activity)?(?=\s|$)(.*)|monkey(?=\s|$)(.*))""",
    )
}
private val FX_LOCAL_PREFIX by lazy {
    Regex("""(?:(?:[A-Za-z_]\w*=(?:'[^']*'|"[^"]*"|\S+)|then|do|else|elif|exec|command|env|nohup|if|while|until|!)\s+)*+(?:/\S*/)?""")
}
private const val FX_LOCAL_SHELL = """(?:ba)?sh(?:\s+--(?:noprofile|norc))*"""
private val FX_SHELL_WRAPPER by lazy { Regex("""(?:su(?:\s+(?:\d+|root))?|$FX_LOCAL_SHELL)\s+-[a-z]*c\s+""") }
private val FX_SHELL_NOEXEC by lazy {
    Regex("""$FX_LOCAL_SHELL(?:\s+-[a-zA-Z]+)*\s+-(?:[a-zA-Z]*n[a-zA-Z]*|o\s+noexec)(?=\s|<|$)""")
}
private val FX_LOCAL_SHELL_HEAD by lazy { Regex("""(?:su|sh|bash)(?=\s|$)""") }
private val FX_AM_DISPLAY_RE by lazy { Regex("""(?:^|\s)--display\s+(-?\d+)\b""") }
private val FX_MONKEY_DISPLAY_RE by lazy { Regex("""(?:^|\s)--display-id\s+(-?\d+)\b""") }
private val FX_MONKEY_PACKAGE_RE by lazy { Regex("""(?:^|\s)-p\s+\S+""") }

internal fun shellToolDrivesUi(tool: String, detail: String?): Boolean {
    if ((tool != "run_shell" && tool != "bash") || detail == null) return false
    if (NativeShellInspect.drivesUi(detail) == false) return false
    return shellToolDrivesUiKotlin(detail)
}

internal fun shellToolDrivesUiKotlin(detail: String): Boolean = localScreenCommands(detail) != null

// 原生扫描先筛关键词。只把本机执行的命令交给浮层和触点绘制，排除 adb shell 参数、heredoc 与注释文本。
internal fun localScreenCommands(detail: String, depth: Int = 0): String? {
    var first: String? = null
    var combined: StringBuilder? = null
    var start = 0
    var quote: Char? = null
    var i = 0
    var lineHasLocalShell = false
    var pendingHeredocs: ArrayDeque<Pair<String, Boolean>>? = null

    fun appendMatch(cmd: String) {
        if (first == null) first = cmd
        else combined = (combined ?: StringBuilder(first)).append(';').append(cmd)
    }

    fun inspectSegment(raw: String) {
        val segment = raw.trim()
        if (segment.isEmpty()) return
        val head = FX_LOCAL_PREFIX.matchAt(segment, 0)?.value?.length ?: 0
        if (FX_SHELL_NOEXEC.matchesAt(segment, head)) return
        val wrapper = FX_SHELL_WRAPPER.matchAt(segment, head)
        if (wrapper != null) {
            if (depth < 3) {
                val inner = unwrapShellArg(segment.substring(wrapper.range.last + 1))
                localScreenCommands(inner, depth + 1)?.let(::appendMatch)
            }
            return
        }
        val cmd = segment.substring(head)
        if (FX_LOCAL_SHELL_HEAD.matchAt(cmd, 0) != null) lineHasLocalShell = true
        mainScreenAction(cmd)?.let(::appendMatch)
    }

    fun skipPendingHeredocs(afterNewline: Int): Int {
        val queue = pendingHeredocs
        if (queue == null || queue.isEmpty()) return afterNewline
        val shouldSkip = !lineHasLocalShell
        if (!shouldSkip) {
            queue.clear()
            return afterNewline
        }
        var cursor = afterNewline
        while (queue.isNotEmpty() && cursor < detail.length) {
            val (delim, stripTabs) = queue.removeFirst()
            while (cursor < detail.length) {
                val nl = detail.indexOf('\n', cursor)
                val lineEnd = if (nl < 0) detail.length else nl
                var contentEnd = lineEnd
                if (contentEnd > cursor && detail[contentEnd - 1] == '\r') contentEnd--
                var contentStart = cursor
                if (stripTabs) {
                    while (contentStart < contentEnd && detail[contentStart] == '\t') contentStart++
                }
                val matched = (contentEnd - contentStart == delim.length) &&
                    detail.regionMatches(contentStart, delim, 0, delim.length)
                cursor = if (nl < 0) detail.length else nl + 1
                if (matched) break
            }
        }
        queue.clear()
        return cursor
    }

    while (i <= detail.length) {
        val c = detail.getOrNull(i)
        when {
            c == '\\' && quote != '\'' -> i++
            quote != null && c != null -> if (quote == c) quote = null
            c == '\'' || c == '"' -> quote = c
            c == '<' && detail.getOrNull(i - 1) != '<' &&
                detail.getOrNull(i + 1) == '<' && detail.getOrNull(i + 2) != '<' -> {
                val parsed = parseHeredocDelimiter(detail, i + 2)
                if (parsed != null) {
                    (pendingHeredocs ?: ArrayDeque<Pair<String, Boolean>>().also { pendingHeredocs = it })
                        .addLast(parsed.first to parsed.second)
                    i = parsed.third - 1
                } else {
                    i++
                }
            }
            c == '#' && (i == start || detail[i - 1].isWhitespace()) -> {
                inspectSegment(detail.substring(start, i))
                val nl = detail.indexOf('\n', i)
                if (nl < 0) {
                    start = detail.length
                    break
                }
                val next = skipPendingHeredocs(nl + 1)
                lineHasLocalShell = false
                start = next
                i = next
                continue
            }
            c == null || c == ';' || c == '&' || c == '|' || c == '\n' || c == '(' || c == ')' -> {
                inspectSegment(detail.substring(start, i))
                if (c == '\n') {
                    val next = skipPendingHeredocs(i + 1)
                    lineHasLocalShell = false
                    start = next
                    i = next
                    continue
                }
                start = i + 1
            }
        }
        i++
    }
    return combined?.toString() ?: first
}

private fun parseHeredocDelimiter(detail: String, from: Int): Triple<String, Boolean, Int>? {
    var p = from
    val stripTabs = detail.getOrNull(p) == '-'
    if (stripTabs) p++
    while (p < detail.length && (detail[p] == ' ' || detail[p] == '\t')) p++
    if (p >= detail.length) return null
    val out = StringBuilder()
    var q: Char? = null
    while (p < detail.length) {
        val ch = detail[p]
        if (q != null) {
            if (ch == q) q = null else out.append(ch)
            p++
            continue
        }
        if (ch == '\'' || ch == '"') {
            q = ch
            p++
            continue
        }
        if (ch == '\\' && p + 1 < detail.length) {
            out.append(detail[p + 1])
            p += 2
            continue
        }
        if (ch.isWhitespace() || ch == ';' || ch == '&' || ch == '|' || ch == '<' || ch == '>' ||
            ch == '(' || ch == ')' || ch == '#'
        ) break
        out.append(ch)
        p++
    }
    if (out.isEmpty()) return null
    return Triple(out.toString(), stripTabs, p)
}

private fun unwrapShellArg(raw: String): String {
    val trimmed = raw.trimStart()
    val first = trimmed.firstOrNull() ?: return ""
    if (first != '\'' && first != '"') return trimmed
    val out = StringBuilder(trimmed.length)
    var i = 0
    while (i < trimmed.length) {
        val ch = trimmed[i]
        when {
            ch == '\'' -> {
                i++
                val close = trimmed.indexOf('\'', i)
                if (close < 0) {
                    out.append(trimmed, i, trimmed.length)
                    return out.toString()
                }
                out.append(trimmed, i, close)
                i = close + 1
            }
            ch == '"' -> {
                i++
                while (i < trimmed.length) {
                    val cur = trimmed[i]
                    if (cur == '\\' && i + 1 < trimmed.length) {
                        val next = trimmed[i + 1]
                        if (next == '"' || next == '\\' || next == '$' || next == '`') {
                            out.append(next)
                            i += 2
                            continue
                        }
                    }
                    if (cur == '"') {
                        i++
                        break
                    }
                    out.append(cur)
                    i++
                }
            }
            ch == '\\' && i + 1 < trimmed.length -> {
                out.append(trimmed[i + 1])
                i += 2
            }
            ch.isWhitespace() || ch == '<' || ch == '>' -> break
            else -> {
                out.append(ch)
                i++
            }
        }
    }
    return out.toString()
}

private fun mainScreenAction(cmd: String): String? {
    val command = FX_SHELL_UI_RE.matchAt(cmd, 0) ?: return null
    val appArgs = command.groups[2]?.value
    val monkeyArgs = command.groups[3]?.value
    val display = when {
        appArgs != null -> FX_AM_DISPLAY_RE.find(appArgs)?.groupValues?.get(1)
        monkeyArgs != null -> {
            if (!FX_MONKEY_PACKAGE_RE.containsMatchIn(monkeyArgs)) return null
            FX_MONKEY_DISPLAY_RE.find(monkeyArgs)?.groupValues?.get(1)
        }
        else -> command.groups[1]?.value
    }
    if (display != null && display != "0") return null
    // 触点扫描只需要动作类型，启动参数和输入正文中也可能含有其他命令。
    return when {
        appArgs != null -> if ("input" in appArgs) "am start" else cmd
        monkeyArgs != null -> if ("input" in monkeyArgs) "monkey" else cmd
        command.value.endsWith("text") && command.range.last < cmd.lastIndex -> "input text _"
        else -> cmd
    }
}

/**
 * How far the drawn brightness moves toward its target per frame.
 *
 * The light is a continuous quantity now, so this is the slope of every rise and fall: at
 * [FX_BREATH_FRAME_MS] per frame it takes about 0.8s for a full 0→1 sweep and about 0.2s to reach
 * the idle level — fast enough to feel like a response, slow enough that nothing "pops". A frame
 * that vanished instantly was read as 「坏了」, and a frame that jumped to full was read as a flash.
 */
internal const val FX_FADE_STEP = 0.05f

/**
 * 「目标已经归零，但亮度还挂在上面」多久算停摆（issue #7）。
 *
 * 正常淡出 0.8 秒走完，所以 2 秒足够区分「还在淡」和「onDraw 根本没跑」。超过就强制清零：
 * 窗口脱离窗口树之后 `postInvalidateDelayed` 不再排帧，`drawnAlpha` 会永远停在最后一帧。
 */
internal const val FX_STALL_MS = 2000L

/**
 * 窗口常驻、没有会话时 ticker 的间隔（issue #8）。
 *
 * 不能停表：`apply()` 里的停摆兜底只有在 `apply()` 被调用时才有效，停表就等于让它变成死代码。
 * 5 秒一跳，代价可以忽略，却能把「目标归零却还亮着」和「removeView 失败留下的孤儿窗口」捞回来。
 */
internal const val FX_IDLE_TICK_MS = 5000L

/**
 * The screen's own shape: a radius the size of a modern panel's corners.
 *
 * 52px read as 「不符合手机边缘」 on a 1080p panel whose corners are nearer 100px. It is only the
 * fallback now — [screenCornerRadius] asks the display for its real corner on API 31+ and lands
 * here when the platform does not report one.
 *
 * The inset is zero because the path is the display's real bounds rather than the view's measured
 * size — see [displayBounds] — and because the halo is drawn inward from that edge: there is no
 * outer half left to clip, so the light starts exactly on the panel's edge instead of stopping
 * short of it. An inset of 10px left a visible gap between the light and the edge it is supposed
 * to trace.
 */
internal const val FX_EDGE_RADIUS_PX = 96f
internal const val FX_EDGE_INSET_PX = 0f

/**
 * The light is a state the user reads at a glance, not an animation to admire: 25fps while it
 * is on, and one poll per second to notice the run ending. Both stop the moment it goes out.
 */
internal const val FX_BREATH_FRAME_MS = 40L
internal const val FX_BREATH_TICK_MS = 1000L

/** How often the light's own state is written while it stays active without target changes. */
internal const val FX_LIGHT_TRACE_MS = 10_000L

internal enum class TouchFxTickMode { Active, Settle, Stop }

internal fun touchFxTickMode(
    lit: Boolean,
    hasSession: Boolean,
    windowUp: Boolean,
    edgeAlpha: Float,
    hasTransientEffects: Boolean,
    releaseFailed: Boolean,
): TouchFxTickMode = when {
    lit || hasSession -> TouchFxTickMode.Active
    windowUp && (edgeAlpha > 0.01f || hasTransientEffects || releaseFailed) -> TouchFxTickMode.Settle
    else -> TouchFxTickMode.Stop
}

internal fun shouldEmitTouchFxHeartbeat(
    target: Float,
    lastTarget: Float,
    session: Boolean,
    alpha: Float,
    runningCount: Int,
    elapsedSinceLastMs: Long,
): Boolean {
    if (target != lastTarget) return true
    if (elapsedSinceLastMs < FX_LIGHT_TRACE_MS) return false
    return target > 0f || session || alpha > 0.01f || runningCount > 0
}

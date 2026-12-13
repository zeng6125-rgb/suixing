package com.suixing.agent.tools

import android.content.Context
import com.suixing.agent.capability.CapabilityHub
import com.suixing.agent.capability.Shell
import com.suixing.agent.capability.ShellResult
import com.suixing.agent.capability.ShellTier
import com.suixing.agent.service.TouchFx
import com.suixing.agent.service.shellToolDrivesUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `input tap X Y` and friends, when the agent drives another app through the shell
 * instead of through [UiTools]. Those taps land on the screen with no other sign that
 * the agent did them, so the same rings the UI tools draw are drawn here too.
 *
 * File-scope and built once: these run on every shell command, and a fresh Regex per
 * call is what took the app down once before.
 */
private const val FX_INPUT = """\binput(?:\s+-\S+\s+\S+)*\s+"""

private val FX_TAP = Regex(FX_INPUT + """tap\s+(\d+)\s+(\d+)""")
private val FX_LONG_PRESS = Regex(FX_INPUT + """(?:longpress|draganddrop)\s+(\d+)\s+(\d+)""")

/**
 * `input swipe X Y X Y 800` is a long press spelled out — it is what [UiTools] sends for one —
 * and it has to be recognised before the plain swipe, which would otherwise draw a drag of zero
 * length instead of a finger held down.
 */
private val FX_SWIPE_HOLD = Regex(FX_INPUT + """swipe\s+(\d+)\s+(\d+)\s+\1\s+\2(?:\s|$)""")
private val FX_SWIPE = Regex(FX_INPUT + """swipe\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)""")

/**
 * Commands that hand the screen to another app: `am start`, `am start-activity`, `monkey`.
 * `am startservice` is not one of them — the `\b` after `start` keeps it out.
 */
private val FX_HANDOFF = Regex("""\b(?:am\s+start(?:-activity)?|monkey)\b""")

/**
 * The same handoff, spelled as the two key events that send the user elsewhere. Every other
 * key `input keyevent` can send stays unlit: it neither moves the user to another app nor
 * has a point on screen to draw at. The trailing `\b` keeps `KEYCODE_HOMESCREEN` out.
 */
private val FX_HANDOFF_KEY = Regex(FX_INPUT + """keyevent\s+(?:3|187|KEYCODE_HOME|KEYCODE_APP_SWITCH)\b""")

/**
 * `input text` types into whatever has focus, and `input keyevent` presses a key. Neither has
 * coordinates, so neither draws anything — but both change what is on screen, so both light the
 * breathing edge. `keyevent` is matched with any argument, options included (`--longpress 3`).
 */
private val FX_TEXT = Regex(FX_INPUT + """text\s+\S""")
private val FX_KEYEVENT = Regex(FX_INPUT + """keyevent\s+\S""")

/**
 * The one argument that goes into a command which may run as root. A package name has a fixed
 * shape, so anything else — spaces, `;`, `$` — is refused instead of escaped.
 */
internal fun isValidPackageName(pkg: String): Boolean =
    NativeFilePathOps.isValidPackageName(pkg) ?: isValidPackageNameKotlin(pkg)

internal fun isValidPackageNameKotlin(pkg: String): Boolean {
    if (pkg.isEmpty()) return false
    for (i in 0 until pkg.length) {
        val c = pkg[i]
        val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '_'
        if (!ok) return false
    }
    return true
}

/**
 * Shell access. The same command can run as the app, as the shell user through
 * Shizuku, or as root; [run_shell] picks the strongest tier the user has granted
 * unless a tier is named explicitly.
 */
class ShellTools(
    private val context: Context,
    private val capabilities: CapabilityHub,
) : ToolGroup() {

    override val tier: String = TIER_SHELL

    override val group: String = "Shell"

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "run_shell",
            "[Legacy compatibility] Run a shell command with explicit privilege mode (auto|local|shizuku|root) " +
                "or shell override (auto|bash|sh). Always prefer `bash` for standard shell commands and " +
                "built-in file tools for file operations.",
            Schema.objectOf(
                properties = listOf(
                    "command" to Schema.string("Command to run"),
                    "observe_paths" to Schema.arrayOf("Optional files/directories to observe for actual file changes; use for destinations outside the app workspace. Bounded scan; unreadable or very large scopes may be incomplete.", Schema.string("Absolute file or directory path")),
                    "shell" to Schema.string(
                        "Shell used by the app tier: auto (bundled bash when present) | bash | sh (system toybox).",
                        enumValues = listOf("auto", "bash", "sh"),
                        default = "auto",
                    ),
                    "mode" to Schema.string(
                        "Privilege tier: auto | local (app uid) | shizuku (shell uid) | root. A request only — " +
                            "it cannot exceed the tier fixed in Settings; the output prefix says which ran.",
                        enumValues = listOf("auto", "local", "shizuku", "root"),
                        default = "auto",
                    ),
                ),
                required = listOf("command"),
            ),
        ),
        ToolSpec(
            "app_action",
            "Privileged operation on an installed app. Needs Shizuku or root except for info/permissions.",
            Schema.objectOf(
                properties = listOf(
                    "package" to Schema.string("Target package name"),
                    "action" to Schema.string(
                        "Operation",
                        enumValues = listOf(
                            "start", "force_stop", "clear_data", "uninstall",
                            "disable", "enable", "info", "permissions", "install",
                        ),
                    ),
                    "apk_path" to Schema.string("Required when action=install: path to the APK"),
                ),
                required = listOf("package", "action"),
            ),
        ),
        ToolSpec(
            "settings_get",
            "Read one system setting. Cheaper and safer than assembling `settings get` in bash: " +
                "the namespace is validated here and the value comes back without shell quoting to worry about.",
            Schema.objectOf(
                properties = listOf(
                    "namespace" to Schema.string(
                        "Which settings table",
                        enumValues = listOf("system", "secure", "global"),
                    ),
                    "key" to Schema.string("Setting name, e.g. screen_brightness"),
                ),
                required = listOf("namespace", "key"),
            ),
        ),
        ToolSpec(
            "settings_put",
            "Write one system setting and **read it back** to prove it took effect. `settings put` " +
                "returning 0 does not mean the write landed (SELinux denial, wrong namespace, wrong user). " +
                "The reply always carries expected/actual/verified.",
            Schema.objectOf(
                properties = listOf(
                    "namespace" to Schema.string(
                        "Which settings table",
                        enumValues = listOf("system", "secure", "global"),
                    ),
                    "key" to Schema.string("Setting name"),
                    "value" to Schema.string("New value, exactly as `settings put` should receive it"),
                ),
                required = listOf("namespace", "key", "value"),
            ),
        ),
    )

    override suspend fun execute(name: String, args: JsonObject): ToolResult = when (name) {
        "run_shell" -> runShell(args)
        "app_action" -> appAction(args)
        "settings_get" -> settingsGet(args)
        "settings_put" -> settingsPut(args)
        else -> ToolResult.failure("未知工具：$name")
    }

    /** Use the configured privilege tier while requiring real Bash on every channel. */
    internal suspend fun runBash(args: JsonObject): ToolResult = runShell(
        args = args,
        toolName = "bash",
        modeOverride = "auto",
        shellOverride = "bash",
    )

    private suspend fun runShell(
        args: JsonObject,
        toolName: String = "run_shell",
        modeOverride: String? = null,
        shellOverride: String? = null,
    ): ToolResult = withContext(Dispatchers.IO) {
        val command = args.str("command")?.trim().orEmpty()
        if (command.isEmpty()) return@withContext ToolResult.failure("缺少参数 command")
        val mode = modeOverride ?: args.str("mode")?.trim()?.lowercase() ?: "auto"
        val shell = shellOverride ?: args.str("shell")?.trim()?.lowercase() ?: "auto"
        if (mode == "root") capabilities.ensureRootProbed()
        val chosen = shellChannel(mode, capabilities.shellTier())
        val explicit = (args["observe_paths"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { value -> java.io.File(value).isAbsolute }?.let { value -> java.io.File(value) } }
        val pre = preInspectShellCommand(command)
        return@withContext TouchFx.withUiOperation(context, if (pre.drivesUi) "正在操作屏幕" else null) {
            drawInputFx(command, tool = toolName, precomputed = pre.fx)
            val executeBlock: suspend () -> ToolResult = {
                val strictBash = toolName == "bash"
                val result: ShellResult = when (chosen) {
                    "root" -> if (strictBash) Shell.root(command, "bash") else Shell.root(command)
                    "shizuku" -> if (strictBash) Shell.shizuku(command, "bash") else Shell.shizuku(command)
                    else -> Shell.local(command, shell = shell)
                }
                val bundled = Shell.bundledBash() != null
                val label = when (chosen) {
                    "root" -> if (bundled) "root+bash" else "root"
                    "shizuku" -> if (strictBash && bundled) "shizuku(shell)+bash" else "shizuku(shell)"
                    else -> if (chosen == "local" && bundled && shell != "sh") "local(app)+bash" else "local(app)"
                }
                val prefix = "[$label] exit=${result.exitCode}\n"
                if (result.ok) {
                    // **写系统状态要读回核验**（issue #44 第一项）：`exit=0` 不等于生效 ——
                    // SELinux 拒绝、namespace 写错（system/secure/global）、wrong user 都可能静默失败。
                    // 模型看到 success 就继续下一步，要等几轮后才暴露。
                    val verify = if (pre.isSettingPut) {
                        verifySettingWrite(command, chosen, localShell = shell, strictBash = strictBash)
                    } else {
                        null
                    }
                    ToolResult.success(prefix + result.render() + (verify ?: ""))
                } else {
                    ToolResult.failure(prefix + result.render())
                }
            }
            if (explicit.isEmpty() && pre.readOnly) {
                executeBlock()
            } else {
                observeFileChanges(
                    fileObservationRoots(runCatching { workspaceDir(context) }.getOrNull(), command, explicit),
                    executeBlock,
                )
            }
        }
    }

    /**
     * [command] 若是 `settings put <ns> <key> <value>`，读回一次并把核对结果附在输出里。
     *
     * 读回走**同一档位**（root 写就 root 读）：换身份读会读不到或读到别人的值，误报成"未生效"。
     * 不匹配写命令时返回 null（读命令、普通命令不加任何东西，避免噪音）。
     */
    private suspend fun verifySettingWrite(command: String, chosen: String, localShell: String, strictBash: Boolean): String? {
        val write = parseSettingWrite(command) ?: return null
        val getCmd = "settings get ${write.ns} ${write.key}"
        val actual = runCatching {
            val r = when (chosen) {
                "root" -> if (strictBash) Shell.root(getCmd, "bash") else Shell.root(getCmd)
                "shizuku" -> if (strictBash) Shell.shizuku(getCmd, "bash") else Shell.shizuku(getCmd)
                else -> Shell.local(getCmd, shell = localShell)
            }
            r.takeIf { it.ok }?.stdout?.trim()?.trim('"')
        }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            null
        }
        if (actual == null) {
            return "\n[verify] ${write.ns}/${write.key}: 读回失败，无法确认是否生效 —— 请勿假设已修改"
        }
        val verified = settingWriteVerified(write.value, actual)
        return "\n[verify] ${write.ns}/${write.key}: expected=${write.value} actual=$actual " +
            "verified=$verified" +
            if (!verified) " — 写入未生效，请勿假设已修改" else ""
    }

    /**
     * Effects for what a shell command is about to do, if it does anything visible.
     *
     * Drawn before the command runs rather than after: a ring is supposed to land with the
     * tap, and the command itself blocks until the gesture is over. A key event has no
     * coordinates and draws nothing.
     *
     * Every command is traced with what it matched, so a user report of "nothing appeared" can be
     * answered from the file: no match at all, or a match that drew nothing.
     */
    private fun drawInputFx(command: String, tool: String, precomputed: InputFxInspection? = null) {
        val fx = precomputed ?: inspectInputFx(command)
        if (!fx.hasAny) {
            TouchFx.traceCall(context, tool = tool, detail = command, matched = emptyList())
            return
        }
        val matched = ArrayList<String>(4)
        if (fx.hasTap) {
            matched += "tap"
            TouchFx.tap(context, fx.tapX, fx.tapY)
        }
        if (fx.hasLongPress) {
            matched += "longpress"
            TouchFx.longPress(context, fx.longPressX, fx.longPressY)
        }
        if (fx.hasSwipeHold) {
            matched += "swipe-hold"
            TouchFx.longPress(context, fx.swipeHoldX, fx.swipeHoldY)
        } else if (fx.hasSwipe) {
            matched += "swipe"
            TouchFx.swipe(context, fx.swipeX1, fx.swipeY1, fx.swipeX2, fx.swipeY2)
        }
        // No ring for a handoff: the agent is not touching the screen, it is handing it over.
        if (fx.hasHandoff) {
            matched += "handoff"
            TouchFx.handoff(context)
        }
        // Typing and key presses are driving too, but there is nothing to draw at: the light is
        // the whole signal. The handoff branch above has already lit it for the keys that flash.
        if (fx.hasTextOrKey) {
            matched += "text-or-key"
            TouchFx.noteDriving(context)
        }
        TouchFx.traceCall(context, tool = tool, detail = command, matched = matched)
    }

    private suspend fun appAction(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {        val pkg = args.str("package")?.trim().orEmpty()
        val action = args.str("action")?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return@withContext ToolResult.failure("缺少参数 package")
        if (!isValidPackageName(pkg)) {
            return@withContext ToolResult.failure("包名不合法：$pkg（只允许字母、数字、点和下划线）")
        }
        val command = when (action) {
            "start" -> "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
            "force_stop" -> "am force-stop $pkg"
            "clear_data" -> "pm clear $pkg"
            "uninstall" -> "pm uninstall $pkg"
            "disable" -> "pm disable-user --user 0 $pkg"
            "enable" -> "pm enable $pkg"
            "info" -> "dumpsys package $pkg | head -n 80"
            "permissions" -> "dumpsys package $pkg | sed -n '/requested permissions/,/install permissions/p'"
            "install" -> {
                val apk = args.str("apk_path")?.trim().orEmpty()
                if (apk.isEmpty()) return@withContext ToolResult.failure("action=install 需要参数 apk_path")
                "pm install -r ${quote(apk)}"
            }
            else -> return@withContext ToolResult.failure("不支持的操作：$action")
        }
        val channel = capabilities.shellTier()
        if (channel == ShellTier.LOCAL) {
            return@withContext ToolResult.failure(
                "该操作需要 Shizuku（shell 用户）或 root 权限。请到「能力」页开启 Shizuku 并授权JAgent。",
            )
        }
        // `action=start` runs `monkey`, which launches an app: the same handoff `open_app` draws.
        // After the privilege check, so nothing flashes for a command that never runs.
        val root = channel == ShellTier.ROOT
        return@withContext TouchFx.withUiOperation(context, if (action == "start") "正在打开应用" else null) {
            drawInputFx(command, tool = "app_action")
            val result = if (root) Shell.root(command) else Shell.shizuku(command)
            val label = if (root) "root" else "shizuku(shell)"
            val prefix = "[$label] exit=${result.exitCode}\n"
            if (!result.ok) return@withUiOperation ToolResult.failure(prefix + result.render())
            // **enable/disable 要读回核验**（issue #44 第一项的延伸）：`pm disable-user` 返回 0
            // 也不代表状态真的变了（用户 0 之外的 profile、系统应用受保护等）。读回一次
            // `pm list packages -d`（＝已停用列表）对照，不匹配就把"未生效"明确说出来。
            val verify = when (action) {
                "disable", "enable" -> {
                    val disabled = runCatching {
                        val r = if (root) Shell.root("pm list packages -d") else Shell.shizuku("pm list packages -d")
                        r.render()
                    }.getOrNull()
                    if (disabled == null) {
                        "\n[verify] 读回失败，无法确认是否生效 —— 请勿假设已修改"
                    } else {
                        val isDisabled = disabled.lineSequence().any { it.trim() == "package:$pkg" }
                        val expected = action == "disable"
                        val ok = isDisabled == expected
                        "\n[verify] $pkg disabled=$isDisabled expected=$expected verified=$ok" +
                            if (!ok) " — 未生效，请勿假设已修改" else ""
                    }
                }
                else -> ""
            }
            ToolResult.success(prefix + result.render() + verify)
        }
    }

    /**
     * 结构化读一条系统设置（issue #44 第八项「系统 API」）。
     *
     * 为什么要有它：模型原先只能在 `run_shell` 里拼 `settings get ...` —— 命名空间写错、
     * 引号/空格处理失误都会静默出错，而且回执只是一坨 stdout。这里校验命名空间、
     * 走同一套档位（root/shizuku），并且**顺便把写命令也做成结构化工具**（见 [settingsPut]）。
     */
    private suspend fun settingsGet(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val ns = args.str("namespace")?.trim()?.lowercase().orEmpty()
        val key = args.str("key")?.trim().orEmpty()
        if (ns !in SETTING_NAMESPACES) return@withContext ToolResult.failure("namespace 必须是 system / secure / global")
        if (key.isEmpty()) return@withContext ToolResult.failure("缺少参数 key")
        if (!SETTING_KEY.matches(key)) {
            return@withContext ToolResult.failure("key 不合法：$key（只允许字母、数字、下划线、点、短横线）")
        }
        val channel = capabilities.shellTier()
        if (channel == ShellTier.LOCAL) return@withContext privilegeNeeded()
        val raw = runSetting("settings get $ns $key", channel)
            ?: return@withContext ToolResult.failure("读取失败：命令没有返回")
        ToolResult.success("$ns/$key = ${raw.ifEmpty { "(空)" }}")
    }

    /**
     * 结构化写一条系统设置，**并读回核验**（issue #44 第八项 + 第一项）。
     *
     * `settings put` 返回 0 不代表生效：SELinux 拒绝、命名空间写错、用户不对都可能静默失败。
     * 回执固定给 `expected / actual / verified`，后者为 false 时明确告诉模型"别假设已修改"。
     */
    private suspend fun settingsPut(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val ns = args.str("namespace")?.trim()?.lowercase().orEmpty()
        val key = args.str("key")?.trim().orEmpty()
        val value = args.str("value") ?: return@withContext ToolResult.failure("缺少参数 value")
        if (ns !in SETTING_NAMESPACES) return@withContext ToolResult.failure("namespace 必须是 system / secure / global")
        if (key.isEmpty()) return@withContext ToolResult.failure("缺少参数 key")
        if (!SETTING_KEY.matches(key)) {
            return@withContext ToolResult.failure("key 不合法：$key（只允许字母、数字、下划线、点、短横线）")
        }
        val channel = capabilities.shellTier()
        if (channel == ShellTier.LOCAL) return@withContext privilegeNeeded()
        val before = runSetting("settings get $ns $key", channel)
        val quoted = "'" + value.replace("'", "'\\''") + "'"
        val write = runSetting("settings put $ns $key $quoted", channel)
            ?: return@withContext ToolResult.failure("写入失败：命令没有返回")
        val actual = runSetting("settings get $ns $key", channel)
        val verified = actual == value || actual == "null"
        ToolResult.success(
            buildString {
                appendLine("$ns/$key")
                appendLine("before=${before.orEmpty().ifEmpty { "(空)" }}")
                appendLine("expected=$value")
                appendLine("actual=${actual.orEmpty().ifEmpty { "(空)" }}")
                append("verified=$verified")
                if (!verified) append(" — 写入未生效，请勿假设已修改；可检查 SELinux 或改用 root 档")
                // 写命令自己的 stdout/stderr 也留着：SELinux 拒绝的话原因通常只在这里。
                if (write.isNotBlank()) append("\noutput=$write")
            },
        )
    }

    /** 同档位跑一条 settings 命令，返回去掉引号与换行的输出。 */
    private suspend fun runSetting(command: String, channel: ShellTier): String? = runCatching {
        val r = if (channel == ShellTier.ROOT) Shell.root(command) else Shell.shizuku(command)
        r.render().trim().trim('"').trim()
    }.onFailure {
        if (it is kotlinx.coroutines.CancellationException) throw it
    }.getOrNull()

    private fun privilegeNeeded(): ToolResult = ToolResult.failure(
        "该操作需要 Shizuku（shell 用户）或 root 权限。请到「能力」页开启 Shizuku 并授权JAgent。",
    )

    /**
     * Single quotes around a path that is about to become an argument: a name with a space under
     * `/sdcard/Download` is common, and an unquoted one would arrive as two arguments. The only
     * character single quotes cannot hold is closed, escaped and reopened.
     */
    private fun quote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"
}

/** A missing key is printed as null by Android and cannot prove a successful write. */
internal fun settingWriteVerified(expected: String, actual: String): Boolean =
    actual != "null" && actual == expected

/**
 * The channel a `run_shell` call runs through: **the lower of what was asked for and what the
 * device resolved to**.
 *
 * A top-level function, and not a step inside `runShell`, for one reason: this is a *rule*, and the
 * rule is one sentence — an explicit tier is a request, not a permission. It can never go above the
 * tier the user fixed (naming `shizuku` while 标准档 is fixed runs as the app), and it is never
 * raised above what was asked for either (naming `shizuku` while Root is fixed runs Shizuku, not
 * root). Naming `root` on a device where root is not ready is the same idea one step further: the
 * request is clamped to what `CapabilityState.shellTier` resolved.
 *
 * The comparison uses [ShellTier]'s own declaration order (LOCAL < SHIZUKU < ROOT, ascending
 * privilege), so the two orderings cannot drift apart.
 */
/**
 * 一条 `settings put <ns> <key> <value>` 写命令（issue #44 第一项）。
 *
 * [value] 是**去掉引号后**的期望值，与 `settings get` 的输出直接可比。
 */
internal data class SettingWrite(val ns: String, val key: String, val value: String)

/**
 * 识别 `settings put <namespace> <key> <value>`。
 *
 * 只认这一条写路径（JAgent最常用的），`settings delete` / `cmd` / `wm` / `pm` 不认 ——
 * 不认识的命令不加核验，避免给读命令和普通命令添噪音。
 * 值两侧的引号要去掉：`settings put global adb_enabled "1"` 的期望值是 `1`。
 */
/** settings 的合法命名空间（结构化读写工具共用）。 */
private val SETTING_NAMESPACES = setOf("system", "secure", "global")

/** settings 键名的合法形状：挡掉带空格/引号/分号的注入面。 */
private val SETTING_KEY = Regex("""^[A-Za-z0-9_.\-]+$""")

/**
 * `settings put` 的识别正则。
 *
 * **提到文件级**：它在**每次 `run_shell` 成功之后**都会被调用一次（写状态读回核验），
 * 原来每次都编译一遍正则。行为完全相同，只是不再重复编译。
 */
private val SETTING_PUT = Regex("""^\s*settings\s+put\s+(system|secure|global)\s+(\S+)\s+(.+)$""")

internal data class InputFxInspection(
    val tapX: Float = 0f,
    val tapY: Float = 0f,
    val hasTap: Boolean = false,
    val longPressX: Float = 0f,
    val longPressY: Float = 0f,
    val hasLongPress: Boolean = false,
    val swipeHoldX: Float = 0f,
    val swipeHoldY: Float = 0f,
    val hasSwipeHold: Boolean = false,
    val swipeX1: Float = 0f,
    val swipeY1: Float = 0f,
    val swipeX2: Float = 0f,
    val swipeY2: Float = 0f,
    val hasSwipe: Boolean = false,
    val hasHandoff: Boolean = false,
    val hasTextOrKey: Boolean = false,
) {
    val hasAny: Boolean
        get() = hasTap || hasLongPress || hasSwipeHold || hasSwipe || hasHandoff || hasTextOrKey
}

internal data class ShellPreInspection(
    val fx: InputFxInspection,
    val drivesUi: Boolean,
    val readOnly: Boolean,
    val needsBash: Boolean,
    val isSettingPut: Boolean = false,
)

private val EMPTY_INPUT_FX = InputFxInspection()

internal fun preInspectShellCommand(command: String): ShellPreInspection {
    val words = NativeShellInspect.preInspect(command)
    if (words != null && words.isNotEmpty()) {
        val flags = words[0]
        val fxFlags = flags and 0x3F
        val fx = if (fxFlags == 0 || words.size < 9) {
            EMPTY_INPUT_FX
        } else {
            InputFxInspection(
                tapX = java.lang.Float.intBitsToFloat(words[1]),
                tapY = java.lang.Float.intBitsToFloat(words[2]),
                hasTap = (fxFlags and NativeShellInspect.FX_TAP) != 0,
                longPressX = java.lang.Float.intBitsToFloat(words[3]),
                longPressY = java.lang.Float.intBitsToFloat(words[4]),
                hasLongPress = (fxFlags and NativeShellInspect.FX_LONG_PRESS) != 0,
                swipeHoldX = java.lang.Float.intBitsToFloat(words[5]),
                swipeHoldY = java.lang.Float.intBitsToFloat(words[6]),
                hasSwipeHold = (fxFlags and NativeShellInspect.FX_SWIPE_HOLD) != 0,
                swipeX1 = java.lang.Float.intBitsToFloat(words[5]),
                swipeY1 = java.lang.Float.intBitsToFloat(words[6]),
                swipeX2 = java.lang.Float.intBitsToFloat(words[7]),
                swipeY2 = java.lang.Float.intBitsToFloat(words[8]),
                hasSwipe = (fxFlags and NativeShellInspect.FX_SWIPE) != 0,
                hasHandoff = (fxFlags and NativeShellInspect.FX_HANDOFF) != 0,
                hasTextOrKey = (fxFlags and NativeShellInspect.FX_TEXT_OR_KEY) != 0,
            )
        }
        return ShellPreInspection(
            fx = fx,
            drivesUi = (flags and NativeShellInspect.PRE_DRIVES_UI) != 0,
            readOnly = (flags and NativeShellInspect.PRE_READ_ONLY) != 0,
            needsBash = (flags and NativeShellInspect.PRE_NEEDS_BASH) != 0,
            isSettingPut = (flags and NativeShellInspect.PRE_SETTING_PUT) != 0,
        )
    }
    return ShellPreInspection(
        fx = inspectInputFxKotlin(command),
        drivesUi = shellToolDrivesUi("run_shell", command),
        readOnly = isLikelyReadOnlyShellCommand(command),
        needsBash = shellNeedsBashKotlin(command),
        isSettingPut = command.contains("settings") && parseSettingWriteKotlin(command) != null,
    )
}

internal fun shellNeedsBash(command: String): Boolean {
    val words = NativeShellInspect.preInspect(command)
    if (words != null && words.isNotEmpty()) {
        return (words[0] and NativeShellInspect.PRE_NEEDS_BASH) != 0
    }
    return shellNeedsBashKotlin(command)
}

internal fun shellNeedsBashKotlin(command: String): Boolean {
    if (command.isEmpty()) return false
    val n = command.length
    var i = 0
    while (i < n) {
        val c = command[i]
        if (c == '$' && i + 1 < n) {
            val next = command[i + 1]
            if (next == '{' || next == '\'') return true
            if (command.startsWith("\$BB", i) && (i + 3 == n || !isAsciiWordChar(command[i + 3]))) return true
        }
        if (i + 1 < n) {
            val next = command[i + 1]
            if ((c == '[' && next == '[') || (c == '(' && next == '(') ||
                (c == '<' && next == '(') || (c == '>' && next == '(') ||
                (c == '=' && next == '~') || (c == '+' && next == '=') ||
                (c == '&' && next == '>') || (c == '.' && next == '.')
            ) return true
        }
        if (c == '<' && i + 2 < n && command[i + 1] == '<' && command[i + 2] == '<') return true
        if ((i == 0 || !isAsciiWordChar(command[i - 1])) && isAsciiWordChar(c)) {
            for (kw in BASH_ONLY_KEYWORDS) {
                if (command.startsWith(kw, i) && (i + kw.length == n || !isAsciiWordChar(command[i + kw.length]))) {
                    return true
                }
            }
        }
        i++
    }
    return false
}

private val BASH_ONLY_KEYWORDS = arrayOf(
    "declare", "typeset", "local", "source", "function", "shopt",
    "mapfile", "readarray", "pushd", "popd", "select", "bash",
)

private fun isAsciiWordChar(c: Char): Boolean =
    c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '_'

internal fun inspectInputFx(command: String): InputFxInspection {
    val words = NativeShellInspect.inspectInputFx(command)
    if (words != null) {
        val flags = words[0]
        if (flags == 0) return InputFxInspection()
        return InputFxInspection(
            tapX = java.lang.Float.intBitsToFloat(words[1]),
            tapY = java.lang.Float.intBitsToFloat(words[2]),
            hasTap = (flags and NativeShellInspect.FX_TAP) != 0,
            longPressX = java.lang.Float.intBitsToFloat(words[3]),
            longPressY = java.lang.Float.intBitsToFloat(words[4]),
            hasLongPress = (flags and NativeShellInspect.FX_LONG_PRESS) != 0,
            swipeHoldX = java.lang.Float.intBitsToFloat(words[5]),
            swipeHoldY = java.lang.Float.intBitsToFloat(words[6]),
            hasSwipeHold = (flags and NativeShellInspect.FX_SWIPE_HOLD) != 0,
            swipeX1 = java.lang.Float.intBitsToFloat(words[5]),
            swipeY1 = java.lang.Float.intBitsToFloat(words[6]),
            swipeX2 = java.lang.Float.intBitsToFloat(words[7]),
            swipeY2 = java.lang.Float.intBitsToFloat(words[8]),
            hasSwipe = (flags and NativeShellInspect.FX_SWIPE) != 0,
            hasHandoff = (flags and NativeShellInspect.FX_HANDOFF) != 0,
            hasTextOrKey = (flags and NativeShellInspect.FX_TEXT_OR_KEY) != 0,
        )
    }
    return inspectInputFxKotlin(command)
}

internal fun inspectInputFxKotlin(command: String): InputFxInspection {
    val mayHaveInput = command.contains("input")
    var tapX = 0f
    var tapY = 0f
    var hasTap = false
    var longPressX = 0f
    var longPressY = 0f
    var hasLongPress = false
    var swipeHoldX = 0f
    var swipeHoldY = 0f
    var hasSwipeHold = false
    var swipeX1 = 0f
    var swipeY1 = 0f
    var swipeX2 = 0f
    var swipeY2 = 0f
    var hasSwipe = false
    if (mayHaveInput) {
        FX_TAP.find(command)?.let {
            hasTap = true
            tapX = it.groupValues[1].toFloat()
            tapY = it.groupValues[2].toFloat()
        }
        FX_LONG_PRESS.find(command)?.let {
            hasLongPress = true
            longPressX = it.groupValues[1].toFloat()
            longPressY = it.groupValues[2].toFloat()
        }
        val hold = FX_SWIPE_HOLD.find(command)
        if (hold != null) {
            hasSwipeHold = true
            swipeHoldX = hold.groupValues[1].toFloat()
            swipeHoldY = hold.groupValues[2].toFloat()
        } else {
            FX_SWIPE.find(command)?.let {
                hasSwipe = true
                swipeX1 = it.groupValues[1].toFloat()
                swipeY1 = it.groupValues[2].toFloat()
                swipeX2 = it.groupValues[3].toFloat()
                swipeY2 = it.groupValues[4].toFloat()
            }
        }
    }
    val mayHaveHandoff = (command.contains("am") || command.contains("monkey")) && FX_HANDOFF.containsMatchIn(command)
    val handoff = mayHaveHandoff || (mayHaveInput && FX_HANDOFF_KEY.containsMatchIn(command))
    val textOrKey = mayHaveInput && !handoff && (FX_TEXT.containsMatchIn(command) || FX_KEYEVENT.containsMatchIn(command))
    return InputFxInspection(
        tapX = tapX,
        tapY = tapY,
        hasTap = hasTap,
        longPressX = longPressX,
        longPressY = longPressY,
        hasLongPress = hasLongPress,
        swipeHoldX = swipeHoldX,
        swipeHoldY = swipeHoldY,
        hasSwipeHold = hasSwipeHold,
        swipeX1 = swipeX1,
        swipeY1 = swipeY1,
        swipeX2 = swipeX2,
        swipeY2 = swipeY2,
        hasSwipe = hasSwipe,
        hasHandoff = handoff,
        hasTextOrKey = textOrKey,
    )
}

internal fun parseSettingWrite(command: String): SettingWrite? {
    val fields = NativeShellInspect.parseSettingWrite(command)
    if (fields != null) {
        if (fields.size == 1) return null
        val ns = when (fields[0]) {
            0 -> "system"
            1 -> "secure"
            2 -> "global"
            else -> return null
        }
        val raw = command.substring(fields[3], fields[4]).trim()
        return SettingWrite(
            ns = ns,
            key = command.substring(fields[1], fields[2]),
            value = raw.trim('"').trim('\'').trim(),
        )
    }
    return parseSettingWriteKotlin(command)
}

internal fun parseSettingWriteKotlin(command: String): SettingWrite? {
    val m = SETTING_PUT.find(command) ?: return null
    val raw = m.groupValues[3].trim()
    return SettingWrite(
        ns = m.groupValues[1],
        key = m.groupValues[2],
        value = raw.trim('"').trim('\'').trim(),
    )
}

internal fun shellChannel(mode: String, resolved: ShellTier): String {
    // What the caller asked for, as a tier. Nothing asked for (auto, or a value this build does not
    // know) asks for exactly what the device resolved.
    val requested = when (mode) {
        "local" -> ShellTier.LOCAL
        "shizuku" -> ShellTier.SHIZUKU
        "root" -> ShellTier.ROOT
        else -> resolved
    }
    return minOf(requested, resolved).channel
}

/** The string `runShell` carries around for a resolved tier. */
private val ShellTier.channel: String
    get() = when (this) {
        ShellTier.ROOT -> "root"
        ShellTier.SHIZUKU -> "shizuku"
        ShellTier.LOCAL -> "local"
    }

private val STRICT_READONLY_SHELL_CMDS = setOf(
    "ls", "ll", "cat", "head", "tail", "pwd", "id", "whoami", "uname", "date",
    "getprop", "ps", "df", "du", "free", "stat", "wc", "grep", "egrep", "fgrep", "rg",
    "which", "type", "echo", "printf", "env", "printenv", "dumpsys", "wm", "logcat",
    "uptime", "hostname", "realpath", "readlink", "dirname", "basename", "file",
    "md5sum", "sha256sum", "sha1sum", "cksum", "tr", "cut", "sort", "uniq", "nl",
    "rev", "fold", "diff", "cmp", "comm", "input", "am", "monkey", "ip", "ifconfig",
    "ss", "netstat", "ping", "true", "false", "test", "[", "[[", "expr", "seq", "lsmod", "lscpu",
)

private val FIND_MUTATION_FLAGS = setOf(
    "-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprint0", "-fprintf", "-fls",
)

private val GIT_READONLY_SUBCMDS = setOf(
    "status", "log", "diff", "show", "rev-parse", "ls-files", "describe", "remote",
)

/**
 * Conservative fast-path classifier: returns true ONLY when every pipeline/chain segment is a
 * strictly read-only command with no unquoted output redirection, command substitution, or subshell.
 * Any unknown or potentially mutating command returns false and runs full filesystem observation.
 */
internal fun isLikelyReadOnlyShellCommand(command: String): Boolean {
    val text = command.trim()
    if (text.isEmpty() || text.length > 4_096) return false
    var inSingle = false
    var inDouble = false
    var escaped = false
    val segments = ArrayList<String>(4)
    var segStart = 0
    val n = text.length
    var i = 0
    while (i < n) {
        val c = text[i]
        if (escaped) {
            escaped = false
            i++
            continue
        }
        if (c == '\\' && !inSingle) {
            escaped = true
            i++
            continue
        }
        if (c == '\'' && !inDouble) {
            inSingle = !inSingle
            i++
            continue
        }
        if (c == '"' && !inSingle) {
            inDouble = !inDouble
            i++
            continue
        }
        if (!inSingle) {
            // Command substitution can mutate inside double quotes too.
            if (c == '`' || (c == '$' && i + 1 < n && text[i + 1] == '(')) return false
        }
        if (!inSingle && !inDouble) {
            when (c) {
                '>', '(', ')', '{', '}' -> return false
                '|', ';', '\n' -> {
                    segments += text.substring(segStart, i)
                    if (c == '|' && i + 1 < n && text[i + 1] == '|') i++
                    segStart = i + 1
                }
                '&' -> {
                    if (i + 1 < n && text[i + 1] == '&') {
                        segments += text.substring(segStart, i)
                        i++
                        segStart = i + 1
                    } else {
                        return false
                    }
                }
            }
        }
        i++
    }
    if (inSingle || inDouble) return false
    segments += text.substring(segStart, n)
    var sawAny = false
    for (rawSegment in segments) {
        val tokens = tokenizeSimpleSegment(rawSegment) ?: return false
        if (tokens.isEmpty()) continue
        sawAny = true
        var idx = 0
        while (idx < tokens.size && isEnvAssignmentToken(tokens[idx])) idx++
        if (idx >= tokens.size) return false
        var cmd = tokens[idx]
        if ((cmd == "\$BB" || cmd == "\"\$BB\"" || cmd.endsWith("/libbusybox.so") || cmd == "busybox") && idx + 1 < tokens.size) {
            idx++
            cmd = tokens[idx]
        }
        val base = cmd.substringAfterLast('/')
        val arg1 = tokens.getOrNull(idx + 1)
        val ok = when (base) {
            in STRICT_READONLY_SHELL_CMDS -> true
            "pm" -> arg1 == "list" || arg1 == "path" || arg1 == "dump"
            "settings" -> arg1 == "get" || arg1 == "list"
            "find" -> (idx + 1 until tokens.size).none { tokens[it] in FIND_MUTATION_FLAGS }
            "git" -> {
                var gitIdx = idx + 1
                while (gitIdx < tokens.size && (tokens[gitIdx] == "-C" || tokens[gitIdx] == "--git-dir" || tokens[gitIdx] == "--work-tree")) {
                    gitIdx += 2
                }
                val sub = tokens.getOrNull(gitIdx)
                sub in GIT_READONLY_SUBCMDS
            }
            else -> false
        }
        if (!ok) return false
    }
    return sawAny
}

private fun isEnvAssignmentToken(token: String): Boolean {
    val eq = token.indexOf('=')
    if (eq <= 0) return false
    val first = token[0]
    if (!(first == '_' || first in 'A'..'Z' || first in 'a'..'z')) return false
    for (i in 1 until eq) {
        val c = token[i]
        if (!(c == '_' || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9')) return false
    }
    return true
}

private fun tokenizeSimpleSegment(segment: String): List<String>? {
    val out = ArrayList<String>(8)
    val cur = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false
    var hasToken = false
    for (i in segment.indices) {
        val c = segment[i]
        if (escaped) {
            cur.append(c)
            escaped = false
            hasToken = true
            continue
        }
        if (c == '\\' && !inSingle) {
            escaped = true
            hasToken = true
            continue
        }
        if (c == '\'' && !inDouble) {
            inSingle = !inSingle
            hasToken = true
            continue
        }
        if (c == '"' && !inSingle) {
            inDouble = !inDouble
            hasToken = true
            continue
        }
        if (!inSingle && !inDouble && c.isWhitespace()) {
            if (hasToken) {
                out += cur.toString()
                cur.setLength(0)
                hasToken = false
            }
        } else {
            cur.append(c)
            hasToken = true
        }
    }
    if (inSingle || inDouble) return null
    if (hasToken) out += cur.toString()
    return out
}

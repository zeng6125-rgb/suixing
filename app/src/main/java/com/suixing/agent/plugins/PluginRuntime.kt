package com.suixing.agent.plugins

import com.suixing.agent.agent.NativeToolsExtra
import com.suixing.agent.core.parseCoreValue
import com.suixing.agent.capability.Shell
import com.suixing.agent.core.Core
import com.suixing.agent.llm.readCancellable
import com.suixing.agent.tools.ToolResult
import com.suixing.agent.tools.ToolSpec
import com.suixing.agent.tools.fileObservationRoots
import com.suixing.agent.tools.observeFileChanges
import com.suixing.agent.tools.workspaceDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 求值后的 context 文本（M2 注入 system 用）。 */
data class ResolvedContext(val pluginId: String, val text: String)

/**
 * 一次 `tools/pre-execute` 的裁决（M3）。
 *
 * **只有收紧的两个方向**：[deny]（不许调）与 [requireConfirm]（本来会自动跑的这一档改成问一次）。
 * 没有任何 action 能放宽审批 —— 一个插件不能替用户放行另一个插件的调用。
 */
data class HookVerdict(
    val deny: Boolean = false,
    val requireConfirm: Boolean = false,
    /** deny 时给模型看的原因（取第一条命中的 hook 的 message）。 */
    val message: String? = null,
)

/**
 * 插件的运行时：**读管道**（HOST-DEV §5 接线点 A：工具表与 context 注入）+ **执行管道**
 * （接线点 B：hook 裁决与实际发 http / 跑 shell）。只读消费 [Core.plugins]。
 *
 * 四条纪律：
 * 1. **实时扫**（v1 不做缓存）：每次组装 payload 都重读一遍目录 —— 用户刚启用的插件下一个请求
 *    就该出现，这也是热插拔的前提。
 * 2. **纯函数尽量多**：凡是能被单测覆盖的都做成不碰磁盘的函数（[toolsFor] / [toolSpecs] /
 *    [resolve] / [contextsFor] / [preExecute] / [render] / [shape] / [pickPath]），碰磁盘的只有
 *    [enabledPlugins] 与 [execute]。
 * 3. **env 永不进读管道**：上面那批纯函数只产出「工具名 / 描述 / schema / context 文本」；
 *    凭据（`env.json`）只在 [execute] 里读出来用掉，不返回、不打日志（§0.5）。
 * 4. **失败要显式**：模板缺值、pick 落空、exec.type 不认识，都返回一句说得清原因的失败文本，
 *    绝不静默降级成「发了个空值」或「返回整份响应」。
 */
object PluginRuntime {

    /**
     * 启用中的插件。读盘 ⇒ suspend（[PluginStore.list] 是 suspend 的）。
     *
     * **必须容错**：`Core.plugins` 是 `lateinit`，单元测试里（以及任何 `Core.init` 尚未跑完的
     * 早期调用）它可能还没初始化 —— 那时抛异常会把整轮 run 带崩（实测：InterruptPersistence /
     * ParallelRun 共 7 条用例全挂在 `UninitializedPropertyAccessException`）。读插件失败或未初始化
     * 时返回空表：没有插件工具，这一轮照常跑。
     */
    /**
     * 兜底点的取证日志（FEEDBACK v0.8.112 P0#1）：clinit 类 Error（ExceptionInInitializerError /
     * NoClassDefFoundError）的 message 常为 null，真因在 cause 链里。引擎在 resolve/risk/preExecute
     * 三处兜底吞掉异常时调这里，把链写进插件日志 —— 下次真机复现一次就能点名是哪个类的静态初始化炸了。
     */
    fun logPluginError(where: String, error: Throwable) {
        val chain = buildString {
            append(error::class.java.simpleName)
            error.message?.let { append("(").append(it).append(")") }
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 4) {
                append(" ← ")
                append(cause::class.java.simpleName)
                cause.message?.let { append("(").append(it).append(")") }
                cause = cause.cause
                depth++
            }
        }
        PluginLog.skip("plugin-error", "$where：$chain")
    }

    /**
     * clinit 探针的靶子（Core.init 启动时碰一次）：引用本门面的两个 lazy 与一个正则，触发
     * `PluginRuntimeKt` 的类初始化。炸了就由探针把 cause 链记进 plugin-trace.log。
     */
    fun probeClinit(): Int =
        HOOK_REGEX.size + TEMPLATE_VAR.pattern.length + JSON_MEDIA_TYPE.toString().length

    /**
     * 已启用的插件清单，**带 2 秒 TTL 缓存**。
     *
     * 原来每轮工具调用都读一次目录 + 解析 JSON（引擎每轮都要拼工具表）。热插拔只需要
     * 「装完很快能看到」，不需要每轮都扫盘 —— 30 秒足够（热插拔的即时性由 invalidateEnabled 保证，
 * TTL 只是兜底）。2 秒太短：一轮 run 里连续调几个工具就会跨过一次，
 * 每次都重新 Core.plugins.list()（6 个目录 = 6 次 readText + 6 次 JSON 反序列化）。
     * 装/卸/启用这类写操作之后会 [invalidateEnabled] 主动失效，所以感知是即时的。
     */
    @Volatile private var enabledCache: List<PluginSpec>? = null
    @Volatile private var enabledCachedAt = 0L
    private const val ENABLED_TTL_MS = 30_000L

    fun invalidateEnabled() {
        enabledCache = null
        enabledCachedAt = 0L
    }

    suspend fun enabledPlugins(): List<PluginSpec> = runCatching {
        val now = System.currentTimeMillis()
        enabledCache?.takeIf { now - enabledCachedAt < ENABLED_TTL_MS }?.let { return@runCatching it }
        val fresh = Core.plugins.list().filter { it.state.enabled }.mapNotNull { it.spec }
        enabledCache = fresh
        enabledCachedAt = now
        fresh
    }.onFailure {
        if (it is CancellationException) throw it
    }.getOrDefault(emptyList())

    /** `(插件, 工具声明)` 的平铺列表 —— 注册名由调用方拼成 `<id>.<tool>`。 */
    fun toolsFor(specs: List<PluginSpec>): List<Pair<PluginSpec, ToolDecl>> =
        specs.flatMap { spec -> spec.tools.map { spec to it } }

    /**
     * 组装进 payload 的工具表：内置工具之后追加插件工具，**重名跳过**。
     *
     * [taken] 是已经在表里的名字（内置工具名，以及前面已经加进去的插件注册名）。内置优先 ——
     * 一个插件不能靠重名顶掉 `run_shell` 这类工具；跳过的名字写一条日志，别静默消失。
     *
     * deps 不再拦工具（0.8.107 起）：闸门误杀了自带产物的插件（video-frame 的 bin/ 里就躺着
     * ffmpeg/ffprobe，声明 deps 只是描述「怎么装」，不代表没装）。依赖真缺时 shell 自己的报错
     * 比闸门文案更真；白盒页的提示也同步改成了「v1 不自动安装，请确认产物已随插件附带」。
     */
    fun toolSpecs(specs: List<PluginSpec>, taken: Set<String>): List<ToolSpec> {
        val added = mutableSetOf<String>()
        val out = mutableListOf<ToolSpec>()
        for ((spec, decl) in toolsFor(specs)) {
            // 注册名分隔符是**下划线**（0.8.107）：这个名字要发给模型网关，deepseek 网关按
            // `^[a-zA-Z0-9_-]+$` 校验工具名，点号整批拒收（11152）。校验器、PluginStore 的
            // 查重、hooks 的 when.tool 都用同一条拼接。
            val name = "${spec.id}_${decl.name}"
            if (name in taken || !added.add(name)) {
                PluginLog.skip(name, if (name in taken) "与已有工具重名" else "同一个插件里重复")
                continue
            }
            out += ToolSpec(
                name = name,
                description = decl.description,
                // schema 透传前先归一化（见 [normalizeSchema]）。
                parameters = normalizeSchema(decl.parameters).let { schema ->
                    if (decl.exec.type != "shell" || (schema["properties"] as? JsonObject)?.containsKey("observe_paths") == true) schema else {
                        val properties = (schema["properties"] as? JsonObject).orEmpty()
                        JsonObject(schema + ("properties" to JsonObject(properties + ("observe_paths" to com.suixing.agent.tools.Schema.arrayOf(
                            "Optional absolute files/directories outside the plugin cwd/workspace to observe for actual file mutations; bounded verification.",
                            com.suixing.agent.tools.Schema.string("Absolute path"))))))
                    }
                },
            )
        }
        // Preserve duplicate resolution above, but make the wire catalog independent of disk order.
        return out.sortedBy { it.name }
    }

    /**
     * 工具参数 schema 归一化 —— 用户报的 11129「invalid function call parameters」根因实锤。
     *
     * 取证（files/last-http-error.json，真机）：插件 `ctx-health_check` 的 parameters 既没有
     * `type` 也没有 `properties`（清单里漏写/写空 ⇒ 我们发的是 `{}`），网关判定「工具定义不符合
     * 模型要求」，**整个请求**被拒（那一批 55 个工具全废，内置工具也一起被连坐）。
     *
     * 所以任何来源的 schema 都要补成合法的 JSON Schema：非对象/缺 type/缺 properties 一律补
     * `type=object` 与 `properties={}`；已经是合法对象原样放行（其余关键字如 required/enum 保留）。
     */
    private fun normalizeSchema(raw: JsonObject?): JsonObject {
        val empty = JsonObject(emptyMap())
        val obj = raw ?: return buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", empty)
        }
        val props = obj["properties"] as? JsonObject
        val typed = (obj["type"] as? JsonPrimitive)?.content == "object"
        if (typed && props != null) return obj
        return buildJsonObject {
            obj.forEach { (key, value) ->
                if (key != "type" && key != "properties") put(key, value)
            }
            put("type", JsonPrimitive("object"))
            put("properties", props ?: empty)
        }
    }

    /** 按注册名反查 —— M3 执行管道用它找 `(插件, 工具)`。注册名 `<id>_<tool>`（下划线，见 toolSpecs）。 */
    fun resolve(specs: List<PluginSpec>, toolName: String): Pair<PluginSpec, ToolDecl>? {
        for (spec in specs) {
            for (decl in spec.tools) {
                if ("${spec.id}_${decl.name}" == toolName) return spec to decl
            }
        }
        return null
    }

    /**
     * context 求值：`static` 原样返回；`template` 用 [vars] 替换白名单变量。
     *
     * 变量缺失（例如这一轮拿不到电池读数）时**整条跳过**并记日志 —— 宁可不注入，也不能把
     * `{{device.battery}}` 这种字面量塞进系统提示（模型会当成事实读）。
     */
    fun contextsFor(specs: List<PluginSpec>, vars: Map<String, String>): List<ResolvedContext> {
        val out = mutableListOf<ResolvedContext>()
        for (spec in specs) {
            for (context in spec.context) {
                if (context.source != "template") {
                    out += ResolvedContext(spec.id, context.content)
                    continue
                }
                val missing = mutableListOf<String>()
                val text = renderMode(context.content, vars, missing, NativePluginOps.MODE_RAW)
                if (missing.isNotEmpty()) {
                    PluginLog.skip("${spec.id} context", "变量没有值：${missing.joinToString("、")}")
                    continue
                }
                out += ResolvedContext(spec.id, text)
            }
        }
        return out
    }

    // ---------------------------------------------------------------- M3 执行管道

    /** 全部启用插件的 hooks。引擎每轮取一次，交给 [preExecute] 裁决。 */
    fun hooksFor(specs: List<PluginSpec>): List<Pair<PluginSpec, HookDecl>> =
        specs.flatMap { spec -> spec.hooks.map { spec to it } }

    /**
     * 一次调用前的 hook 裁决（§5，事件 `tools/pre-execute`）。
     *
     * **对每一次工具调用生效，内置工具也算** —— 三个 action 全都只能收紧（deny / 多问一次 /
     * 记一条日志），没有任何一个能放宽审批，所以「管得更宽」不会替用户放行任何东西。
     *
     * [risk] 只有插件工具有（内置工具只有能力档 `tier`，没有风险档），传 null 时 `min_risk`
     * 条件一律不成立 —— 拦内置工具请用 `when.tool` + `when.regex`。
     *
     * 三个条件是 **AND**；同一条 hook 的 `when` 全空就是「所有调用」。命中的第一条 `deny`
     * 立刻返回（后面的 hook 不再看），`require_confirm` 与 `log` 继续扫完。
     */
    fun preExecute(
        hooks: List<Pair<PluginSpec, HookDecl>>,
        toolName: String,
        args: String,
        risk: String?,
    ): HookVerdict = runCatching {
        preExecuteUnsafe(hooks, toolName, args, risk)
    }.getOrElse { error ->
        // AUTO deliberately ignores require_confirm hints. A failed guard must therefore
        // reject this call rather than returning a hint that would silently allow it.
        PluginLog.skip("hook 裁决（$toolName）", error::class.java.simpleName)
        HookVerdict(deny = true, message = "插件规则检查未完成，本次调用未执行。")
    }

    internal fun hookToolMatches(conditionTool: String, toolName: String): Boolean {
        val len = conditionTool.length
        if (len != toolName.length) return false
        for (i in 0 until len) {
            val ch = conditionTool[i]
            if ((if (ch == '.') '_' else ch) != toolName[i]) return false
        }
        return true
    }

    private fun preExecuteUnsafe(
        hooks: List<Pair<PluginSpec, HookDecl>>,
        toolName: String,
        args: String,
        risk: String?,
    ): HookVerdict {
        var requireConfirm = false
        var boundedArguments: CharSequence? = null
        for ((spec, hook) in hooks) {
            if (hook.on != HOOK_EVENT) continue
            val condition = hook.`when`
            // when.tool 归一化（FEEDBACK-v0.8.97 #1 连带）：存量 manifest 里的 hook 引用是点号形式
            // （`apk-forensics.strings_hunt`），注册名 0.8.107 起是下划线形式 —— 把引用里的点号
            // 转成下划线再比，两边写法都认。
            val conditionTool = condition.tool
            if (conditionTool != null && !hookToolMatches(conditionTool, toolName)) continue
            val minRisk = condition.minRisk
            if (minRisk != null && (risk == null || riskRank(risk) < riskRank(minRisk))) continue
            val pattern = condition.regex
            if (pattern != null) {
                if (pattern.length > 1024 || args.length > 1_048_576) {
                    return HookVerdict(deny = true, message = "插件规则或参数超过检查上限，本次调用未执行。")
                }
                val simpleMatch = NativeToolsExtra.matchSimpleHookRegex(pattern, args)
                if (simpleMatch != null) {
                    if (!simpleMatch) continue
                } else {
                    // 每条 pattern 只编译一次（仓库规矩：不在循环里 `Regex(...)`）。编译失败的
                    // pattern 装不进缓存，所以拿不到就再试一次、失败就跳过这条 hook 并说出来 ——
                    // 校验器在安装时已经拦过一遍（REGEX_INVALID），走到这里说明目录是手拷进去的。
                    val regex = HOOK_REGEX[pattern]
                        ?: runCatching { Regex(pattern) }.getOrNull()?.also { HOOK_REGEX[pattern] = it }
                    if (regex == null) {
                        PluginLog.skip("${spec.id} hook", "regex 编译失败：$pattern")
                        return HookVerdict(deny = true, message = "插件规则无效，本次调用未执行。")
                    }
                    val target = boundedArguments ?: HookMatchBudget().wrap(args).also { boundedArguments = it }
                    if (!regex.containsMatchIn(target)) continue
                }
            }
            when (hook.action) {
                "deny" -> return HookVerdict(
                    deny = true,
                    message = hook.message ?: "插件「${spec.displayName.zh}」禁止调用 $toolName。",
                )
                "require_confirm" -> requireConfirm = true
                "log" -> PluginLog.hook(spec.id, hook.message ?: toolName)
            }
        }
        return HookVerdict(requireConfirm = requireConfirm)
    }

    /**
     * 执行一个插件工具（§5 接线点 B）：求值模板 → 发 http / 跑 shell → 按 `response` 整形返回。
     *
     * **env 的值只在这个函数里出现**（§0.5）：调用方（引擎）只交出 `(spec, decl, args)`，拿不到
     * `env.json`，也就没有机会把它写进日志或 payload。失败信息只说**哪个变量没值**，绝不回显
     * 渲染后的 url / header / command —— 那里面可能正躺着凭据。
     */
    suspend fun execute(spec: PluginSpec, decl: ToolDecl, args: JsonObject): ToolResult {
        val store = runCatching { Core.plugins }.getOrNull()
            ?: return ToolResult.failure("插件系统还没初始化，${spec.id}_${decl.name} 现在跑不了。")
        val dir = store.dirOf(spec.id)
        // 存下来的 env 覆盖 manifest 里的默认值；两者都没有的**不放进表**，好让渲染时报「没值」
        // 而不是悄悄发一个空 token 出去。
        val stored = runCatching { store.env(spec.id) }.getOrDefault(emptyMap())
        val vars = buildMap {
            for ((key, value) in args) put(key, jsonText(value))
            for (declared in spec.env) {
                val value = stored[declared.name] ?: declared.defaultValue
                if (!value.isNullOrEmpty()) put("env.${declared.name}", value)
            }
            put("plugin_dir", dir.absolutePath)
        }
        return when (decl.exec.type) {
            "http" -> http(spec, decl, vars)
            "shell" -> shell(spec, decl, vars, dir, (args["observe_paths"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.content?.let(::File)?.takeIf { file -> file.isAbsolute }
            })
            // 校验器在安装时就拒了这两种以外的 type（EXEC_TYPE_UNSUPPORTED）；能走到这里说明
            // 目录是手拷进去的、没过安装校验 —— 所以这是一条真实的失败，不是兜底。
            else -> ToolResult.failure("exec.type=「${decl.exec.type}」v1 不支持（只有 http / shell）")
        }
    }

    private suspend fun http(spec: PluginSpec, decl: ToolDecl, vars: Map<String, String>): ToolResult {
        val exec = decl.exec
        if (exec.url.isNullOrBlank()) {
            return ToolResult.failure("插件「${spec.displayName.zh}」的 ${decl.name} 是 http 但没写 url")
        }
        val missing = mutableListOf<String>()
        // url 里的替换值百分号编码，header / body 原样：编码会把 `Bearer x` 变成 `Bearer+x`。
        val url = renderMode(exec.url, vars, missing, NativePluginOps.MODE_URL_ENCODE, ::urlEncode)
        // header 值**不做 URL 编码**（`Bearer x` 不能变成 `Bearer+x`），但必须挡掉换行：
        // OkHttp 遇到 CR/LF 会抛 IllegalArgumentException（issue #34 的补充）。
        // 模型给的参数里带换行是很可能的，所以这里把换行压成空格而不是让它炸在 header()。
        val headers = exec.headers.entries.associate { (name, value) ->
            renderMode(name, vars, missing, NativePluginOps.MODE_RAW) to
                renderMode(value, vars, missing, NativePluginOps.MODE_HEADER_SAFE, transform = ::headerSafe)
        }
        // body 按**位置**处理（issue #34）：字符串里转义、数字位置原样。
        val body = exec.body?.let {
            renderMode(it, vars, missing, NativePluginOps.MODE_JSON_AWARE, jsonAware = ::jsonEscapeIfInString)
        }
        if (missing.isNotEmpty()) return missingFailure(spec, decl, missing)

        val method = (exec.method ?: "GET").uppercase()
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        // OkHttp 不允许 GET/HEAD 带 body；其余方法必须带（空的也带，很多接口要求 Content-Length）。
        val permitsBody = method in METHODS_WITH_BODY
        if (permitsBody) {
            val declaredType = headers.keys.any { it.equals("Content-Type", ignoreCase = true) }
            val mediaType = if (declaredType) null else JSON_MEDIA_TYPE
            builder.method(method, (body ?: "").toRequestBody(mediaType))
        } else {
            builder.method(method, null)
        }

        val timeoutMs = exec.timeoutSeconds.coerceIn(1, 600) * 1000L
        // 每次调用单独设 callTimeout：`timeout_seconds` 是每个工具自己的（与 MCP 那边同一个办法）。
        // 默认 30s 直接复用预建实例，省去每次调用复制 OkHttpClient 与拦截器列表。
        val client = if (timeoutMs == DEFAULT_HTTP_TIMEOUT_MS) {
            DEFAULT_CALL_HTTP_CLIENT
        } else {
            HTTP_CLIENT.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        }
        val call = client.newCall(builder.build())
        return withContext(Dispatchers.IO) {
            try {
                call.readCancellable { response ->
                    val raw = readCapped(response.body)
                    shapeBytes(raw.bytes, raw.size, response.code, response.isSuccessful, exec.response)
                }
            } catch (error: IOException) {
                // 取消不是"网络失败"（issue #56 R5）：`call.cancel()` 会让 OkHttp 抛
                // `IOException("Canceled")`，如果当成普通失败吞掉，协程不会取消、整轮 run 继续跑，
                // 「点停即停」就失效了。这里把它还原成 CancellationException。
                if (call.isCanceled()) throw CancellationException("已停止")
                ToolResult.failure("请求失败：${error.message ?: error::class.java.simpleName}")
            }
        }
    }

    private suspend fun shell(
        spec: PluginSpec,
        decl: ToolDecl,
        vars: Map<String, String>,
        dir: File,
        observePaths: List<File>,
    ): ToolResult {
        val exec = decl.exec
        if (exec.command.isNullOrBlank()) {
            return ToolResult.failure("插件「${spec.displayName.zh}」的 ${decl.name} 是 shell 但没写 command")
        }
        val missing = mutableListOf<String>()
        // shell 里的替换值一律单引号包住（与 ShellTools 的 quote 同一套）：模型给的字符串不该
        // 变成第二条命令。代价是「一个参数里塞多个 flag」的模板不管用了 —— 那种插件得把固定
        // 部分写在 command 里。
        val command = renderMode(exec.command, vars, missing, NativePluginOps.MODE_SHELL_QUOTE, ::shellQuote)
        val rawCwd = exec.cwd?.takeIf { it.isNotBlank() }?.let {
            renderMode(it, vars, missing, NativePluginOps.MODE_RAW)
        } ?: dir.absolutePath
        if (missing.isNotEmpty()) return missingFailure(spec, decl, missing)

        val cwd = shellQuote(rawCwd)
        val label = if (exec.needsRoot) "root" else "local(app)"
        // 固定 local 档，只有 needsRoot 才走 root（引擎那边已经按 TIER_ROOT 把过关）。
        // **工作目录交给 ProcessBuilder**（Shell.local 的 cwd 参数），不再拼 `cd X &&`：
        // 少一层命令拼接，命令本身直接进 shell。
        val workDir = java.io.File(rawCwd.trim())
        return observeFileChanges(fileObservationRoots(runCatching { workspaceDir(Core.appContext) }.getOrNull(), command, observePaths, workDir)) {
            val result = try {
                withTimeout(exec.timeoutSeconds.coerceIn(1, 600) * 1000L) {
                    if (exec.needsRoot) {
                        // root 通道没有 cwd 参数，仍用 cd 前缀（su 起的是另一棵进程树）。
                        Shell.root("cd $cwd && $command")
                    } else {
                        // 插件清单可以声明解释器：`sh` 直接走系统 sh（跳过"先试 bash 被 seccomp
                        // 杀掉再回退"的那一次），缺省仍是 auto = 双接口（先 bash、失败退 sh）。
                        Shell.local(
                            command,
                            shell = exec.shell?.trim()?.lowercase().orEmpty().ifBlank { "auto" },
                            cwd = workDir,
                        )
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                // 必须在这里翻成普通失败：TimeoutCancellationException 也是 CancellationException，
                // 抛上去会被引擎当成「用户点了停止」，整轮 run 就没了。
                return@observeFileChanges ToolResult.failure("[$label] 命令超时（${exec.timeoutSeconds}s）已终止")
            }
            val limit = (exec.response?.maxChars ?: DEFAULT_MAX_CHARS).coerceAtLeast(100)
            val prefix = "[$label] exit=${result.exitCode}\n"
            // render() 自己带截断标记，所以这里只给它一个上限，不自己再截一次。
            val rendered = result.render(limit)
            if (result.ok) {
                ToolResult.success(prefix + rendered)
            } else {
                ToolResult.failure(prefix + rendered)
            }
        }
    }

    /**
     * 把响应整形成给模型看的文本：非 2xx 直接算失败，`pick` 取子集，最后按 `max_chars` 截断。
     *
     * `pick` 落空**不回退成整份响应** —— 那正是 pick 要防的体积失控，而且「路径不对」和「接口
     * 返回了别的东西」是两种要分开看的失败。引擎另有 8000 字的总上限（`MAX_TOOL_OUTPUT`）。
     */
    internal fun shapeBytes(
        bytes: ByteArray,
        size: Int = bytes.size,
        code: Int,
        ok: Boolean,
        response: ResponseDecl?,
    ): ToolResult {
        val limit = (response?.maxChars ?: DEFAULT_MAX_CHARS).coerceAtLeast(100)
        NativePluginOps.shapeBytes(bytes, size, code, ok, response?.pick, limit)?.let { return it }
        return shape(String(bytes, 0, size, Charsets.UTF_8), code, ok, response)
    }

    internal fun shape(raw: String, code: Int, ok: Boolean, response: ResponseDecl?): ToolResult {
        val limit = (response?.maxChars ?: DEFAULT_MAX_CHARS).coerceAtLeast(100)
        val prefix = "[HTTP $code]\n"
        if (!ok) return ToolResult.failure(prefix + truncate(raw, limit))
        val path = response?.pick
        if (path.isNullOrBlank()) {
            return ToolResult.success(prefix + truncate(if (raw.isBlank()) "(无响应体)" else raw, limit))
        }
        // 「解析成功」不等于「是 JSON」：kotlinx 会把 `<html>boom</html>` 这种裸文本也读成一个
        // 字面量 JsonPrimitive（实测），于是它会落到下面「路径落空」那一支，报成「响应里没有
        // pick=items.0 这条路径」—— 模型读到的是「接口结构变了」，而真相是接口压根没返回 JSON。
        // 所以容器类型才算可 pick，两种失败必须分开说。
        val nativePicked = NativePluginOps.shapePick(raw, path, limit)
        when (nativePicked) {
            is NativePluginOps.ShapePickOutcome.Ok -> return ToolResult.success(prefix + nativePicked.text)
            NativePluginOps.ShapePickOutcome.NotJsonContainer -> return ToolResult.failure(
                prefix + "响应不是 JSON，没法按 pick=「$path」取值。开头 200 字：${raw.take(200)}",
            )
            NativePluginOps.ShapePickOutcome.PathMissing -> return ToolResult.failure(
                prefix + "响应里没有 pick=「$path」这条路径。开头 200 字：${raw.take(200)}",
            )
            null -> Unit
        }
        val parsedElement = runCatching { Json.parseCoreValue(raw) }.getOrNull()
        if (parsedElement !is JsonObject && parsedElement !is JsonArray) {
            return ToolResult.failure(
                prefix + "响应不是 JSON，没法按 pick=「$path」取值。开头 200 字：${raw.take(200)}",
            )
        }
        val picked = pickPath(parsedElement, path)
            ?: return ToolResult.failure(
                prefix + "响应里没有 pick=「$path」这条路径。开头 200 字：${raw.take(200)}",
            )
        return ToolResult.success(prefix + truncate(picked.toString(), limit))
    }

    /**
     * 点路径取子集：`items.0.name`。数组下标就是数字段，没有 `[]` 语法（v1 只做点路径）。
     * 任一段落空返回 null。
     */
    internal fun pickPath(root: JsonElement, path: String): JsonElement? {
        var node: JsonElement? = root
        var start = 0
        val len = path.length
        while (start <= len) {
            val dot = path.indexOf('.', start)
            val end = if (dot < 0) len else dot
            val key = trimSubrange(path, start, end)
            if (key.isNotEmpty()) {
                node = when (val current = node) {
                    is JsonObject -> current[key]
                    is JsonArray -> key.toIntOrNull()?.let { current.getOrNull(it) }
                    else -> null
                }
                if (node == null) return null
            }
            if (dot < 0) break
            start = dot + 1
        }
        return node
    }

    private fun trimSubrange(text: String, start: Int, end: Int): String {
        var s = start
        var e = end
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return if (s >= e) "" else text.substring(s, e)
    }

    /**
     * 模板求值。[transform] 是「值进模板之前怎么处理」：url 用百分号编码、shell 用单引号、
     * header / body 原样。缺值时**保留字面量**并把键收进 [missing]，由调用方一次性报错 ——
     * 与 [contextsFor] 同一个纪律：宁可不发，也不把 `{{env.TOKEN}}` 这种字面量发出去。
     */
    private val identityTransform: (String) -> String = { it }
    private val headerSafeRef: (String) -> String = ::headerSafe
    private val shellQuoteRef: (String) -> String = ::shellQuote
    private val urlEncodeRef: (String) -> String = ::urlEncode
    private val jsonEscapeRef: (String, Boolean) -> String = ::jsonEscapeIfInString

    private fun renderMode(
        template: String,
        vars: Map<String, String>,
        missing: MutableList<String>,
        mode: Int,
        transform: (String) -> String = identityTransform,
        jsonAware: ((value: String, inString: Boolean) -> String)? = null,
    ): String {
        if (!template.contains("{{")) return template
        NativePluginOps.renderTemplate(template, vars, missing, mode)?.let { return it }
        return render(template, vars, missing, transform, jsonAware)
    }

    internal fun render(
        template: String,
        vars: Map<String, String>,
        missing: MutableList<String>,
        transform: (String) -> String = identityTransform,
        /** body 专用：在 JSON 字符串内才转义，数字位置原样（见 [jsonEscapeIfInString]）。 */
        jsonAware: ((value: String, inString: Boolean) -> String)? = null,
    ): String {
        if (!template.contains("{{")) return template
        val nativeMode = when {
            jsonAware == null && transform === identityTransform -> NativePluginOps.MODE_RAW
            jsonAware == null && transform == urlEncodeRef -> NativePluginOps.MODE_URL_ENCODE
            jsonAware == null && transform == shellQuoteRef -> NativePluginOps.MODE_SHELL_QUOTE
            jsonAware == null && transform == headerSafeRef -> NativePluginOps.MODE_HEADER_SAFE
            jsonAware == jsonEscapeRef && transform === identityTransform -> NativePluginOps.MODE_JSON_AWARE
            else -> null
        }
        if (nativeMode != null) {
            NativePluginOps.renderTemplate(template, vars, missing, nativeMode)?.let { return it }
        }
        var cursor = 0
        var inString = false
        fun stringAt(index: Int): Boolean {
            while (cursor < index && cursor < template.length) {
                val ch = template[cursor++]
                if (ch == JSON_BACKSLASH) cursor++ else if (ch == '"') inString = !inString
            }
            return inString
        }
        return TEMPLATE_VAR.replace(template) { match ->
        val key = match.groupValues[1]
        val value = vars[key]
        if (value == null) {
            if (key !in missing) missing += key
            match.value
        } else if (jsonAware != null) {
            jsonAware(value, stringAt(match.range.first))
        } else {
            transform(value)
        }
        }
    }

    /**
     * header 值里不许有换行：OkHttp 遇到 CR/LF 会抛 `IllegalArgumentException`，
     * 而模型给的参数里带换行是很可能的。这里压成空格，而不是让它炸在 header()。
     *
     * 用字符码判断（13 = CR，10 = LF），不写转义字面量。
     */
    internal fun headerSafe(value: String): String {
        NativePluginOps.transformText(value, NativePluginOps.MODE_HEADER_SAFE)?.let { return it }
        if (value.none { it.code == 13 || it.code == 10 }) return value
        val out = StringBuilder(value.length)
        for (ch in value) {
            out.append(if (ch.code == 13 || ch.code == 10) ' ' else ch)
        }
        return out.toString()
    }

    /** JSON 里的反斜杠字符（写成字符码，避免这一行本身要转义）。 */
    private val JSON_BACKSLASH = 92.toChar()

    /**
     * [index] 这个位置在不在一个 JSON 字符串里（从前往后数**未转义**的双引号，奇数即在里面）。
     *
     * 为什么需要（issue #34）：`http` 的 body 里既有字符串位置 `{"query":"{{q}}"}`，
     * 也有数字位置 `{"max_results":{{count}}}`。整段统一转义会把 `8` 变成字符串 `"8"`
     * （接口 400）；一律不转义则查询词含双引号时把 JSON 弄坏（`他说"你好"` ⇒ 400）。
     * 所以只能按**位置**决定。
     */
    internal fun isInsideJsonString(template: String, index: Int): Boolean {
        NativePluginOps.isInsideJsonString(template, index)?.let { return it }
        var quotes = 0
        var i = 0
        while (i < index && i < template.length) {
            val ch = template[i]
            if (ch == JSON_BACKSLASH) i++ else if (ch == '"') quotes++
            i++
        }
        return quotes % 2 == 1
    }

    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * 在 JSON 字符串内部就转义；在数字 / 字面量位置原样返回。
     *
     * 只处理会破坏 JSON 的字符：双引号、反斜杠、换行、制表、其余控制字符。
     */
    internal fun jsonEscapeIfInString(value: String, inString: Boolean): String {
        if (!inString) return value
        NativePluginOps.transformText(value, NativePluginOps.MODE_JSON_ESCAPE)?.let { return it }
        val out = StringBuilder(value.length + 8)
        for (ch in value) {
            when {
                ch == '"' -> out.append(JSON_BACKSLASH).append('"')
                ch == JSON_BACKSLASH -> out.append(JSON_BACKSLASH).append(JSON_BACKSLASH)
                ch.code == 10 -> out.append(JSON_BACKSLASH).append('n')
                ch.code == 13 -> out.append(JSON_BACKSLASH).append('r')
                ch.code == 9 -> out.append(JSON_BACKSLASH).append('t')
                ch < ' ' -> {
                    val code = ch.code
                    out.append(JSON_BACKSLASH).append("u00")
                        .append(HEX_DIGITS[(code ushr 4) and 0xf])
                        .append(HEX_DIGITS[code and 0xf])
                }
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun missingFailure(spec: PluginSpec, decl: ToolDecl, missing: List<String>): ToolResult {
        val names = missing.joinToString("、") { "{{$it}}" }
        val envNames = missing.filter { it.startsWith("env.") }.map { it.removePrefix("env.") }
        val hint = if (envNames.isEmpty()) "" else "（去插件页填：${envNames.joinToString("、")}）"
        return ToolResult.failure("插件「${spec.displayName.zh}」的 ${decl.name} 缺少变量 $names$hint")
    }

    private fun truncate(text: String, limit: Int): String =
        if (text.length > limit) {
            text.take(limit) + "\n…（响应共 ${text.length} 字，已截断：只保留前 $limit 字）"
        } else {
            text
        }

    private fun riskRank(risk: String): Int = ManifestValidator.rank(risk)

    /** 模型实参进模板时的字面量：字符串取内容（不带引号），其余用紧凑 JSON。 */
    private fun jsonText(element: JsonElement): String = when (element) {
        is JsonPrimitive -> if (element.isString) element.content else element.toString()
        else -> element.toString()
    }

    private fun urlEncode(value: String): String =
        NativePluginOps.transformText(value, NativePluginOps.MODE_URL_ENCODE)
            ?: URLEncoder.encode(value, "UTF-8")

    /** 单引号包住；唯一不能被单引号容纳的字符闭引号、转义、再开引号。 */
    private fun shellQuote(value: String): String =
        NativePluginOps.transformText(value, NativePluginOps.MODE_SHELL_QUOTE)
            ?: ("'" + value.replace("'", "'\\''") + "'")

    internal class CappedBytes(val bytes: ByteArray, val size: Int)

    private val EMPTY_CAPPED_BYTES = CappedBytes(ByteArray(0), 0)

    private class NoCopyByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun asCappedBytes(): CappedBytes = CappedBytes(buf, count)
    }

    /**
     * 最多读进内存多少字节。`body.string()` 会先把整份响应拉进来再谈截断，一个指向大文件的
     * url 就能把应用 OOM 掉 —— 与 WebTools 的 `MAX_FETCH_BYTES` 同一个理由、同一个量级。
     */
    private fun readCapped(body: ResponseBody?): CappedBytes {
        if (body == null) return EMPTY_CAPPED_BYTES
        val declaredLength = body.contentLength()
        if (declaredLength == 0L) return EMPTY_CAPPED_BYTES
        return body.byteStream().use { input ->
            if (declaredLength in 1L..MAX_RESPONSE_BYTES.toLong()) {
                val target = ByteArray(declaredLength.toInt())
                var offset = 0
                while (offset < target.size) {
                    val read = input.read(target, offset, target.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                return@use CappedBytes(target, offset)
            }
            val initialCap = if (declaredLength > MAX_RESPONSE_BYTES) MAX_RESPONSE_BYTES else 8 * 1024
            val out = NoCopyByteArrayOutputStream(initialCap)
            val buffer = ByteArray(8 * 1024)
            while (out.size() < MAX_RESPONSE_BYTES) {
                val room = (MAX_RESPONSE_BYTES - out.size()).coerceAtMost(buffer.size)
                val read = input.read(buffer, 0, room)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            out.asCappedBytes()
        }
    }
}

/**
 * `{{x}}` / `{{env.NAME}}` —— 与校验器同一套写法。
 *
 * **by lazy**（真机 0.8.112/113 复测）：非 lazy 的顶层 val 进门面类 `PluginRuntimeKt` 的
 * `<clinit>`；clinit 里任何一步抛异常就把这个类**永久毒化**（首错 ExceptionInInitializerError、
 * 之后每次引用 NoClassDefFoundError，截图实锤）。lazy 把初始化推迟到第一次真正用它的调用点 ——
 * 那些点全在 runCatching 兜底里（preExecute/render/http），炸了只是一次工具失败，类不被毒化。
 */
private val TEMPLATE_VAR by lazy { Regex("""\{\{\s*([A-Za-z_][A-Za-z0-9_.]*)\s*\}\}""") }

/** hook 的 `when.regex` 编译缓存：同一条 pattern 只编译一次。同 [TEMPLATE_VAR] 的理由 by lazy。 */
private val HOOK_REGEX by lazy { ConcurrentHashMap<String, Regex>() }

private const val HOOK_EVENT = "tools/pre-execute"
private val METHODS_WITH_BODY = setOf("POST", "PUT", "PATCH", "DELETE")

private const val DEFAULT_MAX_CHARS = 8000
private const val DEFAULT_HTTP_TIMEOUT_MS = 30_000L

private const val MAX_RESPONSE_BYTES = 1024 * 1024

/**
 * **必须 `by lazy`**（0.8.100 真机实测的教训）：顶层 val 会进本文件门面类 `PluginRuntimeKt` 的
 * `<clinit>`。触发点在引擎分发处：每条工具调用先过 [preExecute]，它碰顶层 [HOOK_REGEX]；[execute]
 * 里的 [render]/[http] 碰 [TEMPLATE_VAR]/[HTTP_CLIENT] —— 任一处都会触发门面类初始化。
 * `OkHttpClient.Builder()
        .addNetworkInterceptor(com.suixing.agent.llm.PublicCredentialGuard()).build()` / `toMediaType()` 在这台真机的 ART 上初始化失败 ⇒ 第一次
 * `ExceptionInInitializerError`、之后每次引用都是 `NoClassDefFoundError: …PluginRuntimeKt`，
 * 而 [preExecute] 不在任何 `runCatching` 里 ⇒ **整轮 run 被掀翻**（用户看到「对话自己停了」+ 红字）。
 * lazy 把 okhttp 的初始化推迟到真正发 http 那一刻：那一步在引擎的 `runCatching` 里，失败只是一条
 * 工具失败消息，不会带走整轮。JVM 单测里这段初始化是好的（453/453），所以这条只能靠真机发现。
 */
private val JSON_MEDIA_TYPE by lazy { "application/json; charset=utf-8".toMediaType() }

/**
 * 插件 http 的公共客户端。`followSslRedirects = false` 是故意的：https → http 的跳转会把
 * `Authorization` 一起带过去（OkHttp 只在同源时剥 header），而插件的 url 是别人写的。
 * 同样 `by lazy`，理由见 [JSON_MEDIA_TYPE] 的注释。
 */
private val HTTP_CLIENT by lazy {
    OkHttpClient.Builder()
        .addNetworkInterceptor(com.suixing.agent.llm.PublicCredentialGuard())
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()
}

private val DEFAULT_CALL_HTTP_CLIENT by lazy {
    HTTP_CLIENT.newBuilder().callTimeout(DEFAULT_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
}

/** 读管道里的「跳过」也要说出来（§0.4 失败要显式）—— 落到 fx-trace 同级的日志习惯里。 */
private object PluginLog {
    fun skip(name: String, why: String) {
        android.util.Log.w("SuixingPlugins", "跳过 $name：$why")
        // 这台真机 logcat 读不出来（adb logcat 报 read failure），兜底的 cause 链只写 logcat
        // 就等于没写 —— 同 fx-trace/scroll-diag 一样落文件，复现一次就能拉出来点名真凶。
        try { appendPluginTrace("跳过 $name：$why") } catch (_: Throwable) {}
    }

    fun hook(pluginId: String, message: String) {
        android.util.Log.i("SuixingPlugins", "hook（$pluginId）：$message")
        try { appendPluginTrace("hook（$pluginId）：$message") } catch (_: Throwable) {}
    }
}

/**
 * 插件链路的取证日志（有界、循环截断），与 fx-trace.log 同级同格式习惯。
 *
 * **追加写，不读全文**（0.8.326）：原来每次都是「`readText()` 读整个文件 +
 * `writeText()` 重写一遍」，而调用点全在**主线程**（`preExecute` 的 log action、
 * toolSpecs 重名跳过、`logPluginError`）—— 插件开了 log hook 时每个匹配调用都付一次。
 * 现在走 `File.appendText`（O_APPEND），只在**超过上限时才轮转一次**。
 *
 * `SimpleDateFormat` 不是线程安全的，但每次调用新建一个又太浪费；用 ThreadLocal。
 */
private val TRACE_STAMP = object : ThreadLocal<java.text.SimpleDateFormat>() {
    override fun initialValue() =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
}

/** 超过这个大小就轮转（把旧的挪到 `.1`）。 */
private const val TRACE_MAX_BYTES = 64 * 1024

/** 换行符（写成字符码，避免这一行本身要转义）。 */
private val NL_CHAR = 10.toChar()

internal fun appendPluginTrace(line: String) {
    TRACE_LINES.trySend(line.take(16_384))
}

/** Diagnostics stay bounded even if storage is stalled; one IO consumer serializes rotation. */
private val TRACE_LINES: Channel<String> by lazy {
    Channel<String>(128, onBufferOverflow = BufferOverflow.DROP_OLDEST).also { lines ->
        Core.appScope.launch(Dispatchers.IO) {
            for (line in lines) writePluginTrace(line)
        }
    }
}

private fun writePluginTrace(line: String) {
    val app = Core.appContext
    val file = java.io.File(app.filesDir, "plugin-trace.log")
    val stamp = TRACE_STAMP.get()?.format(java.util.Date()).orEmpty()
    try {
        // 只 stat 不读内容：超过上限才轮转。
        if (file.length() > TRACE_MAX_BYTES) {
            val old = java.io.File(app.filesDir, "plugin-trace.log.1")
            old.delete()
            file.renameTo(old)
        }
        file.appendText("$stamp $line" + NL_CHAR)
    } catch (_: Throwable) {}
}

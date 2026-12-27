package com.suixing.agent.plugins

import com.suixing.agent.core.AtomicFiles
import com.suixing.agent.core.decodeCoreValue
import com.suixing.agent.data.ChatStore
import com.suixing.agent.data.NativeChatMeta
import com.suixing.agent.data.NativeConfigStores
import com.suixing.agent.data.SecretBox
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 插件的唯一写入口（HOST-DEV §3/§4）：安装 / 确认 / 启停 / 卸载 / 写 env。
 *
 * **真源是目录**（`files/plugins/<id>/`），`.known_plugins.json` 只是列表缓存 —— 所以 [list] 先
 * 扫目录、再拿缓存做差量修正：目录里有而缓存里没有的（别人手动拷进去、上次写到一半被杀）照样
 * 列出来，缓存里有而目录没了的直接丢掉并回写。杀进程不丢状态靠的是每个插件自己的 `state.json`。
 *
 * 三个安全点，改这个文件时别弄丢：
 * 1. **zip-slip**：解压前用 canonicalPath 卡住每个条目，包里的 `../` 或绝对路径一律丢弃 ——
 *    否则一个恶意 zip 可以往 filesDir 外面写文件。
 * 2. **env.json 的权限**：0600（只有本应用可读），写盘后立刻 chmod。
 * 3. **包内的 env.json / state.json 一律丢弃**：那两个文件由宿主写，包里带一份就是想改自己的
 *    凭据或伪造启用位。
 */
class PluginStore(private val baseDir: File) {

    companion object {
        const val MANIFEST_FILE = "manifest.json"
        const val INSTRUCTIONS_FILE = "INSTRUCTIONS.md"
        const val STATE_FILE = "state.json"
        const val ENV_FILE = "env.json"
        const val KNOWN_FILE = ".known_plugins.json"
        const val TRASH_DIR = ".trash"

        /** 卸载宽限（开放问题#2 拍板）：进 .trash 放 7 天，之后由下一次卸载顺手清掉。 */
        const val TRASH_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        /** 0600：只有本应用能读写。 */
        private const val MODE_PRIVATE_RW = 384
        private const val MAX_REMOTE_ZIP_BYTES = 8L * 1024 * 1024
        private val downloadClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }

    private data class CachedEnv(
        val statKey: ChatStore.MetaKey?,
        val encrypted: Map<String, String>,
        val crypto: SecretBox.Crypto,
        val plain: Map<String, String>,
    )

    private data class CachedSpec(
        val statKey: ChatStore.MetaKey,
        val spec: PluginSpec,
    )

    private val envCache = ConcurrentHashMap<String, CachedEnv>()
    private val specCache = ConcurrentHashMap<String, CachedSpec>()

    private fun pluginDir(id: String) = File(baseDir, id)

    /**
     * 一个插件的目录（绝对路径）。**路径算术，不碰磁盘** —— 所以不是 suspend，也不校验它存在。
     *
     * 给执行管道用：`{{plugin_dir}}` 与 shell 的默认 cwd 都是它（M3）。目录不存在时执行会自己失败，
     * 这里不必先 stat 一次。
     */
    fun dirOf(id: String): File = pluginDir(id)

    /**
     * 列出现有插件：**先扫目录**（真源），再用 [KNOWN_FILE] 差量修正。
     *
     * 扫出来的每个目录都要给出 `spec`（解析失败就是 null + 一条 SCHEMA_INVALID），绝不静默跳过 ——
     * 一个装坏了的插件必须出现在列表里、带着原因，而不是凭空消失让用户以为没装上（§0.4）。
     */
    suspend fun list(): List<PluginEntry> = withContext(Dispatchers.IO) {
        baseDir.mkdirs()
        val installedToolNames = mutableSetOf<String>()
        val dirs = baseDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
        val entries = dirs.map { dir ->
            val issues = mutableListOf<PluginIssue>()
            val manifest = File(dir, MANIFEST_FILE)
            val result = decodeSpecResult(dir.name, manifest)
            val spec = if (result != null) {
                result
                    .onFailure {
                        issues += PluginIssue(
                            ReasonCode.SCHEMA_INVALID, Severity.ERROR,
                            "manifest.json 读不出来：${it.message ?: it::class.java.simpleName}",
                        )
                    }
                    .getOrNull()
            } else {
                issues += PluginIssue(ReasonCode.SCHEMA_INVALID, Severity.ERROR, "目录里没有 manifest.json")
                null
            }
            // 已装插件的注册名，用来查重（同名工具两个插件不能共存）。分隔符下划线，见 PluginRuntime。
            spec?.tools?.forEach { installedToolNames += "${spec.id}_${it.name}" }
            PluginEntry(
                id = dir.name,
                dir = dir,
                spec = spec,
                state = readState(dir),
                level = levelOf(dir, spec),
                issues = issues,
            )
        }.sortedBy { it.id }

        // 差量修正：缓存只是缓存。目录里多的补进去，少的删掉，然后回写。
        val known = readKnown()
        val ids = entries.map { it.id }
        if (known.ids.toSet() != ids.toSet()) writeKnown(KnownPlugins(ids = ids, updatedAt = System.currentTimeMillis()))
        entries
    }

    /** 单个插件的 manifest（读不出来返回 null）。给详情页与运行时用。 */
    suspend fun readSpec(id: String): PluginSpec? = withContext(Dispatchers.IO) {
        val manifest = File(pluginDir(id), MANIFEST_FILE)
        decodeSpecResult(id, manifest)?.getOrNull()
    }

    /**
     * 安装：解压到临时目录 → 校验 → 落进 `plugins/<id>/`，返回**白盒数据（未启用）**。
     *
     * 只解压与校验，**不写 state.json**：写它的是 [confirmInstall]（用户在白盒页点过头之后）。
     * 所以「装完还没确认」和「确认了但停用」在 `state.json` 里是分得开的：前者的 `installedAt`
     * 是 0（默认值），后者有真实时间。
     */
    suspend fun install(
        fromZip: File,
        builtinToolNames: Set<String> = emptySet(),
        replaceExisting: Boolean = false,
    ): InstallResult = withContext(Dispatchers.IO) {
        baseDir.mkdirs()
        val staging = File(baseDir, ".staging-${System.currentTimeMillis()}")
        val discarded = mutableListOf<String>()
        try {
            if (!staging.mkdirs()) {
                return@withContext failed("SCHEMA_INVALID", "建不了临时目录，检查存储空间")
            }
            val bad = extract(fromZip, staging, discarded)
            if (bad.isNotEmpty()) {
                return@withContext failed(
                    "DANGEROUS_PATTERN",
                    "压缩包里有指向目录外的条目，已拒绝：${bad.take(3).joinToString("、")}",
                )
            }
            // manifest 可以在根，也可以在一层子目录里（打包时多套了一层文件夹很常见）。
            val folder = locateManifestFolder(staging)
                ?: return@withContext failed("SCHEMA_INVALID", "压缩包里找不到 manifest.json")
            val dirName = folder.name
            val manifestText = File(folder, MANIFEST_FILE).readText()
            val candidateId = runCatching {
                PluginJson.decodeCoreValue<PluginSpec>(manifestText).id
            }.getOrNull()
            val installedTools = if (replaceExisting && candidateId != null) {
                installedToolNames(excludingPluginId = candidateId)
            } else {
                installedToolNames()
            }
            val result = ManifestValidator.validate(
                manifestJson = manifestText,
                dirName = dirName,
                builtinToolNames = builtinToolNames,
                installedToolNames = installedTools,
                hasInstructions = File(folder, INSTRUCTIONS_FILE).exists(),
                hasScripts = File(folder, "scripts").isDirectory,
                hasAssets = File(folder, "assets").isDirectory,
            )
            if (!result.ok) return@withContext result

            val id = result.spec!!.id
            val target = pluginDir(id)
            if (target.exists() && !replaceExisting) {
                return@withContext result.copy(
                    issues = result.issues + PluginIssue(
                        ReasonCode.NAME_CONFLICT, Severity.ERROR,
                        "「$id」已经装过了：可勾选「覆盖更新」保留 env 配置升级，或先卸载再装",
                    ),
                )
            }
            var preservedEnv: ByteArray? = null
            var preservedState: ByteArray? = null
            if (target.exists() && replaceExisting) {
                val oldEnv = File(target, ENV_FILE)
                if (oldEnv.isFile) preservedEnv = runCatching { oldEnv.readBytes() }.getOrNull()
                val oldState = File(target, STATE_FILE)
                if (oldState.isFile) preservedState = runCatching { oldState.readBytes() }.getOrNull()
                target.deleteRecursively()
            }
            if (!folder.renameTo(target)) {
                folder.copyRecursively(target, overwrite = true)
                folder.deleteRecursively()
            }
            preservedEnv?.let { bytes ->
                AtomicFiles.writeBytes(File(target, ENV_FILE), bytes) { temp ->
                    try { Os.chmod(temp.absolutePath, MODE_PRIVATE_RW) } catch (_: Throwable) {}
                }
            }
            preservedState?.let { bytes ->
                AtomicFiles.writeBytes(File(target, STATE_FILE), bytes)
            }
            specCache.remove(id)
            envCache.remove(id)
            PluginRuntime.invalidateEnabled()
            // 包里带了宿主该写的文件：已经丢掉，但要说出来（§3）。
            if (discarded.isNotEmpty()) {
                return@withContext result.copy(
                    issues = result.issues + PluginIssue(
                        ReasonCode.SCHEMA_INVALID, Severity.WARNING,
                        "包里的 ${discarded.joinToString("、")} 已丢弃（这两个文件由宿主写）",
                    ),
                )
            }
            result
        } catch (t: Throwable) {
            failed("SCHEMA_INVALID", "安装失败：${t.message ?: t::class.java.simpleName}")
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Downloads a plugin `.zip`/`.sapkg` over HTTP(S) (max 8 MiB) and runs the standard white-box install gate. */
    suspend fun installFromUrl(
        url: String,
        cacheDir: File,
        builtinToolNames: Set<String> = emptySet(),
        replaceExisting: Boolean = false,
    ): InstallResult = withContext(Dispatchers.IO) {
        val cleaned = url.trim()
        val parsed = runCatching { URI(cleaned) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase()
        if (parsed == null || (scheme != "http" && scheme != "https") || parsed.host.isNullOrBlank()) {
            return@withContext failed("SCHEMA_INVALID", "仅支持合法的 http:// 或 https:// 插件包链接")
        }
        cacheDir.mkdirs()
        val tempZip = File(cacheDir, "plugin-url-${System.currentTimeMillis()}.zip")
        try {
            val req = Request.Builder()
                .url(cleaned)
                .header("Accept", "application/zip, application/octet-stream, */*")
                .build()
            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext failed("SCHEMA_INVALID", "下载插件包失败：HTTP ${resp.code}")
                }
                val body = resp.body
                val contentLength = body.contentLength()
                if (contentLength > MAX_REMOTE_ZIP_BYTES) {
                    return@withContext failed("SCHEMA_INVALID", "插件包超过 8 MB 大小限制")
                }
                var total = 0L
                val buf = ByteArray(8192)
                body.byteStream().use { input ->
                    tempZip.outputStream().buffered().use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_REMOTE_ZIP_BYTES) {
                                return@withContext failed("SCHEMA_INVALID", "插件包超过 8 MB 大小限制")
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
            }
            install(tempZip, builtinToolNames = builtinToolNames, replaceExisting = replaceExisting)
        } catch (t: Throwable) {
            failed("SCHEMA_INVALID", "下载安装失败：${t.message ?: t::class.java.simpleName}")
        } finally {
            try { tempZip.delete() } catch (_: Throwable) {}
        }
    }

    /** Creates and validates an in-app template plugin (HTTP or Shell) without needing an external zip tool. */
    suspend fun createTemplatePlugin(
        id: String,
        displayName: String,
        description: String,
        execType: String,
        toolName: String,
        templateValue: String,
        builtinToolNames: Set<String> = emptySet(),
    ): InstallResult = withContext(Dispatchers.IO) {
        val cleanId = id.trim()
        val cleanTool = toolName.trim()
        val cleanTitle = displayName.trim().ifBlank { cleanId }
        val cleanDesc = description.trim().ifBlank { "自定义 $execType 插件" }
        val cleanTarget = templateValue.trim()
        if (cleanTarget.isEmpty()) {
            return@withContext failed("SCHEMA_INVALID", if (execType == "http") "请填写请求 URL 模板" else "请填写 Shell 命令模板")
        }
        val params = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "输入参数")
                })
            })
            put("required", JsonArray(listOf(JsonPrimitive("query"))))
        }
        val exec = if (execType == "http") {
            ExecDecl(
                type = "http",
                method = "GET",
                url = cleanTarget,
                timeoutSeconds = 15,
                response = ResponseDecl(format = "text", maxChars = 8000),
            )
        } else {
            ExecDecl(
                type = "shell",
                command = cleanTarget,
                shell = "sh",
                timeoutSeconds = 15,
            )
        }
        val spec = PluginSpec(
            schemaVersion = 1,
            id = cleanId,
            version = "0.1.0",
            apiVersion = 1,
            displayName = I18nText(zh = cleanTitle),
            description = I18nText(zh = cleanDesc),
            author = "本地创建",
            enabledByDefault = false,
            tools = listOf(
                ToolDecl(
                    name = cleanTool,
                    description = cleanDesc,
                    parameters = params,
                    risk = if (execType == "http") "low" else "medium",
                    exec = exec,
                ),
            ),
        )
        val manifestJson = PluginJson.encodeToString(PluginSpec.serializer(), spec)
        val result = ManifestValidator.validate(
            manifestJson = manifestJson,
            dirName = cleanId,
            builtinToolNames = builtinToolNames,
            installedToolNames = installedToolNames(),
        )
        if (!result.ok) return@withContext result
        val target = pluginDir(cleanId)
        if (target.exists()) {
            return@withContext result.copy(
                issues = result.issues + PluginIssue(
                    ReasonCode.NAME_CONFLICT, Severity.ERROR,
                    "「$cleanId」已经存在，请更换插件 id",
                ),
            )
        }
        baseDir.mkdirs()
        target.mkdirs()
        AtomicFiles.writeBytes(File(target, MANIFEST_FILE), manifestJson.toByteArray(Charsets.UTF_8))
        specCache.remove(cleanId)
        envCache.remove(cleanId)
        result
    }

    /** Exports an installed plugin directory as a clean zip (excluding host-owned state.json & encrypted env.json). */
    suspend fun exportZip(id: String, output: OutputStream): Int = withContext(Dispatchers.IO) {
        val dir = pluginDir(id)
        require(dir.isDirectory) { "插件目录不存在：$id" }
        var count = 0
        ZipOutputStream(output.buffered()).use { zip ->
            val rootPath = dir.canonicalPath + File.separator
            dir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val name = file.name
                if (name == ENV_FILE || name == STATE_FILE || name.startsWith(".")) return@forEach
                val canonical = file.canonicalPath
                if (!canonical.startsWith(rootPath)) return@forEach
                val rel = canonical.removePrefix(rootPath).replace(File.separatorChar, '/')
                zip.putNextEntry(ZipEntry("$id/$rel"))
                file.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
                count++
            }
        }
        count
    }

    /** Reads the tail of plugin-trace.log for in-app diagnostics. */
    suspend fun readTraceTail(maxChars: Int = 8000): String = withContext(Dispatchers.IO) {
        val logFile = File(baseDir.parentFile ?: baseDir, "plugin-trace.log")
        if (!logFile.isFile) return@withContext ""
        val text = runCatching { logFile.readText(Charsets.UTF_8) }.getOrDefault("")
        if (text.length <= maxChars) text else text.takeLast(maxChars)
    }

    suspend fun clearTrace() = withContext(Dispatchers.IO) {
        val parent = baseDir.parentFile ?: baseDir
        try { File(parent, "plugin-trace.log").delete() } catch (_: Throwable) {}
        try { File(parent, "plugin-trace.log.1").delete() } catch (_: Throwable) {}
        Unit
    }

    /** 白盒页确认：写 `state.json`（新装默认停用，覆盖更新保留原启用状态）。 */
    suspend fun confirmInstall(id: String) = withContext(Dispatchers.IO) {
        val dir = pluginDir(id)
        if (!dir.isDirectory) return@withContext
        val current = readState(dir)
        writeState(dir, current.copy(installedAt = System.currentTimeMillis()))
        PluginRuntime.invalidateEnabled()
    }

    /**
     * 启停。缺 required env 时**不拦**：拦在启用那一刻会让用户以为开关坏了 —— 调用方
     * （插件页）应该先弹 [missingRequiredEnv] 的填写对话框，填完再调这里。
     */
    suspend fun setEnabled(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val dir = pluginDir(id)
        if (!dir.isDirectory) return@withContext
        val current = readState(dir)
        writeState(dir, current.copy(enabled = enabled))
        PluginRuntime.invalidateEnabled()
    }

    /**
     * 卸载。默认进 `.trash/<id>-<ts>/` 放 7 天（开放问题#2 拍板），[wipe] 才是真删。
     * 顺手清掉过期的回收站条目 —— 不然它只会一直长。
     */
    suspend fun uninstall(id: String, wipe: Boolean = false) = withContext(Dispatchers.IO) {
        val dir = pluginDir(id)
        if (!dir.isDirectory) return@withContext
        if (wipe) {
            dir.deleteRecursively()
        } else {
            val trash = File(baseDir, TRASH_DIR).apply { mkdirs() }
            val slot = File(trash, "$id-${System.currentTimeMillis()}")
            if (!dir.renameTo(slot)) {
                dir.copyRecursively(slot, overwrite = true)
                dir.deleteRecursively()
            }
        }
        purgeTrash()
        envCache.remove(id)
        specCache.remove(id)
        writeKnown(KnownPlugins(ids = installedIds(), updatedAt = System.currentTimeMillis()))
        PluginRuntime.invalidateEnabled()
    }

    /**
     * 写一个 env 值：落在 `plugins/<id>/env.json`，写盘后立刻 chmod 600。
     *
     * **这些值永不进 LLM payload**（§0.5）：它们只在 M3 的 exec 求值里用（`{{env.NAME}}`）。
     * 插件页展示时按 [EnvDecl.secret] 打码。
     */
    suspend fun setEnvValue(id: String, name: String, value: String) =
        setEnvValues(id, mapOf(name to value))

    /** Encrypt and commit all updates together; a failed field leaves env.json untouched. */
    suspend fun setEnvValues(id: String, updates: Map<String, String>) = withContext(Dispatchers.IO) {
        val dir = pluginDir(id)
        if (!dir.isDirectory) return@withContext
        val file = File(dir, ENV_FILE)
        val map = readEnvFile(file).toMutableMap()
        updates.forEach { (name, value) ->
            if (value.isEmpty()) map.remove(name) else map[name] = value
        }
        val stored = map.mapValues { (_, secret) -> SecretBox.requireEncrypted(secret) }
        val bytes = NativeConfigStores.encodeStringMap(stored, pretty = true)
            ?: PluginJson.encodeToString(stored).toByteArray(Charsets.UTF_8)
        AtomicFiles.writeBytes(file, bytes) { temp ->
            try { Os.chmod(temp.absolutePath, MODE_PRIVATE_RW) } catch (_: Throwable) {}
        }
        envCache.remove(id)
        Unit
    }

    /** 读出 env 实值（给执行管道用；UI 别拿它直接显示）。 */
    suspend fun env(id: String): Map<String, String> = withContext(Dispatchers.IO) {
        // 与写入对称：读出来就解回明文，执行管道拿到的仍是明文（issue #58 #4）。
        val file = File(pluginDir(id), ENV_FILE)
        val activeCrypto = SecretBox.crypto
        val stat = NativeChatMeta.stat(file)
        if (stat is NativeChatMeta.StatOutcome.NotFound) {
            envCache.remove(id)
            return@withContext emptyMap()
        }
        val key = (stat as? NativeChatMeta.StatOutcome.Found)?.key
        val cached = envCache[id]?.takeIf { it.crypto === activeCrypto }
        if (key != null && cached?.statKey == key) return@withContext cached.plain

        val encrypted = readEnvFile(file)
        if (encrypted.isEmpty()) {
            envCache.remove(id)
            return@withContext emptyMap()
        }
        if (cached != null && cached.encrypted == encrypted) {
            if (key != cached.statKey) envCache[id] = cached.copy(statKey = key)
            return@withContext cached.plain
        }
        var failed = false
        val plain = encrypted.mapValues { (_, value) ->
            val decoded = SecretBox.decrypt(value)
            if (decoded.isEmpty() && SecretBox.isEncrypted(value)) failed = true
            decoded
        }
        // A temporary Keystore failure must be retried even if the file is unchanged.
        if (!failed) envCache[id] = CachedEnv(key, encrypted, activeCrypto, plain)
        plain
    }

    /**
     * 还缺哪些必填 env（`required = true` 且没有默认值、也没有填过）。启用前用它决定要不要弹
     * 填写对话框 —— 缺了就不该启用，否则 M3 执行时才失败，用户看到的是「工具报错」而不是
     * 「去填一个变量」。
     */
    suspend fun missingRequiredEnv(id: String): List<String> = withContext(Dispatchers.IO) {
        val spec = readSpec(id) ?: return@withContext emptyList()
        val values = env(id)
        spec.env.filter { it.required && it.defaultValue == null && values[it.name].isNullOrEmpty() }
            .map { it.name }
    }

    // ---------------------------------------------------------------- 内部

    private fun installedIds(): List<String> =
        baseDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty().map { it.name }.sorted()

    private fun installedToolNames(excludingPluginId: String? = null): Set<String> {
        val names = mutableSetOf<String>()
        for (dir in baseDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()) {
            if (excludingPluginId != null && dir.name == excludingPluginId) continue
            val manifest = File(dir, MANIFEST_FILE)
            decodeSpecResult(dir.name, manifest)?.getOrNull()
                ?.tools?.forEach { names += "${dir.name}_${it.name}" }
        }
        return names
    }

    private fun decodeSpecResult(id: String, manifest: File): Result<PluginSpec>? {
        val stat = NativeChatMeta.stat(manifest)
        if (stat is NativeChatMeta.StatOutcome.NotFound ||
            (stat is NativeChatMeta.StatOutcome.Fallback && !manifest.exists())
        ) {
            specCache.remove(id)
            return null
        }
        if (stat is NativeChatMeta.StatOutcome.Found) {
            val cached = specCache[id]
            if (cached != null && cached.statKey == stat.key) {
                return Result.success(cached.spec)
            }
        }
        return runCatching { PluginJson.decodeCoreValue<PluginSpec>(manifest.readText()) }
            .onSuccess { if (stat is NativeChatMeta.StatOutcome.Found) specCache[id] = CachedSpec(stat.key, it) }
            .onFailure { specCache.remove(id) }
    }

    /**
     * 解压。返回**被拒绝的条目名**（zip-slip），并收集被丢弃的宿主文件。
     *
     * 条目名先 canonicalPath 比对再落盘：`../../x` 与 `/data/x` 都会被拦下来。
     */
    private fun extract(zip: File, into: File, discarded: MutableList<String>): List<String> {
        val root = into.canonicalPath + File.separator
        val rejected = mutableListOf<String>()
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            var entry = input.nextEntry
            while (entry != null) {
                val name = entry.name
                val leaf = name.substringAfterLast('/')
                if (leaf == ENV_FILE || leaf == STATE_FILE) {
                    discarded += leaf
                    entry = input.nextEntry
                    continue
                }
                val target = File(into, name)
                if (!target.canonicalPath.startsWith(root)) {
                    rejected += name
                } else if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                entry = input.nextEntry
            }
        }
        return rejected
    }

    /** manifest 在根目录，或唯一一层子目录里。 */
    private fun locateManifestFolder(staging: File): File? {
        if (File(staging, MANIFEST_FILE).isFile) return staging
        val children = staging.listFiles { f -> f.isDirectory }.orEmpty()
        return children.firstOrNull { File(it, MANIFEST_FILE).isFile }
    }

    /**
     * L 档（§4 第 8 条）：deps 非空 → L4；scripts/ 或 assets/ → L3；INSTRUCTIONS.md → L2；否则 L1。
     *
     * `deps` 看的是 **manifest 里声明的**，不是某个文件的存在 —— 早期草稿按 `deps.json` 判，
     * 那与规范里 `deps: List<DepDecl>` 的形态对不上，会让一个声明了依赖的插件被评成 L1。
     */
    private fun levelOf(dir: File, spec: PluginSpec?): PluginLevel = when {
        spec?.deps?.isNotEmpty() == true -> PluginLevel.L4
        File(dir, "scripts").isDirectory || File(dir, "assets").isDirectory -> PluginLevel.L3
        File(dir, INSTRUCTIONS_FILE).exists() -> PluginLevel.L2
        else -> PluginLevel.L1
    }

    private fun readState(dir: File): PluginState {
        val file = File(dir, STATE_FILE)
        when (val native = NativeConfigStores.readPluginState(file)) {
            is NativeConfigStores.ReadResult.Loaded -> return native.value
            NativeConfigStores.ReadResult.Missing -> return PluginState()
            NativeConfigStores.ReadResult.Fallback -> Unit
        }
        if (!file.exists()) return PluginState()
        return runCatching { PluginJson.decodeCoreValue<PluginState>(file.readText()) }
            .getOrDefault(PluginState())
    }

    private fun writeState(dir: File, state: PluginState) {
        try {
            val target = File(dir, STATE_FILE)
            val bytes = NativeConfigStores.encodePluginState(state, pretty = true)
                ?: PluginJson.encodeToString(PluginState.serializer(), state).toByteArray(Charsets.UTF_8)
            AtomicFiles.writeBytes(target, bytes)
        } catch (_: Throwable) {}
    }

    private fun readEnvFile(file: File): Map<String, String> {
        when (val native = NativeConfigStores.readStringMap(file)) {
            is NativeConfigStores.ReadResult.Loaded -> return native.value
            NativeConfigStores.ReadResult.Missing -> return emptyMap()
            NativeConfigStores.ReadResult.Fallback -> Unit
        }
        if (!file.exists()) return emptyMap()
        return runCatching {
            PluginJson.decodeCoreValue<Map<String, String>>(file.readText())
        }.getOrDefault(emptyMap())
    }

    private fun readKnown(): KnownPlugins {
        val file = File(baseDir, KNOWN_FILE)
        when (val native = NativeConfigStores.readKnownPlugins(file)) {
            is NativeConfigStores.ReadResult.Loaded -> return native.value
            NativeConfigStores.ReadResult.Missing -> return KnownPlugins()
            NativeConfigStores.ReadResult.Fallback -> Unit
        }
        if (!file.exists()) return KnownPlugins()
        return runCatching { PluginJson.decodeCoreValue<KnownPlugins>(file.readText()) }
            .getOrDefault(KnownPlugins())
    }

    private fun writeKnown(known: KnownPlugins) {
        try {
            val target = File(baseDir, KNOWN_FILE)
            val bytes = NativeConfigStores.encodeKnownPlugins(known, pretty = true)
                ?: PluginJson.encodeToString(KnownPlugins.serializer(), known).toByteArray(Charsets.UTF_8)
            AtomicFiles.writeBytes(target, bytes)
        } catch (_: Throwable) {}
    }

    private fun purgeTrash() {
        val trash = File(baseDir, TRASH_DIR)
        val now = System.currentTimeMillis()
        trash.listFiles().orEmpty().forEach { slot ->
            if (now - slot.lastModified() > TRASH_RETENTION_MS) slot.deleteRecursively()
        }
    }

    private fun failed(code: String, message: String): InstallResult = InstallResult(
        spec = null,
        level = null,
        summary = null,
        execTemplates = emptyList(),
        issues = listOf(
            PluginIssue(
                code = runCatching { ReasonCode.valueOf(code) }.getOrDefault(ReasonCode.SCHEMA_INVALID),
                severity = Severity.ERROR,
                message = message,
            ),
        ),
    )
}

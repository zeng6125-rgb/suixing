package com.suixing.agent.tools

import android.os.SystemClock
import android.content.Context
import com.suixing.agent.core.formatFixed1
import com.suixing.agent.core.formatFixed2
import com.suixing.agent.data.FileActivity
import com.suixing.agent.data.FileActivityKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.Locale

/**
 * File access for the agent. Relative paths land in the app's external files
 * directory, which needs no runtime permission; absolute paths are used as
 * given, so `/sdcard/...` starts working once all-files access is granted.
 */
class FileTools(private val context: Context) : ToolGroup() {

    private val workspace: File get() = context.getExternalFilesDir(null) ?: context.filesDir

    override val group: String = "文件"

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "read_file",
            "Read a text file (optionally a line range). Relative paths resolve against the working " +
                "directory; absolute paths are used as given.",
            Schema.objectOf(
                properties = listOf(
                    "path" to Schema.string("File path, e.g. note.txt or /sdcard/Download/a.md"),
                    "offset" to Schema.integer("First line to read, default 1", default = 1, minimum = 1),
                    "limit" to Schema.integer(
                        "Maximum lines to read, default 400",
                        default = 400,
                        minimum = 1,
                        maximum = 5000,
                    ),
                ),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            "write_file",
            "Write a text file (parent directories are created), optionally appending.",
            Schema.objectOf(
                properties = listOf(
                    "path" to Schema.string("File path"),
                    "content" to Schema.string("Text to write"),
                    "append" to Schema.boolean("Append to the end of the file instead of overwriting", default = false),
                ),
                required = listOf("path", "content"),
            ),
        ),
        ToolSpec(
            "edit_file",
            "Replace a span of a text file in place: the reliable way to change part of a file without " +
                "rewriting all of it. old_string must match the file character for character (spaces and " +
                "newlines included) and must be unique — when it occurs more than once the edit is refused " +
                "and the matching lines are reported, so nothing is changed blindly. Pass replace_all=true " +
                "to replace every occurrence.",
            Schema.objectOf(
                properties = listOf(
                    "path" to Schema.string("File path"),
                    "old_string" to Schema.string("Exact text to replace; include surrounding lines to make it unique"),
                    "new_string" to Schema.string("Replacement text"),
                    "replace_all" to Schema.boolean("Replace every occurrence, default false", default = false),
                    // **乐观锁**（issue #44 第八项）：带上 read_file 返回的 revision，
                    // 文件在你读完之后被改过就拒绝，避免改到别人刚写的内容上。
                    "expected_revision" to Schema.string(
                        "Optional: the revision read_file reported for this file. If the file changed " +
                            "since then the edit is refused instead of writing over it.",
                    ),
                ),
                required = listOf("path", "old_string", "new_string"),
            ),
        ),
        ToolSpec(
            "deliver_file",
            "Deliver an existing readable file to the user as a file card. Use after generating a file with " +
                "bash or another tool. Verifies the local path and size; does not modify or upload the file.",
            Schema.objectOf(
                properties = listOf(
                    "path" to Schema.string("Existing file path"),
                    "description" to Schema.string("Optional short description of the delivered file"),
                ),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            "list_dir",
            "List a directory (directories first, with sizes). Runs in-process: no shell is spawned. " +
                "Use pattern to filter inside big directories instead of raising limit.",
            Schema.objectOf(
                properties = listOf(
                    "path" to Schema.string("Directory path, default the working directory", default = "~"),
                    "pattern" to Schema.string("Glob filter on the entry name (*.kt, build*), optional"),
                    "limit" to Schema.integer("Maximum entries, default 200", default = 200, minimum = 1, maximum = 1000),
                    "all" to Schema.boolean("Include dot-files, default false", default = false),
                ),
            ),
        ),
        ToolSpec(
            "find_files",
            "Find files by name anywhere under a directory tree. Runs in-process: no shell is spawned. " +
                "Use pattern for globs (*.kt, **/test/*.kt); name is a plain case-insensitive substring.",
            Schema.objectOf(
                properties = listOf(
                    "root" to Schema.string("Starting directory, default the working directory", default = "~"),
                    "name" to Schema.string("Case-insensitive substring of the file name"),
                    "pattern" to Schema.string(
                        "Glob on the file name (*.kt) or path (**/test/*.kt); takes precedence over name",
                    ),
                    "exclude" to Schema.string("Skip paths containing this substring, e.g. build or /test/"),
                    "type" to Schema.string(
                        "What to match: file | dir | any, default file",
                        enumValues = listOf("file", "dir", "any"),
                        default = "file",
                    ),
                    "max_depth" to Schema.integer("Maximum search depth, default 8", default = 8, minimum = 1, maximum = 30),
                    "limit" to Schema.integer("Maximum results, default 60", default = 60, minimum = 1, maximum = 500),
                ),
            ),
        ),
        ToolSpec(
            "grep_files",
            "Search the text files under a directory and return matches as 「path:line: text」, " +
                "with optional surrounding context lines (format matches grep -C: ':' marks the match, " +
                "'-' marks context). Runs in-process: no shell is spawned.",
            Schema.objectOf(
                properties = listOf(
                    "root" to Schema.string("Starting directory, default the working directory", default = "~"),
                    "query" to Schema.string("Text or regular expression to search for"),
                    "regex" to Schema.boolean("Treat query as a regular expression, default false", default = false),
                    "exclude" to Schema.string("Skip paths containing this substring, e.g. node_modules or .git"),
                    "files_only" to Schema.boolean("List matching file paths instead of lines, default false", default = false),
                    "context" to Schema.integer(
                        "Lines before and after each match, default 0 (like grep -C)",
                        default = 0,
                        minimum = 0,
                        maximum = 5,
                    ),
                    "case_sensitive" to Schema.boolean("Match case, default false", default = false),
                    "max_files" to Schema.integer(
                        "Maximum files to scan, default 400",
                        default = 400,
                        minimum = 1,
                        maximum = 5000,
                    ),
                    "limit" to Schema.integer("Maximum matches, default 60", default = 60, minimum = 1, maximum = 500),
                ),
                required = listOf("query"),
            ),
        ),
    )

    override suspend fun execute(name: String, args: JsonObject): ToolResult = when (name) {
        "read_file" -> readFile(args)
        "write_file" -> writeFile(args)
        "edit_file" -> editFile(args)
        "deliver_file" -> deliverFile(args)
        "list_dir" -> listDir(args)
        "find_files" -> findFiles(args)
        "grep_files" -> searchInFiles(args)
        else -> ToolResult.failure("未知工具：$name")
    }

    /** 单测入口：直接跑一个工具名（`execute` 是 ToolGroup 的 override，测试里够用）。 */
    internal suspend fun runForTest(name: String, args: JsonObject): ToolResult = execute(name, args)

    private suspend fun resolve(raw: String?): File = resolveToolPath(context, raw)

    private fun describe(file: File): String = when {
        file.isDirectory -> "[目录]"
        else -> "[文件 ${humanSize(file.length())}]"
    }

    /** 前 [limit] 字节里有没有 NUL（判定二进制），不装箱、不复制。 */
    private fun hasNulByte(bytes: ByteArray, limit: Int): Boolean {
        val end = minOf(bytes.size, limit)
        for (i in 0 until end) if (bytes[i] == 0.toByte()) return true
        return false
    }

    private suspend fun readFile(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val file = resolve(args.str("path"))
            if (!file.exists()) return@withContext ToolResult.failure("文件不存在：${file.absolutePath}")
            if (file.isDirectory) return@withContext ToolResult.failure("${file.absolutePath} 是目录，请改用 list_dir")
            if (file.length() > MAX_TEXT_BYTES) {
                return@withContext ToolResult.failure(
                    "文件过大（${humanSize(file.length())}），超过 ${humanSize(MAX_TEXT_BYTES)} 上限；" +
                        "可以用 bash 配合 head/tail 分段读取",
                )
            }
            val offset = args.int("offset", 1).coerceAtLeast(1)
            val limit = args.int("limit", 400).coerceIn(1, 5000)
            val window = when (val nativePath = NativeFileRead.scanPath(file, offset, limit, MAX_TEXT_BYTES.toInt())) {
                NativeReadPathOutcome.Binary -> {
                    return@withContext ToolResult.success("二进制文件：${file.absolutePath}（${humanSize(file.length())}），无法按文本读取")
                }
                is NativeReadPathOutcome.Text -> nativePath.window
                null -> {
                    val raw = file.inputStream()
                    val input = raw.buffered()
                    input.use {
                        it.mark(4096)
                        val prefix = ByteArray(4096)
                        val count = it.read(prefix)
                        if (hasNulByte(prefix, count.coerceAtLeast(0))) {
                            return@withContext ToolResult.success("二进制文件：${file.absolutePath}（${humanSize(file.length())}），无法按文本读取")
                        }
                        it.reset()
                        NativeFileRead.scan(raw.fd, offset, limit, MAX_TEXT_BYTES.toInt())
                            ?: scanTextWindow(it.reader(Charsets.UTF_8), offset, limit)
                    }
                }
            }
            if (offset > window.totalLines) {
                return@withContext ToolResult.failure("起始行 $offset 超出文件总行数 ${window.totalLines}")
            }
            val header = "${file.absolutePath}（共 ${window.totalLines} 行，显示 $offset-${offset + window.lines.size - 1}）\n" +
                "revision=${window.revision}\n"
            var totalChars = header.length
            for (i in window.lines.indices) {
                totalChars += window.lines[i].length + 1
            }
            val joined = StringBuilder(totalChars)
            joined.append(header)
            for (i in window.lines.indices) {
                if (i > 0) joined.append('\n')
                joined.append(window.lines[i])
            }
            ToolResult.success(joined.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("读取失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private suspend fun writeFile(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val path = args.str("path")
            if (path.isNullOrBlank()) return@withContext ToolResult.failure("缺少参数 path")
            val file = resolve(path)
            if (file.isDirectory) return@withContext ToolResult.failure("${file.absolutePath} 是目录")
            requireWritableUserPath(context, file)
            val content = args.str("content").orEmpty()
            val append = args.bool("append", false)
            require(content.length <= MAX_TEXT_BYTES) { "写入后的文本超过 ${humanSize(MAX_TEXT_BYTES)} 上限" }
            val contentBytes = content.toByteArray(Charsets.UTF_8)
            require(contentBytes.size.toLong() + (if (append) file.length() else 0L) <= MAX_TEXT_BYTES) {
                "写入后的文本超过 ${humanSize(MAX_TEXT_BYTES)} 上限"
            }
            val existed = file.exists()
            val before = if (content.length <= ACTIVITY_TEXT_LIMIT) {
                if (existed) readActivityText(file) else ""
            } else null
            file.parentFile?.mkdirs()
            FileMutationObservation.noteIndependentMutation(file)
            if (append) file.appendBytes(contentBytes) else file.writeBytes(contentBytes)
            val after = if (!append) content else before?.takeIf {
                it.length.toLong() + content.length <= ACTIVITY_TEXT_LIMIT
            }?.let { it + content }
            val counts = activityLineCounts(before, after)
            ToolResult(true, "已${if (append) "追加" else "写入"} ${content.length} 字 → ${file.absolutePath}",
                fileActivities = listOf(FileActivity(file.absolutePath,
                    if (existed) FileActivityKind.MODIFIED else FileActivityKind.CREATED,
                    addedLines = counts?.first, removedLines = counts?.second, sizeBytes = file.length())))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("写入失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /**
     * 按原文替换一段（用户：「不要整篇重写，只改那一处」）。三条防线，宁可拒绝也不盲改：
     * 找不到就说清楚要逐字符一致；多处命中就拒绝并报出行号；成功时给出改动的行预览。
     */
    private suspend fun editFile(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val path = args.str("path")
            if (path.isNullOrBlank()) return@withContext ToolResult.failure("缺少参数 path")
            val old = args.str("old_string").orEmpty()
            if (old.isEmpty()) return@withContext ToolResult.failure("缺少参数 old_string")
            val new = args.str("new_string").orEmpty()
            val replaceAll = args.bool("replace_all", false)
            val file = resolve(path)
            requireWritableUserPath(context, file)
            if (!file.exists()) return@withContext ToolResult.failure("文件不存在：${file.absolutePath}")
            if (file.isDirectory) return@withContext ToolResult.failure("${file.absolutePath} 是目录，请改用 list_dir")
            if (file.length() > MAX_TEXT_BYTES) {
                return@withContext ToolResult.failure("文件过大（${humanSize(file.length())}），请改用 read_file 分段处理后重写")
            }
            val text = file.readText()
            // **乐观锁校验**（issue #44 第八项）：给了 expected_revision 就比对当前内容摘要，
            // 不一致直接拒绝。模型常常先 read_file 再 edit_file，中间这个文件可能被用户、
            // 被别的工具、或被上一轮 run 改过 —— 覆盖掉就是静默丢失。
            val expected = args.str("expected_revision")
            // **只在真的要做乐观锁时才算哈希**：revisionOf 要遍历整份文本，多数编辑不带它。
            val current = if (expected.isNullOrBlank()) "" else revisionOf(text)
            if (!expected.isNullOrBlank() && expected != current) {
                return@withContext ToolResult.failure(
                    "FILE_CHANGED：${file.absolutePath} 在你读取之后已被修改" +
                        "（expected_revision=$expected，当前=$current）。" +
                        "请重新 read_file 拿到最新内容与 revision 后再改。",
                )
            }
            val native = NativeFileEdits.apply(text, old, new, replaceAll, MAX_TEXT_BYTES.toInt())
            val hits = if (native == null) occurrences(text, old) else emptyList()
            val matchCount = native?.count ?: hits.size
            if (matchCount == 0) {
                return@withContext ToolResult.failure(
                    "文件里找不到 old_string：${file.absolutePath}。它必须与文件内容**逐字符一致**" +
                        "（空格、缩进、换行都要一样）；先用 read_file 看一眼原文再改。",
                )
            }
            if (matchCount > 1 && !replaceAll) {
                // 总命中数保留，行号摘要限制为八处，避免生成与文件同量级的拒绝消息。
                val summary = native?.lines ?: hits.take(8).let { offsets ->
                    val lineMap = lineNumbers(text, offsets)
                    offsets.map { lineMap.getValue(it) }
                }
                val lines = summary.joinToString("、") + if (matchCount > 8) "…" else ""
                return@withContext ToolResult.failure(
                    "old_string 在文件里出现 $matchCount 次（第 $lines 行），拒绝盲改：" +
                        "把 old_string 写长一点（带上前后行）让它唯一，或传 replace_all=true 全部替换。",
                )
            }
            require(native?.tooLarge != true) { "修改后的文本超过 ${humanSize(MAX_TEXT_BYTES)} 上限" }
            val changed = native?.changed ?: if (replaceAll) text.replace(old, new) else {
                text.substring(0, hits.first()) + new + text.substring(hits.first() + old.length)
            }
            require(changed.length <= MAX_TEXT_BYTES) { "修改后的文本超过 ${humanSize(MAX_TEXT_BYTES)} 上限" }
            val changedBytes = changed.toByteArray(Charsets.UTF_8)
            require(changedBytes.size <= MAX_TEXT_BYTES) {
                "修改后的文本超过 ${humanSize(MAX_TEXT_BYTES)} 上限"
            }
            currentCoroutineContext().ensureActive()
            FileMutationObservation.noteIndependentMutation(file)
            // Retain in-place writes: replacing the directory entry changes symlink/hardlink and
            // executable-mode behavior. Rust owns text computation, not user-file commit policy.
            file.writeBytes(changedBytes)
            val (oldFirst, oldLineCount) = firstLineAndLogicalLineCount(old)
            val (newFirst, newLineCount) = firstLineAndLogicalLineCount(new)
            val preview = buildString {
                appendLine("- $oldFirst")
                appendLine("+ $newFirst")
                if (oldLineCount > 1 || newLineCount > 1) {
                    appendLine("（共替换 $oldLineCount 行 → $newLineCount 行）")
                }
            }.trim()
            val counts = if (native != null) native.activityCounts else activityLineCounts(text, changed)
            val firstLine = native?.lines?.first() ?: lineOf(text, hits.first())
            val revision = native?.revision ?: revisionOf(changed)
            ToolResult(true,
                "已修改 ${file.absolutePath}（第 $firstLine 行，替换 $matchCount 处）：\n$preview" +
                    "\nrevision=$revision",
                fileActivities = listOf(FileActivity(file.absolutePath, FileActivityKind.MODIFIED,
                    addedLines = counts?.first, removedLines = counts?.second, sizeBytes = file.length())),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("修改失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private suspend fun deliverFile(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val path = args.str("path")
            if (path.isNullOrBlank()) return@withContext ToolResult.failure("缺少参数 path")
            val file = resolve(path)
            if (!file.exists()) return@withContext ToolResult.failure("文件不存在：${file.absolutePath}")
            if (!file.isFile) return@withContext ToolResult.failure("不是普通文件：${file.absolutePath}")
            if (!file.canRead()) return@withContext ToolResult.failure("文件不可读：${file.absolutePath}")
            // Opening verifies access without reading the delivered payload into memory.
            file.inputStream().use { }
            val size = file.length()
            ToolResult(true, "已交付 ${file.absolutePath}（${humanSize(size)}）",
                fileActivities = listOf(FileActivity(file.absolutePath, FileActivityKind.DELIVERED,
                    sizeBytes = size, description = args.str("description").orEmpty().trim().take(500))))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("交付失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** 非重叠命中位置；空 needle 不算命中。 */
    private fun occurrences(haystack: String, needle: String): List<Int> {
        if (needle.isEmpty()) return emptyList()
        val out = mutableListOf<Int>()
        var at = haystack.indexOf(needle)
        while (at >= 0) {
            out += at
            at = haystack.indexOf(needle, at + needle.length)
        }
        return out
    }

    /** 1-based 行号：该偏移之前有多少个换行。 */
    private fun lineOf(text: String, index: Int): Int = text.substring(0, index).count { it == '\n' } + 1


    /** 多个偏移共用一次扫描：O(n + k log k)，替代每个命中一次 `lineOf` 的 O(n·k)。 */
    private fun lineNumbers(text: String, offsets: List<Int>): Map<Int, Int> {
        val out = HashMap<Int, Int>(offsets.size)
        var line = 1
        var cursor = 0
        for (target in offsets.sorted()) {
            while (cursor < target && cursor < text.length) {
                if (text[cursor].code == 10) line++
                cursor++
            }
            out[target] = line
        }
        return out
    }

    // ─── 原生目录/查找/搜索（不 fork 子进程）──────────────────────────────────
    //
    // 这三个留在应用内是有意的：`run_shell` 每调一次就 ProcessBuilder.start() 起一个进程
    // （Shell.kt:267），Android 上一次 20~100ms；而「看看目录 / 找个文件 / 搜段文字」是最频繁
    // 的动作，靠 fork 去做纯属浪费。功能边界写进各自的 description 了：花哨的 flag
    //（正则上下文、排除 glob、按时间/大小筛选）交给 run_shell 的 grep/find。

    private suspend fun listDir(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val dir = resolve(args.str("path") ?: "~")
            if (!dir.exists()) return@withContext ToolResult.failure("目录不存在：" + dir.absolutePath)
            if (!dir.isDirectory) return@withContext ToolResult.failure(dir.absolutePath + " 不是目录")
            val limit = args.int("limit", 200).coerceIn(1, 1000)
            val all = args.bool("all", false)
            val pattern = args.str("pattern")?.takeIf { it.isNotBlank() }
            val nativeList = com.suixing.agent.ui.files.NativeFileList.listToolDirectory(dir, pattern, all, limit)
            if (nativeList != null) {
                if (nativeList.totalCount == 0) {
                    return@withContext ToolResult.success(dir.absolutePath + " 是空目录")
                }
                val body = buildString(nativeList.entries.size * 32) {
                    for (i in nativeList.entries.indices) {
                        if (i > 0) append('\n')
                        val entry = nativeList.entries[i]
                        append(if (entry.isDir) "[目录]" else "[文件 ${humanSize(entry.size)}]")
                        append(' ')
                        append(entry.name)
                    }
                }
                val suffix = if (nativeList.totalCount > limit) "\n…共 ${nativeList.totalCount} 项，已截断" else ""
                return@withContext ToolResult.success(dir.absolutePath + "（" + nativeList.totalCount + " 项）：\n" + body + suffix)
            }
            val listed = dir.listFiles() ?: emptyArray()
            val entries = ArrayList<Pair<File, Boolean>>(listed.size)
            for (child in listed) {
                val name = child.name
                if (!all && name.startsWith(".")) continue
                if (pattern != null && !Glob.nameMatches(pattern, name)) continue
                entries.add(child to child.isDirectory)
            }
            if (entries.isEmpty()) return@withContext ToolResult.success(dir.absolutePath + " 是空目录")
            entries.sortWith(compareByDescending<Pair<File, Boolean>> { it.second }.thenBy { it.first.name })
            val shownCount = minOf(limit, entries.size)
            val body = buildString {
                for (i in 0 until shownCount) {
                    if (i > 0) append('\n')
                    val (file, isDir) = entries[i]
                    append(if (isDir) "[目录]" else "[文件 ${humanSize(file.length())}]")
                    append(' ')
                    append(file.name)
                }
            }
            val suffix = if (entries.size > limit) "\n…共 ${entries.size} 项，已截断" else ""
            ToolResult.success(dir.absolutePath + "（" + entries.size + " 项）：\n" + body + suffix)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("列出目录失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    private suspend fun findFiles(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val root = resolve(args.str("root") ?: "~")
            val name = args.str("name").orEmpty()
            val pattern = args.str("pattern")?.takeIf { it.isNotBlank() }
            // 两者都没给就没法筛：报清楚的错，而不是把整棵树列出来。
            if (name.isEmpty() && pattern == null) {
                return@withContext ToolResult.failure("缺少参数：至少给 name（子串）或 pattern（glob，如 *.kt）")
            }
            if (!root.isDirectory) return@withContext ToolResult.failure("起始目录无效：" + root.absolutePath)
            val exclude = args.str("exclude")?.takeIf { it.isNotBlank() }
            val kind = args.str("type")?.lowercase() ?: "file"
            val maxDepth = args.int("max_depth", 8).coerceIn(1, 30)
            val limit = args.int("limit", 60).coerceIn(1, 500)
            // **遍历预算**（issue #59 D1）：只有命中上限和深度两道闸时，一棵几乎不命中的
            // 大目录树（比如从 ~ 起搜一个不存在后缀）会一直走到底 —— 工具调用挂在那儿，
            // 用户只看到"转圈"。这里补访问数与时间两道硬闸，并在结果里说清为什么短。
            val maxVisited = args.int("max_visited", FIND_MAX_VISITS).coerceIn(100, 500_000)
            val timeBudgetMs = args.int("time_budget_ms", FIND_TIME_BUDGET_MS)
                .coerceIn(50, 60_000)
            val startedAt = SystemClock.uptimeMillis()
            val native = NativeFileFind.scan(
                root, name, pattern, exclude, kind, maxDepth, limit, maxVisited, timeBudgetMs, startedAt,
            )
            val visited = intArrayOf(0)
            var truncated: String? = null
            val hits = ArrayList<String>()
            if (native != null) {
                visited[0] = native.visited
                hits.addAll(native.paths)
                truncated = when (native.reason) {
                    1 -> "已达 limit 上限"
                    2 -> "已扫描 $maxVisited 个节点（max_visited）"
                    3 -> "已超时 ${timeBudgetMs}ms（time_budget_ms）"
                    else -> null
                }
            } else {
                val matches = pattern?.let { Glob.pathMatcher(it, root) }
                val descend = Glob.directoryMatcher(pattern, root)
                walk(
                    root,
                    0,
                    maxDepth,
                    {
                        when {
                            hits.size >= limit -> { truncated = "已达 limit 上限"; true }
                            visited[0] >= maxVisited -> {
                            truncated = "已扫描 $maxVisited 个节点（max_visited）"
                            true
                        }
                        SystemClock.uptimeMillis() - startedAt >= timeBudgetMs -> {
                            truncated = "已超时 ${timeBudgetMs}ms（time_budget_ms）"
                            true
                        }
                        else -> false
                    }
                },
                descend = { descend(it) && (exclude == null || !it.absolutePath.contains(exclude)) },
            ) { file ->
                visited[0]++
                if (hits.size >= limit || file == root) return@walk
                val kindOk = when (kind) {
                    "dir" -> file.isDirectory
                    "any" -> true
                    else -> file.isFile
                }
                if (!kindOk) return@walk
                if (exclude != null && file.absolutePath.contains(exclude)) return@walk
                // pattern 优先：它能表达「所有 .kt」这种最常见的查询，比子串精确。
                val matched = if (matches != null) matches(file)
                else file.name.contains(name, ignoreCase = true)
                    if (matched) hits.add(file.absolutePath)
                }
            }
            val label = pattern ?: name
            val suffix = truncated?.let { "（$it，结果可能不完整；本次共扫描 ${visited[0]} 个节点）" }
                ?: "（本次共扫描 ${visited[0]} 个节点）"
            if (hits.isEmpty()) {
                ToolResult.success(
                    "没有找到匹配「" + label + "」的" + if (kind == "dir") "目录" else "文件" + suffix,
                )
            } else {
                ToolResult.success(
                    "找到 " + hits.size + " 个" + suffix + "：" + "\n" + hits.joinToString("\n"),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("查找失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    private suspend fun searchInFiles(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val root = resolve(args.str("root") ?: "~")
            val query = args.str("query").orEmpty()
            if (query.isEmpty()) return@withContext ToolResult.failure("缺少参数 query")
            if (!root.isDirectory) return@withContext ToolResult.failure("起始目录无效：" + root.absolutePath)
            val caseSensitive = args.bool("case_sensitive", false)
            val regex = if (args.bool("regex", false)) {
                runCatching { searchPattern(query, caseSensitive) }.getOrElse {
                    return@withContext ToolResult.failure("正则表达式无效：" + (it.message ?: ""))
                }
            } else {
                null
            }
            val exclude = args.str("exclude")?.takeIf { it.isNotBlank() } ?: ".git"
            val filesOnly = args.bool("files_only", false)
            // **上下文行**（issue #32 第 1 项）：模型为了判断匹配行处在什么上下文里，
            // 以前要再调一次 read_file —— 那是一次完整的 LLM 往返（几秒）。
            // 输出格式与 `grep -C` 一致（':' 匹配行，'-' 上下文），模型训练过这种格式。
            val context = args.int("context", 0).coerceIn(0, 5)
            val maxFiles = args.int("max_files", 400).coerceIn(1, 5000)
            val limit = args.int("limit", 60).coerceIn(1, 500)
            val hits = ArrayList<String>()
            val hitFiles = LinkedHashSet<String>()
            var scanned = 0
            val searchContext = currentCoroutineContext()
            if (NativeFileSearch.supportsWalk(query, caseSensitive, regex != null)) {
                val nativeWalk = NativeFileSearch.walkAndScan(
                    root = root,
                    query = query,
                    exclude = exclude,
                    context = context,
                    filesOnly = filesOnly,
                    maxFiles = maxFiles,
                    limit = limit,
                    caseSensitive = caseSensitive,
                    regex = regex != null,
                )
                if (nativeWalk != null) {
                    val found = if (filesOnly) {
                        nativeWalk.paths
                    } else {
                        nativeWalk.rows.map { row ->
                            "${nativeWalk.paths[row.fileIndex]}:${row.number}${if (row.marker == 0) ":" else "-"} ${row.snippet}"
                        }
                    }
                    return@withContext if (found.isEmpty()) {
                        ToolResult.success("在 " + nativeWalk.scannedFiles + " 个文件里没有找到「" + query + "」")
                    } else {
                        ToolResult.success(
                            "命中 " + found.size + " 条（扫描 " + nativeWalk.scannedFiles + " 个文件）：" + "\n" + found.joinToString("\n"),
                        )
                    }
                }
            }
            val useNative = NativeFileSearch.supports(query, caseSensitive, regex != null)
            val pending = ArrayList<File>(NativeFileSearch.BATCH_SIZE)
            fun full(): Boolean = hits.size >= limit || hitFiles.size >= limit || scanned >= maxFiles
            fun scanKotlin(file: File) {
                searchContext.ensureActive()
                try {
                    file.inputStream().buffered().use { input ->
                        input.mark(2048)
                        val prefix = ByteArray(2048)
                        if (hasNulByte(prefix, input.read(prefix).coerceAtLeast(0))) return@use
                        input.reset()
                        var number = 0
                        var after = 0
                        var lastEmitted = 0
                        val previous = ArrayDeque<Pair<Int, String>>()
                        fun emit(at: Int, line: String, mark: String) {
                            if (at > lastEmitted && hits.size < limit) {
                                hits.add("${file.absolutePath}:$at$mark ${line.trim().take(200)}")
                                lastEmitted = at
                            }
                        }
                        forEachLogicalLine(input.reader(Charsets.UTF_8)) { line ->
                            searchContext.ensureActive()
                            number++
                            val matched = searchLineMatches(line, query, caseSensitive, regex)
                            if (matched && filesOnly) {
                                hitFiles.add(file.absolutePath)
                                return@forEachLogicalLine false
                            }
                            if (matched) {
                                previous.forEach { (at, text) -> emit(at, text, "-") }
                                emit(number, line, ":")
                                after = context
                            } else if (after > 0) {
                                emit(number, line, "-")
                                after--
                            }
                            if (context > 0) {
                                previous.addLast(number to line)
                                if (previous.size > context) previous.removeFirst()
                            }
                            hits.size < limit
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Existing per-file read failures are skipped; they are never retried natively.
                }
            }
            suspend fun drainPending() {
                if (pending.isEmpty()) return
                val batch = pending.toList()
                pending.clear()
                var offset = 0
                while (offset < batch.size && !full()) {
                    searchContext.ensureActive()
                    val suffix = batch.subList(offset, batch.size)
                    val remaining = limit - if (filesOnly) hitFiles.size else hits.size
                    val result = NativeFileSearch.scan(suffix, query, context, filesOnly, remaining, caseSensitive)
                    if (result == null) {
                        // Unrepresentable paths or an unavailable library keep the old backend.
                        for (file in suffix) {
                            if (full()) break
                            scanned++
                            // A queued candidate may have been replaced since traversal.
                            if (file.isFile) scanKotlin(file)
                        }
                        return
                    }
                    scanned += result.processedCount
                    result.rows.forEach { row ->
                        val path = suffix[row.fileIndex].absolutePath
                        if (row.marker == 2) hitFiles.add(path)
                        else hits.add("$path:${row.number}${if (row.marker == 0) ":" else "-"} ${row.snippet}")
                    }
                    // Rust has not emitted rows for this candidate. Invalid UTF-8 or a raced
                    // read falls back to the existing reader, before continuing the suffix.
                    result.compatibilityIndex?.let { index ->
                        val file = suffix[index]
                        if (file.isFile) scanKotlin(file)
                    }
                    offset += result.processedCount
                }
            }
            walk(root, 0, 12, { hits.size >= limit || hitFiles.size >= limit || scanned >= maxFiles },
                descend = { !it.absolutePath.contains(exclude) }) { file ->
                if (full() || !file.isFile) return@walk
                if (file.absolutePath.contains(exclude)) return@walk
                if (file.length() > MAX_SEARCH_BYTES) return@walk
                if (useNative) {
                    pending += file
                    if (pending.size >= NativeFileSearch.BATCH_SIZE || scanned + pending.size >= maxFiles) drainPending()
                } else {
                    scanned++
                    scanKotlin(file)
                }
            }
            drainPending()
            searchContext.ensureActive()
            val found: List<String> = if (filesOnly) hitFiles.toList() else hits
            if (found.isEmpty()) {
                ToolResult.success("在 " + scanned + " 个文件里没有找到「" + query + "」")
            } else {
                ToolResult.success(
                    "命中 " + found.size + " 条（扫描 " + scanned + " 个文件）：" + "\n" + found.joinToString("\n"),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult.failure("搜索失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    /**
     * Depth-first walk that stops as soon as [stop] says so and cooperates with
     * coroutine cancellation, so a search over `/sdcard` cannot pin the IO
     * dispatcher after the user taps stop.
     */
    private suspend fun walk(
        root: File,
        depth: Int,
        maxDepth: Int,
        stop: () -> Boolean,
        descend: (File) -> Boolean = { true },
        action: suspend (File) -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        if (depth > maxDepth || stop()) return
        val children = root.listFiles() ?: return
        for (child in children) {
            currentCoroutineContext().ensureActive()
            if (stop()) return
            action(child)
            if (child.isDirectory && descend(child)) walk(child, depth + 1, maxDepth, stop, descend, action)
        }
    }

    private companion object {
        /** find_files 的默认遍历预算：正常查找（几千个节点）远用不到。 */
        const val FIND_MAX_VISITS = 20_000
        const val FIND_TIME_BUDGET_MS = 3_000

        /** read_file / edit_file 的文本上限。 */
        const val MAX_TEXT_BYTES = 4L * 1024 * 1024

        /** 搜索时单个文件的上限：再大就不是"搜一段文字"，而是扫数据文件。 */
        const val MAX_SEARCH_BYTES = 2L * 1024 * 1024
    }
}

@Volatile
private var cachedWorkspacePair: Pair<Context, File>? = null

/**
 * The agent's default working directory. App-private external storage needs no
 * runtime permission, so relative paths work on a freshly installed phone.
 * Cached per application Context to avoid repeated Binder IPC on every tool call.
 */
internal fun workspaceDir(context: Context): File {
    cachedWorkspacePair?.let { (cachedCtx, cachedDir) ->
        if (cachedCtx === context) return cachedDir
    }
    val dir = context.getExternalFilesDir(null) ?: context.filesDir
    cachedWorkspacePair = context to dir
    return dir
}

private val PROTECTED_DIRS = arrayOf("chats", "datastore", "jobs", "plugins")
private val PROTECTED_PARENT_DIRS = arrayOf("databases", "shared_prefs")
private val PROTECTED_FILES = arrayOf(
    "todos.json", "schedules.json", "mcp.json", "memory.json", "profile.md",
    "profile.state.json", "usage.json", "perf.json",
)

private class ProtectedAppPaths(
    val internalPath: String,
    val blockedDirs: Array<Path>,
    val blockedFiles: Array<Path>,
)

@Volatile
private var cachedProtectedAppPaths: ProtectedAppPaths? = null

private fun protectedAppPaths(internal: File): ProtectedAppPaths {
    val pathKey = internal.path
    cachedProtectedAppPaths?.takeIf { it.internalPath == pathKey }?.let { return it }
    val dirs = Array(PROTECTED_DIRS.size + PROTECTED_PARENT_DIRS.size) { index ->
        if (index < PROTECTED_DIRS.size) {
            File(internal, PROTECTED_DIRS[index]).canonicalFile.toPath()
        } else {
            File(internal.parentFile, PROTECTED_PARENT_DIRS[index - PROTECTED_DIRS.size]).canonicalFile.toPath()
        }
    }
    val files = Array(PROTECTED_FILES.size) { index ->
        File(internal, PROTECTED_FILES[index]).canonicalFile.toPath()
    }
    return ProtectedAppPaths(pathKey, dirs, files).also { cachedProtectedAppPaths = it }
}

/** Protect app-owned state; the workspace (including the internal-storage fallback) stays writable. */
internal fun requireWritableUserPath(context: Context, file: File) {
    val target = file.canonicalFile.toPath()
    val internal = context.filesDir.canonicalFile
    val protectedPaths = protectedAppPaths(internal)
    val inBlockedDir = protectedPaths.blockedDirs.any { target.startsWith(it) }
    val isBlockedFile = protectedPaths.blockedFiles.any { target == it }
    require(!inBlockedDir && !isBlockedFile) {
        "这是应用内部状态文件，不能用文件工具覆写：${file.absolutePath}"
    }
}

/** Shared by the file tools and the download tool so `~` means the same thing in both. */
/** Immutable for a run, including IO hops and parallel tool calls. */
internal class ToolWorkspace(val directory: File) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ToolWorkspace>
}

internal suspend fun resolveToolPath(context: Context, raw: String?): File =
    resolveUserPath(currentCoroutineContext()[ToolWorkspace]?.directory ?: workspaceDir(context), raw)

internal fun resolveUserPath(context: Context, raw: String?): File = resolveUserPath(workspaceDir(context), raw)

internal fun resolveUserPath(workspace: File, raw: String?): File {
    val path = raw?.trim().orEmpty()
    return when {
        path.isEmpty() || path == "~" -> workspace
        path.startsWith("~/") -> File(workspace, checkedRelative(path.removePrefix("~/")))
        File(path).isAbsolute -> File(path)
        else -> File(workspace, checkedRelative(path))
    }
}

/**
 * Refuses a relative path that climbs out of the workspace with `..`.
 *
 * Not a fix for an open hole: the workspace is app-private storage, so a `..` could only reach
 * directories the tools have no business in, and absolute paths stay allowed because the file
 * tools used to check those against a protected-path table by canonical path (removed with
 * `delete_path` in v0.8.322 — deletions go through `run_shell` now). This is depth instead — a
 * relative path is documented as 「工作目录之内」, and quietly honouring `../..` is how a later
 * change to what the workspace is turns the promise into an escape.
 */
private fun hasNoParentSegment(path: String): Boolean =
    NativeFilePathOps.hasNoParentSegment(path) ?: hasNoParentSegmentKotlin(path)

internal fun hasNoParentSegmentKotlin(path: String): Boolean {
    var start = 0
    val n = path.length
    for (i in 0..n) {
        if (i == n || path[i] == '/' || path[i] == '\\') {
            if (i - start == 2 && path[start] == '.' && path[start + 1] == '.') return false
            start = i + 1
        }
    }
    return true
}

private fun checkedRelative(path: String): String {
    require(hasNoParentSegment(path)) {
        "路径不能包含 ..（相对路径不能跳出工作目录，要用别处请写绝对路径）"
    }
    return path
}

/** Suffix a download writes to before the finished file is renamed into place. */
internal const val PART_SUFFIX = ".part"

/** How old a `.part` file has to be before it counts as a leftover. */
private const val STALE_PART_MS = 24L * 60 * 60 * 1000

/** How deep the leftover sweep walks; the workspace is shallow, and a tidy-up must stay cheap. */
private const val STALE_PART_MAX_DEPTH = 6

/**
 * Deletes stale `*.part` leftovers under [root].
 *
 * A download that was killed mid-write leaves one, and it is unusable by construction — only a
 * complete file is ever renamed into place. The download tool already deletes the part file it is
 * about to write, so this is about the ones whose target is never tried again.
 *
 * Best effort on purpose: a tidy-up must never be a reason for a download to fail.
 */
internal fun sweepStaleParts(
    root: File,
    now: Long = System.currentTimeMillis(),
    olderThanMs: Long = STALE_PART_MS,
) {
    try {
        walkSweepStaleParts(root, 0, now, olderThanMs)
    } catch (_: Throwable) {}
}

private fun walkSweepStaleParts(file: File, depth: Int, now: Long, olderThanMs: Long) {
    if (file.isDirectory) {
        if (depth >= STALE_PART_MAX_DEPTH) return
        val children = file.listFiles() ?: return
        for (child in children) {
            walkSweepStaleParts(child, depth + 1, now, olderThanMs)
        }
    } else if (file.name.endsWith(PART_SUFFIX) && file.isFile && now - file.lastModified() > olderThanMs) {
        file.delete()
    }
}

/**
 * 文件内容的**版本标识**（issue #44 第八项，乐观锁用）。
 *
 * 不是时间戳：`mtime` 在部分文件系统上只有秒级精度，同一次 run 内的两次写入可能拿到同一个值。
 * 用「长度 + 内容哈希」—— 内容变了它就变，且不需要额外的文件元数据。
 */
internal fun revisionOf(text: String): String = revisionOfKotlin(text)

internal fun revisionOfKotlin(text: String): String {
    val hash = text.hashCode().toUInt().toString(16)
    return "${text.length.toString(16)}-$hash"
}

/** First logical line and total logical line count matching [CharSequence.lines] without allocating per-line strings. */
internal fun firstLineAndLogicalLineCount(text: String): Pair<String, Int> {
    var firstEnd = -1
    var lines = 1
    var i = 0
    val len = text.length
    while (i < len) {
        val c = text[i]
        if (c == '\n' || c == '\r') {
            if (firstEnd < 0) firstEnd = i
            lines++
            i += if (c == '\r' && i + 1 < len && text[i + 1] == '\n') 2 else 1
        } else {
            i++
        }
    }
    val first = if (firstEnd < 0) text else text.substring(0, firstEnd)
    return first to lines
}

internal data class TextWindow(val totalLines: Int, val lines: List<String>, val revision: String)

/** Keep only the requested lines, but hash every original UTF-16 code unit for edit_file compatibility. */
internal fun scanTextWindow(reader: Reader, offset: Int, limit: Int): TextWindow {
    var length = 0
    var hash = 0
    val lines = ArrayList<String>()
    val number = forEachLogicalLine(reader, offset, limit, onChar = { ch -> length++; hash = 31 * hash + ch.code }) {
        lines.add(it)
    }
    return TextWindow(number, lines, "${length.toString(16)}-${hash.toUInt().toString(16)}")
}

/** Count every logical line, but only build strings inside the requested window. */
private inline fun forEachLogicalLine(
    reader: Reader,
    offset: Int = 1,
    limit: Int = Int.MAX_VALUE,
    onChar: (Char) -> Unit = {},
    line: (String) -> Boolean,
): Int {
    val chars = CharArray(8192)
    val current = StringBuilder()
    val end = offset.toLong() + limit
    var number = 1
    var previousCr = false
    while (true) {
        val count = reader.read(chars)
        if (count < 0) break
        if (count == 0) continue
        var from = 0
        for (index in 0 until count) {
            val ch = chars[index]
            onChar(ch)
            if (ch != '\n' && ch != '\r') continue
            val followsCr = if (index == 0) previousCr else chars[index - 1] == '\r'
            if (ch != '\n' || !followsCr) {
                if (number >= offset && number < end) {
                    val text = if (current.isEmpty()) chars.concatToString(from, index)
                        else current.append(chars, from, index - from).toString()
                    if (!line(text)) return number
                    current.setLength(0)
                }
                number++
            }
            from = index + 1
        }
        if (number >= offset && number < end) current.append(chars, from, count - from)
        previousCr = chars[count - 1] == '\r'
    }
    if (number >= offset && number < end) line(current.toString())
    return number
}

private const val ACTIVITY_TEXT_LIMIT = 128 * 1024
private const val ACTIVITY_LINE_LIMIT = 4_000

/** Best effort only: a statistics read must never turn an otherwise valid write into a failure. */
private fun readActivityText(file: File): String? = try {
    val size = file.length()
    if (size > ACTIVITY_TEXT_LIMIT) null else file.inputStream().use { input ->
        // The extra byte detects growth between the size check and reading. No unbounded readText.
        val bytes = ByteArray((size + 1L).coerceAtMost(ACTIVITY_TEXT_LIMIT + 1L).toInt())
        var count = 0
        while (count < bytes.size) {
            val read = input.read(bytes, count, bytes.size - count)
            if (read < 0) break
            if (read == 0) continue
            count += read
        }
        if (count > ACTIVITY_TEXT_LIMIT || input.read() >= 0) null else {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 0, count)).toString().takeUnless { '\u0000' in it }
        }
    }
} catch (_: Exception) { null }

/**
 * Exact counts for the replaced block after removing identical leading/trailing logical lines.
 * These are per-operation replacement counts, not a minimal Git diff or the run's net changes.
 * Line ranges keep the original strings and compare in place instead of allocating a string per line.
 */
internal fun activityLineCounts(before: String?, after: String?): Pair<Int, Int>? {
    if (before == null || after == null || before.length > ACTIVITY_TEXT_LIMIT || after.length > ACTIVITY_TEXT_LIMIT) {
        return null
    }
    if (NativeFileSearch.available) {
        return NativeFileEdits.activityCounts(before, after)
    }
    return activityLineCountsKotlin(before, after)
}

internal fun activityLineCountsKotlin(before: String?, after: String?): Pair<Int, Int>? {
    if (before == null || after == null || before.length > ACTIVITY_TEXT_LIMIT || after.length > ACTIVITY_TEXT_LIMIT ||
        '\u0000' in before || '\u0000' in after) return null
    if (before == after) return 0 to 0
    val oldEnds = activityLineEnds(before) ?: return null
    val newEnds = activityLineEnds(after) ?: return null
    fun equalLine(oldIndex: Int, newIndex: Int): Boolean {
        val oldStart = if (oldIndex == 0) 0 else oldEnds[oldIndex - 1]
        val newStart = if (newIndex == 0) 0 else newEnds[newIndex - 1]
        val length = oldEnds[oldIndex] - oldStart
        return length == newEnds[newIndex] - newStart && before.regionMatches(oldStart, after, newStart, length)
    }
    var first = 0
    while (first < oldEnds.size && first < newEnds.size && equalLine(first, first)) first++
    var oldLast = oldEnds.size
    var newLast = newEnds.size
    while (oldLast > first && newLast > first && equalLine(oldLast - 1, newLast - 1)) {
        oldLast--
        newLast--
    }
    return (newLast - first) to (oldLast - first)
}

/** CR, LF and CRLF end a line; a terminating newline does not invent an extra empty line. */
private fun activityLineEnds(text: String): IntArray? {
    if (text.isEmpty()) return IntArray(0)
    fun scan(onEnd: (Int) -> Unit): Boolean {
        var count = 0
        var index = 0
        var lastEnd = 0
        while (index < text.length) {
            val char = text[index++]
            if (char == '\r' || char == '\n') {
                if (char == '\r' && index < text.length && text[index] == '\n') index++
                if (++count > ACTIVITY_LINE_LIMIT) return false
                onEnd(index)
                lastEnd = index
            }
        }
        if (lastEnd < text.length) {
            if (++count > ACTIVITY_LINE_LIMIT) return false
            onEnd(text.length)
        }
        return true
    }
    var count = 0
    if (!scan { count++ }) return null
    val ends = IntArray(count)
    var at = 0
    scan { ends[at++] = it }
    return ends
}

internal fun humanSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    // Locale.US on purpose: a size is a number, and a German or French device would otherwise
    // render it as "1,5 KB" while every other size in the app stays ASCII.
    bytes < 1024 * 1024 -> formatFixed1(bytes / 1024.0, Locale.US, " KB")
    bytes < 1024L * 1024 * 1024 -> formatFixed1(bytes / 1024.0 / 1024.0, Locale.US, " MB")
    else -> formatFixed2(bytes / 1024.0 / 1024.0 / 1024.0, Locale.US, " GB")
}

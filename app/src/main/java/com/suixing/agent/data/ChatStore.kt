package com.suixing.agent.data

import com.suixing.agent.core.decodeCoreObject
import com.suixing.agent.core.encodeCoreBytes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * 会话存储：每个会话一个 meta + 一份只追加的消息日志（#30/#31）。
 *
 * 原来一个会话是一个 JSON，每次保存都重新编码整份（30–50 MB 的会话 = 每轮 30 MB 读写），
 * 每次启动又要解析全部。日志按行组织，追加只写新增的几条；读侧按窗口/字节偏移取。
 */
/**
 * 一个会话的**全量**统计：轮数、步数、tokens、用时。
 *
 * 为什么需要它（用户实测）：标题栏那个「会话统计」原来是把界面上的消息列表加一遍，
 * 而列表只加载最近 12 轮（`readTail`）⇒ 显示的是「已加载那部分」，不是整个会话。
 * 用户的要求是**整个会话**。
 *
 * 怎么保证是整份：这些数字**跟着追加走** —— [ChatStore.appendTail] 把新落盘那几条加进来
 * （O(新增条数)），显示时直接读 meta，不需要为了一次统计去扫日志。
 */
@Serializable
internal data class ChatTotals(
    /** 用户提了几轮（`isTurnStart`）。 */
    val turns: Int = 0,
    /** 工具调用次数（role == TOOL）。 */
    val steps: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    /** Σ模型请求用时（含 TTFT），用于 decode 速率。 */
    val elapsedMs: Long = 0,
    /** Σ首字延迟。`elapsed - firstToken` 就是各轮 decode 段之和。 */
    val firstTokenMs: Long = 0,
    /** 最近一条**报了用量**的消息的 prompt tokens。 */
    val contextTokens: Int = 0,
    /** 单轮最大 token（末轮 prompt + 该轮 completion 之和）。按 runId 分组，与用量页口径一致。 */
    val longestTurnTokens: Long = 0,
    /** Last run's accumulator, so appending part of the same run keeps its complete total. */
    val trailingRunId: String? = null,
    val trailingRunPromptTokens: Long = 0,
    val trailingRunCompletionTokens: Long = 0,
    /** Complete task time; older metadata falls back to request time. */
    val wallElapsedMs: Long? = null,
    val trailingRunRequestMs: Long = 0,
    val trailingRunWallMs: Long? = null,
) {
    operator fun plus(other: ChatTotals): ChatTotals = ChatTotals(
        turns = turns + other.turns,
        steps = steps + other.steps,
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        cachedTokens = cachedTokens + other.cachedTokens,
        elapsedMs = elapsedMs + other.elapsedMs,
        firstTokenMs = firstTokenMs + other.firstTokenMs,
        // 这个字段是"最后一条"而不是"求和"，所以后一段覆盖前一段。
        contextTokens = if (other.contextTokens > 0) other.contextTokens else contextTokens,
        longestTurnTokens = maxOf(longestTurnTokens, other.longestTurnTokens),
    )

    companion object {
        val EMPTY = ChatTotals()
    }
}

/**
 * 顺序折叠加出整份 [ChatTotals]：除逐条求和外，还要算「单轮最大」——
 * 它需要跨消息的 runId 分组（末轮 prompt + 该轮 completion 之和），
 * `plus` 做不到，只能在这种有序折叠里顺路算。
 */
internal fun foldTotals(messages: List<StoredMessage>, initial: ChatTotals = ChatTotals.EMPTY): ChatTotals {
    NativeUsageAggregation.foldTotals(messages, initial)?.let { return it }
    var acc = initial
    var runId = initial.trailingRunId.orEmpty()
    var runPrompt = initial.trailingRunPromptTokens
    var runCompletion = initial.trailingRunCompletionTokens
    var longest = acc.longestTurnTokens
    for (message in messages) {
        acc += totalsOfMessage(message)
        val id = message.runId.orEmpty()
        if (id != runId) {
            if (runId.isNotEmpty()) {
                val turn = runPrompt + runCompletion
                if (turn > longest) longest = turn
            }
            runId = id
            runPrompt = 0L
            runCompletion = 0L
        }
        if (message.promptTokens > 0) runPrompt = message.promptTokens.toLong()
        runCompletion += message.completionTokens.toLong()
    }
    if (runId.isNotEmpty()) {
        val turn = runPrompt + runCompletion
        if (turn > longest) longest = turn
    }
    return foldWallElapsed(messages, initial, acc.copy(longestTurnTokens = maxOf(longest, acc.longestTurnTokens),
        trailingRunId = runId, trailingRunPromptTokens = runPrompt,
        trailingRunCompletionTokens = runCompletion))
}

private fun foldWallElapsed(messages: List<StoredMessage>, initial: ChatTotals, totals: ChatTotals): ChatTotals {
    var elapsed = initial.wallElapsedMs ?: initial.elapsedMs
    var runId = initial.trailingRunId.orEmpty()
    var requests = initial.trailingRunRequestMs
    var complete = initial.trailingRunWallMs
    for (message in messages) {
        val id = message.runId.orEmpty()
        if (id != runId || isTurnStart(message)) {
            runId = id
            requests = 0L
            complete = null
        }
        val previous = complete ?: requests
        requests += message.elapsedMs
        message.runElapsedMs?.let { complete = it }
        elapsed += (complete ?: requests) - previous
    }
    return totals.copy(wallElapsedMs = elapsed, trailingRunRequestMs = requests, trailingRunWallMs = complete)
}

/** 一条消息贡献的统计量。 */
internal fun totalsOfMessage(message: StoredMessage): ChatTotals = ChatTotals(
    turns = if (isTurnStart(message)) 1 else 0,
    steps = if (message.role == Roles.TOOL) 1 else 0,
    promptTokens = message.promptTokens,
    completionTokens = message.completionTokens,
    cachedTokens = message.cachedTokens,
    elapsedMs = message.elapsedMs,
    firstTokenMs = message.firstTokenMs,
    contextTokens = if (message.usageKnown) message.promptTokens else 0,
)

internal class ChatStore(private val root: File) {

    /**
     * The metadata of one conversation: what the list screen needs, plus the watermark that says
     * how much of the log is real.
     *
     * [messageCount], [turnCount], [lastMessageId] and [logBytes] are **maintained by this class**,
     * never by callers; [ChatStore.writeMeta] is for the other fields only. A meta whose watermark
     * disagrees with its log is a bug that [append] reports rather than repairs.
     */
    @Serializable
    internal data class ConversationMeta(
        val id: String,
        val title: String,
        val createdAt: Long,
        val updatedAt: Long,
        val pinned: Boolean = false,
        val archived: Boolean = false,
        val assistantId: String = "",
        val activeRuns: Map<String, String> = emptyMap(),
        val providerId: String? = null,
        val model: String? = null,
        val reasoningEffort: String? = null,
        val approvalMode: ApprovalMode? = null,
        val checkpoints: List<ContextCheckpoint> = emptyList(),
        /** Which `<id>.<gen>.jsonl` this record describes. See rule 2 above. */
        val gen: Int = 0,
        /** Committed length of that log, in bytes. Rule 1 above. */
        val logBytes: Long = 0,
        /** Messages committed to that log — what the list screen shows instead of parsing it. */
        val messageCount: Int = 0,
        /** Turns (a user message that is not a [StoredMessage.steer] and what follows it). */
        val turnCount: Int = 0,
        /** Id of the last committed message; the anchor an append has to line up with. */
        val lastMessageId: String = "",
        /**
         * 整个会话的统计。**跟着追加走**（[appendTail] 只累加新落盘的几条），
         * 所以「会话统计」不需要为了显示数字去扫一遍日志。
         */
        val totals: ChatTotals = ChatTotals(),
        /**
         * [totals] 是按多少条消息算出来的。
         *
         * 用来判断"统计跟当前日志对不对得上"：相等 ⇒ 直接读；不等（旧 meta 默认 -1）⇒
         * 需要一次性补算。这样旧会话也能得到正确的统计，而不是显示 0。
         */
        val totalsAt: Int = -1,
    ) {
        /** The list screen's copy of a conversation: every field, no messages. */
        fun toConversation(): Conversation = Conversation(
            id = id,
            title = title,
            createdAt = createdAt,
            updatedAt = updatedAt,
            messages = emptyList(),
            assistantId = assistantId,
            pinned = pinned,
            archived = archived,
            activeRuns = activeRuns,
            providerId = providerId,
            model = model,
            reasoningEffort = reasoningEffort,
            approvalMode = approvalMode,
            checkpoints = checkpoints,
            // **列表页要知道条数，但不该为此把整份记录读进内存**（#30：10 个会话 54 MB，
            // 全量解析常驻后 RSS 413 MB）。meta 里本来就存着 messageCount，这里直接带上去。
            messageCount = messageCount,
            turnCount = turnCount,
            committedLogBytes = logBytes,
        )

        /** The same conversation with [messages] attached — what [readTail] hands the screen. */
        fun toConversation(messages: List<StoredMessage>): Conversation =
            toConversation().copy(messages = messages)
    }

    /** One message and the byte offset of the line it was read from. */
    internal data class Entry(val message: StoredMessage, val offset: Long)

    /**
     * A slice of the log: `[startOffset, endOffset)` of the generation the meta names.
     *
     * [atStart] is true when the slice reaches byte 0, which is the only slice that may begin with
     * something other than a turn — the leading system message some transcripts open with.
     */
    internal data class MessageWindow(
        val messages: List<StoredMessage>,
        val startOffset: Long,
        val atStart: Boolean,
    )

    /** The chat's directory. Created on demand, never on a read. */
    private val dir: File = File(root, STORE_DIR)

    private fun logFile(meta: ConversationMeta): File = File(dir, "${meta.id}.${meta.gen}$LOG_SUFFIX")

    private fun metaFile(id: String): File = File(dir, "$id$META_SUFFIX")

    /** True when this chat is in the new format: a meta that names a log that exists. */
    fun has(id: String): Boolean {
        if (!metaFile(id).isFile) return false
        // Whatever generation the meta names is the one that has to be there.
        return logFile(readMeta(id) ?: return false).isFile
    }

    /**
     * The metadata of [id], or null when the chat has none (still a legacy `.json`).
     *
     * A meta file that exists but does not parse throws instead of reading as null: that is the
     * difference between "not migrated yet" and "this chat's bytes are broken", and only the
     * caller ([ChatRepository]) knows which recovery applies.
     */
    /**
     * **带缓存的 meta 读取**（优化清单 data-P1）。
     *
     * `readMeta` 原来每次都是 `isFile + readText + decode`，而一次用户操作里会被调用 2~3 遍
     * （`save()` → `writeTail()` → `write()`）。保留文件系统的
     * 完整修改时间和文件身份，以识别同长度的快速替换。只留最近 16 条。
     */
    internal data class MetaKey(
        val path: String,
        val length: Long,
        val modifiedSec: Long,
        val modifiedNsec: Int,
        val dev: Long = 0L,
        val ino: Long = 0L,
        val hasNativeIdentity: Boolean = false,
        val javaIdentity: Any? = null,
    )
    private data class CommittedMeta(val meta: ConversationMeta, val key: MetaKey)

    private val metaCache = object : LinkedHashMap<MetaKey, ConversationMeta>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MetaKey, ConversationMeta>?): Boolean =
            size > 16
    }
    // One shallow metadata reference per indexed chat, sharing its checkpoint lists with the
    // conversation index. Only fully committed metadata enters this table; bodies are not cached.
    private val committedMetas = java.util.concurrent.ConcurrentHashMap<String, CommittedMeta>()

    private fun metaKey(file: File): MetaKey? {
        when (val native = NativeChatMeta.stat(file)) {
            is NativeChatMeta.StatOutcome.Found -> return native.key
            NativeChatMeta.StatOutcome.NotFound -> return null
            NativeChatMeta.StatOutcome.Fallback -> Unit
        }
        val attributes = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        } catch (_: IOException) {
            return null
        }
        if (!attributes.isRegularFile) return null
        val instant = attributes.lastModifiedTime().toInstant()
        return MetaKey(
            path = file.absolutePath,
            length = attributes.size(),
            modifiedSec = instant.epochSecond,
            modifiedNsec = instant.nano,
            javaIdentity = attributes.fileKey(),
        )
    }

    fun readMeta(id: String): ConversationMeta? = readMetaFromFile(id, metaFile(id))

    internal fun readMetaFromFile(
        id: String,
        file: File,
        bypassNative: Boolean = false,
    ): ConversationMeta? {
        val key = metaKey(file) ?: run {
            committedMetas.remove(id)
            return null
        }
        if (!bypassNative) {
            committedMetas[id]?.takeIf { it.key == key }?.let { return it.meta }
            synchronized(metaCache) { metaCache[key] }?.let {
                if (committedMetas[id]?.key != key) {
                    committedMetas[id] = CommittedMeta(it, key)
                }
                return it
            }
        }
        val bytes = Files.readAllBytes(file.toPath())
        val parsed = (if (!bypassNative) NativeChatMeta.decode(bytes) else null)
            ?: chatJson.decodeFromString(ConversationMeta.serializer(), bytes.decodeToString())
        synchronized(metaCache) { metaCache[key] = parsed }
        committedMetas[id] = CommittedMeta(parsed, key)
        return parsed
    }

    internal fun cacheScannedMeta(id: String, meta: ConversationMeta, key: MetaKey) {
        synchronized(metaCache) { metaCache[key] = meta }
        committedMetas[id] = CommittedMeta(meta, key)
    }

    internal fun evictCommitted(id: String) {
        committedMetas.remove(id)
    }

    /**
     * Writes the non-watermark fields of [meta] (title, pin, archive, checkpoints, model choice…).
     *
     * Cheap on purpose: renaming a chat or recording a checkpoint must not touch the log at all,
     * which is exactly what used to cost a full re-encode of the transcript.
     */
    fun writeMeta(meta: ConversationMeta) {
        val file = metaFile(meta.id)
        // 写完立刻让该会话的缓存条目失效：长度与 mtime 恰好都没变时，键不会变。
        synchronized(metaCache) {
            val path = file.absolutePath
            metaCache.keys.removeAll { it.path == path }
        }
        writeAtomically(
            file,
            NativeChatMeta.encode(meta) ?: chatJson.encodeCoreBytes(ConversationMeta.serializer(), meta),
        )
        val key = metaKey(file)
        if (key == null) committedMetas.remove(meta.id)
        else committedMetas[meta.id] = CommittedMeta(meta, key)
    }

    /**
     * How a save reached the disk.
     *
     * [reason] is the word the caller logs, so a field report can be grepped for one shape:
     * `rewrite id=… bytes=… ms=… reason=inplace`.
     */
    internal enum class SaveKind(val reason: String) {
        /** Only the messages past the watermark were written. */
        APPEND("append"),

        /** The list grew, but not from where the log ends — history was edited and extended. */
        REWRITE_ANCHOR("anchor"),

        /** Same length: an edit in place, which the anchor cannot see. */
        REWRITE_INPLACE("inplace"),

        /** Shorter than the log: a deliberate drop, only ever through [rewrite]. */
        REWRITE_SHRINK("shrink"),
        ;

        /** True when the whole transcript was written again. */
        val rewrote: Boolean get() = this != APPEND
    }

    internal data class Saved(val meta: ConversationMeta, val kind: SaveKind)

    /**
     * Writes [messages] as this chat's transcript, appending when that is what the change was and
     * replacing the log when it is not.
     *
     * This is what [ChatRepository.save] calls, and it is the safe default because it can only
     * ever *add* to the log on its own: anything else — a message the user edited in place, a
     * branch switch that rewrote history — falls through to [rewrite] with the list it was given.
     * A same-length edit has to rewrite: the anchor below only proves the *last* committed message
     * still lines up, not that the ones above it do, and the log is far too big to compare whole.
     *
     * Shortening is still an error, because the one caller that legitimately does it
     * (`editAndResend`) knows it does and calls [rewrite] itself. Turning a page-load into a
     * silent "user deleted 800 messages" is the failure this whole split exists to prevent.
     */
    fun save(committed: ConversationMeta, messages: List<StoredMessage>): Saved {
        val grows = messages.size > committed.messageCount
        val continues = grows && (
            committed.messageCount == 0 ||
                messages[committed.messageCount - 1].id == committed.lastMessageId
            )
        return when {
            continues -> Saved(append(committed, messages), SaveKind.APPEND)
            // A shorter list is still an error, even though [rewrite] could absorb it: the
            // caller may be holding a page of the conversation, and rewriting that page would
            // delete everything above it. A caller that really means to drop history says so by
            // calling [rewrite] itself, which is how editAndResend reaches the disk.
            messages.size < committed.messageCount -> throw ConversationLogShrunkException(
                "chat ${committed.id}: log has ${committed.messageCount} messages, caller holds " +
                    "${messages.size} — a shorter list means it was not loaded whole; call " +
                    "rewrite() to drop history on purpose",
            )
            // Grew, but not from where the log ends: history was edited and extended.
            grows -> Saved(rewrite(committed, messages), SaveKind.REWRITE_ANCHOR)
            // Same length: an edit in place, which the anchor above cannot see.
            else -> Saved(rewrite(committed, messages), SaveKind.REWRITE_INPLACE)
        }
    }

    /**
     * Appends whatever [messages] has past [committed]'s watermark, then records the new watermark.
     *
     * [committed] must be the meta as it was **read back from disk**, not a value built up in
     * memory: it is what this method trusts to say where the log ends. Its other fields are
     * carried into the returned meta, so a caller that also renamed the chat passes
     * `readMeta(id)!!.copy(title = …)` and gets both changes in one write.
     *
     * Fails instead of guessing when the list does not continue the log:
     * - shorter than the log ([ConversationLogShrunkException]) — a caller that only loaded a page
     *   of the conversation, and would have silently deleted everything above it. The one
     *   legitimate way to shorten a conversation is [rewrite], called deliberately.
     * - not the same message at the watermark ([ConversationLogMismatchException]) — an edit or a
     *   branch switch rewrote history, which has to be a [rewrite].
     *
     * On failure the log is untouched.
     */
    fun append(committed: ConversationMeta, messages: List<StoredMessage>): ConversationMeta {
        val from = committed.messageCount
        if (messages.size < from) {
            throw ConversationLogShrunkException(
                "chat ${committed.id}: log has $from messages, caller holds ${messages.size} — " +
                    "a shorter list means it was not loaded whole; use rewrite() to drop history",
            )
        }
        if (messages.size == from) return committed
        if (from > 0 && messages[from - 1].id != committed.lastMessageId) {
            throw ConversationLogMismatchException(
                "chat ${committed.id}: message ${committed.lastMessageId} is no longer at " +
                    "position ${from - 1} (found ${messages[from - 1].id}) — history was edited",
            )
        }
        return appendTail(committed, messages.subList(from, messages.size))
    }

    /** Writes [tail] onto the end of the log and advances the meta. */
    private fun appendTail(committed: ConversationMeta, tail: List<StoredMessage>): ConversationMeta {
        var bytesWritten = 0L
        val log = logFile(committed)
        log.parentFile?.mkdirs()
        RandomAccessFile(log, "rw").use { raf ->
            // **「元数据说空、文件非空」不是可覆盖状态**（评审 M-3，不可逆）。
            //
            // 真实路径：某个会话的 `.meta` 被隔离（改名 `.meta.corrupt`）之后，下次启动
            // `migratePending → migrateOne` 看到"store 里没有这个会话"就会
            // `store.append(newMeta(...), legacyMessages)`；而 `newMeta` 的 `logBytes = 0`
            // ⇒ 下面的 `setLength(0)` 会把**还在那儿的孤儿日志**清空再写进去。
            // 直接抛：宁可让迁移失败并留下痕迹，也不要静默清掉一份完整日志。
            // 判据里**必须带上"meta 文件不在了"**（评审 8 第 2 条）：
            // 「首次追加快写完、meta 还没改名就崩了」也会留下 `newMeta`(0/0) + 非空日志，
            // 而那是本类规则 1 明确允许的**自愈残留**（下一个 writer 截回水位即可）。
            // 只有 meta 文件真的不见（被隔离成 `.meta.corrupt`）才是孤儿，才该拒绝。
            if (committed.logBytes == 0L && committed.messageCount == 0 && raf.length() > 0L &&
                !metaFile(committed.id).isFile
            ) {
                throw ConversationLogDamagedException(
                    "chat ${committed.id}: meta says empty but the log holds ${raf.length()} bytes " +
                        "— refusing to truncate an orphan log",
                )
            }
            // Anything past the commit boundary is a leftover from a save that died between
            // writing bytes and recording them. It is not history, so it goes before we add to it.
            if (raf.length() < committed.logBytes) {
                throw ConversationLogDamagedException(
                    "chat ${committed.id}: log is ${raf.length()} bytes, meta says " +
                        "${committed.logBytes} — bytes went missing",
                )
            }
            if (raf.length() > committed.logBytes) raf.setLength(committed.logBytes)
            raf.seek(committed.logBytes)
            try {
                bytesWritten = appendEncoded(raf, tail)
                raf.fd.sync()
            } catch (e: Throwable) {
                // Put the log back the way the meta describes it, so the next attempt starts
                // from a boundary instead of from a half-written line.
                try { raf.setLength(committed.logBytes) } catch (_: Throwable) {}
                throw e
            }
        }
        val next = committed.copy(
            logBytes = committed.logBytes + bytesWritten,
            messageCount = committed.messageCount + tail.size,
            turnCount = committed.turnCount + tail.count { isTurnStart(it) },
            lastMessageId = tail.last().id,
            // 会话统计跟着追加走：只累加**新落盘**这几条，不重扫日志。
            // longestTurn 跨 runId，顺序折叠才能算 —— 起点带 committed 的旧值，新 tail 并入
            totals = foldTotals(tail, committed.totals),
            // **只有原统计本来就是全量时，追加后的才是全量**（评审 S-4）。
            // 旧 meta 的 `totalsAt` 可能落后于 `messageCount`（历史版本没维护这两列），
            // 那种情况下累加出来的是"残缺基数 + 新尾巴"，若把 `totalsAt` 写成新的条数，
            // `sessionTotals` 会认为统计有效、**永远不再补算**（列表页统计从此偏小）。
            // 所以对不齐时写 -1，让下游知道"这份统计需要重算"。
            totalsAt = if (committed.totalsAt == committed.messageCount &&
                (committed.messageCount == 0 || committed.totals.trailingRunId != null)) {
                committed.messageCount + tail.size
            } else {
                -1
            },
        )
        writeMeta(next)
        return next
    }

    /**
     * Appends [newMessages] to the end of the log.
     *
     * Unlike [save]/[append], the caller does **not** need the whole transcript — only the
     * messages that came after the log's last one. That is exactly what a paged UI has: the
     * screen holds the last N turns, and everything below the fold is already on disk.
     *
     * Without this, saving from a paged UI has only two options, both wrong: write the page
     * as if it were the whole thing (truncates history) or refuse (crashes the app).
     *
     * The caller must have found [committed]'s `lastMessageId` inside its own list, so the
     * new messages really do continue the log.
     */
    fun appendNew(committed: ConversationMeta, newMessages: List<StoredMessage>): ConversationMeta {
        if (newMessages.isEmpty()) return committed
        return appendTail(committed, newMessages)
    }

    /**
     * Replaces the whole log with [messages] and points the meta at it.
     *
     * This is the only way a conversation gets shorter, and it is what `editAndResend` has to call:
     * that feature drops every message after the edited question on purpose, so it cannot go
     * through [append]'s "must continue the log" check.
     *
     * Safe against a kill at any point (rule 2 in the class docs): the new generation is written
     * and synced whole before the meta names it, so the previous conversation stays readable if
     * this dies halfway.
     */
    fun rewrite(base: ConversationMeta, messages: List<StoredMessage>): ConversationMeta {
        val gen = base.gen + 1
        val bytes = encode(messages)
        val next = base.copy(
            gen = gen,
            logBytes = bytes.size.toLong(),
            messageCount = messages.size,
            turnCount = messages.count { isTurnStart(it) },
            lastMessageId = messages.lastOrNull()?.id ?: "",
            // **统计也要跟着重算**（评审 S1）：五个水位字段原来只有这俩没更新。
            // 后果不是丢数据，而是「条数恰好相等时（同长编辑/同长 rewrite）」`sessionTotals`
            // 会认为统计仍然有效、直接用**过期值**；不等时又要整份 `store.all` 重扫一次
            // （30MB 会话可感知）。这里顺手算掉，改写本来就要遍历一遍消息。
            totals = foldTotals(messages),
            totalsAt = messages.size,
        )
        writeAtomically(logFile(next), bytes)
        writeMeta(next)
        // Only now is the old generation unreachable: a crash before the meta write above leaves
        // it named by the surviving meta, which is exactly the fallback we want.
        pruneGens(base.id, keep = gen)
        return next
    }

    /** Every committed message, in order. What `loadFull` / export still need. */
    fun all(meta: ConversationMeta): List<StoredMessage> = from(meta, 0)

    /**
     * A message plus the byte offset **after** it — the point a later scan resumes from.
     *
     * The offset is the *next* line's start, so resuming there never re-reads this message
     * and never starts mid-line.
     */
    data class SlicedMessage(val message: StoredMessage, val endOffset: Long)

    /**
     * Every committed message, each with the offset after it.
     *
     * This is what makes an **incremental** scan possible (#30): the usage panel used to
     * parse every transcript in full, just to count the tokens of the messages it had not
     * counted yet. With the offsets, the next scan reads only the bytes after the last
     * message it folded in.
     */
    fun allSliced(meta: ConversationMeta): List<SlicedMessage> = slicedFrom(meta, 0)

    /** Every committed message from [startOffset] on, each with the offset after it. */
    fun slicedFrom(meta: ConversationMeta, startOffset: Long): List<SlicedMessage> =
        openRead(meta).use { it.slicedFrom(startOffset) }

    /** Every committed message from the line at [startOffset] to the end. */
    fun from(meta: ConversationMeta, startOffset: Long): List<StoredMessage> =
        openRead(meta).use { it.from(startOffset) }

    /** The newest [turns] turns. What opening a conversation reads. */
    fun tail(meta: ConversationMeta, turns: Int, checkpoint: ChatLogCheckpoint? = null): MessageWindow =
        window(meta, meta.logBytes, turns, checkpoint)

    /** Open the committed generation once. Unlink/rewrite cannot change this open descriptor. */
    internal fun committedRead(id: String): ReadSnapshot? {
        val committed = committedMetas[id] ?: return null
        if (committed.key != metaKey(metaFile(id))) {
            // Restores or another store instance must take the ordinary metadata-read path.
            committedMetas.remove(id, committed)
            return null
        }
        return openRead(committed.meta)
    }

    internal fun retainCommitted(ids: Set<String>) { committedMetas.keys.retainAll(ids) }

    internal fun openRead(meta: ConversationMeta): ReadSnapshot {
        val log = logFile(meta)
        if (!log.isFile) throw ConversationLogDamagedException("chat ${meta.id}: no log at ${log.name}")
        return ReadSnapshot(meta, RandomAccessFile(log, "r"), log.name)
    }

    internal inner class ReadSnapshot(
        val meta: ConversationMeta,
        private val file: RandomAccessFile,
        private val name: String,
    ) : java.io.Closeable {
        fun tail(turns: Int, checkpoint: ChatLogCheckpoint? = null): MessageWindow =
            window(meta.logBytes, turns, checkpoint)
        fun window(endOffset: Long, turns: Int, checkpoint: ChatLogCheckpoint? = null): MessageWindow =
            windowFrom(file, name, endOffset.coerceIn(0, meta.logBytes), turns, checkpoint)
        /** Both native projection and compatibility fallback read this exact open generation. */
        internal suspend fun usageProjection(startOffset: Long): UsageProjection? =
            NativeUsageProjection.project(file.fd, startOffset.coerceIn(0, meta.logBytes), meta.logBytes)

        fun offsetOf(messageId: String): Long? = offsetOf(file, meta.logBytes, messageId)

        /** Find both anchors in the same committed range. Negative offsets are missing. */
        fun checkpointOffsets(first: String, last: String): LongArray {
            val firstNeedle = messageNeedle(first)
            val lastNeedle = messageNeedle(last)
            return NativeChatLog.locatePair(file, meta.logBytes, firstNeedle, lastNeedle)
                ?: locateLines(file, meta.logBytes, listOf(firstNeedle, lastNeedle))
        }

        fun from(startOffset: Long): List<StoredMessage> =
            entriesFrom(startOffset).map { it.message }

        private fun entriesFrom(startOffset: Long): List<Entry> =
            readEntries(file, name, startOffset.coerceIn(0, meta.logBytes), meta.logBytes)

        fun slicedFrom(startOffset: Long): List<SlicedMessage> {
            val entries = entriesFrom(startOffset)
            return entries.mapIndexed { index, entry ->
                // Blank lines are excluded; the watermark is the next nonempty line's start.
                val end = entries.getOrNull(index + 1)?.offset ?: meta.logBytes
                SlicedMessage(entry.message, end)
            }
        }
        override fun close() = file.close()
    }

    /**
     * Up to [turns] complete turns ending at [endOffset], which is where the reader has scrolled
     * to — [tail]'s offset to start with, then the returned [MessageWindow.startOffset] for each
     * 「加载更早」. Returns from the start of a turn, so a card of tool results never shows up on
     * screen without the question that asked for it.
     *
     * Reads a window and grows it until it holds enough turns: a turn here can be megabytes
     * when the answer carried screenshots, so the window is measured in what it found, not in a
     * fixed size.
     */
    fun window(meta: ConversationMeta, endOffset: Long, turns: Int, checkpoint: ChatLogCheckpoint? = null): MessageWindow {
        require(turns >= 1) { "turns must be at least 1, was $turns" }
        val log = logFile(meta)
        if (!log.isFile) throw ConversationLogDamagedException("chat ${meta.id}: no log at ${log.name}")
        val end = endOffset.coerceIn(0, meta.logBytes)
        return RandomAccessFile(log, "r").use { windowFrom(it, log.name, end, turns, checkpoint) }
    }

    private fun windowFrom(
        file: RandomAccessFile, name: String, end: Long, turns: Int, checkpoint: ChatLogCheckpoint?,
    ): MessageWindow {
        require(turns >= 1) { "turns must be at least 1, was $turns" }
        checkpoint?.check()
        if (end == 0L) return MessageWindow(emptyList(), 0, atStart = true)
        NativeChatLog.windowStart(file, end, turns, checkpoint)?.takeIf { end - it <= Int.MAX_VALUE }?.let { start ->
            val entries = readEntries(file, name, start, end, checkpoint)
            return MessageWindow(entries.messagesFrom(0), entries.firstOrNull()?.offset ?: start, atStart = start == 0L)
        }

        var budget = INITIAL_WINDOW_BYTES
        var parsedFrom = end
        var entries = emptyList<Entry>()
        while (true) {
            checkpoint?.check()
            val rawFrom = (end - budget).coerceAtLeast(0)
            val atStart = rawFrom == 0L
            // A window that starts mid-line would decode a truncated message: skip to the next
            // line boundary. It costs one partial turn, which the cut below drops anyway.
            val from = if (atStart) 0 else minOf(parsedFrom, startOfNextLine(file, rawFrom, end))
            // Each complete line is decoded once, even when a huge turn requires expansion.
            val prefix = readEntries(file, name, from, parsedFrom, checkpoint)
            if (prefix.isNotEmpty()) {
                entries = if (entries.isEmpty()) {
                    prefix
                } else {
                    ArrayList<Entry>(prefix.size + entries.size).apply {
                        addAll(prefix)
                        addAll(entries)
                    }
                }
            }
            parsedFrom = from
            val cut = NativeChatLog.cut(entries, turns, atStart) ?: findWindowCut(entries, turns, atStart)
            if (cut >= 0) {
                val first = entries[cut].offset
                return MessageWindow(
                    messages = entries.messagesFrom(cut),
                    startOffset = first,
                    atStart = atStart && cut == 0,
                )
            }
            if (atStart) return MessageWindow(entries.messagesFrom(0), 0, atStart = true)
            // On longer logs, try 512 KiB before 1 MiB to avoid decoding extra messages.
            val growth = if (end > INITIAL_WINDOW_BYTES * 4 && budget < INITIAL_WINDOW_BYTES * 4) 2 else 4
            budget = (budget * growth).coerceAtMost(end)
        }
    }

    private fun findWindowCut(entries: List<Entry>, turns: Int, atStart: Boolean): Int {
        if (entries.isEmpty()) return -1
        var nthCut = -1
        var seen = 0
        for (i in entries.lastIndex downTo 0) {
            if (isTurnStart(entries[i].message)) {
                seen++
                if (seen == turns) {
                    nthCut = i
                    if (!atStart) return nthCut
                } else if (seen > turns) {
                    return nthCut
                }
            }
        }
        return if (atStart) 0 else -1
    }

    private fun List<Entry>.messagesFrom(startIndex: Int): List<StoredMessage> {
        if (startIndex >= size) return emptyList()
        val out = ArrayList<StoredMessage>(size - startIndex)
        for (i in startIndex until size) out.add(this[i].message)
        return out
    }

    /**
     * Byte offset of the line that holds message [messageId], or null.
     *
     * Used to rebuild the wire from the last compression checkpoint without parsing everything
     * above it: [StoredMessage.id] is the first field of every line, and a real newline byte
     * inside a line is impossible (the encoder escapes it), so a line starting with
     * `{"id":"<id>"` is the message itself and never a mention of it inside someone's text.
     */
    /**
     * The id of the **first** message in the log, or null when the log is empty.
     *
     * The guard needs it to tell "the whole transcript" from "a window that starts in the
     * middle" (issue #33): comparing the **count** is not enough, because a freshly built
     * meta has `messageCount == 0` — that means "just created", not "empty" — and with
     * `known == 0` the guard used to let anything through, so a `readTail` window overwrote
     * hundreds of messages.
     *
     * Only the first line is read; the rest of the log is never touched.
     */
    /** 这个 meta 指向的日志文件（详情弹窗/导出/诊断用）。不存在时返回 null。 */
    fun logFileOf(meta: ConversationMeta): java.io.File? =
        logFile(meta).takeIf { it.isFile }

    fun firstMessageId(meta: ConversationMeta): String? {
        val log = logFile(meta)
        if (!log.isFile || meta.logBytes <= 0) return null
        RandomAccessFile(log, "r").use { raf ->
            val headLen = minOf(4096L, meta.logBytes).toInt()
            val head = ByteArray(headLen)
            raf.readFully(head)
            var lineEnd = 0
            while (lineEnd < headLen && head[lineEnd] != NEWLINE) lineEnd++
            val prefix = FIRST_ID_PREFIX
            if (lineEnd <= prefix.size) return null
            for (i in prefix.indices) {
                if (head[i] != prefix[i]) return null
            }
            var end = prefix.size
            while (end < lineEnd && head[end] != QUOTE_BYTE) end++
            if (end <= prefix.size || end >= lineEnd) return null
            return String(head, prefix.size, end - prefix.size, Charsets.UTF_8)
        }
    }

    fun offsetOf(meta: ConversationMeta, messageId: String): Long? {
        val log = logFile(meta)
        if (!log.isFile || messageId.isEmpty()) return null
        return RandomAccessFile(log, "r").use { offsetOf(it, meta.logBytes, messageId) }
    }

    private fun offsetOf(raf: RandomAccessFile, end: Long, messageId: String): Long? {
        if (messageId.isEmpty()) return null
        val needle = messageNeedle(messageId)
        val found = NativeChatLog.locate(raf, 0, end, needle) ?: locateLines(raf, end, listOf(needle))[0]
        return found.takeIf { it >= 0 }
    }

    private fun messageNeedle(messageId: String) =
        "{\"id\":\"$messageId\"".toByteArray(Charsets.UTF_8)

    private fun locateLines(raf: RandomAccessFile, limit: Long, needles: List<ByteArray>): LongArray {
        val found = LongArray(needles.size) { -1 }
        val overlap = needles.maxOf { it.size } - 1
        var pending = found.size
        var end = limit
        val maxReadLen = (minOf(SEARCH_CHUNK.toLong(), limit) + 1 + overlap).toInt()
        val buf = ByteArray(maxReadLen)
        while (end > 0) {
            val from = (end - SEARCH_CHUNK).coerceAtLeast(0)
            // Preserve the preceding byte for the line-start check and overlap split IDs.
            val readFrom = (from - 1).coerceAtLeast(0)
            val readEnd = minOf(limit, end + overlap)
            val readLen = (readEnd - readFrom).toInt()
            raf.seek(readFrom)
            raf.readFully(buf, 0, readLen)
            val first = (from - readFrom).toInt()
            for (i in (end - readFrom - 1).toInt() downTo first) {
                if (buf[i] != OPEN_BRACE_BYTE || !isLineStart(readFrom, i, buf, null)) continue
                for (slot in needles.indices) {
                    val needle = needles[slot]
                    if (found[slot] < 0 && i <= readLen - needle.size && regionMatches(buf, i, needle)) {
                        found[slot] = readFrom + i
                        if (--pending == 0) return found
                    }
                }
            }
            end = from
        }
        return found
    }

    /**
     * 命中处是不是**行首**。
     *
     * 只有行首才算（消息 id 也可能出现在正文里）。抽出成函数是为了能被单测覆盖 ——
     * 分块扫描里 `buf[i - 1]` 在 `i == 0` 处是**越界**的（评审 S4），
     * 而这条分支只在「needle 起点正好落在块边界」时才走到，靠真实日志很难碰。
     */
    internal fun isLineStart(pos: Long, i: Int, buf: ByteArray, previousChunkLast: Byte?): Boolean =
        when {
            pos + i == 0L -> true                       // 文件第一个字节
            i > 0 -> buf[i - 1] == NEWLINE
            else -> previousChunkLast == NEWLINE        // i == 0：看上一块最后那个字节
        }

    /** Deletes the chat's store: the meta and every generation of its log. */
    fun discard(id: String) {
        committedMetas.remove(id)
        metaFile(id).delete()
        dir.listFiles { file -> file.name.startsWith("$id.") && file.name.endsWith(LOG_SUFFIX) }
            ?.forEach { it.delete() }
    }

    /**
     * The metadata for a conversation that has no log yet — a brand-new chat, or one being
     * migrated out of the old single-file format.
     *
     * The watermark is zeroed on purpose: the next save then appends the whole transcript from
     * byte 0, which is exactly what writing it fresh means.
     */
    fun newMeta(conversation: Conversation): ConversationMeta =
        metaOf(conversation, gen = 0, logBytes = 0)
            // 水位全部归零 —— **包括统计**（`totals` / `totalsAt`）：下一次 append 会从头
            // 把落盘的每一条累加进来。不归零的话首次追加会把整份统计又加一遍
            // （单测抓到过：20 条消息算成 20 轮）。
            .copy(
                messageCount = 0,
                turnCount = 0,
                lastMessageId = "",
                totals = ChatTotals.EMPTY,
                totalsAt = 0,
            )

    /**
     * Builds the meta for [conversation] whose log has already been written at [logBytes].
     *
     * Migration and the first write share this: the counts always come from the messages that were
     * actually written, never from a number kept somewhere else.
     */
    fun metaOf(conversation: Conversation, gen: Int, logBytes: Long): ConversationMeta =
        ConversationMeta(
            id = conversation.id,
            title = conversation.title,
            createdAt = conversation.createdAt,
            updatedAt = conversation.updatedAt,
            pinned = conversation.pinned,
            archived = conversation.archived,
            assistantId = conversation.assistantId,
            activeRuns = conversation.activeRuns,
            providerId = conversation.providerId,
            model = conversation.model,
            reasoningEffort = conversation.reasoningEffort,
            approvalMode = conversation.approvalMode,
            checkpoints = conversation.checkpoints,
            gen = gen,
            logBytes = logBytes,
            messageCount = conversation.messages.size,
            turnCount = conversation.messages.count { isTurnStart(it) },
            lastMessageId = conversation.messages.lastOrNull()?.id ?: "",
            // 传进来的一定是**完整**消息列表（新会话 / rewrite / 迁移），所以这就是整份。
            totals = foldTotals(conversation.messages),
            totalsAt = conversation.messages.size,
        )

    /**
     * Encodes [messages] as the log's bytes: one record per line, each newline-terminated.
     *
     * **不再先拼巨型 String**（优化清单 data-P1）：`buildString{…}.toByteArray()` 的峰值是
     * 「String(UTF-16) + 结果数组」≈3N；改逐条编码进 ByteArrayOutputStream，峰值 2N，
     * 也不产生几十 MB 的中间字符串。输出字节不变。
     */
    fun encode(messages: List<StoredMessage>): ByteArray {
        NativeChatLog.encodeJsonl(messages)?.let { return it }
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val newline = 10
        for (message in messages) {
            out.write(chatJson.encodeCoreBytes(StoredMessage.serializer(), message))
            out.write(newline)
        }
        return out.toByteArray()
    }

    /**
     * Writes the same bytes as [encode] straight to the log and returns their count.
     *
     * The append path only needs the byte count and the bytes on disk. Encoding into a
     * `ByteArrayOutputStream` and then calling `toByteArray()` held two full copies of a
     * screenshot-heavy tail at once; this keeps one message's bytes at a time.
     */
    private fun appendEncoded(raf: RandomAccessFile, messages: List<StoredMessage>): Long {
        var total = 0L
        for (message in messages) {
            val nativeLine = NativeChatLog.encodeMessageLine(message)
            if (nativeLine != null) {
                raf.write(nativeLine)
                total += nativeLine.size.toLong()
            } else {
                val bytes = chatJson.encodeCoreBytes(StoredMessage.serializer(), message)
                raf.write(bytes)
                raf.write(10)
                total += bytes.size + 1L
            }
        }
        return total
    }

    /** Deletes every generation of `id` but [keep]. */
    private fun pruneGens(id: String, keep: Int) {
        dir.listFiles { file ->
            file.name.startsWith("$id.") && file.name.endsWith(LOG_SUFFIX) &&
                file.name != "$id.$keep$LOG_SUFFIX"
        }?.forEach { it.delete() }
    }

    /** The byte offset of the first line start at or after [from], or [end] when there is none. */
    private fun startOfNextLine(log: File, from: Long, end: Long): Long {
        return RandomAccessFile(log, "r").use { startOfNextLine(it, from, end) }
    }

    private fun startOfNextLine(raf: RandomAccessFile, from: Long, end: Long): Long {
            NativeChatLog.nextLine(raf, from, end, SKIP_PROBE)?.let { return it }
            raf.seek(from)
            val probe = ByteArray(minOf(SKIP_PROBE, end - from).toInt())
            raf.readFully(probe)
            val index = probe.indexOf(NEWLINE)
            return if (index < 0) end else from + index + 1
    }

    /** Parses the committed lines in `[from, end)`. Never crosses the commit boundary. */
    private fun readEntries(
        file: RandomAccessFile, name: String, from: Long, end: Long, checkpoint: ChatLogCheckpoint? = null,
    ): List<Entry> {
        checkpoint?.check()
        if (end <= from) return emptyList()
        if (file.length() < end) {
            throw ConversationLogDamagedException(
                "chat $name: the log is ${file.length()} bytes but its meta claims $end",
            )
        }
        val span = end - from
        require(span <= Int.MAX_VALUE) { "window of $span bytes is too large to read at once" }
        NativeChatLog.read(file, name, from, end, chatJson, checkpoint)?.let { return it }
        val bytes = ByteArray(span.toInt())
        file.seek(from)
        if (checkpoint == null) file.readFully(bytes) else {
            var offset = 0
            while (offset < bytes.size) {
                checkpoint.check()
                val length = minOf(64 * 1024, bytes.size - offset)
                file.readFully(bytes, offset, length)
                offset += length
            }
            checkpoint.check()
        }
        val entries = ArrayList<Entry>()
        var start = 0
        var index = 0
        while (index <= bytes.size) {
            if (index == bytes.size || bytes[index] == NEWLINE) {
                if (index > start) {
                    checkpoint?.check()
                    val line = String(bytes, start, index - start, Charsets.UTF_8)
                    val message = runCatching {
                        chatJson.decodeCoreObject(StoredMessage.serializer(), line)
                    }.getOrElse { cause ->
                        throw ConversationLogDamagedException(
                            "chat $name: line ${index - start} bytes at offset " +
                                "${from + start} does not parse: ${cause.message}",
                        )
                    }
                    entries.add(Entry(message, from + start))
                }
                start = index + 1
            }
            index++
        }
        return entries
    }

    private fun regionMatches(buf: ByteArray, at: Int, needle: ByteArray): Boolean {
        for (i in needle.indices) if (buf[at + i] != needle[i]) return false
        return true
    }

    /** Writes [bytes] to [target] through a synced temp file and an atomic rename. */
    private fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.flush()
            // The rename is only atomic about *which* name the bytes are under; without this the
            // bytes themselves can still be in the page cache when the process dies.
            out.fd.sync()
        }
        if (!temp.renameTo(target)) {
            // renameTo reports failure by returning false instead of throwing. Fall back to a
            // direct write and let its exception surface: a silently swallowed save is how a
            // finished turn disappears from disk.
            try {
                target.writeBytes(bytes)
                syncDirectory(target.parentFile)
            } finally {
                temp.delete()
            }
            return
        }
        syncDirectory(target.parentFile)
    }

    /**
     * Makes the rename itself durable, best effort.
     *
     * A directory's own entry list is not covered by syncing its files: without this a power cut
     * can bring back the pre-rename directory while the file it named is already gone. Not every
     * platform allows opening a directory (the JVM unit tests run on Windows, where it throws), so
     * this is a hint rather than a requirement — the watermark is what keeps a lost rename from
     * costing history.
     */
    private fun syncDirectory(directory: File?) {
        if (directory == null) return
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Throwable) {}
    }

    private companion object {
        /** Bytes to look back through when a window comes up short of turns. */
        const val INITIAL_WINDOW_BYTES = 256L * 1024

        /** How far a window may scan forward for the start of a line it lands in the middle of. */
        const val SKIP_PROBE = 64L * 1024

        /** Chunk size for the byte search behind [offsetOf]. */
        const val SEARCH_CHUNK = 1 shl 20

        val NEWLINE = '\n'.code.toByte()

        val QUOTE_BYTE = '"'.code.toByte()

        val OPEN_BRACE_BYTE = '{'.code.toByte()

        val FIRST_ID_PREFIX = "{\"id\":\"".toByteArray(Charsets.UTF_8)

        val chatJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** `filesDir/chats/store/` — [ChatStore]'s own directory. */
internal const val STORE_DIR = "store"

/** `<chatId>.<gen>.jsonl` — one [StoredMessage] per line. */
internal const val LOG_SUFFIX = ".jsonl"

/** `<chatId>.meta` — no `.json` extension on purpose: every listing of `filesDir/chats` picks */
/** files out by `extension == "json"`, and nothing in here may be mistaken for a conversation. */
internal const val META_SUFFIX = ".meta"

/** A user message that is not a steer opens a turn; everything after it belongs to that turn. */
internal fun isTurnStart(message: StoredMessage): Boolean =
    message.role == Roles.USER && !message.steer

/**
 * Everything a caller is allowed to set on a chat, copied from [conversation].
 *
 * The watermark ([ChatStore.ConversationMeta.logBytes] and the counts beside it) is deliberately
 * absent: it describes the log on disk, so only the store may touch it. This is what makes
 * "rename the chat" and "append two messages" one call each instead of two competing writers.
 */
internal fun ChatStore.ConversationMeta.withFieldsOf(
    conversation: Conversation,
): ChatStore.ConversationMeta = copy(
    title = conversation.title,
    createdAt = conversation.createdAt,
    updatedAt = conversation.updatedAt,
    pinned = conversation.pinned,
    archived = conversation.archived,
    assistantId = conversation.assistantId,
    activeRuns = conversation.activeRuns,
    providerId = conversation.providerId,
    model = conversation.model,
    reasoningEffort = conversation.reasoningEffort,
    approvalMode = conversation.approvalMode,
    checkpoints = conversation.checkpoints,
)

/**
 * The caller's list does not continue the log: it was loaded from a page, and writing it back
 * would have deleted every message the page did not bring with it.
 *
 * Its own type so [ChatRepository] can tell this apart from a genuinely broken file: this one is
 * a programming error at the call site, not damage on disk.
 */
internal class ConversationLogShrunkException(message: String) : IllegalStateException(message)

/** The message the log ends with is no longer the one the caller has at that position. */
internal class ConversationLogMismatchException(message: String) : IllegalStateException(message)

/** The log and its meta disagree, or a line does not parse: the bytes on disk are broken. */
internal class ConversationLogDamagedException(message: String) : IllegalStateException(message)

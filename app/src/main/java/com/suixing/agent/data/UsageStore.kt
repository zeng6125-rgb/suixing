package com.suixing.agent.data

import com.suixing.agent.core.decodeCoreObject
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.LocalDate
import com.suixing.agent.agent.SubagentRecords
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The four token buckets the endpoint reports per assistant message, summed. Long
 * because a heavy user's cumulative prompt tokens pass Int range well before the
 * cache is ever cleared.
 */
@androidx.compose.runtime.Immutable
@Serializable
data class TokenTally(
    val prompt: Long = 0,
    val completion: Long = 0,
    val reasoning: Long = 0,
    val cached: Long = 0,
) {
    operator fun plus(message: StoredMessage): TokenTally = TokenTally(
        prompt = prompt + message.promptTokens.coerceAtLeast(0),
        completion = completion + message.completionTokens.coerceAtLeast(0),
        reasoning = reasoning + message.reasoningTokens.coerceAtLeast(0),
        cached = cached + message.cachedTokens.coerceAtLeast(0),
    )

    operator fun plus(other: TokenTally): TokenTally = TokenTally(
        prompt = prompt + other.prompt,
        completion = completion + other.completion,
        reasoning = reasoning + other.reasoning,
        cached = cached + other.cached,
    )

    val total: Long get() = prompt + completion
}

/** One day's usage, shaped to feed a bar chart straight in: an x label and heights. */
@androidx.compose.runtime.Immutable
@Serializable
data class DayUsage(
    val date: String,
    val tokens: TokenTally = TokenTally(),
    val reported: Long = 0,
    val unreported: Long = 0,
)

/** One model's share of the total. */
@androidx.compose.runtime.Immutable
@Serializable
data class ModelUsage(
    val model: String,
    val tokens: TokenTally = TokenTally(),
    val reported: Long = 0,
    val unreported: Long = 0,
)

/** Counts describe requests, including requests for which the endpoint reported no tokens. */
@androidx.compose.runtime.Immutable
@Serializable
data class UsageBucket(
    val tokens: TokenTally = TokenTally(),
    val reported: Long = 0,
    val unreported: Long = 0,
) {
    val requests: Long get() = reported + unreported
    operator fun plus(other: UsageBucket) = UsageBucket(tokens + other.tokens,
        reported + other.reported, unreported + other.unreported)
}

/**
 * One chat's own contribution to the roll-up: the days and models it spent on, plus
 * the watermark that makes the next scan incremental.
 *
 * Live transcripts can be rescanned after rewrites; deleted transcripts contribute
 * their independently persisted final summaries instead.
 */
@Serializable
data class ChatUsage(
    val days: Map<String, TokenTally> = emptyMap(),
    val models: Map<String, TokenTally> = emptyMap(),
    /**
     * How many of the chat's messages are already folded in. A count, not a timestamp:
     * a transcript only ever grows at the end, so a device clock that jumps backwards
     * cannot park new messages behind the watermark where they are never counted.
     */
    val scanned: Int = 0,
    /** Timestamp of the last message folded in — readable by eye, and the old cache's shape. */
    val scannedUpTo: Long = 0,
    /**
     * The byte offset in the log **after** the last message folded in (#30).
     *
     * This is what lets the next scan read only the new bytes instead of the whole
     * transcript. 0 = "no byte watermark yet" ⇒ the next scan reads the whole thing
     * (and then records one).
     */
    val scannedBytes: Long = 0,
    /**
     * The log generation the byte watermark belongs to.
     *
     * The log is append-only **within** a generation. A rewrite (edit-and-resend, or a
     * message that got its usage attached later) starts a new generation, and then the
     * old byte offset points into a different file ⇒ the next scan must start over.
     * -1 = "the watermark is not from a log at all" (the old single-file format).
     */
    val scannedGen: Int = -1,
    val dailyModels: Map<String, Map<String, UsageBucket>> = emptyMap(),
    val sourceStamp: String = "",
    /** Zero for a live source; historical summaries remain counted after deletion. */
    val deletedAt: Long = 0,
)

/**
 * The persisted cache: per-chat detail only. The day and model charts are folds over
 * it, including the final summaries of conversations that were deleted.
 */
@androidx.compose.runtime.Immutable
@Serializable
data class UsageSnapshot(
    // **缓存格式版本**（issue #41）：读缓存时版本不匹配就整份丢弃重建。一次性成本
    // （重扫一遍 chats/），换来之后一直走增量水位。没有这个字段时，格式一变就是
    // "旧字段静默当默认值用" —— 比重建更糟：数字悄悄错，且不会被发现。
    // 默认 **0**（哨兵），不是 SCHEMA_VERSION：旧缓存里没有这个字段，序列化会填默认值，
    // 若默认等于当前版本就永远判成"版本匹配" —— 校验形同虚设。新快照在
    // accumulateSlices 重建时显式写入当前版本。
    val schemaVersion: Int = 0,
    val chats: Map<String, ChatUsage> = emptyMap(),
    val zoneId: String = "",
    @kotlinx.serialization.Transient val issues: List<String> = emptyList(),
) {
    companion object {
        const val SCHEMA_VERSION = 3
    }
    @kotlinx.serialization.Transient
    private val aggregate: Lazy<UsageAggregate> = lazy {
        foldUsageSnapshot(chats.values)
    }

    val days: Map<String, TokenTally> get() = aggregate.value.days
    val models: Map<String, TokenTally> get() = aggregate.value.models
    val totals: TokenTally get() = aggregate.value.totals

    val coverage: UsageBucket get() = aggregate.value.coverage
    val deletedCoverage: UsageBucket get() = aggregate.value.deletedCoverage
}

internal data class UsageAggregate(
    val days: Map<String, TokenTally>,
    val models: Map<String, TokenTally>,
    val totals: TokenTally,
    val coverage: UsageBucket,
    val deletedCoverage: UsageBucket,
)

/**
 * Read-only roll-up of every chat's token usage, by day and by model. It never
 * writes to `chats/`. Live usage is cached in `usage.json`; final deleted-source
 * summaries are durable in `deleted-usage/` and remain available after cache rebuilds.
 */
class UsageStore internal constructor(
    private val context: Context,
    /** Reads the transcripts in whichever format they are in; never writes to them. */
    private val store: ChatStore,
) {
    constructor(context: Context) : this(context, ChatStore(File(context.filesDir, "chats")))

    private val refreshLock = Mutex()
    private val chatsDir: File = File(context.filesDir, "chats")
    private val storeDir: File = File(chatsDir, STORE_DIR)
    private val cacheFile: File = File(context.filesDir, CACHE_FILE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    private val deleted = DeletedUsageStore(File(context.filesDir, "deleted-usage"))
    private val emptySnapshot = UsageSnapshot()

    @Volatile
    private var snapshot: UsageSnapshot = emptySnapshot

    /**
     * Re-reads the chats, folds in only what is new since the last scan, and
     * rewrites the cache. Safe to call on a timer or on screen open.
     */
    suspend fun refresh(): UsageSnapshot = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val zone = ZoneId.systemDefault()
            val loaded = readCache()
            val cache = if (loaded.zoneId.isNotBlank() && loaded.zoneId != zone.id) UsageSnapshot() else loaded
            val issues = mutableListOf<String>()
            val historical = deleted.read(issues)
            // **目录只扫一次**：原来 loadSlices 与这里各 listFiles 一遍同一个目录。
            // 盘上仍有的会话（meta 在即算）：retainAll 的「确认删除」依据（issue #41 真问题 3）
            val metaFiles = storeDir.listFiles { f -> f.name.endsWith(META_SUFFIX) }
                ?: if (!storeDir.exists()) emptyArray() else throw IOException("无法读取会话目录，请重试。")
            val onDisk = metaFiles.mapTo(mutableSetOf()) { it.name.removeSuffix(META_SUFFIX) }
            val slices = loadSlices(cache, metaFiles, issues).toMutableList()
            val stamps = sourceStamps(cache)
            val children = SubagentRecords.usageSources(context.filesDir, onDisk, stamps)
            issues += children.issues
            children.sources.forEach { child ->
                onDisk += child.key
                child.messages?.let { messages ->
                    slices += UsageSlice(child.key, messages, 0, null, -2, child.stamp)
                }
            }
            // Preserve any still-available old cache entries whose sources are already gone.
            // This also survives timezone changes without erasing historical totals.
            for ((id, usage) in loaded.chats) {
                if (id !in onDisk && id !in historical) {
                    historical[id] = deleted.save(id, usage, loaded.zoneId.ifBlank { zone.id })
                }
            }
            // 显式打上当前版本：cache 若刚被版本校验丢弃，这里就是"重建一次"的落点。
            val live = accumulateSlices(cache, slices, zone, onDiskIds = onDisk)
            val combined = LinkedHashMap<String, ChatUsage>(live.chats.size + historical.size)
            for ((id, usage) in live.chats) {
                combined[id] = if (usage.deletedAt > 0L) usage.copy(deletedAt = 0) else usage
            }
            for ((id, usage) in historical) {
                if (id !in onDisk) combined[id] = usage
            }
            val next = live.copy(chats = combined,
                schemaVersion = UsageSnapshot.SCHEMA_VERSION, zoneId = zone.id, issues = issues)
            // **没有变化就不重写缓存**（优化清单 data-P2）：`writeCache` 会把整份快照
            // prettyPrint 成 JSON 再落盘；定时刷新时绝大多数次扫描都没有新消息。
            // 比较的是值相等（data class），结果与"总是写"完全一致 —— 只是少一次写盘。
            val refreshed = if (next == cache) cache else {
                writeCache(next)
                next
            }
            snapshot = refreshed
            refreshed
        }
    }

    /** Called under the repository's delete lock, before any transcript or child record is removed. */
    suspend fun preserveBeforeDeletion(id: String) = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val metaFile = File(storeDir, "$id$META_SUFFIX")
            if (!metaFile.exists()) return@withLock
            val zone = ZoneId.systemDefault()
            val loaded = readCache()
            val cache = if (loaded.zoneId.isNotBlank() && loaded.zoneId != zone.id) UsageSnapshot() else loaded
            val issues = mutableListOf<String>()
            val slices = loadSlices(cache, arrayOf(metaFile), issues).toMutableList()
            val childSources = SubagentRecords.usageSources(context.filesDir, setOf(id), sourceStamps(cache))
            issues += childSources.issues
            val ids = mutableSetOf(id)
            childSources.sources.forEach { child ->
                ids += child.key
                child.messages?.let { slices += UsageSlice(child.key, it, 0, null, -2, child.stamp) }
            }
            if (issues.isNotEmpty()) throw IOException("删除前的用量记录未能完整保存，请重试。")
            val finalUsage = accumulateSlices(cache, slices, zone, onDiskIds = ids)
            for ((key, usage) in finalUsage.chats) deleted.save(key, usage.copy(deletedAt = 0), zone.id)
        }
    }

    /** The most recent [limit] days with any usage, oldest first — chart order. */
    fun byDay(limit: Int = 30): List<DayUsage> = byDayOf(snapshot, limit)

    fun totals(): TokenTally = snapshot.totals

    /** Per-model subtotals, heaviest first. */
    fun byModel(): List<ModelUsage> = byModelOf(snapshot)

    /** 每个会话**尚未计数**的那部分（#30）：只从上次数到的字节偏移续读、只解析新增。 */
    private suspend fun loadSlices(snapshot: UsageSnapshot, metaFiles: Array<File>, issues: MutableList<String>): List<UsageSlice> {
        val out = ArrayList<UsageSlice>()
        val context = currentCoroutineContext()
        // 旧格式 `<id>.json` 已随 #40 删除（loadConversations 全量解析路径是死代码，一并删了），
        // 这里只扫 store 的 meta；增量续扫见下面的 slicedFrom。
        metaFiles.forEach { file ->
                context.ensureActive()
                val id = file.name.removeSuffix(META_SUFFIX)
                runCatching {
                    val meta = store.readMetaFromFile(id, file) ?: throw IOException("无法读取会话信息")
                    val previous = snapshot.chats[id]
                    // **Incremental**: same generation and a byte watermark ⇒ only the
                    // bytes after the last counted message. A different generation means
                    // the log was rewritten, so the old offset points nowhere ⇒ start over.
                    val resumable = previous != null &&
                        previous.scannedGen == meta.gen &&
                        previous.scannedBytes > 0 && previous.scannedBytes <= meta.logBytes && previous.scanned <= meta.messageCount
                    val offset = if (resumable) previous.scannedBytes else 0L
                    val base = if (resumable) previous.scanned else 0
                    if (resumable && offset == meta.logBytes && base == meta.messageCount) {
                        if (store.logFileOf(meta) == null) {
                            throw ConversationLogDamagedException("chat ${meta.id}: no log")
                        }
                        return@runCatching
                    }
                    store.openRead(meta).use { read ->
                        val projection = read.usageProjection(offset)
                        if (projection != null) {
                            out += UsageSlice(id, emptyList(), base, null, meta.gen, projection = projection)
                        } else {
                            // Unknown schema/Unicode candidates keep the old complete decoder.
                            // Reuse the pinned descriptor so a rewrite cannot change the source.
                            val sliced = read.slicedFrom(offset)
                            val messages = ArrayList<StoredMessage>(sliced.size)
                            val offsets = ArrayList<Long>(sliced.size)
                            for (entry in sliced) {
                                messages += entry.message
                                offsets += entry.endOffset
                            }
                            out += UsageSlice(id, messages, base, offsets, meta.gen)
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    issues += "有会话未能刷新，已保留此前统计。"
                }
            }
        return out
    }

    private fun sourceStamps(cache: UsageSnapshot): Map<String, String> {
        if (cache.chats.isEmpty()) return emptyMap()
        val stamps = HashMap<String, String>(cache.chats.size + (cache.chats.size + 2) / 3)
        for ((id, usage) in cache.chats) stamps[id] = usage.sourceStamp
        return stamps
    }

    private fun readCache(): UsageSnapshot {
        val current = snapshot
        if (current !== emptySnapshot) return current
        when (val native = NativeUsageCache.readSnapshot(cacheFile, UsageSnapshot.SCHEMA_VERSION)) {
            is NativeUsageCache.SnapshotResult.Loaded -> return native.snapshot
            NativeUsageCache.SnapshotResult.Empty -> return emptySnapshot
            NativeUsageCache.SnapshotResult.Fallback -> Unit
        }
        if (!cacheFile.isFile) return emptySnapshot
        return runCatching { json.decodeCoreObject(UsageSnapshot.serializer(), cacheFile.readText()) }
            // 版本不匹配 ⇒ 当作没有缓存（下一次 refresh 按全量重建）。见 SCHEMA_VERSION。
            .map { if (it.schemaVersion == UsageSnapshot.SCHEMA_VERSION) it else emptySnapshot }
            .getOrDefault(emptySnapshot)
    }

    private fun writeCache(next: UsageSnapshot) {
        val nativeBytes = NativeUsageCache.encodeSnapshot(next)
        if (nativeBytes != null) {
            com.suixing.agent.core.AtomicFiles.writeBytes(cacheFile, nativeBytes)
            return
        }
        val text = json.encodeToString(UsageSnapshot.serializer(), next)
        // Same atomic write as every other store: a kill mid-write must not leave a cache that no
        // longer parses. (It would only cost a full rescan of the transcripts, but there is no
        // reason to allow the window at all.)
        com.suixing.agent.core.AtomicFiles.writeText(cacheFile, text)
    }

    private companion object {
        const val CACHE_FILE = "usage.json"
    }
}

/**
 * The bucket for messages written before per-message model tagging existed: their
 * [StoredMessage.model] is empty, and dropping them would make the totals disagree
 * with the day chart, so they are counted under one honest label instead.
 */
internal const val UNKNOWN_MODEL_LABEL = "历史/未知"

/**
 * Folds [conversations] into [snapshot], counting each chat only from its stored
 * watermark forward. Pure and zone-injectable so the properties that matter — "a
 * re-scan does not double-count" and "messages split across the right days" — can be
 * tested without a device, a clock, or the real chats folder. This fold handles live
 * sources; UsageStore merges independently persisted deleted summaries afterward.
 */
/**
 * The part of one conversation that has not been folded into the usage snapshot yet.
 *
 * [messages] starts at index [baseIndex] of the whole transcript, so the count watermark
 * stays an absolute index no matter how much of the transcript was skipped.
 *
 * [endOffsets] is the byte offset **after** each message (null = the source has no log to
 * seek in, e.g. the old single-file format). It is what makes the next scan incremental.
 */
internal data class UsageSlice(
    val id: String,
    val messages: List<StoredMessage>,
    val baseIndex: Int,
    val endOffsets: List<Long>?,
    val gen: Int,
    val sourceStamp: String = "",
    val projection: UsageProjection? = null,
) {
    val messageCount: Int get() = projection?.messageCount ?: messages.size
    val endOffset: Long? get() = projection?.endOffset ?: endOffsets?.lastOrNull()

    /** Child/live records still use their in-memory messages without a native round trip. */
    fun assistantUsage(startIndex: Int): Sequence<UsageProjectedMessage> =
        projection?.assistants?.asSequence()?.filter { it.index >= startIndex }
            ?: messages.asSequence().withIndex().drop(startIndex)
                .filter { it.value.role == Roles.ASSISTANT }
                .map { (index, message) -> UsageProjectedMessage(index, message.timestamp, message.model,
                    message.promptTokens, message.completionTokens, message.reasoningTokens, message.cachedTokens) }
}

internal fun accumulate(
    snapshot: UsageSnapshot,
    conversations: List<Conversation>,
    zone: ZoneId = ZoneId.systemDefault(),
): UsageSnapshot = accumulateSlices(
    snapshot,
    conversations.map {
        UsageSlice(it.id, it.messages, baseIndex = 0, endOffsets = null, gen = -1)
    },
    zone,
)

/**
 * Folds the not-yet-counted part of every conversation into the snapshot.
 *
 * Same rules as the old [accumulate], with one addition: when the slice knows where each
 * message ends in the log, the byte watermark is advanced with it, so the next scan can
 * read only the new bytes (#30) instead of parsing the whole transcript again.
 */
internal fun accumulateSlices(
    snapshot: UsageSnapshot,
    slices: List<UsageSlice>,
    zone: ZoneId = ZoneId.systemDefault(),
    /** 盘上仍存在（meta 在）的会话 id；默认空集 = 旧行为，生产调用方必传。 */
    onDiskIds: Set<String> = emptySet(),
): UsageSnapshot {
    val chats = snapshot.chats.toMutableMap()

    // A chat the user deleted takes its tokens with it: the totals have to describe the
    // chats still on disk, or the header keeps counting conversations that are gone.
    // **「在盘上」以 meta 文件为准，不以本次扫描为准**（issue #41 真问题 3）：
    // 只按 slices 清会把「meta 在、这次扫描失败/被跳过」的会话用量也抹掉。
    val retainedIds = HashSet<String>(slices.size + onDiskIds.size)
    for (slice in slices) retainedIds.add(slice.id)
    retainedIds.addAll(onDiskIds)
    chats.keys.retainAll(retainedIds)

    for (slice in slices) {
        val cached = chats[slice.id] ?: ChatUsage()
        // Rewrites replace a conversation's contribution. Keeping its old count watermark
        // silently retained edited/deleted tokens and skipped newly priced messages.
        val rebuild = slice.baseIndex == 0 && (slice.gen != cached.scannedGen ||
            slice.gen < 0 || cached.scanned > slice.messageCount)
        val previous = if (rebuild) ChatUsage() else cached
        val start = previous.scanned.coerceIn(slice.baseIndex, slice.baseIndex + slice.messageCount)
        // The native fold is complete before Kotlin advances any source/cache watermark.
        val native = NativeUsageAggregation.merge(previous,
            slice.assistantUsage(start - slice.baseIndex), zone)
        if (native != null) {
            chats[slice.id] = ChatUsage(
                days = native.days, models = native.models, dailyModels = native.dailyModels,
                scanned = slice.baseIndex + slice.messageCount, scannedUpTo = native.newest,
                scannedBytes = slice.endOffset ?: previous.scannedBytes,
                scannedGen = slice.gen, sourceStamp = slice.sourceStamp,
            )
            continue
        }
        val days = previous.days.toMutableMap()
        val models = previous.models.toMutableMap()
        val dailyModels = previous.dailyModels.toMutableMap()
        var mutableDates: HashMap<String, LinkedHashMap<String, UsageBucket>>? = null
        var newest = previous.scannedUpTo
        for (message in slice.assistantUsage(start - slice.baseIndex)) {
            val date = dayKey(message.timestamp, zone)
            val model = message.model.ifBlank { UNKNOWN_MODEL_LABEL }
            val known = message.usageKnown
            val bucket = UsageBucket(if (known) message.tokens() else TokenTally(),
                reported = if (known) 1 else 0, unreported = if (known) 0 else 1)
            val mutable = mutableDates ?: HashMap<String, LinkedHashMap<String, UsageBucket>>().also { mutableDates = it }
            val byModel = mutable[date] ?: (dailyModels[date]?.let { LinkedHashMap(it) } ?: LinkedHashMap()).also {
                mutable[date] = it
                dailyModels[date] = it
            }
            byModel[model] = (byModel[model] ?: UsageBucket()) + bucket
            if (known) {
                days[date] = (days[date] ?: TokenTally()) + bucket.tokens
                models[model] = (models[model] ?: TokenTally()) + bucket.tokens
            }
            newest = maxOf(newest, message.timestamp)
        }
        // Every committed assistant response is observed once, including unreported usage.
        // Attaching usage later rewrites ChatStore's generation, which triggers a full rebuild.
        chats[slice.id] = ChatUsage(
            days = days, models = models, dailyModels = dailyModels,
            scanned = slice.baseIndex + slice.messageCount, scannedUpTo = newest,
            scannedBytes = slice.endOffset ?: previous.scannedBytes,
            scannedGen = slice.gen, sourceStamp = slice.sourceStamp,
        )
    }
    return UsageSnapshot(chats = chats)
}

private class DayKeyCache {
    var zone0: ZoneId? = null
    var start0: Long = 0L
    var next0: Long = 0L
    var key0: String = ""
    var zone1: ZoneId? = null
    var start1: Long = 0L
    var next1: Long = 0L
    var key1: String = ""
}

private val dayKeyCache = object : ThreadLocal<DayKeyCache>() {
    override fun initialValue(): DayKeyCache = DayKeyCache()
}

/** `yyyy-MM-dd` in [zone] — the local calendar day the tokens were spent on. */
internal fun dayKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val cache = dayKeyCache.get() ?: DayKeyCache().also(dayKeyCache::set)
    if (zone == cache.zone0 && epochMs >= cache.start0 && epochMs < cache.next0) {
        return cache.key0
    }
    if (zone == cache.zone1 && epochMs >= cache.start1 && epochMs < cache.next1) {
        return cache.key1
    }
    val date = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
    val startMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val nextStartMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val key = date.toString()
    if (nextStartMs > startMs) {
        cache.zone1 = cache.zone0
        cache.start1 = cache.start0
        cache.next1 = cache.next0
        cache.key1 = cache.key0
        cache.zone0 = zone
        cache.start0 = startMs
        cache.next0 = nextStartMs
        cache.key0 = key
    }
    return key
}

internal fun byDayOf(snapshot: UsageSnapshot, limit: Int): List<DayUsage> {
    if (limit <= 0 || snapshot.days.isEmpty()) return emptyList()
    return snapshot.days.entries
        .sortedByDescending { it.key }
        .take(limit)
        .sortedBy { it.key }
        .map { (date, tally) -> DayUsage(date, tally) }
}

internal fun byModelOf(snapshot: UsageSnapshot): List<ModelUsage> =
    snapshot.models.entries
        .sortedByDescending { it.value.total }
        .map { (model, tally) -> ModelUsage(model, tally) }

@androidx.compose.runtime.Immutable
data class UsageWindow(val days: List<DayUsage>, val models: List<ModelUsage>, val usage: UsageBucket)

/** Calendar days, including gaps; all charts and totals use exactly the same inclusive range. */
fun usageWindow(snapshot: UsageSnapshot, count: Int, end: LocalDate = LocalDate.now()): UsageWindow {
    require(count in 1..366)
    val dates = (count - 1 downTo 0).map { end.minusDays(it.toLong()).toString() }
    return foldUsageWindow(snapshot.chats.values.asSequence().map { it.dailyModels }.asIterable(), dates)
}

/** Share the date/model fold across the usage screen's overlapping ranges. */
internal fun usageWindows(snapshot: UsageSnapshot, counts: List<Int>, end: LocalDate): Map<Int, UsageWindow> {
    require(counts.all { it in 1..366 })
    val longest = counts.maxOrNull() ?: return emptyMap()
    val dates = (longest - 1 downTo 0).map { end.minusDays(it.toLong()).toString() }
    val positions = dates.withIndex().associate { (index, date) -> date to index }
    val byDate = arrayOfNulls<MutableMap<String, UsageWindowCounter>>(longest)
    for (chat in snapshot.chats.values) {
        for ((date, dailyModels) in chat.dailyModels) {
            val position = positions[date] ?: continue
            if (dailyModels.isEmpty()) continue
            val totals = byDate[position] ?: HashMap<String, UsageWindowCounter>().also { byDate[position] = it }
            for ((model, bucket) in dailyModels) {
                totals.getOrPut(model, ::UsageWindowCounter).add(bucket)
            }
        }
    }
    val requested = counts.toHashSet()
    val windows = HashMap<Int, UsageWindow>(requested.size)
    val newestFirst = ArrayList<DayUsage>(longest)
    val models = HashMap<String, UsageWindowCounter>()
    val total = UsageWindowCounter()
    for (position in dates.indices.reversed()) {
        val daily = UsageWindowCounter()
        byDate[position]?.forEach { (model, value) ->
            daily.add(value)
            models.getOrPut(model, ::UsageWindowCounter).add(value)
        }
        total.add(daily)
        newestFirst.add(DayUsage(dates[position], daily.tokens(), daily.reported, daily.unreported))
        val count = newestFirst.size
        if (count in requested) {
            val ranked = models.entries.sortedWith(
                compareByDescending<Map.Entry<String, UsageWindowCounter>> { it.value.total }.thenBy { it.key },
            ).map { (model, value) -> ModelUsage(model, value.tokens(), value.reported, value.unreported) }
            windows[count] = UsageWindow(List(count) { newestFirst[count - 1 - it] }, ranked, total.snapshot())
        }
    }
    return counts.associateWith(windows::getValue)
}

private class UsageWindowCounter {
    private var prompt = 0L
    private var completion = 0L
    private var reasoning = 0L
    private var cached = 0L
    var reported = 0L
        private set
    var unreported = 0L
        private set

    val total: Long get() = prompt + completion

    fun add(value: UsageBucket) {
        prompt += value.tokens.prompt
        completion += value.tokens.completion
        reasoning += value.tokens.reasoning
        cached += value.tokens.cached
        reported += value.reported
        unreported += value.unreported
    }

    fun add(value: UsageWindowCounter) {
        prompt += value.prompt
        completion += value.completion
        reasoning += value.reasoning
        cached += value.cached
        reported += value.reported
        unreported += value.unreported
    }

    fun tokens() = TokenTally(prompt, completion, reasoning, cached)
    fun snapshot() = UsageBucket(tokens(), reported, unreported)
}

private class UsageTallyCounter {
    var prompt = 0L
    var completion = 0L
    var reasoning = 0L
    var cached = 0L

    fun add(value: TokenTally) {
        prompt += value.prompt
        completion += value.completion
        reasoning += value.reasoning
        cached += value.cached
    }

    fun snapshot() = TokenTally(prompt, completion, reasoning, cached)
}

internal fun foldUsageSnapshot(chats: Collection<ChatUsage>): UsageAggregate {
    val dayTotals = LinkedHashMap<String, UsageTallyCounter>()
    val modelTotals = LinkedHashMap<String, UsageTallyCounter>()
    var covPrompt = 0L
    var covCompletion = 0L
    var covReasoning = 0L
    var covCached = 0L
    var covReported = 0L
    var covUnreported = 0L
    var delPrompt = 0L
    var delCompletion = 0L
    var delReasoning = 0L
    var delCached = 0L
    var delReported = 0L
    var delUnreported = 0L
    for (usage in chats) {
        for ((key, tally) in usage.days) {
            dayTotals.getOrPut(key, ::UsageTallyCounter).add(tally)
        }
        for ((key, tally) in usage.models) {
            modelTotals.getOrPut(key, ::UsageTallyCounter).add(tally)
        }
        val deleted = usage.deletedAt > 0L
        for (byModel in usage.dailyModels.values) {
            for (bucket in byModel.values) {
                val t = bucket.tokens
                covPrompt += t.prompt
                covCompletion += t.completion
                covReasoning += t.reasoning
                covCached += t.cached
                covReported += bucket.reported
                covUnreported += bucket.unreported
                if (deleted) {
                    delPrompt += t.prompt
                    delCompletion += t.completion
                    delReasoning += t.reasoning
                    delCached += t.cached
                    delReported += bucket.reported
                    delUnreported += bucket.unreported
                }
            }
        }
    }
    var totalPrompt = 0L
    var totalCompletion = 0L
    var totalReasoning = 0L
    var totalCached = 0L
    val days = LinkedHashMap<String, TokenTally>(dayTotals.size)
    for ((key, counter) in dayTotals) {
        days[key] = counter.snapshot()
        totalPrompt += counter.prompt
        totalCompletion += counter.completion
        totalReasoning += counter.reasoning
        totalCached += counter.cached
    }
    val models = LinkedHashMap<String, TokenTally>(modelTotals.size)
    for ((key, counter) in modelTotals) {
        models[key] = counter.snapshot()
    }
    return UsageAggregate(
        days = days,
        models = models,
        totals = TokenTally(totalPrompt, totalCompletion, totalReasoning, totalCached),
        coverage = UsageBucket(
            TokenTally(covPrompt, covCompletion, covReasoning, covCached),
            covReported,
            covUnreported,
        ),
        deletedCoverage = UsageBucket(
            TokenTally(delPrompt, delCompletion, delReasoning, delCached),
            delReported,
            delUnreported,
        ),
    )
}

internal fun foldUsageWindow(
    sources: Iterable<Map<String, Map<String, UsageBucket>>>,
    dates: List<String>,
): UsageWindow {
    val dateSet = dates.toHashSet()
    val daily = LinkedHashMap<String, UsageWindowCounter>(dates.size)
    val models = LinkedHashMap<String, UsageWindowCounter>()
    for (dailyModels in sources) {
        for ((date, byModel) in dailyModels) {
            if (date !in dateSet) continue
            val dayCounter = daily.getOrPut(date, ::UsageWindowCounter)
            for ((model, bucket) in byModel) {
                dayCounter.add(bucket)
                models.getOrPut(model, ::UsageWindowCounter).add(bucket)
            }
        }
    }
    val total = UsageWindowCounter()
    val days = dates.map { date ->
        val bucket = daily[date]
        if (bucket != null) {
            total.add(bucket)
            DayUsage(date, bucket.tokens(), bucket.reported, bucket.unreported)
        } else {
            DayUsage(date)
        }
    }
    val ranked = models.entries.sortedWith(
        compareByDescending<Map.Entry<String, UsageWindowCounter>> { it.value.total }.thenBy { it.key },
    ).map { (model, value) -> ModelUsage(model, value.tokens(), value.reported, value.unreported) }
    return UsageWindow(days, ranked, total.snapshot())
}

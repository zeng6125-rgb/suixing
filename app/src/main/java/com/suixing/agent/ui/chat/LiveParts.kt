package com.suixing.agent.ui.chat

import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.data.StoredToolCall

/**
 * 流式气泡里画的东西，以及它们的**增量更新**规则（issue #38）。
 *
 * ## ⚠️ 易复发：可变缓冲 + 列表判等 = 屏幕冻结
 *
 * 2026-10-26 用户连续十余轮报「正文流式是整段整段地出」，根因就在这里：
 *
 * `GrowableText` 是**可变**的，`appendText` 追加后把**同一个对象**放回列表 ⇒ 新旧列表里逐元素
 * `===` ⇒ `List.equals` 为 true ⇒ `_state.update { copy(liveParts = …) }` 判等 ⇒
 * **StateFlow 不发射 ⇒ 不重组 ⇒ 屏幕冻结**，直到列表结构变化（段落结束）才一次性吐出。
 *
 * 思考流式当时看着正常，只是因为 `reasoning` 字段每次都变、整个 state 判不等才顺带发射；
 * 正文没有这个字段，所以整个 state 判等 ⇒ 冻结。**症状与"渲染慢/打字机没生效"极像，
 * 但原因在数据层。**
 *
 * 修复：`Text` / `Thinking` 带 `version`，追加时放回**新实例**（`version + 1`）⇒ 列表判等为
 * false ⇒ state 发射。缓冲仍然共享 ⇒ 仍是 O(1) 追加，没有回到 O(n²) 整串复制。
 * 回归由 `LivePartsFreezeTest` 守住。
 *
 * **教训**：改这块之前先读 `app/src/test/.../LivePartsFreezeTest.kt` —— 它把机制写得很死，
 * 而当时没人去读它。
 *
 * 为什么单独成文件：这些函数处在**每个 delta 都会走的路径**上（`applyPending` 随 [DELTA_PUBLISH_MS] 节流，
 * 一轮几千个 delta）。它们原来散在 `ChatViewModel`（3,600 行、依赖整个 `Core`、无法单测）里，
 * 于是"改坏一处不会有人发现"——而这里恰好已经出过两次 O(n²) 事故。
 * 现在它们是纯函数（只依赖 `List<LivePart>`），可以直接断言。
 */
sealed interface LivePart {
/**
     * [tokens] and [elapsedMs] belong to this block alone: they are frozen when the run
     * moves on to a tool or to prose, so two thinking blocks in one run never show the
     * same clock — sharing the run-level tally is what made every block read 23.3s.
     */
/**
     * 一段思考。**文本用可增长缓冲**（issue #38 的 O(n²) 修复）：
     * 原来每个 delta 都 `part.text + delta`（整串复制），一轮 5000 个 delta ⇒ 约 1.2×10⁷ 字符复制。
     * 现在只追加增量（O(delta)），渲染时 `text` 才 `toString()` 一次。
     */
class Thinking(
    val buffer: GrowableText = GrowableText(),
    val tokens: Int = 0,
    val elapsedMs: Long = 0,
    /**
     * **版本号**：每次追加 +1。
     *
     * 为什么必须有它（用户反复报「正文流式是整段整段地出」的真凶，见 [LivePartsFreezeTest]）：
     * 缓冲是**可变**的，追加只改它、不换实例 ⇒ 新旧列表里是**同一个对象** ⇒ `equals` 里
     * `this === other` 短路为 true ⇒ 列表判等 ⇒ `_state.update { copy(liveParts = …) }` 判等 ⇒
     * **StateFlow 不发射、不重组、屏幕冻结**，直到列表结构变化（段落结束）才一次性吐出。
     * 思考流式看起来正常，只是因为 `reasoning` 字段每次都变，整个 state 判不等才顺带发射。
     *
     * 有了版本号：追加时产生**新实例**且 version 不同 ⇒ 列表判等为 false ⇒ state 发射 ⇒
     * 重组 ⇒ 读到的就是最新文本。缓冲仍然共享（O(1) 追加），没有回到 O(n²) 整串复制。
     */
    val version: Int = 0,
) : LivePart {
    constructor(text: String, tokens: Int = 0, elapsedMs: Long = 0) :
        this(GrowableText(text), tokens, elapsedMs, 0)

    val text: String get() = buffer.toString()

    /** 追加后的新实例（缓冲共享，版本 +1）。 */
    internal fun appended(): Thinking = Thinking(buffer, tokens, elapsedMs, version + 1)

    override fun equals(other: Any?): Boolean =
        other is Thinking && other.version == version &&
            other.buffer.length() == buffer.length() &&
            other.tokens == tokens && other.elapsedMs == elapsedMs

    override fun hashCode(): Int = version * 31 + buffer.length() * 31 + tokens
}

data class Tools(val calls: List<LiveTool>) : LivePart

/**
 * 正文。同样用可增长缓冲（见 [Thinking] 的说明）。
 *
 * [bornAtMs] 是这个块**诞生的时刻**（[nowMs]）。打字机用它区分「刚出现的块」（从 0 开始打）与
 * 「早就存在、这次才重新组合出来的块」（直接给全文）—— issue #46。
 *
 * **它有意不参与相等性**：下面的 `equals` 按缓冲长度比，是为了让「内容没变长度时不重算映射」
 * 这条契约继续成立（见 [Thinking] 的注释）。把时间戳塞进 equals 会让每次重建都判定为"不等"，
 * 等于把那条契约废掉。
 */
class Text(
    val buffer: GrowableText = GrowableText(),
    val bornAtMs: Long = nowMs(),
    /** 见 [Thinking] 的 version：每次追加 +1，让列表判等为 false，从而让 state 真的发射。 */
    val version: Int = 0,
) : LivePart {
    constructor(text: String) : this(GrowableText(text), nowMs(), 0)

    val text: String get() = buffer.toString()

    /** 追加后的新实例（缓冲共享，版本 +1）。 */
    internal fun appended(): Text = Text(buffer, bornAtMs, version + 1)

    // bornAtMs **不参与**相等性（它的原契约：时间戳塞进 equals 会让每次重建都判"不等"）；
    // 版本号已经足够区分"内容变了"。
    override fun equals(other: Any?): Boolean =
        other is Text && other.version == version &&
            other.buffer.length() == buffer.length()

    override fun hashCode(): Int = version * 31 + buffer.length()
}

data class Steer(val message: StoredMessage) : LivePart

/**
     * 过程留痕（重试）：运行中就要看得见。
     *
     * 这一轮的落盘消息在流式期间被藏在转录之外（live 气泡画的就是它们），所以没有这个 part，
     * 「刚才重试过」要等整轮结束才出现 —— 用户要的恰恰是过程态里的留痕。
     */
data class Trace(val note: String) : LivePart

/**
     * 运行中发生的一次上下文压缩。
     *
     * 它必须成为过程区的一个块，而不是气泡下面一行提示：压缩是"这一轮里发生的事"，位置就在
     * 它发生的地方（思考 → 工具 → 压缩 → 继续）。运行结束后转录里另有一张按旧行定位的
     * CheckpointCard 负责回看。
     */
data class Compress(val checkpoint: ContextCheckpoint) : LivePart
}

class GrowableText(initial: String = "") {
    private val buf = StringBuilder(initial)
    private var snapshot: String? = initial
    private var imageScannedLength = 0
    private var firstImageMarker = -1

    @Synchronized
    fun append(delta: String) {
        if (delta.isEmpty()) return
        buf.append(delta)
        snapshot = null
    }

    @Synchronized
    fun length(): Int = buf.length

    /** Check successive immutable snapshots of this append-only buffer. */
    @Synchronized
    internal fun hasImageMarkerIn(snapshot: String): Boolean {
        if (firstImageMarker < 0 && snapshot.length > imageScannedLength) {
            // Include the last character of the previous snapshot for a split "!" and "[".
            firstImageMarker = snapshot.indexOf("![", (imageScannedLength - 1).coerceAtLeast(0))
            imageScannedLength = snapshot.length
        }
        return firstImageMarker >= 0 && firstImageMarker < snapshot.length - 1
    }

    @Synchronized
    override fun toString(): String = snapshot ?: buf.toString().also { snapshot = it }
}

/**
     * Appends a text delta to the prose piece of the **current segment**, or opens one.
     *
     * 判据是「当前段（[segmentStart] 之后）里有没有正文块」，不是「上一个 part 是不是正文」：
     * 交错流（思考→正文→思考→正文）里若按上一个 part 判，一个 2-token 的思考块就会把一句
     * 话劈成两块（真机截图实测）。同一段里正文只持一个块；跨过工具行/插话行/轮落盘才是新段
     * —— 工具前后的正文确实是两段话，合并会把「让我查一下」和查完的回答连成一行。
     */
internal fun List<LivePart>.appendText(delta: String, segmentStart: Int): List<LivePart> {
        val from = segmentStart.coerceIn(0, size)
        var idx = lastIndex
        while (idx >= from && this[idx] !is LivePart.Text) idx--
        if (idx < from) return this + LivePart.Text(delta)
        val part = this[idx] as LivePart.Text
        // **只追加增量**（不是整串复制）：缓冲原地增长，列表只复制"前段 + 这一项"。
        // 放回的是**新实例**（version +1）—— 否则列表判等为 true、state 不发射、屏幕冻结。
        part.buffer.append(delta)
        return toMutableList().also { it[idx] = part.appended() }
}

private fun List<LivePart>.replaceLast(replacement: LivePart): List<LivePart> =
    ArrayList(this).apply { set(lastIndex, replacement) }

/**
     * 重试留痕：连续重试只更新同一块（「自动重试 1 次」→「自动重试 2 次」），不叠成两行。
     */
internal fun List<LivePart>.traceRetry(note: String): List<LivePart> =
        if ((lastOrNull() as? LivePart.Trace)?.note?.startsWith(com.suixing.agent.agent.PromptTrace.PREFIX) == false) {
            replaceLast(LivePart.Trace(note))
        } else {
            this + LivePart.Trace(note)
        }

/** 同 [appendText]：同一段里思考只持一个块，交错流不再劈开。 */
internal fun List<LivePart>.appendThinking(delta: String, segmentStart: Int): List<LivePart> {
        val from = segmentStart.coerceIn(0, size)
        var idx = lastIndex
        while (idx >= from && this[idx] !is LivePart.Thinking) idx--
        if (idx < from) return this + LivePart.Thinking(delta)
        val part = this[idx] as LivePart.Thinking
        part.buffer.append(delta)
        return toMutableList().also { it[idx] = part.appended() }
}

/** 当前段里是否已有思考块（决定这一段的思考钟是续走还是重置）。 */
/**
 * 这一轮到目前为止的**思考全文**。
 *
 * 只在真正需要正文的地方调用（落盘快照、导出），不要放在每拍热路径上 —— 它会重建整串。
 * 状态比较走 `RunSession.reasoningRevision`，不读这个（issue #57 §3）。
 */
internal fun List<LivePart>.thinkingText(): String = buildString {
    for (part in this@thinkingText) {
        if (part is LivePart.Thinking) append(part.text)
    }
}

internal fun List<LivePart>.hasOpenThinking(segmentStart: Int): Boolean {
        val from = segmentStart.coerceIn(0, size)
        for (index in from until size) {
            if (this[index] is LivePart.Thinking) return true
        }
        return false
}

/**
     * Freezes the still-open thinking block the moment the run moves on: its own text
     * length stands in for its token count and its own clock stops here, so a later
     * block cannot inherit this one's elapsed time.
     */
internal fun List<LivePart>.sealThinking(startedAt: Long): List<LivePart> {
        val last = lastOrNull() as? LivePart.Thinking ?: return this
        val elapsed = if (startedAt > 0) System.currentTimeMillis() - startedAt else 0L
        // `Thinking` 现在不是 data class（它持有一个可变缓冲），所以这里**新建**一个，
        // 但**沿用同一个 buffer** —— 文本不能被复制/重建（那正是我们要避免的整串复制）。
        val tokens = last.buffer.length() / 4
        return replaceLast(LivePart.Thinking(last.buffer, tokens, elapsed))
}

/** A preparation stays in this round so a retry can discard it with the other deltas. */
internal fun List<LivePart>.prepareTool(streamIndex: Int, name: String, segmentStart: Int): List<LivePart> {
    val call = LiveTool(name, "", 0L, preparing = true, streamIndex = streamIndex)
    val last = lastOrNull()
    return if (lastIndex >= segmentStart && last is LivePart.Tools) {
        replaceLast(last.copy(calls = last.calls + call))
    } else this + LivePart.Tools(listOf(call))
}

/** Bind the completed response's wire IDs before validation or cancellation can return a result. */
internal fun List<LivePart>.bindPreparedTools(calls: List<StoredToolCall>, streamIndices: List<Int?>): List<LivePart> {
    if (streamIndices.isEmpty()) return this
    val bindings = buildMap {
        streamIndices.forEachIndexed { index, streamIndex ->
            if (streamIndex != null) put(streamIndex, calls[index])
        }
    }
    return map { part ->
        if (part !is LivePart.Tools || part.calls.none { it.preparing }) return@map part
        part.copy(calls = part.calls.map { call ->
            val binding = call.streamIndex?.let { bindings[it] }
            if (call.preparing && binding != null) call.copy(name = binding.name, callId = binding.id) else call
        })
    }
}

private fun LiveTool.matches(name: String, callId: String?, streamIndex: Int?): Boolean = when {
    streamIndex != null -> this.streamIndex == streamIndex
    callId != null && this.callId != null -> this.callId == callId
    else -> this.streamIndex == null && this.name == name
}

/** Turn a prepared slot into the same executing row; direct calls still append normally. */
internal fun List<LivePart>.startTool(name: String, args: String, callId: String? = null, streamIndex: Int? = null): List<LivePart> {
    val call = LiveTool(name, args, System.currentTimeMillis(), callId = callId, streamIndex = streamIndex)
    if (callId != null || streamIndex != null) {
        for (index in indices) {
            val part = this[index] as? LivePart.Tools ?: continue
            val at = part.calls.indexOfFirst { it.preparing && it.matches(name, callId, streamIndex) }
            if (at < 0) continue
            val calls = part.calls.toMutableList().apply { this[at] = call }
            return toMutableList().apply { this[index] = part.copy(calls = calls) }
        }
    }
    return when (val last = lastOrNull()) {
        is LivePart.Tools -> replaceLast(last.copy(calls = last.calls + call))
        else -> this + LivePart.Tools(listOf(call))
    }
}

/** Finish the matching pending call; events without identity retain their name matching. */
internal fun List<LivePart>.finishTool(name: String, ok: Boolean, callId: String? = null, streamIndex: Int? = null): List<LivePart> = map { part ->
        if (part !is LivePart.Tools) return@map part
        val index = part.calls.indexOfFirst { !it.done && it.matches(name, callId, streamIndex) }
        if (index < 0) return@map part
        val calls = part.calls.toMutableList()
        val call = calls[index]
        calls[index] = call.copy(
            done = true,
            ok = ok,
            elapsedMs = if (call.preparing) 0L else System.currentTimeMillis() - call.startedAt,
            preparing = false,
        )
        part.copy(calls = calls)
}

/** Attach the result to its call, including a call rejected before execution began. */
internal fun List<LivePart>.attachToolMessage(message: StoredMessage, streamIndex: Int? = null): List<LivePart> = map { part ->
        if (part !is LivePart.Tools) return@map part
        val name = message.toolName.orEmpty()
        val index = part.calls.indexOfFirst { it.message == null && it.matches(name, message.toolCallId, streamIndex) }
        if (index < 0) return@map part
        val calls = part.calls.toMutableList()
        val call = calls[index]
        calls[index] = call.copy(
            message = message,
            callId = message.toolCallId ?: call.callId,
            args = if (call.preparing) message.toolArgs.orEmpty() else call.args,
            done = call.done || call.preparing,
            ok = if (call.preparing) message.toolOk != false else call.ok,
            preparing = false,
        )
        part.copy(calls = calls)
}

/** 单调时钟（毫秒）。只用来比较「这块诞生到现在多久」，与墙上时间无关。 */
internal fun nowMs(): Long = System.nanoTime() / 1_000_000

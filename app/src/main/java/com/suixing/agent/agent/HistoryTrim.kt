package com.suixing.agent.agent

import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeCoreJni
import java.io.IOException

/** 裁完之后仍要有人问的那句话：裁到只剩一条工具结果时，请求会连一个问题都没有。 */
internal fun ensureQuestionKept(
    wire: List<StoredMessage>,
    history: List<StoredMessage>,
): List<StoredMessage> {
    // **`steer` 不算"问题在 wire 里"**（评审 18 的 A3）：插话在请求里是「（用户在任务进行中说：…）」
    // 包装，不是用户提问；若后缀恰好从一条 steer 开始，真问题已被裁掉，这里必须把它补回来。
    for (i in wire.indices) {
        val msg = wire[i]
        if (msg.role == Roles.USER && !msg.steer) return wire
    }
    for (i in history.lastIndex downTo 0) {
        val msg = history[i]
        if (msg.role == Roles.USER && !msg.steer) return wire + msg
    }
    return wire
}

/**
 * 按 token 预算从前面裁历史。出错不崩不报错，只会静默丢上下文或把请求撑爆。
 *
 * 三条不变量：`budget <= 0` 原样返回；最新一条无论多大都发；裁完的起点必须是 user
 * （以工具结果开头的转录会被端点拒绝）。
 *
 * 估算偏大 ~1 token/条（方向安全），但绝对量级不是真实 token —— 中文实测 ≈0.9 token/字。
 */
internal object HistoryTrim {

    fun apply(messages: List<StoredMessage>, budget: Int): List<StoredMessage> {
        if (budget <= 0 || messages.isEmpty()) return messages
        if (NativeCore.available) return nativeApply(messages, budget)
        var from = messages.size
        var used = 0
        var oldestUser = -1
        for (index in messages.lastIndex downTo 0) {
            val message = messages[index]
            // 缓存估算（issue #71 A3）：原来每次组请求都对整个历史逐字符重算。
            val cost = TokenEstimates.of(message)
            // 最新那条永远发：还没收任何一条时不受预算限制。
            if (from < messages.size && used + cost > budget) break
            from = index
            used += cost
            if (message.role == Roles.USER) oldestUser = index
        }
        // 没裁掉任何东西就返回**原实例**（调用方可能靠这个省一次复制）。
        if (from == 0) return messages
        if (oldestUser > from) from = oldestUser
        return messages.subList(from, messages.size)
    }

    private fun nativeApply(messages: List<StoredMessage>, budget: Int): List<StoredMessage> {
        var from = messages.size
        var used = 0
        var oldestUser = -1
        var batchLimit = 8
        var costs = IntArray(minOf(batchLimit, from))
        var users = ByteArray(costs.size)
        while (from > 0) {
            // Start with 8 messages so early budget cutoffs do no extra token estimation,
            // then double up to 64 to avoid dozens of JNI calls on long contexts.
            val count = minOf(batchLimit, from)
            if (costs.size < count) {
                val alloc = minOf(MAX_NATIVE_BATCH, from)
                costs = IntArray(alloc)
                users = ByteArray(alloc)
            }
            for (index in 0 until count) {
                val message = messages[from - 1 - index]
                costs[index] = TokenEstimates.of(message)
                users[index] = if (message.role == Roles.USER) 1 else 0
            }
            val state = NativeCoreJni.nativeTrimChunk(costs, users, count, budget, used, messages.size - from)
            if (state.size != 4 || state[1] !in 0..count || state[2] !in 0..1 ||
                (state[1] == 0 && state[2] != 1) || state[3] !in (-1 until state[1])) {
                throw IOException("原生历史裁剪响应无效")
            }
            used = state[0]
            if (state[3] >= 0) oldestUser = from - 1 - state[3]
            from -= state[1]
            if (state[2] == 1) break
            if (batchLimit < MAX_NATIVE_BATCH) batchLimit = minOf(batchLimit shl 1, MAX_NATIVE_BATCH)
        }
        if (from == 0) return messages
        if (oldestUser > from) from = oldestUser
        return messages.subList(from, messages.size)
    }

    private const val MAX_NATIVE_BATCH = 64
}

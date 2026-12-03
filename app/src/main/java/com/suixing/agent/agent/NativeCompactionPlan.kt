package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.ContextCheckpoint
import com.suixing.agent.data.Roles
import com.suixing.agent.data.StoredMessage
import java.io.ByteArrayOutputStream

internal object NativeCompactionPlanJni {
    external fun nativePlan(request: ByteArray): IntArray?
    external fun nativeCheckedSummary(text: String, finishReason: String?, sourceChars: Int): IntArray?
    external fun nativeRetryAllows(
        rows: Int,
        chars: Int,
        manual: Boolean,
        rejectedRows: Int,
        rejectedChars: Int,
    ): Boolean
}

internal data class NativeCheckpointMatch(val index: Int, val from: Int, val to: Int)

internal sealed interface NativeCompactionOutcome {
    data object Empty : NativeCompactionOutcome
    data class Ready(
        val checkpointIndex: Int,
        val coveredFrom: Int,
        val coveredTo: Int,
        val freshFrom: Int,
    ) : NativeCompactionOutcome
}

internal object NativeCompactionPlan {
    private const val MAGIC = 0x3143_5053
    private const val OP_PLAN = 1
    private const val OP_REUSABLE = 2
    private const val MAX_PROTOCOL_BYTES = 16 * 1024 * 1024
    private const val MAX_ROWS = 131_072
    private const val MAX_CHECKPOINTS = 65_536

    fun plan(
        history: List<StoredMessage>,
        keepRecent: Int,
        minMessages: Int,
        checkpoints: List<ContextCheckpoint>,
    ): NativeCompactionOutcome? {
        if (!NativeCore.available) return null
        if (history.size <= minMessages) return NativeCompactionOutcome.Empty
        val hasIds = checkpoints.isNotEmpty()
        val request = encode(
            op = OP_PLAN,
            keepRecent = keepRecent,
            minMessages = minMessages,
            history = history,
            checkpoints = checkpoints,
            hasIds = hasIds,
        ) ?: return null
        val words = invokePlan(request) ?: return null
        if (words.size != 5) return null
        if (words[0] == 0) return NativeCompactionOutcome.Empty
        val cpIndex = words[1]
        val from = words[2]
        val cut = words[3]
        val freshFrom = words[4]
        if (from !in 0 until cut || cut > history.size || freshFrom !in 0 until cut) return null
        if (cpIndex >= checkpoints.size || cpIndex < -1) return null
        return NativeCompactionOutcome.Ready(cpIndex, from, cut, freshFrom)
    }

    /** Returns `null` on fallback, index `-1` for none, or matched checkpoint indices. */
    fun reusableCheckpoint(
        history: List<StoredMessage>,
        checkpoints: List<ContextCheckpoint>,
    ): NativeCheckpointMatch? {
        if (!NativeCore.available) return null
        if (checkpoints.isEmpty()) return NativeCheckpointMatch(-1, 0, 0)
        val request = encode(
            op = OP_REUSABLE,
            keepRecent = 1,
            minMessages = 0,
            history = history,
            checkpoints = checkpoints,
            hasIds = true,
        ) ?: return null
        val words = invokePlan(request) ?: return null
        if (words.size != 5) return null
        if (words[0] == 0) return NativeCheckpointMatch(-1, 0, 0)
        val cpIndex = words[1]
        val from = words[2]
        val to = words[3]
        if (cpIndex !in checkpoints.indices || from < 0 || to < from || to >= history.size) return null
        return NativeCheckpointMatch(cpIndex, from, to)
    }

    fun checkedSummary(text: String, finishReason: String?, sourceChars: Int): SummaryAttempt? {
        if (!NativeCore.available) return null
        val words = try {
            NativeCompactionPlanJni.nativeCheckedSummary(text, finishReason, sourceChars)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (words.size != 4) return null
        val start = words[0]
        val end = words[1]
        if (start < 0 || end < start || end > text.length) return null
        val summary = if (start == 0 && end == text.length) text else text.substring(start, end)
        val commit = words[2] != 0
        val why = when (words[3]) {
            0 -> ""
            1 -> "模型没有返回摘要"
            2 -> "摘要被截断或未完整返回"
            3 -> "摘要过长"
            4 -> "摘要没有比原文更小"
            else -> return null
        }
        return SummaryAttempt(summary, commit, why)
    }

    fun retryAllows(
        rows: Int,
        chars: Int,
        manual: Boolean,
        rejectedRows: Int,
        rejectedChars: Int,
    ): Boolean? {
        if (!NativeCore.available) return null
        return try {
            NativeCompactionPlanJni.nativeRetryAllows(rows, chars, manual, rejectedRows, rejectedChars)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    private fun invokePlan(request: ByteArray): IntArray? = try {
        NativeCompactionPlanJni.nativePlan(request)
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    private fun encode(
        op: Int,
        keepRecent: Int,
        minMessages: Int,
        history: List<StoredMessage>,
        checkpoints: List<ContextCheckpoint>,
        hasIds: Boolean,
    ): ByteArray? {
        if (history.size > MAX_ROWS || checkpoints.size > MAX_CHECKPOINTS) return null
        val out = ByteArrayOutputStream(24 + history.size * if (hasIds) 24 else 1 + checkpoints.size * 48)
        fun writeInt(v: Int) {
            out.write(v and 0xff)
            out.write((v ushr 8) and 0xff)
            out.write((v ushr 16) and 0xff)
            out.write((v ushr 24) and 0xff)
        }
        fun writeStr(s: String): Boolean {
            if (out.size() + 4L + s.length.toLong() * 2L > MAX_PROTOCOL_BYTES) return false
            writeInt(s.length)
            for (i in 0 until s.length) {
                val code = s[i].code
                out.write(code and 0xff)
                out.write((code ushr 8) and 0xff)
            }
            return true
        }
        writeInt(MAGIC)
        writeInt(op)
        writeInt(keepRecent)
        writeInt(minMessages)
        out.write(if (hasIds) 1 else 0)
        writeInt(history.size)
        for (i in 0 until history.size) {
            val msg = history[i]
            out.write(if (msg.role == Roles.TOOL) 1 else 0)
            if (hasIds && !writeStr(msg.id)) return null
        }
        if (out.size() + 4L > MAX_PROTOCOL_BYTES) return null
        writeInt(checkpoints.size)
        for (i in 0 until checkpoints.size) {
            val cp = checkpoints[i]
            out.write(if (cp.summary.isNotBlank()) 1 else 0)
            if (!writeStr(cp.fromMessageId) || !writeStr(cp.toMessageId)) return null
        }
        return if (out.size() <= MAX_PROTOCOL_BYTES) out.toByteArray() else null
    }
}

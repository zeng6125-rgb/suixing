package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import okio.Buffer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeProfileOpsJni {
    external fun nativeExecute(request: ByteArray): ByteArray?
    external fun nativeBulletLoss(oldText: String, nextText: String): Long
}

internal data class ProfileBulletLoss(val total: Int, val lost: Int)

/**
 * Bounded UTF-16LE native executor for profile delta parsing and section application.
 * Returns null when unavailable or over protocol limits so Kotlin executes identically.
 */
internal object NativeProfileOps {
    private const val MAGIC = 0x314F_5053
    private const val OP_PARSE = 1
    private const val OP_APPLY = 2
    private const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    private const val MAX_OPS = 16_384

    private const val KIND_ADD = 1
    private const val KIND_REMOVE = 2
    private const val KIND_REPLACE = 3

    fun parse(raw: String): List<ProfileOp>? {
        if (!NativeCore.available) return null
        val bytes = try {
            val buf = Buffer()
            buf.writeIntLe(MAGIC).writeIntLe(OP_PARSE)
            writeString(buf, raw)
            if (buf.size > MAX_REQUEST_BYTES) return null
            buf.readByteArray()
        } catch (_: IllegalStateException) {
            return null
        }
        val response = invoke(bytes) ?: return null
        val reader = ResponseReader(response, OP_PARSE)
        val count = reader.count()
        val ops = ArrayList<ProfileOp>(count)
        repeat(count) {
            ops += when (reader.byte()) {
                KIND_ADD -> {
                    val text = reader.string()
                    val section = when (reader.byte()) {
                        0 -> null
                        1 -> reader.string()
                        else -> throw IOException("原生画像解析结果无效")
                    }
                    ProfileOp.Add(text, section)
                }
                KIND_REMOVE -> ProfileOp.Remove(reader.string())
                KIND_REPLACE -> ProfileOp.Replace(reader.string(), reader.string())
                else -> throw IOException("原生画像解析结果无效")
            }
        }
        reader.done()
        return ops
    }

    fun apply(old: String, ops: List<ProfileOp>, maxLength: Int): ProfileApply? {
        if (!NativeCore.available || ops.size > MAX_OPS) return null
        val bytes = try {
            val buf = Buffer()
            buf.writeIntLe(MAGIC).writeIntLe(OP_APPLY).writeIntLe(maxLength)
            writeString(buf, old)
            buf.writeIntLe(ops.size)
            for (op in ops) {
                when (op) {
                    is ProfileOp.Add -> {
                        buf.writeByte(KIND_ADD)
                        writeString(buf, op.text)
                        val section = op.section
                        if (section == null) {
                            buf.writeByte(0)
                        } else {
                            buf.writeByte(1)
                            writeString(buf, section)
                        }
                    }
                    is ProfileOp.Remove -> {
                        buf.writeByte(KIND_REMOVE)
                        writeString(buf, op.text)
                    }
                    is ProfileOp.Replace -> {
                        buf.writeByte(KIND_REPLACE)
                        writeString(buf, op.from)
                        writeString(buf, op.to)
                    }
                }
                if (buf.size > MAX_REQUEST_BYTES) return null
            }
            buf.readByteArray()
        } catch (_: IllegalStateException) {
            return null
        }
        val response = invoke(bytes) ?: return null
        val reader = ResponseReader(response, OP_APPLY)
        val ok = when (reader.byte()) {
            0 -> false
            1 -> true
            else -> throw IOException("原生画像应用结果无效")
        }
        val payload = reader.string()
        reader.done()
        return if (ok) ProfileApply.Ok(payload) else ProfileApply.Rejected(payload)
    }

    fun bulletLoss(old: String, next: String): ProfileBulletLoss? {
        val packed = bulletLossPacked(old, next)
        if (packed < 0L) return null
        return ProfileBulletLoss(total = (packed ushr 32).toInt(), lost = packed.toInt())
    }

    fun bulletLossPacked(old: String, next: String): Long {
        if (!NativeCore.available) return -1L
        val packed = try {
            NativeProfileOpsJni.nativeBulletLoss(old, next)
        } catch (_: UnsatisfiedLinkError) {
            return -1L
        }
        if (packed < 0L) return -1L
        val total = (packed ushr 32).toInt()
        val lost = packed.toInt()
        return if (total >= 0 && lost in 0..total) packed else -1L
    }

    private fun writeString(out: Buffer, text: String) {
        if (out.size + 4L + text.length * 2L > MAX_REQUEST_BYTES) {
            throw IllegalStateException("limit")
        }
        out.writeIntLe(text.length)
        for (i in 0 until text.length) {
            out.writeShortLe(text[i].code)
        }
    }

    private fun invoke(request: ByteArray): ByteArray? = try {
        NativeProfileOpsJni.nativeExecute(request)
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    private class ResponseReader(bytes: ByteArray, expectedOp: Int) {
        private val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        init {
            valid(bytes.size in 8..MAX_RESPONSE_BYTES)
            valid(integer() == MAGIC && integer() == expectedOp)
        }

        private fun valid(ok: Boolean) {
            if (!ok) throw IOException("原生画像协议响应无效")
        }

        fun byte(): Int {
            valid(input.remaining() >= 1)
            return input.get().toInt().and(0xFF)
        }

        fun integer(): Int {
            valid(input.remaining() >= 4)
            return input.int
        }

        fun count(): Int {
            val n = integer()
            valid(n in 0..MAX_OPS)
            return n
        }

        fun string(): String {
            val units = integer()
            valid(units >= 0 && units.toLong() * 2L <= input.remaining().toLong())
            val chars = CharArray(units)
            for (i in 0 until units) {
                chars[i] = input.short.toInt().and(0xFFFF).toChar()
            }
            return String(chars)
        }

        fun done() {
            valid(!input.hasRemaining())
        }
    }
}

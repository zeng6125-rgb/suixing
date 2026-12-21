package com.suixing.agent.terminal

import com.suixing.agent.ssh.SshShellConnection
import java.io.IOException

/** Pluggable byte-stream transport for remote interactive terminal sessions (e.g. experimental SSH). */
internal interface RemoteTerminalTransport {
    fun read(maxBytes: Int): ByteArray?
    fun write(bytes: ByteArray)
    fun resize(columns: Int, rows: Int)
    fun close()
    fun exitCode(): Int
}

internal class SshShellTransport(
    private val connection: SshShellConnection,
) : RemoteTerminalTransport {
    override fun read(maxBytes: Int): ByteArray? {
        val buf = ByteArray(maxBytes.coerceIn(256, 32 * 1024))
        val count = try {
            connection.input.read(buf)
        } catch (err: IOException) {
            if (!connection.isOpen) return ByteArray(0)
            throw err
        }
        return when {
            count < 0 -> ByteArray(0)
            count == 0 -> null
            count == buf.size -> buf
            else -> buf.copyOf(count)
        }
    }

    override fun write(bytes: ByteArray) {
        connection.output.write(bytes)
        connection.output.flush()
    }

    override fun resize(columns: Int, rows: Int) {
        connection.resize(columns, rows)
    }

    override fun close() {
        connection.close()
    }

    override fun exitCode(): Int = connection.exitStatus
}

/** Bounded UTF-8 output ring for remote sessions, mirroring TerminalNative's cursor contract. */
internal class BoundedRemoteOutput(
    private val maxBytes: Int = 256 * 1024,
) {
    private val lock = Any()
    private var buffer = ByteArray(0)
    private var startOffset: Long = 0L
    private var endOffset: Long = 0L
    @Volatile
    var truncated: Boolean = false
        private set

    fun append(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            val combinedLen = buffer.size + bytes.size
            if (combinedLen <= maxBytes) {
                val next = ByteArray(combinedLen)
                System.arraycopy(buffer, 0, next, 0, buffer.size)
                System.arraycopy(bytes, 0, next, buffer.size, bytes.size)
                buffer = next
            } else {
                truncated = true
                val drop = combinedLen - maxBytes
                startOffset += drop
                val next = ByteArray(maxBytes)
                if (bytes.size >= maxBytes) {
                    System.arraycopy(bytes, bytes.size - maxBytes, next, 0, maxBytes)
                } else {
                    val keepOld = maxBytes - bytes.size
                    System.arraycopy(buffer, buffer.size - keepOld, next, 0, keepOld)
                    System.arraycopy(bytes, 0, next, keepOld, bytes.size)
                }
                buffer = next
            }
            endOffset += bytes.size
        }
    }

    fun read(cursor: Long?, maxReadBytes: Int): TerminalRead = synchronized(lock) {
        val cap = maxReadBytes.coerceAtLeast(1)
        val requestedStart = cursor ?: (endOffset - cap).coerceAtLeast(startOffset)
        val clampedStart = requestedStart.coerceIn(startOffset, endOffset)
        val fromIdx = (clampedStart - startOffset).toInt()
        val avail = (buffer.size - fromIdx).coerceAtLeast(0)
        val take = minOf(avail, cap)
        val text = if (take > 0) String(buffer, fromIdx, take, Charsets.UTF_8) else ""
        val nextCursor = clampedStart + take
        val missed = (cursor != null && cursor < startOffset) || (cursor == null && truncated)
        TerminalRead(output = text, cursor = nextCursor, truncated = missed)
    }

    fun clear() = synchronized(lock) {
        buffer = ByteArray(0)
        startOffset = endOffset
        truncated = false
    }
}

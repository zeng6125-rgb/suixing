package com.suixing.agent.terminal

import com.suixing.agent.ssh.SshShellConnection
import com.suixing.agent.ssh.completeUtf8End
import java.io.IOException
import okio.Buffer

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
    // One reader. A full buffer goes directly to the display queue and must not be reused.
    private var scratch: ByteArray? = null

    override fun read(maxBytes: Int): ByteArray? {
        val size = maxBytes.coerceIn(256, 32 * 1024)
        val buf = scratch?.takeIf { it.size == size } ?: ByteArray(size)
        val count = try {
            connection.input.read(buf)
        } catch (err: IOException) {
            if (!connection.isOpen) return ByteArray(0)
            throw err
        }
        return when {
            count < 0 -> ByteArray(0)
            count == 0 -> null
            count == buf.size -> buf.also { scratch = null }
            else -> buf.copyOf(count).also { scratch = buf }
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

/** Segmented SSH history. Cursors count bytes even after eviction or clear. */
internal class BoundedRemoteOutput(
    private val maxBytes: Int = 256 * 1024,
) {
    private val buffer = Buffer()
    private var startOffset: Long = 0L
    private var finished = false
    @Volatile
    var truncated: Boolean = false
        private set

    @Synchronized fun append(bytes: ByteArray) {
        buffer.write(bytes)
        val drop = buffer.size - maxBytes
        if (drop > 0) {
            buffer.skip(drop)
            startOffset += drop
            truncated = true
        }
    }

    @Synchronized fun finish() { finished = true }

    @Synchronized fun read(cursor: Long?, maxReadBytes: Int): TerminalRead {
        val cap = maxReadBytes.coerceAtLeast(1)
        val available = if (finished) buffer.size else buffer.completeUtf8End()
        var start = (cursor?.minus(startOffset) ?: (available - cap)).coerceIn(0L, available)
        while (start < available && buffer[start].toInt() and 0xc0 == 0x80) start++
        val end = if (start + cap < available) buffer.completeUtf8End(start + cap) else available
        val missed = if (cursor == null) truncated || start > 0 else cursor < startOffset
        if (end == start) return TerminalRead("", startOffset + end, missed)
        val slice = Buffer()
        buffer.copyTo(slice, start, end - start)
        return TerminalRead(slice.readUtf8(), startOffset + end, missed)
    }

    @Synchronized fun clear() {
        startOffset += buffer.size
        buffer.clear()
        truncated = false
    }
}

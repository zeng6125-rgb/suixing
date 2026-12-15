package com.suixing.agent.capability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext

/**
 * Reusable warm persistent Bash worker for one privilege channel (`local`, `shizuku`, or `root`).
 *
 * Eliminates repeated `su` / Shizuku IPC + `libbash.so` dynamic-linker cold-start latency
 * (~60-200ms per call) by keeping one idle `bash --noprofile --norc` worker alive per channel and
 * executing each command inside an isolated subshell `( eval '...' ) </dev/null` framed by a fresh
 * 128-bit random sentinel on both stdout and stderr.
 *
 * Concurrency & safety guarantees:
 * - Uses non-blocking `tryLock()`: if the warm worker is busy running a command, a second parallel
 *   caller returns `null` immediately and falls back to one-shot execution with zero head-of-line
 *   blocking.
 * - Any timeout, coroutine cancellation, unexpected EOF, stale unsolicited bytes, or protocol error
 *   kills and reaps the worker immediately so a dirty session is never reused.
 */
internal class PersistentBashSlot(
    private val name: String,
    private val spawn: () -> Process?,
    private val submitDrain: (() -> Unit) -> Unit,
    private val maxOutputChars: Int = 32 * 1024,
    private val timeoutMs: Long = 45_000L,
    private val pollMs: Long = 20L,
    private val idleTtlMs: Long = 180_000L,
) {
    private val lock = ReentrantLock()
    private var worker: LiveWorker? = null
    private var lastUsedMs: Long = 0L

    private class LiveWorker(
        val process: Process,
        val stdin: OutputStream,
        val stdout: BufferedInputStream,
        val stderr: BufferedInputStream,
    )

    /**
     * Tries to execute [command] on the warm worker. Returns `null` when the slot is busy, the
     * command is too large for a non-blocking pipe write, or the worker cannot be spawned cleanly
     * (caller should fall back to one-shot execution).
     */
    suspend fun tryExecute(command: String, cwd: File? = null): ShellResult? {
        // Keep stdin payload comfortably inside the 64KB Linux pipe buffer so write() never blocks.
        if (command.length > MAX_INLINE_COMMAND_CHARS) return null
        return withContext(Dispatchers.IO) {
            if (!lock.tryLock()) return@withContext null
            try {
                executeLocked(command, cwd, coroutineContext)
            } finally {
                lock.unlock()
            }
        }
    }

    fun close() {
        lock.lock()
        try {
            killWorker()
        } finally {
            lock.unlock()
        }
    }

    private fun executeLocked(command: String, cwd: File?, context: CoroutineContext): ShellResult? {
        val live = ensureHealthyWorker(context) ?: return null
        val marker = "__SX_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
        val payload = buildCommandScript(command, cwd, marker)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > MAX_PIPE_WRITE_BYTES) return null

        val outReader = SentinelStreamReader(marker, expectExitCode = true, maxOutputChars = maxOutputChars)
        val errReader = SentinelStreamReader(marker, expectExitCode = false, maxOutputChars = maxOutputChars)
        val doneLatch = CountDownLatch(2)

        try {
            live.stdin.write(payloadBytes)
            live.stdin.flush()
        } catch (_: Throwable) {
            killWorker()
            return null
        }

        submitDrain {
            try {
                outReader.readUntilMarker(live.stdout)
            } finally {
                doneLatch.countDown()
            }
        }
        submitDrain {
            try {
                errReader.readUntilMarker(live.stderr)
            } finally {
                doneLatch.countDown()
            }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var finished = false
        while (true) {
            if (doneLatch.await(pollMs, TimeUnit.MILLISECONDS)) {
                finished = true
                break
            }
            if (!context.isActive) {
                killWorker()
                doneLatch.await(300L, TimeUnit.MILLISECONDS)
                context.ensureActive()
            }
            if (System.currentTimeMillis() >= deadline) {
                break
            }
            if (!live.process.isAlive) {
                // Process died mid-command (e.g. killed externally or seccomp SIGSYS).
                finished = doneLatch.await(500L, TimeUnit.MILLISECONDS)
                break
            }
        }

        if (!finished) {
            killWorker()
            doneLatch.await(400L, TimeUnit.MILLISECONDS)
            return ShellResult(
                ok = false,
                stdout = outReader.snapshot(),
                stderr = "命令超时（${timeoutMs / 1000}s）已终止",
                exitCode = -1,
            )
        }

        if (!outReader.matched || !errReader.matched) {
            val exit = if (!live.process.isAlive) {
                try { live.process.exitValue() } catch (_: Throwable) { -1 }
            } else {
                -1
            }
            killWorker()
            if (exit == SECCOMP_SIGSYS_EXIT) {
                // Let caller's one-shot seccomp handler produce the exact expected message/fallback.
                return null
            }
            val errText = errReader.snapshot()
            return ShellResult(
                ok = false,
                stdout = outReader.snapshot(),
                stderr = if (errText.isNotBlank()) errText else "shell 会话异常中断（$name）",
                exitCode = exit,
            )
        }

        lastUsedMs = System.currentTimeMillis()
        val exitCode = outReader.exitCode
        return ShellResult(
            ok = exitCode == 0,
            stdout = outReader.snapshot(),
            stderr = errReader.snapshot(),
            exitCode = exitCode,
        )
    }

    private fun ensureHealthyWorker(context: CoroutineContext): LiveWorker? {
        val existing = worker
        if (existing != null) {
            val now = System.currentTimeMillis()
            val expired = now - lastUsedMs > idleTtlMs
            val alive = existing.process.isAlive
            val dirty = try {
                existing.stdout.available() > 0 || existing.stderr.available() > 0
            } catch (_: Throwable) {
                true
            }
            if (alive && !expired && !dirty) {
                return existing
            }
            killWorker()
        }

        val process = try {
            spawn()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        } ?: return null

        val candidate = LiveWorker(
            process = process,
            stdin = process.outputStream,
            stdout = BufferedInputStream(process.inputStream, 8192),
            stderr = BufferedInputStream(process.errorStream, 8192),
        )
        if (!handshakeReady(candidate, context)) {
            killProcess(process)
            return null
        }
        worker = candidate
        lastUsedMs = System.currentTimeMillis()
        return candidate
    }

    private fun handshakeReady(candidate: LiveWorker, context: CoroutineContext): Boolean {
        val readyToken = "__SX_READY_${UUID.randomUUID().toString().replace("-", "")}__"
        val probe = "printf '%s\\n' '$readyToken'\n".toByteArray(Charsets.UTF_8)
        val ok = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        try {
            candidate.stdin.write(probe)
            candidate.stdin.flush()
        } catch (_: Throwable) {
            return false
        }
        submitDrain {
            try {
                ok.set(awaitReadyToken(candidate.stdout, readyToken))
            } finally {
                latch.countDown()
            }
        }
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        while (true) {
            if (latch.await(pollMs, TimeUnit.MILLISECONDS)) {
                return ok.get() && candidate.process.isAlive
            }
            if (!context.isActive) {
                killProcess(candidate.process)
                latch.await(200L, TimeUnit.MILLISECONDS)
                context.ensureActive()
            }
            if (System.currentTimeMillis() >= deadline || !candidate.process.isAlive) {
                killProcess(candidate.process)
                latch.await(200L, TimeUnit.MILLISECONDS)
                return false
            }
        }
    }

    private fun killWorker() {
        val live = worker ?: return
        worker = null
        killProcess(live.process)
    }

    companion object {
        private const val MAX_INLINE_COMMAND_CHARS = 32_000
        private const val MAX_PIPE_WRITE_BYTES = 56 * 1024
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L

        internal fun quotePosix(text: String): String = "'" + text.replace("'", "'\\''") + "'"

        internal fun buildCommandScript(command: String, cwd: File?, marker: String): String {
            val quotedCmd = quotePosix(command)
            val body = if (cwd != null && cwd.isDirectory) {
                "( cd ${quotePosix(cwd.absolutePath)} && eval $quotedCmd ) </dev/null"
            } else {
                "( eval $quotedCmd ) </dev/null"
            }
            return "$body\n__sx_rc=$?\nprintf '%s:%d\\n' '$marker' \"\$__sx_rc\"\nprintf '%s\\n' '$marker' >&2\n"
        }

        private fun awaitReadyToken(stream: InputStream, token: String): Boolean {
            val target = "$token\n".toByteArray(Charsets.UTF_8)
            var matched = 0
            var readCount = 0
            while (readCount < 65_536) {
                val b = try { stream.read() } catch (_: Throwable) { -1 }
                if (b < 0) return false
                readCount++
                val byte = b.toByte()
                if (byte == target[matched]) {
                    matched++
                    if (matched == target.size) return true
                } else {
                    matched = if (byte == target[0]) 1 else 0
                }
            }
            return false
        }

        private fun killProcess(process: Process) {
            try { process.destroy() } catch (_: Throwable) {}
            val reaped = try { process.waitFor(1, TimeUnit.SECONDS) } catch (_: Throwable) { false }
            if (!reaped) {
                try { process.destroyForcibly() } catch (_: Throwable) {}
            }
            try { process.inputStream.close() } catch (_: Throwable) {}
            try { process.errorStream.close() } catch (_: Throwable) {}
            try { process.outputStream.close() } catch (_: Throwable) {}
        }
    }
}

/**
 * Byte-exact sentinel frame reader that reads from a persistent pipe UNTIL the unique random
 * [marker] line is received, capturing at most [maxOutputChars] UTF-16 characters while counting
 * overflow characters identically to `Shell.OutputCapture`.
 */
internal class SentinelStreamReader(
    private val marker: String,
    private val expectExitCode: Boolean,
    private val maxOutputChars: Int = 32 * 1024,
) {
    private val markerBytes = marker.toByteArray(Charsets.UTF_8)
    private val lock = Any()
    private val captured = StringBuilder(512)
    private val totalChars = AtomicLong(0L)
    private val exitCodeRef = AtomicInteger(-1)
    private val matchedRef = AtomicBoolean(false)

    val matched: Boolean get() = matchedRef.get()
    val exitCode: Int get() = exitCodeRef.get()

    fun snapshot(): String = synchronized(lock) {
        val total = totalChars.get()
        if (total <= captured.length) {
            captured.toString()
        } else {
            captured.toString() +
                "\n…（输出过长已截断：只保留前 $maxOutputChars 字符，完整输出共 $total 字符）"
        }
    }

    fun readUntilMarker(stream: BufferedInputStream) {
        val buf = ByteArray(8192)
        // Accumulate bytes in a bounded pending buffer so a marker split across read() chunks is
        // always detected, while bytes strictly before the sliding window are flushed immediately.
        val pending = ByteArrayBuffer(16384)
        val keepWindow = markerBytes.size + 32

        while (true) {
            val n = try { stream.read(buf) } catch (_: Throwable) { -1 }
            if (n < 0) break
            if (n == 0) continue
            pending.append(buf, 0, n)

            val hit = pending.indexOf(markerBytes)
            if (hit >= 0) {
                // We found the marker! Now ensure we also have its trailing '\n' (and exit code).
                val afterMarker = hit + markerBytes.size
                var nl = pending.indexOfByte(b = '\n'.code.toByte(), from = afterMarker)
                while (nl < 0) {
                    val more = try { stream.read(buf) } catch (_: Throwable) { -1 }
                    if (more < 0) break
                    if (more > 0) {
                        pending.append(buf, 0, more)
                        nl = pending.indexOfByte(b = '\n'.code.toByte(), from = afterMarker)
                    }
                }
                if (hit > 0) {
                    emitBytes(pending.rawArray(), 0, hit)
                }
                if (nl >= 0) {
                    if (expectExitCode) {
                        val suffix = String(
                            pending.rawArray(),
                            afterMarker,
                            nl - afterMarker,
                            Charsets.UTF_8,
                        ).trim()
                        if (suffix.startsWith(":")) {
                            exitCodeRef.set(suffix.substring(1).toIntOrNull() ?: -1)
                            matchedRef.set(true)
                        }
                    } else {
                        matchedRef.set(true)
                    }
                }
                return
            }

            // Flush everything strictly before the last `keepWindow` bytes so memory stays O(1)
            // even on multi-megabyte outputs, respecting UTF-8 continuation byte boundaries.
            if (pending.size > keepWindow) {
                var flushLen = pending.size - keepWindow
                // Do not split a multi-byte UTF-8 sequence at the flush boundary.
                var back = 0
                while (flushLen > 0 && back < 3 && (pending.rawArray()[flushLen].toInt() and 0xC0) == 0x80) {
                    flushLen--
                    back++
                }
                if (flushLen > 0) {
                    emitBytes(pending.rawArray(), 0, flushLen)
                    pending.discardPrefix(flushLen)
                }
            }
        }

        // EOF before marker (process exited unexpectedly).
        if (pending.size > 0) {
            emitBytes(pending.rawArray(), 0, pending.size)
        }
    }

    private fun emitBytes(bytes: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val capped = synchronized(lock) { captured.length >= maxOutputChars }
        if (capped) {
            totalChars.addAndGet(countUtf16CodeUnits(bytes, offset, length))
            return
        }
        val chunk = String(bytes, offset, length, Charsets.UTF_8)
        synchronized(lock) {
            totalChars.addAndGet(chunk.length.toLong())
            val remaining = maxOutputChars - captured.length
            if (remaining > 0) {
                captured.append(chunk, 0, minOf(chunk.length, remaining))
            }
        }
    }

    private fun countUtf16CodeUnits(bytes: ByteArray, offset: Int, length: Int): Long {
        var units = 0L
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b < 0x80 -> { units++; i++ }
                (b and 0xE0) == 0xC0 -> { units++; i += 2 }
                (b and 0xF0) == 0xE0 -> { units++; i += 3 }
                (b and 0xF8) == 0xF0 -> { units += 2; i += 4 }
                else -> { units++; i++ }
            }
        }
        return units
    }

    private class ByteArrayBuffer(initialCapacity: Int) {
        private var data = ByteArray(initialCapacity)
        var size = 0
            private set

        fun rawArray(): ByteArray = data

        fun append(src: ByteArray, offset: Int, len: Int) {
            val needed = size + len
            if (needed > data.size) {
                var cap = data.size.coerceAtLeast(1024)
                while (cap < needed) cap = cap shl 1
                data = data.copyOf(cap)
            }
            System.arraycopy(src, offset, data, size, len)
            size = needed
        }

        fun discardPrefix(count: Int) {
            val remaining = size - count
            if (remaining > 0) {
                System.arraycopy(data, count, data, 0, remaining)
            }
            size = remaining.coerceAtLeast(0)
        }

        fun indexOfByte(b: Byte, from: Int): Int {
            for (i in from until size) {
                if (data[i] == b) return i
            }
            return -1
        }

        fun indexOf(needle: ByteArray): Int {
            val nLen = needle.size
            if (nLen == 0) return 0
            val limit = size - nLen
            if (limit < 0) return -1
            val first = needle[0]
            var i = 0
            while (i <= limit) {
                if (data[i] == first) {
                    var j = 1
                    while (j < nLen && data[i + j] == needle[j]) j++
                    if (j == nLen) return i
                }
                i++
            }
            return -1
        }
    }
}

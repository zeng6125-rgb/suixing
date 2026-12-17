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
        val marker = "__SX_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
        val payload = buildCommandScript(command, cwd, marker)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > MAX_PIPE_WRITE_BYTES) return null
        val live = ensureHealthyWorker(context) ?: return null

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

        internal fun buildCommandScript(command: String, cwd: File?, marker: String): String {
            val cd = if (cwd != null && cwd.isDirectory) "cd ${quotePosix(cwd.absolutePath)} && " else ""
            return "( ${cd}eval ${quotePosix(command)} ) </dev/null\n__sx_rc=$?\n" +
                "printf '%s:%d\\n' '$marker' \"\$__sx_rc\"\nprintf '%s\\n' '$marker' >&2\n"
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
    marker: String,
    private val expectExitCode: Boolean,
    maxOutputChars: Int = 32 * 1024,
) {
    private val markerBytes = marker.toByteArray(Charsets.UTF_8)
    private val output = Shell.OutputCapture(maxOutputChars)
    private var capped = false
    var matched = false
        private set
    var exitCode = -1
        private set

    fun snapshot(): String = output.snapshot()

    fun readUntilMarker(stream: BufferedInputStream) {
        // One drain per thread. Keep only the undecided suffix between reads.
        val bytes = readBuffer.get()!!
        val keep = markerBytes.size + 32
        var size = 0
        while (true) {
            val n = try { stream.read(bytes, size, minOf(READ_SIZE, bytes.size - size)) } catch (_: Throwable) { -1 }
            if (n < 0) {
                val hit = findMarker(bytes, size)
                emit(bytes, if (hit < 0) size else hit)
                return
            }
            size += n
            val hit = findMarker(bytes, size)
            if (hit >= 0) {
                val start = hit + markerBytes.size
                var end = start
                while (end < size && bytes[end] != '\n'.code.toByte()) end++
                if (end < size) {
                    emit(bytes, hit)
                    if (expectExitCode) {
                        if (start == end || bytes[start] != ':'.code.toByte()) return
                        exitCode = String(bytes, start + 1, end - start - 1, Charsets.UTF_8).trim().toIntOrNull() ?: -1
                    }
                    matched = true
                    return
                }
                // The terminator may arrive in the next read. Its exit code fits in the suffix.
                if (size - hit >= keep) return
            }
            if (size <= keep) continue
            var flush = size - keep
            // Keep a split UTF-8 code point with the next chunk.
            val minFlush = maxOf(0, flush - 3)
            while (flush > minFlush && bytes[flush].toInt() and 0xC0 == 0x80) flush--
            if (flush == 0) continue
            emit(bytes, flush)
            bytes.copyInto(bytes, 0, flush, size)
            size -= flush
        }
    }

    private fun findMarker(bytes: ByteArray, size: Int): Int {
        val first = markerBytes[0]
        val limit = size - markerBytes.size
        var i = 0
        while (i <= limit) {
            if (bytes[i] == first) {
                var j = 1
                while (j < markerBytes.size && bytes[i + j] == markerBytes[j]) j++
                if (j == markerBytes.size) return i
            }
            i++
        }
        return -1
    }

    private fun emit(bytes: ByteArray, length: Int) {
        if (length == 0) return
        if (!capped) {
            capped = output.append(String(bytes, 0, length, Charsets.UTF_8))
            return
        }
        // Count UTF-16 units without building strings for discarded output.
        var units = 0L
        var i = 0
        while (i < length) {
            val b = bytes[i].toInt() and 0xFF
            units++
            i += when {
                b < 0xC0 -> 1
                b < 0xE0 -> 2
                b < 0xF0 -> 3
                b < 0xF8 -> { units++; 4 }
                else -> 1
            }
        }
        output.addOverflowChars(units)
    }

    private companion object {
        const val READ_SIZE = 8192
        // Headroom for a split marker, its exit code and an incomplete UTF-8 character.
        val readBuffer = ThreadLocal.withInitial { ByteArray(READ_SIZE + 128) }
    }
}

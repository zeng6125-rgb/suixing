package com.suixing.agent.capability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PersistentBashWorkerTest {
    private fun chunkedStream(bytes: ByteArray, chunkSize: Int): BufferedInputStream {
        val raw = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= bytes.size) return -1
                val take = minOf(len, chunkSize, bytes.size - pos)
                System.arraycopy(bytes, pos, b, off, take)
                pos += take
                return take
            }
        }
        return BufferedInputStream(raw, 64)
    }

    @Test fun sentinelReaderPreservesExactStdoutWithAndWithoutTrailingNewlineAcrossSplits() {
        val marker = "__SX_DONE_test123__"
        val noNewline = ("中文输出🎉hello" + "$marker:42\n").toByteArray(Charsets.UTF_8)
        val r1 = SentinelStreamReader(marker, expectExitCode = true, maxOutputChars = 1024)
        r1.readUntilMarker(chunkedStream(noNewline, chunkSize = 5))
        assertTrue(r1.matched)
        assertEquals(42, r1.exitCode)
        assertEquals("中文输出🎉hello", r1.snapshot())

        val withNewline = ("line1\nline2\n$marker:0\n").toByteArray(Charsets.UTF_8)
        val r2 = SentinelStreamReader(marker, expectExitCode = true, maxOutputChars = 1024)
        r2.readUntilMarker(chunkedStream(withNewline, chunkSize = 7))
        assertTrue(r2.matched)
        assertEquals(0, r2.exitCode)
        assertEquals("line1\nline2\n", r2.snapshot())

        val errReader = SentinelStreamReader(marker, expectExitCode = false, maxOutputChars = 1024)
        errReader.readUntilMarker(chunkedStream(("warn msg$marker\n").toByteArray(Charsets.UTF_8), chunkSize = 4))
        assertTrue(errReader.matched)
        assertEquals("warn msg", errReader.snapshot())
    }

    @Test fun sentinelReaderTruncatesHugeOutputAndStillDetectsTrailingSentinel() {
        val marker = "__SX_DONE_overflow__"
        val body = "ab中文".repeat(200) // 800 UTF-16 chars
        val payload = (body + "$marker:7\n").toByteArray(Charsets.UTF_8)
        val reader = SentinelStreamReader(marker, expectExitCode = true, maxOutputChars = 20)
        reader.readUntilMarker(chunkedStream(payload, chunkSize = 13))
        assertTrue(reader.matched)
        assertEquals(7, reader.exitCode)
        val snap = reader.snapshot()
        assertTrue("must start with first 20 chars: $snap", snap.startsWith(body.take(20)))
        assertTrue("must report exact total chars 800: $snap", snap.contains("完整输出共 ${body.length} 字符"))
    }

    @Test fun sentinelReaderMarksUnmatchedOnUnexpectedEof() {
        val reader = SentinelStreamReader("__SX_DONE_missing__", expectExitCode = true)
        reader.readUntilMarker(BufferedInputStream(ByteArrayInputStream("partial".toByteArray(Charsets.UTF_8))))
        assertFalse(reader.matched)
        assertEquals("partial", reader.snapshot())
    }

    @Test fun interruptedExitCodeDoesNotLeakTheMarkerIntoOutput() {
        val marker = "__SX_DONE_interrupted__"
        val reader = SentinelStreamReader(marker, true)
        reader.readUntilMarker(chunkedStream(("partial" + marker + ":1").toByteArray(), 4))
        assertFalse(reader.matched)
        assertEquals("partial", reader.snapshot())
    }

    @Test fun commandAndWorkingDirectoryAreQuotedIndependently() {
        val dir = java.nio.file.Files.createTempDirectory("shell 'dir").toFile()
        try {
            val command = "printf '中文'\n"
            val script = PersistentBashSlot.buildCommandScript(command, dir, "end")
            val path = dir.absolutePath.replace("'", "'\\''")
            assertEquals("( cd '$path' && eval 'printf '\\''中文'\\''\n' ) </dev/null", script.substringBefore("\n__sx_rc="))
            assertEquals("( eval '' ) </dev/null", PersistentBashSlot.buildCommandScript("", null, "end").substringBefore('\n'))
        } finally {
            dir.delete()
        }
    }

    @Test fun oversizedEncodedCommandNeverStartsAWarmProcess() = runBlocking {
        var spawns = 0
        val slot = PersistentBashSlot("test", spawn = { spawns++; null }, submitDrain = {})
        assertNull(slot.tryExecute("中".repeat(20_000)))
        assertEquals(0, spawns)
    }

    @Test fun sentinelAndMultibyteOutputSurviveEverySplitAtTheReadBoundary() {
        val marker = "__SX_DONE_0123456789abcdef0123456789abcdef__"
        for (split in 0..marker.length + 8) {
            val output = "x".repeat(8192 - split) + "🌟中"
            val reader = SentinelStreamReader(marker, true)
            reader.readUntilMarker(chunkedStream((output + marker + ":123\n").toByteArray(), 8192))
            assertTrue("split=$split", reader.matched)
            assertEquals(123, reader.exitCode)
            assertEquals(output, reader.snapshot())
        }
    }

    @Test fun reusedDrainBufferKeepsStreamsIndependentAndCountsOverflowInUtf16() {
        val marker = "__SX_DONE_limit__"
        val text = "🌟中文".repeat(5000)
        val first = SentinelStreamReader(marker, true, maxOutputChars = 8)
        first.readUntilMarker(chunkedStream((text + marker + ":0\n").toByteArray(), 37))
        val second = SentinelStreamReader(marker, false)
        second.readUntilMarker(chunkedStream((marker + "\n").toByteArray(), 1))
        assertTrue(first.matched && second.matched)
        assertEquals("", second.snapshot())
        assertEquals(text.take(8) + "\n…（输出过长已截断：只保留前 8 字符，完整输出共 20000 字符）", first.snapshot())
    }

    @Test fun sameThreadCoroutinesCannotEnterTheSameSlot() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val slot = PersistentBashSlot("busy", spawn = {
            if (attempts.incrementAndGet() == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            null
        }, submitDrain = {})
        val first = async(start = CoroutineStart.UNDISPATCHED) { slot.tryExecute("first") }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(slot.tryExecute("second"))
            assertEquals(1, attempts.get())
        } finally {
            release.countDown()
            first.await()
        }
    }

    @Test fun persistentSlotReusesWarmWorkerAndReapsOnCancelOrTimeout() = runBlocking {
        val pool = Executors.newCachedThreadPool()
        val spawns = AtomicInteger(0)
        val executable = File(
            System.getProperty("java.home"),
            "bin/" + if (System.getProperty("os.name").orEmpty().startsWith("Windows", true)) "java.exe" else "java",
        )
        val argsFile = File.createTempFile("suixing-warm-worker", ".args").apply {
            deleteOnExit()
            val classpath = System.getProperty("java.class.path").orEmpty().replace('\\', '/')
            writeText("-cp \"$classpath\"\ncom.suixing.agent.capability.FakeWarmShellProcess\n")
        }
        val slot = PersistentBashSlot(
            name = "test-warm",
            spawn = {
                spawns.incrementAndGet()
                ProcessBuilder(executable.absolutePath, "@${argsFile.absolutePath}").start()
            },
            submitDrain = { task -> pool.execute(task) },
            timeoutMs = 1_500L,
            pollMs = 15L,
        )
        try {
            val r1 = slot.tryExecute("echo first")
            assertNotNull(r1)
            assertTrue(r1!!.ok)
            assertEquals("first", r1.stdout)
            assertEquals(0, r1.exitCode)

            val r2 = slot.tryExecute("fail 13")
            assertNotNull(r2)
            assertFalse(r2!!.ok)
            assertEquals(13, r2.exitCode)
            assertEquals("err-13", r2.stderr)

            // Same single warm process served both commands without respawning.
            assertEquals(1, spawns.get())

            // Busy slot falls back cleanly (non-blocking null) while another command is running.
            val slowJob = async(Dispatchers.IO) { slot.tryExecute("sleep 800") }
            delay(150)
            assertNull(slot.tryExecute("echo concurrent"))
            slowJob.cancel(CancellationException("stop test"))
            val cancelErr = runCatching { slowJob.await() }.exceptionOrNull()
            assertTrue(cancelErr is CancellationException)

            // After cancellation reaped the dirty worker, the next command transparently spawns a fresh one.
            val r3 = slot.tryExecute("echo recovered")
            assertNotNull(r3)
            assertTrue(r3!!.ok)
            assertEquals("recovered", r3.stdout)
            assertEquals(2, spawns.get())
        } finally {
            slot.close()
            pool.shutdownNow()
            pool.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}

/** Tiny cross-platform stdin/stdout protocol simulator for [PersistentBashWorkerTest]. */
object FakeWarmShellProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val reader = System.`in`.bufferedReader(Charsets.UTF_8)
        while (true) {
            val line = reader.readLine() ?: break
            if (line.startsWith("printf '%s\\n' '__SX_READY_")) {
                val token = line.substringAfter("'__SX_READY_").substringBefore("'")
                System.out.print("__SX_READY_${token}\n")
                System.out.flush()
                continue
            }
            if (line.startsWith("( eval '")) {
                val cmd = line.substringAfter("( eval '").substringBefore("' )")
                reader.readLine() // __sx_rc=$?
                val outMarkerLine = reader.readLine() ?: break
                reader.readLine() // stderr marker line
                val marker = outMarkerLine.substringAfter("'__SX_DONE_").substringBefore("'")
                val fullMarker = "__SX_DONE_$marker"
                when {
                    cmd.startsWith("echo ") -> {
                        System.out.print(cmd.removePrefix("echo "))
                        System.out.print("$fullMarker:0\n")
                        System.out.flush()
                        System.err.print("$fullMarker\n")
                        System.err.flush()
                    }
                    cmd.startsWith("fail ") -> {
                        val code = cmd.removePrefix("fail ").trim().toInt()
                        System.out.print("$fullMarker:$code\n")
                        System.out.flush()
                        System.err.print("err-$code$fullMarker\n")
                        System.err.flush()
                    }
                    cmd.startsWith("sleep ") -> {
                        Thread.sleep(cmd.removePrefix("sleep ").trim().toLong())
                        System.out.print("$fullMarker:0\n")
                        System.out.flush()
                        System.err.print("$fullMarker\n")
                        System.err.flush()
                    }
                }
            }
        }
    }
}

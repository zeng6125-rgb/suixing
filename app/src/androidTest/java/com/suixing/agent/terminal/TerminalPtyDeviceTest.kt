package com.suixing.agent.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Requires an Android device or emulator; ordinary JVM tests cannot validate
 * forkpty, PTY controlling terminals, kernel job control, or real SELinux policy.
 */
@RunWith(AndroidJUnit4::class)
class TerminalPtyDeviceTest {
    @Test fun shellReceivesInputAndProducesLiveOutput() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val h = TerminalNative.openAppShell(context)
        val master = h[0].toInt()
        val pid = h[1].toInt()
        try {
            val command = "test -t 0 && printf '__TTY_%s_OK__\\n' PASS\n"
            TerminalNative.nativeWrite(master, command.toByteArray())
            val output = StringBuilder()
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val bytes = TerminalNative.nativeRead(master, 4096, 250) ?: continue
                if (bytes.isEmpty()) break
                output.append(String(bytes, Charsets.UTF_8))
                if ("__TTY_PASS_OK__" in output) break
            }
            assertTrue("PTY should be interactive; output was: $output", "__TTY_PASS_OK__" in output)
            TerminalNative.nativeResize(master, 110, 36)
        } finally {
            TerminalNative.nativeSignalGroup(pid, 15) // SIGTERM, child still unreaped
            TerminalNative.nativeClose(master)
            TerminalNative.nativeWait(pid)
        }
    }

    @Test fun resizeInterruptAndExitAreVisibleToTheInteractiveShell() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val handle = TerminalNative.openAppShell(context)
        val master = handle[0].toInt()
        val pid = handle[1].toInt()
        var waited = false
        try {
            write(master, "stty -echo && printf '__PTY_%s__\\n' READY\n")
            readUntil(master, "__PTY_READY__")

            TerminalNative.nativeResize(master, 110, 36)
            write(master, "stty size; printf '__PTY_%s__\\n' SIZE\n")
            assertTrue(readUntil(master, "__PTY_SIZE__").lineSequence().any { it.trim() == "36 110" })

            write(master, "/system/bin/sh -c 'trap \"printf %s%s __PTY_ INTERRUPTED__; exit 130\" INT; " +
                "printf %s%s __PTY_ JOB_STARTED__; while :; do sleep 1; done'\n")
            readUntil(master, "__PTY_JOB_STARTED__")
            assertEquals(1, TerminalNative.nativeWrite(master, byteArrayOf(3)))
            readUntil(master, "__PTY_INTERRUPTED__")
            write(master, "printf '__PTY_%s__\\n' SHELL_ALIVE; exit 7\n")
            readUntil(master, "__PTY_SHELL_ALIVE__")
            val status = TerminalNative.nativeWaitOwned(master, pid, 5_000)
            waited = status >= 0
            assertEquals(7, status)
        } finally {
            if (!waited) {
                TerminalNative.nativeSignalOwned(master, pid, 9)
                TerminalNative.nativeWaitOwned(master, pid, 5_000)
            }
            TerminalNative.nativeClose(master)
        }
    }

    private fun write(master: Int, command: String) {
        val bytes = command.toByteArray()
        assertEquals(bytes.size, TerminalNative.nativeWrite(master, bytes))
    }

    private fun readUntil(master: Int, marker: String): String {
        val output = StringBuilder()
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
        while (android.os.SystemClock.elapsedRealtime() < deadline && marker !in output) {
            val bytes = TerminalNative.nativeRead(master, 4096, 250) ?: continue
            if (bytes.isEmpty()) break
            output.append(String(bytes, Charsets.UTF_8))
        }
        assertTrue("Missing $marker in $output", marker in output)
        return output.toString()
    }
}

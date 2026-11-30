package com.suixing.agent.terminal

import android.Manifest
import android.app.UiAutomation
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suixing.agent.MainActivity
import com.suixing.agent.core.Core
import com.suixing.agent.service.TerminalForegroundService.Companion.OPEN_TERMINAL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run the two cases in order with an app force-stop between them on a clean emulator. */
@RunWith(AndroidJUnit4::class)
class TerminalBackgroundDeviceTest {
    @Test fun runningCommandSurvivesOneMinuteInBackground() = runBlocking {
        requireEmulatorFixture()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        check(Core.settings.update { it.copy(onboardingSeen = true) })
        val manager = Core.terminals
        manager.load()
        check(manager.entries.value.isEmpty()) { "Use an empty terminal sandbox." }
        val intent = Intent(context, MainActivity::class.java).putExtra(OPEN_TERMINAL, true)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val entry = withTimeout(15_000) { manager.entries.first { it.singleOrNull()?.session != null }.single() }
            val session = checkNotNull(entry.session)
            session.write("stty -echo && printf '%s%s\\n' 'JAGENT-' 'NOECHO'\r", null)
            val cursor = readUntil(session, null, "JAGENT-NOECHO")
            session.write("printf '%s%s\\n' 'JAGENT-' 'BACKGROUND-START'; sleep 65; " +
                "printf '%s%s\\n' 'JAGENT-' 'BACKGROUND-DONE'\r", null)
            val commandCursor = readUntil(session, cursor, "JAGENT-BACKGROUND-START")
            shell(automation, "input keyevent HOME")
            withTimeout(10_000) {
                while (scenario.state != Lifecycle.State.CREATED) delay(50)
            }
            val backgroundStart = SystemClock.elapsedRealtime()
            withTimeout(80_000) {
                readUntil(session, commandCursor, "JAGENT-BACKGROUND-DONE")
                delay((60_000 - (SystemClock.elapsedRealtime() - backgroundStart)).coerceAtLeast(0))
            }
            assertEquals(Lifecycle.State.CREATED, scenario.state)
            val component = checkNotNull(intent.component).flattenToShortString()
            shell(automation, "am start -W -f 0x34000000 -n $component")
            withTimeout(15_000) {
                while (scenario.state != Lifecycle.State.RESUMED) delay(50)
            }
            val current = manager.entries.value.single()
            assertSame(session, current.session)
            assertEquals(entry.info.pid, current.info.pid)
            assertEquals("running", current.info.phase)
        }
    }

    @Test fun processRestartRestoresAnInterruptedRecord() = runBlocking {
        requireEmulatorFixture()
        Core.terminals.load()
        val restored = Core.terminals.entries.value.single()
        assertEquals("interrupted", restored.info.phase)
        assertNull(restored.info.pid)
        assertNull(restored.session)
        Core.terminals.remove(restored.info.id)
    }

    private fun requireEmulatorFixture() {
        val enabled = InstrumentationRegistry.getArguments().getString("jagentTerminalLifecycle") == "1"
        assumeTrue(enabled && Build.FINGERPRINT.startsWith("google/sdk_gphone"))
    }

    private fun shell(automation: UiAutomation, command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private suspend fun readUntil(session: TerminalSession, after: Long?, marker: String): Long =
        withTimeout(75_000) {
            var cursor = after
            val output = StringBuilder()
            while (marker !in output) {
                val part = session.read(cursor, 8192)
                check(!part.truncated)
                output.append(part.output)
                cursor = part.cursor
                if (marker !in output) delay(50)
            }
            checkNotNull(cursor)
        }
}

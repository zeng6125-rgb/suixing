package com.suixing.agent.ui.settings

import com.suixing.agent.ui.terminal.SshRequest
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshSettingsTest {
    @Test fun cancelReleasesTheActiveHostBeforeStartingAnotherRequest() = runBlocking {
        val request = SshRequest(this)
        val stopped = CompletableDeferred<Unit>()
        request.start("A") {
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        request.start("B") { error("another request is already running") }
        assertEquals("A", request.target)
        request.cancel()
        withTimeout(2000) { stopped.await() }
        assertNull(request.target)
        var started = false
        request.start("B") { started = true }
        assertTrue(started)
        assertNull(request.target)
    }

    @Test fun keyImportRejectsOversizeFilesWithoutReadingTheWholeStream() {
        val input = ByteArrayInputStream(ByteArray(1024 * 1024))
        assertTrue(runCatching { readSshKeyText(input) }.exceptionOrNull()?.message.orEmpty().contains("64"))
        assertTrue(input.available() > 900 * 1024)
        val text = "a".repeat(64 * 1024)
        assertEquals(text, readSshKeyText(text.byteInputStream()))
    }
}

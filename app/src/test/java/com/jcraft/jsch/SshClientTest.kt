package com.jcraft.jsch

import com.suixing.agent.ssh.SshClient
import com.suixing.agent.ssh.SshHostConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Drive JSch's package-local packet and close callbacks without a network connection. */
class SshClientTest {
    private val host = SshHostConfig("test", "Demo", "test.invalid", username = "test", password = "fixture")
    private val session = mockk<Session>(relaxed = true)
    private val opened = CompletableDeferred<Unit>()
    private var opening: () -> Unit = {}
    private val channel = object : ChannelExec() {
        override fun connect(timeout: Int) {
            connected = true
            opened.complete(Unit)
            opening()
        }
    }

    @Before fun setUp() {
        mockkConstructor(JSch::class)
        every { anyConstructed<JSch>().getSession(any(), any(), any()) } returns session
        every { session.hostKey } returns null
        every { session.openChannel("exec") } returns channel
    }

    @After fun tearDown() = unmockkConstructor(JSch::class)

    @Test fun largeOutputKeepsWholeCharactersStderrAndLateExitStatus() = runBlocking {
        val result = async { SshClient.exec(host, "fixture", 5) }
        withTimeout(5000) { opened.await() }
        val prefix = "a".repeat(65535)
        val error = "远端消息".toByteArray()
        withContext(Dispatchers.IO) {
            channel.write((prefix + "中").toByteArray())
            channel.write_ext(error, 0, error.size)
            channel.eof_remote()
            channel.setExitStatus(7)
            channel.disconnect()
        }
        val output = result.await()
        assertEquals(7, output.exitCode)
        assertTrue(output.truncated)
        assertEquals("远端消息", output.stderr)
        assertEquals(65535, output.stdout.length)
        assertEquals(prefix, output.stdout)
    }

    @Test fun cancellingAQuietCommandClosesTheChannelAndSession() = runBlocking {
        val result = async { SshClient.exec(host, "fixture", 30) }
        withTimeout(5000) { opened.await() }
        withTimeout(3000) { result.cancelAndJoin() }
        assertTrue(result.isCancelled)
        assertTrue(channel.isClosed)
        verify { session.disconnect() }
    }

    @Test fun aQuietCommandTimesOutAndClosesTheChannel() = runBlocking {
        val result = withTimeout(5000) { SshClient.exec(host, "fixture", 1) }
        assertFalse(result.ok)
        assertTrue(result.stderr.contains("超时"))
        assertTrue(channel.isClosed)
    }

    @Test fun commandTimeoutIncludesTheChannelOpenWait() = runBlocking {
        val gate = CountDownLatch(1)
        opening = { gate.await(5, TimeUnit.SECONDS) }
        val result = withTimeout(4000) { SshClient.exec(host, "fixture", 1) }
        assertFalse(result.ok)
        assertTrue(result.stderr.contains("超时"))
        assertTrue(channel.isClosed)
    }

    @Test fun cancellingDuringTheHandshakeReleasesTheSessionBeforeOpeningAShell() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { session.openChannel("shell") } returns mockk<ChannelShell>(relaxed = true)
        every { session.connect(any()) } answers {
            start.complete(Unit)
            val _ = release.await(10, TimeUnit.SECONDS)
        }
        val result = async { SshClient.openShell(host) }
        try {
            withTimeout(5000) { start.await() }
            withTimeout(2000) { result.cancelAndJoin() }
            verify { session.disconnect() }
            verify(exactly = 0) { session.openChannel(any()) }
        } finally {
            release.countDown()
        }
    }
}

package com.suixing.agent.terminal

import android.content.Context
import com.suixing.agent.ssh.SshClient
import com.suixing.agent.ssh.SshConfig
import com.suixing.agent.ssh.SshHostConfig
import com.suixing.agent.ssh.SshStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Exercises the actual process owner; only JNI allocation and the emulator are replaced. */
class TerminalSessionManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun tearDown() { appScope.cancel() }

    private class Runtime(private val directory: File) : TerminalSessionRuntime {
        override val main = Dispatchers.Unconfined
        override val io = Dispatchers.Unconfined
        val session = mockk<TerminalSession>(relaxed = true)
        var creationFailure: Throwable? = null
        var releaseFailure: Throwable? = null
        var startFailure: Throwable? = null
        var opens = 0
        var released = 0
        var fd = -1
        var pid = -1
        init {
            every { session.start() } answers {
                val failure = startFailure
                if (failure != null) throw failure
            }
        }
        override suspend fun androidPlan(context: Context) = TerminalLaunch(
            listOf("bash", "-i"), emptyMap(), directory.absolutePath, "bash",
        )
        override fun openProcess(plan: TerminalLaunch): LongArray { opens++; return longArrayOf(42, 4242) }
        override fun createSession(
            id: String, masterFd: Int, pid: Int, plan: TerminalLaunch, policy: TerminalPolicy,
            scope: CoroutineScope, log: TerminalLog, onEnded: (Int, String?) -> Unit,
        ): TerminalSession {
            fd = masterFd
            this.pid = pid
            creationFailure?.let { throw it }
            return session
        }
        override fun ensureForeground(context: Context): String? = null
        override suspend fun releaseUnclaimed(native: LongArray) {
            assertEquals(listOf(42L, 4242L), native.toList())
            released++
            releaseFailure?.let { throw it }
        }
    }

    private fun manager(runtime: Runtime, ssh: SshStore? = null): TerminalSessionManager {
        val files = temporary.newFolder()
        val context = mockk<Context>(relaxed = true) {
            every { filesDir } returns files
            every { noBackupFilesDir } returns files
        }
        return TerminalSessionManager(context, appScope, LinuxInstaller(context, appScope), runtime, ssh)
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable {
        try { block() } catch (error: Throwable) { return error }
        fail("The injected startup failure must reach the caller")
        error("unreachable")
    }

    @Test fun constructionFailureReleasesTheUnclaimedNativeProcess() = runBlocking {
        val runtime = Runtime(temporary.root)
        val failure = IllegalStateException("emulator construction failed")
        runtime.creationFailure = failure
        val manager = manager(runtime)
        val caught = failureOf { manager.open() }
        assertEquals(failure.message, caught.message)
        assertEquals(1, runtime.opens)
        assertEquals(1, runtime.released)
        assertEquals(0, manager.entries.value.size)
        assertNull(manager.selectedId)
        coVerify(exactly = 0) { runtime.session.stop() }
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
    }

    @Test fun startFailureStopsItsSessionAndRollsBackThePublishedEntry() = runBlocking {
        val runtime = Runtime(temporary.root)
        val failure = IllegalStateException("writer startup failed")
        runtime.startFailure = failure
        val manager = manager(runtime)
        val caught = failureOf { manager.open() }
        assertEquals(failure.message, caught.message)
        assertEquals(0, manager.entries.value.size)
        assertNull(manager.selectedId)
        assertEquals(0, runtime.released)
        coVerify(exactly = 1) { runtime.session.stop() }
        verify(exactly = 1) { runtime.session.releaseOutput() }
        verify(exactly = 1) { runtime.session.display.emulator.close() }
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
    }

    @Test fun aSuccessfulOpenTransfersOwnershipExactlyOnce() = runBlocking {
        val runtime = Runtime(temporary.root)
        val manager = manager(runtime)
        val entry = manager.open()
        assertEquals(42, runtime.fd)
        assertEquals(4242, runtime.pid)
        assertSame(runtime.session, entry.session)
        assertEquals(entry.info.id, manager.selectedId)
        assertEquals("running", manager.entries.value.single().info.phase)
        assertEquals(0, runtime.released)
        verify(exactly = 1) { runtime.session.start() }
        coVerify(exactly = 0) { runtime.session.stop() }
    }

    @Test fun aPendingSshConnectionReservesOneSlotWithoutBlockingLocalTerminals() = runBlocking {
        val host = SshHostConfig("test", "Test", "test.invalid", username = "test")
        val store = mockk<SshStore>()
        coEvery { store.load() } returns SshConfig(enabled = true, hosts = listOf(host))
        val manager = manager(Runtime(temporary.root), store)
        val connecting = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        mockkObject(SshClient)
        try {
            coEvery { SshClient.openShell(any(), any(), any(), any()) } coAnswers {
                connecting.complete(Unit)
                gate.await()
                throw kotlinx.coroutines.CancellationException()
            }
            val pending = launch { manager.openSsh(host.id) }
            withTimeout(5000) { connecting.await() }
            val local = async(start = CoroutineStart.UNDISPATCHED) { manager.open() }
            assertTrue("SSH 握手不应占用终端列表锁", local.isCompleted)
            assertEquals("android", local.await().info.kind)
            repeat(2) { manager.open() }
            assertTrue(failureOf { manager.open() }.message.orEmpty().contains("4 个终端"))
            withTimeout(5000) { pending.cancelAndJoin() }
            manager.open()
            assertEquals(4, manager.entries.value.size)
        } finally {
            gate.complete(Unit)
            unmockkObject(SshClient)
        }
    }

    @Test fun cleanupFailureCannotReplaceTheOriginalStartupFailure() = runBlocking {
        val runtime = Runtime(temporary.root)
        val failure = IllegalStateException("original startup failure")
        runtime.creationFailure = failure
        runtime.releaseFailure = IllegalStateException("cleanup failed")
        val manager = manager(runtime)
        val caught = failureOf { manager.open() }
        assertEquals(failure.message, caught.message)
        assertEquals(1, runtime.released)
        assertEquals(0, manager.entries.value.size)
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
        assertTrue(generateSequence(caught) { it.cause }
            .flatMap { it.suppressed.asSequence() }.any { it.message == "cleanup failed" })
    }

    @Test fun exitedEvictionClosesEmulatorAndReloadsMetadataViaAtomicFiles() = runBlocking {
        val createdSessions = mutableListOf<TerminalSession>()
        val endedCallbacks = mutableListOf<(Int, String?) -> Unit>()
        val dir = temporary.newFolder()
        val files = temporary.newFolder()
        val context = mockk<Context>(relaxed = true) {
            every { filesDir } returns files
            every { noBackupFilesDir } returns files
        }
        val runtime = object : TerminalSessionRuntime {
            override val main = Dispatchers.Unconfined
            override val io = Dispatchers.Unconfined
            override suspend fun androidPlan(context: Context) = TerminalLaunch(
                listOf("bash", "-i"), emptyMap(), dir.absolutePath, "bash",
            )
            override fun openProcess(plan: TerminalLaunch) = longArrayOf(10, 100)
            override fun createSession(
                id: String, masterFd: Int, pid: Int, plan: TerminalLaunch, policy: TerminalPolicy,
                scope: CoroutineScope, log: TerminalLog, onEnded: (Int, String?) -> Unit,
            ): TerminalSession {
                val mockSession = mockk<TerminalSession>(relaxed = true)
                createdSessions += mockSession
                endedCallbacks += onEnded
                return mockSession
            }
            override fun ensureForeground(context: Context): String? = null
            override suspend fun releaseUnclaimed(native: LongArray) = Unit
        }
        val manager = TerminalSessionManager(context, appScope, LinuxInstaller(context, appScope), runtime)
        repeat(13) { idx ->
            manager.open()
            endedCallbacks[idx].invoke(0, null)
        }
        verify(atLeast = 1) { createdSessions.first().releaseOutput() }
        verify(atLeast = 1) { createdSessions.first().display.emulator.close() }

        val reloaded = TerminalSessionManager(context, appScope, LinuxInstaller(context, appScope), runtime)
        reloaded.load()
        assertEquals(12, reloaded.entries.value.size)
        assertTrue(reloaded.entries.value.all { it.info.phase == "exited" })
    }

}

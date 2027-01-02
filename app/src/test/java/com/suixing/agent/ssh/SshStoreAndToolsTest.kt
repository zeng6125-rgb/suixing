package com.suixing.agent.ssh

import com.suixing.agent.data.SecretBox
import com.suixing.agent.terminal.BoundedRemoteOutput
import com.suixing.agent.terminal.SshShellTransport
import com.suixing.agent.tools.SSH_EXEC_TOOL_NAME
import com.suixing.agent.tools.SSH_LIST_HOSTS_TOOL_NAME
import com.suixing.agent.tools.SshTools
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SshStoreAndToolsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prevCrypto: SecretBox.Crypto

    private object TaggingCrypto : SecretBox.Crypto {
        override fun encrypt(plain: String): String = "enc1:test:" + plain.reversed()
        override fun decrypt(stored: String): String = stored.removePrefix("enc1:test:").reversed()
    }

    @Before
    fun setUp() {
        prevCrypto = SecretBox.crypto
        SecretBox.crypto = TaggingCrypto
    }

    @After
    fun tearDown() {
        SecretBox.crypto = prevCrypto
    }

    @Test
    fun `store encrypts secrets on disk and resets fingerprint on endpoint change`() = runBlocking {
        val file = File(tmp.root, "ssh-config.json")
        val store = SshStore(file)
        val saved = store.upsertHost(
            SshHostConfig(
                id = "",
                name = "DevBox",
                host = "10.0.0.5",
                port = 2222,
                username = "dev",
                authType = SshAuthType.PASSWORD,
                password = "super-secret-password",
                note = "test server",
            ),
            enableSsh = true,
        )
        assertTrue(SshStore(file).load().enabled)
        store.recordFingerprint(saved.id, "SHA256:abc123")

        val diskText = file.readText()
        assertFalse("plaintext password must never be written to disk", diskText.contains("super-secret-password"))
        assertTrue(diskText.contains("enc1:test:"))

        val reloaded = SshStore(file).load()
        assertTrue(reloaded.enabled)
        assertEquals(1, reloaded.hosts.size)
        assertEquals("super-secret-password", reloaded.hosts[0].password)
        assertEquals("SHA256:abc123", reloaded.hosts[0].knownHostFingerprint)

        // Changing host/port clears the pinned fingerprint so TOFU re-pins the new endpoint.
        val updated = store.upsertHost(reloaded.hosts[0].copy(host = "10.0.0.6"))
        assertEquals("", updated.knownHostFingerprint)
    }

    @Test
    fun `ssh tools respect feature flags, host authorization, and never leak credentials`() = runBlocking {
        val file = File(tmp.root, "ssh-config.json")
        val store = SshStore(file)
        val hostAllowed = store.upsertHost(
            SshHostConfig(
                id = "h1",
                name = "ProdJump",
                host = "192.168.1.9",
                username = "ops",
                password = "secret-password-999",
                allowAgentTools = true,
                note = "jump host",
            ),
        )
        val hostBlocked = store.upsertHost(
            SshHostConfig(
                id = "h2",
                name = "PrivateBox",
                host = "192.168.1.10",
                username = "root",
                password = "root-secret",
                allowAgentTools = false,
            ),
        )
        val tools = SshTools { store }

        val disabled = tools.execute(SSH_LIST_HOSTS_TOOL_NAME, buildJsonObject {})
        assertFalse(disabled.ok)
        assertTrue(disabled.output.contains("未开启"))

        store.setEnabled(true)
        val agentOff = tools.execute(SSH_LIST_HOSTS_TOOL_NAME, buildJsonObject {})
        assertFalse(agentOff.ok)
        assertTrue(agentOff.output.contains("允许 AI"))

        store.setAgentToolsEnabled(true)
        val listed = tools.execute(SSH_LIST_HOSTS_TOOL_NAME, buildJsonObject {})
        assertTrue(listed.ok)
        assertTrue(listed.output.contains(hostAllowed.id))
        assertTrue(listed.output.contains("ProdJump"))
        assertFalse(listed.output.contains(hostBlocked.id))
        assertFalse(listed.output.contains("secret-password-999"))
        assertFalse(listed.output.contains("root-secret"))

        val deniedExec = tools.execute(
            SSH_EXEC_TOOL_NAME,
            buildJsonObject {
                put("host", hostBlocked.id)
                put("command", "id")
            },
        )
        assertFalse(deniedExec.ok)
        assertTrue(deniedExec.output.contains("未授权"))
    }

    @Test
    fun `bounded remote output tracks cursor and truncation cleanly`() {
        val out = BoundedRemoteOutput(maxBytes = 10)
        out.append("12345".toByteArray())
        val r1 = out.read(cursor = 0L, maxReadBytes = 100)
        assertEquals("12345", r1.output)
        assertEquals(5L, r1.cursor)
        assertFalse(r1.truncated)

        out.append("67890ABCD".toByteArray())
        val r2 = out.read(cursor = 2L, maxReadBytes = 100)
        assertEquals("567890ABCD", r2.output)
        assertEquals(14L, r2.cursor)
        assertTrue(r2.truncated)

        out.clear()
        val r3 = out.read(cursor = null, maxReadBytes = 100)
        assertEquals("", r3.output)
        assertFalse(r3.truncated)
    }

    @Test
    fun `remote reads wait for complete UTF-8 across packets and byte budgets`() {
        val out = BoundedRemoteOutput()
        val bytes = "A中🙂Z".toByteArray()
        out.append(bytes.copyOfRange(0, 3))
        val first = out.read(0, 16)
        assertEquals("A", first.output)
        assertEquals(1L, first.cursor)
        out.append(bytes.copyOfRange(3, bytes.size))
        val second = out.read(first.cursor, 6)
        assertEquals("中", second.output)
        assertEquals(4L, second.cursor)
        assertEquals("🙂Z", out.read(second.cursor, 5).output)
        val tail = out.read(null, 4)
        assertEquals("Z", tail.output)
        assertTrue(tail.truncated)
    }

    @Test
    fun `remote history evicts partial characters and keeps cursors across clear`() {
        val out = BoundedRemoteOutput(maxBytes = 6)
        out.append("中🙂x".toByteArray())
        val tail = out.read(0, 20)
        assertEquals("🙂x", tail.output)
        assertEquals(8L, tail.cursor)
        assertTrue(tail.truncated)
        out.clear()
        out.append("好".toByteArray())
        assertEquals("好", out.read(tail.cursor, 3).output)
        assertEquals(11L, out.read(null, 3).cursor)
        assertFalse(out.truncated)
    }

    @Test
    fun `an incomplete final character waits until the remote stream closes`() {
        val out = BoundedRemoteOutput()
        out.append("中".toByteArray().copyOf(2))
        assertEquals(0L, out.read(0, 8).cursor)
        out.finish()
        val last = out.read(0, 8)
        assertEquals("\uFFFD", last.output)
        assertEquals(2L, last.cursor)
        assertEquals("", out.read(last.cursor, 8).output)
    }

    @Test
    fun `SSH reads leave queued chunks intact`() {
        val data = ByteArray(515) { (it / 256).toByte() }
        val shell = SshShellConnection(mockk(), mockk(), ByteArrayInputStream(data), ByteArrayOutputStream(), "")
        val transport = SshShellTransport(shell)
        val first = transport.read(256)!!
        val second = transport.read(256)!!
        val last = transport.read(256)!!
        assertTrue(transport.read(256)!!.isEmpty())
        assertTrue((first + second + last).contentEquals(data))
    }

    @Test
    fun `fingerprint hashing and error descriptions are deterministic`() {
        val fp = SshClient.sha256Fingerprint("ssh-key-bytes".toByteArray())
        assertTrue(fp.startsWith("SHA256:"))
        assertEquals(fp, SshClient.sha256Fingerprint("ssh-key-bytes".toByteArray()))
        val msg = SshClient.describeSshError(RuntimeException("HostKey has been changed"))
        assertNotNull(msg)
        assertTrue(msg.contains("主机指纹"))
    }
}

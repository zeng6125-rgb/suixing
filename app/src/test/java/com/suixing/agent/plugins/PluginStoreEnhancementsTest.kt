package com.suixing.agent.plugins

import com.suixing.agent.data.SecretBox
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginStoreEnhancementsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prevCrypto: SecretBox.Crypto

    @Before
    fun setUp() {
        prevCrypto = SecretBox.crypto
        SecretBox.crypto = SecretBox.IdentityCrypto
    }

    @After
    fun tearDown() {
        SecretBox.crypto = prevCrypto
    }

    @Test
    fun `createTemplatePlugin creates valid http plugin, exportZip excludes secrets, and replaceExisting preserves env and state`() = runBlocking {
        val pluginsDir = File(tmp.root, "plugins")
        val store = PluginStore(pluginsDir)

        val created = store.createTemplatePlugin(
            id = "demo-api",
            displayName = "示例接口",
            description = "查询测试接口",
            execType = "http",
            toolName = "fetch",
            templateValue = "https://example.com/api?q={{query}}",
        )
        assertTrue("template plugin should pass validator: ${created.issues}", created.ok)
        store.confirmInstall("demo-api")
        store.setEnvValue("demo-api", "API_TOKEN", "secret-token-123")
        store.setEnabled("demo-api", true)

        val exportedBytes = ByteArrayOutputStream().also { out ->
            val count = store.exportZip("demo-api", out)
            assertTrue(count >= 1)
        }.toByteArray()

        val zipEntries = mutableListOf<String>()
        ZipInputStream(exportedBytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                zipEntries += entry.name
                entry = zis.nextEntry
            }
        }
        assertTrue(zipEntries.any { it.endsWith("/manifest.json") })
        assertFalse("exported zip must not include env.json", zipEntries.any { it.endsWith("env.json") })
        assertFalse("exported zip must not include state.json", zipEntries.any { it.endsWith("state.json") })

        val zipFile = File(tmp.root, "demo-api.zip").apply { writeBytes(exportedBytes) }
        val rejectedDup = store.install(zipFile, replaceExisting = false)
        assertFalse(rejectedDup.ok)

        val updated = store.install(zipFile, replaceExisting = true)
        assertTrue("overwrite update should succeed: ${updated.issues}", updated.ok)
        store.confirmInstall("demo-api")

        assertEquals("secret-token-123", store.env("demo-api")["API_TOKEN"])
        val reloaded = store.list().single { it.id == "demo-api" }
        assertTrue("overwrite update should preserve enabled state", reloaded.state.enabled)
    }

    @Test
    fun `installFromUrl rejects non-http schemes and trace helpers read and clear logs`() = runBlocking {
        val pluginsDir = File(tmp.root, "plugins")
        val store = PluginStore(pluginsDir)

        val badUrl = store.installFromUrl("file:///etc/passwd", tmp.root)
        assertFalse(badUrl.ok)

        val traceFile = File(tmp.root, "plugin-trace.log").apply {
            writeText("line-1\nline-2\n")
        }
        assertTrue(store.readTraceTail().contains("line-2"))
        store.clearTrace()
        assertFalse(traceFile.exists())
        assertEquals("", store.readTraceTail())
    }
}
